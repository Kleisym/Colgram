package org.colgram.core;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.util.Log;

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
    static final long PROXY_REFRESH_INTERVAL_MS = 60L * 60L * 1000L;
    static final long STORAGE_OPTIMIZE_INTERVAL_MS = 6L * 60L * 60L * 1000L;
    static final long DEFENDER_HEAL_INTERVAL_MS = 24L * 60L * 60L * 1000L;
    private static final long BG_DEFENDER_COOLDOWN_MS = 24L * 60L * 60L * 1000L;

    private static volatile long lastBgDefenderRunMs = 0L;

    private static final java.util.concurrent.ExecutorService BG_JOB_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "colgram-boot-job-bg");
                t.setDaemon(true);
                return t;
            });

    /** Queue the bridge job. Safe to call from any context and any thread. */
    public static void schedule(Context context) {
        if (context == null) {
            return;
        }
        try {
            JobScheduler js = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) {
                Log.w(TAG, "JobScheduler unavailable");
                return;
            }
            // No override deadline: with no functional constraints it only produced a JobInfo
            // warning and did not improve latency.
            JobInfo job = new JobInfo.Builder(JOB_ID,
                    new ComponentName(context.getPackageName(), ColgramBootJobService.class.getName()))
                    .setMinimumLatency(3000L)
                    .setPersisted(true)
                    .build();
            int result = js.schedule(job);
            Log.i(TAG, "boot bridge job scheduled: "
                    + (result == JobScheduler.RESULT_SUCCESS ? "ok" : "REJECTED"));
            scheduleProxyRefresh(context);
            scheduleStorageOptimize(context);
            scheduleDefenderHeal(context);
        } catch (Throwable t) {
            Log.w(TAG, "could not schedule boot bridge: " + t.getMessage());
        }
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
            boolean allowMetered = shouldAllowMeteredProxyRefreshJob(
                    ColgramConfig.isAutoProxyEnabled(),
                    ColgramDpiBypass.isStrictL3WhitelistDetected(),
                    ColgramForegroundService.hasConfiguredBotTokens(context));
            if (!allowMetered && !ColgramConfig.isAlwaysBackgroundEnabled()) {
                js.cancel(PROXY_REFRESH_JOB_ID);
                return;
            }
            int requiredNet = allowMetered ? JobInfo.NETWORK_TYPE_ANY : JobInfo.NETWORK_TYPE_UNMETERED;
            if (android.os.Build.VERSION.SDK_INT >= 24) {
                JobInfo existing = js.getPendingJob(PROXY_REFRESH_JOB_ID);
                if (existing != null
                        && existing.getIntervalMillis() == PROXY_REFRESH_INTERVAL_MS
                        && existing.getNetworkType() == requiredNet) {
                    return;
                }
            }
            JobInfo.Builder builder = new JobInfo.Builder(PROXY_REFRESH_JOB_ID,
                    new ComponentName(context.getPackageName(), ColgramBootJobService.class.getName()))
                    .setPeriodic(PROXY_REFRESH_INTERVAL_MS)
                    .setRequiredNetworkType(requiredNet)
                    .setPersisted(true);
            if (android.os.Build.VERSION.SDK_INT >= 26 && !allowMetered) {
                builder.setRequiresBatteryNotLow(true);
            }
            int result = js.schedule(builder.build());
            Log.i(TAG, "persistent proxy refresh scheduled (60m, metered=" + allowMetered + "): "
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
            Log.i(TAG, "persistent storage optimizer job running");
            final android.content.Context app = getApplicationContext();
            Thread t = new Thread(() -> {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Throwable ignored) {}
                try {
                    ColgramStorageCapEnforcer.enforceIfNeeded(app, false);
                    ColgramUnlimitedMemory.runScheduledMaintenanceSync(app, true);
                    ColgramUnlimitedMemory.trimTransientMemoryIfNeeded(app);
                } catch (Throwable ignored) {
                } finally {
                    jobFinished(params, false);
                }
            }, "colgram-storage-job");
            t.setDaemon(true);
            t.start();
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
        if (params != null && params.getJobId() == PROXY_REFRESH_JOB_ID) {
            final android.content.Context app = getApplicationContext();
            BG_JOB_EXECUTOR.execute(() -> {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Throwable ignored) {}
                boolean asyncCallbackOwned = false;
                try {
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
                    boolean hasBots = ColgramForegroundService.hasConfiguredBotTokens();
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
                        if (ColgramColemailerEngine.isBackgroundBroadcastActive()) {
                            if (!ColgramForegroundService.isServiceRunning()
                                    && canStartForegroundServiceFromJob(app)) {
                                ColgramForegroundService.start(app);
                            }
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
                        if (hasBots && alwaysBg) {
                            ColgramBotSync.ensureAllAccountsSynced(app, "periodic-job");
                        }
                        return;
                    }
                    Log.i(TAG, "persistent proxy refresh job running");
                    asyncCallbackOwned = true;
                    ColgramProxyManager.refreshProxySourcesInBackground(app, () -> {
                        try {
                            if (ColgramConfig.isAlwaysBackgroundEnabled()) {
                                if (!ColgramForegroundService.isServiceRunning()
                                        && canStartForegroundServiceFromJob(app)) {
                                    ColgramForegroundService.start(app);
                                }
                                if (ColgramForegroundService.hasConfiguredBotTokens()) {
                                    ColgramBotSync.ensureAllAccountsSynced(app, "periodic-job");
                                }
                            }
                            if (ColgramConfig.isDefenderEnabled() && ColgramUiBridge.isAppInForeground()) {
                                ColgramSecurityDefender.runFullAuditAndHeal(app, "periodic-job");
                            }
                            ColgramUnlimitedMemory.trimTransientMemoryIfNeeded(app);
                        } catch (Throwable ignored) {
                        } finally {
                            jobFinished(params, false);
                        }
                    });
                } catch (Throwable ignored) {
                } finally {
                    if (!asyncCallbackOwned) {
                        jobFinished(params, false);
                    }
                }
            });
            return true;
        }
        Log.i(TAG, "boot bridge job running");
        final android.content.Context app = getApplicationContext();
        BG_JOB_EXECUTOR.execute(() -> {
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            } catch (Throwable ignored) {}
            try {
                ColgramConfig.init(app);
                if (canStartForegroundServiceFromJob(app)) {
                    ColgramForegroundService.start(app);
                } else if (ColgramConfig.isAlwaysBackgroundEnabled()
                        && !ColgramDpiBypass.wasExplicitlyStopped()
                        && !ColgramDpiBypass.isBound()) {
                    ColgramDpiBypass.restartIfDeadAndWait(1500L);
                }
                ColgramBotSync.ensureAllAccountsSynced(app, "boot-job");
                kickBroadcastSchedulerIfActive(app);
                if (ColgramConfig.isAlwaysBackgroundEnabled()
                        || ColgramColemailerEngine.isBackgroundBroadcastActive()) {
                    ColgramForegroundService.scheduleDozeKeepalive(app);
                }
                scheduleDefenderHeal(app);
                if (ColgramConfig.isDefenderEnabled()) {
                    ColgramSecurityDefender.runStartupAutoHeal(app);
                }
            } catch (Throwable ignored) {
            } finally {
                jobFinished(params, false);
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
        if (params != null && params.getJobId() == PROXY_REFRESH_JOB_ID)
            ColgramProxyManager.cancelScheduledCatalogCheck();
        return false;
    }
}
