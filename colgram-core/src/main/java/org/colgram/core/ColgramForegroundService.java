package org.colgram.core;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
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
    private static final int DOZE_KEEPALIVE_REQUEST_CODE = 771009;
    private static final int PAUSE_BROADCAST_REQUEST_CODE = 771011;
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

    /** Lightweight passive 30-second bypass/poller check interval. */
    private static final long HEARTBEAT_MS = 30_000L;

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
        try {
            ColgramConfig.init(app);
        } catch (Throwable ignored) {}
        final boolean pauseAction = intent != null && ACTION_PAUSE_BROADCAST.equals(intent.getAction());
        if (!pauseAction && !shouldPinNotificationNow(app)) {
            stopAndRemoveForeground(startId);
            return START_NOT_STICKY;
        }
        Handler h = ensureWorkerThread();
        h.post(() -> {
            try {
                ColgramConfig.init(app);
                ColgramNotificationPrefs.init(app);
            } catch (Throwable ignored) {}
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
            ensurePollers();
            boolean keepAlive = ColgramUiBridge.isAppInForeground() || shouldKeepBackgroundAlive();
            if (keepAlive) {
                startHeartbeat();
            } else {
                stopHeartbeat();
            }
            if (ColgramConfig.isAlwaysBackgroundEnabled()
                    || hasAnyBotTokens()
                    || ColgramColemailerEngine.isBackgroundBroadcastActive()) {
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
        boolean hasBots = hasConfiguredBotTokens(app);
        boolean hasBroadcast = broadcastNotificationActive || ColgramColemailerEngine.isBackgroundBroadcastActive();
        boolean optIn = ColgramConfig.isPinnedBackgroundNotificationEnabled();
        if (!shouldRunPinnedForegroundService(hasBots, hasBroadcast, optIn)) {
            ColgramForegroundService inst = activeInstance;
            if (inst != null) {
                inst.stopAndRemoveForeground(-1);
            } else {
                serviceRunning = false;
            }
            return;
        }
        if (!serviceRunning && (hasBots || hasBroadcast || (optIn && ColgramConfig.isAlwaysBackgroundEnabled()))) {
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
                Object cm = ColgramProxyManager.peekConnectionsManagerInstance(a);
                boolean alreadyConnected = false;
                if (cm != null && cachedCmGetConnectionState != null) {
                    try {
                        Object st = cachedCmGetConnectionState.invoke(cm);
                        if (st instanceof Integer) {
                            alreadyConnected = shouldSkipRedundantAccountKick(
                                    (Integer) st, cachedConnectionStateConnected, recentPushRx);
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

    private boolean shouldPinNotificationNow(Context ctx) {
        boolean hasBots = hasConfiguredBotTokens(ctx);
        boolean hasBroadcast = broadcastNotificationActive || ColgramColemailerEngine.isBackgroundBroadcastActive();
        return shouldRunPinnedForegroundService(
                hasBots, hasBroadcast, ColgramConfig.isPinnedBackgroundNotificationEnabled());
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
        long minIntervalMs = screenOn ? ALWAYS_BG_KEEPALIVE_PULSE_MS : DOZE_KEEPALIVE_INTERVAL_MS;
        if (!screenOn && !broadcastActive && !hasAnyBotTokens() && throttleBg) {
            minIntervalMs = DOZE_KEEPALIVE_INTERVAL_MS * 2L;
        }
        if ((alwaysBg && !throttleBg) || broadcastActive) {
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
        if (alwaysBackgroundEnabled) return ALWAYS_BG_KEEPALIVE_PULSE_MS;
        return screenInteractive ? BG_SCREEN_ON_HEARTBEAT_MS : SCREEN_OFF_HEARTBEAT_MS;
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
                    final boolean recentPushRx = ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(PUSH_RX_FRESHNESS_WAKE_MS);
                    if (broadcastActive
                            || !shouldSkipIdleBackgroundHeartbeatWork(
                                    fg, hasAnyBotTokens(),
                                    ColgramProxyManager.isTelegramConnected(),
                                    ColgramDpiBypass.isBound(),
                                    recentPushRx)) {
                        ensurePollers();
                    }
                    if (!fg && alwaysBg) {
                        boolean tgConnected = ColgramProxyManager.isTelegramConnected();
                        boolean dpiBound = ColgramDpiBypass.isBound();
                        if (!tgConnected || !dpiBound || !recentPushRx) {
                            ColgramDpiBypass.checkIdleMainDcKeepaliveIfNeeded();
                            ensureHumanAccountBackgroundSync();
                        }
                    }
                    synchronized (heartbeatLock) {
                        Handler curHandler = handler;
                        if (curHandler != null && heartbeat == this) {
                            boolean warmOrHotThermal = ColgramPowerGuard.isWarmOrHotThermal(ColgramForegroundService.this);
                            boolean throttleBgWork = ColgramOptimizer.shouldThrottleBackgroundWork(ColgramForegroundService.this);
                            long baseMs = computeBackgroundHeartbeatMs(
                                    fg,
                                    ColgramPowerGuard.isScreenInteractive(ColgramForegroundService.this),
                                    alwaysBg);
                            long delay = computeAdaptiveHeartbeatDelayMs(
                                    baseMs,
                                    ColgramPowerGuard.intervalFactor(ColgramForegroundService.this),
                                    fg,
                                    broadcastActive,
                                    warmOrHotThermal,
                                    throttleBgWork);
                            if (!fg && alwaysBg && !warmOrHotThermal && !throttleBgWork
                                    && (!ColgramProxyManager.isTelegramConnected() || !ColgramDpiBypass.isBound())) {
                                delay = Math.min(delay, ALWAYS_BG_KEEPALIVE_PULSE_MS);
                            }
                            curHandler.postDelayed(this, delay);
                        }
                    }
                }
            };
            heartbeat = task;
            h.postDelayed(task, HEARTBEAT_MS);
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
        ColgramForegroundService inst = activeInstance;
        if (inst == null) return;
        Handler h = inst.handler;
        if (h == null) return;
        h.post(() -> {
            if (ColgramUiBridge.isAppInForeground()) return;
            ColgramTelegramWsBridge.onBackgroundPause();
            if (inst.shouldKeepBackgroundAlive()) {
                inst.startHeartbeat();
                if (ColgramConfig.isAlwaysBackgroundEnabled()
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
        try {
            android.app.AlarmManager am = (android.app.AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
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
     * Schedules background keepalive alarm on non-exported ColgramInternalReceiver: bot/broadcast
     * accounts use 15m setAndAllowWhileIdle; non-bot accounts use >=60m non-Doze-breaking alarm,
     * stretching to 2h/4h backoff under transient throttling or ECO_ULTRA instead of cancelling.
     */
    public static void scheduleDozeKeepalive(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        cachedAppContext = app;
        boolean broadcastActive = ColgramColemailerEngine.isBackgroundBroadcastActive();
        boolean hasBots = hasConfiguredBotTokens(app);
        boolean alwaysBg = ColgramConfig.isAlwaysBackgroundEnabled();
        if (shouldCancelDozeKeepalive(alwaysBg, hasBots, broadcastActive)) {
            cancelDozeKeepalive(app);
            return;
        }
        boolean powerThrottled = ColgramPowerGuard.shouldThrottle(app);
        boolean ecoUltra = ColgramOptimizer.getEcoMode(app) == ColgramOptimizer.ECO_ULTRA;
        try {
            android.app.AlarmManager am = (android.app.AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent intent = new Intent(app, ColgramInternalReceiver.class);
            intent.setAction(ACTION_DOZE_KEEPALIVE);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getBroadcast(app, DOZE_KEEPALIVE_REQUEST_CODE, intent, flags);
            long intervalMs = computeDozeKeepaliveIntervalMs(hasBots, broadcastActive, powerThrottled, ecoUltra);
            if (alwaysBg && !hasBots && !broadcastActive && !powerThrottled && !ecoUltra) {
                intervalMs = ALWAYS_BG_DOZE_KEEPALIVE_INTERVAL_MS;
            }
            long triggerAt = android.os.SystemClock.elapsedRealtime() + intervalMs;
            // colgram-cg50-alwaysbg-doze-alarm
            if (Build.VERSION.SDK_INT >= 23
                    && shouldAllowWhileIdleDozeAlarm(
                            hasBots, broadcastActive, alwaysBg && !powerThrottled && !ecoUltra)) {
                am.setAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
            } else {
                am.set(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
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
    private static boolean isAnyAccountTelegramConnected() {
        if (ColgramProxyManager.isTelegramConnected()) {
            return true;
        }
        try {
            ensureReflectionHandles();
            if (!cachedUcGetInstanceMethodAvailable() || cachedCmGetConnectionState == null) {
                return false;
            }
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
                    if (state == cachedConnectionStateConnected || state == 5 /* ConnectionStateUpdating */) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static void handleDozeKeepalivePulse(Context context) {
        if (context == null) return;
        final Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        cachedAppContext = app;
        ColgramConfig.init(app);
        try { ColgramNotificationPrefs.init(app); } catch (Throwable ignored) {}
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
        final boolean powerThrottled = ColgramPowerGuard.shouldThrottle(app)
                || ColgramOptimizer.getEcoMode(app) == ColgramOptimizer.ECO_ULTRA;
        scheduleDozeKeepalive(app);
        if (shouldAttemptServiceRestartOnDozePulse(
                serviceRunning,
                ColgramPowerGuard.isBatteryExemptionGranted(app),
                alwaysBg || hasBots || broadcastActive)) {
            start(app);
        }
        if (shouldSkipDozeWakeForPower(hasBots, broadcastActive, powerThrottled, screenOn, screenOffDur)) {
            // Avoid a permanent skip latch across an entire night: reset the 30m screen-off window
            // after one skipped cycle so subsequent 1h/2h/4h backoff pulses can run a gentle check.
            if (!screenOn && !powerThrottled && screenOffDur >= SCREEN_OFF_DOZE_SKIP_MS) {
                screenOffSinceMs = nowElapsed;
            }
            return;
        }
        // colgram-cg51-netpulse-v2-doze-pulse
        if (ColgramConfig.isNetPulseMobileV2Enabled()) {
            if (!dozePulseInFlight.compareAndSet(false, true)) return;
            final android.content.BroadcastReceiver.PendingResult claimedPendingV2 = PENDING_DOZE_RESULT.get();
            PENDING_DOZE_RESULT.remove();
            try {
                org.colgram.core.net.MasqueH2Engine.onWakePulse();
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
                final boolean needWakeRecovery = urgentBg || preReapedStalled > 0 || !tgConnectedNow || !dpiBoundNow;
                if (needWakeRecovery && (broadcastActive || !ColgramPowerGuard.shouldThrottle(app))) {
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
                        long deadline = safeElapsedRealtime() + maxHoldMs;
                        while (safeElapsedRealtime() < deadline) {
                            if (isAnyAccountTelegramConnected()) {
                                break;
                            }
                            try {
                                Thread.sleep(Math.min(DOZE_PULSE_HOLD_MS, Math.max(50L, deadline - safeElapsedRealtime())));
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                break;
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
                            Thread releaser = new Thread(() -> {
                                try {
                                    Thread.sleep(DOZE_PULSE_HOLD_MS);
                                } catch (InterruptedException ignored) {
                                    Thread.currentThread().interrupt();
                                } finally {
                                    finishDozeKeepalivePulse(finalWakeLock, claimedPending);
                                }
                            }, "colgram-doze-release");
                            releaser.setDaemon(true);
                            releaser.start();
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
        ColgramForegroundService inst = activeInstance;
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
        boolean hasBots = hasConfiguredBotTokens(app);
        boolean hasBroadcast = broadcastNotificationActive || ColgramColemailerEngine.isBackgroundBroadcastActive();
        boolean optIn = ColgramConfig.isPinnedBackgroundNotificationEnabled();
        if (!shouldRunPinnedForegroundService(hasBots, hasBroadcast, optIn)) {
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
