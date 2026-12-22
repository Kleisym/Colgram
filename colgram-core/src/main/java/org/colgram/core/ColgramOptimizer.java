package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Unified Adaptive Thermal/Battery/Traffic Governor and startup housekeeping scheduler.
 * Defers optional startup work and coordinates eco profiles ({@link #ECO_OFF}, {@link #ECO_SMART},
 * {@link #ECO_ULTRA}) across background networking, Cool-Lock UI motion, and {@link ColgramTrafficSaver}.
 */
public final class ColgramOptimizer {

    public static final int ECO_OFF = 0;
    public static final int ECO_SMART = 1;
    public static final int ECO_ULTRA = 2;

    public static final long DECORATIVE_FPS_NORMAL_INTERVAL_MS = 16L;
    public static final long DECORATIVE_FPS_WARM_INTERVAL_MS = 33L;
    public static final long DECORATIVE_FPS_HOT_INTERVAL_MS = 50L;

    private static final String PREFS_NAME = "colgram_optimizer";
    private static final String KEY_ECO_MODE = "eco_mode";
    private static final long MOTION_SNAPSHOT_CACHE_MS = 5_000L;
    private static final long COOL_LOCK_HOUSEKEEPING_DEFER_MS = 3_000L;

    private static final AtomicBoolean started = new AtomicBoolean();
    private static volatile long startupAt = elapsedMs();
    private static volatile Context appContext;
    private static volatile SharedPreferences prefs;
    private static volatile int ecoMode = ECO_SMART;
    private static volatile long cachedMotionSnapshotAtMs = 0L;
    private static volatile long cachedMotionCryoStamp = -1L;
    private static volatile int cachedMotionEcoMode = -1;
    private static volatile boolean cachedMotionHadCtx = false;
    private static volatile boolean cachedMotionRichAllowed = true;
    private static volatile long cachedMotionFrameIntervalMs = DECORATIVE_FPS_NORMAL_INTERVAL_MS;
    private static volatile long cachedDecorativeFrameIntervalMs = DECORATIVE_FPS_NORMAL_INTERVAL_MS;
    private static volatile boolean cachedPauseDecorativeAnimations = false;

    private ColgramOptimizer() {}

    private static long elapsedMs() {
        try {
            return SystemClock.elapsedRealtime();
        } catch (Throwable ignored) {
            return System.currentTimeMillis();
        }
    }

    private static int clampEcoMode(int mode) {
        if (mode < ECO_OFF) return ECO_OFF;
        if (mode > ECO_ULTRA) return ECO_ULTRA;
        return mode;
    }

    public static void init(Context context) {
        if (context == null) return;
        if (appContext == null) {
            Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
            appContext = app;
        }
        ColgramCryoPulse.ensureInitialized(appContext);
        if (prefs != null) return;
        synchronized (ColgramOptimizer.class) {
            if (prefs != null) return;
            Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
            appContext = app;
            SharedPreferences sp = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            if (sp.contains(KEY_ECO_MODE)) {
                ecoMode = clampEcoMode(ColgramConfig.safeGetInt(sp, KEY_ECO_MODE, ECO_SMART));
            } else {
                // First migration: inherit any pre-existing ColgramTrafficSaver preference without recursion.
                ecoMode = clampEcoMode(ColgramTrafficSaver.getMode(app));
            }
            prefs = sp;
        }
    }

    public static int getEcoMode() {
        return ecoMode;
    }

    public static int getEcoMode(Context context) {
        init(context);
        return ecoMode;
    }

    public static void setEcoMode(Context context, int mode) {
        setEcoModeInternal(context, mode, true);
    }

    static void syncEcoModeFromTrafficSaver(Context context, int mode) {
        setEcoModeInternal(context, mode, false);
    }

    private static void setEcoModeInternal(Context context, int mode, boolean syncTrafficSaver) {
        if (context != null) init(context);
        int clamped = clampEcoMode(mode);
        ecoMode = clamped;
        invalidateMotionSnapshot();
        SharedPreferences sp = prefs;
        if (sp != null) {
            sp.edit().putInt(KEY_ECO_MODE, clamped).apply();
        }
        if (syncTrafficSaver) {
            try {
                ColgramTrafficSaver.syncModeFromOptimizer(context, clamped);
            } catch (Throwable ignored) {}
        }
    }

    static boolean shouldThrottleBackgroundWork(int mode, boolean powerThrottled,
                                                boolean screenInteractive, boolean warmOrHotThermal) {
        return mode != ECO_OFF && (powerThrottled || !screenInteractive || warmOrHotThermal);
    }

    /** True when background work (sync, prewarms, probes, housekeeping) should be throttled or deferred. */
    public static boolean shouldThrottleBackgroundWork(Context ctx) {
        return shouldThrottleBackgroundWork(
                getEcoMode(ctx),
                ColgramPowerGuard.shouldThrottle(ctx),
                ColgramPowerGuard.isScreenInteractive(ctx),
                ColgramPowerGuard.isWarmOrHotThermal(ctx) || ColgramPowerGuard.isCoolLockActive(ctx));
    }

    static boolean shouldUseLowPowerUiMotion(int mode, boolean powerSaveMode,
                                             boolean thermalThrottled, boolean warmOrHotThermal) {
        return mode == ECO_ULTRA
                || powerSaveMode
                || thermalThrottled
                || (mode == ECO_SMART && warmOrHotThermal);
    }

    /** True when decorative UI animators, rich blur, and looping wallpapers should step down or pause. */
    public static boolean shouldUseLowPowerUiMotion(Context ctx) {
        return shouldUseLowPowerUiMotion(
                getEcoMode(ctx),
                ColgramPowerGuard.isPowerSaveMode(ctx),
                ColgramPowerGuard.isThermalThrottled(ctx),
                ColgramPowerGuard.isWarmOrHotThermal(ctx) || ColgramPowerGuard.isCoolLockActive(ctx));
    }

    static boolean evaluateRichMotionAllowed(int mode, boolean powerSaveMode,
                                             boolean thermalThrottled, boolean warmOrHotThermal,
                                             boolean deviceIdle) {
        return !deviceIdle && !shouldUseLowPowerUiMotion(mode, powerSaveMode, thermalThrottled, warmOrHotThermal);
    }

    /** Pure Cool-Lock decorative frame pacing policy: 16ms (~60fps) cool, 33ms (~30fps) warm/Cool-Lock, 50ms (~20fps) hot/ultra/powersave/Doze. */
    static long computeRecommendedDecorativeFpsIntervalMs(int mode, boolean powerSaveMode,
                                                          boolean thermalThrottled, boolean warmOrCoolLock,
                                                          boolean deviceIdle) {
        if (mode == ECO_ULTRA || thermalThrottled || powerSaveMode || deviceIdle) {
            return DECORATIVE_FPS_HOT_INTERVAL_MS;
        }
        if (mode == ECO_SMART && warmOrCoolLock) {
            return DECORATIVE_FPS_WARM_INTERVAL_MS;
        }
        return DECORATIVE_FPS_NORMAL_INTERVAL_MS;
    }

    /** Pure Cool-Lock decorative animation pause policy: pauses idle Lottie/blur/ambient shaders under ULTRA, Doze, screen-off, Power Saver, or HOT thermal. */
    static boolean evaluateShouldPauseDecorativeAnimations(int mode, boolean deviceIdle,
                                                           boolean screenInteractive, boolean powerSaveMode,
                                                           boolean thermalThrottled) {
        return mode == ECO_ULTRA || deviceIdle || !screenInteractive || powerSaveMode || thermalThrottled;
    }

    /** Clears the push-driven motion snapshot cache immediately after eco/power/Doze transitions. */
    public static void invalidateMotionSnapshot() {
        cachedMotionSnapshotAtMs = 0L;
        cachedMotionCryoStamp = -1L;
    }

    /**
     * Zero-Binder-IPC per-frame motion gate backed by {@link ColgramCryoPulse}'s lock-free
     * push-updated {@link ColgramCryoPulse.CryoSnapshot} (zero periodic 5s/15s/30s Binder polling).
     * Returns {@code true} when rich UI animations are allowed, {@code false} when power-save,
     * warm/Cool-Lock/hot thermal, Doze/device-idle, or ECO_ULTRA is active.
     */
    public static boolean snapshotMotionState(Context ctx) {
        ColgramCryoPulse.CryoSnapshot snap = ctx != null
                ? ColgramCryoPulse.snapshot(ctx)
                : ColgramCryoPulse.snapshot();
        int mode = getEcoMode(ctx);
        long snapStamp = snap.updatedAtElapsedMs;
        boolean hasCtx = ctx != null;
        if (cachedMotionSnapshotAtMs > 0L
                && cachedMotionCryoStamp == snapStamp
                && cachedMotionEcoMode == mode
                && cachedMotionHadCtx == hasCtx) {
            return cachedMotionRichAllowed;
        }
        boolean powerSave = hasCtx && (snapStamp > 0L ? snap.powerSave : ColgramPowerGuard.isPowerSaveMode(ctx));
        boolean thermalThrottled = snapStamp > 0L
                ? (ColgramPowerGuard.classifyThermalLevel(snap.thermalStatus, snap.tempTenthsC) >= ColgramPowerGuard.THERMAL_HOT)
                : ColgramPowerGuard.isThermalThrottled(ctx);
        boolean warmOrCoolLock = snapStamp > 0L
                ? (ColgramPowerGuard.classifyThermalLevel(snap.thermalStatus, snap.tempTenthsC) >= ColgramPowerGuard.THERMAL_WARM
                        || snap.coolLock)
                : (ColgramPowerGuard.isWarmOrHotThermal(ctx) || ColgramPowerGuard.isCoolLockActive(ctx));
        boolean deviceIdle = hasCtx && (snapStamp > 0L ? snap.deviceIdle : ColgramPowerGuard.isDeviceIdle(ctx));
        boolean screenInteractive = !hasCtx || (snapStamp > 0L ? snap.screenInteractive : ColgramPowerGuard.isScreenInteractive(ctx));

        boolean richAllowed = evaluateRichMotionAllowed(
                mode, powerSave, thermalThrottled, warmOrCoolLock, deviceIdle);
        long decorMs = computeRecommendedDecorativeFpsIntervalMs(
                mode, powerSave, thermalThrottled, warmOrCoolLock, deviceIdle || !screenInteractive);
        boolean pauseDecor = evaluateShouldPauseDecorativeAnimations(
                mode, deviceIdle, screenInteractive, powerSave, thermalThrottled);

        long now = elapsedMs();
        cachedMotionRichAllowed = richAllowed;
        cachedDecorativeFrameIntervalMs = decorMs;
        cachedMotionFrameIntervalMs = richAllowed ? DECORATIVE_FPS_NORMAL_INTERVAL_MS : decorMs;
        cachedPauseDecorativeAnimations = pauseDecor;
        cachedMotionCryoStamp = snapStamp;
        cachedMotionEcoMode = mode;
        cachedMotionHadCtx = hasCtx;
        cachedMotionSnapshotAtMs = now > 0L ? now : 1L;
        return richAllowed;
    }

    /**
     * Recommended decorative animation frame interval (5s zero-IPC cached):
     * 16ms (~60fps) cool normal, 33ms (~30fps) warm/Cool-Lock (>= 36.5 °C), 50ms (~20fps) hot/ultra/powerSave/Doze.
     */
    public static long getRecommendedDecorativeFpsIntervalMs(Context ctx) {
        snapshotMotionState(ctx);
        return cachedDecorativeFrameIntervalMs;
    }

    /**
     * True when non-essential decorative animations (idle Lottie loops, live blur, ambient shaders)
     * should pause completely (ECO_ULTRA, Doze/deviceIdle, screen-off, OS Power Saver, or HOT thermal).
     */
    public static boolean shouldPauseDecorativeAnimations(Context ctx) {
        snapshotMotionState(ctx);
        return cachedPauseDecorativeAnimations;
    }

    /** Cached UI motion frame interval (16ms rich / 33ms warm / 50ms hot-ultra) sharing the 5s motion snapshot TTL. */
    public static long cachedUiMotionFrameIntervalMs(Context ctx) {
        snapshotMotionState(ctx);
        return cachedMotionFrameIntervalMs;
    }

    /** Target UI motion frame interval in milliseconds: 33ms (~30fps) under low-power/warm state, 16ms normal. */
    public static long getUiMotionFrameIntervalMs(Context ctx) {
        return shouldUseLowPowerUiMotion(ctx) ? 33L : 16L;
    }

    static boolean shouldKeepBackgroundNetwork(boolean throttleBgNetwork, boolean alwaysBackgroundEnabled,
                                               boolean hasBots, boolean activeBroadcast) {
        return activeBroadcast || (!throttleBgNetwork && (alwaysBackgroundEnabled || hasBots));
    }

    static boolean shouldThrottleBackgroundNetwork(int mode, boolean powerSaveMode,
                                                   boolean thermalThrottled, boolean deviceIdle,
                                                   boolean screenInteractive) {
        if (mode == ECO_OFF || screenInteractive) {
            return false;
        }
        return powerSaveMode || thermalThrottled || deviceIdle;
    }

    /**
     * True ONLY when background MTProto/bypass network should pause or throttle:
     * true thermal emergency (>= 40.0 C / THERMAL_STATUS_MODERATE+), OS Power Saver, or deep
     * screen-off Doze. Mild warm thermal (38.0-39.9 C) NEVER pauses background network, and
     * screen-ON interactive wake NEVER blocks immediate network resume.
     */
    public static boolean shouldThrottleBackgroundNetwork(Context ctx) {
        return shouldThrottleBackgroundNetwork(
                getEcoMode(ctx),
                ColgramPowerGuard.isPowerSaveMode(ctx),
                ColgramPowerGuard.isThermalThrottled(ctx),
                ColgramPowerGuard.isDeviceIdle(ctx),
                ColgramPowerGuard.isScreenInteractive(ctx));
    }

    /** Whether background network sockets/services should stay active right now. */
    public static boolean shouldKeepBackgroundNetwork(Context ctx, boolean hasBots, boolean activeBroadcast) {
        return shouldKeepBackgroundNetwork(
                shouldThrottleBackgroundNetwork(ctx),
                ColgramConfig.isAlwaysBackgroundEnabled(),
                hasBots,
                activeBroadcast);
    }

    public static void optimizeStartup(Context context) {
        init(context);
        if (context != null && started.compareAndSet(false, true)) {
            startupAt = elapsedMs();
        }
    }

    /** One idle-expiring housekeeping scheduler handles optional startup jobs; no disk or network work runs on the UI. */
    public static void scheduleAfterStartup(Runnable task) {
        if (task == null) return;
        long delayMs = ColgramProxyPolicy.startupDelay(startupAt, elapsedMs());
        Context ctx = appContext;
        ColgramCryoPulse.CryoSnapshot snap = ctx != null ? ColgramCryoPulse.snapshot(ctx) : ColgramCryoPulse.snapshot();
        if (snap.coolLock
                || snap.tier == ColgramCryoPulse.CryoTier.T2_PREDICTIVE_COOL
                || snap.tier == ColgramCryoPulse.CryoTier.T5_CRYO_DEEP_SLEEP
                || (ctx != null && (ColgramPowerGuard.isCoolLockActive(ctx) || ColgramPowerGuard.isWarmOrHotThermal(ctx)))) {
            delayMs += COOL_LOCK_HOUSEKEEPING_DEFER_MS;
        }
        ColgramCryoPulse.getHousekeepingScheduler().schedule(() -> {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                task.run();
            } catch (Throwable failure) {
                Log.w("ColgramOptimizer", "optional housekeeping failed", failure);
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    public static boolean shouldDeferTask() {
        return ColgramProxyPolicy.startupDelay(startupAt, elapsedMs()) > 0;
    }

    /** Clean read-only telemetry summary of live eco profile, thermal °C, charging, and active throttles. */
    public static String buildEcoSummary() {
        return buildEcoSummary(appContext);
    }

    /** Clean read-only telemetry summary using the supplied context (safe with null context on JVM). */
    public static String buildEcoSummary(Context ctx) {
        int mode = getEcoMode(ctx);
        int tempTenths = ColgramPowerGuard.getBatteryTempTenthsC(ctx);
        int thermalLevel = ColgramPowerGuard.getThermalLevel(ctx);
        boolean coolLock = ColgramPowerGuard.isCoolLockActive(ctx);
        int batPct = ColgramPowerGuard.getBatteryPercent(ctx);
        boolean charging = ColgramPowerGuard.isCharging(ctx);
        boolean bgWork = shouldThrottleBackgroundWork(ctx);
        long decorMs = getRecommendedDecorativeFpsIntervalMs(ctx);
        boolean pauseDecor = shouldPauseDecorativeAnimations(ctx);
        boolean bgNet = shouldThrottleBackgroundNetwork(ctx);
        return formatEcoSummary(mode, tempTenths, thermalLevel, coolLock, batPct, charging,
                bgWork, decorMs, pauseDecor, bgNet);
    }

    static String formatEcoSummary(int mode, int tempTenthsC, int thermalLevel, boolean coolLock,
                                   int batteryPercent, boolean charging, boolean throttleBgWork,
                                   long decorativeIntervalMs, boolean pauseDecorative, boolean throttleBgNet) {
        String modeStr = mode == ECO_ULTRA ? "ULTRA" : (mode == ECO_SMART ? "SMART" : "OFF");
        String thermalStr = thermalLevel == ColgramPowerGuard.THERMAL_HOT ? "HOT"
                : (thermalLevel == ColgramPowerGuard.THERMAL_WARM ? "WARM" : "COOL");
        String tempStr = tempTenthsC > 0
                ? String.format(Locale.US, "%.1fC", tempTenthsC / 10.0f)
                : "n/a";
        return String.format(Locale.US,
                "eco=%s temp=%s (%s,coolLock=%s) bat=%d%% chg=%s throttle=[bgWork=%s,uiMotion=%dms,pauseDecor=%s,bgNet=%s]",
                modeStr, tempStr, thermalStr, coolLock ? "on" : "off",
                batteryPercent, charging ? "yes" : "no",
                throttleBgWork ? "on" : "off", decorativeIntervalMs,
                pauseDecorative ? "on" : "off", throttleBgNet ? "on" : "off");
    }

    /** Pure-JVM test reset. */
    public static void resetForTest() {
        appContext = null;
        prefs = null;
        ecoMode = ECO_SMART;
        cachedMotionSnapshotAtMs = 0L;
        cachedMotionCryoStamp = -1L;
        cachedMotionEcoMode = -1;
        cachedMotionHadCtx = false;
        cachedMotionRichAllowed = true;
        cachedMotionFrameIntervalMs = DECORATIVE_FPS_NORMAL_INTERVAL_MS;
        cachedDecorativeFrameIntervalMs = DECORATIVE_FPS_NORMAL_INTERVAL_MS;
        cachedPauseDecorativeAnimations = false;
        started.set(false);
    }
}
