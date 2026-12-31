package org.colgram.core;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.os.Build;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Colgram CryoPulse — unified push-driven thermal, power, Doze, screen, and network state bus
 * plus a single idle-expiring housekeeping executor and coalesced maintenance scheduler.
 *
 * Design invariants:
 * - Zero UI-thread Binder IPCs: UI / scroll / draw paths read an immutable {@code volatile}
 *   {@link CryoSnapshot} directly.
 * - Single OS {@link BroadcastReceiver} covering {@code SCREEN_ON/OFF}, {@code BATTERY_LOW/OKAY},
 *   {@code POWER_CONNECTED/DISCONNECTED}, {@code POWER_SAVE_MODE_CHANGED},
 *   {@code DEVICE_IDLE_MODE_CHANGED}, API 33+ {@code DEVICE_LIGHT_IDLE_MODE_CHANGED}, plus a
 *   lazily-registered {@code ACTION_BATTERY_CHANGED} receiver active ONLY while screen-ON or
 *   charging (unregistered on screen-OFF while unplugged so battery ticks never wake the process).
 * - API 29+ {@code PowerManager.addThermalStatusListener} push updates + API 30+ cached
 *   {@code PowerManager.getThermalHeadroom(10)} sampled only on thermal/battery/screen-state
 *   broadcasts or at most once per 60s off the UI thread (never polled from UI snapshots).
 * - Pure-JVM safe: every Android API call degrades cleanly on host JVM unit tests.
 */
public final class ColgramCryoPulse {

    private static final String TAG = "ColgramCryoPulse";

    /** Explicit 6-tier CryoPulse operating ladder shared across Display, Radio, Vault, and BG services. */
    public enum CryoTier {
        /** Foreground interactive, cool thermals: full 120Hz, zero limits, instant delivery. */
        T0_ACTIVE_COOL,
        /** Charging & cool (< 37.0 C): opportunistic maintenance window on wall power. */
        T1_CHARGING_COOL,
        /** Predictive Cool-Lock (headroom >= 0.82f, temp >= 36.5 C, charging >= 37.0 C, or THERMAL_LIGHT). */
        T2_PREDICTIVE_COOL,
        /** Background while screen is ON: stretch heartbeats, shed idle bulk slots, drain write queues. */
        T3_BG_INTERACTIVE,
        /** Screen-OFF or API 33+ Light-Doze: zero in-process polling timers for human-only standby. */
        T4_CRYO_LIGHT_SLEEP,
        /** Deep Doze, Power Saver, >= 40.0 C, MODERATE+ thermal, or unplugged <= 15% battery. */
        T5_CRYO_DEEP_SLEEP
    }

    /** Immutable, lock-free snapshot published atomically on every state transition. */
    public static final class CryoSnapshot {
        public final CryoTier tier;
        public final boolean charging;
        public final int batteryPercent;
        public final boolean batteryLow;
        public final int tempTenthsC;
        public final int thermalStatus;
        public final float thermalHeadroom10s;
        public final boolean coolLock;
        public final boolean powerSave;
        public final boolean deviceIdle;
        public final boolean lightDeviceIdle;
        public final boolean screenInteractive;
        public final boolean appForeground;
        public final boolean networkOnline;
        public final boolean unmeteredNetwork;
        public final boolean dataSaverRestricted;
        public final long updatedAtElapsedMs;

        public CryoSnapshot(CryoTier tier,
                            boolean charging,
                            int batteryPercent,
                            boolean batteryLow,
                            int tempTenthsC,
                            int thermalStatus,
                            float thermalHeadroom10s,
                            boolean coolLock,
                            boolean powerSave,
                            boolean deviceIdle,
                            boolean lightDeviceIdle,
                            boolean screenInteractive,
                            boolean appForeground,
                            boolean networkOnline,
                            boolean unmeteredNetwork,
                            boolean dataSaverRestricted,
                            long updatedAtElapsedMs) {
            this.tier = tier != null ? tier : CryoTier.T0_ACTIVE_COOL;
            this.charging = charging;
            this.batteryPercent = batteryPercent;
            this.batteryLow = batteryLow;
            this.tempTenthsC = tempTenthsC;
            this.thermalStatus = thermalStatus;
            this.thermalHeadroom10s = thermalHeadroom10s;
            this.coolLock = coolLock;
            this.powerSave = powerSave;
            this.deviceIdle = deviceIdle;
            this.lightDeviceIdle = lightDeviceIdle;
            this.screenInteractive = screenInteractive;
            this.appForeground = appForeground;
            this.networkOnline = networkOnline;
            this.unmeteredNetwork = unmeteredNetwork;
            this.dataSaverRestricted = dataSaverRestricted;
            this.updatedAtElapsedMs = updatedAtElapsedMs;
        }
    }

    /** Push listener notified off-lock whenever {@link CryoSnapshot} changes. */
    public interface TierListener {
        void onCryoSnapshotChanged(CryoSnapshot prev, CryoSnapshot next);
    }

    /** Optional push listener for default network availability/loss transitions. */
    public interface NetworkListener {
        void onNetworkStateChanged(boolean online, boolean unmetered);
    }

    /** Constraints for tasks registered on the single coalesced maintenance bus. */
    public static final int CONSTRAINT_NONE = 0;
    public static final int CONSTRAINT_CHARGING_COOL = 1;
    public static final int CONSTRAINT_UNMETERED = 1 << 1;
    public static final int CONSTRAINT_ONLINE = 1 << 2;
    public static final int CONSTRAINT_NOT_COOL_LOCK = 1 << 3;
    public static final int CONSTRAINT_NOT_THROTTLED = 1 << 4;

    public static final float PREDICTIVE_HEADROOM_ENTER = 0.82f;
    public static final float PREDICTIVE_HEADROOM_EXIT = 0.72f;
    public static final int FAST_CHARGE_COOL_LOCK_TEMP_TENTHS_C = 370;
    public static final int DEEP_SLEEP_BATTERY_PERCENT = 15;
    public static final int HOT_TEMP_TENTHS_C = 400;
    private static final long HEADROOM_MIN_SAMPLE_INTERVAL_MS = 60_000L;
    private static final long BATTERY_FALLBACK_REFRESH_MS = 30_000L;
    private static final long EXECUTOR_KEEPALIVE_SEC = 30L;

    private static final String ACTION_DEVICE_LIGHT_IDLE_MODE_CHANGED =
            "android.os.action.DEVICE_LIGHT_IDLE_MODE_CHANGED";

    private static boolean readInitialAppForegroundSafe() {
        try {
            return ColgramUiBridge.isAppInForeground();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static final CryoSnapshot DEFAULT_SNAPSHOT = new CryoSnapshot(
            CryoTier.T0_ACTIVE_COOL,
            false,
            100,
            false,
            0,
            0,
            Float.NaN,
            false,
            false,
            false,
            false,
            true,
            readInitialAppForegroundSafe(),
            true,
            true,
            false,
            0L);

    private static final Object STATE_LOCK = new Object();
    private static final Object BATTERY_RX_LOCK = new Object();
    private static volatile Context appContext;
    private static volatile CryoSnapshot currentSnapshot = DEFAULT_SNAPSHOT;
    private static final AtomicBoolean busInitialized = new AtomicBoolean(false);
    private static final AtomicBoolean osReceiverRegistered = new AtomicBoolean(false);

    public static boolean isReceiverRegistered() {
        return osReceiverRegistered.get();
    }
    private static final AtomicBoolean thermalListenerRegistered = new AtomicBoolean(false);
    private static final AtomicBoolean networkCallbackRegistered = new AtomicBoolean(false);
    private static volatile BroadcastReceiver mainOsReceiver;
    private static volatile BroadcastReceiver lazyBatteryReceiver;
    private static volatile boolean lazyBatteryReceiverActive = false;
    private static volatile Object thermalStatusListenerRef;
    private static volatile Object defaultNetworkCallbackRef;
    private static volatile long lastHeadroomSampleElapsedMs = 0L;
    private static final AtomicBoolean headroomSampleInFlight = new AtomicBoolean(false);
    private static volatile long lastBatteryRefreshElapsedMs = 0L;
    private static volatile Method cachedIsLightIdleMethod;
    private static volatile boolean lightIdleMethodChecked = false;
    private static volatile Method cachedGetThermalHeadroomMethod;
    private static volatile boolean headroomMethodChecked = false;
    private static volatile Method cachedAddThermalListenerMethod;
    private static volatile boolean thermalListenerMethodChecked = false;

    private static final CopyOnWriteArrayList<TierListener> tierListeners = new CopyOnWriteArrayList<>();
    private static final CopyOnWriteArrayList<NetworkListener> networkListeners = new CopyOnWriteArrayList<>();

    // Shared idle-expiring housekeeping pools (0 resident threads after 30s idle).
    private static volatile ThreadPoolExecutor housekeepingExecutor;
    private static volatile ScheduledThreadPoolExecutor housekeepingScheduler;

    private static final class MaintenanceTask {
        final String id;
        final long minIntervalMs;
        final int constraints;
        final Runnable runnable;
        volatile long lastRunElapsedMs;
        final AtomicBoolean running = new AtomicBoolean(false);

        MaintenanceTask(String id, long minIntervalMs, int constraints, Runnable runnable) {
            this.id = id;
            this.minIntervalMs = Math.max(0L, minIntervalMs);
            this.constraints = constraints;
            this.runnable = runnable;
        }
    }

    private static final ConcurrentHashMap<String, MaintenanceTask> maintenanceTasks = new ConcurrentHashMap<>();
    private static final AtomicBoolean maintenanceDrainScheduled = new AtomicBoolean(false);

    private ColgramCryoPulse() {}

    static long elapsedMs() {
        try {
            return SystemClock.elapsedRealtime();
        } catch (Throwable ignored) {
            return System.currentTimeMillis();
        }
    }

    private static boolean isMainThreadSafe() {
        try {
            android.os.Looper main = android.os.Looper.getMainLooper();
            return main != null && Thread.currentThread() == main.getThread();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Shared idle-expiring background housekeeping executor (allowCoreThreadTimeOut=true, 30s, BG priority). */
    public static ThreadPoolExecutor getHousekeepingExecutor() {
        ThreadPoolExecutor exec = housekeepingExecutor;
        if (exec != null) return exec;
        synchronized (ColgramCryoPulse.class) {
            exec = housekeepingExecutor;
            if (exec == null) {
                AtomicInteger seq = new AtomicInteger(1);
                ThreadPoolExecutor pool = new ThreadPoolExecutor(
                        1,
                        2,
                        EXECUTOR_KEEPALIVE_SEC,
                        TimeUnit.SECONDS,
                        new LinkedBlockingQueue<>(128),
                        r -> {
                            Thread t = new Thread(() -> {
                                try {
                                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                                } catch (Throwable ignored) {}
                                r.run();
                            }, "colgram-cryo-housekeep-" + seq.getAndIncrement());
                            t.setDaemon(true);
                            return t;
                        },
                        new ThreadPoolExecutor.DiscardOldestPolicy());
                pool.allowCoreThreadTimeOut(true);
                housekeepingExecutor = pool;
                exec = pool;
            }
            return exec;
        }
    }

    /** Shared idle-expiring scheduled housekeeping executor (allowCoreThreadTimeOut=true, 30s, BG priority). */
    public static ScheduledThreadPoolExecutor getHousekeepingScheduler() {
        ScheduledThreadPoolExecutor sched = housekeepingScheduler;
        if (sched != null) return sched;
        synchronized (ColgramCryoPulse.class) {
            sched = housekeepingScheduler;
            if (sched == null) {
                ScheduledThreadPoolExecutor created = new ScheduledThreadPoolExecutor(1, r -> {
                    Thread t = new Thread(() -> {
                        try {
                            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                        } catch (Throwable ignored) {}
                        r.run();
                    }, "colgram-cryo-sched");
                    t.setDaemon(true);
                    return t;
                });
                created.setKeepAliveTime(EXECUTOR_KEEPALIVE_SEC, TimeUnit.SECONDS);
                created.allowCoreThreadTimeOut(true);
                created.setRemoveOnCancelPolicy(true);
                housekeepingScheduler = created;
                sched = created;
            }
            return sched;
        }
    }

    public static void executeHousekeeping(Runnable task) {
        if (task == null) return;
        try {
            getHousekeepingExecutor().execute(task);
        } catch (Throwable ignored) {}
    }

    public static ScheduledFuture<?> scheduleHousekeeping(Runnable task, long delayMs) {
        if (task == null) return null;
        try {
            return getHousekeepingScheduler().schedule(() -> {
                try {
                    task.run();
                } catch (Throwable t) {
                    Log.w(TAG, "housekeeping task failed: " + t.getMessage());
                }
            }, Math.max(0L, delayMs), TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Lock-free O(1) snapshot read with ZERO Binder IPCs (safe on UI/draw/scroll thread). */
    public static CryoSnapshot snapshot() {
        return currentSnapshot;
    }

    /** Ensures the push-driven bus is initialized and returns the latest lock-free snapshot. */
    public static CryoSnapshot snapshot(Context context) {
        if (context != null) {
            ensureInitialized(context);
        }
        return currentSnapshot;
    }

    public static CryoTier currentTier() {
        return currentSnapshot.tier;
    }

    public static CryoTier currentTier(Context context) {
        return snapshot(context).tier;
    }

    public static void addTierListener(TierListener listener) {
        if (listener != null && !tierListeners.contains(listener)) {
            tierListeners.add(listener);
        }
    }

    public static void removeTierListener(TierListener listener) {
        if (listener != null) {
            tierListeners.remove(listener);
        }
    }

    public static void addNetworkListener(NetworkListener listener) {
        if (listener != null && !networkListeners.contains(listener)) {
            networkListeners.add(listener);
        }
    }

    public static void removeNetworkListener(NetworkListener listener) {
        if (listener != null) {
            networkListeners.remove(listener);
        }
    }

    /** Registers a maintenance task on the single coalesced bus (aligned to charging-cool / screen-on / online). */
    public static void registerTask(String id, long minIntervalMs, int constraints, Runnable runnable) {
        if (id == null || id.isEmpty() || runnable == null) return;
        maintenanceTasks.put(id, new MaintenanceTask(id, minIntervalMs, constraints, runnable));
    }

    public static void unregisterTask(String id) {
        if (id != null) {
            maintenanceTasks.remove(id);
        }
    }

    /** Triggers an off-thread coalesced pass of eligible maintenance tasks. */
    public static void triggerCoalescedMaintenance(String reason) {
        if (maintenanceTasks.isEmpty()) return;
        if (!maintenanceDrainScheduled.compareAndSet(false, true)) return;
        executeHousekeeping(() -> {
            try {
                runEligibleMaintenanceTasks(reason);
            } finally {
                maintenanceDrainScheduled.set(false);
            }
        });
    }

    private static void runEligibleMaintenanceTasks(String reason) {
        CryoSnapshot snap = currentSnapshot;
        long now = elapsedMs();
        for (Map.Entry<String, MaintenanceTask> entry : maintenanceTasks.entrySet()) {
            MaintenanceTask task = entry.getValue();
            if (task == null) continue;
            if (!isMaintenanceTaskEligible(task, snap, now)) continue;
            if (!task.running.compareAndSet(false, true)) continue;
            try {
                task.lastRunElapsedMs = now;
                task.runnable.run();
            } catch (Throwable t) {
                Log.w(TAG, "maintenance task " + task.id + " failed (" + reason + "): " + t.getMessage());
            } finally {
                task.running.set(false);
            }
        }
    }

    private static boolean isMaintenanceTaskEligible(MaintenanceTask task, CryoSnapshot snap, long now) {
        if (task.lastRunElapsedMs > 0L && now >= task.lastRunElapsedMs
                && (now - task.lastRunElapsedMs) < task.minIntervalMs) {
            return false;
        }
        int c = task.constraints;
        if ((c & CONSTRAINT_CHARGING_COOL) != 0 && snap.tier != CryoTier.T1_CHARGING_COOL) {
            return false;
        }
        if ((c & CONSTRAINT_ONLINE) != 0 && !snap.networkOnline) {
            return false;
        }
        if ((c & CONSTRAINT_UNMETERED) != 0 && !snap.unmeteredNetwork) {
            return false;
        }
        if ((c & CONSTRAINT_NOT_COOL_LOCK) != 0 && snap.coolLock) {
            return false;
        }
        if ((c & CONSTRAINT_NOT_THROTTLED) != 0
                && (snap.tier == CryoTier.T5_CRYO_DEEP_SLEEP
                        || snap.powerSave
                        || snap.deviceIdle
                        || snap.thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
                        || snap.tempTenthsC >= HOT_TEMP_TENTHS_C)) {
            return false;
        }
        return true;
    }

    /** Idempotent one-time bus initialization. Safe from any thread; defers Binder registration off UI thread. */
    public static void ensureInitialized(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        if (appContext == null) {
            appContext = app;
        }
        if (!busInitialized.compareAndSet(false, true)) {
            return;
        }
        if (isMainThreadSafe()) {
            // Zero UI-thread Binder IPCs: seed asynchronously on the idle-expiring housekeeping pool.
            executeHousekeeping(() -> bootstrapOnBackground(app));
        } else {
            bootstrapOnBackground(app);
        }
    }

    private static void bootstrapOnBackground(Context app) {
        if (app == null) return;
        registerMainReceiverOnce(app);
        registerThermalListenerOnce(app);
        registerNetworkCallbackOnce(app);
        refreshFullSnapshotOffMain(app, true);
    }

    /** Called when app moves to foreground or background so CryoTier stays accurate without polling. */
    public static void setAppForeground(boolean foreground) {
        long now = elapsedMs();
        CryoSnapshot prev = currentSnapshot;
        if (prev.appForeground == foreground && prev.updatedAtElapsedMs > 0L) {
            return;
        }
        CryoSnapshot next;
        synchronized (STATE_LOCK) {
            prev = currentSnapshot;
            next = buildSnapshot(
                    prev.charging, prev.batteryPercent, prev.batteryLow,
                    prev.tempTenthsC, prev.thermalStatus, prev.thermalHeadroom10s,
                    prev.coolLock, prev.powerSave, prev.deviceIdle, prev.lightDeviceIdle,
                    prev.screenInteractive, foreground, prev.networkOnline,
                    prev.unmeteredNetwork, prev.dataSaverRestricted, now);
            currentSnapshot = next;
        }
        notifySnapshotChanged(prev, next);
        if (foreground && appContext != null) {
            // Only sample headroom on foreground transition if >= 60s elapsed (zero UI-path polling).
            maybeScheduleHeadroomRefresh(appContext);
        }
    }

    /** Pure deterministic Cool-Lock hysteresis evaluator incorporating predictive headroom and fast-charge heat. */
    public static boolean evaluateCoolLock(boolean previouslyLatched,
                                           int thermalStatus,
                                           int tempTenthsC,
                                           boolean charging,
                                           float thermalHeadroom10s) {
        if (thermalStatus >= PowerManager.THERMAL_STATUS_LIGHT) {
            return true;
        }
        if (tempTenthsC >= ColgramPowerGuard.COOL_LOCK_ENTER_TEMP_TENTHS_C) {
            return true;
        }
        if (charging && tempTenthsC >= FAST_CHARGE_COOL_LOCK_TEMP_TENTHS_C) {
            return true;
        }
        boolean validHeadroom = Float.isFinite(thermalHeadroom10s) && thermalHeadroom10s > 0.0f;
        if (validHeadroom && thermalHeadroom10s >= PREDICTIVE_HEADROOM_ENTER) {
            return true;
        }
        if (!previouslyLatched) {
            return false;
        }
        boolean tempStillElevated = tempTenthsC > ColgramPowerGuard.COOL_LOCK_EXIT_TEMP_TENTHS_C;
        boolean headroomStillElevated = validHeadroom && thermalHeadroom10s > PREDICTIVE_HEADROOM_EXIT;
        return tempStillElevated || headroomStillElevated;
    }

    /** Pure deterministic 6-tier classifier for unit tests and live snapshots. */
    public static CryoTier classifyTier(boolean charging,
                                        int batteryPercent,
                                        boolean batteryLow,
                                        int tempTenthsC,
                                        int thermalStatus,
                                        float thermalHeadroom10s,
                                        boolean coolLock,
                                        boolean powerSave,
                                        boolean deviceIdle,
                                        boolean lightDeviceIdle,
                                        boolean screenInteractive,
                                        boolean appForeground) {
        boolean severeThermal = thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
                || tempTenthsC >= HOT_TEMP_TENTHS_C;
        boolean criticalBattery = !charging && (batteryLow || batteryPercent <= DEEP_SLEEP_BATTERY_PERCENT);
        if (deviceIdle || powerSave || severeThermal || criticalBattery) {
            return CryoTier.T5_CRYO_DEEP_SLEEP;
        }
        if (!screenInteractive || lightDeviceIdle) {
            return CryoTier.T4_CRYO_LIGHT_SLEEP;
        }
        boolean predictiveWarm = coolLock
                || thermalStatus >= PowerManager.THERMAL_STATUS_LIGHT
                || tempTenthsC >= ColgramPowerGuard.COOL_LOCK_ENTER_TEMP_TENTHS_C
                || (charging && tempTenthsC >= FAST_CHARGE_COOL_LOCK_TEMP_TENTHS_C)
                || (Float.isFinite(thermalHeadroom10s) && thermalHeadroom10s >= PREDICTIVE_HEADROOM_ENTER);
        if (predictiveWarm) {
            return CryoTier.T2_PREDICTIVE_COOL;
        }
        if (charging && tempTenthsC < FAST_CHARGE_COOL_LOCK_TEMP_TENTHS_C) {
            return CryoTier.T1_CHARGING_COOL;
        }
        if (!appForeground) {
            return CryoTier.T3_BG_INTERACTIVE;
        }
        return CryoTier.T0_ACTIVE_COOL;
    }

    private static CryoSnapshot buildSnapshot(boolean charging,
                                              int batteryPercent,
                                              boolean batteryLow,
                                              int tempTenthsC,
                                              int thermalStatus,
                                              float thermalHeadroom10s,
                                              boolean prevCoolLock,
                                              boolean powerSave,
                                              boolean deviceIdle,
                                              boolean lightDeviceIdle,
                                              boolean screenInteractive,
                                              boolean appForeground,
                                              boolean networkOnline,
                                              boolean unmeteredNetwork,
                                              boolean dataSaverRestricted,
                                              long nowElapsed) {
        boolean nextCoolLock = evaluateCoolLock(
                prevCoolLock, thermalStatus, tempTenthsC, charging, thermalHeadroom10s);
        CryoTier tier = classifyTier(
                charging, batteryPercent, batteryLow, tempTenthsC, thermalStatus,
                thermalHeadroom10s, nextCoolLock, powerSave, deviceIdle, lightDeviceIdle,
                screenInteractive, appForeground);
        return new CryoSnapshot(
                tier,
                charging,
                batteryPercent,
                batteryLow,
                tempTenthsC,
                thermalStatus,
                thermalHeadroom10s,
                nextCoolLock,
                powerSave,
                deviceIdle,
                lightDeviceIdle,
                screenInteractive,
                appForeground,
                networkOnline,
                unmeteredNetwork,
                dataSaverRestricted,
                nowElapsed > 0L ? nowElapsed : 1L);
    }

    private static void notifySnapshotChanged(CryoSnapshot prev, CryoSnapshot next) {
        if (prev == next || next == null) return;
        boolean stateChanged = prev == null
                || prev.updatedAtElapsedMs == 0L
                || prev.tier != next.tier
                || prev.coolLock != next.coolLock
                || prev.screenInteractive != next.screenInteractive
                || prev.powerSave != next.powerSave
                || prev.deviceIdle != next.deviceIdle
                || prev.lightDeviceIdle != next.lightDeviceIdle
                || prev.charging != next.charging
                || prev.thermalStatus != next.thermalStatus
                || prev.tempTenthsC != next.tempTenthsC;
        if (stateChanged) {
            ColgramPowerGuard.syncFromCryoPulse(next);
            ColgramOptimizer.invalidateMotionSnapshot();
        }
        for (TierListener listener : tierListeners) {
            try {
                listener.onCryoSnapshotChanged(prev, next);
            } catch (Throwable ignored) {}
        }
        if (prev != null && (prev.networkOnline != next.networkOnline
                || prev.unmeteredNetwork != next.unmeteredNetwork)) {
            for (NetworkListener nl : networkListeners) {
                try {
                    nl.onNetworkStateChanged(next.networkOnline, next.unmeteredNetwork);
                } catch (Throwable ignored) {}
            }
        }
        if (prev != null && prev.tier != next.tier && next.tier == CryoTier.T1_CHARGING_COOL) {
            triggerCoalescedMaintenance("tier_t1_charging_cool");
        }
    }

    private static void registerMainReceiverOnce(final Context app) {
        if (app == null || !osReceiverRegistered.compareAndSet(false, true)) return;
        try {
            BroadcastReceiver rx = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent intent) {
                    if (intent == null) return;
                    final String action = intent.getAction();
                    if (action == null) return;
                    handleOsBroadcast(app, action, intent);
                }
            };
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_BATTERY_LOW);
            filter.addAction(Intent.ACTION_BATTERY_OKAY);
            filter.addAction(Intent.ACTION_POWER_CONNECTED);
            filter.addAction(Intent.ACTION_POWER_DISCONNECTED);
            if (Build.VERSION.SDK_INT >= 21) {
                filter.addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
            }
            if (Build.VERSION.SDK_INT >= 23) {
                filter.addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED);
            }
            if (Build.VERSION.SDK_INT >= 33) {
                filter.addAction(ACTION_DEVICE_LIGHT_IDLE_MODE_CHANGED);
                app.registerReceiver(rx, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                app.registerReceiver(rx, filter);
            }
            mainOsReceiver = rx;
        } catch (Throwable ignored) {
            osReceiverRegistered.set(false);
        }
    }

    private static void updateLazyBatteryReceiverState(final Context app, boolean shouldBeRegistered) {
        if (app == null) return;
        Intent sticky = null;
        synchronized (BATTERY_RX_LOCK) {
            if (shouldBeRegistered == lazyBatteryReceiverActive) {
                return;
            }
            if (shouldBeRegistered) {
                try {
                    BroadcastReceiver rx = lazyBatteryReceiver;
                    if (rx == null) {
                        rx = new BroadcastReceiver() {
                            @Override
                            public void onReceive(Context c, Intent intent) {
                                if (intent != null) {
                                    applyBatteryIntent(intent);
                                }
                            }
                        };
                        lazyBatteryReceiver = rx;
                    }
                    IntentFilter filter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
                    if (Build.VERSION.SDK_INT >= 33) {
                        sticky = app.registerReceiver(rx, filter, Context.RECEIVER_NOT_EXPORTED);
                    } else {
                        sticky = app.registerReceiver(rx, filter);
                    }
                    lazyBatteryReceiverActive = true;
                } catch (Throwable ignored) {
                    lazyBatteryReceiverActive = false;
                }
            } else {
                try {
                    BroadcastReceiver rx = lazyBatteryReceiver;
                    if (rx != null) {
                        app.unregisterReceiver(rx);
                    }
                } catch (Throwable ignored) {}
                lazyBatteryReceiverActive = false;
            }
        }
        if (sticky != null) {
            applyBatteryIntent(sticky);
        }
    }

    private static void handleOsBroadcast(final Context app, String action, Intent intent) {
        long now = elapsedMs();
        CryoSnapshot seed = currentSnapshot;
        boolean needPowerManagerSync = false;
        boolean polledPowerSave = seed.powerSave;
        boolean polledDeviceIdle = seed.deviceIdle;
        boolean polledLightIdle = seed.lightDeviceIdle;
        if (Build.VERSION.SDK_INT >= 21 && PowerManager.ACTION_POWER_SAVE_MODE_CHANGED.equals(action)) {
            needPowerManagerSync = true;
            polledPowerSave = readPowerSaveSafe(app, seed.powerSave);
        } else if (Build.VERSION.SDK_INT >= 23 && PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED.equals(action)) {
            needPowerManagerSync = true;
            polledDeviceIdle = readDeviceIdleSafe(app, seed.deviceIdle);
        } else if (ACTION_DEVICE_LIGHT_IDLE_MODE_CHANGED.equals(action)) {
            needPowerManagerSync = true;
            polledLightIdle = readLightDeviceIdleSafe(app, seed.lightDeviceIdle);
        }
        CryoSnapshot prev;
        CryoSnapshot next;
        boolean screenBecameOn = false;
        boolean chargingBecameOn = false;
        synchronized (STATE_LOCK) {
            prev = currentSnapshot;
            boolean charging = prev.charging;
            int batPct = prev.batteryPercent;
            boolean batLow = prev.batteryLow;
            int tempTenths = prev.tempTenthsC;
            int thermalStatus = prev.thermalStatus;
            float headroom = prev.thermalHeadroom10s;
            boolean powerSave = prev.powerSave;
            boolean deviceIdle = prev.deviceIdle;
            boolean lightIdle = prev.lightDeviceIdle;
            boolean screenOn = prev.screenInteractive;
            boolean appFg = prev.appForeground;

            if (Intent.ACTION_SCREEN_ON.equals(action)) {
                screenOn = true;
                lightIdle = false;
                screenBecameOn = true;
            } else if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                screenOn = false;
                headroom = Float.NaN; // stop carrying stale interactive headroom while screen-off
            } else if (Intent.ACTION_POWER_CONNECTED.equals(action)) {
                charging = true;
                batLow = false;
                chargingBecameOn = true;
            } else if (Intent.ACTION_POWER_DISCONNECTED.equals(action)) {
                charging = false;
            } else if (Intent.ACTION_BATTERY_LOW.equals(action)) {
                batLow = true;
                if (batPct > DEEP_SLEEP_BATTERY_PERCENT) {
                    batPct = DEEP_SLEEP_BATTERY_PERCENT;
                }
            } else if (Intent.ACTION_BATTERY_OKAY.equals(action)) {
                batLow = false;
                if (batPct <= DEEP_SLEEP_BATTERY_PERCENT) {
                    batPct = 25;
                }
            } else if (Build.VERSION.SDK_INT >= 21 && PowerManager.ACTION_POWER_SAVE_MODE_CHANGED.equals(action)) {
                powerSave = polledPowerSave;
            } else if (Build.VERSION.SDK_INT >= 23 && PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED.equals(action)) {
                deviceIdle = polledDeviceIdle;
            } else if (ACTION_DEVICE_LIGHT_IDLE_MODE_CHANGED.equals(action)) {
                lightIdle = polledLightIdle;
            }

            next = buildSnapshot(
                    charging, batPct, batLow, tempTenths, thermalStatus, headroom,
                    prev.coolLock, powerSave, deviceIdle, lightIdle, screenOn, appFg,
                    prev.networkOnline, prev.unmeteredNetwork, prev.dataSaverRestricted, now);
            currentSnapshot = next;
        }
        updateLazyBatteryReceiverState(app, next.screenInteractive || next.charging);
        notifySnapshotChanged(prev, next);
        if (screenBecameOn || chargingBecameOn || needPowerManagerSync) {
            final boolean fScreenBecameOn = screenBecameOn;
            final boolean fNeedPmSync = needPowerManagerSync;
            executeHousekeeping(() -> {
                refreshBatteryStickyOnce(app);
                if (fScreenBecameOn || fNeedPmSync) {
                    sampleThermalHeadroomIfEligible(app);
                }
                if (fScreenBecameOn) {
                    triggerCoalescedMaintenance("screen_on");
                }
            });
        }
    }

    private static void applyBatteryIntent(Intent battery) {
        if (battery == null) return;
        long now = elapsedMs();
        int status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        int plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                || status == BatteryManager.BATTERY_STATUS_FULL
                || plugged != 0;
        int pct = (level >= 0 && scale > 0) ? Math.max(0, Math.min(100, (level * 100) / scale)) : currentSnapshot.batteryPercent;
        int tempTenths = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, currentSnapshot.tempTenthsC);
        boolean batLow = !charging && pct <= DEEP_SLEEP_BATTERY_PERCENT;
        lastBatteryRefreshElapsedMs = now > 0L ? now : 1L;
        CryoSnapshot prev;
        CryoSnapshot next;
        synchronized (STATE_LOCK) {
            prev = currentSnapshot;
            next = buildSnapshot(
                    charging, pct, batLow, tempTenths, prev.thermalStatus, prev.thermalHeadroom10s,
                    prev.coolLock, prev.powerSave, prev.deviceIdle, prev.lightDeviceIdle,
                    prev.screenInteractive, prev.appForeground, prev.networkOnline,
                    prev.unmeteredNetwork, prev.dataSaverRestricted, now);
            currentSnapshot = next;
        }
        if (prev == null || prev.tempTenthsC != tempTenths) {
            if (appContext != null) {
                maybeScheduleHeadroomRefresh(appContext);
            }
        }
        notifySnapshotChanged(prev, next);
    }

    private static void registerThermalListenerOnce(final Context app) {
        if (app == null || Build.VERSION.SDK_INT < 29) return;
        if (!thermalListenerRegistered.compareAndSet(false, true)) return;
        try {
            PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            if (pm == null) {
                thermalListenerRegistered.set(false);
                return;
            }
            if (!thermalListenerMethodChecked) {
                thermalListenerMethodChecked = true;
                try {
                    Class<?> listenerIface = Class.forName("android.os.PowerManager$OnThermalStatusChangedListener");
                    cachedAddThermalListenerMethod = PowerManager.class.getMethod(
                            "addThermalStatusListener", java.util.concurrent.Executor.class, listenerIface);
                } catch (Throwable ignored) {}
            }
            Method addM = cachedAddThermalListenerMethod;
            if (addM != null) {
                Class<?> listenerIface = addM.getParameterTypes()[1];
                Object proxy = java.lang.reflect.Proxy.newProxyInstance(
                        listenerIface.getClassLoader(),
                        new Class<?>[]{listenerIface},
                        (p, m, args) -> {
                            if ("onThermalStatusChanged".equals(m.getName())
                                    && args != null && args.length == 1 && args[0] instanceof Integer) {
                                onThermalStatusPushed((Integer) args[0]);
                            }
                            return null;
                        });
                addM.invoke(pm, getHousekeepingExecutor(), proxy);
                thermalStatusListenerRef = proxy;
            }
        } catch (Throwable ignored) {
            thermalListenerRegistered.set(false);
        }
    }

    private static void onThermalStatusPushed(int thermalStatus) {
        long now = elapsedMs();
        CryoSnapshot prev;
        CryoSnapshot next;
        synchronized (STATE_LOCK) {
            prev = currentSnapshot;
            if (prev.thermalStatus == thermalStatus && prev.updatedAtElapsedMs > 0L) {
                return;
            }
            next = buildSnapshot(
                    prev.charging, prev.batteryPercent, prev.batteryLow,
                    prev.tempTenthsC, thermalStatus, prev.thermalHeadroom10s,
                    prev.coolLock, prev.powerSave, prev.deviceIdle, prev.lightDeviceIdle,
                    prev.screenInteractive, prev.appForeground, prev.networkOnline,
                    prev.unmeteredNetwork, prev.dataSaverRestricted, now);
            currentSnapshot = next;
        }
        notifySnapshotChanged(prev, next);
        if (appContext != null) {
            maybeScheduleHeadroomRefresh(appContext);
        }
    }

    private static void registerNetworkCallbackOnce(final Context app) {
        if (app == null || Build.VERSION.SDK_INT < 24) return;
        if (!networkCallbackRegistered.compareAndSet(false, true)) return;
        try {
            final ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                networkCallbackRegistered.set(false);
                return;
            }
            ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    updateNetworkCapabilities(cm, network, true);
                    triggerCoalescedMaintenance("network_available");
                }

                @Override
                public void onLost(Network network) {
                    updateNetworkCapabilities(cm, null, false);
                }

                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                    boolean online = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
                    boolean unmetered = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
                    boolean dataSaver = readDataSaverRestrictedSafe(cm);
                    publishNetworkState(online, unmetered, dataSaver);
                }
            };
            cm.registerDefaultNetworkCallback(cb);
            defaultNetworkCallbackRef = cb;
        } catch (Throwable ignored) {
            networkCallbackRegistered.set(false);
        }
    }

    public static void unregisterNetworkCallback(final Context app) {
        if (app == null || Build.VERSION.SDK_INT < 24) return;
        Object raw = defaultNetworkCallbackRef;
        defaultNetworkCallbackRef = null;
        networkCallbackRegistered.set(false);
        if (!(raw instanceof ConnectivityManager.NetworkCallback)) return;
        try {
            ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) cm.unregisterNetworkCallback((ConnectivityManager.NetworkCallback) raw);
        } catch (Throwable ignored) {}
    }

    private static void updateNetworkCapabilities(ConnectivityManager cm, Network network, boolean fallbackOnline) {
        boolean online = fallbackOnline;
        boolean unmetered = currentSnapshot.unmeteredNetwork;
        boolean dataSaver = readDataSaverRestrictedSafe(cm);
        try {
            if (cm != null && Build.VERSION.SDK_INT >= 23) {
                Network target = network != null ? network : cm.getActiveNetwork();
                NetworkCapabilities caps = target != null ? cm.getNetworkCapabilities(target) : null;
                if (caps != null) {
                    online = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
                    unmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
                } else if (!fallbackOnline) {
                    online = false;
                }
            }
        } catch (Throwable ignored) {}
        publishNetworkState(online, unmetered, dataSaver);
    }

    private static void publishNetworkState(boolean online, boolean unmetered, boolean dataSaverRestricted) {
        long now = elapsedMs();
        CryoSnapshot prev;
        CryoSnapshot next;
        synchronized (STATE_LOCK) {
            prev = currentSnapshot;
            if (prev.networkOnline == online
                    && prev.unmeteredNetwork == unmetered
                    && prev.dataSaverRestricted == dataSaverRestricted
                    && prev.updatedAtElapsedMs > 0L) {
                return;
            }
            next = buildSnapshot(
                    prev.charging, prev.batteryPercent, prev.batteryLow,
                    prev.tempTenthsC, prev.thermalStatus, prev.thermalHeadroom10s,
                    prev.coolLock, prev.powerSave, prev.deviceIdle, prev.lightDeviceIdle,
                    prev.screenInteractive, prev.appForeground, online, unmetered,
                    dataSaverRestricted, now);
            currentSnapshot = next;
        }
        notifySnapshotChanged(prev, next);
    }

    private static boolean readDataSaverRestrictedSafe(ConnectivityManager cm) {
        if (cm == null || Build.VERSION.SDK_INT < 24) return false;
        try {
            return cm.getRestrictBackgroundStatus() == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean readPowerSaveFromPm(PowerManager pm, boolean fallback) {
        if (pm == null || Build.VERSION.SDK_INT < 21) return false;
        try {
            return pm.isPowerSaveMode();
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static boolean readPowerSaveSafe(Context app, boolean fallback) {
        if (app == null || Build.VERSION.SDK_INT < 21) return false;
        try {
            return readPowerSaveFromPm((PowerManager) app.getSystemService(Context.POWER_SERVICE), fallback);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static boolean readDeviceIdleFromPm(PowerManager pm, boolean fallback) {
        if (pm == null || Build.VERSION.SDK_INT < 23) return false;
        try {
            return pm.isDeviceIdleMode();
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static boolean readDeviceIdleSafe(Context app, boolean fallback) {
        if (app == null || Build.VERSION.SDK_INT < 23) return false;
        try {
            return readDeviceIdleFromPm((PowerManager) app.getSystemService(Context.POWER_SERVICE), fallback);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static boolean readLightDeviceIdleFromPm(PowerManager pm, boolean fallback) {
        if (pm == null || Build.VERSION.SDK_INT < 33) return false;
        try {
            if (!lightIdleMethodChecked) {
                lightIdleMethodChecked = true;
                try {
                    cachedIsLightIdleMethod = PowerManager.class.getMethod("isDeviceLightIdleMode");
                } catch (Throwable ignored) {}
            }
            Method m = cachedIsLightIdleMethod;
            if (m != null) {
                Object res = m.invoke(pm);
                if (res instanceof Boolean) {
                    return (Boolean) res;
                }
            }
        } catch (Throwable ignored) {}
        return fallback;
    }

    private static boolean readLightDeviceIdleSafe(Context app, boolean fallback) {
        if (app == null || Build.VERSION.SDK_INT < 33) return false;
        try {
            return readLightDeviceIdleFromPm((PowerManager) app.getSystemService(Context.POWER_SERVICE), fallback);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static int readThermalStatusFromPm(PowerManager pm, int fallback) {
        if (pm == null || Build.VERSION.SDK_INT < 29) return fallback;
        try {
            return pm.getCurrentThermalStatus();
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static int readThermalStatusSafe(Context app, int fallback) {
        if (app == null || Build.VERSION.SDK_INT < 29) return fallback;
        try {
            return readThermalStatusFromPm((PowerManager) app.getSystemService(Context.POWER_SERVICE), fallback);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static boolean readScreenInteractiveFromPm(PowerManager pm, boolean fallback) {
        if (pm == null) return true;
        try {
            return Build.VERSION.SDK_INT >= 20 ? pm.isInteractive() : pm.isScreenOn();
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static boolean readScreenInteractiveSafe(Context app, boolean fallback) {
        if (app == null) return fallback;
        try {
            return readScreenInteractiveFromPm((PowerManager) app.getSystemService(Context.POWER_SERVICE), fallback);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static float readThermalHeadroomFromPm(PowerManager pm) {
        if (pm == null || Build.VERSION.SDK_INT < 30) return Float.NaN;
        try {
            if (!headroomMethodChecked) {
                headroomMethodChecked = true;
                try {
                    cachedGetThermalHeadroomMethod = PowerManager.class.getMethod("getThermalHeadroom", int.class);
                } catch (Throwable ignored) {}
            }
            Method m = cachedGetThermalHeadroomMethod;
            if (m != null) {
                Object res = m.invoke(pm, 10);
                if (res instanceof Float) {
                    float val = (Float) res;
                    if (Float.isFinite(val) && val > 0.0f) {
                        return val;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return Float.NaN;
    }

    private static float readThermalHeadroomSafe(Context app) {
        if (app == null || Build.VERSION.SDK_INT < 30) return Float.NaN;
        try {
            return readThermalHeadroomFromPm((PowerManager) app.getSystemService(Context.POWER_SERVICE));
        } catch (Throwable ignored) {
            return Float.NaN;
        }
    }

    /** Schedules an off-UI-thread thermal headroom(10) sample at most once every 60s while screen-ON. */
    private static void maybeScheduleHeadroomRefresh(final Context context) {
        if (context == null || Build.VERSION.SDK_INT < 30) return;
        CryoSnapshot snap = currentSnapshot;
        if (!snap.screenInteractive) return;
        long now = elapsedMs();
        long prev = lastHeadroomSampleElapsedMs;
        if (prev > 0L && now >= prev && (now - prev) < HEADROOM_MIN_SAMPLE_INTERVAL_MS) {
            return;
        }
        if (!headroomSampleInFlight.compareAndSet(false, true)) {
            return;
        }
        final Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        executeHousekeeping(() -> {
            try {
                sampleThermalHeadroomIfEligible(app);
            } finally {
                headroomSampleInFlight.set(false);
            }
        });
    }

    private static void sampleThermalHeadroomIfEligible(Context app) {
        if (app == null || Build.VERSION.SDK_INT < 30) return;
        CryoSnapshot snap = currentSnapshot;
        if (!snap.screenInteractive) return;
        long now = elapsedMs();
        long prevTs = lastHeadroomSampleElapsedMs;
        if (prevTs > 0L && now >= prevTs && (now - prevTs) < HEADROOM_MIN_SAMPLE_INTERVAL_MS) {
            return;
        }
        lastHeadroomSampleElapsedMs = now > 0L ? now : 1L;
        float headroom = readThermalHeadroomSafe(app);
        if (Float.isNaN(headroom)) {
            return;
        }
        CryoSnapshot prev;
        CryoSnapshot next;
        synchronized (STATE_LOCK) {
            prev = currentSnapshot;
            next = buildSnapshot(
                    prev.charging, prev.batteryPercent, prev.batteryLow,
                    prev.tempTenthsC, prev.thermalStatus, headroom,
                    prev.coolLock, prev.powerSave, prev.deviceIdle, prev.lightDeviceIdle,
                    prev.screenInteractive, prev.appForeground, prev.networkOnline,
                    prev.unmeteredNetwork, prev.dataSaverRestricted, now);
            currentSnapshot = next;
        }
        notifySnapshotChanged(prev, next);
    }

    private static void refreshBatteryStickyOnce(Context app) {
        if (app == null) return;
        long now = elapsedMs();
        long prevTs = lastBatteryRefreshElapsedMs;
        if (lazyBatteryReceiverActive && prevTs > 0L && now >= prevTs && (now - prevTs) < BATTERY_FALLBACK_REFRESH_MS) {
            return;
        }
        try {
            Intent sticky = app.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (sticky != null) {
                applyBatteryIntent(sticky);
            }
        } catch (Throwable ignored) {}
    }

    static void refreshFullSnapshotOffMain(Context app, boolean includeBattery) {
        if (app == null) return;
        long now = elapsedMs();
        PowerManager pm = null;
        try {
            pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
        } catch (Throwable ignored) {}
        boolean screenOn = readScreenInteractiveFromPm(pm, currentSnapshot.screenInteractive);
        boolean powerSave = readPowerSaveFromPm(pm, currentSnapshot.powerSave);
        boolean deviceIdle = readDeviceIdleFromPm(pm, currentSnapshot.deviceIdle);
        boolean lightIdle = readLightDeviceIdleFromPm(pm, currentSnapshot.lightDeviceIdle);
        int thermalStatus = readThermalStatusFromPm(pm, currentSnapshot.thermalStatus);
        boolean fg = ColgramUiBridge.isAppInForeground();
        boolean online = currentSnapshot.networkOnline;
        boolean unmetered = currentSnapshot.unmeteredNetwork;
        boolean dataSaver = currentSnapshot.dataSaverRestricted;
        try {
            ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                dataSaver = readDataSaverRestrictedSafe(cm);
                if (Build.VERSION.SDK_INT >= 23) {
                    Network active = cm.getActiveNetwork();
                    NetworkCapabilities caps = active != null ? cm.getNetworkCapabilities(active) : null;
                    if (caps != null) {
                        online = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
                        unmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
                    }
                }
            }
        } catch (Throwable ignored) {}
        float headroom = currentSnapshot.thermalHeadroom10s;
        if (screenOn && Build.VERSION.SDK_INT >= 30) {
            long prevHs = lastHeadroomSampleElapsedMs;
            if (prevHs == 0L || now < prevHs || (now - prevHs) >= HEADROOM_MIN_SAMPLE_INTERVAL_MS) {
                lastHeadroomSampleElapsedMs = now > 0L ? now : 1L;
                float sampled = readThermalHeadroomFromPm(pm);
                if (!Float.isNaN(sampled)) {
                    headroom = sampled;
                }
            }
        }
        CryoSnapshot prev;
        CryoSnapshot next;
        synchronized (STATE_LOCK) {
            prev = currentSnapshot;
            next = buildSnapshot(
                    prev.charging, prev.batteryPercent, prev.batteryLow,
                    prev.tempTenthsC, thermalStatus, headroom,
                    prev.coolLock, powerSave, deviceIdle, lightIdle,
                    screenOn, fg, online, unmetered, dataSaver, now);
            currentSnapshot = next;
        }
        updateLazyBatteryReceiverState(app, next.screenInteractive || next.charging);
        if (includeBattery && !lazyBatteryReceiverActive) {
            refreshBatteryStickyOnce(app);
        }
        notifySnapshotChanged(prev, currentSnapshot);
    }

    /** Updates CryoPulse snapshot from ColgramPowerGuard seeds or explicit refreshes. */
    static void publishState(boolean charging,
                             int batteryPercent,
                             int tempTenthsC,
                             int thermalStatus,
                             float thermalHeadroom10s,
                             boolean powerSave,
                             boolean deviceIdle,
                             boolean lightDeviceIdle,
                             boolean screenInteractive,
                             boolean appForeground) {
        long now = elapsedMs();
        boolean batLow = !charging && batteryPercent <= DEEP_SLEEP_BATTERY_PERCENT;
        CryoSnapshot prev;
        CryoSnapshot next;
        synchronized (STATE_LOCK) {
            prev = currentSnapshot;
            next = buildSnapshot(
                    charging, batteryPercent, batLow, tempTenthsC, thermalStatus,
                    thermalHeadroom10s, prev.coolLock, powerSave, deviceIdle, lightDeviceIdle,
                    screenInteractive, appForeground, prev.networkOnline,
                    prev.unmeteredNetwork, prev.dataSaverRestricted, now);
            currentSnapshot = next;
        }
        notifySnapshotChanged(prev, next);
    }

    /** Pure-JVM test helper seeding full CryoPulse state without Android Binder IPC. */
    public static void seedForTest(boolean charging,
                                   int batteryPercent,
                                   int tempTenthsC,
                                   int thermalStatus,
                                   float thermalHeadroom10s,
                                   boolean powerSave,
                                   boolean deviceIdle,
                                   boolean lightDeviceIdle,
                                   boolean screenInteractive,
                                   boolean appForeground,
                                   boolean networkOnline,
                                   boolean unmeteredNetwork,
                                   boolean dataSaverRestricted) {
        long now = elapsedMs();
        boolean batLow = !charging && batteryPercent <= DEEP_SLEEP_BATTERY_PERCENT;
        CryoSnapshot prev;
        CryoSnapshot next;
        synchronized (STATE_LOCK) {
            prev = currentSnapshot;
            next = buildSnapshot(
                    charging, batteryPercent, batLow, tempTenthsC, thermalStatus,
                    thermalHeadroom10s, prev.coolLock, powerSave, deviceIdle, lightDeviceIdle,
                    screenInteractive, appForeground, networkOnline, unmeteredNetwork,
                    dataSaverRestricted, now);
            currentSnapshot = next;
        }
        notifySnapshotChanged(prev, next);
    }

    /** Pure-JVM test reset. */
    public static void resetForTest() {
        synchronized (STATE_LOCK) {
            appContext = null;
            currentSnapshot = DEFAULT_SNAPSHOT;
            busInitialized.set(false);
            osReceiverRegistered.set(false);
            thermalListenerRegistered.set(false);
            networkCallbackRegistered.set(false);
            mainOsReceiver = null;
            lazyBatteryReceiver = null;
            lazyBatteryReceiverActive = false;
            thermalStatusListenerRef = null;
            defaultNetworkCallbackRef = null;
            lastHeadroomSampleElapsedMs = 0L;
            headroomSampleInFlight.set(false);
            lastBatteryRefreshElapsedMs = 0L;
            maintenanceTasks.clear();
            maintenanceDrainScheduled.set(false);
        }
    }
}
