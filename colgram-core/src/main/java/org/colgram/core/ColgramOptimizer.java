package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Unified Adaptive Thermal/Battery/Traffic Governor and startup housekeeping scheduler.
 * Defers optional startup work and coordinates eco profiles ({@link #ECO_OFF}, {@link #ECO_SMART},
 * {@link #ECO_ULTRA}) across background networking, UI motion, and {@link ColgramTrafficSaver}.
 */
public final class ColgramOptimizer {

    public static final int ECO_OFF = 0;
    public static final int ECO_SMART = 1;
    public static final int ECO_ULTRA = 2;

    private static final String PREFS_NAME = "colgram_optimizer";
    private static final String KEY_ECO_MODE = "eco_mode";
    private static final long MOTION_SNAPSHOT_CACHE_MS = 5_000L;

    private static final AtomicBoolean started = new AtomicBoolean();
    private static volatile long startupAt = elapsedMs();
    private static volatile SharedPreferences prefs;
    private static volatile int ecoMode = ECO_SMART;
    private static volatile long cachedMotionSnapshotAtMs = 0L;
    private static volatile boolean cachedMotionRichAllowed = true;
    private static volatile long cachedMotionFrameIntervalMs = 16L;
    private static final ScheduledExecutorService housekeeping = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "colgram-housekeeping");
        thread.setDaemon(true);
        return thread;
    });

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
        if (context == null || prefs != null) return;
        synchronized (ColgramOptimizer.class) {
            if (prefs != null) return;
            Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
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

    /** True when background work (sync, prewarms, probes) should be throttled or deferred. */
    public static boolean shouldThrottleBackgroundWork(Context ctx) {
        return shouldThrottleBackgroundWork(
                getEcoMode(ctx),
                ColgramPowerGuard.shouldThrottle(ctx),
                ColgramPowerGuard.isScreenInteractive(ctx),
                ColgramPowerGuard.isWarmOrHotThermal(ctx));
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
                ColgramPowerGuard.isWarmOrHotThermal(ctx));
    }

    static boolean evaluateRichMotionAllowed(int mode, boolean powerSaveMode,
                                             boolean thermalThrottled, boolean warmOrHotThermal,
                                             boolean deviceIdle) {
        return !deviceIdle && !shouldUseLowPowerUiMotion(mode, powerSaveMode, thermalThrottled, warmOrHotThermal);
    }

    /** Clears the 5s motion snapshot cache immediately after eco/power/Doze transitions. */
    public static void invalidateMotionSnapshot() {
        cachedMotionSnapshotAtMs = 0L;
    }

    /**
     * Zero-Binder-IPC per-frame motion gate cached with a 5s volatile TTL.
     * Returns {@code true} when rich UI animations are allowed, {@code false} when power-save,
     * warm/hot thermal, Doze/device-idle, or ECO_ULTRA is active.
     */
    public static boolean snapshotMotionState(Context ctx) {
        long now = elapsedMs();
        long prev = cachedMotionSnapshotAtMs;
        if (prev > 0L && now >= prev && (now - prev) < MOTION_SNAPSHOT_CACHE_MS) {
            return cachedMotionRichAllowed;
        }
        int mode = getEcoMode(ctx);
        boolean richAllowed = evaluateRichMotionAllowed(
                mode,
                ctx != null && ColgramPowerGuard.isPowerSaveMode(ctx),
                ctx != null && ColgramPowerGuard.isThermalThrottled(ctx),
                ctx != null && ColgramPowerGuard.isWarmOrHotThermal(ctx),
                ctx != null && ColgramPowerGuard.isDeviceIdle(ctx));
        cachedMotionRichAllowed = richAllowed;
        cachedMotionFrameIntervalMs = richAllowed ? 16L : 33L;
        cachedMotionSnapshotAtMs = now > 0L ? now : 1L;
        return richAllowed;
    }

    /** Cached UI motion frame interval (16ms rich / 33ms low-power) sharing the 5s motion snapshot TTL. */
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

    /** One bounded worker handles optional startup jobs; no disk or network work runs on the UI. */
    public static void scheduleAfterStartup(Runnable task) {
        if (task == null) return;
        housekeeping.schedule(() -> {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                task.run();
            } catch (Throwable failure) {
                Log.w("ColgramOptimizer", "optional housekeeping failed", failure);
            }
        }, ColgramProxyPolicy.startupDelay(startupAt, elapsedMs()), TimeUnit.MILLISECONDS);
    }

    public static boolean shouldDeferTask() {
        return ColgramProxyPolicy.startupDelay(startupAt, elapsedMs()) > 0;
    }

    /** Pure-JVM test reset. */
    public static void resetForTest() {
        prefs = null;
        ecoMode = ECO_SMART;
        cachedMotionSnapshotAtMs = 0L;
        cachedMotionRichAllowed = true;
        cachedMotionFrameIntervalMs = 16L;
        started.set(false);
    }
}
