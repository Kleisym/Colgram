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
    private static volatile boolean coolLockLatched = false;
    private static final AtomicBoolean powerSaveReceiverRegistered = new AtomicBoolean(false);
    private static final AtomicBoolean deviceIdleReceiverRegistered = new AtomicBoolean(false);
    private static final AtomicBoolean screenStateReceiverRegistered = new AtomicBoolean(false);
    private static final AtomicBoolean powerConnectionReceiverRegistered = new AtomicBoolean(false);

    private ColgramPowerGuard() {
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
        if (powerConnectionReceiverRegistered.get()) return;
        Context app = context.getApplicationContext();
        if (app == null || !powerConnectionReceiverRegistered.compareAndSet(false, true)) {
            return;
        }
        try {
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent intent) {
                    String action = intent != null ? intent.getAction() : null;
                    if (Intent.ACTION_POWER_CONNECTED.equals(action)) {
                        cachedCharging = true;
                    } else if (Intent.ACTION_POWER_DISCONNECTED.equals(action)) {
                        cachedCharging = false;
                    }
                    cachedBatteryUpdatedAtMs = 0L;
                    ColgramOptimizer.invalidateMotionSnapshot();
                }
            };
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_POWER_CONNECTED);
            filter.addAction(Intent.ACTION_POWER_DISCONNECTED);
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                app.registerReceiver(receiver, filter);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void updateCoolLockLatch(int thermalStatus, int tempTenthsC) {
        boolean prev = coolLockLatched;
        boolean next = evaluateCoolLock(prev, thermalStatus, tempTenthsC);
        if (next != prev) {
            coolLockLatched = next;
            ColgramOptimizer.invalidateMotionSnapshot();
        }
    }

    private static void refreshBatterySnapshotIfNeeded(Context context) {
        if (context == null) return;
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
        if (screenStateReceiverRegistered.get()) return;
        Context app = context.getApplicationContext();
        if (app == null || !screenStateReceiverRegistered.compareAndSet(false, true)) {
            return;
        }
        try {
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent intent) {
                    String action = intent != null ? intent.getAction() : null;
                    if (Intent.ACTION_SCREEN_ON.equals(action)) {
                        cachedScreenInteractive = true;
                        long now = elapsedMs();
                        cachedScreenInteractiveUpdatedAtMs = now > 0L ? now : 1L;
                        ColgramOptimizer.invalidateMotionSnapshot();
                    } else if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                        cachedScreenInteractive = false;
                        long now = elapsedMs();
                        cachedScreenInteractiveUpdatedAtMs = now > 0L ? now : 1L;
                        ColgramOptimizer.invalidateMotionSnapshot();
                    } else {
                        invalidateScreenInteractiveCache();
                    }
                }
            };
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                app.registerReceiver(receiver, filter);
            }
        } catch (Throwable ignored) {
        }
    }

    /** True when the device display is currently on / user-interactive (cached for 15s + broadcast-updated). */
    public static boolean isScreenInteractive(Context context) {
        if (context == null) return true;
        long now = elapsedMs();
        long prev = cachedScreenInteractiveUpdatedAtMs;
        if (prev > 0L && now - prev >= 0L && now - prev < SCREEN_INTERACTIVE_CACHE_MS) {
            return cachedScreenInteractive;
        }
        registerScreenStateReceiverOnce(context);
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
        if (deviceIdleReceiverRegistered.get() || Build.VERSION.SDK_INT < 23) return;
        Context app = context.getApplicationContext();
        if (app == null || !deviceIdleReceiverRegistered.compareAndSet(false, true)) {
            return;
        }
        try {
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent intent) {
                    invalidateDeviceIdleCache();
                }
            };
            IntentFilter filter = new IntentFilter(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED);
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                app.registerReceiver(receiver, filter);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void registerPowerSaveReceiverOnce(Context context) {
        if (powerSaveReceiverRegistered.get() || Build.VERSION.SDK_INT < 21) return;
        Context app = context.getApplicationContext();
        if (app == null || !powerSaveReceiverRegistered.compareAndSet(false, true)) {
            return;
        }
        try {
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent intent) {
                    invalidatePowerSaveCache();
                }
            };
            IntentFilter filter = new IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                app.registerReceiver(receiver, filter);
            }
        } catch (Throwable ignored) {
        }
    }

    /** True when Android's system Battery Saver mode is enabled (cached for 15s + broadcast-invalidated). */
    public static boolean isPowerSaveMode(Context context) {
        if (context == null || Build.VERSION.SDK_INT < 21) return false;
        long now = elapsedMs();
        long prev = cachedPowerSaveUpdatedAtMs;
        if (prev > 0L && now - prev >= 0L && now - prev < POWER_SAVE_CACHE_MS) {
            return cachedPowerSaveMode;
        }
        registerPowerSaveReceiverOnce(context);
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

    /** True when Doze / deep device idle mode is active (cached for 15s + broadcast-invalidated). */
    public static boolean isDeviceIdle(Context context) {
        if (context == null || Build.VERSION.SDK_INT < 23) return false;
        long now = elapsedMs();
        long prev = cachedDeviceIdleUpdatedAtMs;
        if (prev > 0L && now - prev >= 0L && now - prev < DEVICE_IDLE_CACHE_MS) {
            return cachedDeviceIdle;
        }
        registerDeviceIdleReceiverOnce(context);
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

    /** True when background loops should throttle (Power Saver, hot thermal, Doze, or <=20% on battery). */
    public static boolean shouldThrottle(Context context) {
        if (context == null) return false;
        if (isPowerSaveMode(context) || isThermalThrottled(context) || isDeviceIdle(context)) {
            return true;
        }
        refreshBatterySnapshotIfNeeded(context);
        if (cachedCharging) return false;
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
        cachedThermalUpdatedAtMs = stamp;
        cachedPowerSaveMode = powerSave;
        cachedPowerSaveUpdatedAtMs = stamp;
        cachedDeviceIdle = deviceIdle;
        cachedDeviceIdleUpdatedAtMs = stamp;
        cachedScreenInteractive = screenInteractive;
        cachedScreenInteractiveUpdatedAtMs = stamp;
        coolLockLatched = evaluateCoolLock(coolLockLatched, thermalStatus, tempTenthsC);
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
        cachedScreenInteractiveUpdatedAtMs = 0L;
        cachedScreenInteractive = true;
        cachedThermalUpdatedAtMs = 0L;
        cachedThermalStatus = 0;
        coolLockLatched = false;
        ColgramOptimizer.invalidateMotionSnapshot();
    }
}
