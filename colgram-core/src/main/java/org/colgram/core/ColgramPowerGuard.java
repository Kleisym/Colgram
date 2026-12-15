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

    private static final int THROTTLE_BELOW_PERCENT = 20;
    private static final int WARM_TEMP_TENTHS_C = 380;
    private static final int HOT_TEMP_TENTHS_C = 400;
    private static final long BATTERY_CACHE_MS = 15_000L;
    private static final long POWER_SAVE_CACHE_MS = 15_000L;
    private static final long THERMAL_CACHE_MS = 5_000L;

    private static volatile long cachedBatteryUpdatedAtMs = 0L;
    private static volatile boolean cachedCharging = false;
    private static volatile int cachedBatteryPercent = 100;
    private static volatile int cachedTempTenthsC = 0;

    private static volatile long cachedPowerSaveUpdatedAtMs = 0L;
    private static volatile boolean cachedPowerSaveMode = false;
    private static volatile long cachedThermalUpdatedAtMs = 0L;
    private static volatile int cachedThermalStatus = 0;
    private static final AtomicBoolean powerSaveReceiverRegistered = new AtomicBoolean(false);

    private ColgramPowerGuard() {
    }

    private static long elapsedMs() {
        try {
            return SystemClock.elapsedRealtime();
        } catch (Throwable ignored) {
            return System.currentTimeMillis();
        }
    }

    private static void refreshBatterySnapshotIfNeeded(Context context) {
        if (context == null) return;
        long now = elapsedMs();
        long prev = cachedBatteryUpdatedAtMs;
        if (prev > 0L && now - prev >= 0L && now - prev < BATTERY_CACHE_MS) {
            return;
        }
        try {
            Intent battery = context.registerReceiver(null,
                    new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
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
            cachedBatteryUpdatedAtMs = now;
        } catch (Throwable ignored) {}
    }

    /** True when the device display is currently on / user-interactive. */
    public static boolean isScreenInteractive(Context context) {
        if (context == null) return true;
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            if (pm == null) return true;
            return Build.VERSION.SDK_INT >= 20 ? pm.isInteractive() : pm.isScreenOn();
        } catch (Throwable t) {
            return true;
        }
    }

    /** Clears cached Battery Saver state so the next {@link #isPowerSaveMode(Context)} call refreshes immediately. */
    public static void invalidatePowerSaveCache() {
        cachedPowerSaveUpdatedAtMs = 0L;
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

    /** True when Doze / deep device idle mode is active. */
    public static boolean isDeviceIdle(Context context) {
        if (context == null || Build.VERSION.SDK_INT < 23) return false;
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isDeviceIdleMode();
        } catch (Throwable t) {
            return false;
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
        if (context == null) return false;
        refreshBatterySnapshotIfNeeded(context);
        return cachedCharging;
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

    private static int refreshThermalStatusIfNeeded(Context context) {
        if (context == null || Build.VERSION.SDK_INT < 29) {
            return 0;
        }
        long now = elapsedMs();
        long prev = cachedThermalUpdatedAtMs;
        if (prev > 0L && now - prev >= 0L && now - prev < THERMAL_CACHE_MS) {
            return cachedThermalStatus;
        }
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            int status = pm != null ? pm.getCurrentThermalStatus() : 0;
            cachedThermalStatus = status;
            cachedThermalUpdatedAtMs = now > 0L ? now : 1L;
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
        if (context == null) return THERMAL_COOL;
        int status = refreshThermalStatusIfNeeded(context);
        refreshBatterySnapshotIfNeeded(context);
        return classifyThermalLevel(status, cachedTempTenthsC);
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
        return 1;
    }

    /** Pure-JVM test reset for cached power/thermal snapshots. */
    public static void resetForTest() {
        cachedBatteryUpdatedAtMs = 0L;
        cachedCharging = false;
        cachedBatteryPercent = 100;
        cachedTempTenthsC = 0;
        cachedPowerSaveUpdatedAtMs = 0L;
        cachedPowerSaveMode = false;
        cachedThermalUpdatedAtMs = 0L;
        cachedThermalStatus = 0;
    }
}
