package org.colgram.core;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Battery-, screen-, and Doze-aware eco governor for Colgram's 24/7 background engine.
 *
 * Keeps Colgram alive continuously on any Android OEM (MIUI, HyperOS, OneUI, ColorOS, EMUI, AOSP)
 * while stretching background housekeeping intervals when the screen is off or battery is low so
 * CPU & radio wakeups stay near zero.
 */
public final class ColgramPowerGuard {

    public static final int THERMAL_COOL = 0;
    public static final int THERMAL_WARM = 1;
    public static final int THERMAL_HOT = 2;

    /** Proactive Cool-Lock UI/housekeeping thermal hysteresis thresholds (tenths of °C). */
    public static final int COOL_LOCK_ENTER_TEMP_TENTHS_C = 365;
    public static final int COOL_LOCK_EXIT_TEMP_TENTHS_C = 350;

    private static final int THROTTLE_BELOW_PERCENT = 20;
    private static final int WARM_TEMP_TENTHS_C = 380;
    private static final int HOT_TEMP_TENTHS_C = 400;
    private static final long BATTERY_CACHE_MS = 15_000L;
    private static final long BATTERY_IDLE_COOL_CACHE_MS = 30_000L;
    private static final long POWER_SAVE_CACHE_MS = 15_000L;
    private static final long DEVICE_IDLE_CACHE_MS = 15_000L;
    private static final long SCREEN_INTERACTIVE_CACHE_MS = 15_000L;
    private static final long THERMAL_CACHE_MS = 5_000L;
    private static final long THERMAL_COOL_CACHE_MS = 10_000L;
    private static final long THERMAL_SCREEN_OFF_CACHE_MS = 20_000L;

    private static volatile IntentFilter batteryChangedFilter;
    private static volatile long cachedBatteryUpdatedAtMs = 0L;
    private static volatile boolean cachedCharging = false;
    private static volatile int cachedBatteryPercent = 100;
    private static volatile int cachedTempTenthsC = 0;

    private static volatile long cachedPowerSaveUpdatedAtMs = 0L;
    private static volatile boolean cachedPowerSaveMode = false;
    private static volatile long cachedDeviceIdleUpdatedAtMs = 0L;
    private static volatile boolean cachedDeviceIdle = false;
    private static volatile long cachedScreenInteractiveUpdatedAtMs = 0L;
    private static volatile boolean cachedScreenInteractive = true;
    private static volatile long cachedThermalUpdatedAtMs = 0L;
    private static volatile int cachedThermalStatus = 0;
    private static volatile float cachedThermalHeadroom10s = Float.NaN;
    private static volatile boolean cachedLightDeviceIdle = false;
    private static volatile boolean coolLockLatched = false;
    private static final AtomicBoolean powerSaveReceiverRegistered = new AtomicBoolean(false);
    private static final AtomicBoolean deviceIdleReceiverRegistered = new AtomicBoolean(false);
    private static final AtomicBoolean screenStateReceiverRegistered = new AtomicBoolean(false);
    private static final AtomicBoolean powerConnectionReceiverRegistered = new AtomicBoolean(false);

    private ColgramPowerGuard() {
    }

    /** Push callback invoked by {@link ColgramCryoPulse} whenever OS power/thermal/screen state updates. */
    static void syncFromCryoPulse(ColgramCryoPulse.CryoSnapshot snap) {
        if (snap == null) return;
        long stamp = snap.updatedAtElapsedMs > 0L ? snap.updatedAtElapsedMs : 1L;
        cachedCharging = snap.charging;
        cachedBatteryPercent = snap.batteryPercent;
        cachedTempTenthsC = snap.tempTenthsC;
        cachedBatteryUpdatedAtMs = stamp;
        cachedThermalStatus = snap.thermalStatus;
        cachedThermalHeadroom10s = snap.thermalHeadroom10s;
        cachedThermalUpdatedAtMs = stamp;
        cachedPowerSaveMode = snap.powerSave;
        cachedPowerSaveUpdatedAtMs = stamp;
        cachedDeviceIdle = snap.deviceIdle;
        cachedDeviceIdleUpdatedAtMs = stamp;
        cachedLightDeviceIdle = snap.lightDeviceIdle;
        cachedScreenInteractive = snap.screenInteractive;
        cachedScreenInteractiveUpdatedAtMs = stamp;
        coolLockLatched = snap.coolLock;
    }

    private static boolean isMainThreadSafe() {
        try {
            android.os.Looper main = android.os.Looper.getMainLooper();
            return main != null && Thread.currentThread() == main.getThread();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static IntentFilter getBatteryChangedFilter() {
        IntentFilter f = batteryChangedFilter;
        if (f == null) {
            f = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            batteryChangedFilter = f;
        }
        return f;
    }

    private static long elapsedMs() {
        try {
            return SystemClock.elapsedRealtime();
        } catch (Throwable ignored) {
            return System.currentTimeMillis();
        }
    }

    private static void registerPowerConnectionReceiverOnce(Context context) {
        if (context == null) return;
        ColgramCryoPulse.ensureInitialized(context);
        powerConnectionReceiverRegistered.set(true);
    }

    private static void updateCoolLockLatch(int thermalStatus, int tempTenthsC) {
        boolean prev = coolLockLatched;
        boolean next = ColgramCryoPulse.evaluateCoolLock(
                prev, thermalStatus, tempTenthsC, cachedCharging, cachedThermalHeadroom10s);
        if (next != prev) {
            coolLockLatched = next;
            ColgramOptimizer.invalidateMotionSnapshot();
        }
    }

    private static void refreshBatterySnapshotIfNeeded(Context context) {
        if (context == null) return;
        ColgramCryoPulse.ensureInitialized(context);
        ColgramCryoPulse.CryoSnapshot snap = ColgramCryoPulse.snapshot();
        if (snap.updatedAtElapsedMs > 0L) {
            syncFromCryoPulse(snap);
            return;
        }
        if (isMainThreadSafe()) {
            // Never perform synchronous sticky-broadcast Binder IPC on the UI thread.
            return;
        }
        long now = elapsedMs();
        long prev = cachedBatteryUpdatedAtMs;
        long ttl = (!cachedScreenInteractive && !coolLockLatched && !cachedCharging
                && cachedTempTenthsC < COOL_LOCK_ENTER_TEMP_TENTHS_C)
                ? BATTERY_IDLE_COOL_CACHE_MS
                : BATTERY_CACHE_MS;
        if (prev > 0L && now - prev >= 0L && now - prev < ttl) {
            return;
        }
        registerPowerConnectionReceiverOnce(context);
        try {
            Intent battery = context.registerReceiver(null, getBatteryChangedFilter());
            if (battery == null) return;
            int status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            int plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            cachedCharging = status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL
                    || plugged != 0;
            cachedBatteryPercent = (level >= 0 && scale > 0) ? (level * 100 / scale) : 100;
            cachedTempTenthsC = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
            cachedBatteryUpdatedAtMs = now > 0L ? now : 1L;
            updateCoolLockLatch(cachedThermalStatus, cachedTempTenthsC);
        } catch (Throwable ignored) {}
    }

    /** Clears cached screen interactive state so the next {@link #isScreenInteractive(Context)} call refreshes immediately. */
    public static void invalidateScreenInteractiveCache() {
        cachedScreenInteractiveUpdatedAtMs = 0L;
        ColgramOptimizer.invalidateMotionSnapshot();
    }

    private static void registerScreenStateReceiverOnce(Context context) {
        if (context == null) return;
        ColgramCryoPulse.ensureInitialized(context);
        screenStateReceiverRegistered.set(true);
    }

    /** True when the device display is currently on / user-interactive (push-driven via CryoPulse, 0 UI IPC). */
    public static boolean isScreenInteractive(Context context) {
        if (context == null) return true;
        long now = elapsedMs();
        long prev = cachedScreenInteractiveUpdatedAtMs;
        if (prev > 0L && now >= prev && (!isPowerReceiverFallbackNeeded() || (now - prev) < SCREEN_INTERACTIVE_CACHE_MS)) {
            // Once seeded by CryoPulse or prior read, trust broadcast-driven cache without polling Binder.
            return cachedScreenInteractive;
        }
        if (isMainThreadSafe()) {
            ColgramCryoPulse.ensureInitialized(context);
            return cachedScreenInteractive;
        }
        registerScreenStateReceiverOnce(context);
        if (cachedScreenInteractiveUpdatedAtMs > 0L) {
            return cachedScreenInteractive;
        }
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            boolean interactive = pm == null || (Build.VERSION.SDK_INT >= 20 ? pm.isInteractive() : pm.isScreenOn());
            cachedScreenInteractive = interactive;
            cachedScreenInteractiveUpdatedAtMs = now > 0L ? now : 1L;
            return interactive;
        } catch (Throwable t) {
            return cachedScreenInteractive;
        }
    }

    /** Clears cached Battery Saver state so the next {@link #isPowerSaveMode(Context)} call refreshes immediately. */
    public static void invalidatePowerSaveCache() {
        cachedPowerSaveUpdatedAtMs = 0L;
        ColgramOptimizer.invalidateMotionSnapshot();
    }

    /** Clears cached Doze / device idle state so the next {@link #isDeviceIdle(Context)} call refreshes immediately. */
    public static void invalidateDeviceIdleCache() {
        cachedDeviceIdleUpdatedAtMs = 0L;
        ColgramOptimizer.invalidateMotionSnapshot();
    }

    private static void registerDeviceIdleReceiverOnce(Context context) {
        if (context == null || Build.VERSION.SDK_INT < 23) return;
        ColgramCryoPulse.ensureInitialized(context);
        deviceIdleReceiverRegistered.set(true);
    }

    private static void registerPowerSaveReceiverOnce(Context context) {
        if (context == null || Build.VERSION.SDK_INT < 21) return;
        ColgramCryoPulse.ensureInitialized(context);
        powerSaveReceiverRegistered.set(true);
    }

    private static boolean isPowerReceiverFallbackNeeded() {
        return !ColgramCryoPulse.isReceiverRegistered();
    }

    /** True when Android's system Battery Saver mode is enabled (push-driven via CryoPulse, 0 UI IPC). */
    public static boolean isPowerSaveMode(Context context) {
        if (context == null || Build.VERSION.SDK_INT < 21) return false;
        long now = elapsedMs();
        long prev = cachedPowerSaveUpdatedAtMs;
        if (prev > 0L && now >= prev && (!isPowerReceiverFallbackNeeded() || (now - prev) < POWER_SAVE_CACHE_MS)) {
            return cachedPowerSaveMode;
        }
        if (isMainThreadSafe()) {
            ColgramCryoPulse.ensureInitialized(context);
            return cachedPowerSaveMode;
        }
        registerPowerSaveReceiverOnce(context);
        if (cachedPowerSaveUpdatedAtMs > 0L && !isPowerReceiverFallbackNeeded()) {
            return cachedPowerSaveMode;
        }
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            boolean mode = pm != null && pm.isPowerSaveMode();
            cachedPowerSaveMode = mode;
            cachedPowerSaveUpdatedAtMs = now > 0L ? now : 1L;
            return mode;
        } catch (Throwable t) {
            return cachedPowerSaveMode;
        }
    }

    /** True when Doze / deep device idle mode is active (push-driven via CryoPulse, 0 UI IPC). */
    public static boolean isDeviceIdle(Context context) {
        if (context == null || Build.VERSION.SDK_INT < 23) return false;
        long now = elapsedMs();
        long prev = cachedDeviceIdleUpdatedAtMs;
        if (prev > 0L && now >= prev && (!isPowerReceiverFallbackNeeded() || (now - prev) < DEVICE_IDLE_CACHE_MS)) {
            return cachedDeviceIdle;
        }
        if (isMainThreadSafe()) {
            ColgramCryoPulse.ensureInitialized(context);
            return cachedDeviceIdle;
        }
        registerDeviceIdleReceiverOnce(context);
        if (cachedDeviceIdleUpdatedAtMs > 0L && !isPowerReceiverFallbackNeeded()) {
            return cachedDeviceIdle;
        }
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            boolean idle = pm != null && pm.isDeviceIdleMode();
            cachedDeviceIdle = idle;
            cachedDeviceIdleUpdatedAtMs = now > 0L ? now : 1L;
            return idle;
        } catch (Throwable t) {
            return cachedDeviceIdle;
        }
    }

    /** True when API 33+ Light-Doze (pocket idle) is active. */
    public static boolean isLightDeviceIdle(Context context) {
        if (context != null) {
            ColgramCryoPulse.ensureInitialized(context);
        }
        return cachedLightDeviceIdle;
    }

    /** Cached API 30+ predictive thermal headroom(10s) or NaN when unavailable/screen-off. */
    public static float getThermalHeadroom10s(Context context) {
        if (context != null) {
            return ColgramCryoPulse.snapshot(context).thermalHeadroom10s;
        }
        return cachedThermalHeadroom10s;
    }

    /** True when the user has granted "Unrestricted / Ignore battery optimizations" to Colgram. */
    public static boolean isBatteryExemptionGranted(Context context) {
        if (context == null) return false;
        if (Build.VERSION.SDK_INT < 23) return true;
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(context.getPackageName());
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Clean no-op: Colgram never displays unsolicited startup battery-optimization popups.
     * Battery exemption remains strictly manual from Settings.
     */
    public static void offerBatteryExemptionOnce(Context context) {
        // Deliberately no-op to enforce zero-nag startup policy.
    }

    /** True when the device is currently plugged into AC, USB, or wireless charging. */
    public static boolean isCharging(Context context) {
        if (context != null) {
            refreshBatterySnapshotIfNeeded(context);
        }
        return cachedCharging;
    }

    /** Cached battery temperature in tenths of °C (e.g. 365 == 36.5 °C), or 0 when unavailable. */
    public static int getBatteryTempTenthsC(Context context) {
        if (context != null) {
            refreshBatterySnapshotIfNeeded(context);
        }
        return cachedTempTenthsC;
    }

    /** Cached battery temperature in °C (e.g. 36.5f), or 0.0f when unavailable. */
    public static float getBatteryTempCelsius(Context context) {
        return getBatteryTempTenthsC(context) / 10.0f;
    }

    /** Cached battery percentage [0..100] (100 when unknown/null context). */
    public static int getBatteryPercent(Context context) {
        if (context != null) {
            refreshBatterySnapshotIfNeeded(context);
        }
        return cachedBatteryPercent;
    }

    /** Cached Android thermal status (0 == NONE, 1 == LIGHT, 2 == MODERATE, ...). */
    public static int getCachedThermalStatus(Context context) {
        if (context != null) {
            return refreshThermalStatusIfNeeded(context);
        }
        return cachedThermalStatus;
    }

    /** Classifies Android thermal status and battery temperature (in tenths of °C) into COOL/WARM/HOT. */
    static int classifyThermalLevel(int thermalStatus, int tempTenthsC) {
        if (thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE || tempTenthsC >= HOT_TEMP_TENTHS_C) {
            return THERMAL_HOT;
        }
        if (thermalStatus >= PowerManager.THERMAL_STATUS_LIGHT || tempTenthsC >= WARM_TEMP_TENTHS_C) {
            return THERMAL_WARM;
        }
        return THERMAL_COOL;
    }

    /**
     * Pure hysteresis evaluator for the Cool-Lock UI/housekeeping thermal governor:
     * enters at >= 36.5 °C ({@link #COOL_LOCK_ENTER_TEMP_TENTHS_C}) or {@code THERMAL_STATUS_LIGHT}+
     * and stays latched until temperature cools to <= 35.0 °C ({@link #COOL_LOCK_EXIT_TEMP_TENTHS_C})
     * with {@code thermalStatus == NONE} so decorative animation throttling never flaps.
     */
    static boolean evaluateCoolLock(boolean previouslyLatched, int thermalStatus, int tempTenthsC) {
        if (thermalStatus >= PowerManager.THERMAL_STATUS_LIGHT
                || tempTenthsC >= COOL_LOCK_ENTER_TEMP_TENTHS_C) {
            return true;
        }
        return previouslyLatched && tempTenthsC > COOL_LOCK_EXIT_TEMP_TENTHS_C;
    }

    private static int refreshThermalStatusIfNeeded(Context context) {
        if (context == null || Build.VERSION.SDK_INT < 29) {
            return cachedThermalStatus;
        }
        ColgramCryoPulse.CryoSnapshot snap = ColgramCryoPulse.snapshot(context);
        if (snap.updatedAtElapsedMs > 0L) {
            syncFromCryoPulse(snap);
            return cachedThermalStatus;
        }
        if (isMainThreadSafe()) {
            return cachedThermalStatus;
        }
        long now = elapsedMs();
        long prev = cachedThermalUpdatedAtMs;
        long ttl = !cachedScreenInteractive
                ? THERMAL_SCREEN_OFF_CACHE_MS
                : ((coolLockLatched || cachedThermalStatus >= PowerManager.THERMAL_STATUS_LIGHT
                        || cachedTempTenthsC >= COOL_LOCK_ENTER_TEMP_TENTHS_C)
                        ? THERMAL_CACHE_MS
                        : THERMAL_COOL_CACHE_MS);
        if (prev > 0L && now - prev >= 0L && now - prev < ttl) {
            return cachedThermalStatus;
        }
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            int status = pm != null ? pm.getCurrentThermalStatus() : 0;
            cachedThermalStatus = status;
            cachedThermalUpdatedAtMs = now > 0L ? now : 1L;
            updateCoolLockLatch(status, cachedTempTenthsC);
            return status;
        } catch (Throwable ignored) {
            return cachedThermalStatus;
        }
    }

    /**
     * Returns {@link #THERMAL_COOL}, {@link #THERMAL_WARM} (>= 38.0 C or THERMAL_STATUS_LIGHT),
     * or {@link #THERMAL_HOT} (>= 40.0 C or THERMAL_STATUS_MODERATE+).
     */
    public static int getThermalLevel(Context context) {
        if (context == null) {
            return classifyThermalLevel(cachedThermalStatus, cachedTempTenthsC);
        }
        int status = refreshThermalStatusIfNeeded(context);
        refreshBatterySnapshotIfNeeded(context);
        return classifyThermalLevel(status, cachedTempTenthsC);
    }

    /**
     * True when proactive Cool-Lock thermal protection is active (battery >= 36.5 °C or
     * THERMAL_STATUS_LIGHT+, latched with hysteresis down to <= 35.0 °C). Smoothly steps down
     * decorative animations and defers non-essential housekeeping/backups without ever pausing
     * live Telegram message delivery.
     */
    public static boolean isCoolLockActive(Context context) {
        if (context == null) {
            return coolLockLatched;
        }
        int status = refreshThermalStatusIfNeeded(context);
        refreshBatterySnapshotIfNeeded(context);
        updateCoolLockLatch(status, cachedTempTenthsC);
        return coolLockLatched;
    }

    /** True when the device is warm or hot (>= 38.0 C or THERMAL_STATUS_LIGHT+). */
    public static boolean isWarmOrHotThermal(Context context) {
        return getThermalLevel(context) >= THERMAL_WARM;
    }

    /**
     * True when the device is under thermal pressure (Android 10+ THERMAL_STATUS_MODERATE or higher,
     * or battery temperature >= 40.0 C), so CPU-heavy background work like image transcoding should pause.
     */
    public static boolean isThermalThrottled(Context context) {
        return getThermalLevel(context) >= THERMAL_HOT;
    }

    static boolean evaluateShouldThrottle(boolean powerSave, boolean thermalThrottled,
                                          boolean deviceIdle, boolean charging, int batteryPercent) {
        if (powerSave || thermalThrottled || deviceIdle) return true;
        if (charging) return false;
        return batteryPercent <= THROTTLE_BELOW_PERCENT;
    }

    static boolean evaluateShouldThrottleNetwork(boolean powerSave, boolean thermalThrottled,
                                                 boolean deviceIdle, boolean screenInteractive) {
        if (screenInteractive) return false;
        return powerSave || thermalThrottled || deviceIdle;
    }

    /**
     * True when background network should pause/throttle: ONLY on OS Power Saver, thermal emergency
     * (>= 40.0 C / THERMAL_STATUS_MODERATE+), or deep screen-off Doze. Never throttles on warm
     * thermal (38.0-39.9 C), and NEVER blocks immediate network resume on screen-ON interactive wake.
     */
    public static boolean shouldThrottleNetwork(Context context) {
        if (context == null) return false;
        return evaluateShouldThrottleNetwork(
                isPowerSaveMode(context),
                isThermalThrottled(context),
                isDeviceIdle(context),
                isScreenInteractive(context));
    }

    /** True when background loops should throttle (Power Saver, hot thermal, Doze, fast-charge heat >=37C, or <=20% on battery). */
    public static boolean shouldThrottle(Context context) {
        if (context == null) return false;
        if (isPowerSaveMode(context) || isThermalThrottled(context) || isDeviceIdle(context)) {
            return true;
        }
        refreshBatterySnapshotIfNeeded(context);
        if (cachedCharging) {
            return cachedTempTenthsC >= ColgramCryoPulse.FAST_CHARGE_COOL_LOCK_TEMP_TENTHS_C;
        }
        return cachedBatteryPercent <= THROTTLE_BELOW_PERCENT;
    }

    /**
     * Adaptive eco multiplier for periodic background heartbeats:
     * - 1x (60s) when screen is ON and battery/thermals are healthy
     * - 4x (4m) when proactive Cool-Lock (>= 36.5 C with hysteresis) is active
     * - 5x (5m) when screen is OFF (pocket/idle; native MTProto socket stays connected in kernel)
     * - 6x (6m) when the device is warm (>= 38.0 C or THERMAL_STATUS_LIGHT)
     * - 8x (8m) when Power Saver, Doze, hot thermal (>= 40.0 C), or low battery (<= 20%) is active
     */
    public static int intervalFactor(Context context) {
        if (shouldThrottle(context)) {
            return 8;
        }
        if (isWarmOrHotThermal(context)) {
            return 6;
        }
        if (!isScreenInteractive(context)) {
            return 5;
        }
        if (isCoolLockActive(context)) {
            return 4;
        }
        return 1;
    }

    /** Pure-JVM test helper seeding cached battery/power/thermal snapshot without Android Binder IPC. */
    static void seedSnapshotForTest(boolean charging, int batteryPercent, int tempTenthsC,
                                    int thermalStatus, boolean powerSave, boolean deviceIdle,
                                    boolean screenInteractive) {
        long now = elapsedMs();
        long stamp = now > 0L ? now : 1L;
        cachedCharging = charging;
        cachedBatteryPercent = batteryPercent;
        cachedTempTenthsC = tempTenthsC;
        cachedBatteryUpdatedAtMs = stamp;
        cachedThermalStatus = thermalStatus;
        cachedThermalHeadroom10s = Float.NaN;
        cachedThermalUpdatedAtMs = stamp;
        cachedPowerSaveMode = powerSave;
        cachedPowerSaveUpdatedAtMs = stamp;
        cachedDeviceIdle = deviceIdle;
        cachedDeviceIdleUpdatedAtMs = stamp;
        cachedLightDeviceIdle = false;
        cachedScreenInteractive = screenInteractive;
        cachedScreenInteractiveUpdatedAtMs = stamp;
        coolLockLatched = ColgramCryoPulse.evaluateCoolLock(
                coolLockLatched, thermalStatus, tempTenthsC, charging, Float.NaN);
        ColgramCryoPulse.publishState(
                charging, batteryPercent, tempTenthsC, thermalStatus, Float.NaN,
                powerSave, deviceIdle, false, screenInteractive, ColgramUiBridge.isAppInForeground());
        ColgramOptimizer.invalidateMotionSnapshot();
    }

    /** Pure-JVM test reset for cached power/thermal snapshots. */
    public static void resetForTest() {
        cachedBatteryUpdatedAtMs = 0L;
        cachedCharging = false;
        cachedBatteryPercent = 100;
        cachedTempTenthsC = 0;
        cachedPowerSaveUpdatedAtMs = 0L;
        cachedPowerSaveMode = false;
        cachedDeviceIdleUpdatedAtMs = 0L;
        cachedDeviceIdle = false;
        cachedLightDeviceIdle = false;
        cachedScreenInteractiveUpdatedAtMs = 0L;
        cachedScreenInteractive = true;
        cachedThermalUpdatedAtMs = 0L;
        cachedThermalStatus = 0;
        cachedThermalHeadroom10s = Float.NaN;
        coolLockLatched = false;
        ColgramCryoPulse.resetForTest();
        ColgramOptimizer.invalidateMotionSnapshot();
    }
}
