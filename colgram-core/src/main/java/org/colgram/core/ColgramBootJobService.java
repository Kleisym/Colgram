package org.colgram.core;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.os.Build;
import android.os.UserManager;
import android.util.Log;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Bridges a boot broadcast to the foreground service.
 *
 * Starting the service directly from BroadcastReceiver.onReceive() does not work on Android
 * 12+: startForegroundService() from the background throws ForegroundServiceStartNotAllowedException
 * unless the app holds one of the documented exemptions, and BOOT_COMPLETED is not one of
 * them. The start was therefore caught, logged and silently lost — which is why nothing
 * synced until the user opened the app.
 *
 * A running job IS one of those exemptions, so the receiver schedules this job instead and the
 * service starts from inside it. setPersisted(true) re-registers the job across reboots, so
 * this does not depend on the broadcast being delivered at all.
 */
public class ColgramBootJobService extends JobService {

    private static final String TAG = "ColgramBootJob";
    static final int JOB_ID = 8801;
    static final int PROXY_REFRESH_JOB_ID = 8802;
    static final int STORAGE_OPTIMIZE_JOB_ID = 8803;
    static final int DEFENDER_HEAL_JOB_ID = 8804;
    static final int NO_EXEMPT_FALLBACK_JOB_ID = 8805;
    static final long PROXY_REFRESH_INTERVAL_MS = 60L * 60L * 1000L;
    static final long PROXY_REFRESH_HEALTHY_INTERVAL_MS = 6L * 60L * 60L * 1000L;
    static final long STORAGE_OPTIMIZE_INTERVAL_MS = 6L * 60L * 60L * 1000L;
    static final long DEFENDER_HEAL_INTERVAL_MS = 24L * 60L * 60L * 1000L;
    static final long NO_EXEMPT_FALLBACK_INTERVAL_MS = 60L * 60L * 1000L;
    static final long NO_EXEMPT_FALLBACK_NO_FGS_INTERVAL_MS = 20L * 60L * 1000L;
    static final long NO_EXEMPT_FALLBACK_HEALTHY_INTERVAL_MS = 6L * 60L * 60L * 1000L;
    static final long RECOVERY_MIN_DELAY_MS = 1_000L;
    static final long RECOVERY_MAX_DELAY_MS = 60L * 60L * 1000L;
    static final long RECOVERY_DEADLINE_SLACK_MS = 60_000L;
    private static final long BG_DEFENDER_COOLDOWN_MS = 24L * 60L * 60L * 1000L;

    private static volatile long lastBgDefenderRunMs = 0L;
    private static volatile java.lang.reflect.Field cachedStorageDirtyField;
    private static volatile java.lang.reflect.Field cachedStorageLastScanField;
    private static volatile boolean storageDirtyReflectionChecked = false;
    private static final ConcurrentHashMap<Integer, AtomicBoolean> ACTIVE_FINISH_GUARDS =
            new ConcurrentHashMap<>();

    static boolean isUserUnlocked(Context context) {
        if (Build.VERSION.SDK_INT < 24 || context == null) {
            return true;
        }
        try {
            UserManager um = (UserManager) context.getSystemService(Context.USER_SERVICE);
            return um == null || um.isUserUnlocked();
        } catch (Throwable ignored) {
            return true;
        }
    }

    static long[] computeRecoveryJobWindowMs(long delayMs) {
        long minLatency = Math.max(RECOVERY_MIN_DELAY_MS, Math.min(delayMs, RECOVERY_MAX_DELAY_MS));
        long overrideDeadline = minLatency + RECOVERY_DEADLINE_SLACK_MS;
        return new long[]{minLatency, overrideDeadline};
    }

    static boolean shouldKeepProxyRefreshJob(boolean allowMetered, boolean alwaysBg, boolean broadcastActive) {
        return allowMetered || alwaysBg || broadcastActive;
    }

    static boolean shouldRestartFgsFromPeriodicJob(boolean serviceRunning,
                                                   boolean canStartFgs,
                                                   boolean alwaysBg,
                                                   boolean hasBots,
                                                   boolean broadcastActive) {
        return !serviceRunning && canStartFgs && (alwaysBg || hasBots || broadcastActive);
    }

    static boolean shouldScheduleNoExemptFallback(boolean batteryExempt,
                                                  boolean alwaysBg,
                                                  boolean hasBots,
                                                  boolean broadcastActive) {
        return !batteryExempt && (alwaysBg || hasBots || broadcastActive);
    }

    /** Schedule a dedicated one-shot recovery job (JOB_ID 8801) even if periodic job 8802 is already pending. */
    public static void scheduleRecoveryJob(Context context, long delayMs) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        try {
            JobScheduler js = (JobScheduler) app.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) {
                Log.w(TAG, "JobScheduler unavailable for recovery job");
                return;
            }
            long[] window = computeRecoveryJobWindowMs(delayMs);
            JobInfo job = new JobInfo.Builder(JOB_ID,
                    new ComponentName(app.getPackageName(), ColgramBootJobService.class.getName()))
                    .setMinimumLatency(window[0])
                    .setOverrideDeadline(window[1])
                    .setPersisted(true)
                    .build();
            int result = js.schedule(job);
            Log.i(TAG, "recovery job scheduled (delay=" + window[0] + "ms, deadline=" + window[1] + "ms): "
                    + (result == JobScheduler.RESULT_SUCCESS ? "ok" : "REJECTED"));
        } catch (Throwable t) {
            Log.w(TAG, "could not schedule recovery job: " + t.getMessage());
        }
    }

    static long computeNoExemptFallbackIntervalMs(int silentDropStreak,
                                                  boolean hasBots,
                                                  boolean broadcastActive) {
        if (silentDropStreak <= 0 && !hasBots && !broadcastActive) {
            return NO_EXEMPT_FALLBACK_HEALTHY_INTERVAL_MS;
        }
        return NO_EXEMPT_FALLBACK_INTERVAL_MS;
    }

    static long computeNoExemptFallbackIntervalMs(int silentDropStreak,
                                                  boolean hasBots,
                                                  boolean broadcastActive,
                                                  boolean alwaysBg,
                                                  boolean fgsRunning) {
        if (!fgsRunning && alwaysBg) {
            return NO_EXEMPT_FALLBACK_NO_FGS_INTERVAL_MS;
        }
        return computeNoExemptFallbackIntervalMs(silentDropStreak, hasBots, broadcastActive);
    }

    static long computeProxyRefreshIntervalMs(boolean autoProxy,
                                              boolean strictL3,
                                              boolean hasBots,
                                              boolean broadcastActive,
                                              boolean transportHealthy) {
        if (transportHealthy && !strictL3 && !hasBots && !broadcastActive) {
            return PROXY_REFRESH_HEALTHY_INTERVAL_MS;
        }
        return PROXY_REFRESH_INTERVAL_MS;
    }

    private static boolean isStorageDirtySinceLastScan() {
        try {
            if (!storageDirtyReflectionChecked) {
                storageDirtyReflectionChecked = true;
                try {
                    java.lang.reflect.Field f = ColgramStorageCapEnforcer.class.getDeclaredField("dirtySinceLastScan");
                    f.setAccessible(true);
                    cachedStorageDirtyField = f;
                } catch (Throwable ignored) {}
                try {
                    java.lang.reflect.Field f2 = ColgramStorageCapEnforcer.class.getDeclaredField("lastFullDiskScanAtMs");
                    f2.setAccessible(true);
                    cachedStorageLastScanField = f2;
                } catch (Throwable ignored) {}
            }
            java.lang.reflect.Field lastScanField = cachedStorageLastScanField;
            if (lastScanField != null) {
                long lastScan = lastScanField.getLong(null);
                if (lastScan <= 0L) {
                    return true;
                }
            }
            java.lang.reflect.Field dirtyField = cachedStorageDirtyField;
            if (dirtyField != null) {
                Object val = dirtyField.get(null);
                if (val instanceof AtomicBoolean) {
                    return ((AtomicBoolean) val).get();
                }
            }
        } catch (Throwable ignored) {}
        return true;
    }

    /** Lightweight periodic fallback when battery exemption is not granted (no FGS required). */
    public static void scheduleNoExemptFallbackJob(Context context) {
        if (context == null || !isUserUnlocked(context)) {
            return;
        }
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        try {
            ColgramConfig.init(app);
            JobScheduler js = (JobScheduler) app.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            boolean hasBots = ColgramForegroundService.hasConfiguredBotTokens(app);
            boolean broadcastActive = ColgramColemailerEngine.isBackgroundBroadcastActive();
            boolean need = shouldScheduleNoExemptFallback(
                    ColgramPowerGuard.isBatteryExemptionGranted(app),
                    ColgramConfig.isAlwaysBackgroundEnabled(),
                    hasBots,
                    broadcastActive);
            if (!need) {
                js.cancel(NO_EXEMPT_FALLBACK_JOB_ID);
                return;
            }
            boolean alwaysBg = ColgramConfig.isAlwaysBackgroundEnabled();
            boolean fgsRunning = ColgramForegroundService.isServiceRunning();
            long intervalMs = computeNoExemptFallbackIntervalMs(
                    ColgramForegroundService.getSmartPulseSilentDropStreak(),
                    hasBots,
                    broadcastActive,
                    alwaysBg,
                    fgsRunning);
            boolean requireBatteryNotLow = !hasBots && !broadcastActive && !(!fgsRunning && alwaysBg);
            if (Build.VERSION.SDK_INT >= 24) {
                JobInfo existing = js.getPendingJob(NO_EXEMPT_FALLBACK_JOB_ID);
                if (existing != null
                        && existing.getIntervalMillis() == intervalMs
                        && existing.getNetworkType() == JobInfo.NETWORK_TYPE_ANY
                        && (Build.VERSION.SDK_INT < 26 || existing.isRequireBatteryNotLow() == requireBatteryNotLow)) {
                    return;
                }
            }
            JobInfo.Builder builder = new JobInfo.Builder(NO_EXEMPT_FALLBACK_JOB_ID,
                    new ComponentName(app.getPackageName(), ColgramBootJobService.class.getName()))
                    .setPeriodic(intervalMs)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true);
            if (Build.VERSION.SDK_INT >= 26 && requireBatteryNotLow) {
                builder.setRequiresBatteryNotLow(true);
            }
            int result = js.schedule(builder.build());
            Log.i(TAG, "no-exempt periodic fallback job scheduled (" + (intervalMs / 60_000L) + "m, batNotLow="
                    + requireBatteryNotLow + "): "
                    + (result == JobScheduler.RESULT_SUCCESS ? "ok" : "REJECTED"));
        } catch (Throwable t) {
            Log.w(TAG, "could not schedule no-exempt fallback job: " + t.getMessage());
        }
    }

    public static void cancelNoExemptFallbackJob(Context context) {
        if (context == null) return;
        try {
            JobScheduler js = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js != null) js.cancel(NO_EXEMPT_FALLBACK_JOB_ID);
        } catch (Throwable ignored) {}
    }

    private static final java.util.concurrent.ThreadPoolExecutor BG_JOB_EXECUTOR = createBgJobExecutor();

    private static java.util.concurrent.ThreadPoolExecutor createBgJobExecutor() {
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(
                1, 1, 30L, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(() -> {
                        try {
                            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                        } catch (Throwable ignored) {}
                        r.run();
                    }, "colgram-boot-job-bg");
                    t.setDaemon(true);
                    return t;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /** Queue the bridge job. Safe to call from any context and any thread. */
    public static void schedule(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        try {
            JobScheduler js = (JobScheduler) app.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) {
                Log.w(TAG, "JobScheduler unavailable");
                return;
            }
            boolean shouldScheduleBridge = true;
            if (Build.VERSION.SDK_INT >= 24 && js.getPendingJob(JOB_ID) != null) {
                shouldScheduleBridge = false;
            } else if (ColgramForegroundService.isServiceRunning()) {
                shouldScheduleBridge = false;
            }
            if (shouldScheduleBridge) {
                JobInfo job = new JobInfo.Builder(JOB_ID,
                        new ComponentName(app.getPackageName(), ColgramBootJobService.class.getName()))
                        .setMinimumLatency(3000L)
                        .setOverrideDeadline(60_000L)
                        .setPersisted(true)
                        .build();
                int result = js.schedule(job);
                Log.i(TAG, "boot bridge job scheduled: "
                        + (result == JobScheduler.RESULT_SUCCESS ? "ok" : "REJECTED"));
            }
            if (isUserUnlocked(app)) {
                scheduleProxyRefresh(app);
                scheduleStorageOptimize(app);
                scheduleDefenderHeal(app);
                scheduleNoExemptFallbackJob(app);
            }
        } catch (Throwable t) {
            Log.w(TAG, "could not schedule boot bridge: " + t.getMessage());
        }
    }

    /** App-startup helper: refreshes periodic jobs without overwriting pending JOB_ID=8801 or running FGS. */
    public static void scheduleFromAppStartup(Context context) {
        if (context == null || !isUserUnlocked(context)) {
            return;
        }
        schedule(context);
    }

    /** Register a battery-safe 24-hour idle periodic Defender self-heal job (honors opt-out toggle). */
    public static void scheduleDefenderHeal(Context context) {
        if (context == null) return;
        try {
            ColgramConfig.init(context);
            JobScheduler js = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            if (!ColgramConfig.isDefenderEnabled() || !ColgramConfig.isDefenderBackgroundHealEnabled()) {
                js.cancel(DEFENDER_HEAL_JOB_ID);
                return;
            }
            if (android.os.Build.VERSION.SDK_INT >= 24) {
                JobInfo existing = js.getPendingJob(DEFENDER_HEAL_JOB_ID);
                if (existing != null && existing.getIntervalMillis() == DEFENDER_HEAL_INTERVAL_MS
                        && existing.isRequireDeviceIdle()) {
                    return;
                }
            }
            JobInfo.Builder builder = new JobInfo.Builder(DEFENDER_HEAL_JOB_ID,
                    new ComponentName(context.getPackageName(), ColgramBootJobService.class.getName()))
                    .setPeriodic(DEFENDER_HEAL_INTERVAL_MS)
                    .setRequiresDeviceIdle(true)
                    .setPersisted(true);
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                builder.setRequiresBatteryNotLow(true);
            }
            int result = js.schedule(builder.build());
            Log.i(TAG, "persistent defender self-heal job scheduled (24h idle): "
                    + (result == JobScheduler.RESULT_SUCCESS ? "ok" : "REJECTED"));
        } catch (Throwable t) {
            Log.w(TAG, "could not schedule defender self-heal job: " + t.getMessage());
        }
    }

    /** Register a persistent 6-hour idle/charging-aware background storage cap / deduplication / compression job. */
    public static void scheduleStorageOptimize(Context context) {
        if (context == null) return;
        try {
            ColgramShieldConfig.init(context);
            boolean capEnabled = ColgramShieldConfig.isStorageCapEnabled();
            JobScheduler js = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            JobInfo existing = android.os.Build.VERSION.SDK_INT >= 24
                    ? js.getPendingJob(STORAGE_OPTIMIZE_JOB_ID)
                    : null;
            boolean wantIdle = capEnabled;
            boolean wantCharging = !capEnabled;
            if (existing != null
                    && existing.isRequireCharging() == wantCharging
                    && existing.isRequireDeviceIdle() == wantIdle) {
                return;
            }
            JobInfo.Builder builder = new JobInfo.Builder(STORAGE_OPTIMIZE_JOB_ID,
                    new ComponentName(context.getPackageName(), ColgramBootJobService.class.getName()))
                    .setPeriodic(STORAGE_OPTIMIZE_INTERVAL_MS)
                    .setPersisted(true);
            if (wantCharging) {
                builder.setRequiresCharging(true);
            } else {
                // Idle + battery-not-low prevents storage sweeps from waking an active phone on battery.
                builder.setRequiresDeviceIdle(true);
            }
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                builder.setRequiresBatteryNotLow(true);
            }
            int result = js.schedule(builder.build());
            Log.i(TAG, "persistent storage optimizer job scheduled (6h, cap=" + capEnabled + ", idle=" + wantIdle + "): "
                    + (result == JobScheduler.RESULT_SUCCESS ? "ok" : "REJECTED"));
        } catch (Throwable t) {
            Log.w(TAG, "could not schedule persistent storage optimizer: " + t.getMessage());
        }
    }

    static boolean shouldAllowMeteredProxyRefreshJob(boolean autoProxyEnabled, boolean strictL3, boolean hasBots) {
        return autoProxyEnabled || strictL3 || hasBots;
    }

    /** Register a >=60m proxy refresh job; skips metered LTE unless autoProxyEnabled || strictL3 || hasBots. */
    public static void scheduleProxyRefresh(Context context) {
        if (context == null) return;
        try {
            ColgramConfig.init(context);
            JobScheduler js = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            boolean autoProxy = ColgramConfig.isAutoProxyEnabled();
            boolean strictL3 = ColgramDpiBypass.isStrictL3WhitelistDetected();
            boolean hasBots = ColgramForegroundService.hasConfiguredBotTokens(context);
            boolean allowMetered = shouldAllowMeteredProxyRefreshJob(autoProxy, strictL3, hasBots);
            boolean broadcastActive = ColgramColemailerEngine.isBackgroundBroadcastActive();
            if (!shouldKeepProxyRefreshJob(allowMetered, ColgramConfig.isAlwaysBackgroundEnabled(), broadcastActive)) {
                js.cancel(PROXY_REFRESH_JOB_ID);
                return;
            }
            boolean transportHealthy = ColgramForegroundService.isTransportHealthyForBootJob();
            if (transportHealthy && ColgramDpiBypass.isNetPulseV2Active()
                    && !autoProxy && !strictL3 && !hasBots && !broadcastActive) {
                js.cancel(PROXY_REFRESH_JOB_ID);
                return;
            }
            long intervalMs = computeProxyRefreshIntervalMs(
                    autoProxy, strictL3, hasBots, broadcastActive, transportHealthy);
            boolean healthyIdle = transportHealthy && !strictL3 && !hasBots && !broadcastActive;
            int requiredNet = (!healthyIdle && (allowMetered || broadcastActive))
                    ? JobInfo.NETWORK_TYPE_ANY
                    : JobInfo.NETWORK_TYPE_UNMETERED;
            boolean requireBatteryNotLow = healthyIdle || !allowMetered;
            if (android.os.Build.VERSION.SDK_INT >= 24) {
                JobInfo existing = js.getPendingJob(PROXY_REFRESH_JOB_ID);
                if (existing != null
                        && existing.getIntervalMillis() == intervalMs
                        && existing.getNetworkType() == requiredNet
                        && (android.os.Build.VERSION.SDK_INT < 26
                                || existing.isRequireBatteryNotLow() == requireBatteryNotLow)) {
                    return;
                }
            }
            JobInfo.Builder builder = new JobInfo.Builder(PROXY_REFRESH_JOB_ID,
                    new ComponentName(context.getPackageName(), ColgramBootJobService.class.getName()))
                    .setPeriodic(intervalMs)
                    .setRequiredNetworkType(requiredNet)
                    .setPersisted(true);
            if (android.os.Build.VERSION.SDK_INT >= 26 && requireBatteryNotLow) {
                builder.setRequiresBatteryNotLow(true);
            }
            int result = js.schedule(builder.build());
            Log.i(TAG, "persistent proxy refresh scheduled (" + (intervalMs / 60_000L) + "m, metered=" + allowMetered + "): "
                    + (result == JobScheduler.RESULT_SUCCESS ? "ok" : "REJECTED"));
        } catch (Throwable t) {
            Log.w(TAG, "could not schedule persistent proxy refresh: " + t.getMessage());
        }
    }

    private static boolean canStartForegroundServiceFromJob(Context app) {
        return android.os.Build.VERSION.SDK_INT < 31
                || ColgramUiBridge.isAppInForeground()
                || ColgramPowerGuard.isBatteryExemptionGranted(app);
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        if (params != null && params.getJobId() == STORAGE_OPTIMIZE_JOB_ID) {
            if (!isStorageDirtySinceLastScan()) {
                Log.i(TAG, "persistent storage optimizer skipped (clean since last scan)");
                return false;
            }
            Log.i(TAG, "persistent storage optimizer job running");
            final android.content.Context app = getApplicationContext();
            BG_JOB_EXECUTOR.execute(() -> {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Throwable ignored) {}
                try {
                    ColgramStorageCapEnforcer.enforceIfNeeded(app, false);
                    ColgramUnlimitedMemory.runScheduledMaintenanceSync(app, true);
                    ColgramUnlimitedMemory.trimTransientMemoryIfNeeded(app);
                } catch (Throwable ignored) {
                } finally {
                    try { jobFinished(params, false); } catch (Throwable ignored) {}
                }
            });
            return true;
        }
        if (params != null && params.getJobId() == DEFENDER_HEAL_JOB_ID) {
            final android.content.Context app = getApplicationContext();
            BG_JOB_EXECUTOR.execute(() -> {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Throwable ignored) {}
                try {
                    ColgramConfig.init(app);
                    if (ColgramConfig.isDefenderEnabled()
                            && ColgramConfig.isDefenderBackgroundHealEnabled()
                            && !ColgramPowerGuard.shouldThrottle(app)) {
                        lastBgDefenderRunMs = System.currentTimeMillis();
                        ColgramSecurityDefender.runFullAuditAndHeal(app, "scheduled-bg");
                    }
                } catch (Throwable ignored) {
                } finally {
                    jobFinished(params, false);
                }
            });
            return true;
        }
        if (params != null && params.getJobId() == NO_EXEMPT_FALLBACK_JOB_ID) {
            final Context app = getApplicationContext();
            BG_JOB_EXECUTOR.execute(() -> {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Throwable ignored) {}
                try {
                    if (!isUserUnlocked(app)) {
                        return;
                    }
                    ColgramConfig.init(app);
                    boolean alwaysBg = ColgramConfig.isAlwaysBackgroundEnabled();
                    boolean hasBots = ColgramForegroundService.hasConfiguredBotTokens(app);
                    boolean broadcastActive = ColgramColemailerEngine.isBackgroundBroadcastActive();
                    if (!alwaysBg && !hasBots && !broadcastActive) {
                        cancelNoExemptFallbackJob(app);
                        return;
                    }
                    if (ColgramPowerGuard.isBatteryExemptionGranted(app)) {
                        cancelNoExemptFallbackJob(app);
                        if (ColgramForegroundService.shouldRunPinnedForegroundService(
                                alwaysBg, hasBots, broadcastActive, ColgramConfig.isPinnedBackgroundNotificationEnabled())) {
                            if (!ColgramForegroundService.isServiceRunning()) {
                                ColgramForegroundService.start(app);
                            }
                            return;
                        }
                    }
                    boolean throttled = ColgramPowerGuard.shouldThrottle(app);
                    boolean anyConnected = ColgramForegroundService.isAnyAccountTelegramConnected();
                    boolean carrierHealthy = ColgramForegroundService.isTransportHealthyForBootJob();
                    // CryoPulse Rule D: skip <1ms when any human account is already connected & carrier is healthy.
                    if (anyConnected && carrierHealthy && !hasBots && !broadcastActive) {
                        return;
                    }
                    if (alwaysBg && !anyConnected) {
                        ColgramForegroundService.ensureTelegramApplicationInitedOnMainThread(app, 2_000L);
                    }
                    if (!ColgramDpiBypass.wasExplicitlyStopped() && !ColgramDpiBypass.isBound() && !throttled) {
                        ColgramDpiBypass.restartIfDeadAndWait(1500L);
                    }
                    if (hasBots) {
                        ColgramBotSync.ensureAllAccountsSynced(app, "no-exempt-fallback");
                    }
                    if (alwaysBg && !throttled && !(anyConnected && carrierHealthy)) {
                        boolean triggerGetDiff = !anyConnected
                                && (!ColgramProxyManager.isTelegramConnected()
                                        || !ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(
                                                ColgramForegroundService.PUSH_RX_FRESHNESS_WAKE_MS));
                        ColgramForegroundService.kickActiveHumanAccounts(true, triggerGetDiff);
                    }
                    if (broadcastActive) {
                        kickBroadcastSchedulerIfActive(app);
                    }
                } catch (Throwable ignored) {
                } finally {
                    try { jobFinished(params, false); } catch (Throwable ignored) {}
                }
            });
            return true;
        }
        if (params != null && params.getJobId() == PROXY_REFRESH_JOB_ID) {
            final android.content.Context app = getApplicationContext();
            final AtomicBoolean finished = new AtomicBoolean(false);
            AtomicBoolean prev = ACTIVE_FINISH_GUARDS.put(PROXY_REFRESH_JOB_ID, finished);
            if (prev != null) {
                prev.set(true);
            }
            final Runnable finishOnce = () -> {
                ACTIVE_FINISH_GUARDS.remove(PROXY_REFRESH_JOB_ID, finished);
                if (finished.compareAndSet(false, true)) {
                    try {
                        jobFinished(params, false);
                    } catch (Throwable ignored) {}
                }
            };
            BG_JOB_EXECUTOR.execute(() -> {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Throwable ignored) {}
                boolean asyncCallbackOwned = false;
                try {
                    if (!isUserUnlocked(app)) {
                        return;
                    }
                    ColgramConfig.init(app);
                    boolean localHealthy = ColgramDpiBypass.isBound()
                            && !ColgramDpiBypass.isStrictL3WhitelistDetected();
                    boolean telegramConnected = ColgramProxyManager.isTelegramConnected();
                    if (!ColgramDpiBypass.wasExplicitlyStopped() && !ColgramDpiBypass.isBound()
                            && !ColgramPowerGuard.shouldThrottle(app)) {
                        ColgramDpiBypass.restartIfDeadAndWait(1500L);
                        localHealthy = ColgramDpiBypass.isBound()
                                && !ColgramDpiBypass.isStrictL3WhitelistDetected();
                    }
                    boolean screenInteractive = ColgramPowerGuard.isScreenInteractive(app);
                    boolean throttled = ColgramPowerGuard.shouldThrottle(app);
                    boolean alwaysBg = ColgramConfig.isAlwaysBackgroundEnabled();
                    boolean hasBots = ColgramForegroundService.hasConfiguredBotTokens(app);
                    boolean broadcastActive = ColgramColemailerEngine.isBackgroundBroadcastActive();
                    boolean cellularNow = ColgramDpiBypass.isCellularNetwork();
                    boolean autoProxy = ColgramConfig.isAutoProxyEnabled();
                    boolean strictL3 = ColgramDpiBypass.isStrictL3WhitelistDetected();
                    boolean inForeground = ColgramUiBridge.isAppInForeground();
                    boolean suppressBgCellularCatalog = shouldSuppressBackgroundCellularCatalog(
                            inForeground,
                            cellularNow,
                            localHealthy,
                            telegramConnected,
                            autoProxy);
                    // On metered cellular in background, skip catalog refresh completely unless autoProxy || strictL3.
                    boolean skipMeteredCatalog = !inForeground && cellularNow && !autoProxy && !strictL3;
                    boolean needCatalogDiscovery = ColgramProxyManager.catalogDiscoveryNeeded()
                            && !throttled
                            && !suppressBgCellularCatalog
                            && !skipMeteredCatalog;
                    boolean recentRx = ColgramDpiBypass.hasRecentRxWithin(180_000L);
                    boolean canSkipInBackground = shouldSkipBackgroundJob(
                            inForeground,
                            hasBots,
                            alwaysBg,
                            localHealthy,
                            telegramConnected,
                            throttled,
                            needCatalogDiscovery,
                            screenInteractive,
                            recentRx);
                    if (canSkipInBackground) {
                        if (ColgramForegroundService.shouldRunPinnedForegroundService(
                                alwaysBg, hasBots, broadcastActive, ColgramConfig.isPinnedBackgroundNotificationEnabled())
                                && shouldRestartFgsFromPeriodicJob(
                                        ColgramForegroundService.isServiceRunning(),
                                        canStartForegroundServiceFromJob(app),
                                        alwaysBg,
                                        hasBots,
                                        broadcastActive)) {
                            ColgramForegroundService.start(app);
                        }
                        if (broadcastActive) {
                            kickBroadcastSchedulerIfActive(app);
                        }
                        return;
                    }
                    if (!telegramConnected && alwaysBg && !throttled) {
                        ColgramDpiBypass.reapStaleSessions(30_000L, 60_000L);
                        ColgramForegroundService.kickActiveHumanAccounts(false, false);
                        ColgramProxyManager.tgnetSoftResume("boot-job-bg-recovery");
                    }
                    if (skipMeteredCatalog) {
                        if (ColgramForegroundService.shouldRunPinnedForegroundService(
                                alwaysBg, hasBots, broadcastActive, ColgramConfig.isPinnedBackgroundNotificationEnabled())
                                && shouldRestartFgsFromPeriodicJob(
                                        ColgramForegroundService.isServiceRunning(),
                                        canStartForegroundServiceFromJob(app),
                                        alwaysBg,
                                        hasBots,
                                        broadcastActive)) {
                            ColgramForegroundService.start(app);
                        }
                        if (hasBots && alwaysBg) {
                            ColgramBotSync.ensureAllAccountsSynced(app, "periodic-job");
                        }
                        return;
                    }
                    Log.i(TAG, "persistent proxy refresh job running");
                    asyncCallbackOwned = true;
                    ColgramProxyManager.refreshProxySourcesInBackground(app, () -> {
                        try {
                            boolean nowAlwaysBg = ColgramConfig.isAlwaysBackgroundEnabled();
                            boolean nowHasBots = ColgramForegroundService.hasConfiguredBotTokens(app);
                            boolean nowBroadcast = ColgramColemailerEngine.isBackgroundBroadcastActive();
                            if (ColgramForegroundService.shouldRunPinnedForegroundService(
                                    nowAlwaysBg, nowHasBots, nowBroadcast, ColgramConfig.isPinnedBackgroundNotificationEnabled())
                                    && shouldRestartFgsFromPeriodicJob(
                                            ColgramForegroundService.isServiceRunning(),
                                            canStartForegroundServiceFromJob(app),
                                            nowAlwaysBg,
                                            nowHasBots,
                                            nowBroadcast)) {
                                ColgramForegroundService.start(app);
                            }
                            if (nowAlwaysBg && nowHasBots) {
                                ColgramBotSync.ensureAllAccountsSynced(app, "periodic-job");
                            }
                            ColgramUnlimitedMemory.trimTransientMemoryIfNeeded(app);
                        } catch (Throwable ignored) {
                        } finally {
                            finishOnce.run();
                        }
                    });
                } catch (Throwable ignored) {
                } finally {
                    if (!asyncCallbackOwned) {
                        finishOnce.run();
                    }
                }
            });
            return true;
        }
        Log.i(TAG, "boot bridge job running");
        final android.content.Context app = getApplicationContext();
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicBoolean prevCancel = ACTIVE_FINISH_GUARDS.put(JOB_ID, cancelled);
        if (prevCancel != null) {
            prevCancel.set(true);
        }
        BG_JOB_EXECUTOR.execute(() -> {
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            } catch (Throwable ignored) {}
            try {
                if (!isUserUnlocked(app)) {
                    Log.i(TAG, "boot bridge deferred: CE storage still locked");
                    return;
                }
                ColgramConfig.init(app);
                boolean alwaysBg = ColgramConfig.isAlwaysBackgroundEnabled();
                boolean hasBots = ColgramForegroundService.hasConfiguredBotTokens(app);
                boolean broadcastActive = ColgramColemailerEngine.isBackgroundBroadcastActive();
                if (alwaysBg || hasBots || broadcastActive) {
                    // Cold reboot fix: initialize ApplicationLoader on the main thread before
                    // kicking human accounts so MTProto sync & anti-delete work without opening UI.
                    ColgramForegroundService.ensureTelegramApplicationInitedOnMainThread(app, 2_000L);
                }
                boolean shouldPinFgs = ColgramForegroundService.shouldRunPinnedForegroundService(
                        alwaysBg, hasBots, broadcastActive, ColgramConfig.isPinnedBackgroundNotificationEnabled());
                if (canStartForegroundServiceFromJob(app) && shouldPinFgs) {
                    cancelNoExemptFallbackJob(app);
                    ColgramForegroundService.start(app);
                } else {
                    if (alwaysBg
                            && !ColgramDpiBypass.wasExplicitlyStopped()
                            && !ColgramDpiBypass.isBound()) {
                        ColgramDpiBypass.restartIfDeadAndWait(1500L);
                    }
                    if (canStartForegroundServiceFromJob(app)) {
                        cancelNoExemptFallbackJob(app);
                    } else if (shouldScheduleNoExemptFallback(false, alwaysBg, hasBots, broadcastActive)) {
                        scheduleNoExemptFallbackJob(app);
                    }
                }
                if (alwaysBg) {
                    ColgramForegroundService.kickActiveHumanAccounts(true, true);
                }
                ColgramBotSync.ensureAllAccountsSynced(app, "boot-job");
                kickBroadcastSchedulerIfActive(app);
                if (alwaysBg || hasBots || broadcastActive) {
                    ColgramForegroundService.scheduleDozeKeepalive(app);
                }
                scheduleProxyRefresh(app);
                scheduleDefenderHeal(app);
                if (ColgramConfig.isDefenderEnabled()) {
                    ColgramSecurityDefender.runStartupAutoHeal(app);
                }
                if ((alwaysBg || hasBots || broadcastActive)
                        && !ColgramForegroundService.isServiceRunning()) {
                    long waitDeadline = android.os.SystemClock.elapsedRealtime() + 12_000L;
                    while (!cancelled.get() && android.os.SystemClock.elapsedRealtime() < waitDeadline) {
                        if (ColgramForegroundService.isTransportConnectedNow()
                                && ColgramForegroundService.isAnyAccountTelegramConnected()) {
                            break;
                        }
                        try {
                            Thread.sleep(500L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                ACTIVE_FINISH_GUARDS.remove(JOB_ID, cancelled);
                try { jobFinished(params, false); } catch (Throwable ignored) {}
            }
        });
        return true;
    }

    static boolean shouldSuppressBackgroundCellularCatalog(
            boolean inForeground, boolean cellular, boolean localHealthy,
            boolean telegramConnected, boolean autoProxyEnabled) {
        return !inForeground && cellular && localHealthy && telegramConnected && !autoProxyEnabled;
    }

    static boolean shouldSkipBackgroundJob(boolean inForeground,
                                           boolean hasBots,
                                           boolean alwaysBackground,
                                           boolean localHealthy,
                                           boolean telegramConnected,
                                           boolean throttled,
                                           boolean needCatalogDiscovery,
                                           boolean screenInteractive,
                                           boolean hasRecentRx) {
        if (inForeground || hasBots || needCatalogDiscovery) return false;
        if (!telegramConnected && !throttled && (alwaysBackground || !localHealthy)) {
            return false;
        }
        return !screenInteractive || hasRecentRx || telegramConnected || localHealthy;
    }

    private static void kickBroadcastSchedulerIfActive(Context app) {
        try {
            if (app != null) {
                ColgramConfig.init(app);
            }
            if (ColgramConfig.isBroadcasterEnabled()
                    && ColgramColemailerEngine.getInstance().hasActiveCampaigns()) {
                Class<?> bridge = Class.forName("org.telegram.messenger.ColgramNativeColemailerBridge");
                bridge.getMethod("startScheduler").invoke(null);
            }
        } catch (Throwable t) {
            Log.w(TAG, "broadcast scheduler kick failed: " + t.getMessage());
        }
    }

    private static void maybeRunBackgroundDefenderHeal(Context app, String trigger) {
        if (app == null || !ColgramConfig.isDefenderEnabled() || !ColgramConfig.isDefenderBackgroundHealEnabled()) {
            return;
        }
        if (ColgramPowerGuard.shouldThrottle(app)) return;
        long now = System.currentTimeMillis();
        if (now - lastBgDefenderRunMs < BG_DEFENDER_COOLDOWN_MS) return;
        lastBgDefenderRunMs = now;
        ColgramSecurityDefender.runFullAuditAndHeal(app, trigger);
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        if (params != null && params.getJobId() == JOB_ID) {
            AtomicBoolean cancelled = ACTIVE_FINISH_GUARDS.remove(JOB_ID);
            if (cancelled != null) {
                cancelled.set(true);
            }
        } else if (params != null && params.getJobId() == PROXY_REFRESH_JOB_ID) {
            AtomicBoolean guard = ACTIVE_FINISH_GUARDS.remove(PROXY_REFRESH_JOB_ID);
            if (guard != null) {
                guard.set(true);
            }
            ColgramProxyManager.cancelScheduledCatalogCheck();
        }
        return false;
    }
}
