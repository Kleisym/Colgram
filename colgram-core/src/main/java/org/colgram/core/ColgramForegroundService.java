package org.colgram.core;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.util.Log;

/**
 * ColgramForegroundService — keeps the app process alive so bot chats keep syncing.
 *
 * WHY THIS EXISTS
 *
 * The fork has no working push: FCM is blocked for this package (the Firebase project does not
 * contain org.colgram.messenger), so the app only ever learns about new messages while it is in
 * the foreground. Everything downstream of that followed:
 *
 *   * "чаты пусто пока не перезапущу приложение" - the bot poller died with the process.
 *   * "при перезаходе в colgram он фулл перезагружается" - nothing kept the process resident, so
 *     every re-entry was a cold start.
 *   * "должен работать в фоне всегда даже после перезагрузки телефона" - there was no foreground
 *     service and no boot receiver, so nothing restarted it.
 *
 * Upstream Telegram gets away without a foreground service because it has push. Without push, a
 * foreground service is the only supported way to keep a process alive across backgrounding, and a
 * BOOT_COMPLETED receiver is the only way to come back after a reboot.
 *
 * Android version notes, all deliberate:
 *   * API 26+  - must call startForeground() within ~5s of startForegroundService(), and the
 *                notification must belong to a channel. Both are handled in ensureForeground().
 *   * API 34+  - a foreground service must declare a TYPE, and the matching
 *                FOREGROUND_SERVICE_* permission must be in the manifest. We use dataSync.
 *   * API 33+  - POST_NOTIFICATIONS may be denied. startForeground() still succeeds; the
 *                notification is simply not drawn. The service is NOT killed, so the sync keeps
 *                working - which is the point. The manifest comment for this permission says it was
 *                stripped for privacy; a foreground service is the one legitimate reason to want it,
 *                so the request is best-effort and its absence is non-fatal.
 *
 * Failure is always non-fatal: if the service cannot start, the app behaves exactly as before.
 */
public class ColgramForegroundService extends Service {

    private static final String TAG = "ColgramFgService";
    private static final String CHANNEL_ID = "colgram_background";
    private static final int NOTIFICATION_ID = 771001;
    public static final String ACTION_DOZE_KEEPALIVE = "org.colgram.action.DOZE_KEEPALIVE";
    public static final String ACTION_PAUSE_BROADCAST = "org.colgram.action.PAUSE_BROADCAST";
    public static final String ACTION_STOP_KOLITI = "org.colgram.action.STOP_KOLITI";
    static final String EXTRA_BOOT_ORIGIN = "colgram_boot_origin";
    private static final String EXTRA_OPEN_KOLITI = "colgram_open_koliti";
    private static final int DOZE_KEEPALIVE_REQUEST_CODE = 771009;
    private static final int PAUSE_BROADCAST_REQUEST_CODE = 771011;
    private static final int STOP_KOLITI_REQUEST_CODE = 771005;
    private static final int OPEN_KOLITI_REQUEST_CODE = 771006;
    private static final long KOLITI_WAKELOCK_MAX_MS = 240_000L;
    /** Bot Doze keepalive interval (15m, bot accounts only). */
    private static final long DOZE_KEEPALIVE_INTERVAL_MS = 900_000L;
    /** Always-background non-FGS Doze keepalive interval (30m, setAndAllowWhileIdle). */
    static final long ALWAYS_BG_DOZE_KEEPALIVE_INTERVAL_MS = 30L * 60L * 1000L;
    /** Non-bot human background keepalive interval (>=60m, non-Doze-breaking). */
    static final long HUMAN_DOZE_KEEPALIVE_INTERVAL_MS = 60L * 60L * 1000L;
    /** Throttled / low-battery human keepalive backoff (2h, never cancelled on transient state). */
    static final long THROTTLED_HUMAN_DOZE_KEEPALIVE_INTERVAL_MS = 2L * 60L * 60L * 1000L;
    /** ECO_ULTRA human keepalive backoff (4h, never cancelled permanently). */
    static final long ECO_ULTRA_HUMAN_DOZE_KEEPALIVE_INTERVAL_MS = 4L * 60L * 60L * 1000L;
    /** One-shot recovery delay passed to ColgramBootJobService.scheduleRecoveryJob. */
    private static final long RECOVERY_JOB_DELAY_MS = 15_000L;
    /** Skip human Doze wake work once screen has been off longer than 30 minutes. */
    static final long SCREEN_OFF_DOZE_SKIP_MS = 30L * 60L * 1000L;
    /** Screen-off heartbeat cadence stretched from 120s -> 600s (10 min). */
    static final long SCREEN_OFF_HEARTBEAT_MS = 600_000L;
    private static final long DOZE_WAKELOCK_MS = 1_500L;
    private static final long DOZE_WAKELOCK_EFFECTIVE_MS = DOZE_WAKELOCK_MS;
    private static final long DOZE_PULSE_HOLD_MS = 250L;

    // colgram-cg61-smart-pulse
    static final String SMART_PULSE_PREFS = "colgram_fgs_smart_pulse";
    public static final String SMART_PULSE_MODE_OFF = "OFF";
    public static final String SMART_PULSE_MODE_ZERO_WAKE = "ZERO_WAKE";
    public static final String SMART_PULSE_MODE_ADAPTIVE_WAKE = "ADAPTIVE_WAKE";
    public static final String SMART_PULSE_MODE_DEMAND_BOT = "DEMAND_BOT";

    static final long SMART_PULSE_BROADCAST_INTERVAL_MS = 15L * 60L * 1000L;
    static final long SMART_PULSE_BOT_INTERVAL_MS = 25L * 60L * 1000L;
    static final long SMART_PULSE_RX_FRESH_WINDOW_MS = 35L * 60L * 1000L;
    static final long SMART_PULSE_UNEXPECTED_BG_GAP_MS = 10L * 60L * 1000L;
    static final long[] SMART_PULSE_ZERO_WAKE_BACKOFF_MS = new long[]{
            45L * 60L * 1000L,
            60L * 60L * 1000L,
            90L * 60L * 1000L
    };
    static final long[] SMART_PULSE_ADAPTIVE_WAKE_INTERVALS_MS = new long[]{
            20L * 60L * 1000L,
            30L * 60L * 1000L,
            45L * 60L * 1000L
    };
    static final long SMART_PULSE_MAX_NON_WAKING_INTERVAL_MS = 120L * 60L * 1000L;
    static final long SMART_PULSE_MAX_WAKING_INTERVAL_MS = 45L * 60L * 1000L;
    static final long SMART_PULSE_NON_WAKING_WINDOW_IDLE_MS = 15L * 60L * 1000L;
    static final long SMART_PULSE_NON_WAKING_WINDOW_INTERACTIVE_MS = 5L * 60L * 1000L;
    static final int SMART_PULSE_MAX_DROP_STREAK = 5;
    static final int SMART_PULSE_HEALTHY_WAKES_TO_HEAL = 2;
    static final int SMART_PULSE_MAX_HEALTHY_STREAK = 100;
    static final int HEALTH_OBS_IGNORE = 0;
    static final int HEALTH_OBS_HEALTHY = 1;
    static final int HEALTH_OBS_UNEXPECTED_DROP = 2;

    private static final String KEY_SP_SILENT_DROP_STREAK = "silent_drop_streak";
    private static final String KEY_SP_CONSECUTIVE_HEALTHY = "consecutive_healthy_wakes";
    private static final String KEY_SP_SKIPPED_HEALTHY = "skipped_healthy_pulses";
    private static final String KEY_SP_AVOIDED_WAKEUPS = "avoided_wakeups";
    private static final String KEY_SP_LAST_ALIVE_PID = "last_alive_pid";
    private static final String KEY_SP_LAST_ALIVE_ELAPSED_MS = "last_alive_elapsed_ms";
    private static final String KEY_SP_LAST_ALIVE_WALL_MS = "last_alive_wall_ms";
    private static final String KEY_SP_EXPECTED_BG = "expected_bg";
    private static final long SMART_PULSE_OBSERVATION_DEDUP_MS = 60_000L;
    private static final long SMART_PULSE_SAME_PLAN_RESCHEDULE_DEDUP_MS = 10_000L;
    private static final long SMART_PULSE_AVOIDED_CREDIT_MIN_GAP_MS = 15L * 60L * 1000L;
    private static final long SMART_PULSE_SAME_BOOT_CLOCK_TOLERANCE_MS = 120_000L;

    /** Immutable pure-Java decision output for CG61 Smart-Pulse adaptive demand-driven keepalive. */
    static final class SmartPulsePlan {
        final String mode;
        final int alarmType;
        final boolean wakeup;
        final boolean allowWhileIdle;
        final long intervalMs;
        final long windowMs;
        final boolean thermalStretched;
        final int silentDropStreak;
        final int consecutiveHealthyWakes;
        final String reason;

        SmartPulsePlan(String mode, int alarmType, boolean wakeup, boolean allowWhileIdle,
                       long intervalMs, long windowMs, boolean thermalStretched,
                       int silentDropStreak, int consecutiveHealthyWakes, String reason) {
            this.mode = mode;
            this.alarmType = alarmType;
            this.wakeup = wakeup;
            this.allowWhileIdle = allowWhileIdle;
            this.intervalMs = intervalMs;
            this.windowMs = windowMs;
            this.thermalStretched = thermalStretched;
            this.silentDropStreak = silentDropStreak;
            this.consecutiveHealthyWakes = consecutiveHealthyWakes;
            this.reason = reason;
        }
    }

    /** Lightweight passive 30-second bypass/poller check interval (bots / active broadcast / reconnecting). */
    private static final long HEARTBEAT_MS = 30_000L;
    /** Idle foreground heartbeat when no bots/broadcasts are active and transport is healthy (120s). */
    static final long FG_IDLE_HEARTBEAT_MS = 120_000L;
    /** CryoPulse screen-off stretched heartbeat ceiling (1500s / 25m). */
    static final long SCREEN_OFF_CRYO_HEARTBEAT_MS = 1_500_000L;

    private static final Object SMART_PULSE_LOCK = new Object();
    private static volatile boolean smartPulsePrefsLoaded = false;
    private static volatile int smartPulseSilentDropStreak = 0;
    private static volatile int smartPulseConsecutiveHealthyWakes = 0;
    private static final java.util.concurrent.atomic.AtomicLong smartPulsesSkippedHealthy =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private static final java.util.concurrent.atomic.AtomicLong smartPulseAvoidedWakeups =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private static volatile SmartPulsePlan lastSmartPulsePlan = null;
    private static volatile long lastSmartPulseScheduledElapsedMs = 0L;
    private static volatile long lastZeroWakeCreditElapsedMs = 0L;
    private static volatile long lastSmartPulseObservationElapsedMs = 0L;
    private static volatile long smartPulseBgBaselineElapsedMs = 0L;
    private static volatile long lastSmartPulseNetworkLostElapsedMs = 0L;
    private static volatile long lastObservedRxBytes = 0L;
    private static volatile long lastObservedRxElapsedMs = 0L;
    private static volatile boolean smartPulseExpectedBg = false;
    private static volatile boolean pendingUnexpectedRestartObserved = false;
    private static int persistedSilentDropStreak = Integer.MIN_VALUE;
    private static int persistedConsecutiveHealthyWakes = Integer.MIN_VALUE;
    private static long persistedSkippedHealthy = Long.MIN_VALUE;
    private static long persistedAvoidedWakeups = Long.MIN_VALUE;
    private static int persistedAlivePid = Integer.MIN_VALUE;
    private static int persistedExpectedBg = Integer.MIN_VALUE;
    private static final java.util.concurrent.atomic.AtomicBoolean smartPulseObserversRegistered =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static volatile BroadcastReceiver smartPulseScreenReceiver;
    private static volatile Object smartPulseNetworkCallback;

    private final Object heartbeatLock = new Object();
    private HandlerThread workerThread;
    private volatile Handler handler;
    private Runnable heartbeat;
    private volatile boolean foregroundStarted = false;
    private int latestStartId = -1;
    private volatile boolean serviceDestroyed = false;
    private static volatile boolean serviceRunning = false;
    private static volatile ColgramForegroundService activeInstance;
    private static volatile Context cachedAppContext;
    private static volatile boolean broadcastNotificationActive = false;
    private static volatile String broadcastNotificationTitle = null;
    private static volatile String broadcastNotificationDetail = null;
    private static volatile boolean kolitiNotificationActive = false;
    private static volatile String kolitiNotificationTitle = null;
    private static volatile String kolitiNotificationDetail = null;
    private static volatile Runnable kolitiStopAction = null;
    private static volatile PowerManager.WakeLock kolitiWakeLock = null;
    private static final Object KOLITI_WL_LOCK = new Object();
    private static final ThreadLocal<android.content.BroadcastReceiver.PendingResult> PENDING_DOZE_RESULT =
            new ThreadLocal<>();
    private static volatile long lastDefenderSweepAtMs = 0L;
    private static volatile long screenOffSinceMs = 0L;
    private static volatile long fgsCooldownUntilMs = 0L;
    private static final java.util.concurrent.atomic.AtomicLong startInFlightUntilMs =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private static final java.util.concurrent.atomic.AtomicBoolean postInitInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static volatile long lastPostInitAttemptMs = 0L;
    private static final long POST_INIT_COOLDOWN_MS = 30_000L;
    private static final long FGS_TIMEOUT_COOLDOWN_MS = 30L * 60L * 1000L;
    private static final long START_DEBOUNCE_MS = 4_000L;
    private static final java.util.concurrent.atomic.AtomicBoolean dozePulseInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch> ACTIVE_DOZE_RECONNECT_LATCH =
            new java.util.concurrent.atomic.AtomicReference<>();
    private static volatile java.lang.reflect.Method cachedMasquePingAckAgeMethod;
    private static volatile boolean masquePingAckAgeChecked = false;
    private static volatile ColgramCryoPulse.TierListener cryoSmartPulseTierListener;
    private static volatile ColgramCryoPulse.NetworkListener cryoSmartPulseNetworkListener;

    public static boolean isServiceRunning() {
        return serviceRunning;
    }

    private static long safeElapsedRealtime() {
        try {
            return android.os.SystemClock.elapsedRealtime();
        } catch (Throwable ignored) {
            return System.currentTimeMillis();
        }
    }

    static boolean isInFgsCooldown(long nowMs) {
        long until = fgsCooldownUntilMs;
        return until > 0L && nowMs < until;
    }

    static long getFgsCooldownUntilMs() {
        return fgsCooldownUntilMs;
    }

    static boolean shouldBypassFgsCooldown(boolean inForeground) {
        return inForeground;
    }

    static boolean tryClaimStartSlot(long nowMs, boolean inForeground) {
        if (!shouldBypassFgsCooldown(inForeground) && isInFgsCooldown(nowMs)) {
            return false;
        }
        while (true) {
            long current = startInFlightUntilMs.get();
            if (nowMs < current) {
                return false;
            }
            if (startInFlightUntilMs.compareAndSet(current, nowMs + START_DEBOUNCE_MS)) {
                return true;
            }
        }
    }

    static long getStartInFlightUntilMs() {
        return startInFlightUntilMs.get();
    }

    static void setFgsCooldownUntilMsForTest(long untilMs) {
        fgsCooldownUntilMs = untilMs;
    }

    static void resetStateForTest() {
        fgsCooldownUntilMs = 0L;
        startInFlightUntilMs.set(0L);
        screenOffSinceMs = 0L;
        lastPostInitAttemptMs = 0L;
        postInitInFlight.set(false);
        serviceRunning = false;
        activeInstance = null;
        broadcastNotificationActive = false;
        broadcastNotificationTitle = null;
        broadcastNotificationDetail = null;
        kolitiNotificationActive = false;
        kolitiNotificationTitle = null;
        kolitiNotificationDetail = null;
        kolitiStopAction = null;
        releaseKolitiWakeLock();
        synchronized (SMART_PULSE_LOCK) {
            smartPulsePrefsLoaded = false;
            smartPulseSilentDropStreak = 0;
            smartPulseConsecutiveHealthyWakes = 0;
            smartPulsesSkippedHealthy.set(0L);
            smartPulseAvoidedWakeups.set(0L);
            lastSmartPulsePlan = null;
            lastSmartPulseScheduledElapsedMs = 0L;
            lastZeroWakeCreditElapsedMs = 0L;
            lastSmartPulseObservationElapsedMs = 0L;
            smartPulseBgBaselineElapsedMs = 0L;
            lastSmartPulseNetworkLostElapsedMs = 0L;
            lastObservedRxBytes = 0L;
            lastObservedRxElapsedMs = 0L;
            smartPulseExpectedBg = false;
            pendingUnexpectedRestartObserved = false;
            persistedSilentDropStreak = Integer.MIN_VALUE;
            persistedConsecutiveHealthyWakes = Integer.MIN_VALUE;
            persistedSkippedHealthy = Long.MIN_VALUE;
            persistedAvoidedWakeups = Long.MIN_VALUE;
            persistedAlivePid = Integer.MIN_VALUE;
            persistedExpectedBg = Integer.MIN_VALUE;
        }
    }

    private Handler ensureWorkerThread() {
        synchronized (heartbeatLock) {
            if (handler != null) {
                return handler;
            }
            try {
                HandlerThread wt = new HandlerThread("colgram-fg-worker", Process.THREAD_PRIORITY_BACKGROUND);
                wt.setUncaughtExceptionHandler((t, e) ->
                        Log.e(TAG, "uncaught exception in " + (t != null ? t.getName() : "colgram-fg-worker"), e));
                wt.start();
                Looper workerLooper = wt.getLooper();
                if (workerLooper != null) {
                    workerThread = wt;
                    handler = new Handler(workerLooper);
                    return handler;
                }
                quitHandlerThreadQuietly(wt);
            } catch (Throwable ignored) {}
            workerThread = null;
            handler = new Handler(Looper.getMainLooper());
            return handler;
        }
    }

    private static void quitHandlerThreadQuietly(HandlerThread wt) {
        if (wt == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 18) {
                wt.quitSafely();
            } else {
                wt.quit();
            }
        } catch (Throwable ignored) {}
    }

    // ---------------------------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------------------------

    @Override
    public void onCreate() {
        super.onCreate();
        final Context app = getApplicationContext() != null ? getApplicationContext() : this;
        cachedAppContext = app;
        latestStartId = -1;
        serviceDestroyed = false;
        startInFlightUntilMs.set(0L);
        activeInstance = this;
        // Call startForeground() immediately within the 5s window BEFORE spawning any worker
        // thread or running SharedPreferences/JobScheduler/AlarmManager IPC.
        ensureForeground(-1);
        if (!foregroundStarted) {
            serviceRunning = false;
            if (activeInstance == this) activeInstance = null;
            return;
        }
        serviceRunning = true;
        Handler h = ensureWorkerThread();
        h.post(() -> {
            try {
                ColgramConfig.init(app);
                ColgramNotificationPrefs.init(app);
            } catch (Throwable ignored) {}
            ensureSmartPulseStateLoaded(app);
            ensureSmartPulseObserversRegistered(app);
            if (!shouldPinNotificationNow(app)) {
                stopAndRemoveForeground(-1);
                return;
            }
            if (ColgramConfig.isAlwaysBackgroundEnabled()
                    || hasAnyBotTokens()
                    || ColgramColemailerEngine.isBackgroundBroadcastActive()) {
                try {
                    ColgramBootJobService.scheduleProxyRefresh(app);
                } catch (Throwable ignored) {}
                scheduleDozeKeepalive(app);
            }
        });
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        // Unload Koliti GGUF weights under genuine OS memory pressure OR when backgrounded while
        // the screen is off, while keeping instant re-entry during active screen-on switching.
        boolean screenOffBg = level >= TRIM_MEMORY_UI_HIDDEN && !ColgramPowerGuard.isScreenInteractive(this);
        if (ColgramBuildFlags.KOLITI_ENABLED
                && (level >= TRIM_MEMORY_BACKGROUND
                    || level == TRIM_MEMORY_RUNNING_CRITICAL
                    || screenOffBg)) {
            try {
                Class<?> aiCls = Class.forName("org.colgram.core.ColgramAiEngine");
                Object aiInst = aiCls.getMethod("getInstance").invoke(null);
                if (aiInst != null) {
                    aiCls.getMethod("unloadIfIdleInBackground").invoke(aiInst);
                }
            } catch (Throwable ignored) {}
            try {
                Class.forName("org.colgram.core.ColgramKolitiVoice")
                        .getMethod("unloadOnBackgroundOrTrim")
                        .invoke(null);
            } catch (Throwable ignored) {}
        }
        if (level >= TRIM_MEMORY_UI_HIDDEN) {
            Handler h = handler;
            if (h != null) {
                h.post(() -> {
                    try {
                        ColgramUnlimitedMemory.trimTransientMemoryIfNeeded(ColgramForegroundService.this);
                    } catch (Throwable ignored) {}
                });
            } else {
                try {
                    ColgramUnlimitedMemory.trimTransientMemoryIfNeeded(this);
                } catch (Throwable ignored) {}
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // START_STICKY: if the system kills us for memory, restart with a null intent rather than
        // leaving the app dead until the user opens it again.
        startInFlightUntilMs.set(0L);
        activeInstance = this;
        if (startId > 0) {
            latestStartId = startId;
        }
        ensureForeground(startId);
        if (!foregroundStarted) {
            serviceRunning = false;
            if (activeInstance == this) activeInstance = null;
            return START_NOT_STICKY;
        }
        serviceRunning = true;
        final Context app = getApplicationContext() != null ? getApplicationContext() : this;
        final boolean pauseAction = intent != null && ACTION_PAUSE_BROADCAST.equals(intent.getAction());
        final boolean stopKolitiAction = intent != null && ACTION_STOP_KOLITI.equals(intent.getAction());
        final String bootOrigin = intent != null ? intent.getStringExtra(EXTRA_BOOT_ORIGIN) : null;
        final boolean startStickyNullIntent = (intent == null);
        Handler h = ensureWorkerThread();
        h.post(() -> {
            try {
                ColgramConfig.init(app);
                ColgramNotificationPrefs.init(app);
            } catch (Throwable ignored) {}
            ensureSmartPulseStateLoaded(app);
            ensureSmartPulseObserversRegistered(app);
            if (startStickyNullIntent) {
                observeUnexpectedRestartIfNeeded(app, true);
            }
            if (stopKolitiAction) {
                Runnable stopCb = kolitiStopAction;
                kolitiStopAction = null;
                kolitiNotificationActive = false;
                kolitiNotificationTitle = null;
                kolitiNotificationDetail = null;
                releaseKolitiWakeLock();
                if (stopCb != null) {
                    try {
                        stopCb.run();
                    } catch (Throwable t) {
                        Log.w(TAG, "koliti stop callback failed: " + t.getMessage());
                    }
                }
                if (!shouldPinNotificationNow(app)) {
                    stopAndRemoveForeground(startId);
                    return;
                }
                refreshServiceNotification();
            }
            if (pauseAction) {
                invokePauseOrStopBroadcastFromNotification();
                updateBroadcastNotification(app, false, null, null);
                if (!shouldPinNotificationNow(app)) {
                    stopAndRemoveForeground(startId);
                    return;
                }
            }
            if (!shouldPinNotificationNow(app)) {
                stopAndRemoveForeground(startId);
                return;
            }
            boolean needsBootHydration = (bootOrigin != null && !bootOrigin.isEmpty())
                    || !ColgramProxyManager.isTelegramApplicationInited();
            if (needsBootHydration) {
                try {
                    ensureTelegramApplicationInitedOnMainThread(app, 2_000L);
                } catch (Throwable ignored) {}
                try {
                    if (!ColgramDpiBypass.wasExplicitlyStopped()) {
                        ColgramDpiBypass.restartIfDeadAndWait(1500L);
                    }
                } catch (Throwable ignored) {}
                try {
                    ColgramProxyManager.ensureLocalBaseRoute(app);
                } catch (Throwable ignored) {}
                try {
                    kickActiveHumanAccounts(true, true);
                } catch (Throwable ignored) {}
                try {
                    ColgramBotSync.ensureAllAccountsSynced(app, "fgs-boot");
                } catch (Throwable ignored) {}
                try {
                    scheduleDozeKeepalive(app);
                } catch (Throwable ignored) {}
            }
            ensurePollers();
            boolean keepAlive = ColgramUiBridge.isAppInForeground() || shouldKeepBackgroundAlive();
            if (keepAlive) {
                startHeartbeat();
            } else {
                stopHeartbeat();
            }
            if (!needsBootHydration
                    && (ColgramConfig.isAlwaysBackgroundEnabled()
                            || hasAnyBotTokens()
                            || ColgramColemailerEngine.isBackgroundBroadcastActive())) {
                scheduleDozeKeepalive(app);
            }
        });
        return START_STICKY;
    }

    /** Android 14+ (API 34/35+) FGS timeout callback: back off safely instead of tight restart loop. */
    public void onTimeout(int startId) {
        onTimeout(startId, 0);
    }

    /** Android 15 (API 35+) timed FGS callback: set cooldown, stop cleanly, and reschedule periodic job only. */
    public void onTimeout(int startId, int fgsType) {
        Log.i(TAG, "foreground quota timeout reached (type=" + fgsType + "), entering cooldown and stopping safely");
        fgsCooldownUntilMs = safeElapsedRealtime() + FGS_TIMEOUT_COOLDOWN_MS;
        kolitiNotificationActive = false;
        kolitiNotificationTitle = null;
        kolitiNotificationDetail = null;
        kolitiStopAction = null;
        releaseKolitiWakeLock();
        stopHeartbeat();
        foregroundStarted = false;
        serviceRunning = false;
        if (activeInstance == this) activeInstance = null;
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(Service.STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {}
        try {
            scheduleProxyRefreshIfNotPending(getApplicationContext());
        } catch (Throwable ignored) {}
        try {
            stopSelf(startId);
        } catch (Throwable ignored) {}
    }

    @Override
    public void onDestroy() {
        serviceDestroyed = true;
        latestStartId = -1;
        releaseKolitiWakeLock();
        HandlerThread wt;
        synchronized (heartbeatLock) {
            stopHeartbeatLocked();
            wt = workerThread;
            workerThread = null;
            handler = null;
        }
        if (wt != null) {
            quitHandlerThreadQuietly(wt);
        }
        foregroundStarted = false;
        serviceRunning = false;
        if (activeInstance == this) activeInstance = null;
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(Service.STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {}
        // Do NOT tear the pollers down here. onDestroy can fire on a config change or a
        // system-initiated restart, and killing the pollers would then lose updates until the
        // user next opened the app - the exact failure this service exists to prevent.
        // They are daemon threads and are re-asserted by ensurePollers() on the next start.
        Log.i(TAG, "service destroyed; pollers left running for restart");
        if (ColgramConfig.isAlwaysBackgroundEnabled()
                || ColgramColemailerEngine.isBackgroundBroadcastActive()) {
            try {
                ColgramBootJobService.scheduleProxyRefresh(getApplicationContext());
            } catch (Throwable ignored) {}
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---------------------------------------------------------------------------------------
    // Foreground notification
    // ---------------------------------------------------------------------------------------

    static String resolveIdleNotificationText(boolean hasBots) {
        return hasBots ? "Синхронизация бот-аккаунтов" : "Фоновая работа (удержание)";
    }

    private Notification buildMinimalFallbackNotification() {
        Notification.Builder fb = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        fb.setContentTitle("Colgram");
        fb.setContentText(resolveIdleNotificationText(hasConfiguredBotTokens(this)));
        fb.setSmallIcon(android.R.drawable.stat_notify_sync);
        fb.setOngoing(true);
        return Build.VERSION.SDK_INT >= 16 ? fb.build() : fb.getNotification();
    }

    private boolean tryStartForegroundWithNotification(Notification n) {
        if (n == null) return false;
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                startForeground(NOTIFICATION_ID, n,
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                return true;
            } catch (Throwable typed) {
                // Never fall back to untyped startForeground() on API 34+ (targetSdk 36):
                // Android deterministically throws MissingForegroundServiceTypeException.
                Log.w(TAG, "typed specialUse startForeground refused (" + typed.getMessage() + ")");
                return false;
            }
        }
        try {
            startForeground(NOTIFICATION_ID, n);
            return true;
        } catch (Throwable untyped) {
            Log.w(TAG, "untyped startForeground refused (" + untyped.getMessage() + ")");
            return false;
        }
    }

    private Notification buildServiceNotification(boolean activeBroadcast, String title, String detail) {
        // Tapping the notification should open the app, not a blank activity.
        Intent open = null;
        try {
            open = new Intent(this, Class.forName("org.telegram.ui.LaunchActivity"));
            open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        } catch (Throwable ignored) {
            // If LaunchActivity cannot be resolved we simply ship a non-clickable
            // notification; the service is what matters, not the tap target.
        }
        PendingIntent pi = null;
        if (open != null) {
            try {
                int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 23) {
                    piFlags |= PendingIntent.FLAG_IMMUTABLE;
                }
                pi = PendingIntent.getActivity(this, 0, open, piFlags);
            } catch (Throwable ignored) {}
        }

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        if (activeBroadcast) {
            String safeTitle = (title != null && !title.trim().isEmpty()) ? title.trim() : "Рассылка Colgram";
            String safeDetail = (detail != null && !detail.trim().isEmpty()) ? detail.trim() : "Идёт фоновая рассылка";
            b.setContentTitle(safeTitle);
            b.setContentText(safeDetail);
            b.setSmallIcon(android.R.drawable.stat_notify_sync);
            b.setOngoing(true);
            b.setShowWhen(false);
            if (Build.VERSION.SDK_INT >= 16) {
                b.setPriority(Notification.PRIORITY_LOW);
            }
            if (Build.VERSION.SDK_INT >= 21) {
                b.setVisibility(Notification.VISIBILITY_PUBLIC);
            }
            try {
                Intent pauseIntent = new Intent(this, ColgramForegroundService.class);
                pauseIntent.setAction(ACTION_PAUSE_BROADCAST);
                int pFlags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 23) {
                    pFlags |= PendingIntent.FLAG_IMMUTABLE;
                }
                PendingIntent pausePi = PendingIntent.getService(
                        this, PAUSE_BROADCAST_REQUEST_CODE, pauseIntent, pFlags);
                if (pausePi != null) {
                    if (Build.VERSION.SDK_INT >= 23) {
                        b.addAction(new Notification.Action.Builder(
                                android.R.drawable.ic_media_pause, "Пауза / Стоп", pausePi).build());
                    } else if (Build.VERSION.SDK_INT >= 16) {
                        b.addAction(android.R.drawable.ic_media_pause, "Пауза / Стоп", pausePi);
                    }
                }
            } catch (Throwable ignored) {}
        } else if (kolitiNotificationActive) {
            String kTitle = kolitiNotificationTitle;
            String kDetail = kolitiNotificationDetail;
            String safeTitle = (kTitle != null && !kTitle.trim().isEmpty()) ? kTitle.trim() : "Колити";
            String safeDetail = (kDetail != null && !kDetail.trim().isEmpty()) ? kDetail.trim() : "Генерирует ответ в фоне…";
            b.setContentTitle(safeTitle);
            b.setContentText(safeDetail);
            b.setSmallIcon(android.R.drawable.stat_notify_sync);
            b.setOngoing(true);
            b.setShowWhen(false);
            if (Build.VERSION.SDK_INT >= 16) {
                b.setPriority(Notification.PRIORITY_LOW);
            }
            if (Build.VERSION.SDK_INT >= 21) {
                b.setVisibility(Notification.VISIBILITY_PUBLIC);
            }
            try {
                Intent openKoliti = new Intent(this, Class.forName("org.telegram.ui.LaunchActivity"));
                openKoliti.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                openKoliti.putExtra(EXTRA_OPEN_KOLITI, true);
                int kFlags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 23) {
                    kFlags |= PendingIntent.FLAG_IMMUTABLE;
                }
                PendingIntent kPi = PendingIntent.getActivity(this, OPEN_KOLITI_REQUEST_CODE, openKoliti, kFlags);
                if (kPi != null) {
                    pi = kPi;
                }
            } catch (Throwable ignored) {}
            try {
                Intent stopIntent = new Intent(this, ColgramForegroundService.class);
                stopIntent.setAction(ACTION_STOP_KOLITI);
                int sFlags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 23) {
                    sFlags |= PendingIntent.FLAG_IMMUTABLE;
                }
                PendingIntent stopPi = PendingIntent.getService(
                        this, STOP_KOLITI_REQUEST_CODE, stopIntent, sFlags);
                if (stopPi != null) {
                    if (Build.VERSION.SDK_INT >= 23) {
                        b.addAction(new Notification.Action.Builder(
                                android.R.drawable.ic_menu_close_clear_cancel, "Стоп", stopPi).build());
                    } else if (Build.VERSION.SDK_INT >= 16) {
                        b.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Стоп", stopPi);
                    }
                }
            } catch (Throwable ignored) {}
        } else {
            b.setContentTitle("Colgram");
            b.setContentText(resolveIdleNotificationText(hasConfiguredBotTokens(this)));
            b.setSmallIcon(android.R.drawable.stat_notify_sync);
            b.setOngoing(true);
            b.setShowWhen(false);
            if (Build.VERSION.SDK_INT >= 16) {
                b.setPriority(Notification.PRIORITY_MIN);
            }
            if (Build.VERSION.SDK_INT >= 21) {
                b.setVisibility(Notification.VISIBILITY_SECRET);
            }
        }
        if (pi != null) {
            b.setContentIntent(pi);
        }
        if (Build.VERSION.SDK_INT >= 26) {
            b.setChannelId(CHANNEL_ID);
        }
        return Build.VERSION.SDK_INT >= 16 ? b.build() : b.getNotification();
    }

    /** Updates the running foreground service notification in-place with active broadcast status or reverts to idle. */
    public static void updateBroadcastNotification(Context ctx, boolean active, String title, String detail) {
        broadcastNotificationActive = active;
        broadcastNotificationTitle = active ? title : null;
        broadcastNotificationDetail = active ? detail : null;
        if (ctx != null) {
            Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
            cachedAppContext = app;
        }
        ColgramForegroundService inst = activeInstance;
        if (inst == null || !inst.foregroundStarted) {
            return;
        }
        if (!active && !inst.shouldPinNotificationNow(inst)) {
            inst.stopAndRemoveForeground(-1);
            return;
        }
        inst.refreshServiceNotification();
    }

    private static void acquireKolitiWakeLock(Context ctx) {
        if (ctx == null) return;
        synchronized (KOLITI_WL_LOCK) {
            try {
                if (kolitiWakeLock == null) {
                    PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
                    if (pm == null) return;
                    PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "colgram:koliti_gen");
                    wl.setReferenceCounted(false);
                    kolitiWakeLock = wl;
                }
                kolitiWakeLock.acquire(KOLITI_WAKELOCK_MAX_MS);
            } catch (Throwable t) {
                Log.w(TAG, "acquireKolitiWakeLock failed: " + t.getMessage());
            }
        }
    }

    private static void releaseKolitiWakeLock() {
        PowerManager.WakeLock wl;
        synchronized (KOLITI_WL_LOCK) {
            wl = kolitiWakeLock;
            kolitiWakeLock = null;
        }
        if (wl != null) {
            try {
                if (wl.isHeld()) {
                    wl.release();
                }
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Shows or clears a short-lived foreground notification and bounded partial wake lock while
     * Koliti finishes an active generation in the background. Safe across Android 12-16 FGS limits.
     */
    public static void updateKolitiNotification(Context ctx, boolean active, String title, String detail, Runnable onStop) {
        Context app = null;
        if (ctx != null) {
            app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
            cachedAppContext = app;
        } else {
            app = cachedAppContext;
        }
        if (active) {
            kolitiNotificationActive = true;
            kolitiNotificationTitle = title;
            kolitiNotificationDetail = detail;
            kolitiStopAction = onStop;
            acquireKolitiWakeLock(app);
            ColgramForegroundService inst = activeInstance;
            if (inst != null && inst.foregroundStarted) {
                inst.refreshServiceNotification();
                return;
            }
            if (app != null) {
                if (Build.VERSION.SDK_INT >= 31
                        && !ColgramUiBridge.isForegroundOrLaunching()
                        && !ColgramPowerGuard.isBatteryExemptionGranted(app)) {
                    releaseKolitiWakeLock();
                    kolitiNotificationActive = false;
                    kolitiNotificationTitle = null;
                    kolitiNotificationDetail = null;
                    kolitiStopAction = null;
                    Log.w(TAG, "updateKolitiNotification start skipped on API 31+ background without exemption");
                    return;
                }
                try {
                    Intent i = new Intent(app, ColgramForegroundService.class);
                    if (Build.VERSION.SDK_INT >= 26) {
                        app.startForegroundService(i);
                    } else {
                        app.startService(i);
                    }
                } catch (Throwable t) {
                    releaseKolitiWakeLock();
                    kolitiNotificationActive = false;
                    kolitiNotificationTitle = null;
                    kolitiNotificationDetail = null;
                    kolitiStopAction = null;
                    Log.w(TAG, "updateKolitiNotification start refused: " + t.getMessage());
                }
            }
        } else {
            releaseKolitiWakeLock();
            kolitiNotificationActive = false;
            kolitiNotificationTitle = null;
            kolitiNotificationDetail = null;
            kolitiStopAction = null;
            ColgramForegroundService inst = activeInstance;
            if (inst == null || !inst.foregroundStarted) {
                return;
            }
            if (!inst.shouldPinNotificationNow(inst)) {
                inst.stopAndRemoveForeground(-1);
                return;
            }
            inst.refreshServiceNotification();
        }
    }

    private void refreshServiceNotification() {
        try {
            createChannel();
            Notification n = buildServiceNotification(
                    broadcastNotificationActive, broadcastNotificationTitle, broadcastNotificationDetail);
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && n != null) {
                nm.notify(NOTIFICATION_ID, n);
            }
        } catch (Throwable t) {
            Log.w(TAG, "updateBroadcastNotification failed: " + t.getMessage());
        }
    }

    private void stopAndRemoveForeground(final int startId) {
        try {
            Looper mainLooper = Looper.getMainLooper();
            if (mainLooper != null && Looper.myLooper() != mainLooper) {
                new Handler(mainLooper).post(() -> stopAndRemoveForegroundOnMain(startId));
                return;
            }
        } catch (Throwable ignored) {}
        stopAndRemoveForegroundOnMain(startId);
    }

    private void stopAndRemoveForegroundOnMain(int startId) {
        if (serviceDestroyed) {
            return;
        }
        Context app = getApplicationContext() != null ? getApplicationContext() : this;
        if (shouldPinNotificationNow(app)) {
            return;
        }
        if (startId > 0 && latestStartId > startId) {
            return;
        }
        int effectiveStartId = startId > 0 ? startId : latestStartId;
        stopHeartbeat();
        foregroundStarted = false;
        serviceRunning = false;
        if (activeInstance == this) {
            activeInstance = null;
        }
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(Service.STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {}
        try {
            if (effectiveStartId > 0) {
                stopSelf(effectiveStartId);
            } else {
                stopSelf();
            }
        } catch (Throwable ignored) {}
    }

    /** Starts or removes the pinned foreground service notification to match current bot/broadcast/opt-in state. */
    public static void syncNotificationPolicy(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        cachedAppContext = app;
        try {
            ColgramConfig.init(app);
        } catch (Throwable ignored) {}
        boolean alwaysBg = ColgramConfig.isAlwaysBackgroundEnabled();
        boolean hasBots = hasConfiguredBotTokens(app);
        boolean hasBroadcast = broadcastNotificationActive || ColgramColemailerEngine.isBackgroundBroadcastActive();
        boolean optIn = ColgramConfig.isPinnedBackgroundNotificationEnabled();
        if (!kolitiNotificationActive && !shouldRunPinnedForegroundService(alwaysBg, hasBots, hasBroadcast, optIn)) {
            ColgramForegroundService inst = activeInstance;
            if (inst != null) {
                inst.stopAndRemoveForeground(-1);
            } else {
                serviceRunning = false;
            }
            return;
        }
        if (!serviceRunning) {
            start(app);
        } else {
            ColgramForegroundService inst = activeInstance;
            if (inst != null && inst.foregroundStarted) {
                inst.refreshServiceNotification();
            }
        }
    }

    private static void invokePauseOrStopBroadcastFromNotification() {
        try {
            Class<?> bridge = Class.forName("org.telegram.messenger.ColgramNativeColemailerBridge");
            bridge.getMethod("pauseOrStopFromNotification").invoke(null);
        } catch (Throwable t) {
            Log.w(TAG, "pauseOrStopFromNotification reflection failed: " + t.getMessage());
        }
    }

    private static void kickBroadcastSchedulerIfActive() {
        try {
            if (ColgramConfig.isBroadcasterEnabled()
                    && ColgramColemailerEngine.getInstance().hasActiveCampaigns()) {
                Class<?> bridge = Class.forName("org.telegram.messenger.ColgramNativeColemailerBridge");
                bridge.getMethod("startScheduler").invoke(null);
            }
        } catch (Throwable t) {
            Log.w(TAG, "broadcast scheduler kick failed: " + t.getMessage());
        }
    }

    private void ensureForeground(int startId) {
        if (foregroundStarted) {
            return;
        }
        try {
            createChannel();

            Notification n = buildServiceNotification(
                    broadcastNotificationActive, broadcastNotificationTitle, broadcastNotificationDetail);

            // THREE-STEP FALLBACK: try rich notification (typed specialUse -> untyped), then
            // a minimal notification fallback so transient notification/icon issues never leave
            // startForegroundService() without a matching startForeground() call.
            boolean wentForeground = tryStartForegroundWithNotification(n);
            if (!wentForeground) {
                try {
                    wentForeground = tryStartForegroundWithNotification(buildMinimalFallbackNotification());
                } catch (Throwable fallbackErr) {
                    Log.w(TAG, "minimal fallback notification failed: " + fallbackErr);
                }
            }
            if (!wentForeground) {
                throw new IllegalStateException("startForeground failed across all fallback paths");
            }
            foregroundStarted = true;
            fgsCooldownUntilMs = 0L;
            Log.i(TAG, "foreground started");
        } catch (Throwable t) {
            // Most likely cause on a modern device: a missing FOREGROUND_SERVICE_* permission or
            // an FGS-start restriction. Attempt one last minimal startForeground if the failure
            // happened before startForeground(), otherwise enter cooldown and stop cleanly.
            boolean recovered = false;
            try {
                createChannel();
                recovered = tryStartForegroundWithNotification(buildMinimalFallbackNotification());
            } catch (Throwable ignored) {}
            if (recovered) {
                foregroundStarted = true;
                fgsCooldownUntilMs = 0L;
                Log.w(TAG, "foreground recovered via minimal fallback after error: " + t);
                return;
            }
            foregroundStarted = false;
            serviceRunning = false;
            if (activeInstance == this) activeInstance = null;
            fgsCooldownUntilMs = safeElapsedRealtime() + FGS_TIMEOUT_COOLDOWN_MS;
            Log.w(TAG, "could not go foreground: " + t);
            try {
                if (startId >= 0) {
                    stopSelf(startId);
                } else {
                    stopSelf();
                }
                Log.i(TAG, "stopped self to avoid ForegroundServiceDidNotStartInTime");
            } catch (Throwable ignored) {
            }
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) {
            return;
        }
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null || nm.getNotificationChannel(CHANNEL_ID) != null) {
                return;
            }
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Фоновая синхронизация",
                    NotificationManager.IMPORTANCE_MIN);
            ch.setDescription("Показывается только во время активных рассылок или работы бот-аккаунтов");
            ch.setShowBadge(false);
            ch.setSound(null, null);
            ch.enableVibration(false);
            ch.enableLights(false);
            ch.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
            nm.createNotificationChannel(ch);
        } catch (Throwable t) {
            Log.w(TAG, "channel creation failed: " + t.getMessage());
        }
    }

    // ---------------------------------------------------------------------------------------
    // Poller supervision
    // ---------------------------------------------------------------------------------------

    /**
     * Make sure a poller is running for every account that has a bot token.
     *
     * startBotUpdatesPoller() is already idempotent (it tracks claimed accounts and in-flight
     * spawns), so calling it on a timer is safe and is how a poller that died gets replaced
     * without the user noticing.
     */
    private static long lastHumanSyncAtMs = 0L;

    /**
     * Make sure a poller is running for every bot account AND keep active human accounts synced
     * cleanly in the background so anti-delete / edit history / vaults capture every chat update
     * without exceeding RAM/battery budgets.
     */
    private boolean hasAnyBotTokens() {
        for (int account = 0; account < 5; account++) {
            try {
                String token = ColgramBotSync.getBotToken(this, account);
                if (token != null && !token.isEmpty()) {
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        return false;
    }

    private void ensurePollers() {
        try {
            boolean anyBotToken = false;
            for (int account = 0; account < 5; account++) {
                try {
                    String token = ColgramBotSync.getBotToken(this, account);
                    if (token == null || token.isEmpty()) {
                        continue;
                    }
                    anyBotToken = true;
                    ColgramBotSync.startBotUpdatesPoller(this, account);
                } catch (Throwable t) {
                    // One bad account must not stop the others.
                    Log.w(TAG, "poller ensure failed for account " + account + ": " + t.getMessage());
                }
            }
            boolean broadcastActive = ColgramColemailerEngine.isBackgroundBroadcastActive();
            if (anyBotToken || ColgramConfig.isAlwaysBackgroundEnabled() || broadcastActive) {
                ensureHumanAccountBackgroundSync();
            } else if (!ColgramUiBridge.isAppInForeground()) {
                return;
            }
            kickBroadcastSchedulerIfActive();
            ColgramUnlimitedMemory.trimTransientMemoryIfNeeded(this);
            if (!ColgramDpiBypass.wasExplicitlyStopped() && !ColgramDpiBypass.isBound()) {
                ColgramOptimizer.scheduleAfterStartup(() -> {
                    if (ColgramDpiBypass.restartIfDeadAndWait(2000L)) {
                        kickHumanConnectionsNow();
                    }
                });
            }
            // Defender runs once after startup (+20s) + 24h idle/charging JobScheduler; never every 15m on heartbeat.
        } catch (Throwable t) {
            Log.w(TAG, "ensurePollers failed: " + t);
        }
    }

    private static volatile Class<?> cachedUserConfigClass;
    private static volatile java.lang.reflect.Method cachedUcGetInstance;
    private static volatile java.lang.reflect.Method cachedUcIsConfigLoaded;
    private static volatile java.lang.reflect.Method cachedUcLoadConfig;
    private static volatile java.lang.reflect.Method cachedUcIsActivated;
    private static volatile java.lang.reflect.Method cachedUcGetCurrentUser;
    private static volatile java.lang.reflect.Field cachedUserBotField;
    private static volatile Class<?> cachedConnectionsManagerClass;
    private static volatile java.lang.reflect.Method cachedCmGetInstance;
    private static volatile java.lang.reflect.Method cachedCmSetPushConnectionEnabled;
    private static volatile java.lang.reflect.Method cachedCmResumeNetworkMaybe;
    private static volatile java.lang.reflect.Method cachedCmCheckConnection;
    private static volatile java.lang.reflect.Method cachedCmGetConnectionState;
    private static volatile int cachedConnectionStateConnected = 3;
    private static volatile Class<?> cachedMessagesControllerClass;
    private static volatile java.lang.reflect.Method cachedMcGetInstance;
    private static volatile java.lang.reflect.Method cachedMcGetDifference;
    private static volatile java.lang.reflect.Field cachedStageQueueField;
    private static volatile java.lang.reflect.Method cachedStageQueuePostRunnable;
    private static volatile boolean reflectionInitDone = false;

    private static void ensureReflectionHandles() {
        if (reflectionInitDone) return;
        synchronized (ColgramForegroundService.class) {
            if (reflectionInitDone) return;
            try {
                Class<?> ucClass = Class.forName("org.telegram.messenger.UserConfig");
                cachedUserConfigClass = ucClass;
                cachedUcGetInstance = ucClass.getMethod("getInstance", int.class);
                try { cachedUcIsConfigLoaded = ucClass.getMethod("isConfigLoaded"); } catch (Throwable ignored) {}
                try { cachedUcLoadConfig = ucClass.getMethod("loadConfig"); } catch (Throwable ignored) {}
                cachedUcIsActivated = ucClass.getMethod("isClientActivated");
                cachedUcGetCurrentUser = ucClass.getMethod("getCurrentUser");
            } catch (Throwable ignored) {}
            try {
                Class<?> userClass = Class.forName("org.telegram.tgnet.TLRPC$User");
                cachedUserBotField = userClass.getField("bot");
            } catch (Throwable ignored) {}
            try {
                Class<?> cmClass = Class.forName("org.telegram.tgnet.ConnectionsManager");
                cachedConnectionsManagerClass = cmClass;
                cachedCmGetInstance = cmClass.getMethod("getInstance", int.class);
                try { cachedCmSetPushConnectionEnabled = cmClass.getMethod("setPushConnectionEnabled", boolean.class); } catch (Throwable ignored) {}
                try { cachedCmResumeNetworkMaybe = cmClass.getMethod("resumeNetworkMaybe"); } catch (Throwable ignored) {}
                try { cachedCmCheckConnection = cmClass.getMethod("checkConnection"); } catch (Throwable ignored) {}
                try { cachedCmGetConnectionState = cmClass.getMethod("getConnectionState"); } catch (Throwable ignored) {}
                try {
                    java.lang.reflect.Field connStateField = cmClass.getField("ConnectionStateConnected");
                    cachedConnectionStateConnected = connStateField.getInt(null);
                } catch (Throwable ignored) {}
            } catch (Throwable ignored) {}
            try {
                Class<?> mcClass = Class.forName("org.telegram.messenger.MessagesController");
                cachedMessagesControllerClass = mcClass;
                cachedMcGetInstance = mcClass.getMethod("getInstance", int.class);
                cachedMcGetDifference = mcClass.getMethod("getDifference");
            } catch (Throwable ignored) {}
            try {
                Class<?> utilClass = Class.forName("org.telegram.messenger.Utilities");
                java.lang.reflect.Field sqField = utilClass.getField("stageQueue");
                Object sq = sqField.get(null);
                if (sq != null) {
                    cachedStageQueuePostRunnable = sq.getClass().getMethod("postRunnable", Runnable.class);
                    cachedStageQueueField = sqField;
                }
            } catch (Throwable ignored) {}
            reflectionInitDone = true;
        }
    }

    static final long PUSH_RX_FRESHNESS_WAKE_MS = 120_000L;
    static final long ALWAYS_BG_KEEPALIVE_PULSE_MS = 300_000L;

    static boolean shouldSkipRedundantAccountKick(int connectionState, int connectedStateConst) {
        return connectionState == connectedStateConst;
    }

    static boolean shouldSkipRedundantAccountKick(int connectionState, int connectedStateConst,
                                                  boolean hasRecentMainDcOrPushRx) {
        return connectionState == connectedStateConst && hasRecentMainDcOrPushRx;
    }

    /**
     * CryoPulse CG64: Trust {@code ConnectionStateConnected (3)} + healthy open carrier across quiet
     * background intervals without requiring {@code <120s} RX, while still requiring fresh RX during
     * {@code ConnectionStateUpdating (5)} or active silent-drop OEM recovery.
     */
    static boolean shouldSkipRedundantAccountKick(int connectionState, int connectedStateConst,
                                                  boolean hasRecentMainDcOrPushRx,
                                                  boolean transportConnected,
                                                  int silentDropStreak) {
        if (connectionState != connectedStateConst) {
            return false;
        }
        if (silentDropStreak > 0) {
            return hasRecentMainDcOrPushRx;
        }
        return transportConnected || hasRecentMainDcOrPushRx;
    }

    private static long readMasquePingAckAgeMs() {
        try {
            if (!masquePingAckAgeChecked) {
                masquePingAckAgeChecked = true;
                try {
                    cachedMasquePingAckAgeMethod =
                            org.colgram.core.net.MasqueH2Engine.class.getMethod("getLastPingAckAgeMs");
                } catch (Throwable ignored) {}
            }
            java.lang.reflect.Method m = cachedMasquePingAckAgeMethod;
            if (m != null) {
                Object res = m.invoke(null);
                if (res instanceof Long) {
                    return (Long) res;
                }
            }
        } catch (Throwable ignored) {}
        return -1L;
    }

    static boolean isTransportConnectedNow() {
        try {
            if (ColgramDpiBypass.isNetPulseV2Active()) {
                if (org.colgram.core.net.MasqueH2Engine.isSuspendedForWarpTun()
                        || org.colgram.core.net.MasqueH2Engine.isSuspendedForExternalVpn()) {
                    return true;
                }
                return org.colgram.core.net.MasqueH2Engine.isRunning()
                        && org.colgram.core.net.MasqueH2Engine.isConnected();
            }
            return ColgramDpiBypass.isBound();
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean isTransportHealthyForBootJob() {
        return isTransportRxHealthy(safeElapsedRealtime());
    }

    static void notifyDozeReconnectSatisfied() {
        java.util.concurrent.CountDownLatch latch = ACTIVE_DOZE_RECONNECT_LATCH.get();
        if (latch != null) {
            latch.countDown();
        }
    }

    /**
     * Safely initializes ApplicationLoader.postInitApplication() on the main thread after a cold
     * reboot (when CE storage is unlocked) so MTProto sync & anti-delete run before UI launch.
     */
    static boolean ensureTelegramApplicationInitedOnMainThread(Context app, long waitMs) {
        if (ColgramProxyManager.isTelegramApplicationInited()) {
            return true;
        }
        if (app == null || !ColgramBootJobService.isUserUnlocked(app)) {
            return false;
        }
        long now = safeElapsedRealtime();
        long prev = lastPostInitAttemptMs;
        if (prev != 0L && now >= prev && now - prev < POST_INIT_COOLDOWN_MS) {
            return ColgramProxyManager.isTelegramApplicationInited();
        }
        if (!postInitInFlight.compareAndSet(false, true)) {
            return ColgramProxyManager.isTelegramApplicationInited();
        }
        lastPostInitAttemptMs = now;
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        Runnable initTask = () -> {
            try {
                if (!ColgramProxyManager.isTelegramApplicationInited()) {
                    Class<?> al = Class.forName("org.telegram.messenger.ApplicationLoader");
                    al.getMethod("postInitApplication").invoke(null);
                }
            } catch (Throwable t) {
                Log.w(TAG, "postInitApplication reflection failed: " + t.getMessage());
            } finally {
                postInitInFlight.set(false);
                latch.countDown();
            }
        };
        try {
            Looper mainLooper = Looper.getMainLooper();
            if (mainLooper == null || Thread.currentThread() == mainLooper.getThread()) {
                initTask.run();
            } else {
                new Handler(mainLooper).post(initTask);
                if (waitMs > 0L) {
                    try {
                        latch.await(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        } catch (Throwable t) {
            postInitInFlight.set(false);
            Log.w(TAG, "postInitApplication dispatch failed: " + t.getMessage());
        }
        return ColgramProxyManager.isTelegramApplicationInited();
    }

    static void kickActiveHumanAccounts(boolean triggerCheckConnection, boolean triggerGetDifference) {
        try {
            if (cachedAppContext != null) {
                try { ColgramNotificationPrefs.init(cachedAppContext); } catch (Throwable ignored) {}
            }
            ensureReflectionHandles();
            if (!cachedUcGetInstanceMethodAvailable() || cachedCmGetInstance == null) {
                return;
            }
            if (!ColgramProxyManager.isTelegramApplicationInited()) {
                if (cachedAppContext != null && ColgramBootJobService.isUserUnlocked(cachedAppContext)) {
                    ensureTelegramApplicationInitedOnMainThread(cachedAppContext, 0L);
                }
                return;
            }
            // Cold background wake fix: load UserConfig slot 0 BEFORE activating push connections so
            // UserConfig.selectedAccount and notification preferences are hydrated before updates arrive.
            try {
                Object uc0 = cachedUcGetInstance.invoke(null, 0);
                if (uc0 != null && cachedUcLoadConfig != null) {
                    boolean loaded = cachedUcIsConfigLoaded != null
                            && Boolean.TRUE.equals(cachedUcIsConfigLoaded.invoke(uc0));
                    if (!loaded) {
                        cachedUcLoadConfig.invoke(uc0);
                    }
                }
            } catch (Throwable ignored) {}
            for (int a = 0; a < 5; a++) {
                Object uc = cachedUcGetInstance.invoke(null, a);
                if (uc == null) continue;
                Boolean active = (Boolean) cachedUcIsActivated.invoke(uc);
                if (active == null || !active) continue;
                Object user = cachedUcGetCurrentUser != null ? cachedUcGetCurrentUser.invoke(uc) : null;
                if (user != null && cachedUserBotField != null) {
                    try {
                        if (cachedUserBotField.getBoolean(user)) continue;
                    } catch (Throwable ignored) {}
                }
                boolean recentPushRx = ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(PUSH_RX_FRESHNESS_WAKE_MS);
                boolean transportConnected = isTransportConnectedNow();
                int dropStreak = smartPulseSilentDropStreak;
                Object cm = ColgramProxyManager.peekConnectionsManagerInstance(a);
                boolean alreadyConnected = false;
                if (cm != null && cachedCmGetConnectionState != null) {
                    try {
                        Object st = cachedCmGetConnectionState.invoke(cm);
                        if (st instanceof Integer) {
                            alreadyConnected = shouldSkipRedundantAccountKick(
                                    (Integer) st, cachedConnectionStateConnected,
                                    recentPushRx, transportConnected, dropStreak);
                        }
                    } catch (Throwable ignored) {}
                }
                if (alreadyConnected) {
                    // CG42: Account is already ConnectionStateConnected — skip redundant
                    // setPushConnectionEnabled(true) / resumeNetworkMaybe() / checkConnection() /
                    // getDifference() kicks to prevent C++ push races and "Updating..." flaps!
                    continue;
                }
                if (cm != null) {
                    if (cachedCmSetPushConnectionEnabled != null) {
                        try { cachedCmSetPushConnectionEnabled.invoke(cm, true); } catch (Throwable ignored) {}
                    }
                    if (cachedCmResumeNetworkMaybe != null) {
                        try { cachedCmResumeNetworkMaybe.invoke(cm); } catch (Throwable ignored) {}
                    }
                    if (triggerCheckConnection && cachedCmCheckConnection != null) {
                        try { cachedCmCheckConnection.invoke(cm); } catch (Throwable ignored) {}
                    }
                }
                if (triggerGetDifference && cachedMcGetInstance != null && cachedMcGetDifference != null) {
                    final int acct = a;
                    Runnable diffTask = () -> {
                        try {
                            Object mc = cachedMcGetInstance.invoke(null, acct);
                            if (mc != null) cachedMcGetDifference.invoke(mc);
                        } catch (Throwable ignored) {}
                    };
                    if (cachedStageQueueField != null && cachedStageQueuePostRunnable != null) {
                        try {
                            Object sq = cachedStageQueueField.get(null);
                            if (sq != null) {
                                cachedStageQueuePostRunnable.invoke(sq, diffTask);
                            }
                        } catch (Throwable ignored) {}
                    } else {
                        diffTask.run();
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "human account sync kick error: " + t.getMessage());
        }
    }

    static boolean shouldKeepBackgroundAlive(boolean alwaysBackgroundEnabled, boolean hasBots) {
        return shouldKeepBackgroundAlive(alwaysBackgroundEnabled, hasBots, false);
    }

    static boolean shouldKeepBackgroundAlive(boolean alwaysBackgroundEnabled,
                                             boolean hasBots,
                                             boolean hasActiveBroadcast) {
        return alwaysBackgroundEnabled || hasBots || hasActiveBroadcast;
    }

    /**
     * Only pin a permanent foreground-service notification when bot accounts or an active
     * broadcast truly need it, or when the user explicitly opted in for aggressive OEM ROMs.
     */
    static boolean shouldRunPinnedForegroundService(boolean hasBots,
                                                    boolean hasActiveBroadcast,
                                                    boolean pinnedNotificationOptIn) {
        return hasBots || hasActiveBroadcast || pinnedNotificationOptIn;
    }

    static boolean shouldRunPinnedForegroundService(boolean alwaysBg,
                                                    boolean hasBots,
                                                    boolean hasActiveBroadcast,
                                                    boolean pinnedNotificationOptIn) {
        return (alwaysBg && pinnedNotificationOptIn) || hasBots || hasActiveBroadcast;
    }

    private boolean shouldPinNotificationNow(Context ctx) {
        if (kolitiNotificationActive) {
            return true;
        }
        boolean alwaysBg = ColgramConfig.isAlwaysBackgroundEnabled();
        boolean hasBots = hasConfiguredBotTokens(ctx);
        boolean hasBroadcast = broadcastNotificationActive || ColgramColemailerEngine.isBackgroundBroadcastActive();
        return shouldRunPinnedForegroundService(
                alwaysBg, hasBots, hasBroadcast, ColgramConfig.isPinnedBackgroundNotificationEnabled());
    }

    private boolean shouldKeepBackgroundAlive() {
        return shouldKeepBackgroundAlive(
                ColgramConfig.isAlwaysBackgroundEnabled(),
                hasAnyBotTokens(),
                ColgramColemailerEngine.isBackgroundBroadcastActive());
    }

    private void ensureHumanAccountBackgroundSync() {
        boolean broadcastActive = ColgramColemailerEngine.isBackgroundBroadcastActive();
        if (ColgramUiBridge.isAppInForeground()
                || (!ColgramConfig.isAlwaysBackgroundEnabled() && !broadcastActive)
                || (!broadcastActive && ColgramPowerGuard.shouldThrottle(this))) {
            return;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        boolean screenOn = ColgramPowerGuard.isScreenInteractive(this);
        if (!screenOn) {
            if (screenOffSinceMs == 0L) {
                screenOffSinceMs = now;
            }
        } else {
            screenOffSinceMs = 0L;
        }
        // Eco cadence: 5m interactive background, 15m screen-off (30m when throttled).
        boolean alwaysBg = ColgramConfig.isAlwaysBackgroundEnabled();
        boolean throttleBg = ColgramOptimizer.shouldThrottleBackgroundWork(this);
        boolean recentPushRx = ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(PUSH_RX_FRESHNESS_WAKE_MS);
        boolean connectedAndHealthy = isAnyAccountStrictlyConnected()
                && isTransportConnectedNow()
                && smartPulseSilentDropStreak == 0;
        if (connectedAndHealthy && !broadcastActive) {
            return;
        }
        long minIntervalMs = screenOn ? ALWAYS_BG_KEEPALIVE_PULSE_MS : DOZE_KEEPALIVE_INTERVAL_MS;
        if (!screenOn && !broadcastActive && !hasAnyBotTokens() && throttleBg) {
            minIntervalMs = DOZE_KEEPALIVE_INTERVAL_MS * 2L;
        }
        if ((alwaysBg && !throttleBg && !connectedAndHealthy) || broadcastActive) {
            minIntervalMs = Math.min(minIntervalMs, ALWAYS_BG_KEEPALIVE_PULSE_MS);
        }
        if (lastHumanSyncAtMs != 0L && now - lastHumanSyncAtMs < minIntervalMs) {
            return;
        }
        lastHumanSyncAtMs = now;
        ColgramDpiBypass.checkIdleMainDcKeepaliveIfNeeded();
        kickActiveHumanAccounts(!recentPushRx, false);
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        boolean broadcastActive = ColgramColemailerEngine.isBackgroundBroadcastActive();
        if (!ColgramConfig.isAlwaysBackgroundEnabled() && !hasAnyBotTokens() && !broadcastActive) {
            stopHeartbeat();
            foregroundStarted = false;
            serviceRunning = false;
            if (activeInstance == this) activeInstance = null;
            try {
                if (Build.VERSION.SDK_INT >= 24) {
                    stopForeground(Service.STOP_FOREGROUND_REMOVE);
                } else {
                    stopForeground(true);
                }
            } catch (Throwable ignored) {}
            try { stopSelf(); } catch (Throwable ignored) {}
            return;
        }
        if (!ColgramConfig.isAlwaysBackgroundEnabled() && !broadcastActive && ColgramDpiBypass.wasExplicitlyStopped()) return;
        try {
            // Schedule a JobScheduler recovery job instead of PendingIntent.getForegroundService
            // 4s alarm, which throws ForegroundServiceStartNotAllowedException on API 31-36 if
            // battery exemption is revoked between task removal and alarm delivery.
            ColgramBootJobService.scheduleRecoveryJob(this, 4_000L);
        } catch (Throwable t) {
            Log.w(TAG, "onTaskRemoved reschedule failed: " + t.getMessage());
        }
    }

    static final long BG_SCREEN_ON_HEARTBEAT_MS = 180_000L;

    static long computeBackgroundHeartbeatMs(boolean foreground, boolean screenInteractive) {
        if (foreground) return HEARTBEAT_MS;
        return screenInteractive ? BG_SCREEN_ON_HEARTBEAT_MS : SCREEN_OFF_HEARTBEAT_MS;
    }

    static long computeBackgroundHeartbeatMs(boolean foreground, boolean screenInteractive,
                                             boolean alwaysBackgroundEnabled) {
        if (foreground) return HEARTBEAT_MS;
        return screenInteractive ? BG_SCREEN_ON_HEARTBEAT_MS : SCREEN_OFF_HEARTBEAT_MS;
    }

    static long computeHeartbeatDelayMs(boolean foreground,
                                        boolean screenInteractive,
                                        boolean alwaysBg,
                                        boolean hasBots,
                                        boolean broadcastActive,
                                        int intervalFactor,
                                        boolean warmOrHotThermal,
                                        boolean throttleBgWork,
                                        boolean tgConnected,
                                        boolean transportConnected) {
        long baseMs;
        if (foreground) {
            baseMs = (!hasBots && !broadcastActive && tgConnected && transportConnected)
                    ? FG_IDLE_HEARTBEAT_MS
                    : HEARTBEAT_MS;
        } else {
            baseMs = computeBackgroundHeartbeatMs(false, screenInteractive, alwaysBg);
        }
        long delay = computeAdaptiveHeartbeatDelayMs(
                baseMs,
                intervalFactor,
                foreground,
                broadcastActive,
                warmOrHotThermal,
                throttleBgWork);
        if (!foreground && !screenInteractive && !hasBots && !broadcastActive && tgConnected && transportConnected) {
            delay = Math.max(SCREEN_OFF_HEARTBEAT_MS, Math.min(SCREEN_OFF_CRYO_HEARTBEAT_MS, delay));
        }
        if (!foreground && alwaysBg && !warmOrHotThermal && !throttleBgWork
                && (!tgConnected || !transportConnected)) {
            delay = Math.min(delay, ALWAYS_BG_KEEPALIVE_PULSE_MS);
        }
        return delay;
    }

    private long computeCurrentHeartbeatDelayMs() {
        boolean fg = ColgramUiBridge.isAppInForeground();
        boolean screenInteractive = ColgramPowerGuard.isScreenInteractive(ColgramForegroundService.this);
        boolean alwaysBg = ColgramConfig.isAlwaysBackgroundEnabled();
        boolean hasBots = hasAnyBotTokens();
        boolean broadcastActive = ColgramColemailerEngine.isBackgroundBroadcastActive();
        boolean warmOrHotThermal = ColgramPowerGuard.isWarmOrHotThermal(ColgramForegroundService.this);
        boolean throttleBgWork = ColgramOptimizer.shouldThrottleBackgroundWork(ColgramForegroundService.this);
        int factor = ColgramPowerGuard.intervalFactor(ColgramForegroundService.this);
        boolean tgConnected = isAnyAccountStrictlyConnected() || ColgramProxyManager.isTelegramConnected();
        boolean transportConnected = isTransportConnectedNow();
        return computeHeartbeatDelayMs(
                fg, screenInteractive, alwaysBg, hasBots, broadcastActive,
                factor, warmOrHotThermal, throttleBgWork, tgConnected, transportConnected);
    }

    static boolean shouldSkipIdleBackgroundHeartbeatWork(boolean foreground,
                                                         boolean hasBots,
                                                         boolean telegramConnected,
                                                         boolean localDpiBound) {
        return !foreground && !hasBots && telegramConnected && localDpiBound;
    }

    static boolean shouldSkipIdleBackgroundHeartbeatWork(boolean foreground,
                                                         boolean hasBots,
                                                         boolean telegramConnected,
                                                         boolean localDpiBound,
                                                         boolean recentMainDcOrPushRx) {
        return !foreground && !hasBots && telegramConnected && localDpiBound && recentMainDcOrPushRx;
    }

    static long computeAdaptiveHeartbeatDelayMs(long baseMs, int intervalFactor,
                                                boolean foreground, boolean broadcastActive,
                                                boolean warmOrHotThermal, boolean throttleBgWork) {
        int effectiveFactor = Math.max(1, intervalFactor);
        if (broadcastActive) {
            return baseMs * effectiveFactor;
        }
        if (foreground) {
            if (warmOrHotThermal || throttleBgWork) {
                return baseMs * Math.max(3, effectiveFactor);
            }
            return baseMs * effectiveFactor;
        }
        if (warmOrHotThermal && effectiveFactor < 6) {
            effectiveFactor = 6;
        } else if (throttleBgWork && effectiveFactor < 5) {
            effectiveFactor = 5;
        }
        return baseMs * effectiveFactor;
    }

    private void startHeartbeat() {
        synchronized (heartbeatLock) {
            Handler h = handler;
            if (heartbeat != null || h == null) {
                return;
            }
            final Runnable task = new Runnable() {
                @Override
                public void run() {
                    final boolean fg = ColgramUiBridge.isAppInForeground();
                    if (!fg && !shouldKeepBackgroundAlive()) {
                        // Stop periodic wake timer only when backgrounded with always-background OFF and no bots.
                        stopHeartbeat();
                        return;
                    }
                    final boolean broadcastActive = ColgramColemailerEngine.isBackgroundBroadcastActive();
                    final boolean alwaysBg = ColgramConfig.isAlwaysBackgroundEnabled();
                    final boolean hasBots = hasAnyBotTokens();
                    final boolean tgConnected = isAnyAccountStrictlyConnected() || ColgramProxyManager.isTelegramConnected();
                    final boolean transportConnected = isTransportConnectedNow();
                    final boolean screenInteractive = ColgramPowerGuard.isScreenInteractive(ColgramForegroundService.this);
                    if (!fg && !screenInteractive && tgConnected && transportConnected && !hasBots && !broadcastActive) {
                        // Park periodic heartbeat completely while screen-off & healthy; re-arms on SCREEN_ON / network loss / disconnect.
                        stopHeartbeat();
                        return;
                    }
                    final boolean recentPushRx = ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(PUSH_RX_FRESHNESS_WAKE_MS);
                    final boolean effectiveRxHealthy = recentPushRx
                            || (transportConnected && smartPulseSilentDropStreak == 0 && isAnyAccountStrictlyConnected());
                    boolean fgIdleSkip = fg && !hasBots && !broadcastActive && tgConnected && transportConnected;
                    if (!fgIdleSkip && (broadcastActive
                            || !shouldSkipIdleBackgroundHeartbeatWork(
                                    fg, hasBots,
                                    tgConnected,
                                    transportConnected,
                                    effectiveRxHealthy))) {
                        ensurePollers();
                    }
                    if (!fg && alwaysBg) {
                        if (!tgConnected || !transportConnected || !effectiveRxHealthy) {
                            ColgramDpiBypass.checkIdleMainDcKeepaliveIfNeeded();
                            ensureHumanAccountBackgroundSync();
                        }
                    }
                    synchronized (heartbeatLock) {
                        Handler curHandler = handler;
                        if (curHandler != null && heartbeat == this) {
                            long delay = computeCurrentHeartbeatDelayMs();
                            curHandler.postDelayed(this, delay);
                        }
                    }
                }
            };
            heartbeat = task;
            h.postDelayed(task, computeCurrentHeartbeatDelayMs());
        }
    }

    private void stopHeartbeat() {
        synchronized (heartbeatLock) {
            stopHeartbeatLocked();
        }
    }

    private void stopHeartbeatLocked() {
        Handler h = handler;
        if (heartbeat != null && h != null) {
            h.removeCallbacks(heartbeat);
        }
        heartbeat = null;
    }

    /** Stops periodic CPU wake timers immediately when backgrounded without active bots. */
    static boolean hasConfiguredBotTokens(Context ctx) {
        Context resolved = ctx != null ? (ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx) : null;
        if (resolved == null) {
            ColgramForegroundService inst = activeInstance;
            if (inst != null) {
                resolved = inst.getApplicationContext() != null ? inst.getApplicationContext() : inst;
            }
        }
        if (resolved == null) {
            resolved = cachedAppContext;
        }
        if (resolved == null) {
            try {
                Class<?> al = Class.forName("org.telegram.messenger.ApplicationLoader");
                Object c = al.getField("applicationContext").get(null);
                if (c instanceof Context) {
                    resolved = (Context) c;
                }
            } catch (Throwable ignored) {}
        }
        if (resolved == null) return false;
        for (int account = 0; account < 5; account++) {
            try {
                String token = ColgramBotSync.getBotToken(resolved, account);
                if (token != null && !token.isEmpty()) {
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        return false;
    }

    static boolean hasConfiguredBotTokens() {
        return hasConfiguredBotTokens(cachedAppContext);
    }

    public static void onAppBackgrounded() {
        ColgramCryoPulse.setAppForeground(false);
        markSmartPulseBackgroundEntered(safeElapsedRealtime());
        try { ColgramColemailerEngine.getInstance().flushPersistNow(); } catch (Throwable ignored) {}
        try { ColgramCloudVault.flushPendingAsync(); } catch (Throwable ignored) {}
        ColgramForegroundService inst = activeInstance;
        Context app = cachedAppContext;
        if (app == null && inst != null) {
            app = inst.getApplicationContext() != null ? inst.getApplicationContext() : inst;
        }
        if (app != null) {
            try {
                if (ColgramConfig.isAlwaysBackgroundEnabled()
                        || hasConfiguredBotTokens(app)
                        || ColgramColemailerEngine.isBackgroundBroadcastActive()) {
                    scheduleDozeKeepalive(app);
                }
            } catch (Throwable ignored) {}
        }
        if (inst == null) return;
        Handler h = inst.handler;
        if (h == null) return;
        h.post(() -> {
            if (ColgramUiBridge.isAppInForeground()) return;
            ColgramTelegramWsBridge.onBackgroundPause();
            if (inst.shouldKeepBackgroundAlive()) {
                inst.startHeartbeat();
                if (ColgramConfig.isAlwaysBackgroundEnabled()
                        || inst.hasAnyBotTokens()
                        || ColgramColemailerEngine.isBackgroundBroadcastActive()) {
                    scheduleDozeKeepalive(inst.getApplicationContext());
                }
            } else {
                // Stop periodic wake loops only when always-background is OFF and no bot pollers exist.
                inst.stopHeartbeat();
            }
            try {
                ColgramUnlimitedMemory.trimTransientMemoryIfNeeded(inst);
            } catch (Throwable ignored) {}
        });
    }

    // ---------------------------------------------------------------------------------------
    // CG61 Smart-Pulse Adaptive Demand-Driven Keepalive (Pure Decision Engine + Self-Healing)
    // ---------------------------------------------------------------------------------------

    /** Rule E: stretches non-broadcast keepalive interval by 1.5x, capped at 120m non-waking / 45m waking. */
    static long stretchIntervalForThermal(long baseIntervalMs, boolean wakeup) {
        if (baseIntervalMs <= 0L) return 0L;
        long stretched = (baseIntervalMs * 3L) / 2L;
        long cap = wakeup ? SMART_PULSE_MAX_WAKING_INTERVAL_MS : SMART_PULSE_MAX_NON_WAKING_INTERVAL_MS;
        return Math.min(cap, stretched);
    }

    /**
     * Pure JVM-testable Smart-Pulse decision engine covering Rules A/B/C/E:
     * - Rule A: activeBroadcast (15m, never thermal-stretched) / hasBots (25m, 1.5x if thermal) -> DEMAND_BOT waking
     * - Rule B: alwaysBg steady-state with silentDropStreak==0 and (batteryExempt || recentRx<35m || interactive)
     *           -> ZERO_WAKE non-waking ELAPSED_REALTIME with {45m, 60m, 90m} backoff (cap 90m; 120m w/ thermal)
     * - Rule C: learned OEM socket-kill self-healing (silentDropStreak>0) or unexempt screen-off stale RX
     *           -> ADAPTIVE_WAKE ELAPSED_REALTIME_WAKEUP with {20m, 30m, 45m} learning cadence (cap 45m w/ thermal)
     * - Rule E: coolLockOrThermal && !activeBroadcast stretches interval by 1.5x (120m non-waking / 45m waking cap)
     */
    static SmartPulsePlan computeSmartPulsePlan(
            boolean alwaysBg,
            boolean hasBots,
            boolean activeBroadcast,
            boolean batteryExempt,
            long recentRxAgeMs,
            int silentDropStreak,
            int consecutiveHealthyWakes,
            boolean coolLockOrThermal,
            boolean screenInteractive) {
        return computeSmartPulsePlan(
                alwaysBg,
                hasBots,
                activeBroadcast,
                batteryExempt,
                recentRxAgeMs,
                silentDropStreak,
                consecutiveHealthyWakes,
                coolLockOrThermal,
                screenInteractive,
                true);
    }

    static SmartPulsePlan computeSmartPulsePlan(
            boolean alwaysBg,
            boolean hasBots,
            boolean activeBroadcast,
            boolean batteryExempt,
            long recentRxAgeMs,
            int silentDropStreak,
            int consecutiveHealthyWakes,
            boolean coolLockOrThermal,
            boolean screenInteractive,
            boolean fgsRunning) {
        int streak = Math.max(0, Math.min(SMART_PULSE_MAX_DROP_STREAK, silentDropStreak));
        int healthy = Math.max(0, Math.min(SMART_PULSE_MAX_HEALTHY_STREAK, consecutiveHealthyWakes));
        if (!alwaysBg && !hasBots && !activeBroadcast) {
            return new SmartPulsePlan(
                    SMART_PULSE_MODE_OFF,
                    AlarmManager.ELAPSED_REALTIME,
                    false,
                    false,
                    0L,
                    0L,
                    false,
                    streak,
                    healthy,
                    "disabled");
        }
        // Rule A (Immediate/Active Work)
        if (activeBroadcast || hasBots) {
            if (activeBroadcast) {
                return new SmartPulsePlan(
                        SMART_PULSE_MODE_DEMAND_BOT,
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        true,
                        true,
                        SMART_PULSE_BROADCAST_INTERVAL_MS,
                        0L,
                        false,
                        streak,
                        healthy,
                        "broadcast");
            }
            long intervalMs = SMART_PULSE_BOT_INTERVAL_MS;
            boolean stretched = false;
            if (coolLockOrThermal) {
                intervalMs = stretchIntervalForThermal(intervalMs, true);
                stretched = true;
            }
            return new SmartPulsePlan(
                    SMART_PULSE_MODE_DEMAND_BOT,
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    true,
                    true,
                    intervalMs,
                    0L,
                    stretched,
                    streak,
                    healthy,
                    "bots");
        }
        // CG73: When always-background is ON but FGS is NOT running, never park on a non-waking
        // 45-120m ZERO_WAKE alarm; wake via setAndAllowWhileIdle every 20m (15-20m band).
        if (!fgsRunning && alwaysBg) {
            long intervalMs = SMART_PULSE_ADAPTIVE_WAKE_INTERVALS_MS[0];
            boolean stretched = false;
            if (coolLockOrThermal) {
                intervalMs = stretchIntervalForThermal(intervalMs, true);
                stretched = true;
            }
            return new SmartPulsePlan(
                    SMART_PULSE_MODE_ADAPTIVE_WAKE,
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    true,
                    true,
                    intervalMs,
                    0L,
                    stretched,
                    streak,
                    healthy,
                    "no_fgs_wakeup");
        }
        // Rule B (Healthy Steady State — ZERO Doze Break!)
        boolean recentRxFresh = recentRxAgeMs >= 0L && recentRxAgeMs < SMART_PULSE_RX_FRESH_WINDOW_MS;
        if (streak == 0 && (batteryExempt || recentRxFresh || screenInteractive)) {
            int idx = Math.min(SMART_PULSE_ZERO_WAKE_BACKOFF_MS.length - 1, healthy);
            long intervalMs = SMART_PULSE_ZERO_WAKE_BACKOFF_MS[idx];
            boolean stretched = false;
            if (coolLockOrThermal) {
                intervalMs = stretchIntervalForThermal(intervalMs, false);
                stretched = true;
            }
            long maxWindow = screenInteractive
                    ? SMART_PULSE_NON_WAKING_WINDOW_INTERACTIVE_MS
                    : SMART_PULSE_NON_WAKING_WINDOW_IDLE_MS;
            long windowMs = Math.min(maxWindow, Math.max(60_000L, intervalMs / 4L));
            String reason = (batteryExempt || recentRxFresh) ? "healthy_zero_wake" : "interactive_zero_wake";
            return new SmartPulsePlan(
                    SMART_PULSE_MODE_ZERO_WAKE,
                    AlarmManager.ELAPSED_REALTIME,
                    false,
                    false,
                    intervalMs,
                    windowMs,
                    stretched,
                    streak,
                    healthy,
                    reason);
        }
        // Rule C (Learned OEM Socket-Kill Self-Healing — Doze-Break ONLY When Proven Needed!)
        long baseIntervalMs;
        String reason;
        if (streak >= 3) {
            baseIntervalMs = SMART_PULSE_ADAPTIVE_WAKE_INTERVALS_MS[0];
            reason = "oem_self_heal_high";
        } else if (streak == 2) {
            baseIntervalMs = SMART_PULSE_ADAPTIVE_WAKE_INTERVALS_MS[1];
            reason = "oem_self_heal_mid";
        } else if (streak == 1) {
            baseIntervalMs = SMART_PULSE_ADAPTIVE_WAKE_INTERVALS_MS[2];
            reason = "oem_self_heal_low";
        } else {
            long intervalMs = SMART_PULSE_ADAPTIVE_WAKE_INTERVALS_MS[2];
            boolean stretched = false;
            if (coolLockOrThermal) {
                intervalMs = stretchIntervalForThermal(intervalMs, true);
                stretched = true;
            }
            return new SmartPulsePlan(
                    SMART_PULSE_MODE_ADAPTIVE_WAKE,
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    true,
                    true,
                    intervalMs,
                    0L,
                    stretched,
                    streak,
                    healthy,
                    "unexempt_stale_rx");
        }
        long intervalMs = baseIntervalMs;
        boolean stretched = false;
        if (coolLockOrThermal) {
            intervalMs = stretchIntervalForThermal(intervalMs, true);
            stretched = true;
        }
        return new SmartPulsePlan(
                SMART_PULSE_MODE_ADAPTIVE_WAKE,
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                true,
                true,
                intervalMs,
                0L,
                stretched,
                streak,
                healthy,
                reason);
    }

    /** Rule D pure predicate: healthy wakes return in <1ms without calling onWakePulse or triggering FGS/probe churn. */
    static boolean shouldSkipHealthyDozePulse(boolean broadcastActive,
                                              boolean hasBots,
                                              boolean fgsRunning,
                                              boolean socketHealthy) {
        if (broadcastActive) return false;
        if (hasBots && !fgsRunning) return false;
        return socketHealthy;
    }

    /** Pure learning transition returning {nextSilentDropStreak, nextConsecutiveHealthyWakes} on unexpected drop. */
    static int[] transitionSmartPulseOnUnexpectedDrop(int silentDropStreak, int consecutiveHealthyWakes) {
        int nextStreak = Math.min(SMART_PULSE_MAX_DROP_STREAK, Math.max(0, silentDropStreak) + 1);
        return new int[]{nextStreak, 0};
    }

    /** Pure learning transition returning {nextSilentDropStreak, nextConsecutiveHealthyWakes} on healthy wake. */
    static int[] transitionSmartPulseOnHealthyWake(int silentDropStreak, int consecutiveHealthyWakes) {
        int curStreak = Math.max(0, Math.min(SMART_PULSE_MAX_DROP_STREAK, silentDropStreak));
        int curHealthy = Math.max(0, Math.min(SMART_PULSE_MAX_HEALTHY_STREAK, consecutiveHealthyWakes));
        if (curStreak > 0) {
            int nextHealthy = curHealthy + 1;
            if (nextHealthy >= SMART_PULSE_HEALTHY_WAKES_TO_HEAL) {
                return new int[]{curStreak - 1, 0};
            }
            return new int[]{curStreak, nextHealthy};
        }
        return new int[]{0, Math.min(SMART_PULSE_MAX_HEALTHY_STREAK, curHealthy + 1)};
    }

    /** Pure classifier distinguishing real same-boot OEM process kills from normal reboots or clean stops. */
    static boolean isUnexpectedSameBootProcessKill(int prevPid,
                                                   int curPid,
                                                   boolean prevExpectedBg,
                                                   long prevElapsedMs,
                                                   long curElapsedMs,
                                                   long prevWallMs,
                                                   long curWallMs,
                                                   boolean startStickyNullIntent) {
        if (startStickyNullIntent) {
            return true;
        }
        if (!prevExpectedBg || prevPid <= 0 || curPid <= 0 || prevPid == curPid) {
            return false;
        }
        if (prevElapsedMs <= 0L || curElapsedMs <= prevElapsedMs) {
            return false;
        }
        if (prevWallMs > 0L && curWallMs > 0L) {
            long elapsedDelta = curElapsedMs - prevElapsedMs;
            long wallDelta = curWallMs - prevWallMs;
            if (wallDelta < 0L || Math.abs(wallDelta - elapsedDelta) > SMART_PULSE_SAME_BOOT_CLOCK_TOLERANCE_MS) {
                return false;
            }
        }
        return true;
    }

    /** Pure classifier deciding whether a wake/screen-on/network event proves background health or unexpected OEM drop. */
    static int evaluateBackgroundHealthObservation(boolean keepAliveWanted,
                                                   boolean appInitialized,
                                                   boolean networkOnline,
                                                   boolean fromPulseAlarm,
                                                   long backgroundGapMs,
                                                   boolean tgConnected,
                                                   boolean transportRxHealthy,
                                                   boolean unexpectedProcessRestart) {
        if (!keepAliveWanted) {
            return HEALTH_OBS_IGNORE;
        }
        if (unexpectedProcessRestart) {
            return networkOnline ? HEALTH_OBS_UNEXPECTED_DROP : HEALTH_OBS_IGNORE;
        }
        if (!appInitialized || !networkOnline) {
            return HEALTH_OBS_IGNORE;
        }
        if (!fromPulseAlarm && backgroundGapMs < SMART_PULSE_UNEXPECTED_BG_GAP_MS) {
            return HEALTH_OBS_IGNORE;
        }
        if (tgConnected && transportRxHealthy) {
            return HEALTH_OBS_HEALTHY;
        }
        if (!tgConnected && !transportRxHealthy
                && (backgroundGapMs >= SMART_PULSE_UNEXPECTED_BG_GAP_MS
                        || (fromPulseAlarm && backgroundGapMs < 0L))) {
            return HEALTH_OBS_UNEXPECTED_DROP;
        }
        return HEALTH_OBS_IGNORE;
    }

    /** Pure-JVM formatter backing {@link #getSmartPulseSummary()}. */
    static String formatSmartPulseSummary(String mode,
                                          long intervalMs,
                                          int silentDropStreak,
                                          int consecutiveHealthyWakes,
                                          long skippedHealthy,
                                          long avoidedWakeups) {
        String safeMode = (mode != null && !mode.isEmpty()) ? mode : SMART_PULSE_MODE_OFF;
        long intervalMin = intervalMs > 0L ? Math.round(intervalMs / 60_000.0d) : 0L;
        return String.format(java.util.Locale.US,
                "smartPulse=%s interval=%dm silentDropStreak=%d healthyWakes=%d skippedHealthy=%d avoidedWakeups=%d",
                safeMode,
                intervalMin,
                Math.max(0, silentDropStreak),
                Math.max(0, consecutiveHealthyWakes),
                Math.max(0L, skippedHealthy),
                Math.max(0L, avoidedWakeups));
    }

    /** Concise read-only telemetry summary of live Smart-Pulse keepalive mode, cadence, and savings counters. */
    public static String getSmartPulseSummary() {
        SmartPulsePlan plan = lastSmartPulsePlan;
        if (plan == null) {
            Context app = cachedAppContext;
            if (app != null) {
                ensureSmartPulseStateLoaded(app);
            }
            boolean broadcastActive = false;
            boolean hasBots = false;
            boolean alwaysBg = false;
            boolean batteryExempt = false;
            boolean screenInteractive = true;
            boolean coolLockOrThermal = false;
            long rxAgeMs = -1L;
            try {
                broadcastActive = ColgramColemailerEngine.isBackgroundBroadcastActive();
                hasBots = hasConfiguredBotTokens(app);
                alwaysBg = ColgramConfig.isAlwaysBackgroundEnabled();
                if (app != null) {
                    batteryExempt = ColgramPowerGuard.isBatteryExemptionGranted(app);
                    screenInteractive = ColgramPowerGuard.isScreenInteractive(app);
                    boolean ecoUltra = ColgramOptimizer.getEcoMode(app) == ColgramOptimizer.ECO_ULTRA;
                    coolLockOrThermal = hasBots && !broadcastActive
                            ? ColgramPowerGuard.isThermalThrottled(app)
                            : (!broadcastActive && (ColgramPowerGuard.isCoolLockActive(app)
                                    || ColgramPowerGuard.isThermalThrottled(app)
                                    || ColgramPowerGuard.isPowerSaveMode(app)
                                    || ecoUltra));
                    rxAgeMs = measureRecentRxAgeMs(safeElapsedRealtime());
                }
            } catch (Throwable ignored) {}
            plan = computeSmartPulsePlan(
                    alwaysBg,
                    hasBots,
                    broadcastActive,
                    batteryExempt,
                    rxAgeMs,
                    smartPulseSilentDropStreak,
                    smartPulseConsecutiveHealthyWakes,
                    coolLockOrThermal,
                    screenInteractive,
                    isServiceRunning());
        }
        return formatSmartPulseSummary(
                plan.mode,
                plan.intervalMs,
                smartPulseSilentDropStreak,
                smartPulseConsecutiveHealthyWakes,
                smartPulsesSkippedHealthy.get(),
                smartPulseAvoidedWakeups.get());
    }

    static int getSmartPulseSilentDropStreak() {
        return smartPulseSilentDropStreak;
    }

    static int getSmartPulseConsecutiveHealthyWakes() {
        return smartPulseConsecutiveHealthyWakes;
    }

    static long getSmartPulsesSkippedHealthy() {
        return smartPulsesSkippedHealthy.get();
    }

    static long getSmartPulseAvoidedWakeups() {
        return smartPulseAvoidedWakeups.get();
    }

    static SmartPulsePlan getLastSmartPulsePlan() {
        return lastSmartPulsePlan;
    }

    static void seedSmartPulseStateForTest(int silentDropStreak,
                                           int consecutiveHealthyWakes,
                                           long skippedHealthy,
                                           long avoidedWakeups,
                                           SmartPulsePlan plan) {
        synchronized (SMART_PULSE_LOCK) {
            smartPulsePrefsLoaded = true;
            smartPulseSilentDropStreak = Math.max(0, Math.min(SMART_PULSE_MAX_DROP_STREAK, silentDropStreak));
            smartPulseConsecutiveHealthyWakes = Math.max(0, Math.min(SMART_PULSE_MAX_HEALTHY_STREAK, consecutiveHealthyWakes));
            smartPulsesSkippedHealthy.set(Math.max(0L, skippedHealthy));
            smartPulseAvoidedWakeups.set(Math.max(0L, avoidedWakeups));
            lastSmartPulsePlan = plan;
        }
    }

    private static int safeMyPid() {
        try {
            return Process.myPid();
        } catch (Throwable ignored) {
            return 1;
        }
    }

    private static SharedPreferences getSmartPulsePrefs(Context app) {
        if (app == null || !ColgramBootJobService.isUserUnlocked(app)) {
            return null;
        }
        try {
            return app.getSharedPreferences(SMART_PULSE_PREFS, Context.MODE_PRIVATE);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Loads persisted Smart-Pulse learning counters safely using safeGetInt/safeGetLong. */
    static boolean loadSmartPulseFromPrefs(SharedPreferences sp, int curPid, long curElapsedMs, long curWallMs) {
        if (sp == null) return false;
        synchronized (SMART_PULSE_LOCK) {
            int streak = Math.max(0, Math.min(SMART_PULSE_MAX_DROP_STREAK,
                    ColgramConfig.safeGetInt(sp, KEY_SP_SILENT_DROP_STREAK, 0)));
            int healthy = Math.max(0, Math.min(SMART_PULSE_MAX_HEALTHY_STREAK,
                    ColgramConfig.safeGetInt(sp, KEY_SP_CONSECUTIVE_HEALTHY, 0)));
            long skipped = Math.max(0L, ColgramConfig.safeGetLong(sp, KEY_SP_SKIPPED_HEALTHY, 0L));
            long avoided = Math.max(0L, ColgramConfig.safeGetLong(sp, KEY_SP_AVOIDED_WAKEUPS, 0L));
            int prevPid = ColgramConfig.safeGetInt(sp, KEY_SP_LAST_ALIVE_PID, 0);
            long prevElapsed = ColgramConfig.safeGetLong(sp, KEY_SP_LAST_ALIVE_ELAPSED_MS, 0L);
            long prevWall = ColgramConfig.safeGetLong(sp, KEY_SP_LAST_ALIVE_WALL_MS, 0L);
            int prevExpectedBgInt = ColgramConfig.safeGetInt(sp, KEY_SP_EXPECTED_BG, 0);
            boolean prevExpectedBg = prevExpectedBgInt != 0;

            smartPulseSilentDropStreak = streak;
            smartPulseConsecutiveHealthyWakes = healthy;
            smartPulsesSkippedHealthy.set(skipped);
            smartPulseAvoidedWakeups.set(avoided);
            smartPulseExpectedBg = prevExpectedBg;

            persistedSilentDropStreak = streak;
            persistedConsecutiveHealthyWakes = healthy;
            persistedSkippedHealthy = skipped;
            persistedAvoidedWakeups = avoided;
            persistedAlivePid = prevPid;
            persistedExpectedBg = prevExpectedBg ? 1 : 0;

            boolean unexpectedKill = isUnexpectedSameBootProcessKill(
                    prevPid, curPid, prevExpectedBg, prevElapsed, curElapsedMs, prevWall, curWallMs, false);
            if (unexpectedKill) {
                pendingUnexpectedRestartObserved = true;
            }
            smartPulsePrefsLoaded = true;
            return unexpectedKill;
        }
    }

    /** Writes Smart-Pulse counters to SharedPreferences ONLY when at least one persisted field actually changed. */
    static boolean persistSmartPulseToPrefsIfChanged(SharedPreferences sp,
                                                     int curPid,
                                                     long curElapsedMs,
                                                     long curWallMs) {
        if (sp == null) return false;
        synchronized (SMART_PULSE_LOCK) {
            int streak = smartPulseSilentDropStreak;
            int healthy = smartPulseConsecutiveHealthyWakes;
            long skipped = smartPulsesSkippedHealthy.get();
            long avoided = smartPulseAvoidedWakeups.get();
            int expectedBgInt = smartPulseExpectedBg ? 1 : 0;

            boolean streakChanged = streak != persistedSilentDropStreak;
            boolean healthyChanged = healthy != persistedConsecutiveHealthyWakes;
            boolean skippedChanged = skipped != persistedSkippedHealthy;
            boolean avoidedChanged = avoided != persistedAvoidedWakeups;
            boolean pidChanged = curPid > 0 && curPid != persistedAlivePid;
            boolean expectedChanged = expectedBgInt != persistedExpectedBg;

            if (!streakChanged && !healthyChanged && !skippedChanged
                    && !avoidedChanged && !pidChanged && !expectedChanged) {
                return false;
            }
            try {
                SharedPreferences.Editor ed = sp.edit();
                if (ed == null) return false;
                if (streakChanged) ed.putInt(KEY_SP_SILENT_DROP_STREAK, streak);
                if (healthyChanged) ed.putInt(KEY_SP_CONSECUTIVE_HEALTHY, healthy);
                if (skippedChanged) ed.putLong(KEY_SP_SKIPPED_HEALTHY, skipped);
                if (avoidedChanged) ed.putLong(KEY_SP_AVOIDED_WAKEUPS, avoided);
                if (expectedChanged) ed.putInt(KEY_SP_EXPECTED_BG, expectedBgInt);
                if (pidChanged || expectedChanged) {
                    if (curPid > 0) ed.putInt(KEY_SP_LAST_ALIVE_PID, curPid);
                    if (curElapsedMs > 0L) ed.putLong(KEY_SP_LAST_ALIVE_ELAPSED_MS, curElapsedMs);
                    if (curWallMs > 0L) ed.putLong(KEY_SP_LAST_ALIVE_WALL_MS, curWallMs);
                }
                ed.apply();
                persistedSilentDropStreak = streak;
                persistedConsecutiveHealthyWakes = healthy;
                persistedSkippedHealthy = skipped;
                persistedAvoidedWakeups = avoided;
                persistedExpectedBg = expectedBgInt;
                if (curPid > 0 && (pidChanged || expectedChanged)) {
                    persistedAlivePid = curPid;
                }
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    private static void ensureSmartPulseStateLoaded(Context app) {
        if (smartPulsePrefsLoaded || app == null) return;
        SharedPreferences sp = getSmartPulsePrefs(app);
        if (sp == null) return;
        synchronized (SMART_PULSE_LOCK) {
            if (smartPulsePrefsLoaded) return;
            loadSmartPulseFromPrefs(sp, safeMyPid(), safeElapsedRealtime(), System.currentTimeMillis());
        }
    }

    private static void persistSmartPulseIfChanged(Context app, long nowElapsed) {
        if (app == null) return;
        SharedPreferences sp = getSmartPulsePrefs(app);
        if (sp == null) return;
        persistSmartPulseToPrefsIfChanged(sp, safeMyPid(), nowElapsed, System.currentTimeMillis());
    }

    private static void markSmartPulseBackgroundEntered(long nowElapsed) {
        if (nowElapsed <= 0L) return;
        if (smartPulseBgBaselineElapsedMs == 0L || nowElapsed < smartPulseBgBaselineElapsedMs) {
            smartPulseBgBaselineElapsedMs = nowElapsed;
        }
    }

    private static void clearSmartPulseBackgroundEntered() {
        smartPulseBgBaselineElapsedMs = 0L;
    }

    private static long computeObservedBgGapMs(long nowElapsed) {
        long base = smartPulseBgBaselineElapsedMs > 0L ? smartPulseBgBaselineElapsedMs : screenOffSinceMs;
        if (base <= 0L || nowElapsed < base) {
            return -1L;
        }
        return nowElapsed - base;
    }

    private static long computeObservedRxElapsedAgeMs(long nowElapsed) {
        long last = lastObservedRxElapsedMs;
        if (last <= 0L || nowElapsed < last) {
            return -1L;
        }
        return nowElapsed - last;
    }

    private static long sampleCurrentRxBytes() {
        try {
            if (ColgramDpiBypass.isNetPulseV2Active()) {
                return org.colgram.core.net.MasqueH2Engine.bytesFromTarget();
            }
            return ColgramDpiBypass.bytesFromTarget();
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    /** CG63: Maximum RX age (ms) for ConnectionStateUpdating (5) to still be considered actively syncing rather than wedged. */
    static final long UPDATING_HEALTHY_RX_AGE_MS = 12_000L;

    /** CG63: Flow-only RX age strictly for ConnectionStateUpdating (5) wedged-sync detection (never H2 PING). */
    private static long measureFlowOnlyRxAgeMs(long nowElapsed) {
        try {
            if (ColgramDpiBypass.isNetPulseV2Active()) {
                boolean suspendedForOverlay = org.colgram.core.net.MasqueH2Engine.isSuspendedForWarpTun()
                        || org.colgram.core.net.MasqueH2Engine.isSuspendedForExternalVpn();
                if (suspendedForOverlay) {
                    return isAnyAccountTelegramConnected(nowElapsed, true)
                            ? 0L : computeObservedRxElapsedAgeMs(nowElapsed);
                }
                boolean engineHealthy = org.colgram.core.net.MasqueH2Engine.isRunning()
                        && org.colgram.core.net.MasqueH2Engine.isConnected();
                if (engineHealthy) {
                    long flowAge = org.colgram.core.net.MasqueH2Engine.getLastFlowRxAgeMs();
                    if (flowAge >= 0L) {
                        return flowAge;
                    }
                    return computeObservedRxElapsedAgeMs(nowElapsed);
                }
                return -1L;
            }
            if (ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(PUSH_RX_FRESHNESS_WAKE_MS)) {
                return 0L;
            }
            if (ColgramDpiBypass.hasRecentRxWithin(SMART_PULSE_UNEXPECTED_BG_GAP_MS)) {
                return 5L * 60L * 1000L;
            }
            if (ColgramDpiBypass.hasRecentRxWithin(SMART_PULSE_RX_FRESH_WINDOW_MS)) {
                return 20L * 60L * 1000L;
            }
        } catch (Throwable ignored) {}
        return computeObservedRxElapsedAgeMs(nowElapsed);
    }

    private static long measureRecentRxAgeMs(long nowElapsed) {
        long curRx = sampleCurrentRxBytes();
        if (curRx > 0L) {
            long prevBytes = lastObservedRxBytes;
            if (curRx != prevBytes) {
                lastObservedRxBytes = curRx;
                lastObservedRxElapsedMs = nowElapsed;
            }
        }
        try {
            if (ColgramDpiBypass.isNetPulseV2Active()) {
                boolean suspendedForOverlay = org.colgram.core.net.MasqueH2Engine.isSuspendedForWarpTun()
                        || org.colgram.core.net.MasqueH2Engine.isSuspendedForExternalVpn();
                if (suspendedForOverlay) {
                    return isAnyAccountTelegramConnected(nowElapsed, true)
                            ? 0L : computeObservedRxElapsedAgeMs(nowElapsed);
                }
                boolean engineHealthy = org.colgram.core.net.MasqueH2Engine.isRunning()
                        && org.colgram.core.net.MasqueH2Engine.isConnected();
                if (engineHealthy) {
                    long flowAge = org.colgram.core.net.MasqueH2Engine.getLastFlowRxAgeMs();
                    if (flowAge >= 0L && flowAge < SMART_PULSE_RX_FRESH_WINDOW_MS) {
                        return flowAge;
                    }
                    // CG64 quiet-night fix: when account is strictly ConnectionStateConnected (3)
                    // (NOT ConnectionStateUpdating (5)), trust the live open MasqueH2Engine carrier
                    // + H2 PING ACK freshness so Rule B ZERO_WAKE does not degrade into 45m wakes.
                    if (isAnyAccountStrictlyConnected()) {
                        long pingAckAge = readMasquePingAckAgeMs();
                        if (pingAckAge >= 0L) {
                            return pingAckAge;
                        }
                        return 0L;
                    }
                    if (flowAge >= 0L) {
                        return flowAge;
                    }
                    return computeObservedRxElapsedAgeMs(nowElapsed);
                }
                return -1L;
            }
            if (ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(PUSH_RX_FRESHNESS_WAKE_MS)) {
                return 0L;
            }
            if (ColgramDpiBypass.hasRecentRxWithin(SMART_PULSE_UNEXPECTED_BG_GAP_MS)) {
                return 5L * 60L * 1000L;
            }
            if (ColgramDpiBypass.hasRecentRxWithin(SMART_PULSE_RX_FRESH_WINDOW_MS)) {
                return 20L * 60L * 1000L;
            }
        } catch (Throwable ignored) {}
        return computeObservedRxElapsedAgeMs(nowElapsed);
    }

    private static boolean isTransportRxHealthy(long nowElapsed) {
        try {
            if (ColgramDpiBypass.isNetPulseV2Active()) {
                boolean suspendedForOverlay = org.colgram.core.net.MasqueH2Engine.isSuspendedForWarpTun()
                        || org.colgram.core.net.MasqueH2Engine.isSuspendedForExternalVpn();
                if (suspendedForOverlay) {
                    return isAnyAccountTelegramConnected(nowElapsed, true);
                }
                if (!org.colgram.core.net.MasqueH2Engine.isRunning()
                        || !org.colgram.core.net.MasqueH2Engine.isConnected()) {
                    return false;
                }
                long flowAge = org.colgram.core.net.MasqueH2Engine.getLastFlowRxAgeMs();
                if (flowAge >= 0L && flowAge < SMART_PULSE_RX_FRESH_WINDOW_MS) {
                    return true;
                }
                // CG64 quiet-night fix: for ConnectionStateConnected (3), trust connected H2 carrier + PING ACK.
                if (isAnyAccountStrictlyConnected()) {
                    long pingAckAge = readMasquePingAckAgeMs();
                    return pingAckAge < 0L || pingAckAge < SMART_PULSE_RX_FRESH_WINDOW_MS;
                }
                long rxAge = measureFlowOnlyRxAgeMs(nowElapsed);
                return rxAge >= 0L && rxAge < SMART_PULSE_RX_FRESH_WINDOW_MS;
            }
            if (!ColgramDpiBypass.isBound()) {
                return false;
            }
            return ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(PUSH_RX_FRESHNESS_WAKE_MS)
                    || ColgramDpiBypass.hasRecentRxWithin(SMART_PULSE_RX_FRESH_WINDOW_MS);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean applySmartPulseHealthyObservation(Context app,
                                                             long nowElapsed,
                                                             boolean countSkippedPulse,
                                                             boolean allowLearningTransition) {
        boolean changed = false;
        synchronized (SMART_PULSE_LOCK) {
            if (countSkippedPulse) {
                smartPulsesSkippedHealthy.incrementAndGet();
                changed = true;
            }
            if (allowLearningTransition) {
                long prevObs = lastSmartPulseObservationElapsedMs;
                boolean withinDedup = prevObs > 0L && nowElapsed >= prevObs
                        && (nowElapsed - prevObs) < SMART_PULSE_OBSERVATION_DEDUP_MS;
                if (!withinDedup) {
                    int prevStreak = smartPulseSilentDropStreak;
                    int prevHealthy = smartPulseConsecutiveHealthyWakes;
                    int[] next = transitionSmartPulseOnHealthyWake(prevStreak, prevHealthy);
                    smartPulseSilentDropStreak = next[0];
                    smartPulseConsecutiveHealthyWakes = next[1];
                    if (next[0] != prevStreak || next[1] != prevHealthy) {
                        changed = true;
                    }
                    lastSmartPulseObservationElapsedMs = nowElapsed;
                }
            }
        }
        if (changed && app != null) {
            persistSmartPulseIfChanged(app, nowElapsed);
        }
        return changed;
    }

    private static boolean applySmartPulseUnexpectedDrop(Context app, long nowElapsed, String source) {
        int newStreak;
        boolean changed;
        synchronized (SMART_PULSE_LOCK) {
            long prevObs = lastSmartPulseObservationElapsedMs;
            if (prevObs > 0L && nowElapsed >= prevObs
                    && (nowElapsed - prevObs) < SMART_PULSE_OBSERVATION_DEDUP_MS) {
                return false;
            }
            int prevStreak = smartPulseSilentDropStreak;
            int prevHealthy = smartPulseConsecutiveHealthyWakes;
            int[] next = transitionSmartPulseOnUnexpectedDrop(prevStreak, prevHealthy);
            smartPulseSilentDropStreak = next[0];
            smartPulseConsecutiveHealthyWakes = next[1];
            newStreak = next[0];
            changed = (next[0] != prevStreak || next[1] != prevHealthy);
            lastSmartPulseObservationElapsedMs = nowElapsed;
        }
        if (app != null) {
            persistSmartPulseIfChanged(app, nowElapsed);
        }
        if (changed) {
            Log.i(TAG, "SmartPulse learned unexpected bg drop (" + source + "), silentDropStreak=" + newStreak);
        }
        return changed;
    }

    private static void observeUnexpectedRestartIfNeeded(Context app, boolean startStickyNullIntent) {
        if (app == null) return;
        boolean pending;
        synchronized (SMART_PULSE_LOCK) {
            pending = startStickyNullIntent || pendingUnexpectedRestartObserved;
            pendingUnexpectedRestartObserved = false;
        }
        if (!pending) return;
        boolean keepAliveWanted = ColgramConfig.isAlwaysBackgroundEnabled()
                || hasConfiguredBotTokens(app)
                || ColgramColemailerEngine.isBackgroundBroadcastActive();
        boolean networkOnline = !ColgramProxyManager.isNetworkOffline();
        int obs = evaluateBackgroundHealthObservation(
                keepAliveWanted, true, networkOnline, false, SMART_PULSE_UNEXPECTED_BG_GAP_MS, false, false, true);
        if (obs == HEALTH_OBS_UNEXPECTED_DROP) {
            applySmartPulseUnexpectedDrop(app, safeElapsedRealtime(),
                    startStickyNullIntent ? "start_sticky_restart" : "oem_process_kill");
        }
    }

    private static void dispatchSmartPulseAsync(Context app, Runnable task) {
        if (task == null) return;
        ColgramForegroundService inst = activeInstance;
        Handler h = inst != null ? inst.handler : null;
        if (h != null) {
            try {
                h.post(task);
                return;
            } catch (Throwable ignored) {}
        }
        try {
            ColgramOptimizer.scheduleAfterStartup(task);
        } catch (Throwable ignored) {}
    }

    private static void handleObservedBackgroundHealth(Context app,
                                                       boolean fromPulseAlarm,
                                                       long bgGapMs,
                                                       boolean tgConnected,
                                                       boolean transportHealthy,
                                                       boolean networkOnline,
                                                       boolean appInited,
                                                       long nowElapsed,
                                                       String source) {
        if (app == null) return;
        try {
            ColgramConfig.init(app);
        } catch (Throwable ignored) {}
        ensureSmartPulseStateLoaded(app);
        boolean broadcastActive = ColgramColemailerEngine.isBackgroundBroadcastActive();
        boolean hasBots = hasConfiguredBotTokens(app);
        boolean alwaysBg = ColgramConfig.isAlwaysBackgroundEnabled();
        boolean keepAliveWanted = alwaysBg || hasBots || broadcastActive;
        int obs = evaluateBackgroundHealthObservation(
                keepAliveWanted, appInited, networkOnline, fromPulseAlarm, bgGapMs,
                tgConnected, transportHealthy, false);
        if (obs == HEALTH_OBS_IGNORE) {
            return;
        }
        if (obs == HEALTH_OBS_UNEXPECTED_DROP) {
            if (applySmartPulseUnexpectedDrop(app, nowElapsed, source)) {
                scheduleDozeKeepaliveInternal(app, false);
            }
            return;
        }
        // HEALTH_OBS_HEALTHY from screen-on / network-available / foreground return (deduped)
        boolean shouldReschedule = false;
        synchronized (SMART_PULSE_LOCK) {
            long prevObs = lastSmartPulseObservationElapsedMs;
            if (prevObs > 0L && nowElapsed >= prevObs
                    && (nowElapsed - prevObs) < SMART_PULSE_OBSERVATION_DEDUP_MS) {
                return;
            }
            int prevStreak = smartPulseSilentDropStreak;
            int prevHealthy = smartPulseConsecutiveHealthyWakes;
            int[] next = transitionSmartPulseOnHealthyWake(prevStreak, prevHealthy);
            smartPulseSilentDropStreak = next[0];
            smartPulseConsecutiveHealthyWakes = next[1];
            lastSmartPulseObservationElapsedMs = nowElapsed;
            shouldReschedule = (next[0] != prevStreak) || (prevStreak == 0 && next[1] <= SMART_PULSE_ZERO_WAKE_BACKOFF_MS.length);
        }
        persistSmartPulseIfChanged(app, nowElapsed);
        if (shouldReschedule) {
            scheduleDozeKeepaliveInternal(app, false);
        }
    }

    private static void ensureSmartPulseObserversRegistered(Context app) {
        if (app == null || smartPulseObserversRegistered.get()) return;
        final Context resolved = app.getApplicationContext() != null ? app.getApplicationContext() : app;
        if (!smartPulseObserversRegistered.compareAndSet(false, true)) return;
        // CryoPulse unified push bus: reuse its single SCREEN_ON/OFF receiver and default NetworkCallback.
        ColgramCryoPulse.ensureInitialized(resolved);
        ColgramCryoPulse.TierListener tl = (prev, next) -> {
            if (prev == null || next == null || prev.screenInteractive == next.screenInteractive) {
                return;
            }
            try {
                long now = safeElapsedRealtime();
                if (!next.screenInteractive) {
                    if (screenOffSinceMs == 0L || now < screenOffSinceMs) {
                        screenOffSinceMs = now;
                    }
                    markSmartPulseBackgroundEntered(now);
                } else {
                    final long bgGap = computeObservedBgGapMs(now);
                    screenOffSinceMs = 0L;
                    ColgramForegroundService inst = activeInstance;
                    if (inst != null && (ColgramUiBridge.isAppInForeground() || inst.shouldKeepBackgroundAlive())) {
                        Handler h = inst.handler;
                        if (h != null) h.post(inst::startHeartbeat);
                    }
                    if (bgGap >= SMART_PULSE_UNEXPECTED_BG_GAP_MS) {
                        final boolean tgConnected = isAnyAccountTelegramConnected();
                        final boolean transportHealthy = isTransportRxHealthy(now);
                        final boolean networkOnline = !ColgramProxyManager.isNetworkOffline();
                        final boolean appInited = ColgramProxyManager.isTelegramApplicationInited();
                        dispatchSmartPulseAsync(resolved, () -> handleObservedBackgroundHealth(
                                resolved, false, bgGap, tgConnected, transportHealthy,
                                networkOnline, appInited, now, "screen_on"));
                    }
                }
            } catch (Throwable ignored) {}
        };
        ColgramCryoPulse.NetworkListener nl = (online, unmetered) -> {
            try {
                long now = safeElapsedRealtime();
                if (!online) {
                    lastSmartPulseNetworkLostElapsedMs = now;
                    ColgramForegroundService inst = activeInstance;
                    if (inst != null && inst.shouldKeepBackgroundAlive()) {
                        Handler h = inst.handler;
                        if (h != null) h.post(inst::startHeartbeat);
                    }
                    return;
                }
                long lostAt = lastSmartPulseNetworkLostElapsedMs;
                lastSmartPulseNetworkLostElapsedMs = 0L;
                if (lostAt > 0L) {
                    // Returning from offline/airplane mode: never count offline socket loss as OEM kill.
                    if (!ColgramUiBridge.isAppInForeground() || screenOffSinceMs > 0L) {
                        smartPulseBgBaselineElapsedMs = now;
                    }
                    ColgramForegroundService inst = activeInstance;
                    if (inst != null && inst.shouldKeepBackgroundAlive()) {
                        Handler h = inst.handler;
                        if (h != null) h.post(inst::startHeartbeat);
                    }
                    return;
                }
                if (ColgramUiBridge.isAppInForeground()) {
                    return;
                }
                long bgGap = computeObservedBgGapMs(now);
                if (bgGap >= SMART_PULSE_UNEXPECTED_BG_GAP_MS) {
                    dispatchSmartPulseAsync(resolved, () -> handleObservedBackgroundHealth(
                            resolved,
                            false,
                            bgGap,
                            isAnyAccountTelegramConnected(),
                            isTransportRxHealthy(now),
                            true,
                            ColgramProxyManager.isTelegramApplicationInited(),
                            now,
                            "network_available"));
                }
            } catch (Throwable ignored) {}
        };
        cryoSmartPulseTierListener = tl;
        cryoSmartPulseNetworkListener = nl;
        ColgramCryoPulse.addTierListener(tl);
        ColgramCryoPulse.addNetworkListener(nl);
    }

    static long computeDozeKeepaliveIntervalMs(boolean hasBots) {
        return hasBots ? DOZE_KEEPALIVE_INTERVAL_MS : HUMAN_DOZE_KEEPALIVE_INTERVAL_MS;
    }

    static long computeDozeKeepaliveIntervalMs(boolean hasBots, boolean broadcastActive) {
        return computeDozeKeepaliveIntervalMs(hasBots || broadcastActive);
    }

    static long computeDozeKeepaliveIntervalMs(boolean hasBots, boolean broadcastActive,
                                               boolean powerThrottled, boolean ecoUltra) {
        if (hasBots || broadcastActive) return DOZE_KEEPALIVE_INTERVAL_MS;
        if (ecoUltra) return ECO_ULTRA_HUMAN_DOZE_KEEPALIVE_INTERVAL_MS;
        if (powerThrottled) return THROTTLED_HUMAN_DOZE_KEEPALIVE_INTERVAL_MS;
        return HUMAN_DOZE_KEEPALIVE_INTERVAL_MS;
    }

    static boolean shouldCancelDozeKeepalive(boolean alwaysBackgroundEnabled,
                                             boolean hasBots,
                                             boolean broadcastActive) {
        return !alwaysBackgroundEnabled && !hasBots && !broadcastActive;
    }

    static boolean shouldAttemptServiceRestartOnDozePulse(boolean running,
                                                          boolean batteryExempt,
                                                          boolean keepAliveNeeded) {
        return !running && batteryExempt && keepAliveNeeded;
    }

    static boolean shouldAllowWhileIdleDozeAlarm(boolean hasBots) {
        return hasBots;
    }

    static boolean shouldAllowWhileIdleDozeAlarm(boolean hasBots, boolean broadcastActive) {
        return shouldAllowWhileIdleDozeAlarm(hasBots || broadcastActive);
    }

    // colgram-cg50-alwaysbg-doze-alarm
    static boolean shouldAllowWhileIdleDozeAlarm(boolean hasBots, boolean broadcastActive,
                                                 boolean alwaysBackgroundEnabled) {
        return hasBots || broadcastActive || alwaysBackgroundEnabled;
    }

    static boolean shouldSkipDozeWakeForPower(boolean hasBots,
                                              boolean powerThrottled,
                                              boolean screenInteractive,
                                              long screenOffDurationMs) {
        if (hasBots) return false;
        if (powerThrottled) return true;
        return !screenInteractive && screenOffDurationMs >= SCREEN_OFF_DOZE_SKIP_MS;
    }

    static boolean shouldSkipDozeWakeForPower(boolean hasBots,
                                              boolean broadcastActive,
                                              boolean powerThrottled,
                                              boolean screenInteractive,
                                              long screenOffDurationMs) {
        return shouldSkipDozeWakeForPower(
                hasBots || broadcastActive, powerThrottled, screenInteractive, screenOffDurationMs);
    }

    /** Cancels any pending Doze keepalive alarm (internal receiver + legacy ColgramBootReceiver cleanup). */
    public static void cancelDozeKeepalive(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        synchronized (SMART_PULSE_LOCK) {
            lastSmartPulsePlan = null;
            lastSmartPulseScheduledElapsedMs = 0L;
            smartPulseExpectedBg = false;
        }
        persistSmartPulseIfChanged(app, safeElapsedRealtime());
        try {
            AlarmManager am = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            int flags = PendingIntent.FLAG_NO_CREATE;
            if (Build.VERSION.SDK_INT >= 23) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            Class<?>[] targets = new Class<?>[]{ColgramInternalReceiver.class, ColgramBootReceiver.class};
            for (Class<?> target : targets) {
                Intent intent = new Intent(app, target);
                intent.setAction(ACTION_DOZE_KEEPALIVE);
                PendingIntent pi = PendingIntent.getBroadcast(app, DOZE_KEEPALIVE_REQUEST_CODE, intent, flags);
                if (pi != null) {
                    am.cancel(pi);
                    pi.cancel();
                }
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Schedules CG61 Smart-Pulse adaptive demand-driven keepalive on non-exported ColgramInternalReceiver:
     * - Rule A (active broadcast / bots): ELAPSED_REALTIME_WAKEUP (15m broadcast / 25m bots)
     * - Rule B (healthy always-bg steady state): NON-WAKING ELAPSED_REALTIME via setWindow with {45m, 60m, 90m} backoff
     * - Rule C (learned OEM socket-kill self-healing): ELAPSED_REALTIME_WAKEUP with {20m, 30m, 45m} until 2 healthy wakes heal
     * - Rule E (Cool-Lock / thermal throttling): 1.5x stretch (cap 120m non-waking / 45m waking; broadcast untouched)
     */
    public static void scheduleDozeKeepalive(Context context) {
        scheduleDozeKeepaliveInternal(context, false);
    }

    private static void scheduleDozeKeepaliveInternal(Context context, boolean fromPulseAlarm) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        cachedAppContext = app;
        ensureSmartPulseStateLoaded(app);
        ensureSmartPulseObserversRegistered(app);
        boolean broadcastActive = ColgramColemailerEngine.isBackgroundBroadcastActive();
        boolean hasBots = hasConfiguredBotTokens(app);
        boolean alwaysBg = ColgramConfig.isAlwaysBackgroundEnabled();
        if (shouldCancelDozeKeepalive(alwaysBg, hasBots, broadcastActive)) {
            cancelDozeKeepalive(app);
            return;
        }
        observeUnexpectedRestartIfNeeded(app, false);
        long nowElapsed = safeElapsedRealtime();
        synchronized (SMART_PULSE_LOCK) {
            smartPulseExpectedBg = true;
        }
        boolean powerThrottled = ColgramPowerGuard.shouldThrottle(app);
        boolean ecoUltra = ColgramOptimizer.getEcoMode(app) == ColgramOptimizer.ECO_ULTRA;
        long legacyIntervalMs = computeDozeKeepaliveIntervalMs(hasBots, broadcastActive, powerThrottled, ecoUltra);
        boolean batteryExempt = ColgramPowerGuard.isBatteryExemptionGranted(app);
        boolean screenInteractive = ColgramPowerGuard.isScreenInteractive(app);
        boolean coolLockOrThermal;
        if (broadcastActive) {
            coolLockOrThermal = false;
        } else if (hasBots) {
            coolLockOrThermal = ColgramPowerGuard.isThermalThrottled(app);
        } else {
            coolLockOrThermal = ColgramPowerGuard.isCoolLockActive(app)
                    || ColgramPowerGuard.isThermalThrottled(app)
                    || ColgramPowerGuard.isPowerSaveMode(app)
                    || ecoUltra;
        }
        long recentRxAgeMs = measureRecentRxAgeMs(nowElapsed);
        int streak;
        int healthy;
        synchronized (SMART_PULSE_LOCK) {
            streak = smartPulseSilentDropStreak;
            healthy = smartPulseConsecutiveHealthyWakes;
        }
        SmartPulsePlan plan = computeSmartPulsePlan(
                alwaysBg,
                hasBots,
                broadcastActive,
                batteryExempt,
                recentRxAgeMs,
                streak,
                healthy,
                coolLockOrThermal,
                screenInteractive,
                isServiceRunning());
        long intervalMs = plan.intervalMs > 0L ? plan.intervalMs : legacyIntervalMs;
        SmartPulsePlan prevPlan = lastSmartPulsePlan;
        long prevSchedAt = lastSmartPulseScheduledElapsedMs;
        if (!fromPulseAlarm && prevPlan != null
                && prevPlan.mode.equals(plan.mode)
                && prevPlan.intervalMs == intervalMs
                && prevPlan.wakeup == plan.wakeup
                && prevSchedAt > 0L && nowElapsed >= prevSchedAt
                && (nowElapsed - prevSchedAt) < SMART_PULSE_SAME_PLAN_RESCHEDULE_DEDUP_MS) {
            persistSmartPulseIfChanged(app, nowElapsed);
            return;
        }
        try {
            AlarmManager am = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent intent = new Intent(app, ColgramInternalReceiver.class);
            intent.setAction(ACTION_DOZE_KEEPALIVE);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getBroadcast(app, DOZE_KEEPALIVE_REQUEST_CODE, intent, flags);
            long triggerAt = nowElapsed + intervalMs;
            if (plan.wakeup) {
                if (Build.VERSION.SDK_INT >= 23 && plan.allowWhileIdle) {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
                } else {
                    am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
                }
            } else {
                // Rule B: NON-WAKING ELAPSED_REALTIME coalesces naturally with OS maintenance windows / screen-on.
                if (Build.VERSION.SDK_INT >= 19 && plan.windowMs > 0L) {
                    am.setWindow(AlarmManager.ELAPSED_REALTIME, triggerAt, plan.windowMs, pi);
                } else {
                    am.set(AlarmManager.ELAPSED_REALTIME, triggerAt, pi);
                }
            }
            boolean modeOrIntervalChanged = prevPlan == null
                    || !prevPlan.mode.equals(plan.mode)
                    || prevPlan.intervalMs != plan.intervalMs
                    || prevPlan.wakeup != plan.wakeup;
            synchronized (SMART_PULSE_LOCK) {
                lastSmartPulsePlan = plan;
                lastSmartPulseScheduledElapsedMs = nowElapsed;
                if (!plan.wakeup) {
                    boolean gapReached = lastZeroWakeCreditElapsedMs == 0L
                            || nowElapsed < lastZeroWakeCreditElapsedMs
                            || (nowElapsed - lastZeroWakeCreditElapsedMs) >= SMART_PULSE_AVOIDED_CREDIT_MIN_GAP_MS;
                    if (fromPulseAlarm || prevPlan == null || prevPlan.wakeup || gapReached) {
                        smartPulseAvoidedWakeups.incrementAndGet();
                        lastZeroWakeCreditElapsedMs = nowElapsed;
                    }
                }
            }
            persistSmartPulseIfChanged(app, nowElapsed);
            if (modeOrIntervalChanged) {
                Log.i(TAG, "SmartPulse scheduled: " + getSmartPulseSummary() + " reason=" + plan.reason);
            }
        } catch (Throwable t) {
            Log.w(TAG, "scheduleDozeKeepalive failed: " + t.getMessage());
        }
    }

    /**
     * Executed on the 3-minute Doze keepalive tick: acquires a brief 4s PARTIAL_WAKE_LOCK only for
     * the pulse, confirms fixed loopback 127.0.0.1:9876 is bound, ensures push connections stay ON,
     * and wakes tgnet via resumeNetworkMaybe() so messages & Anti-Delete save even with screen OFF.
     */
    private static void finishDozeKeepalivePulse(
            PowerManager.WakeLock wakeLock,
            android.content.BroadcastReceiver.PendingResult pendingResult) {
        dozePulseInFlight.set(false);
        if (wakeLock != null) {
            try {
                if (wakeLock.isHeld()) wakeLock.release();
            } catch (Throwable ignored) {}
        }
        if (pendingResult != null) {
            try {
                pendingResult.finish();
            } catch (Throwable ignored) {}
        }
    }

    // colgram-cg50-multi-account-connected-check
    static boolean isAnyAccountTelegramConnected() {
        return isAnyAccountTelegramConnected(safeElapsedRealtime(), false);
    }

    /** True ONLY when at least one activated account is strictly in {@code ConnectionStateConnected (3)} (never Updating). */
    private static boolean isAnyAccountStrictlyConnected() {
        try {
            ensureReflectionHandles();
            if (!cachedUcGetInstanceMethodAvailable() || cachedCmGetConnectionState == null) {
                return ColgramProxyManager.isTelegramConnected();
            }
            for (int a = 0; a < 5; a++) {
                Object uc = cachedUcGetInstance.invoke(null, a);
                if (uc == null) continue;
                Boolean active = (Boolean) cachedUcIsActivated.invoke(uc);
                if (active == null || !active) continue;
                Object cm = ColgramProxyManager.peekConnectionsManagerInstance(a);
                if (cm == null) continue;
                Object st = cachedCmGetConnectionState.invoke(cm);
                if (st instanceof Integer && (Integer) st == cachedConnectionStateConnected) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            return ColgramProxyManager.isTelegramConnected();
        }
        return false;
    }

    /**
     * CG63: Exclude {@code ConnectionStateUpdating (5)} when transport RX is stale so Smart-Pulse
     * never classifies a wedged "Обновление..." client as healthy.
     */
    private static boolean isAnyAccountTelegramConnected(long nowElapsed, boolean allowUpdatingWithoutRxCheck) {
        boolean updatingRxFresh = allowUpdatingWithoutRxCheck;
        boolean updatingRxChecked = allowUpdatingWithoutRxCheck;
        try {
            ensureReflectionHandles();
            if (!cachedUcGetInstanceMethodAvailable() || cachedCmGetConnectionState == null) {
                return ColgramProxyManager.isTelegramConnected();
            }
            boolean sawUpdating = false;
            for (int a = 0; a < 5; a++) {
                Object uc = cachedUcGetInstance.invoke(null, a);
                if (uc == null) continue;
                Boolean active = (Boolean) cachedUcIsActivated.invoke(uc);
                if (active == null || !active) continue;
                Object cm = ColgramProxyManager.peekConnectionsManagerInstance(a);
                if (cm == null) continue;
                Object st = cachedCmGetConnectionState.invoke(cm);
                if (st instanceof Integer) {
                    int state = (Integer) st;
                    if (state == cachedConnectionStateConnected) {
                        return true;
                    }
                    if (state == 5 /* ConnectionStateUpdating */) {
                        sawUpdating = true;
                    }
                }
            }
            if (sawUpdating) {
                if (!updatingRxChecked) {
                    long rxAge = measureFlowOnlyRxAgeMs(nowElapsed);
                    updatingRxFresh = rxAge >= 0L && rxAge <= UPDATING_HEALTHY_RX_AGE_MS;
                }
                return updatingRxFresh;
            }
        } catch (Throwable ignored) {
            return ColgramProxyManager.isTelegramConnected();
        }
        return false;
    }

    public static void handleDozeKeepalivePulse(Context context) {
        if (context == null) return;
        final Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        cachedAppContext = app;
        ColgramConfig.init(app);
        try { ColgramNotificationPrefs.init(app); } catch (Throwable ignored) {}
        ensureSmartPulseStateLoaded(app);
        ensureSmartPulseObserversRegistered(app);
        final boolean broadcastActive = ColgramColemailerEngine.isBackgroundBroadcastActive();
        final boolean hasBots = hasConfiguredBotTokens(app);
        final boolean alwaysBg = ColgramConfig.isAlwaysBackgroundEnabled();
        if (shouldCancelDozeKeepalive(alwaysBg, hasBots, broadcastActive)) {
            cancelDozeKeepalive(app);
            return;
        }
        final boolean urgentBg = hasBots || broadcastActive;
        final boolean screenOn = ColgramPowerGuard.isScreenInteractive(app);
        final long nowElapsed = safeElapsedRealtime();
        if (!screenOn) {
            if (screenOffSinceMs == 0L || nowElapsed < screenOffSinceMs) {
                screenOffSinceMs = nowElapsed;
            }
        } else {
            screenOffSinceMs = 0L;
        }
        final long screenOffDur = (!screenOn && screenOffSinceMs > 0L && nowElapsed >= screenOffSinceMs)
                ? (nowElapsed - screenOffSinceMs) : 0L;
        observeUnexpectedRestartIfNeeded(app, false);
        // Rule D (Zero-Waste Wake Handler): if socket is already alive & RX fresh, record healthy wake,
        // reschedule next Smart-Pulse, and return in <1ms without calling onWakePulse() or FGS/probe churn.
        final boolean inForeground = ColgramUiBridge.isAppInForeground();
        final boolean tgConnectedFast = isAnyAccountTelegramConnected();
        final boolean transportHealthyFast = isTransportRxHealthy(nowElapsed);
        final boolean socketHealthy = tgConnectedFast && transportHealthyFast;
        if (!socketHealthy) {
            ColgramForegroundService inst = activeInstance;
            if (inst != null && inst.shouldKeepBackgroundAlive()) {
                Handler h = inst.handler;
                if (h != null) h.post(inst::startHeartbeat);
            }
        }
        final long bgGapMs = computeObservedBgGapMs(nowElapsed);
        final boolean networkOnline = !ColgramProxyManager.isNetworkOffline();
        final boolean appInited = ColgramProxyManager.isTelegramApplicationInited();
        final int healthObs = evaluateBackgroundHealthObservation(
                alwaysBg || hasBots || broadcastActive,
                appInited,
                networkOnline,
                true,
                bgGapMs,
                tgConnectedFast,
                transportHealthyFast,
                false);
        if (socketHealthy && shouldSkipHealthyDozePulse(broadcastActive, hasBots, serviceRunning, true)) {
            boolean allowHeal = healthObs == HEALTH_OBS_HEALTHY
                    && (!inForeground || bgGapMs >= SMART_PULSE_UNEXPECTED_BG_GAP_MS || smartPulseSilentDropStreak == 0);
            applySmartPulseHealthyObservation(app, nowElapsed, true, allowHeal);
            scheduleDozeKeepaliveInternal(app, true);
            return;
        }
        if (healthObs == HEALTH_OBS_HEALTHY) {
            boolean allowHeal = !inForeground || bgGapMs >= SMART_PULSE_UNEXPECTED_BG_GAP_MS || smartPulseSilentDropStreak == 0;
            applySmartPulseHealthyObservation(app, nowElapsed, false, allowHeal);
        } else if (healthObs == HEALTH_OBS_UNEXPECTED_DROP && !inForeground) {
            applySmartPulseUnexpectedDrop(app, nowElapsed, "doze_pulse_dead");
        }
        final boolean powerThrottled = ColgramPowerGuard.shouldThrottle(app)
                || ColgramOptimizer.getEcoMode(app) == ColgramOptimizer.ECO_ULTRA;
        scheduleDozeKeepaliveInternal(app, true);
        if (shouldAttemptServiceRestartOnDozePulse(
                serviceRunning,
                ColgramPowerGuard.isBatteryExemptionGranted(app),
                alwaysBg || hasBots || broadcastActive)) {
            start(app);
        }
        if (smartPulseSilentDropStreak > 0 && !socketHealthy && networkOnline) {
            // Proven OEM socket kill with dead socket: do not let Doze deviceIdle block self-healing,
            // while still honoring hard Power Saver / thermal emergency when not urgent.
            if (!urgentBg && (ColgramPowerGuard.isPowerSaveMode(app) || ColgramPowerGuard.isThermalThrottled(app))) {
                return;
            }
        } else if (shouldSkipDozeWakeForPower(hasBots, broadcastActive, powerThrottled, screenOn, screenOffDur)) {
            // Avoid a permanent skip latch across an entire night: reset the 30m screen-off window
            // after one skipped cycle so subsequent backoff pulses can run a gentle check.
            if (!screenOn && !powerThrottled && screenOffDur >= SCREEN_OFF_DOZE_SKIP_MS) {
                screenOffSinceMs = nowElapsed;
            }
            return;
        }
        // colgram-cg51-netpulse-v2-doze-pulse
        if (ColgramDpiBypass.isNetPulseV2Active()) {
            if (!dozePulseInFlight.compareAndSet(false, true)) return;
            final android.content.BroadcastReceiver.PendingResult claimedPendingV2 = PENDING_DOZE_RESULT.get();
            PENDING_DOZE_RESULT.remove();
            if (!isServiceRunning() && !tgConnectedFast) {
                PowerManager.WakeLock v2WakeLock = null;
                try {
                    PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
                    if (pm != null) {
                        v2WakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "colgram:doze_keepalive_v2");
                        v2WakeLock.setReferenceCounted(false);
                        v2WakeLock.acquire(10_000L);
                    }
                } catch (Throwable ignored) {}
                final PowerManager.WakeLock finalV2WakeLock = v2WakeLock;
                Thread v2Worker = new Thread(() -> {
                    long startElapsed = safeElapsedRealtime();
                    try {
                        if (!ColgramProxyManager.isTelegramApplicationInited()) {
                            ensureTelegramApplicationInitedOnMainThread(app, 2_000L);
                        }
                        if (!ColgramDpiBypass.hasRecentMainDcRxWithin(12_000L)) {
                            org.colgram.core.net.MasqueH2Engine.reapWedgedInteractiveFlows(12_000L);
                        }
                        org.colgram.core.net.MasqueH2Engine.onWakePulse();
                        kickActiveHumanAccounts(true, true);
                        if (broadcastActive) {
                            kickBroadcastSchedulerIfActive();
                        }
                        long deadline = startElapsed + 7_000L;
                        while (!isAnyAccountTelegramConnected() && safeElapsedRealtime() < deadline) {
                            try {
                                Thread.sleep(250L);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                    } catch (Throwable err) {
                        Log.w(TAG, "doze keepalive V2 async pulse failed: " + err.getMessage());
                    } finally {
                        finishDozeKeepalivePulse(finalV2WakeLock, claimedPendingV2);
                    }
                }, "colgram-doze-pulse-v2");
                v2Worker.setDaemon(true);
                v2Worker.setPriority(Thread.MIN_PRIORITY + 1);
                try {
                    v2Worker.start();
                    return;
                } catch (Throwable startErr) {
                    finishDozeKeepalivePulse(finalV2WakeLock, claimedPendingV2);
                    return;
                }
            }
            try {
                if (!tgConnectedFast && !ColgramDpiBypass.hasRecentMainDcRxWithin(12_000L)) {
                    org.colgram.core.net.MasqueH2Engine.reapWedgedInteractiveFlows(12_000L);
                }
                org.colgram.core.net.MasqueH2Engine.onWakePulse();
                if (!tgConnectedFast) {
                    kickActiveHumanAccounts(true, false);
                }
                if (broadcastActive) {
                    kickBroadcastSchedulerIfActive();
                }
            } catch (Throwable err) {
                Log.w(TAG, "doze keepalive V2 pulse failed: " + err.getMessage());
            } finally {
                finishDozeKeepalivePulse(null, claimedPendingV2);
            }
            return;
        }
        if (!dozePulseInFlight.compareAndSet(false, true)) return;
        final android.content.BroadcastReceiver.PendingResult claimedPending = PENDING_DOZE_RESULT.get();
        PENDING_DOZE_RESULT.remove();
        Thread t = new Thread(() -> {
            boolean scheduledAsyncRelease = false;
            PowerManager.WakeLock wakeLock = null;
            try {
                // colgram-cg50-doze-offload-reap
                boolean[] preReapedMain = new boolean[1];
                int preReapedStalled = ColgramDpiBypass.reapStalledTcpSessions(preReapedMain);
                boolean tgConnectedNow = isAnyAccountTelegramConnected();
                boolean dpiBoundNow = ColgramDpiBypass.isBound();
                if (!urgentBg && preReapedStalled == 0 && tgConnectedNow && dpiBoundNow) {
                    return;
                }
                boolean recentMainDcOrPushRx = ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(PUSH_RX_FRESHNESS_WAKE_MS);
                final boolean pushRxStale = !recentMainDcOrPushRx;
                final boolean needsSocketRecovery = preReapedStalled > 0 || !tgConnectedNow || !dpiBoundNow;
                if (needsSocketRecovery && (broadcastActive || !ColgramPowerGuard.shouldThrottle(app))) {
                    try {
                        PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
                        if (pm != null) {
                            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "colgram:doze_keepalive");
                            wakeLock.setReferenceCounted(false);
                            wakeLock.acquire(DOZE_WAKELOCK_EFFECTIVE_MS);
                        }
                    } catch (Throwable ignored) {}
                }
                final PowerManager.WakeLock finalWakeLock = wakeLock;
                boolean disconnected = !tgConnectedNow;
                int reaped = preReapedStalled;
                if (disconnected) {
                    // colgram-cg50-safe-doze-reap-30s
                    reaped += ColgramDpiBypass.reapStaleSessions(30_000L, 0L);
                }
                if (!ColgramDpiBypass.wasExplicitlyStopped() && !ColgramDpiBypass.isBound()) {
                    ColgramDpiBypass.restartIfDeadAndWait(2000L);
                }
                boolean reconnecting = disconnected || reaped > 0;
                if (urgentBg || reconnecting) {
                    ColgramDpiBypass.checkIdleMainDcKeepaliveIfNeeded();
                    kickActiveHumanAccounts(pushRxStale && !hasBots, false);
                }
                if (broadcastActive) {
                    kickBroadcastSchedulerIfActive();
                }
                if (finalWakeLock != null) {
                    final long maxHoldMs = reconnecting ? DOZE_WAKELOCK_MS : DOZE_PULSE_HOLD_MS;
                    if (reconnecting) {
                        if (!isAnyAccountTelegramConnected()) {
                            java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                            ACTIVE_DOZE_RECONNECT_LATCH.set(latch);
                            try {
                                if (!isAnyAccountTelegramConnected()) {
                                    latch.await(maxHoldMs, java.util.concurrent.TimeUnit.MILLISECONDS);
                                }
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                            } finally {
                                ACTIVE_DOZE_RECONNECT_LATCH.compareAndSet(latch, null);
                            }
                        }
                    } else {
                        try {
                            Looper mainLooper = Looper.getMainLooper();
                            if (mainLooper != null) {
                                new Handler(mainLooper).postDelayed(
                                        () -> finishDozeKeepalivePulse(finalWakeLock, claimedPending), DOZE_PULSE_HOLD_MS);
                                scheduledAsyncRelease = true;
                            }
                        } catch (Throwable ignored) {}
                        if (!scheduledAsyncRelease) {
                            ColgramCryoPulse.scheduleHousekeeping(
                                    () -> finishDozeKeepalivePulse(finalWakeLock, claimedPending), DOZE_PULSE_HOLD_MS);
                            scheduledAsyncRelease = true;
                        }
                    }
                }
            } catch (Throwable err) {
                Log.w(TAG, "doze keepalive tick failed: " + err.getMessage());
            } finally {
                if (!scheduledAsyncRelease) {
                    finishDozeKeepalivePulse(wakeLock, claimedPending);
                }
            }
        }, "colgram-doze-pulse");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY + 1);
        try {
            t.start();
        } catch (Throwable startErr) {
            finishDozeKeepalivePulse(null, claimedPending);
        }
    }

    public static void handleDozeKeepalivePulse(
            Context context,
            android.content.BroadcastReceiver.PendingResult pendingResult) {
        if (pendingResult == null) {
            handleDozeKeepalivePulse(context);
            return;
        }
        PENDING_DOZE_RESULT.set(pendingResult);
        try {
            handleDozeKeepalivePulse(context);
        } finally {
            android.content.BroadcastReceiver.PendingResult leftover = PENDING_DOZE_RESULT.get();
            PENDING_DOZE_RESULT.remove();
            if (leftover != null) {
                try {
                    leftover.finish();
                } catch (Throwable ignored) {}
            }
        }
    }

    private static boolean cachedUcGetInstanceMethodAvailable() {
        return cachedUcGetInstance != null && cachedUcIsActivated != null;
    }

    /** Resumes lightweight foreground heartbeat and triggers instant <1s reconnect on UI return. */
    public static void onAppForegrounded() {
        ColgramCryoPulse.setAppForeground(true);
        final long nowElapsed = safeElapsedRealtime();
        final long bgGap = computeObservedBgGapMs(nowElapsed);
        clearSmartPulseBackgroundEntered();
        screenOffSinceMs = 0L;
        final Context appForObs = cachedAppContext;
        if (appForObs != null && ColgramWarpTunnel.isPendingForegroundWarpRestore()) {
            ColgramWarpTunnel.onForegroundOrWake(appForObs);
        }
        if (bgGap >= SMART_PULSE_UNEXPECTED_BG_GAP_MS && appForObs != null) {
            final boolean tgConnected = isAnyAccountTelegramConnected();
            final boolean transportHealthy = isTransportRxHealthy(nowElapsed);
            final boolean networkOnline = !ColgramProxyManager.isNetworkOffline();
            final boolean appInited = ColgramProxyManager.isTelegramApplicationInited();
            dispatchSmartPulseAsync(appForObs, () -> handleObservedBackgroundHealth(
                    appForObs, false, bgGap, tgConnected, transportHealthy,
                    networkOnline, appInited, nowElapsed, "foreground_return"));
        }
        ColgramForegroundService inst = activeInstance;
        Context app = cachedAppContext;
        if (app == null && inst != null) {
            app = inst.getApplicationContext() != null ? inst.getApplicationContext() : inst;
        }
        if (app != null) {
            try {
                if (ColgramConfig.isAlwaysBackgroundEnabled()
                        || hasConfiguredBotTokens(app)
                        || ColgramColemailerEngine.isBackgroundBroadcastActive()) {
                    scheduleDozeKeepalive(app);
                }
            } catch (Throwable ignored) {}
        }
        if (inst == null) return;
        Handler h = inst.handler;
        if (h == null) return;
        h.post(() -> {
            if (ColgramUiBridge.isAppInForeground()) {
                inst.screenOffSinceMs = 0L;
                ColgramTelegramWsBridge.onForegroundResume();
                inst.ensurePollers();
                inst.startHeartbeat();
                if (!ColgramProxyManager.isTelegramConnected()) {
                    ColgramOptimizer.scheduleAfterStartup(inst::kickHumanConnectionsNow);
                }
            }
        });
    }

    private void kickHumanConnectionsNow() {
        try {
            if (!ColgramDpiBypass.wasExplicitlyStopped() && !ColgramDpiBypass.isBound()) {
                ColgramDpiBypass.startImmediately();
            }
            kickActiveHumanAccounts(true, false);
        } catch (Throwable ignored) {}
    }

    // ---------------------------------------------------------------------------------------
    // Static control surface
    // ---------------------------------------------------------------------------------------

    private static void scheduleProxyRefreshIfNotPending(Context context) {
        if (context == null || Build.VERSION.SDK_INT < 21) return;
        try {
            long delayMs = RECOVERY_JOB_DELAY_MS;
            long cooldownRem = fgsCooldownUntilMs - safeElapsedRealtime();
            if (cooldownRem > delayMs && !ColgramUiBridge.isAppInForeground()) {
                delayMs = cooldownRem;
            }
            ColgramBootJobService.scheduleRecoveryJob(context, delayMs);
        } catch (Throwable ignored) {}
    }

    /**
     * Starts the foreground service directly from a boot/unlock/update BroadcastReceiver.
     * Android 12-16 (targetSdk 36) officially exempts BOOT_COMPLETED, MY_PACKAGE_REPLACED, and
     * USER_UNLOCKED for foregroundServiceType="specialUse", so this bypasses the battery-exemption
     * early return and returns false on failure so ColgramBootJobService can take over.
     */
    public static boolean startFromBootReceiver(Context context, String bootAction) {
        if (context == null) {
            return false;
        }
        if (serviceRunning) {
            return true;
        }
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        cachedAppContext = app;
        try {
            ColgramConfig.init(app);
        } catch (Throwable ignored) {}
        boolean alwaysBg = ColgramConfig.isAlwaysBackgroundEnabled();
        boolean hasBots = hasConfiguredBotTokens(app);
        boolean broadcastActive = broadcastNotificationActive || ColgramColemailerEngine.isBackgroundBroadcastActive();
        boolean pinnedOptIn = ColgramConfig.isPinnedBackgroundNotificationEnabled();
        if (!shouldRunPinnedForegroundService(alwaysBg, hasBots, broadcastActive, pinnedOptIn)) {
            return false;
        }
        long now = safeElapsedRealtime();
        if (!tryClaimStartSlot(now, true)) {
            return serviceRunning;
        }
        try {
            Intent i = new Intent(app, ColgramForegroundService.class);
            if (bootAction != null && !bootAction.isEmpty()) {
                i.putExtra(EXTRA_BOOT_ORIGIN, bootAction);
            }
            if (Build.VERSION.SDK_INT >= 26) {
                app.startForegroundService(i);
            } else {
                app.startService(i);
            }
            fgsCooldownUntilMs = 0L;
            Log.i(TAG, "boot receiver start requested (origin=" + bootAction + ")");
            return true;
        } catch (Throwable t) {
            startInFlightUntilMs.set(0L);
            fgsCooldownUntilMs = now + 60_000L;
            Log.w(TAG, "startFromBootReceiver failed (origin=" + bootAction + "); JobScheduler backup will take over: " + t);
            return false;
        }
    }

    /** Start (or re-assert) the service. Safe to call from any thread and any component. */
    public static void start(Context context) {
        if (context == null || serviceRunning) {
            return;
        }
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        cachedAppContext = app;
        try {
            ColgramConfig.init(app);
        } catch (Throwable ignored) {}
        boolean alwaysBg = ColgramConfig.isAlwaysBackgroundEnabled();
        boolean hasBots = hasConfiguredBotTokens(app);
        boolean hasBroadcast = broadcastNotificationActive || ColgramColemailerEngine.isBackgroundBroadcastActive();
        boolean optIn = ColgramConfig.isPinnedBackgroundNotificationEnabled();
        if (!kolitiNotificationActive && !shouldRunPinnedForegroundService(alwaysBg, hasBots, hasBroadcast, optIn)) {
            return;
        }
        long now = safeElapsedRealtime();
        boolean inForeground = ColgramUiBridge.isAppInForeground();
        if (!tryClaimStartSlot(now, inForeground)) {
            return;
        }
        try {
            Intent i = new Intent(app, ColgramForegroundService.class);
            if (Build.VERSION.SDK_INT >= 31
                    && !inForeground
                    && !ColgramPowerGuard.isBatteryExemptionGranted(app)) {
                // On Android 12+ (targetSdk 36), calling startForegroundService() from the background
                // without battery-optimization exemption throws ForegroundServiceStartNotAllowedException.
                // Defer cleanly via a dedicated recovery job rather than crashing.
                startInFlightUntilMs.set(0L);
                scheduleProxyRefreshIfNotPending(app);
                return;
            }
            if (Build.VERSION.SDK_INT >= 26) {
                app.startForegroundService(i);
            } else {
                app.startService(i);
            }
            if (inForeground) {
                fgsCooldownUntilMs = 0L;
            }
            Log.i(TAG, "start requested");
        } catch (Throwable t) {
            startInFlightUntilMs.set(0L);
            fgsCooldownUntilMs = now + 60_000L;
            Log.w(TAG, "could not start foreground service directly; deferring via JobScheduler: " + t);
            scheduleProxyRefreshIfNotPending(app);
        }
    }

    /** Ask the OS to stop exempting us from battery optimisation, so the service survives Doze. */
    public static void requestBatteryExemption(Context context) {
        if (context == null || Build.VERSION.SDK_INT < 23) {
            return;
        }
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            if (pm == null) {
                return;
            }
            String pkg = context.getPackageName();
            if (pm.isIgnoringBatteryOptimizations(pkg)) {
                Log.i(TAG, "already exempt from battery optimisation");
                return;
            }
            Intent i = new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(android.net.Uri.parse("package:" + pkg));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(i);
        } catch (Throwable t) {
            // Some OEM builds refuse this intent. Not fatal - the service simply may be subject
            // to Doze, which delays the heartbeat rather than stopping it.
            Log.w(TAG, "battery exemption request failed: " + t.getMessage());
        }
    }
}
