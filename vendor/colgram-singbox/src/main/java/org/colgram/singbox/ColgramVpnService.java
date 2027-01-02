package org.colgram.singbox;

import android.app.Notification;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.util.List;

import io.nekohasekai.libbox.CommandServer;
import io.nekohasekai.libbox.CommandServerHandler;
import io.nekohasekai.libbox.RoutePrefix;
import io.nekohasekai.libbox.RoutePrefixIterator;
import io.nekohasekai.libbox.StringIterator;
import io.nekohasekai.libbox.TunOptions;

/**
 * Owns the tunnel, so a subscription routes the whole phone and not only Colgram.
 *
 * The engine is handed a file descriptor and does the rest: it opens the TUN, installs the
 * routes and DNS from its own profile, and calls back through ColgramPlatformInterface when the
 * network underneath changes. This class's job is the part the engine cannot do - hold the
 * consent, keep the process alive, and turn a profile the user picked into a running tunnel.
 */
public final class ColgramVpnService extends VpnService implements ColgramTunConfigurator {

    private static final String TAG = "ColgramVpn";
    private static final String ACTION_START = "org.colgram.singbox.START";
    private static final String ACTION_STOP = "org.colgram.singbox.STOP";
    private static final String PREFS_ALWAYS_ON = "colgram_vpn_always_on";
    private static final String KEY_LAST_PROFILE = "last_profile";
    private static final String KEY_LAST_ACTIVE = "last_active";
    private static final int FOREGROUND_ID = 0x43_01;
    private static final String EXTRA_GENERATION = "generation";
    private static final String EXTRA_FORCE_STOP = "force_stop";
    private static final long SERVER_CLOSE_WAIT_MS = 1_500L;
    private static final Object LIFECYCLE_LOCK = new Object();
    private static volatile long controlGeneration;
    private static volatile String controlProfile;
    private static volatile String controlState = "stopped";
    private static volatile ControlSnapshot controlSnapshot = new ControlSnapshot(0L, null, "stopped");
    private static volatile String lastErrorCode;
    private static volatile boolean revoked;
    private static AppProfile pendingAppProfile;

    private static final class ControlSnapshot {
        final long generation;
        final String profile;
        final String state;

        ControlSnapshot(long generation, String profile, String state) {
            this.generation = generation;
            this.profile = profile;
            this.state = state;
        }
    }

    private static void syncControlSnapshotLocked() {
        controlSnapshot = new ControlSnapshot(controlGeneration, controlProfile, controlState);
    }

    private volatile CommandServer server;
    private volatile ColgramPlatformInterface platform;
    private volatile String profilePath;
    private volatile AppProfile appProfile;
    private volatile boolean appProfileAttached;
    private static volatile ColgramVpnService runningService;
    private volatile AutoCloseable localBaseUplink;
    private volatile long generation = -1L;
    private volatile boolean tunEstablished;
    private volatile boolean reloadingOwnTun;
    private volatile boolean tunHasIpv6;
    private volatile boolean subscriptionTunActive;
    private volatile boolean foregroundPromoted;
    private static volatile java.lang.reflect.Method dohSetPhysicalIpv6Method;
    private static volatile boolean dohSetPhysicalIpv6LookedUp;
    private final java.util.concurrent.atomic.AtomicBoolean systemDpiTransitionEnded =
            new java.util.concurrent.atomic.AtomicBoolean(true);
    private volatile boolean physicalNetworkObserved;
    private volatile long lastPhysicalNetworkHandle = -1L;
    private volatile boolean lastPhysicalCellular;
    private static final long SYSTEM_DPI_IPV6_DEBOUNCE_MS = 5_000L;
    private static final long PHYSICAL_LOSS_DEBOUNCE_MS = 1_500L;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object resourceLock = new Object();
    private Runnable pendingIpv6SyncTask;
    private Boolean pendingIpv6Target;
    private Runnable pendingPhysicalLossTask;
    private final java.util.concurrent.ExecutorService vpnExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "colgram-vpn-exec");
                t.setDaemon(true);
                t.setUncaughtExceptionHandler((th, ex) -> Log.e(TAG, "Uncaught in " + th.getName(), ex));
                return t;
            });
    private final java.util.concurrent.ExecutorService teardownExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "colgram-vpn-teardown");
                t.setDaemon(true);
                t.setUncaughtExceptionHandler((th, ex) -> Log.e(TAG, "Uncaught in " + th.getName(), ex));
                return t;
            });

    public static synchronized String status(String profilePath) {
        ControlSnapshot snap = controlSnapshot;
        return profilePath != null && profilePath.equals(snap.profile) ? snap.state : "stopped";
    }

    public static synchronized String status(String profilePath, long generation) {
        ControlSnapshot snap = controlSnapshot;
        return generation == snap.generation && profilePath != null && profilePath.equals(snap.profile)
                ? snap.state : "stopped";
    }

    public static synchronized String activeState() {
        return controlState;
    }

    public static synchronized String lastError() {
        return lastErrorCode;
    }

    public static synchronized boolean hasLiveTun() {
        ColgramVpnService svc = runningService;
        return svc != null && svc.hasLiveTunInternal();
    }

    /** Returns the active underlying physical Android network handle, or {@code -1L} if unavailable. */
    public static long currentPhysicalNetworkHandle() {
        ColgramVpnService svc = runningService;
        return svc != null ? svc.lastPhysicalNetworkHandle : -1L;
    }

    public static synchronized boolean isSystemDpiLiveOrStopping() {
        if ("colgram-system-dpi".equals(controlProfile)
                && ("starting".equals(controlState)
                        || "running".equals(controlState)
                        || "stopping".equals(controlState))) {
            return true;
        }
        ColgramVpnService svc = runningService;
        return svc != null
                && "colgram-system-dpi".equals(svc.profilePath)
                && svc.hasLiveTunInternal();
    }

    public static synchronized boolean isAnyLiveOrStopping() {
        return "starting".equals(controlState)
                || "running".equals(controlState)
                || "stopping".equals(controlState)
                || hasLiveTun();
    }

    private boolean hasLiveTunInternal() {
        if (tunEstablished) return true;
        ColgramPlatformInterface p = platform;
        return p != null && p.currentTun() != null;
    }

    private void closeTunFast() {
        tunEstablished = false;
        ColgramPlatformInterface p = platform;
        if (p != null) {
            try { p.setPhysicalNetworkListener(null); } catch (Throwable ignored) {}
            try { p.closeTun(); } catch (Throwable ignored) {}
        }
    }

    private static boolean isFgsStartRestricted(Throwable t) {
        if (t == null) return false;
        if (Build.VERSION.SDK_INT >= 31
                && t instanceof android.app.ForegroundServiceStartNotAllowedException) {
            return true;
        }
        String name = t.getClass().getSimpleName();
        return name != null && name.contains("ForegroundServiceStartNotAllowed");
    }

    private static String classifyStartError(Throwable t) {
        if (t == null) return "VPN_START_FAILED";
        if (isFgsStartRestricted(t)) return "FGS_BG_RESTRICTED";
        if (t instanceof SecurityException) return "VPN_SECURITY_DENIED";
        if (t instanceof FgsStartException) return "FGS_START_FAILED";
        if (t instanceof IllegalStateException && "TUN_ESTABLISH_FAILED".equals(lastErrorCode)) {
            return "TUN_ESTABLISH_FAILED";
        }
        String simple = t.getClass().getSimpleName();
        return (simple != null && !simple.isEmpty()) ? ("VPN_" + simple) : "VPN_START_FAILED";
    }

    private static String sanitizeThrowableSummary(Throwable err) {
        if (err == null) return "null";
        StringBuilder sb = new StringBuilder(128);
        Throwable cur = err;
        for (int depth = 0; cur != null && depth < 3; depth++, cur = cur.getCause()) {
            if (depth > 0) sb.append(" <- ");
            sb.append(cur.getClass().getName());
            String raw = cur.getMessage();
            if (raw != null && !raw.isEmpty()) {
                String safe = raw.replace('\r', ' ').replace('\n', ' ').trim();
                int brace = safe.indexOf('{');
                if (brace >= 0) safe = safe.substring(0, brace).trim();
                safe = safe.replaceAll("(?i)(password|secret|uuid|token|auth|key)\\s*[:=]\\s*\\S+", "$1=<redacted>");
                if (safe.length() > 96) safe = safe.substring(0, 96) + "...";
                if (!safe.isEmpty()) {
                    sb.append(": ").append(safe);
                }
            }
        }
        return sb.toString();
    }

    private static final class FgsStartException extends IllegalStateException {
        FgsStartException() { super("FGS_START_FAILED"); }
    }

    /**
     * Credentials and listener state travel only through this process, not a profile file
     * or Intent extra. The reservation must never displace an existing owned tunnel.
     */
    public static long startAppProfile(Context context, String profileId, String json,
            java.util.function.Consumer<VpnService> attach, Runnable close) {
        if (!"colgram-call-socks".equals(profileId) && !"colgram-call-dpi".equals(profileId)
                && !"colgram-system-dpi".equals(profileId)) {
            throw new IllegalArgumentException("Unknown app-only VPN profile");
        }
        if (json == null || json.isEmpty()) throw new IllegalArgumentException("Missing VPN profile");
        synchronized (LIFECYCLE_LOCK) {
            ControlSnapshot snap = controlSnapshot;
            if (!"stopped".equals(snap.state) && !"failed".equals(snap.state)) {
                throw new IllegalStateException("Another Colgram VPN profile is active");
            }
            return requestStart(context, profileId, new AppProfile(json, attach, close), true);
        }
    }

    public static void start(Context context, String profilePath) {
        if (profilePath == null || profilePath.isEmpty()) throw new IllegalArgumentException("Missing VPN profile");
        synchronized (LIFECYCLE_LOCK) {
            requestStart(context, profilePath, null, true);
        }
    }

    private static void startFromAlwaysOn(Context context, String profilePath) {
        if (profilePath == null || profilePath.isEmpty()) return;
        synchronized (LIFECYCLE_LOCK) {
            requestStart(context, profilePath, null, false);
        }
    }

    private static long requestStart(Context context, String profilePath, AppProfile profile,
                                     boolean explicitUserStart) {
        AppProfile stalePending;
        long startedGen;
        synchronized (ColgramVpnService.class) {
            if (!explicitUserStart && revoked) {
                if (profile != null) profile.close();
                return -1L;
            }
            if (explicitUserStart) {
                revoked = false;
            }
            stalePending = pendingAppProfile;
            pendingAppProfile = profile;
            startedGen = ++controlGeneration;
            controlProfile = profilePath;
            controlState = "starting";
            lastErrorCode = null;
            syncControlSnapshotLocked();
        }
        if (stalePending != null) stalePending.close();
        Intent intent = new Intent(context, ColgramVpnService.class);
        intent.setAction(ACTION_START);
        intent.putExtra("profile", profilePath);
        intent.putExtra(EXTRA_GENERATION, startedGen);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent);
            else context.startService(intent);
        } catch (RuntimeException failure) {
            AppProfile failedPending;
            ColgramVpnService zombie;
            synchronized (ColgramVpnService.class) {
                lastErrorCode = classifyStartError(failure);
                controlState = "failed";
                syncControlSnapshotLocked();
                failedPending = pendingAppProfile;
                pendingAppProfile = null;
                zombie = runningService;
            }
            if (failedPending != null) failedPending.close();
            if (zombie != null && zombie.hasLiveTunInternal()) {
                zombie.closeTunFast();
                final long failedGen = startedGen;
                zombie.dispatchTeardown(() -> {
                    synchronized (ColgramVpnService.class) {
                        if (failedGen != controlGeneration || runningService != zombie) return;
                    }
                    zombie.releaseResources(true, failedGen);
                    zombie.stopSelf();
                });
            }
            throw failure;
        }
        return startedGen;
    }

    public static void stop(Context context) {
        final boolean wasSystemDpi;
        final AppProfile pendingToClose;
        final ColgramVpnService target;
        final long requested;
        synchronized (LIFECYCLE_LOCK) {
            synchronized (ColgramVpnService.class) {
                wasSystemDpi = "colgram-system-dpi".equals(controlProfile);
                requested = ++controlGeneration;
                controlState = "stopping";
                syncControlSnapshotLocked();
                pendingToClose = pendingAppProfile;
                pendingAppProfile = null;
                target = runningService;
            }
            markLastProfileInactive(context);
            if (wasSystemDpi) {
                persistSystemDpiEnabledViaCore(context, false);
            }
            if (pendingToClose != null) {
                pendingToClose.close();
            }
            if (target != null) {
                target.closeTunFast();
                target.dispatchTeardown(() -> target.stopOwnedGeneration(requested));
            } else {
                if (context == null || !context.stopService(new Intent(context, ColgramVpnService.class))) {
                    synchronized (ColgramVpnService.class) {
                        if (requested == controlGeneration) {
                            controlState = "stopped";
                            syncControlSnapshotLocked();
                        }
                    }
                }
            }
        }
    }

    public static synchronized void forceStopAll(Context context) {
        final Context appCtx = context != null ? context.getApplicationContext() : null;
        final Context targetCtx = appCtx != null ? appCtx : context;
        final long requested = ++controlGeneration;
        controlState = "stopping";
        syncControlSnapshotLocked();
        final AppProfile pendingToClose = pendingAppProfile;
        pendingAppProfile = null;
        final ColgramVpnService target = runningService;
        if (target != null) {
            target.tunEstablished = false;
            target.dispatchTeardown(() -> {
                markLastProfileInactive(targetCtx);
                persistSystemDpiEnabledViaCore(targetCtx, false);
                if (pendingToClose != null) pendingToClose.close();
                clearActiveSystemDpiVpnViaCore();
                invalidateSystemVpnCachesViaCore();
                target.closeTunFast();
                target.stopOwnedGeneration(requested);
            });
        } else {
            markLastProfileInactive(targetCtx);
            persistSystemDpiEnabledViaCore(targetCtx, false);
            if (pendingToClose != null) pendingToClose.close();
            clearActiveSystemDpiVpnViaCore();
            invalidateSystemVpnCachesViaCore();
            closeActiveSystemDpiListenerViaCore();
            if (targetCtx != null) {
                try {
                    targetCtx.stopService(new Intent(targetCtx, ColgramVpnService.class));
                } catch (Throwable ignored) {}
            }
            controlState = "stopped";
            syncControlSnapshotLocked();
        }
    }

    public static void notifySystemDpiListenerClosed(VpnService owner) {
        final ColgramVpnService target;
        final long expectedGen;
        synchronized (ColgramVpnService.class) {
            if (runningService == null || (owner != null && runningService != owner)) return;
            if (!"colgram-system-dpi".equals(runningService.profilePath)) return;
            if (!"running".equals(controlState) && !"starting".equals(controlState)) return;
            if (!runningService.ownsControl()) return;
            target = runningService;
            expectedGen = controlGeneration;
            lastErrorCode = "SYSTEM_DPI_LISTENER_DIED";
            controlState = "failed";
            syncControlSnapshotLocked();
        }
        Log.e(TAG, "system-dpi listener terminated unexpectedly; tearing down TUN to prevent blackhole");
        target.closeTunFast();
        target.dispatchTeardown(() -> {
            synchronized (ColgramVpnService.class) {
                if (expectedGen != controlGeneration || runningService != target) return;
            }
            target.releaseResources(true, expectedGen);
            try {
                new ColgramNotification(target).fail("Локальный обход остановлен из-за сбоя слушателя.");
            } catch (Throwable ignored) {}
            target.stopSelf();
        });
    }

    private void dispatchTeardown(Runnable task) {
        try {
            teardownExecutor.execute(task);
        } catch (java.util.concurrent.RejectedExecutionException executorStopped) {
            Thread fallback = new Thread(task, "colgram-vpn-teardown-fallback");
            fallback.setDaemon(true);
            fallback.start();
        }
    }

    public static void stopProfile(Context context, String profilePath) {
        ControlSnapshot snap = controlSnapshot;
        if (profilePath != null && profilePath.equals(snap.profile)) stop(context);
    }

    public static void stopProfile(Context context, String profilePath, long generation) {
        ControlSnapshot snap = controlSnapshot;
        if (generation == snap.generation) stopProfile(context, profilePath);
    }

    private void stopOwnedGeneration(long requested) {
        synchronized (ColgramVpnService.class) {
            if (requested != controlGeneration || runningService != this) return;
        }
        // Android keeps the VPN service bound until its TUN closes. Waiting for onDestroy
        // to close that descriptor makes stopService and the binding wait on one another.
        releaseResources(true, requested);
        synchronized (ColgramVpnService.class) {
            if (requested != controlGeneration) return; // A newer start is already queued.
            controlState = "stopped";
            syncControlSnapshotLocked();
            stopSelf();
        }
    }

    private static final class AppProfile {
        final String json;
        final java.util.function.Consumer<VpnService> attach;
        final Runnable cleanup;

        AppProfile(String json, java.util.function.Consumer<VpnService> attach, Runnable cleanup) {
            this.json = json;
            this.attach = attach;
            this.cleanup = cleanup;
        }

        void close() {
            if (cleanup != null) cleanup.run();
        }
    }

    private boolean ownsControl() {
        synchronized (ColgramVpnService.class) {
            return generation == controlGeneration;
        }
    }

    private void publishState(String state) {
        synchronized (ColgramVpnService.class) {
            if (generation == controlGeneration) {
                controlState = state;
                syncControlSnapshotLocked();
            }
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ensureNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        runningService = this;
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            // Android 12-15 FGS contract: if ACTION_STOP is queued behind startForegroundService(ACTION_START),
            // promote briefly before tearing down so ForegroundServiceDidNotStartInTimeException never fires.
            if (!foregroundPromoted) {
                startForegroundCompat();
            }
            if (intent != null && intent.getBooleanExtra(EXTRA_FORCE_STOP, false)) {
                forceStopAll(this);
                return START_NOT_STICKY;
            }
            String requestedProfile = intent == null ? null : intent.getStringExtra("profile");
            if (requestedProfile != null && !requestedProfile.isEmpty()) {
                stopProfile(this, requestedProfile);
                return START_NOT_STICKY;
            }
            // Compatibility with the legacy WARP bridge. A delayed WARP stop must not
            // close a user's selected subscription, which lives at a different path.
            if (profilePath != null && profilePath.endsWith("/colgram-warp.json")) {
                synchronized (ColgramVpnService.class) {
                    if (generation == controlGeneration) stopProfile(this, profilePath);
                }
            } else if (profilePath == null) {
                stopForegroundSafe();
                stopSelf(startId);
            }
            return START_NOT_STICKY;
        }
        if (!ACTION_START.equals(action)) {
            if (VpnService.SERVICE_INTERFACE.equals(action)) {
                handleAlwaysOnLaunch(startId);
                return START_NOT_STICKY;
            }
            if (intent == null || !foregroundPromoted) {
                startForegroundCompat();
                stopForegroundSafe();
            }
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        // Satisfy the foreground start deadline even if a newer request invalidated this one.
        if (!startForegroundCompat()) {
            synchronized (ColgramVpnService.class) {
                lastErrorCode = "FGS_START_FAILED";
                controlState = "failed";
                syncControlSnapshotLocked();
            }
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        long requestedGeneration = intent.getLongExtra(EXTRA_GENERATION, -1L);
        String path = intent.getStringExtra("profile");
        boolean leavingSystemDpi = false;
        synchronized (ColgramVpnService.class) {
            if (requestedGeneration != controlGeneration || !"starting".equals(controlState)
                    || path == null || !path.equals(controlProfile)) {
                if (server == null) {
                    stopForegroundSafe();
                    stopSelf(startId);
                }
                return START_NOT_STICKY;
            }
            leavingSystemDpi = "colgram-system-dpi".equals(profilePath)
                    && !"colgram-system-dpi".equals(path);
            if (appProfile != null) appProfile.close();
            generation = requestedGeneration;
            profilePath = path;
            appProfile = pendingAppProfile;
            appProfileAttached = false;
            pendingAppProfile = null;
        }
        if (leavingSystemDpi) {
            persistSystemDpiEnabledViaCore(this, false);
            try {
                Class.forName("org.colgram.core.ColgramDpiBypass")
                        .getMethod("setActiveSystemDpiVpn", android.net.VpnService.class)
                        .invoke(null, (android.net.VpnService) null);
            } catch (Throwable ignored) {}
            invalidateSystemVpnCachesViaCore();
            if (systemDpiTransitionEnded.compareAndSet(false, true)) {
                notifySystemDpiTransitionViaCore(false);
            }
        }
        vpnExecutor.execute(() -> startProfile(startId));
        // Only an explicit current profile request starts this service; never resurrect an
        // older route after process death or after switching back to Direct.
        return START_NOT_STICKY;
    }

    private void persistLastProfile(String path, boolean active) {
        if (path == null || path.isEmpty()
                || "colgram-call-socks".equals(path)
                || "colgram-call-dpi".equals(path)) {
            return;
        }
        try {
            android.content.SharedPreferences.Editor ed =
                    getSharedPreferences(PREFS_ALWAYS_ON, MODE_PRIVATE).edit()
                            .putString(KEY_LAST_PROFILE, path)
                            .putBoolean(KEY_LAST_ACTIVE, active);
            if (!active) {
                ed.commit();
            } else {
                ed.apply();
            }
        } catch (Throwable ignored) {}
    }

    private void markLastProfileInactive() {
        markLastProfileInactive(this);
    }

    private static void markLastProfileInactive(Context context) {
        markLastProfileInactive(context, false);
    }

    private static void markLastProfileInactive(Context context, boolean syncCommit) {
        if (context == null) return;
        try {
            Context app = context.getApplicationContext();
            Context target = app != null ? app : context;
            android.content.SharedPreferences.Editor ed =
                    target.getSharedPreferences(PREFS_ALWAYS_ON, MODE_PRIVATE).edit()
                            .putBoolean(KEY_LAST_ACTIVE, false);
            if (syncCommit) {
                ed.commit();
            } else {
                ed.apply();
            }
        } catch (Throwable ignored) {}
    }

    private boolean hasOwnLiveNonRevokedTun() {
        return !revoked && ownsControl() && (reloadingOwnTun || hasLiveTunInternal());
    }

    private boolean isExternalVpnCaps(android.net.NetworkCapabilities caps, int myUid) {
        if (caps == null || !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= 30) {
            int ownerUid = caps.getOwnerUid();
            if (ownerUid > 0) {
                return ownerUid != myUid;
            }
        }
        return !hasOwnLiveNonRevokedTun();
    }

    private boolean hasActiveExternalVpn() {
        try {
            android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            int myUid = android.os.Process.myUid();
            android.net.Network active = cm.getActiveNetwork();
            if (active != null && isExternalVpnCaps(cm.getNetworkCapabilities(active), myUid)) {
                return true;
            }
            android.net.Network[] all = cm.getAllNetworks();
            if (all != null) {
                for (android.net.Network net : all) {
                    if (net == null) continue;
                    if (isExternalVpnCaps(cm.getNetworkCapabilities(net), myUid)) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean isUserUnlocked(Context context) {
        if (Build.VERSION.SDK_INT < 24 || context == null) {
            return true;
        }
        try {
            android.os.UserManager um = (android.os.UserManager) context.getSystemService(Context.USER_SERVICE);
            return um == null || um.isUserUnlocked();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static boolean isExcludeStockTelegramFromVpnViaCore(Context context) {
        if (context == null || !isUserUnlocked(context)) {
            return false;
        }
        try {
            Context app = context.getApplicationContext();
            Class<?> cfg = Class.forName("org.colgram.core.ColgramConfig");
            cfg.getMethod("init", Context.class).invoke(null, app != null ? app : context);
            return Boolean.TRUE.equals(cfg.getMethod("isExcludeStockTelegramFromVpn").invoke(null));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private String resolveAlwaysOnProfile() {
        if (!isUserUnlocked(this)) {
            return null;
        }
        try {
            android.content.SharedPreferences sp = getSharedPreferences(PREFS_ALWAYS_ON, MODE_PRIVATE);
            boolean lastActive = sp.getBoolean(KEY_LAST_ACTIVE, false);
            if (lastActive) {
                String saved = sp.getString(KEY_LAST_PROFILE, null);
                if ("colgram-system-dpi".equals(saved)) {
                    return saved;
                }
                if (saved != null && !saved.isEmpty() && new java.io.File(saved).isFile()) {
                    return saved;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private void handleAlwaysOnLaunch(int startId) {
        if (!startForegroundCompat()) {
            stopSelf(startId);
            return;
        }
        if (!isUserUnlocked(this)) {
            Log.i(TAG, "Always-On VPN launch deferred: CE storage still locked");
            stopForegroundSafe();
            stopSelf(startId);
            return;
        }
        if (revoked || hasActiveExternalVpn()) {
            Log.i(TAG, "Always-On VPN launch skipped: consent revoked or external VPN active");
            markLastProfileInactive(this, true);
            persistSystemDpiEnabledViaCore(this, false);
            stopForegroundSafe();
            stopSelf(startId);
            return;
        }
        synchronized (ColgramVpnService.class) {
            if ("starting".equals(controlState) || "running".equals(controlState)) {
                return;
            }
        }
        final String target = resolveAlwaysOnProfile();
        if (target == null) {
            Log.i(TAG, "Always-On VPN launch ignored: no persisted VPN or System-DPI profile");
            stopForegroundSafe();
            stopSelf(startId);
            return;
        }
        Log.i(TAG, "Always-On VPN launch restoring profile: " + target);
        if ("colgram-system-dpi".equals(target)) {
            final Context app = getApplicationContext();
            vpnExecutor.execute(() -> {
                if (revoked || hasActiveExternalVpn()) {
                    Log.i(TAG, "Always-On System-DPI restore skipped: consent revoked or external VPN active");
                    markLastProfileInactive(app, true);
                    persistSystemDpiEnabledViaCore(app, false);
                    stopForegroundSafe();
                    stopSelf(startId);
                    return;
                }
                try {
                    // Clear any stale activeSystemDpiListener before re-creating the System-DPI TUN.
                    clearActiveSystemDpiVpnViaCore();
                    closeActiveSystemDpiListenerViaCore();
                    Class<?> tunnel = Class.forName("org.colgram.core.ColgramCallSocksTunnel");
                    tunnel.getMethod("startSystemDpi", Context.class).invoke(null, app);
                } catch (Throwable err) {
                    Log.w(TAG, "Always-On System-DPI restore failed: " + sanitizeThrowableSummary(err));
                    stopForegroundSafe();
                    stopSelf(startId);
                }
            });
            return;
        }
        try {
            startFromAlwaysOn(getApplicationContext(), target);
        } catch (Throwable err) {
            Log.w(TAG, "Always-On profile restore failed: " + sanitizeThrowableSummary(err));
            stopForegroundSafe();
            stopSelf(startId);
        }
    }

    private void startProfile(int startId) {
        try {
            if (revoked || !ownsControl()) {
                releaseResources(true, generation);
                if (startId >= 0) stopSelf(startId);
                return;
            }
            bringUp();
            if (revoked || !ownsControl()) {
                releaseResources(true, generation);
                if (startId >= 0) stopSelf(startId);
                return;
            }
            if (!tunEstablished) {
                synchronized (ColgramVpnService.class) {
                    if (lastErrorCode == null) lastErrorCode = "TUN_ESTABLISH_FAILED";
                }
                throw new IllegalStateException("Android did not establish a VPN interface");
            }
            if (!startForegroundCompat()) {
                synchronized (ColgramVpnService.class) {
                    lastErrorCode = "FGS_START_FAILED";
                }
                throw new FgsStartException();
            }
            publishState("running");
            persistLastProfile(profilePath, true);
            if ("colgram-system-dpi".equals(profilePath)) {
                persistSystemDpiEnabledViaCore(this, true);
                notifySystemDpiTransitionViaCore(true);
            }
        } catch (Throwable t) {
            // Engine errors may contain profile configuration (provider secrets); log sanitized summary only.
            String code = classifyStartError(t);
            String recordedErrorCode;
            synchronized (ColgramVpnService.class) {
                if (lastErrorCode == null) lastErrorCode = code;
                recordedErrorCode = lastErrorCode;
            }
            Log.e(TAG, "tunnel start failed: " + code + " (" + sanitizeThrowableSummary(t) + ")");
            publishState("failed");
            if (!"VPN_REVOKED_OR_EXTERNAL".equals(recordedErrorCode)) {
                new ColgramNotification(this).fail("Проверьте выбранный узел и разрешение Android VPN.");
            }
            releaseResources(true, generation);
            if (startId >= 0) stopSelf(startId);
            else stopSelf();
        }
    }

    private void bringUp() throws Exception {
        // The engine has to be set up before it is asked to do anything. Libbox.touch() looks like
        // it does this - it is called from every generated class's static initialiser, which is
        // where that impression comes from - but in this binding it is an EMPTY method:
        //
        //     public static void touch() { }
        //
        // So the service was starting an engine that had never been given a working directory, a
        // temp path or a platform context, and the first real call walked into a nil. Measured on
        // the device, with the Go runtime naming it:
        //
        //   panic: runtime error: invalid memory address or nil pointer dereference
        //   libbox.(*CommandServer).StartOrReloadService ... command_server.go:221
        //
        // setup() is the call that actually initialises it, and it must happen exactly once per
        // process - the engine keeps global state, so a second setup is not merely redundant.
        ensureEngineSetUp(this);
        if (platform == null) {
            platform = new ColgramPlatformInterface(this);
            platform.setConfigurator(this);
            platform.setPhysicalNetworkListener((network, metered) -> handlePhysicalNetworkChanged(network, metered));
        }
        boolean createServer = server == null;
        if (createServer) {
            server = new CommandServer(new EngineHandler(), platform);
        }
        // start() before startOrReloadService(). The Go side keeps the running service behind the
        // server, and startOrReloadService reaches straight for it: with no start() in front, the
        // first call dereferences a nil it never created. Measured on the device, twice, as
        // "panic: invalid memory address or nil pointer dereference" inside
        // CommandServer.StartOrReloadService at command_server.go:221 - which survived both the
        // engine setup and passing real OverrideOptions, so neither was the missing piece.
        if (createServer) server.start();
        // A real OverrideOptions rather than null. The Go side reads fields off the override
        // argument without a nil check - measured on the device, a nil there panics with an
        // invalid memory address inside CommandServer.StartOrReloadService at
        // command_server.go:221, and takes the whole process with it. The Java class has no
        // setters, so a default-constructed instance is the only way to say "no overrides" from
        // this side, and its defaults are exactly that.
        // startOrReloadService takes the profile CONTENT, not a path to it. Handed a path it hands
        // that path straight to the JSON decoder, which names the first character it cannot read:
        //
        //   start or reload service: decode config: invalid character '/' looking for beginning of
        //   comment: row 1, column 2
        //
        // The leading slash of "/data/user/0/..." is exactly that character and exactly that
        // position, so the engine never saw the profile at all - and the tunnel reported itself up
        // anyway, because the flag is set by the caller. Measured on the device against the real
        // engine, on every single start.
        tunEstablished = false;
        Boolean initialPhysV6 = probePhysicalIpv6ViaActiveNetwork(null, null);
        if (initialPhysV6 == null) {
            try {
                android.net.ConnectivityManager initCm = (android.net.ConnectivityManager)
                        getSystemService(CONNECTIVITY_SERVICE);
                android.net.Network activeNet = initCm != null ? initCm.getActiveNetwork() : null;
                if (activeNet != null && initCm != null) {
                    android.net.LinkProperties lp = initCm.getLinkProperties(activeNet);
                    initialPhysV6 = hasGlobalRoutableIpv6(lp);
                } else {
                    initialPhysV6 = Boolean.FALSE;
                }
            } catch (Throwable ignored) {
                initialPhysV6 = Boolean.FALSE;
            }
        }
        syncPhysicalIpv6ToDohResolver(initialPhysV6);
        String config = appProfile == null ? readProfile(profilePath) : appProfile.json;
        if (appProfile != null && "colgram-system-dpi".equals(profilePath)) {
            try {
                String refreshed = (String) Class.forName("org.colgram.core.ColgramDpiBypass")
                        .getMethod("currentSystemDpiConfig", boolean.class)
                        .invoke(null, initialPhysV6.booleanValue());
                if (refreshed != null && !refreshed.isEmpty()) {
                    config = refreshed;
                }
            } catch (Throwable ignored) {}
        }
        if (appProfile == null) {
            // Reflection avoids reversing the core -> VPN module dependency.
            Class<?> base = Class.forName("org.colgram.core.ColgramLocalBaseUplink");
            if (localBaseUplink != null) localBaseUplink.close();
            localBaseUplink = (AutoCloseable) base.getConstructor(android.net.VpnService.class).newInstance(this);
            config = (String) base.getMethod("route", String.class).invoke(localBaseUplink, config);
        }
        if (revoked || !ownsControl() || hasActiveExternalVpn()) {
            Log.i(TAG, "aborting bringUp(): VPN consent revoked or external VPN active");
            boolean callOnly = "colgram-call-socks".equals(profilePath)
                    || "colgram-call-dpi".equals(profilePath);
            if (!callOnly) {
                markLastProfileInactive(this, true);
            }
            if ("colgram-system-dpi".equals(profilePath) || revoked) {
                persistSystemDpiEnabledViaCore(this, false);
            }
            synchronized (ColgramVpnService.class) {
                lastErrorCode = "VPN_REVOKED_OR_EXTERNAL";
            }
            throw new IllegalStateException("VPN_REVOKED_OR_EXTERNAL");
        }
        server.startOrReloadService(config, new io.nekohasekai.libbox.OverrideOptions());
    }

    /**
     * The profile's bytes, as text.
     *
     * <p>Read here rather than passed by path, because the engine parses what it is given as the
     * config itself. A missing or unreadable file is a start that fails with a reason, not one that
     * hands a filesystem path to a JSON decoder and reports a character offset in it.
     */
    private static String readProfile(String path) throws java.io.IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try (java.io.FileInputStream in = new java.io.FileInputStream(path)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) {
                    out.write(buf, 0, n);
                }
            }
        }
        return new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * Initialise the engine once per process.
     *
     * Guarded rather than done in a static initialiser because it needs a Context for the paths,
     * and because doing it twice is at best wasteful and at worst a second global state machine.
     */
    private static volatile boolean engineSetUp = false;

    private static synchronized void ensureEngineSetUp(android.content.Context context)
            throws Exception {
        if (engineSetUp) return;
        // Inside the app's own storage, not a hand-built path under /data. The engine writes its
        // working state here, and a path the app cannot create is a start that dies one layer deeper
        // - measured on the device as:
        //   could not create the engine working directory /data/org.colgram.messenger/libbox
        //   go.Universe$proxyerror: open .../work/CrashReport-colgram.log: no such file or directory
        // and then the tunnel reported itself up with nothing behind it, because the flag is set by
        // the caller rather than by the engine having started.
        //
        // /data/<something> is writable only by the app that owns <something>. This package is
        // org.colgram.messenger, so its private directory is already that - but /data/org.colgram.
        // messenger is not a path an app may create, and getFilesDir() is both correct by
        // construction and readable by the engine under the same uid.
        java.io.File base = new java.io.File(context.getFilesDir(), "libbox");
        // The engine writes its working state here; a path it cannot create is a start that dies
        // with the same nil dereference one layer deeper, so it is created explicitly.
        if (!base.exists() && !base.mkdirs()) {
            Log.w(TAG, "could not create the engine working directory " + base);
        }
        java.io.File temp = new java.io.File(base, "tmp");
        if (!temp.exists() && !temp.mkdirs()) {
            Log.w(TAG, "could not create the engine temp directory " + temp);
        }
        io.nekohasekai.libbox.SetupOptions options = new io.nekohasekai.libbox.SetupOptions();
        options.setBasePath(base.getAbsolutePath());
        options.setWorkingPath(new java.io.File(base, "work").getAbsolutePath());
        options.setTempPath(temp.getAbsolutePath());
        // A stable identity in the trace, so a bug report says which app sent it.
        options.setCrashReportSource("colgram");
        options.setAppVersion("colgram");
        options.setAppMarketingVersion("colgram");
        options.setDebug(false);
        io.nekohasekai.libbox.Libbox.setup(options);
        engineSetUp = true;
        Log.i(TAG, "the engine is initialised, working in " + base.getAbsolutePath());
    }

    private void stopForegroundSafe() {
        foregroundPromoted = false;
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {}
    }

    private boolean startForegroundCompat() {
        try {
            Notification notification = buildOngoingNotification();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(FOREGROUND_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(FOREGROUND_ID, notification);
            }
            foregroundPromoted = true;
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "startForegroundCompat failed: " + t.getClass().getSimpleName());
            // Fallback bare notification without action PendingIntent in case OEM blocks action build.
            try {
                ensureNotificationChannel();
                Notification.Builder fallback = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? new Notification.Builder(this, "colgram_vpn_status")
                        : new Notification.Builder(this);
                Notification minimal = fallback.setContentTitle("Colgram VPN")
                        .setContentText("VPN")
                        .setSmallIcon(android.R.drawable.ic_lock_lock)
                        .setOngoing(true)
                        .build();
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(FOREGROUND_ID, minimal, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                } else {
                    startForeground(FOREGROUND_ID, minimal);
                }
                foregroundPromoted = true;
                return true;
            } catch (Throwable fallbackErr) {
                Log.w(TAG, "startForegroundCompat fallback failed: " + fallbackErr.getClass().getSimpleName());
                return false;
            }
        }
    }

    private void ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                String channel = "colgram_vpn_status";
                android.app.NotificationManager manager =
                        (android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (manager != null && manager.getNotificationChannel(channel) == null) {
                    android.app.NotificationChannel created = new android.app.NotificationChannel(
                            channel, "VPN", android.app.NotificationManager.IMPORTANCE_LOW);
                    manager.createNotificationChannel(created);
                }
            } catch (Throwable ignored) {}
        }
    }

    private Notification buildOngoingNotification() {
        ensureNotificationChannel();
        String channel = "colgram_vpn_status";
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, channel)
                : new Notification.Builder(this);
        Intent stopIntent = new Intent(this, ColgramVpnService.class);
        stopIntent.setAction(ACTION_STOP);
        stopIntent.putExtra(EXTRA_FORCE_STOP, true);
        int piFlags = android.app.PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            piFlags |= android.app.PendingIntent.FLAG_IMMUTABLE;
        }
        android.app.PendingIntent stopPi = android.app.PendingIntent.getService(
                this, FOREGROUND_ID + 1, stopIntent, piFlags);
        builder.setContentTitle("Colgram VPN")
                .setContentText(tunEstablished ? "Интерфейс туннеля запущен" : "Настройка интерфейса туннеля…")
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_close_clear_cancel, "Отключить", stopPi).build());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            android.app.NotificationManager manager =
                    (android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (manager != null && manager.getNotificationChannel(channel) == null) {
                android.app.NotificationChannel created = new android.app.NotificationChannel(
                        channel, "VPN", android.app.NotificationManager.IMPORTANCE_LOW);
                manager.createNotificationChannel(created);
            }
        }
        return builder.build();
    }

    private void releaseResources() {
        releaseResources(true, -1L);
    }

    private void releaseResources(boolean waitForServerClose) {
        releaseResources(waitForServerClose, -1L);
    }

    private void releaseResources(boolean waitForServerClose, long expectedGeneration) {
        if (expectedGeneration >= 0L) {
            synchronized (ColgramVpnService.class) {
                if (expectedGeneration != controlGeneration || runningService != this) {
                    return;
                }
            }
        }
        boolean wasSystemDpi;
        boolean wasSubscription;
        final CommandServer serverToClose;
        synchronized (resourceLock) {
            if (expectedGeneration >= 0L && (expectedGeneration != controlGeneration || runningService != this)) {
                return;
            }
            wasSystemDpi = (tunEstablished || appProfileAttached) && "colgram-system-dpi".equals(profilePath);
            wasSubscription = subscriptionTunActive
                    || (profilePath != null
                            && !"colgram-system-dpi".equals(profilePath)
                            && !"colgram-call-socks".equals(profilePath)
                            && !"colgram-call-dpi".equals(profilePath));
            subscriptionTunActive = false;
            tunEstablished = false;
            tunHasIpv6 = false;
            syncPhysicalIpv6ToDohResolver(null);
            cancelPendingIpv6SyncLocked();
            cancelPendingPhysicalLossLocked();
            physicalNetworkObserved = false;
            lastPhysicalNetworkHandle = -1L;
            lastPhysicalCellular = false;
            if ("colgram-system-dpi".equals(profilePath)) {
                clearActiveSystemDpiVpnViaCore();
            }
            // Close the TUN descriptor FIRST so Android drops VPN routing immediately and
            // unblocks any libbox goroutine stuck reading the TUN before closeService() runs.
            if (platform != null) {
                try { platform.setPhysicalNetworkListener(null); } catch (Throwable ignored) {}
                try { platform.setConfigurator(null); } catch (Throwable ignored) {}
                try { platform.closeTun(); } catch (Throwable ignored) {}
                try { platform.closeDefaultInterfaceMonitor(null); } catch (Throwable ignored) {}
                platform = null;
            }
            if (localBaseUplink != null) {
                try { localBaseUplink.close(); } catch (Exception ignored) {}
                localBaseUplink = null;
            }
            if (appProfile != null) {
                try { appProfile.close(); } catch (Throwable ignored) {}
                appProfile = null;
            }
            appProfileAttached = false;
            serverToClose = server;
            server = null;
            stopForegroundSafe();
        }
        if (serverToClose != null) {
            Thread closer = new Thread(() -> {
                try {
                    serverToClose.closeService();
                } catch (Throwable ignored) {}
                try {
                    serverToClose.close();
                } catch (Throwable ignored) {}
            }, "colgram-libbox-close");
            closer.setDaemon(true);
            closer.setUncaughtExceptionHandler((th, ex) -> Log.w(TAG, "libbox closer error: " + ex));
            closer.start();
            // CG41 P0 #4: NEVER block Android's main thread (e.g. onDestroy()) waiting on closer.join()!
            boolean onMainThread = false;
            try {
                onMainThread = Looper.myLooper() == Looper.getMainLooper();
            } catch (Throwable ignored) {}
            if (waitForServerClose && !onMainThread) {
                try {
                    closer.join(SERVER_CLOSE_WAIT_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        invalidateSystemVpnCachesViaCore();
        notifyTunnelStoppedViaCore();
        if (wasSubscription) {
            notifySubscriptionVpnStateChangedViaCore(false);
        }
        if (wasSystemDpi && systemDpiTransitionEnded.compareAndSet(false, true)) {
            notifySystemDpiTransitionViaCore(false);
        }
    }

    @Override
    public void onTimeout(int startId) {
        handleFgsTimeout(startId, 0);
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        handleFgsTimeout(startId, fgsType);
    }

    private void handleFgsTimeout(int startId, int fgsType) {
        Log.w(TAG, "foreground service timeout (startId=" + startId + ", fgsType=" + fgsType + "); tearing down VPN cleanly");
        synchronized (ColgramVpnService.class) {
            lastErrorCode = "FGS_TIMEOUT";
        }
        forceStopAll(this);
        try {
            stopSelf(startId);
        } catch (Throwable ignored) {}
    }

    @Override
    public void onDestroy() {
        if (runningService == this) runningService = null;
        // CG41 P0 #4: Close libbox asynchronously — never call closer.join(1500) on the main thread!
        releaseResources(false);
        try {
            vpnExecutor.shutdownNow();
        } catch (Throwable ignored) {}
        try {
            teardownExecutor.shutdownNow();
        } catch (Throwable ignored) {}
        synchronized (ColgramVpnService.class) {
            if ("stopping".equals(controlState)) {
                controlState = "stopped";
                syncControlSnapshotLocked();
            } else if (!"failed".equals(controlState)) publishState("stopped");
        }
        super.onDestroy();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        // Never leave a zombie foreground notification if no active VPN is running;
        // if an active TUN is established, keep the user's VPN alive across recents swipe.
        boolean active;
        synchronized (ColgramVpnService.class) {
            active = hasLiveTunInternal() || "running".equals(controlState) || "starting".equals(controlState);
        }
        if (!active) {
            stopForegroundSafe();
            try { stopSelf(); } catch (Throwable ignored) {}
        }
    }

    @Override
    public void onRevoke() {
        revoked = true;
        // Clear activeSystemDpiVpn synchronously BEFORE queuing async teardown so outbound dials
        // never skip/misdetect system VPN state during the revoke->stop window.
        try {
            Class.forName("org.colgram.core.ColgramDpiBypass")
                    .getMethod("setActiveSystemDpiVpn", android.net.VpnService.class)
                    .invoke(null, (android.net.VpnService) null);
        } catch (Throwable ignored) {}
        invalidateSystemVpnCachesViaCore();
        persistSystemDpiEnabledViaCore(this, false);
        if (subscriptionTunActive
                || (profilePath != null
                        && !"colgram-system-dpi".equals(profilePath)
                        && !"colgram-call-socks".equals(profilePath)
                        && !"colgram-call-dpi".equals(profilePath))) {
            subscriptionTunActive = false;
            notifySubscriptionVpnStateChangedViaCore(false);
        }
        if ("colgram-system-dpi".equals(profilePath)
                && systemDpiTransitionEnded.compareAndSet(false, true)) {
            notifySystemDpiTransitionViaCore(false);
        }
        // The user revoked consent in system settings. Leaving a tunnel running after that would
        // be routing traffic the user has just said no to.
        markLastProfileInactive(this, true);
        Log.i(TAG, "consent revoked; taking the tunnel down");
        stopForegroundSafe();
        try { stop(this); } catch (Throwable ignored) {}
        super.onRevoke();
    }

    private void updateUnderlyingNetwork(android.net.Network physical) {
        if (!tunEstablished || !ownsControl()) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
            try {
                setUnderlyingNetworks(physical != null ? new android.net.Network[]{physical} : null);
            } catch (Throwable ignored) {}
        }
    }

    private static long networkHandleOf(android.net.Network network) {
        if (network == null) return -1L;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                return network.getNetworkHandle();
            } catch (Throwable ignored) {}
        }
        return network.hashCode();
    }

    private boolean isPhysicalNetworkCellular(android.net.Network physical) {
        if (physical == null) return false;
        try {
            android.net.ConnectivityManager cm = getSystemService(android.net.ConnectivityManager.class);
            if (cm == null) return false;
            android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(physical);
            // Match ColgramProxyManager metered Wi-Fi hotspot classification so VPN and proxy state never ping-pong.
            return caps != null
                    && (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)
                            || (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                                    && !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean cancelPendingPhysicalLossLocked() {
        if (pendingPhysicalLossTask != null) {
            main.removeCallbacks(pendingPhysicalLossTask);
            pendingPhysicalLossTask = null;
            return true;
        }
        return false;
    }

    private void handlePhysicalNetworkChanged(android.net.Network physical, boolean metered) {
        boolean hasNetwork = physical != null;
        if (!tunEstablished || !ownsControl()) {
            if (hasNetwork) {
                physicalNetworkObserved = true;
                lastPhysicalNetworkHandle = networkHandleOf(physical);
                lastPhysicalCellular = isPhysicalNetworkCellular(physical);
            }
            return;
        }
        boolean cancelledPendingLoss = false;
        if (hasNetwork) {
            synchronized (resourceLock) {
                cancelledPendingLoss = cancelPendingPhysicalLossLocked();
            }
        }
        long handle = hasNetwork ? networkHandleOf(physical) : -1L;
        boolean cellular = hasNetwork && isPhysicalNetworkCellular(physical);
        if (physicalNetworkObserved
                && !cancelledPendingLoss
                && handle == lastPhysicalNetworkHandle
                && (!hasNetwork || cellular == lastPhysicalCellular)) {
            return;
        }
        if (hasNetwork) {
            updateUnderlyingNetwork(physical);
            Boolean physV6 = probePhysicalIpv6ViaActiveNetwork(null, physical);
            if (physV6 != null) {
                syncPhysicalIpv6ToDohResolver(physV6);
            }
        }
        if (!physicalNetworkObserved) {
            physicalNetworkObserved = true;
            lastPhysicalNetworkHandle = handle;
            lastPhysicalCellular = cellular;
            if (!hasNetwork) {
                updateUnderlyingNetwork(null);
            }
            return;
        }
        if (!hasNetwork) {
            // CG36: Debounce brief carrier/Wi-Fi handoff null-network blips (200-800ms) so live
            // YouTube/Discord/Telegram bypass sessions do not drop mid-handover ("отвал обходника").
            final long scheduledGen = generation;
            final boolean wasCell = lastPhysicalCellular;
            synchronized (resourceLock) {
                cancelPendingPhysicalLossLocked();
                Runnable lossTask = () -> {
                    synchronized (resourceLock) {
                        pendingPhysicalLossTask = null;
                    }
                    if (!tunEstablished || !ownsControl() || generation != scheduledGen) return;
                    lastPhysicalNetworkHandle = -1L;
                    updateUnderlyingNetwork(null);
                    try {
                        Class<?> pm = Class.forName("org.colgram.core.ColgramProxyManager");
                        pm.getMethod("onVpnPhysicalNetworkChanged", boolean.class, boolean.class)
                                .invoke(null, wasCell, false);
                    } catch (Throwable ignored) {}
                };
                pendingPhysicalLossTask = lossTask;
                main.postDelayed(lossTask, PHYSICAL_LOSS_DEBOUNCE_MS);
            }
            return;
        }
        lastPhysicalNetworkHandle = handle;
        lastPhysicalCellular = cellular;
        updateNetworkWinnerFingerprintViaCore(physical, cellular);
        try {
            Class<?> pm = Class.forName("org.colgram.core.ColgramProxyManager");
            pm.getMethod("onVpnPhysicalNetworkChanged", boolean.class, boolean.class)
                    .invoke(null, cellular, true);
        } catch (Throwable ignored) {}
        if ("colgram-system-dpi".equals(profilePath)) {
            syncSystemDpiIpv6State();
        }
    }

    private void updateNetworkWinnerFingerprintViaCore(android.net.Network physical, boolean cellular) {
        if (physical == null) return;
        try {
            android.net.ConnectivityManager cm = getSystemService(android.net.ConnectivityManager.class);
            android.net.LinkProperties lp = cm != null ? cm.getLinkProperties(physical) : null;
            String iface = lp != null && lp.getInterfaceName() != null ? lp.getInterfaceName() : "";
            String linkTok = String.valueOf(networkHandleOf(physical));
            Class<?> cacheCls = Class.forName("org.colgram.core.ColgramNetworkWinnerCache");
            String fp = (String) cacheCls.getMethod("buildFingerprint",
                    boolean.class, boolean.class, String.class, String.class)
                    .invoke(null, cellular, false, iface, linkTok);
            cacheCls.getMethod("setActiveFingerprint", String.class).invoke(null, fp);
        } catch (Throwable ignored) {}
    }

    /** True when whole-device system-dpi zero-lag NetPulse-parity mode is active. */
    public static synchronized boolean isNetPulseZeroLagActive() {
        return "colgram-system-dpi".equals(controlProfile) && hasLiveTun();
    }

    /**
     * Stock and third-party Telegram Android clients that MUST stay routed through Colgram's
     * system-wide bypass TUN so their raw MTProto2 / Obfuscated2 / FakeTLS connections to Telegram
     * DC CIDRs are transparently tunneled via Colgram's local MTProto-WSS bridge instead of getting
     * blackholed directly on RU TSPU.
     */
    public static boolean isStockTelegramClientPackage(String packageName) {
        if (packageName == null || packageName.isEmpty()) return false;
        String pkg = packageName.trim();
        return "org.telegram.messenger".equals(pkg)
                || "org.telegram.messenger.web".equals(pkg)
                || "org.telegram.messenger.beta".equals(pkg)
                || "org.telegram.plus".equals(pkg)
                || "org.thunderdog.challegram".equals(pkg)
                || "tw.nekomimi.nekogram".equals(pkg)
                || "nekox.messenger".equals(pkg)
                || "com.radolyn.ayugram".equals(pkg)
                || "uz.unnarsx.cherrygram".equals(pkg)
                || "app.nicegram".equals(pkg)
                || "xyz.nextalone.nagram".equals(pkg)
                || "org.telegram.BifToGram".equals(pkg)
                || "org.vidogram.messenger".equals(pkg)
                || pkg.startsWith("org.telegram.messenger.");
    }

    /**
     * In whole-device system-dpi mode, ONLY Colgram's own package ({@code ownPackage}) is
     * disallowed to prevent a VPN routing loop; stock/third-party Telegram clients stay INCLUDED
     * so their Telegram DC traffic routes transparently into Colgram's local MTProto-WSS bridge.
     */
    public static boolean shouldExcludePackageInSystemDpi(String ownPackage, String candidatePackage) {
        return shouldExcludePackageInSystemDpi(ownPackage, candidatePackage, false);
    }

    public static boolean shouldExcludePackageInSystemDpi(String ownPackage, String candidatePackage,
                                                          boolean excludeStockTelegram) {
        if (candidatePackage == null || candidatePackage.isEmpty()) return false;
        if (ownPackage != null && ownPackage.equals(candidatePackage)) return true;
        if (excludeStockTelegram && "org.telegram.messenger".equals(candidatePackage)) return true;
        return false;
    }

    /** Builds a synthetic <0.2ms QUIC Version Negotiation / ICMP Port Unreachable TUN reply via core. */
    public static byte[] buildSyntheticQuicRejectForTun(byte[] outboundIpPacket, int len) {
        try {
            Object res = Class.forName("org.colgram.core.ColgramQuicRejector")
                    .getMethod("buildSyntheticTunRejectPacket", byte[].class, int.class)
                    .invoke(null, outboundIpPacket, len);
            return (res instanceof byte[]) ? (byte[]) res : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void cancelPendingIpv6SyncLocked() {
        if (pendingIpv6SyncTask != null) {
            main.removeCallbacks(pendingIpv6SyncTask);
            pendingIpv6SyncTask = null;
        }
        pendingIpv6Target = null;
    }

    private void syncSystemDpiIpv6State() {
        try {
            vpnExecutor.execute(() -> {
                if (server == null || revoked || !ownsControl() || !"colgram-system-dpi".equals(profilePath)
                        || hasActiveExternalVpn()) return;
                try {
                    Boolean activeV6 = probePhysicalIpv6ViaActiveNetwork(null, null);
                    if (activeV6 == null) {
                        return;
                    }
                    syncPhysicalIpv6ToDohResolver(activeV6);
                    final boolean hasIpv6 = activeV6.booleanValue();
                    if (hasIpv6 == tunHasIpv6) {
                        synchronized (resourceLock) {
                            cancelPendingIpv6SyncLocked();
                        }
                        Class.forName("org.colgram.core.ColgramDpiBypass")
                                .getMethod("updateSystemDpiIpv6", boolean.class)
                                .invoke(null, hasIpv6);
                        return;
                    }
                    // Debounce transient IPv6 Router Advertisement flaps (>= 5s stable state change)
                    // so live TUN sessions are not reset by brief carrier/Wi-Fi RA churn.
                    synchronized (resourceLock) {
                        if (pendingIpv6Target != null && pendingIpv6Target.booleanValue() == hasIpv6
                                && pendingIpv6SyncTask != null) {
                            return;
                        }
                        cancelPendingIpv6SyncLocked();
                        final long scheduledGen = generation;
                        pendingIpv6Target = hasIpv6;
                        Runnable verifyAndReload = () -> {
                            try {
                                vpnExecutor.execute(() -> applyDebouncedSystemDpiIpv6(hasIpv6, scheduledGen));
                            } catch (Throwable ignored) {}
                        };
                        pendingIpv6SyncTask = verifyAndReload;
                        main.postDelayed(verifyAndReload, SYSTEM_DPI_IPV6_DEBOUNCE_MS);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "system-dpi IPv6 probe failed: " + t.getClass().getSimpleName());
                }
            });
        } catch (Throwable ignored) {}
    }

    private void applyDebouncedSystemDpiIpv6(boolean expectedIpv6, long expectedGen) {
        synchronized (resourceLock) {
            pendingIpv6SyncTask = null;
            pendingIpv6Target = null;
        }
        final CommandServer activeServer = server;
        if (activeServer == null || revoked || !ownsControl() || generation != expectedGen
                || !"running".equals(controlSnapshot.state)
                || !"colgram-system-dpi".equals(profilePath)
                || !hasLiveTunInternal() || hasActiveExternalVpn()) {
            return;
        }
        try {
            // Re-verify reachability on the active physical network only so spurious RA flaps
            // or standby interface churn never tear down colgram0 via startOrReloadService.
            Boolean actualPhysicalV6 = probePhysicalIpv6ViaActiveNetwork(null, null);
            if (actualPhysicalV6 == null) {
                return;
            }
            syncPhysicalIpv6ToDohResolver(actualPhysicalV6);
            boolean stableIpv6 = actualPhysicalV6.booleanValue();
            if (stableIpv6 != expectedIpv6 || stableIpv6 == tunHasIpv6) {
                return;
            }
            final String updatedConfig = (String) Class.forName("org.colgram.core.ColgramDpiBypass")
                    .getMethod("currentSystemDpiConfig", boolean.class)
                    .invoke(null, stableIpv6);
            if (updatedConfig != null && !updatedConfig.isEmpty()) {
                if (server != activeServer || revoked || !ownsControl() || generation != expectedGen
                        || !"running".equals(controlSnapshot.state)
                        || !"colgram-system-dpi".equals(profilePath)
                        || !hasLiveTunInternal() || hasActiveExternalVpn()) {
                    return;
                }
                reloadingOwnTun = true;
                try {
                    activeServer.startOrReloadService(updatedConfig, new io.nekohasekai.libbox.OverrideOptions());
                } finally {
                    reloadingOwnTun = false;
                }
                if (revoked || !ownsControl() || generation != expectedGen) {
                    return;
                }
                ColgramPlatformInterface reloadedPlatform = platform;
                if (reloadedPlatform != null && reloadedPlatform.currentTun() == null) {
                    tunEstablished = false;
                }
                if (!hasLiveTunInternal()) {
                    throw new IllegalStateException("TUN_ESTABLISH_FAILED");
                }
                tunHasIpv6 = stableIpv6;
                Class.forName("org.colgram.core.ColgramDpiBypass")
                        .getMethod("updateSystemDpiIpv6", boolean.class)
                        .invoke(null, stableIpv6);
            }
        } catch (Throwable t) {
            // CG36: Never kill a working System-Wide Bypass VPN because an optional IPv6 reload
            // hiccuped on carrier RA churn ("отвал обходника частенько"). Keep existing live TUN
            // or recover cleanly onto IPv4-only config before giving up!
            Log.w(TAG, "system-dpi IPv6 reload failed (keeping/recovering IPv4 tunnel): "
                    + sanitizeThrowableSummary(t));
            if (!revoked && ownsControl() && generation == expectedGen) {
                String recordedErr;
                synchronized (ColgramVpnService.class) {
                    recordedErr = lastErrorCode;
                }
                if ("VPN_REVOKED_OR_EXTERNAL".equals(recordedErr) || hasActiveExternalVpn()) {
                    Log.i(TAG, "system-dpi IPv6 reload aborted: consent revoked or external VPN active");
                    synchronized (ColgramVpnService.class) {
                        lastErrorCode = "VPN_REVOKED_OR_EXTERNAL";
                    }
                    stop(ColgramVpnService.this);
                    return;
                }
                if (hasLiveTunInternal()) {
                    return;
                }
                final CommandServer fallbackServer = server;
                if (expectedIpv6 && fallbackServer != null && !revoked && !hasActiveExternalVpn()) {
                    try {
                        String v4Fallback = (String) Class.forName("org.colgram.core.ColgramDpiBypass")
                                .getMethod("currentSystemDpiConfig", boolean.class)
                                .invoke(null, false);
                        if (v4Fallback != null && !v4Fallback.isEmpty()
                                && !revoked && ownsControl() && generation == expectedGen
                                && !hasActiveExternalVpn()) {
                            reloadingOwnTun = true;
                            try {
                                fallbackServer.startOrReloadService(v4Fallback, new io.nekohasekai.libbox.OverrideOptions());
                            } finally {
                                reloadingOwnTun = false;
                            }
                            ColgramPlatformInterface fallbackPlatform = platform;
                            if (fallbackPlatform != null && fallbackPlatform.currentTun() == null) {
                                tunEstablished = false;
                            }
                            if (!revoked && ownsControl() && generation == expectedGen && hasLiveTunInternal()) {
                                tunHasIpv6 = false;
                                Class.forName("org.colgram.core.ColgramDpiBypass")
                                        .getMethod("updateSystemDpiIpv6", boolean.class)
                                        .invoke(null, false);
                                Log.i(TAG, "system-dpi IPv6 reload recovered onto IPv4-only TUN");
                                return;
                            }
                        }
                    } catch (Throwable fallbackErr) {
                        Log.e(TAG, "system-dpi IPv4 fallback reload also failed: "
                                + sanitizeThrowableSummary(fallbackErr));
                    }
                }
                synchronized (ColgramVpnService.class) {
                    lastErrorCode = "VPN_IPV6_RELOAD_FAILED";
                }
                publishState("failed");
                releaseResources(true, expectedGen);
                try {
                    new ColgramNotification(this).fail("Сбой переключения сети IPv6. Включите обход снова.");
                } catch (Throwable ignored) {}
                stopSelf();
            }
        }
    }

    private static void clearActiveSystemDpiVpnViaCore() {
        try {
            Class.forName("org.colgram.core.ColgramDpiBypass")
                    .getMethod("setActiveSystemDpiVpn", android.net.VpnService.class)
                    .invoke(null, (android.net.VpnService) null);
        } catch (Throwable ignored) {}
    }

    private static void closeActiveSystemDpiListenerViaCore() {
        try {
            Class.forName("org.colgram.core.ColgramDpiBypass")
                    .getMethod("closeActiveSystemDpiListener")
                    .invoke(null);
        } catch (Throwable ignored) {}
    }

    private static void persistSystemDpiEnabledViaCore(Context context, boolean enabled) {
        if (context == null) return;
        try {
            Context app = context.getApplicationContext();
            Class<?> cfg = Class.forName("org.colgram.core.ColgramConfig");
            cfg.getMethod("init", Context.class).invoke(null, app != null ? app : context);
            cfg.getMethod("setSystemDpiVpnEnabled", boolean.class).invoke(null, enabled);
        } catch (Throwable ignored) {}
    }

    private static void syncPhysicalIpv6ToDohResolver(Boolean hasGlobalV6) {
        try {
            if (!dohSetPhysicalIpv6LookedUp) {
                dohSetPhysicalIpv6LookedUp = true;
                Class<?> doh = Class.forName("org.colgram.core.ColgramDohResolver");
                dohSetPhysicalIpv6Method = doh.getMethod("setActivePhysicalNetworkIpv6", Boolean.class);
            }
            if (dohSetPhysicalIpv6Method != null) {
                dohSetPhysicalIpv6Method.invoke(null, hasGlobalV6);
            }
        } catch (Throwable ignored) {}
    }

    private static void notifyTunnelStoppedViaCore() {
        try {
            Class.forName("org.colgram.core.ColgramCallSocksTunnel")
                    .getMethod("markStopped")
                    .invoke(null);
        } catch (Throwable ignored) {}
    }

    private Boolean probePhysicalIpv6ViaActiveNetwork(android.net.ConnectivityManager cm,
                                                     android.net.Network physical) {
        if (cm == null) cm = getSystemService(android.net.ConnectivityManager.class);
        android.net.Network target = physical != null ? physical
                : (platform != null ? platform.currentPhysicalNetwork() : null);
        if (target == null && cm != null) target = findBestPhysicalNetwork(cm);
        if (cm == null || target == null) return null;
        try {
            android.net.LinkProperties lp = cm.getLinkProperties(target);
            if (!hasGlobalRoutableIpv6(lp)) {
                return Boolean.FALSE;
            }
            return Boolean.valueOf(ColgramPlatformInterface.probeGlobalIpv6ReachableCached(target, this));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean hasGlobalRoutableIpv6(android.net.LinkProperties lp) {
        if (lp == null) return false;
        boolean hasGlobalAddr = false;
        java.util.List<android.net.LinkAddress> linkAddresses = lp.getLinkAddresses();
        if (linkAddresses != null) {
            for (android.net.LinkAddress la : linkAddresses) {
                java.net.InetAddress addr = la != null ? la.getAddress() : null;
                if (addr instanceof java.net.Inet6Address && isGlobalUnicastIpv6(addr)) {
                    hasGlobalAddr = true;
                    break;
                }
            }
        }
        if (!hasGlobalAddr) return false;
        java.util.List<android.net.RouteInfo> routes = lp.getRoutes();
        if (routes != null) {
            for (android.net.RouteInfo route : routes) {
                if (route == null) continue;
                android.net.IpPrefix dst = route.getDestination();
                java.net.InetAddress dstAddr = dst != null ? dst.getAddress() : null;
                if (dstAddr instanceof java.net.Inet6Address
                        && (route.isDefaultRoute() || dst.getPrefixLength() == 0)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isGlobalUnicastIpv6(java.net.InetAddress addr) {
        if (!(addr instanceof java.net.Inet6Address)) return false;
        if (addr.isAnyLocalAddress() || addr.isLoopbackAddress() || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress() || addr.isMulticastAddress()) {
            return false;
        }
        byte[] raw = addr.getAddress();
        if (raw == null || raw.length != 16) return false;
        return (raw[0] & 0xE0) == 0x20;
    }

    private static void invalidateSystemVpnCachesViaCore() {
        try {
            Class.forName("org.colgram.core.ColgramDpiBypass")
                    .getMethod("invalidateOverlayVpnCache")
                    .invoke(null);
        } catch (Throwable ignored) {}
        try {
            Class.forName("org.colgram.core.ColgramProxyManager")
                    .getMethod("invalidateSystemVpnCache")
                    .invoke(null);
        } catch (Throwable ignored) {}
    }

    private static void notifySystemDpiTransitionViaCore(boolean active) {
        try {
            Class.forName("org.colgram.core.ColgramProxyManager")
                    .getMethod("onSystemDpiTransition", boolean.class)
                    .invoke(null, active);
        } catch (Throwable ignored) {}
    }

    private void notifySubscriptionVpnStateChangedViaCore(boolean active) {
        try {
            Class.forName("org.colgram.core.ColgramProxyManager")
                    .getMethod("onSubscriptionVpnStateChanged", Context.class, boolean.class)
                    .invoke(null, getApplicationContext(), active);
        } catch (Throwable ignored) {}
    }

    private static android.net.Network findBestPhysicalNetwork(android.net.ConnectivityManager cm) {
        if (cm == null) return null;
        try {
            android.net.Network active = cm.getActiveNetwork();
            if (active != null) {
                android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                if (caps != null
                        && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    return active;
                }
            }
            android.net.Network[] all = cm.getAllNetworks();
            if (all == null) return null;
            android.net.Network best = null;
            int bestScore = Integer.MIN_VALUE;
            for (android.net.Network net : all) {
                if (net == null) continue;
                android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                if (caps == null
                        || !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        || !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    continue;
                }
                android.net.LinkProperties lp = cm.getLinkProperties(net);
                boolean nonCaptive = !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
                boolean hasUsableLink = lp != null
                        && lp.getLinkAddresses() != null && !lp.getLinkAddresses().isEmpty()
                        && lp.getRoutes() != null && !lp.getRoutes().isEmpty();
                boolean validated = caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                boolean probeReachable = !validated && nonCaptive && hasUsableLink
                        && (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                                || caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET))
                        && runningService != null
                        && runningService.platform != null
                        && runningService.platform.isNetworkReachableHint(net);
                int score = 0;
                if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) {
                    score += (nonCaptive && hasUsableLink) ? 300 : 50;
                } else if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)) {
                    score += (nonCaptive && hasUsableLink) ? 250 : 40;
                } else if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) {
                    score += 100;
                } else {
                    score += 25;
                }
                if (validated || probeReachable) {
                    score += 2000;
                }
                if (score > bestScore) {
                    bestScore = score;
                    best = net;
                }
            }
            return best;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isPhysicalNetworkMetered(android.net.ConnectivityManager cm,
                                                    android.net.Network physical) {
        if (cm == null) return false;
        try {
            android.net.Network target = physical != null ? physical : findBestPhysicalNetwork(cm);
            if (target != null) {
                android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(target);
                if (caps != null) {
                    return !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
                }
            }
            android.net.Network active = cm.getActiveNetwork();
            if (active != null) {
                android.net.NetworkCapabilities activeCaps = cm.getNetworkCapabilities(active);
                if (activeCaps != null && !activeCaps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                    return cm.isActiveNetworkMetered();
                }
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    // ---- what the engine asks for --------------------------------------------------------

    @Override
    public ParcelFileDescriptor open(TunOptions options) {
        if (options == null || revoked || !ownsControl()) return null;
        invalidateSystemVpnCachesViaCore();
        final boolean systemDpi = "colgram-system-dpi".equals(profilePath);
        final boolean appOnly = appProfile != null && !systemDpi;
        android.net.ConnectivityManager cm = getSystemService(android.net.ConnectivityManager.class);
        android.net.Network physical = platform != null ? platform.currentPhysicalNetwork() : null;
        if (physical == null && cm != null) physical = findBestPhysicalNetwork(cm);
        Boolean physicalIpv6 = probePhysicalIpv6ViaActiveNetwork(cm, physical);
        if (physicalIpv6 != null) {
            syncPhysicalIpv6ToDohResolver(physicalIpv6);
        }
        Builder builder = new Builder();
        builder.setSession(systemDpi ? "Colgram · Локальный обход" : (appOnly ? "Colgram · звонки" : "Colgram"));
        int mtu = options.getMTU() > 0 ? options.getMTU() : 1280;
        builder.setMtu(mtu);
        builder.setBlocking(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                builder.setMetered(isPhysicalNetworkMetered(cm, physical));
            } catch (Throwable ignored) {}
        }

        final java.util.List<String> v4TunCidrs = new java.util.ArrayList<>();
        for (RoutePrefix prefix : drain(options.getInet4Address())) {
            if (prefix == null || prefix.address() == null || prefix.prefix() < 0) continue;
            java.net.InetAddress address;
            try {
                address = java.net.InetAddress.getByName(prefix.address());
            } catch (Exception unparseable) {
                // One bad prefix in a profile must not cost the user the whole tunnel.
                Log.i(TAG, "skipping unparseable address " + prefix.address());
                continue;
            }
            int mask = prefix.prefix();
            if (address instanceof java.net.Inet4Address) {
                String hostIp = address.getHostAddress();
                builder.addAddress(hostIp, mask);
                if (mask >= 0 && mask <= 32) {
                    String masked = maskSubnetAddress(address, mask);
                    if (masked != null) {
                        v4TunCidrs.add(masked + "/" + mask);
                    }
                }
            }
        }
        final java.util.List<String> v6TunCidrs = new java.util.ArrayList<>();
        for (RoutePrefix prefix : drain(options.getInet6Address())) {
            if (prefix == null || prefix.address() == null || prefix.prefix() < 0) continue;
            java.net.InetAddress address;
            try {
                address = java.net.InetAddress.getByName(prefix.address());
            } catch (Exception unparseable) {
                Log.i(TAG, "skipping unparseable address " + prefix.address());
                continue;
            }
            int mask = prefix.prefix();
            if (address instanceof java.net.Inet6Address) {
                builder.addAddress(address.getHostAddress(), mask);
                if (mask >= 0 && mask <= 128) {
                    String masked = maskSubnetAddress(address, mask);
                    if (masked != null) {
                        v6TunCidrs.add(masked + "/" + mask);
                    }
                }
            }
        }
        List<RoutePrefix> v4Routes = drain(options.getInet4RouteAddress());
        List<RoutePrefix> v6Routes = drain(options.getInet6RouteAddress());
        List<RoutePrefix> v4Excludes = drain(options.getInet4RouteExcludeAddress());
        List<RoutePrefix> v6Excludes = drain(options.getInet6RouteExcludeAddress());
        List<String> dnsServers = drainStrings(options.getDNSServerAddress());
        java.util.List<String> v4DnsIps = new java.util.ArrayList<>();
        java.util.List<String> v6DnsIps = new java.util.ArrayList<>();
        for (String dns : dnsServers) {
            if (dns == null) continue;
            String trimmed = dns.trim();
            if (trimmed.isEmpty()) continue;
            if (isIpv4Literal(trimmed)) {
                v4DnsIps.add(trimmed);
            } else if (trimmed.indexOf(':') >= 0) {
                try {
                    java.net.InetAddress v6 = java.net.InetAddress.getByName(trimmed);
                    if (v6 instanceof java.net.Inet6Address) {
                        v6DnsIps.add(v6.getHostAddress());
                    }
                } catch (Exception ignored) {}
            }
        }
        final boolean hasIpv6Routes = !v6Routes.isEmpty();
        // ALWAYS install 0.0.0.0/0 (and ::/0 when IPv6 dual-stack is enabled) so AOSP Vpn.java
        // never strips NET_CAPABILITY_INTERNET (RouteInfo.isIPv4Default requires prefix length 0).
        for (RoutePrefix prefix : v4Routes) {
            if (prefix == null || prefix.address() == null) continue;
            builder.addRoute(prefix.address(), prefix.prefix());
        }
        if (systemDpi && !containsFullIpv4Route(v4Routes)) {
            builder.addRoute("0.0.0.0", 0);
        }
        if (Build.VERSION.SDK_INT < 33) {
            if (!v4Excludes.isEmpty()) {
                Log.i(TAG, "API < 33: keeping 0.0.0.0/0 default route; private LAN routes handled via direct rule");
            }
        } else if (!v4Excludes.isEmpty()) {
            List<String> v4ExclCidrs = new java.util.ArrayList<>(v4Excludes.size());
            for (RoutePrefix ex : v4Excludes) {
                if (ex == null || ex.address() == null || ex.prefix() < 0 || ex.prefix() > 32) continue;
                v4ExclCidrs.add(ex.address() + "/" + ex.prefix());
            }
            List<String> v4KeepCidrs = new java.util.ArrayList<>(v4TunCidrs.size() + v4DnsIps.size());
            v4KeepCidrs.addAll(v4TunCidrs);
            for (String dnsIp : v4DnsIps) {
                v4KeepCidrs.add(dnsIp + "/32");
            }
            List<String> disjointV4Excludes = subtractIpv4CidrsViaCore(v4ExclCidrs, v4KeepCidrs);
            if (disjointV4Excludes != null) {
                int applied = 0;
                for (String cidr : disjointV4Excludes) {
                    if (excludeCidrRoute(builder, cidr)) applied++;
                }
                Log.i(TAG, "excluded " + applied + " disjoint IPv4 CIDRs while preserving TUN/DNS routes");
            } else {
                for (RoutePrefix prefix : v4Excludes) {
                    if (prefix == null || prefix.address() == null) continue;
                    excludeRoute(builder, prefix);
                }
                for (String tunCidr : v4TunCidrs) {
                    addCidrRoute(builder, tunCidr);
                }
            }
            for (String dnsIp : v4DnsIps) {
                builder.addRoute(dnsIp, 32);
            }
        }
        for (RoutePrefix prefix : v6Routes) {
            if (prefix == null || prefix.address() == null) continue;
            builder.addRoute(prefix.address(), prefix.prefix());
        }
        if (Build.VERSION.SDK_INT >= 33 && !v6Excludes.isEmpty()) {
            List<String> v6ExclCidrs = new java.util.ArrayList<>(v6Excludes.size());
            for (RoutePrefix ex : v6Excludes) {
                if (ex == null || ex.address() == null || ex.prefix() < 0 || ex.prefix() > 128) continue;
                v6ExclCidrs.add(ex.address() + "/" + ex.prefix());
            }
            List<String> v6KeepCidrs = new java.util.ArrayList<>(v6TunCidrs.size() + v6DnsIps.size());
            v6KeepCidrs.addAll(v6TunCidrs);
            for (String dnsIp : v6DnsIps) {
                v6KeepCidrs.add(dnsIp + "/128");
            }
            List<String> disjointV6Excludes = subtractIpv6CidrsViaCore(v6ExclCidrs, v6KeepCidrs);
            if (disjointV6Excludes != null) {
                int applied = 0;
                for (String cidr : disjointV6Excludes) {
                    if (excludeCidrRoute(builder, cidr)) applied++;
                }
                Log.i(TAG, "excluded " + applied + " disjoint IPv6 CIDRs while preserving TUN/DNS routes");
            } else {
                for (RoutePrefix prefix : v6Excludes) {
                    if (prefix == null || prefix.address() == null) continue;
                    excludeRoute(builder, prefix);
                }
                if (hasIpv6Routes) {
                    for (String tunCidr : v6TunCidrs) {
                        addCidrRoute(builder, tunCidr);
                    }
                }
            }
            if (hasIpv6Routes) {
                for (String dnsIp : v6DnsIps) {
                    builder.addRoute(dnsIp, 128);
                }
            }
        }
        for (String server : dnsServers) {
            if (server != null && !server.isEmpty()) builder.addDnsServer(server);
        }
        try {
            if (appOnly) {
                // Refuse startup if Android does not accept the scope; never fail open
                // into a whole-device VPN or trust includes from the JSON.
                builder.addAllowedApplication(getPackageName());
            } else {
                boolean excludeStockTg = isExcludeStockTelegramFromVpnViaCore(this);
                if (systemDpi) {
                    applyPackage(builder, getPackageName(), false);
                }
                if (excludeStockTg) {
                    try {
                        builder.addDisallowedApplication("org.telegram.messenger");
                        Log.i(TAG, "excluded org.telegram.messenger from VPN per user setting");
                    } catch (android.content.pm.PackageManager.NameNotFoundException ignored) {}
                }
                for (String name : drainStrings(options.getExcludePackage())) {
                    if (systemDpi && !shouldExcludePackageInSystemDpi(getPackageName(), name, excludeStockTg)) {
                        continue;
                    }
                    applyPackage(builder, name, false);
                }
                for (String name : drainStrings(options.getIncludePackage())) {
                    if (excludeStockTg && "org.telegram.messenger".equals(name)) {
                        continue;
                    }
                    applyPackage(builder, name, true);
                }
            }
            boolean isRevoked = revoked;
            if (isRevoked || hasActiveExternalVpn()) {
                Log.i(TAG, "aborting establish(): VPN consent revoked or external VPN active");
                boolean callOnly = "colgram-call-socks".equals(profilePath)
                        || "colgram-call-dpi".equals(profilePath);
                if (!callOnly) {
                    markLastProfileInactive(this, true);
                }
                if ("colgram-system-dpi".equals(profilePath) || isRevoked) {
                    persistSystemDpiEnabledViaCore(this, false);
                }
                synchronized (ColgramVpnService.class) {
                    lastErrorCode = "VPN_REVOKED_OR_EXTERNAL";
                }
                return null;
            }
            ParcelFileDescriptor descriptor = builder.establish();
            if (descriptor == null) {
                synchronized (ColgramVpnService.class) {
                    lastErrorCode = "TUN_ESTABLISH_FAILED";
                }
                Log.e(TAG, "establish() returned no descriptor");
            } else {
                if (revoked || !ownsControl()) {
                    descriptor.close();
                    return null;
                }
                tunEstablished = true;
                tunHasIpv6 = hasIpv6Routes;
                if (systemDpi) {
                    systemDpiTransitionEnded.set(false);
                } else if (!appOnly) {
                    subscriptionTunActive = true;
                    notifySubscriptionVpnStateChangedViaCore(true);
                }
                if (physical != null) {
                    physicalNetworkObserved = true;
                    lastPhysicalNetworkHandle = networkHandleOf(physical);
                    lastPhysicalCellular = isPhysicalNetworkCellular(physical);
                }
                updateUnderlyingNetwork(physical);
                // Defer attach() (activeSystemDpiVpn + localDns prewarm) until AFTER builder.establish()
                // succeeds so VpnService.protect(fd) is already authorized in netd/FwmarkServer.
                AppProfile currentAppProfile = appProfile;
                if (currentAppProfile != null && currentAppProfile.attach != null && !appProfileAttached) {
                    appProfileAttached = true;
                    currentAppProfile.attach.accept(this);
                }
                invalidateSystemVpnCachesViaCore();
                // The descriptor existing and the interface existing are different facts, and only
                // the second one is a tunnel. Measured on the device: the tunnel started with no
                // error, and no tun interface existed afterwards - not colgram0, not tun0, nothing.
                // So the outcome is stated here rather than left to be inferred from the absence of
                // a later error, because a silent tun is the whole failure mode this exists to end.
                Log.i(TAG, "establish() returned a descriptor, fd "
                        + descriptor.getFd());
            }
            return descriptor;
        } catch (Throwable t) {
            Log.e(TAG, "establish failed", t);
            return null;
        }
    }

    private void applyPackage(Builder builder, String name, boolean include) {
        if (name == null || name.isEmpty()) return;
        try {
            if (include) {
                builder.addAllowedApplication(name);
            } else {
                builder.addDisallowedApplication(name);
            }
        } catch (Throwable t) {
            // A package that was uninstalled between the profile being written and the tunnel
            // starting is not a reason to refuse the whole tunnel.
            Log.i(TAG, "cannot apply " + name + ": " + t.getClass().getSimpleName());
        }
    }

    /**
     * One route the tunnel must not capture.
     *
     * <p>{@code Builder.excludeRoute(IpPrefix)} takes an {@code IpPrefix} rather than a
     * (String, int) pair, so the prefix is built here. A failure is logged and skipped rather than
     * fatal: an exclusion the platform refuses costs this tunnel its endpoint, and a tunnel that
     * refuses to start costs the user everything. Either way it is said out loud, because the
     * alternative is a tunnel that looks up and carries nothing.
     */
    private static void addCidrRoute(Builder builder, String cidr) {
        if (builder == null || cidr == null) return;
        int slash = cidr.indexOf('/');
        if (slash <= 0 || slash + 1 >= cidr.length()) return;
        try {
            builder.addRoute(cidr.substring(0, slash), Integer.parseInt(cidr.substring(slash + 1)));
        } catch (Throwable ignored) {}
    }

    private static String maskSubnetAddress(java.net.InetAddress address, int prefix) {
        if (address == null || prefix < 0) return null;
        byte[] bytes = address.getAddress();
        if (prefix > bytes.length * 8) return null;
        byte[] masked = bytes.clone();
        int fullBytes = prefix / 8;
        int remBits = prefix % 8;
        if (fullBytes < masked.length) {
            if (remBits > 0) {
                int maskByte = (0xFF << (8 - remBits)) & 0xFF;
                masked[fullBytes] = (byte) (masked[fullBytes] & maskByte);
                fullBytes++;
            }
            for (int i = fullBytes; i < masked.length; i++) {
                masked[i] = 0;
            }
        }
        try {
            return java.net.InetAddress.getByAddress(masked).getHostAddress();
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean isFullIpv4Route(RoutePrefix prefix) {
        return prefix != null && "0.0.0.0".equals(prefix.address()) && prefix.prefix() == 0;
    }

    private static boolean containsFullIpv4Route(List<RoutePrefix> routes) {
        if (routes == null) return false;
        for (RoutePrefix p : routes) {
            if (isFullIpv4Route(p)) return true;
        }
        return false;
    }

    private static boolean isIpv4Literal(String host) {
        if (host == null) return false;
        String trimmed = host.trim();
        if (trimmed.isEmpty()) return false;
        String[] parts = trimmed.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3) return false;
            for (int i = 0; i < p.length(); i++) {
                char c = p.charAt(i);
                if (c < '0' || c > '9') return false;
            }
            if (Integer.parseInt(p) > 255) return false;
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private static List<String> subtractIpv4CidrsViaCore(
            List<String> excludeCidrs, List<String> keepCidrs) {
        try {
            Object res = Class.forName("org.colgram.core.ColgramProfileBuilder")
                    .getMethod("subtractIpv4Cidrs", List.class, List.class)
                    .invoke(null, excludeCidrs, keepCidrs);
            if (res instanceof List<?>) {
                return (List<String>) res;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    @SuppressWarnings("unchecked")
    private static List<String> subtractIpv6CidrsViaCore(
            List<String> excludeCidrs, List<String> keepCidrs) {
        try {
            Object res = Class.forName("org.colgram.core.ColgramProfileBuilder")
                    .getMethod("subtractIpv6Cidrs", List.class, List.class)
                    .invoke(null, excludeCidrs, keepCidrs);
            if (res instanceof List<?>) {
                return (List<String>) res;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean excludeCidrRoute(Builder builder, String cidr) {
        if (builder == null || cidr == null) return false;
        int slash = cidr.indexOf('/');
        if (slash <= 0 || slash + 1 >= cidr.length()) return false;
        try {
            java.net.InetAddress address = java.net.InetAddress.getByName(cidr.substring(0, slash));
            int prefixLen = Integer.parseInt(cidr.substring(slash + 1));
            builder.excludeRoute(new android.net.IpPrefix(address, prefixLen));
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "cannot exclude route " + cidr
                    + "; the tunnel will swallow its own handshake", t);
            return false;
        }
    }

    private static void excludeRoute(Builder builder, RoutePrefix prefix) {
        try {
            java.net.InetAddress address = java.net.InetAddress.getByName(prefix.address());
            builder.excludeRoute(new android.net.IpPrefix(address, prefix.prefix()));
            Log.i(TAG, "the endpoint " + prefix.address() + "/" + prefix.prefix()
                    + " stays off the tunnel, so the handshake has a way out");
        } catch (Throwable t) {
            Log.e(TAG, "cannot exclude route " + prefix.address() + "/" + prefix.prefix()
                    + "; the tunnel will swallow its own handshake", t);
        }
    }

    @Override
    public boolean hasWholeDeviceConsent() {
        return true;
    }

    @Override
    public boolean protectOutboundSocket(int fd) {
        if (fd < 0 || revoked || !ownsControl() || !hasLiveTunInternal()) {
            return false;
        }
        return protect(fd);
    }

    private static List<RoutePrefix> drain(RoutePrefixIterator iterator) {
        List<RoutePrefix> out = new java.util.ArrayList<>();
        if (iterator == null) return out;
        try {
            // No len() on this one, and it is a live view rather than a copy, so it is drained
            // until hasNext() says stop. A bound is still applied so a broken iterator that never
            // ends cannot hold the tunnel open forever.
            int guard = 0;
            while (iterator.hasNext() && guard++ < 256) {
                out.add(iterator.next());
            }
        } catch (Throwable ignored) {
            // A truncated iterator yields fewer routes, never a broken tunnel.
        }
        return out;
    }

    private static List<String> drainStrings(StringIterator iterator) {
        List<String> out = new java.util.ArrayList<>();
        if (iterator == null) return out;
        try {
            for (int i = 0; i < iterator.len() && iterator.hasNext(); i++) {
                out.add(iterator.next());
            }
        } catch (Throwable ignored) {
            // Same: a partial list is better than refusing to build the tunnel.
        }
        return out;
    }

    /** The engine's side of the conversation: reload requests, stops, and diagnostics. */
    private final class EngineHandler implements CommandServerHandler {
        @Override
        public int connectSSHAgent() {
            // No SSH agent on a phone. Returning zero says "none", which is what the engine
            // expects, rather than handing it a connection that does not exist.
            return 0;
        }

        @Override
        public io.nekohasekai.libbox.SystemProxyStatus getSystemProxyStatus() {
            // Android has no system proxy. The engine asks so a desktop profile can enable one;
            // here the answer is always "off", because the TUN does the routing instead.
            io.nekohasekai.libbox.SystemProxyStatus status =
                    new io.nekohasekai.libbox.SystemProxyStatus();
            status.setAvailable(false);
            status.setEnabled(false);
            return status;
        }

        @Override
        public void serviceReload() {
            vpnExecutor.execute(() -> {
                if (server == null || !ownsControl()) return;
                if (revoked || hasActiveExternalVpn()) {
                    Log.i(TAG, "serviceReload aborted: consent revoked or external VPN active");
                    synchronized (ColgramVpnService.class) {
                        lastErrorCode = "VPN_REVOKED_OR_EXTERNAL";
                    }
                    stop(ColgramVpnService.this);
                    return;
                }
                publishState("starting");
                startProfile(-1);
            });
        }

        @Override
        public void serviceStop() {
            main.post(() -> {
                if (ownsControl()) stop(ColgramVpnService.this);
            });
        }

        @Override
        public void setSystemProxyEnabled(boolean enabled) {
            // A phone has no system proxy to set; Android routes through the TUN instead.
        }

        @Override
        public void writeDebugMessage(String message) {
            Log.i(TAG, "engine: " + message);
        }

        @Override
        public void triggerNativeCrash() {
            // Refused on purpose. The binding exposes it for its own diagnostics, and Colgram
            // has no reason to hand a user's tunnel a way to abort the process.
        }
    }
}
