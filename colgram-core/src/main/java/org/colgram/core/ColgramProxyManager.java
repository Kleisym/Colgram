package org.colgram.core;

import android.net.ConnectivityManager;
import android.net.Network;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ColgramProxyManager — Real Anti-Censorship Engine.
 *
 * 1. Starts embedded local SOCKS5 DPI bypass (127.0.0.1:9876) with 1-byte TCP desync.
 * 2. Harvests public MTProto/SOCKS candidates and carries only Telegram-verified nodes.
 * 3. Supports seamless auto-rotation on connection timeout (-1000 error).
 * 4. Ensures proxy settings are cleanly propagated to Telegram's native layer and SharedConfig.
 */
public class ColgramProxyManager {

    /**
     * Number of account slots to configure proxy settings for.
     *
     * MUST stay in sync with UserConfig.MAX_ACCOUNT_COUNT (apply-patches.py patch 49)
     * and MUST NOT exceed 5.
     *
     * 5 is not a taste decision - it is the size of the native tgnet global
     * `JNIEnv *jniEnv[MAX_ACCOUNT_COUNT]` array (jni/tgnet/Defines.h), which the
     * prebuilt official libtmessages.49.so was compiled with. Iterating past it
     * writes off the end of that array and corrupts the process.
     */
    private static final int colgramAccountSlots = 5;

    private static final String TAG = "ColgramProxyManager";

    public static class ProxyItem {
        public final String address;
        public final int port;
        public final String secret;
        public final String user;
        public final String password;
        public final int type; // 0 = SOCKS5, 1 = MTProto, 2 = WEB (wss:// bridge, no port)
        /** -1 never checked, -2 checked and not working, otherwise RTT in ms. */
        public volatile int pingMs = -1;
        /**
         * Only ever set by a real protocol check (Telegram's native checkProxy). It used to be
         * assigned {@code true} to the whole hardcoded list without any check at all, which made
         * "Pool: 8 alive" a fiction and let the rotator prefer nodes that had never answered.
         */
        public volatile boolean isAvailable = false;
        /** SystemClock.elapsedRealtime() of the last protocol check; 0 = never checked. */
        public volatile long lastCheckAt = 0L;
        /** Times Telegram's native layer failed a connection while this entry was applied. */
        int nativeFailures = 0;
        /** Times the protocol probe said "dead". Enough of these and the entry leaves the pool. */
        int failedVerdicts = 0;

        /**
         * Whether this entry has ever been applied. The failure counters are reset exactly once, here,
         * rather than on every apply -- see forceApplyProxy.
         */
        boolean appliedOnce = false;
        /** Fake-TLS (an "ee" secret): the handshake is wrapped in a plausible TLS record. */
        public final boolean fakeTls;
        /** Which route reached the proxy during TCP/protocol verification. */
        public enum Reachability { UNKNOWN, DIRECT, VIA_LOCAL_BYPASS, DEAD }
        public volatile Reachability reachability = Reachability.UNKNOWN;
        /** Last plain TCP connect result: -1 unknown, -2 unreachable, else RTT ms. */
        public volatile int tcpMs = -1;
        /** elapsedRealtime of the last TCP-level check. */
        public volatile long tcpCheckedAt = 0L;
        /** Catalog measurement belongs to this network, and does not activate the candidate. */
        private long catalogNetwork = -1L;
        private long catalogTcpAt;
        private long catalogProtocolAt;
        private String catalogPinnedAddress;
        /** Set when a native MTProto/SOCKS handshake succeeded at least once. */
        public volatile boolean nativeVerified = false;
        /** Set when a real SOCKS5 CONNECT handshake through this node to a Telegram DC succeeded. */
        public volatile boolean socksConnectOk = false;
        /** Set when a SOCKS5 no-auth greeting (0x05 0x00) succeeded (Tier-2 relay fallback). */
        public volatile boolean socksGreetedOk = false;
        /** A verdict belongs to the exact effective endpoint, not a later replacement front. */
        private volatile String verifiedEndpoint = "";
        /** Prevent the fast checker and the continuous checker from probing the same node. */
        final AtomicBoolean nativeProbeInFlight = new AtomicBoolean(false);
    /** One fast startup pass per process; user-configured entries remain unchecked until tested. */
            /**
             * Whether this node has been handed to the fast native checker since the last sweep.
             *
             * <p>It used to be set once and never cleared, which made every node checkable exactly
             * once in the life of the process. Free public proxies fail and come back -- a node that
             * timed out during the harvest is frequently the one that answers ten minutes later -- and
             * a node marked dead in the first sweep stayed dead in every later one, which is why the
             * pool only ever shrank while the switch kept spinning.
             *
             * <p>Reset by {@link #sweepFast} for every entry it walks, so each pass re-checks what it
             * has not seen and the flag means "already checked in this sweep" rather than "ever
             * checked".
             */
        volatile boolean fastProbeAttempted = false;
        /** When a quarantined node may be asked again. Zero while it is in the pool. */
        volatile long nextEligibleAt = 0L;
        /**
         * True when Colgram picked this node itself, false when he typed or tapped it. Persisted,
         * because without it an auto-selected node came back as "the proxy the user chose" on the
         * next start and was restored even after he switched auto-connect off - which is the
         * "it put me on a proxy again" complaint, wearing a different hat.
         */
        public volatile boolean autoSelected = false;
        /**
         * Relay that can reach this node when a direct socket cannot. The block on this
         * network is per-IP, so plenty of perfectly good proxies are simply unreachable from
         * here; a relay that is reachable turns them back on through a loopback forwarder.
         */
        public volatile ColgramProxyChain.Relay chainRelay = null;
        /** Loopback port of an open chain forwarder, when this node is applied through a relay. */
        public volatile int chainPort = 0;
        private volatile ColgramLocalTcpFront baseFront;
        /**
         * FakeTLS handshake already failed once and a browser-fingerprint mimic front was tried
         * for this node. One attempt per process keeps the prober from burning handshakes on a
         * node whose real problem is a blocked IP.
         */
        public volatile boolean mimicTried = false;
        /** True while this node is applied through a live mimic front (chainPort holds its port). */
        public volatile boolean mimicActive = false;
        volatile boolean localDpiRoute = false;
        private volatile String cachedIdentity;

        public String effectiveHost() {
            return chainPort > 0 || (baseFront != null && baseFront.port() > 0) ? "127.0.0.1" : address;
        }

        public int effectivePort() {
            return chainPort > 0 ? chainPort : (baseFront != null && baseFront.port() > 0 ? baseFront.port() : port);
        }

        public ProxyItem(String address, int port, String secret, int type) {
            this(address, port, secret, type, "", "");
        }

        public final boolean publicHost;

        public ProxyItem(String address, int port, String secret, int type, String user, String password) {
            String normalized = type == 2 ? null : ColgramProxyPolicy.normalizeHost(address);
            this.address = normalized == null ? address : normalized;
            this.publicHost = type != 2 && ColgramProxyPolicy.isPublicHost(this.address);
            this.port = port;
            this.secret = secret != null ? secret : "";
            this.user = type == 0 && user != null ? user : "";
            this.password = type == 0 && password != null ? password : "";
            this.type = type;
            this.fakeTls = type == 1 && ColgramMtprotoSecrets.isFakeTls(this.secret);
            this.localDpiRoute = type == 0 && "127.0.0.1".equals(this.address)
                    && (port == ColgramDpiBypass.activePort() || port == ColgramDpiBypass.LOCAL_PORT)
                    && this.user.isEmpty() && this.password.isEmpty() && this.secret.isEmpty();
        }

        public boolean isLocalDpi() {
            return localDpiRoute || ("127.0.0.1".equals(address) && port == ColgramDpiBypass.activePort());
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof ProxyItem)) return false;
            ProxyItem other = (ProxyItem) o;
            return address.equals(other.address) && port == other.port
                    && type == other.type && secret.equals(other.secret)
                    && user.equals(other.user) && password.equals(other.password);
        }

        @Override
        public int hashCode() {
            int hash = address.hashCode() * 31 + port;
            hash = (hash * 31 + type) * 31 + secret.hashCode();
            return (hash * 31 + user.hashCode()) * 31 + password.hashCode();
        }

        @Override
        public String toString() {
            if (isLocalDpi()) return "Встроенный DPI-маршрут";
            if (this == dcRemapItem) return "Прямой маршрут Telegram (подбор адреса DC)";
            if (isInternalLoopbackEndpoint(this)) {
                if (chainRelay != null) {
                    return "Локальный мост через ретранслятор " + chainRelay.host + ":" + chainRelay.port;
                }
                return "Внутренний локальный маршрут";
            }
            if (type == 2) return address + " (WebSocket)";
            return address + ":" + port + (type == 1 ? " (MTProto)" : " (SOCKS5)");
        }
    }

    private static ExecutorService newBgPool(int threads, final String prefix) {
        final java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger(1);
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                threads,
                threads,
                30L,
                TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(() -> {
                        try {
                            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                        } catch (Throwable ignored) {}
                        r.run();
                    }, prefix + "-" + seq.getAndIncrement());
                    t.setDaemon(true);
                    t.setPriority(Thread.MIN_PRIORITY + 1);
                    t.setUncaughtExceptionHandler((th, ex) -> {
                        try { Log.e(TAG, "Uncaught exception in " + th.getName(), ex); } catch (Throwable ignored) {}
                    });
                    return t;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static ExecutorService newStartupPool(int threads, final String prefix) {
        final java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger(1);
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                threads,
                threads,
                15L,
                TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(() -> {
                        try {
                            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT);
                        } catch (Throwable ignored) {}
                        r.run();
                    }, prefix + "-" + seq.getAndIncrement());
                    t.setDaemon(true);
                    t.setPriority(Thread.NORM_PRIORITY);
                    t.setUncaughtExceptionHandler((th, ex) -> {
                        try { Log.e(TAG, "Uncaught exception in " + th.getName(), ex); } catch (Throwable ignored) {}
                    });
                    return t;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    // Normal-priority short-lived bootstrap pool so cold-start bypass init never suffers nice +10 inversion.
    private static final ExecutorService startupBootstrapExecutor = newStartupPool(2, "colgram-proxy-boot");
    // Background-priority bounded pools so proxy scanning NEVER overheats CPU/LTE radio or preempts UI.
    private static final ExecutorService executor = newBgPool(6, "colgram-proxy");
    /** Bounded feed concurrency (14 threads) matches the 6+6+2 feed batch so no feed queues behind stalled mirrors. */
    private static final ExecutorService sourceFetchers = newBgPool(14, "colgram-feed");
    static final long PASSIVE_CATALOG_SETTLE_AFTER_CONNECT_MS = 15_000L;
    static final int PASSIVE_FEED_CONCURRENCY = 3;
    static final int PASSIVE_SELECTION_TCP_CONCURRENCY = 4;
    static final int PASSIVE_GUEST_PROBE_CONCURRENCY = 2;
    private static final java.util.concurrent.Semaphore passiveFeedSlots =
            new java.util.concurrent.Semaphore(PASSIVE_FEED_CONCURRENCY);
    private static volatile long processActivationAtElapsedMs = 0L;
    private static volatile long tgConnectedSinceElapsedMs = 0L;
    /** Dedicated strict-L3 cold-start pools so harvest/probe NEVER queue behind catalog sweeps. */
    private static final ExecutorService l3FeedFetchers = newBgPool(6, "colgram-l3-feed");
    private static final ExecutorService l3RelayProbers = newBgPool(16, "colgram-l3-probe");
    // Separate from the background pool: allows up to 10 concurrent TCP slots for fast 4G/LTE discovery.
    private static final int SELECTION_TCP_PARALLEL = 10;
    private static final int CELLULAR_TCP_PARALLEL = 10;
    private static final ExecutorService selectionTcpWorkers = newBgPool(SELECTION_TCP_PARALLEL, "colgram-tcp");
    private static final java.util.concurrent.Semaphore selectionTcpSlots =
            new java.util.concurrent.Semaphore(SELECTION_TCP_PARALLEL);
    private static final long SOURCE_BATCH_TIMEOUT_MS = 18_000L;
    private static final java.util.Map<String, Boolean> stockProxyViaLocalBypass =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final int SOURCE_IO_TIMEOUT_MS = 4_000;
    private static final int SOURCE_MAX_BYTES = 512 * 1024;
    static final int SCHEDULER_CORE_THREADS = 3;
    private static final ScheduledExecutorService scheduler = createBgScheduler();

    private static ScheduledExecutorService createBgScheduler() {
        final java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger(1);
        java.util.concurrent.ScheduledThreadPoolExecutor sched =
                new java.util.concurrent.ScheduledThreadPoolExecutor(SCHEDULER_CORE_THREADS, r -> {
                    Thread t = new Thread(() -> {
                        try {
                            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                        } catch (Throwable ignored) {}
                        r.run();
                    }, "colgram-proxy-sched-" + seq.getAndIncrement());
                    t.setDaemon(true);
                    t.setPriority(Thread.MIN_PRIORITY + 1);
                    t.setUncaughtExceptionHandler((th, ex) -> {
                        try { Log.e(TAG, "Uncaught exception in " + th.getName(), ex); } catch (Throwable ignored) {}
                    });
                    return t;
                });
        sched.setKeepAliveTime(30L, TimeUnit.SECONDS);
        sched.allowCoreThreadTimeOut(true);
        return sched;
    }

    static int schedulerCorePoolSizeForTest() {
        return ((java.util.concurrent.ScheduledThreadPoolExecutor) scheduler).getCorePoolSize();
    }
    private static final Handler mainHandler = createMainHandler();

    private static volatile boolean tgReflectInitDone = false;
    private static volatile Class<?> tgCmClass;
    private static volatile Field tgCmInstanceArray;
    private static volatile Field tgAlApplicationInited;
    private static volatile Method tgCmGetInstance;
    private static volatile Method tgCmGetConnectionState;
    private static volatile Method tgCmCheckConnection;
    private static volatile Method tgCmResumeNetworkMaybe;
    private static volatile Method tgCmNativeResumeNetwork;
    private static volatile Method tgCmNativeDiscardConnection;
    private static volatile Method tgCmSetNetAvail;
    private static volatile Method tgCmRequestNewIp;
    private static volatile Method tgCmSetProxySettings;
    private static volatile Method tgCmNativeSetProxySettings;
    private static volatile Method tgCmResetProxySig;
    private static volatile Method tgCmGetLastProxySig;
    private static volatile Class<?> tgUcClass;
    private static volatile Field tgUcSelectedAccount;
    private static volatile Method tgUcGetInstance;
    private static volatile Method tgUcIsActivated;
    private static volatile Class<?> tgPsClass;
    private static volatile Method tgPsIsValid;
    private static volatile Class<?> tgNcClass;
    private static volatile Method tgNcGetGlobalInstance;
    private static volatile Field tgNcProxyChangedId;
    private static volatile Method tgNcPostNotificationName;
    private static volatile Method tgMcGetInstance;
    private static volatile Method tgMcGetDifference;
    private static volatile Field tgUtilitiesStageQueue;
    private static volatile Method tgStageQueuePostRunnable;

    private static void ensureTgReflection() {
        if (tgReflectInitDone) return;
        synchronized (ColgramProxyManager.class) {
            if (tgReflectInitDone) return;
            try {
                Class<?> cm = Class.forName("org.telegram.tgnet.ConnectionsManager");
                tgCmClass = cm;
                try { tgCmInstanceArray = cm.getDeclaredField("Instance"); tgCmInstanceArray.setAccessible(true); } catch (Throwable ignored) {}
                try { tgCmGetInstance = cm.getMethod("getInstance", int.class); } catch (Throwable ignored) {}
                try { tgCmGetConnectionState = cm.getMethod("getConnectionState"); } catch (Throwable ignored) {}
                try { tgCmCheckConnection = cm.getMethod("checkConnection"); } catch (Throwable ignored) {}
                try { tgCmResumeNetworkMaybe = cm.getMethod("resumeNetworkMaybe"); } catch (Throwable ignored) {}
                try { tgCmNativeResumeNetwork = cm.getMethod("native_resumeNetwork", int.class, boolean.class); } catch (Throwable ignored) {}
                try { tgCmNativeDiscardConnection = cm.getDeclaredMethod("native_discardConnection", int.class, int.class, int.class); tgCmNativeDiscardConnection.setAccessible(true); } catch (Throwable ignored) {}
                try { tgCmSetNetAvail = cm.getMethod("native_setNetworkAvailable", int.class, boolean.class, int.class, boolean.class); } catch (Throwable ignored) {}
                try { tgCmRequestNewIp = cm.getMethod("onRequestNewServerIpAndPort", int.class, int.class); } catch (Throwable ignored) {}
                try { tgCmNativeSetProxySettings = cm.getDeclaredMethod("native_setProxySettings", int.class, String.class, int.class, String.class, String.class, String.class); tgCmNativeSetProxySettings.setAccessible(true); } catch (Throwable ignored) {}
                try { tgCmResetProxySig = cm.getMethod("colgramResetProxySignature"); } catch (Throwable ignored) {}
                try { tgCmGetLastProxySig = cm.getMethod("colgramGetLastProxySignature"); } catch (Throwable ignored) {}
                try {
                    Class<?> ps = Class.forName("org.telegram.utils.proxy.ProxySettings");
                    tgPsClass = ps;
                    try { tgPsIsValid = ps.getMethod("isValid"); } catch (Throwable ignored) {}
                    try { tgCmSetProxySettings = cm.getMethod("setProxySettings", boolean.class, ps); } catch (Throwable ignored) {}
                } catch (Throwable ignored) {}
            } catch (Throwable ignored) {}
            try {
                Class<?> uc = Class.forName("org.telegram.messenger.UserConfig");
                tgUcClass = uc;
                try { tgUcSelectedAccount = uc.getField("selectedAccount"); } catch (Throwable ignored) {}
                try { tgUcGetInstance = uc.getMethod("getInstance", int.class); } catch (Throwable ignored) {}
                try { tgUcIsActivated = uc.getMethod("isClientActivated"); } catch (Throwable ignored) {}
            } catch (Throwable ignored) {}
            try {
                Class<?> nc = Class.forName("org.telegram.messenger.NotificationCenter");
                tgNcClass = nc;
                try { tgNcGetGlobalInstance = nc.getDeclaredMethod("getGlobalInstance"); tgNcGetGlobalInstance.setAccessible(true); } catch (Throwable ignored) {}
                try { tgNcProxyChangedId = nc.getDeclaredField("proxySettingsChanged"); tgNcProxyChangedId.setAccessible(true); } catch (Throwable ignored) {}
                try { tgNcPostNotificationName = nc.getDeclaredMethod("postNotificationName", int.class, Object[].class); tgNcPostNotificationName.setAccessible(true); } catch (Throwable ignored) {}
            } catch (Throwable ignored) {}
            try {
                Class<?> mc = Class.forName("org.telegram.messenger.MessagesController");
                try { tgMcGetInstance = mc.getMethod("getInstance", int.class); } catch (Throwable ignored) {}
                try { tgMcGetDifference = mc.getMethod("getDifference"); } catch (Throwable ignored) {}
            } catch (Throwable ignored) {}
            try {
                Class<?> util = Class.forName("org.telegram.messenger.Utilities");
                Field sqField = util.getField("stageQueue");
                Object sq = sqField.get(null);
                if (sq != null) {
                    tgStageQueuePostRunnable = sq.getClass().getMethod("postRunnable", Runnable.class);
                    tgUtilitiesStageQueue = sqField;
                }
            } catch (Throwable ignored) {}
            try {
                Class<?> al = Class.forName("org.telegram.messenger.ApplicationLoader");
                try { tgAlApplicationInited = al.getDeclaredField("applicationInited"); tgAlApplicationInited.setAccessible(true); } catch (Throwable ignored) {}
            } catch (Throwable ignored) {}
            tgReflectInitDone = true;
        }
    }

    private static void colgramResetProxySignatureCached() {
        try {
            ensureTgReflection();
            if (tgCmResetProxySig != null) {
                tgCmResetProxySig.invoke(null);
            }
        } catch (Throwable ignored) {}
    }

    private static boolean isTgnetProxyDetached() {
        try {
            ensureTgReflection();
            if (tgCmGetLastProxySig == null) {
                return localBaseDetachedForOverlay || currentActiveProxy == null;
            }
            Object sig = tgCmGetLastProxySig.invoke(null);
            if (!(sig instanceof String)) return true;
            String s = (String) sig;
            return s.isEmpty() || "off".equals(s) || s.startsWith("0|");
        } catch (Throwable ignored) {
            return localBaseDetachedForOverlay || currentActiveProxy == null;
        }
    }

    private static volatile long lastCapNetworkHandle = -1L;
    private static volatile int lastCapTransportMask = -1;
    private static volatile boolean lastCapValidated = false;
    private static volatile long lastVpnCapHandle = -1L;
    private static volatile int lastVpnCapMask = -1;
    private static volatile long lastCapInvalidateAtMs = 0L;
    private static volatile long lastLinkInvalidateAtMs = 0L;
    private static volatile long mainDcStallSinceMs = 0L;
    static final long UPDATING_SOFT_RECOVERY_MS = 40_000L;
    static final long UPDATING_HARD_STALL_MS = 75_000L;
    static final int UPDATING_WATCHDOG_NONE = 0;
    static final int UPDATING_WATCHDOG_SOFT_RECOVER = 1;
    static final int UPDATING_WATCHDOG_HARD_REFRESH = 2;
    /** CG37: Targeted Main-DC wedged-Updating TCP-RST recovery (0 RX > 8s -> <1s unstick). */
    static final long WEDGED_UPDATING_MAIN_DC_SILENT_MS = 8_000L;
    static final long WEDGED_UPDATING_RST_COOLDOWN_MS = 10_000L;
    private static volatile long lastWedgedUpdatingRstAtMs = 0L;
    private static java.util.concurrent.ScheduledFuture<?> updatingFastCheckTask = null;
    private static volatile long tgUpdatingSinceElapsedMs = 0L;
    private static volatile boolean tgUpdatingSoftRecovered = false;
    static final long COLD_START_SWEEP_GRACE_MS = 8_000L;
    private static volatile boolean localWatchScheduledForForeground = false;
    private static volatile boolean localWatchScheduledForScreenOn = true;
    private static final int TRANSPORT_NONE = 0;
    private static final int TRANSPORT_WIFI = 1;
    private static final int TRANSPORT_CELLULAR = 2;
    private static final int TRANSPORT_OTHER = 3;
    private static volatile int lastConfirmedTransport = TRANSPORT_NONE;
    private static volatile String lastConfirmedIface = "";
    private static volatile long lastSystemVpnCheckedAtMs = 0L;
    private static volatile boolean lastSystemVpnResult = false;
    private static volatile int healthyWatchdogTicks = 0;

    private static int classifyTransport(android.net.NetworkCapabilities caps) {
        if (caps == null || caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
            return TRANSPORT_NONE;
        }
        if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) {
            return TRANSPORT_WIFI;
        }
        if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) {
            return TRANSPORT_CELLULAR;
        }
        if (caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            return TRANSPORT_OTHER;
        }
        return TRANSPORT_NONE;
    }

    private static Handler createMainHandler() {
        try {
            return new Handler(Looper.getMainLooper());
        } catch (LinkageError | RuntimeException unavailable) {
            return null;
        }
    }

    private static final List<ProxyItem> verifiedPool = Collections.synchronizedList(new ArrayList<>());
    /** Reachable tunnels used only to chain to blocked pool entries. Never shown as proxies. */
    private static final List<ColgramProxyChain.Relay> relayPool = Collections.synchronizedList(new ArrayList<>());
    /**
     * Background-priority bounded parallel TCP sweep (max 6 threads) keeps cellular radio & CPU cool.
     */
    private static final ExecutorService sweeper = newBgPool(6, "colgram-sweep");
    private static final AtomicBoolean sweeping = new AtomicBoolean(false);
    private static final AtomicBoolean sweepAgain = new AtomicBoolean(false);
    private static final AtomicBoolean autoConnectPending = new AtomicBoolean(false);
    private static final AtomicBoolean relayFallbackProbeRunning = new AtomicBoolean(false);
    /** Walk each measured relay after the previous local SOCKS route fails Telegram's handshake. */
    private static final java.util.concurrent.atomic.AtomicInteger relayFallbackCursor =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.atomic.AtomicInteger relayFallbackFailures =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final AtomicBoolean relayFallbackRetryPending = new AtomicBoolean(false);
    private static volatile ProxyItem currentActiveProxy = null;
    private static volatile int lastAppliedLocalDpiPort = -1;
    static final long OVERLAY_STATE_DEBOUNCE_MS = 5_000L;
    static final long V2_OVERLAY_STATE_DEBOUNCE_MS = 2_000L;
    private static boolean isNetPulseV2() {
        return ColgramDpiBypass.isNetPulseV2Active();
    }

    /**
     * CG63: True iff the active proxy is an external (non-loopback) proxy (e.g. a saved user proxy
     * applied instead of 127.0.0.1:9876). Used so V2 hooks only early-return when traffic actually
     * flows over local 127.0.0.1:9876 and NEVER deadlock a broken saved external proxy!
     */
    public static boolean isExternalRemoteProxyActive() {
        ProxyItem active = currentActiveProxy;
        return active != null && !active.isLocalDpi() && !isInternalLoopbackEndpoint(active) && active != dcRemapItem;
    }

    /**
     * CG63: True iff local loopback (127.0.0.1:9876 or not yet attached) is the active V2 proxy route,
     * as opposed to a user-saved external proxy. Called from ConnectionsManager.onProxyError().
     */
    public static boolean isV2LocalLoopbackRouteActive() {
        return isNetPulseV2() && !isExternalRemoteProxyActive();
    }

    /** CG63/CG64.5/CG64.7: V2 Updating/Connecting/Unreachable watchdog thresholds & per-topology V2->V1 fallback pins. */
    static final long V2_UPDATING_REAP_STALL_MS = 22_000L;
    static final long V2_UPDATING_ROTATE_STALL_MS = 40_000L;
    static final long V2_SLOT0_SYNC_RX_GUARD_MS = 10_000L;
    static final long V2_CONNECTING_REAP_STALL_MS = 12_000L;
    static final long V2_CONNECTING_ROTATE_STALL_MS = 20_000L;
    static final long V2_CONNECTING_FALLBACK_STALL_MS = 30_000L;
    static final long V2_UNREACHABLE_DIAL_FALLBACK_STALL_MS = 12_000L;
    static final long V2_LOST_DEBOUNCE_MS = 2_000L;

    static long effectiveV2UnreachableDialFallbackStallMs() {
        return isCurrentNetworkSlowForProbe() ? 24_000L : V2_UNREACHABLE_DIAL_FALLBACK_STALL_MS;
    }
    static final long V2_CONNECTED_RESET_GRACE_MS = 6_000L;
    static final long V2_UPDATING_REAP_COOLDOWN_MS = 10_000L;
    static final long V2_UPDATING_ROTATE_COOLDOWN_MS = 20_000L;
    static final long V2_CONNECTING_REAP_COOLDOWN_MS = 8_000L;
    static final long V2_CONNECTING_ROTATE_COOLDOWN_MS = 10_000L;
    static final long V2_DEGRADED_V1_FALLBACK_COOLDOWN_MS = 15L * 60L * 1000L;
    static final long[] V2_FALLBACK_BACKOFF_MS = {
        15L * 60L * 1000L,      // 15m
        60L * 60L * 1000L,      // 1h
        6L * 60L * 60L * 1000L  // 6h
    };
    static final int V2_FALLBACK_STICKY_LEVEL = 3;
    static final int V2_PROXY_ERROR_ROTATE_STREAK = 3;
    static final int V2_BULK_PROXY_ERROR_ROTATE_STREAK = 4;
    static final int V2_PROXY_ERROR_FALLBACK_STREAK = 6;
    static final long V2_PROXY_ERROR_WINDOW_MS = 20_000L;
    static final long V2_EXT_PROXY_STALL_PROBE_COOLDOWN_MS = 10_000L;
    private static volatile long v2UpdatingStallSinceMs = 0L;
    private static volatile long v2WaitingForNetSinceMs = 0L;
    private static volatile long v2ConnectedSinceMs = 0L;
    private static volatile long lastV2UpdatingReapAtMs = 0L;
    private static volatile long lastV2UpdatingRotateAtMs = 0L;
    private static volatile int v2UpdatingRecoveryCycles = 0;
    private static volatile int v2UpdatingRotateCycles = 0;
    private static volatile long lastV2ExtProxyProbeAtMs = 0L;
    private static volatile long lastV2LocalProxyErrorAtMs = 0L;
    private static volatile long lastV2LocalProxyErrorBucketMs = 0L;
    private static volatile long lastV2BulkProxyErrorAtMs = 0L;
    private static final java.util.concurrent.atomic.AtomicInteger v2LocalProxyErrorStreak =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.atomic.AtomicInteger v2BulkProxyErrorStreak =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.CopyOnWriteArrayList<Runnable> mediaRecoveryListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    private static volatile long lastMediaRecoveryNotifyMs = 0L;
    private static final AtomicBoolean v2V1TransitionInFlight = new AtomicBoolean(false);

    static final class V2FallbackPin {
        final String fingerprint;
        final int level;
        final long cooldownUntilMs;
        final boolean sticky;
        final String reason;

        V2FallbackPin(String fingerprint, int level, long cooldownUntilMs, boolean sticky, String reason) {
            this.fingerprint = fingerprint;
            this.level = level;
            this.cooldownUntilMs = cooldownUntilMs;
            this.sticky = sticky;
            this.reason = reason != null ? reason : "";
        }
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, V2FallbackPin> v2FallbackPins =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile String activeV2FallbackFingerprint = "";

    static String buildV2TopologyFingerprint(boolean cellular, String ifaceName, boolean vpnActive) {
        return ColgramNetworkWinnerCache.buildFingerprint(cellular, ifaceName, vpnActive);
    }

    static String currentV2TopologyFingerprint() {
        return buildV2TopologyFingerprint(
                ColgramDpiBypass.isCellularNetwork(),
                lastConfirmedIface,
                NetworkCallbackBridge.lastThirdPartyVpnActive);
    }

    static long computeV2FallbackCooldownMs(int level) {
        if (level < 0) return V2_FALLBACK_BACKOFF_MS[0];
        if (level < V2_FALLBACK_BACKOFF_MS.length) return V2_FALLBACK_BACKOFF_MS[level];
        return Long.MAX_VALUE;
    }

    static long engageV2FallbackPinForFingerprint(String fingerprint, long nowElapsedMs, String reason) {
        String fp = (fingerprint != null && !fingerprint.isEmpty()) ? fingerprint : "default";
        V2FallbackPin prev = v2FallbackPins.get(fp);
        int nextLevel = prev == null ? 0 : Math.min(V2_FALLBACK_STICKY_LEVEL, prev.level + 1);
        long cooldownMs = computeV2FallbackCooldownMs(nextLevel);
        boolean sticky = (cooldownMs == Long.MAX_VALUE);
        long until = sticky ? Long.MAX_VALUE : (Math.max(0L, nowElapsedMs) + cooldownMs);
        v2FallbackPins.put(fp, new V2FallbackPin(fp, nextLevel, until, sticky, reason));
        activeV2FallbackFingerprint = fp;
        return cooldownMs;
    }

    static V2FallbackPin getV2FallbackPinForTest(String fingerprint) {
        return v2FallbackPins.get(fingerprint);
    }

    static void clearV2FallbackPinsForTest() {
        v2FallbackPins.clear();
        activeV2FallbackFingerprint = "";
        v2LocalProxyErrorStreak.set(0);
        lastV2LocalProxyErrorAtMs = 0L;
        v2BulkProxyErrorStreak.set(0);
        lastV2BulkProxyErrorAtMs = 0L;
    }

    static boolean shouldRestoreV2FromFallback(String oldFingerprint,
                                               String newFingerprint,
                                               boolean explicitUserRecheck,
                                               long nowElapsedMs) {
        String oldFp = (oldFingerprint != null && !oldFingerprint.isEmpty())
                ? oldFingerprint : activeV2FallbackFingerprint;
        if (explicitUserRecheck) {
            v2FallbackPins.clear();
            activeV2FallbackFingerprint = "";
            v2LocalProxyErrorStreak.set(0);
            return true;
        }
        if (oldFp != null && !oldFp.isEmpty()
                && newFingerprint != null && !newFingerprint.isEmpty()
                && !oldFp.equals(newFingerprint)) {
            return true;
        }
        V2FallbackPin pin = (oldFp != null && !oldFp.isEmpty()) ? v2FallbackPins.get(oldFp) : null;
        if (pin == null) {
            return true;
        }
        if (pin.sticky) {
            return false;
        }
        return nowElapsedMs >= pin.cooldownUntilMs;
    }

    private static void resetV2UpdatingWatchdogState() {
        v2UpdatingStallSinceMs = 0L;
        v2ConnectedSinceMs = 0L;
        v2UpdatingRecoveryCycles = 0;
        v2UpdatingRotateCycles = 0;
        v2LocalProxyErrorStreak.set(0);
        v2BulkProxyErrorStreak.set(0);
        lastV2BulkProxyErrorAtMs = 0L;
    }

    /** Registers a callback invoked (rate-limited to 1/3s) when media transport recovers. */
    public static void registerMediaRecoveryListener(Runnable listener) {
        if (listener != null) {
            mediaRecoveryListeners.addIfAbsent(listener);
        }
    }

    /** Notifies registered listeners that media transport recovered (at most once per 3s). */
    public static void notifyMediaTransportRecovered() {
        long now = safeClockMs();
        long prev = lastMediaRecoveryNotifyMs;
        if (prev > 0L && now >= prev && (now - prev) < 3_000L) {
            return;
        }
        lastMediaRecoveryNotifyMs = now;
        for (Runnable listener : mediaRecoveryListeners) {
            if (listener == null) continue;
            try {
                listener.run();
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Escalates native {@code ConnectionsManager.onProxyError()} callbacks under V2 loopback
     * when consecutive errors arrive with 0 Main-DC flow RX (replaces bare H2 PING wake no-op).
     */
    public static void onV2LocalProxyError() {
        boolean hasMainDcRx = false;
        try {
            hasMainDcRx = org.colgram.core.net.MasqueH2Engine.hasRecentMainDcFlowRxWithin(8_000L);
        } catch (Throwable ignored) {}
        if (hasMainDcRx) {
            v2LocalProxyErrorStreak.set(0);
            boolean hasBulkOrSlot1 = false;
            try {
                hasBulkOrSlot1 = org.colgram.core.net.MasqueH2Engine.hasActiveBulkOrSlot1();
            } catch (Throwable ignored) {}
            if (hasBulkOrSlot1) {
                long now = safeClockMs();
                long prev = lastV2BulkProxyErrorAtMs;
                if (prev > 0L && now >= prev && (now - prev) > V2_PROXY_ERROR_WINDOW_MS) {
                    v2BulkProxyErrorStreak.set(0);
                }
                lastV2BulkProxyErrorAtMs = now;
                int bStreak = v2BulkProxyErrorStreak.incrementAndGet();
                if (bStreak >= V2_BULK_PROXY_ERROR_ROTATE_STREAK) {
                    v2BulkProxyErrorStreak.set(0);
                    lastV2BulkProxyErrorAtMs = 0L;
                    try {
                        org.colgram.core.net.MasqueH2Engine.forceRotateBulkCarrier(
                                "v2-media-proxy-errors-" + bStreak);
                    } catch (Throwable ignored) {}
                    return;
                }
            } else {
                v2BulkProxyErrorStreak.set(0);
                lastV2BulkProxyErrorAtMs = 0L;
            }
            try { org.colgram.core.net.MasqueH2Engine.onWakePulse(); } catch (Throwable ignored) {}
            return;
        }
        boolean engineReadyForErrorCounting = false;
        try {
            engineReadyForErrorCounting = org.colgram.core.net.MasqueH2Engine.isBound()
                    && (org.colgram.core.net.MasqueH2Engine.isConnected()
                        || org.colgram.core.net.MasqueH2Engine.isPersistentFailure());
        } catch (Throwable ignored) {}
        if (!engineReadyForErrorCounting) {
            nudgeV2OverlayWatchdogFast();
            try { org.colgram.core.net.MasqueH2Engine.onWakePulse(); } catch (Throwable ignored) {}
            return;
        }
        nudgeV2OverlayWatchdogFast();
        try {
            if (appContext != null
                    && org.colgram.core.net.MasqueH2Engine.isPersistentFailure()
                    && !org.colgram.core.net.MasqueH2Engine.isConnected()
                    && org.colgram.core.net.MasqueH2Engine.getUnreachableDurationMs() >= effectiveV2UnreachableDialFallbackStallMs()) {
                triggerV2AutoFallbackToV1(appContext, "v2-unreachable-stall");
                return;
            }
        } catch (Throwable ignored) {}
        long now = safeClockMs();
        long prev = lastV2LocalProxyErrorAtMs;
        if (prev > 0L && now >= prev && (now - prev) > V2_PROXY_ERROR_WINDOW_MS) {
            v2LocalProxyErrorStreak.set(0);
            lastV2LocalProxyErrorBucketMs = 0L;
        }
        lastV2LocalProxyErrorAtMs = now;
        long prevBucket = lastV2LocalProxyErrorBucketMs;
        int streak;
        if (prevBucket > 0L && now >= prevBucket && (now - prevBucket) < 2_000L) {
            streak = v2LocalProxyErrorStreak.get();
        } else {
            lastV2LocalProxyErrorBucketMs = now;
            streak = v2LocalProxyErrorStreak.incrementAndGet();
        }
        if (streak >= V2_PROXY_ERROR_FALLBACK_STREAK && appContext != null) {
            v2LocalProxyErrorStreak.set(0);
            lastV2LocalProxyErrorBucketMs = 0L;
            triggerV2AutoFallbackToV1(appContext, "v2-proxy-errors-0rx");
            return;
        }
        if (streak >= V2_PROXY_ERROR_ROTATE_STREAK) {
            try {
                org.colgram.core.net.MasqueH2Engine.forceRotateCarrier("v2-proxy-error-streak-" + streak);
            } catch (Throwable ignored) {}
            return;
        }
        try { org.colgram.core.net.MasqueH2Engine.onWakePulse(); } catch (Throwable ignored) {}
    }

    /** Forwards small/avatar/media download stalls from FileLoadOperation to V2 carrier failover. */
    public static void onV2MediaDownloadStalled(int dcId) {
        if (!isNetPulseV2()) {
            return;
        }
        try {
            org.colgram.core.net.MasqueH2Engine.onMediaDownloadStalled(dcId);
        } catch (Throwable ignored) {}
    }

    /**
     * CG63/CG64.7: Clean, reversible transition from V2 MASQUE to V1 direct TLS/WSS DPI bypass
     * pinned per network topology fingerprint with exponential cooldown (15m -> 1h -> 6h -> sticky).
     * Recovery discard/resume/getDifference runs strictly AFTER ensureLocalBaseRoute(ctx) finishes.
     */
    private static void triggerV2AutoFallbackToV1(final Context ctx, final String reason) {
        if (ctx == null || ColgramDpiBypass.isV2RuntimeFallbackActive()) return;
        if (hasSystemVpn(ctx) || isExternalRemoteProxyActive()
                || ColgramConfig.isWarpEnabled() || ColgramWarpTunnel.isUp()) {
            return;
        }
        if (!v2V1TransitionInFlight.compareAndSet(false, true)) return;
        executor.execute(() -> {
            try {
                if (ColgramDpiBypass.isV2RuntimeFallbackActive()
                        || hasSystemVpn(ctx) || isExternalRemoteProxyActive()
                        || ColgramConfig.isWarpEnabled() || ColgramWarpTunnel.isUp()) {
                    return;
                }
                final String fp = currentV2TopologyFingerprint();
                final long cooldownMs = engageV2FallbackPinForFingerprint(fp, safeClockMs(), reason);
                Log.w(TAG, "CG63 triggering automatic V2->V1 direct TLS/WSS fallback (reason=" + reason
                        + ", fp=" + fp
                        + ", cooldownMs=" + (cooldownMs == Long.MAX_VALUE ? "STICKY" : String.valueOf(cooldownMs)) + ")");
                stopV2OverlayWatchdog();
                resetV2UpdatingWatchdogState();
                boolean v1Bound = ColgramDpiBypass.engageV2RuntimeFallbackToV1(cooldownMs, reason);
                try { ColgramTelegramWsBridge.warmUp(); } catch (Throwable ignored) {}
                final Runnable postAttachRecovery = () -> executor.execute(() -> {
                    ensureLocalWatchSchedulerRunning();
                    ensurePeriodicSchedulersRunning();
                    tgnetDiscardStaleConnections("cg63-v2-fallback-v1:" + reason);
                    tgnetSoftResume("cg63-v2-fallback-v1:" + reason);
                    triggerMessagesControllerDifferenceRecovery();
                });
                if (v1Bound && !shouldDetachLocalBaseForOverlay(ctx)) {
                    Runnable attachV1 = () -> {
                        try {
                            ProxyItem active = currentActiveProxy;
                            if (active == null || active.isLocalDpi()) {
                                currentActiveProxy = null;
                                lastAppliedLocalDpiPort = -1;
                                ensureLocalBaseRoute(ctx);
                            }
                            proxySelectionStatus = "Автопереход на прямой обход (WSS/DPI)";
                            notifyProxySettingsChanged();
                        } catch (Throwable ignored) {
                        } finally {
                            postAttachRecovery.run();
                        }
                    };
                    if (mainHandler != null) mainHandler.post(attachV1);
                    else attachV1.run();
                } else {
                    postAttachRecovery.run();
                }
            } catch (Throwable t) {
                Log.w(TAG, "CG63 V2->V1 auto-fallback failed: " + t);
            } finally {
                v2V1TransitionInFlight.set(false);
            }
        });
    }

    /**
     * CG63/CG64.7: Reverses an automatic V2->V1 runtime fallback ONLY on real topology change,
     * expired non-sticky cooldown, or explicit user recheck (never transient handle/wasLost flips).
     */
    private static void restoreV2FromRuntimeFallbackIfNeeded(final String reason) {
        restoreV2FromRuntimeFallbackIfNeeded(reason, currentV2TopologyFingerprint(), false);
    }

    private static void restoreV2FromRuntimeFallbackIfNeeded(final String reason,
                                                             final String targetFingerprint,
                                                             final boolean explicitUserRecheck) {
        if (!ColgramDpiBypass.isV2RuntimeFallbackActive()) return;
        if (!ColgramConfig.isNetPulseMobileV2Enabled()) {
            v2FallbackPins.clear();
            activeV2FallbackFingerprint = "";
            v2LocalProxyErrorStreak.set(0);
            ColgramDpiBypass.clearV2RuntimeFallbackToV1("v2-disabled");
            return;
        }
        if (!shouldRestoreV2FromFallback(
                activeV2FallbackFingerprint, targetFingerprint, explicitUserRecheck, safeClockMs())) {
            return;
        }
        if (!v2V1TransitionInFlight.compareAndSet(false, true)) return;
        executor.execute(() -> {
            try {
                if (!ColgramDpiBypass.isV2RuntimeFallbackActive()) return;
                Log.i(TAG, "CG63 restoring NetPulse V2 from temporary V1 fallback (reason=" + reason
                        + ", fp=" + targetFingerprint + ", explicit=" + explicitUserRecheck + ")");
                stopBackgroundFeedScraping();
                synchronized (periodicTasksLock) {
                    if (localRouteWatchTask != null) {
                        localRouteWatchTask.cancel(false);
                        localRouteWatchTask = null;
                    }
                }
                ColgramDpiBypass.clearV2RuntimeFallbackToV1(reason);
                resetV2UpdatingWatchdogState();
                ensureMasqueConnectedListenerRegistered();
                ensureV2OverlayWatchdogRunning();
                final Context ctx = appContext;
                if (ctx != null && !shouldDetachLocalBaseForOverlay(ctx)) {
                    Runnable attachV2 = () -> {
                        try {
                            ProxyItem active = currentActiveProxy;
                            if (active == null || active.isLocalDpi()) {
                                currentActiveProxy = null;
                                lastAppliedLocalDpiPort = -1;
                                ensureLocalBaseRoute(ctx);
                            }
                            notifyProxySettingsChanged();
                        } catch (Throwable ignored) {}
                    };
                    if (mainHandler != null) mainHandler.post(attachV2);
                    else attachV2.run();
                }
                tgnetSoftResume("cg63-v2-restored:" + reason);
            } catch (Throwable t) {
                Log.w(TAG, "CG63 V2 restore from V1 fallback failed: " + t);
            } finally {
                v2V1TransitionInFlight.set(false);
            }
        });
    }

    /**
     * CG63: Pure decision helper for V2 {@code TG_STATE_UPDATING} watchdog escalation.
     * Returns: 0=none, 1=reap wedged flows + discard stale tgnet + soft resume (>=12s),
     * 2=forceRotateCarrier (>=30s across 2 cycles or all edges degraded),
     * 3=auto-fallback to V1 direct TLS/WSS DPI bypass (all edges repeatedly degraded / stuck post-rotation).
     */
    static final int V2_UPDATING_ACTION_NONE = 0;
    static final int V2_UPDATING_ACTION_REAP_AND_RESUME = 1;
    static final int V2_UPDATING_ACTION_ROTATE_CARRIER = 2;
    static final int V2_UPDATING_ACTION_FALLBACK_V1 = 3;

    static boolean isV2FallbackEligibleTgState(int tgState) {
        return tgState == TG_STATE_UPDATING
                || tgState == TG_STATE_CONNECTING_TO_PROXY
                || tgState == TG_STATE_CONNECTING;
    }

    /**
     * CG64.5 RC-B: Only reset V2 stall timer on {@code TG_STATE_CONNECTED} when {@code slot=0}
     * has verified sustained health AND recent real Main-DC payload RX (never on 100ms flicker).
     */
    static boolean shouldResetV2StallOnConnected(boolean hasRecentMainDcRx, boolean slot0HealthVerified) {
        return hasRecentMainDcRx && slot0HealthVerified;
    }

    /**
     * CG64.6: Extended connected-reset gate allowing idle {@code TG_STATE_CONNECTED} to clear
     * stale stall state after {@link #V2_CONNECTED_RESET_GRACE_MS} continuous connected time while
     * the MASQUE carrier is open and not in persistent failure, while keeping anti-flicker
     * protection during {@code isPersistentFailure()} and brief flickers.
     */
    static boolean shouldResetV2StallOnConnected(
            boolean hasRecentMainDcRx,
            boolean slot0HealthVerified,
            boolean carrierConnected,
            boolean persistentFailure,
            long continuousConnectedMs) {
        if (shouldResetV2StallOnConnected(hasRecentMainDcRx, slot0HealthVerified)) {
            return true;
        }
        return carrierConnected
                && !persistentFailure
                && continuousConnectedMs >= V2_CONNECTED_RESET_GRACE_MS;
    }

    /**
     * CG64.5 RC-A/RC-B: Pure decision helper for persistent MASQUE V2->V1 auto-fallback across
     * {@code TG_STATE_UPDATING (5)}, {@code TG_STATE_CONNECTING_TO_PROXY (4)}, and
     * {@code TG_STATE_CONNECTING (1)}.
     */
    static String evaluateV2PersistentFailureFallbackReason(
            int tgState,
            boolean persistentFailure,
            boolean dialFailurePersistent,
            boolean allEdgesDegraded,
            long stallMs,
            long unreachableDurationMs,
            int rotateCycles) {
        return evaluateV2PersistentFailureFallbackReason(
                tgState,
                persistentFailure,
                dialFailurePersistent,
                allEdgesDegraded,
                stallMs,
                unreachableDurationMs,
                rotateCycles,
                false,
                false);
    }

    static String evaluateV2PersistentFailureFallbackReason(
            int tgState,
            boolean persistentFailure,
            boolean dialFailurePersistent,
            boolean allEdgesDegraded,
            long stallMs,
            long unreachableDurationMs,
            int rotateCycles,
            boolean hasRecentMainDcRx,
            boolean carrierConnected) {
        if (!persistentFailure || !isV2FallbackEligibleTgState(tgState)) {
            return null;
        }
        if (dialFailurePersistent
                && !hasRecentMainDcRx
                && !carrierConnected
                && Math.max(stallMs, unreachableDurationMs) >= V2_UNREACHABLE_DIAL_FALLBACK_STALL_MS) {
            return "masque-dial-unreachable";
        }
        if (allEdgesDegraded
                && (stallMs >= V2_UPDATING_ROTATE_STALL_MS || rotateCycles >= 1)) {
            return "masque-all-edges-degraded";
        }
        return null;
    }

    static int evaluateV2ConnectingStallAction(
            int tgState,
            long stallMs,
            boolean hasRecentMainDcRx,
            int recoveryCycles,
            int rotateCycles,
            long lastReapAtMs,
            long lastRotateAtMs,
            long nowElapsed) {
        if (tgState != TG_STATE_CONNECTING_TO_PROXY && tgState != TG_STATE_CONNECTING) {
            return V2_UPDATING_ACTION_NONE;
        }
        if (hasRecentMainDcRx) {
            return V2_UPDATING_ACTION_NONE;
        }
        if (stallMs >= V2_CONNECTING_FALLBACK_STALL_MS) {
            return V2_UPDATING_ACTION_FALLBACK_V1;
        }
        boolean rotateReady = lastRotateAtMs <= 0L || nowElapsed < lastRotateAtMs
                || (nowElapsed - lastRotateAtMs) >= V2_CONNECTING_ROTATE_COOLDOWN_MS;
        if (stallMs >= V2_CONNECTING_ROTATE_STALL_MS && rotateReady) {
            return V2_UPDATING_ACTION_ROTATE_CARRIER;
        }
        boolean reapReady = lastReapAtMs <= 0L || nowElapsed < lastReapAtMs
                || (nowElapsed - lastReapAtMs) >= V2_CONNECTING_REAP_COOLDOWN_MS;
        if (stallMs >= V2_CONNECTING_REAP_STALL_MS && reapReady) {
            return V2_UPDATING_ACTION_REAP_AND_RESUME;
        }
        return V2_UPDATING_ACTION_NONE;
    }

    static int evaluateV2UpdatingWatchdogAction(
            int tgState,
            long updatingStallMs,
            boolean hasRecentMainDcRx,
            boolean allEdgesDegraded,
            int recoveryCycles,
            int rotateCycles,
            long lastReapAtMs,
            long lastRotateAtMs,
            long nowElapsed) {
        if (tgState != TG_STATE_UPDATING) {
            return V2_UPDATING_ACTION_NONE;
        }
        if (hasRecentMainDcRx) {
            return V2_UPDATING_ACTION_NONE;
        }
        boolean rotateReady = lastRotateAtMs <= 0L || nowElapsed < lastRotateAtMs
                || (nowElapsed - lastRotateAtMs) >= V2_UPDATING_ROTATE_COOLDOWN_MS;
        if (allEdgesDegraded && (rotateCycles >= 1 || updatingStallMs >= V2_UPDATING_ROTATE_STALL_MS)) {
            return V2_UPDATING_ACTION_FALLBACK_V1;
        }
        if (updatingStallMs >= V2_UPDATING_ROTATE_STALL_MS
                && (recoveryCycles >= 2 || allEdgesDegraded)) {
            if (rotateCycles >= 2) {
                return V2_UPDATING_ACTION_FALLBACK_V1;
            }
            if (rotateReady) {
                return V2_UPDATING_ACTION_ROTATE_CARRIER;
            }
        }
        if (allEdgesDegraded && updatingStallMs >= V2_UPDATING_REAP_STALL_MS && rotateReady) {
            return V2_UPDATING_ACTION_ROTATE_CARRIER;
        }
        boolean reapReady = lastReapAtMs <= 0L || nowElapsed < lastReapAtMs
                || (nowElapsed - lastReapAtMs) >= V2_UPDATING_REAP_COOLDOWN_MS;
        if (updatingStallMs >= V2_UPDATING_REAP_STALL_MS && reapReady) {
            return V2_UPDATING_ACTION_REAP_AND_RESUME;
        }
        return V2_UPDATING_ACTION_NONE;
    }

    /**
     * CG63: Recover from a dead/stalled user-saved external proxy under V2 by falling back cleanly
     * to the local V2 127.0.0.1:9876 bypass route instead of deadlocking silently.
     */
    private static void fallbackDeadExternalProxyToLocalV2(final ProxyItem failedExternal, final String reason) {
        final Context ctx = appContext;
        if (ctx == null || failedExternal == null || failedExternal.isLocalDpi()
                || isInternalLoopbackEndpoint(failedExternal) || failedExternal == dcRemapItem) {
            return;
        }
        final long epoch = ColgramRouteEpoch.snapshot();
        Log.w(TAG, "CG63 V2 external saved proxy " + failedExternal.address + ":" + failedExternal.port
                + " failed/stalled (" + reason + "); falling back to local V2 route 127.0.0.1:9876");
        failedExternal.isAvailable = false;
        failedExternal.tcpMs = -2;
        if (failedExternal.baseFront != null) {
            try { failedExternal.baseFront.close(); } catch (Throwable ignored) {}
            failedExternal.baseFront = null;
        }
        if (!ColgramDpiBypass.wasExplicitlyStopped() && !ColgramDpiBypass.isBound()) {
            ColgramDpiBypass.restartIfDeadAndWait(500L);
        }
        Runnable switchToLocal = () -> ColgramRouteEpoch.runIfCurrent(epoch, () -> {
            if (currentActiveProxy != failedExternal || isWarpActivelyOwningRoute()) return;
            currentActiveProxy = null;
            lastAppliedLocalDpiPort = -1;
            lastApplyAt = 0L;
            colgramResetProxySignatureCached();
            persistProxyEnabledStateAllAccounts(ctx, false);
            ensureLocalBaseRoute(ctx);
            proxySelectionStatus = "Прокси недоступен · переключено на локальный обход (NetPulse V2)";
            notifyProxySettingsChanged();
            executor.execute(() -> {
                try { org.colgram.core.net.MasqueH2Engine.onWakePulse(); } catch (Throwable ignored) {}
                tgnetDiscardStaleConnections("v2-ext-proxy-failover:" + reason);
                tgnetSoftResume("v2-ext-proxy-failover:" + reason);
                triggerMessagesControllerDifferenceRecovery();
            });
        });
        if (mainHandler != null && Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(switchToLocal);
        } else {
            switchToLocal.run();
        }
    }
    private static final java.util.concurrent.atomic.AtomicBoolean masqueConnectedListenerRegistered =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final java.util.concurrent.atomic.AtomicBoolean v2ConnectedOnceThisLaunch =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final long V2_HANDOVER_RESUME_DEBOUNCE_MS = 250L;
    private static final long V2_CONNECTED_RESUME_DEBOUNCE_MS = 150L;
    private static final Object v2ResumeLock = new Object();
    private static java.util.concurrent.ScheduledFuture<?> v2ResumeFuture;
    private static volatile String pendingV2ResumeReason = "";

    private static void ensureMasqueConnectedListenerRegistered() {
        if (!masqueConnectedListenerRegistered.compareAndSet(false, true)) return;
        try {
            org.colgram.core.net.MasqueH2Engine.setOnConnectedListener(() -> {
                boolean first = v2ConnectedOnceThisLaunch.compareAndSet(false, true);
                if (!first && tgnetConnectionState() == TG_STATE_CONNECTED
                        && org.colgram.core.net.MasqueH2Engine.hasRecentMainDcFlowRxWithin(10_000L)) {
                    return;
                }
                long delayMs = first ? 0L : V2_CONNECTED_RESUME_DEBOUNCE_MS;
                scheduleV2TgnetSoftResume("masque-connected", delayMs);
            });
        } catch (Throwable ignored) {
            masqueConnectedListenerRegistered.set(false);
        }
    }

    private static void scheduleV2TgnetSoftResume(String reason, long delayMs) {
        if (reason != null && !reason.isEmpty()) {
            pendingV2ResumeReason = reason;
        }
        long waitMs = Math.max(0L, delayMs);
        synchronized (v2ResumeLock) {
            if (v2ResumeFuture != null) {
                v2ResumeFuture.cancel(false);
                v2ResumeFuture = null;
            }
            Runnable task = () -> {
                synchronized (v2ResumeLock) {
                    v2ResumeFuture = null;
                }
                String r = pendingV2ResumeReason;
                startupBootstrapExecutor.execute(() -> tgnetSoftResume(r.isEmpty() ? "v2-resume" : r));
            };
            if (waitMs == 0L) {
                startupBootstrapExecutor.execute(task);
            } else {
                v2ResumeFuture = scheduler.schedule(task, waitMs, TimeUnit.MILLISECONDS);
            }
        }
    }

    private static void triggerV2HandoverRecovery(String reason) {
        executor.execute(() -> {
            try { ColgramDohResolver.onNetworkChanged(); } catch (Throwable ignored) {}
            try { ColgramDpiBypass.flushSystemDpiDnsCache(); } catch (Throwable ignored) {}
            try { ColgramDpiBypass.clearTransientCooldowns(); } catch (Throwable ignored) {}
            try { ColgramCallUdpRelay.onNetworkChanged(); } catch (Throwable ignored) {}
        });
        long delayMs = org.colgram.core.net.MasqueH2Engine.isConnected() ? 0L : V2_HANDOVER_RESUME_DEBOUNCE_MS;
        scheduleV2TgnetSoftResume(reason, delayMs);
    }
    private static volatile boolean lastDesiredOverlayDetach = false;
    private static volatile long overlayDesiredStateSinceElapsedMs = 0L;
    static final long WAKE_RECOVERY_DEDUP_MS = 9_000L;
    private static final java.util.concurrent.atomic.AtomicLong lastWakeRecoveryStartedAtMs =
            new java.util.concurrent.atomic.AtomicLong(0L);

    static boolean tryAcquireWakeRecoveryWindow(long nowMs) {
        while (true) {
            long prev = lastWakeRecoveryStartedAtMs.get();
            if (prev > 0L && nowMs >= prev && (nowMs - prev) < WAKE_RECOVERY_DEDUP_MS) {
                return false;
            }
            if (lastWakeRecoveryStartedAtMs.compareAndSet(prev, nowMs > 0L ? nowMs : 1L)) {
                return true;
            }
        }
    }

    static boolean isOverlayDesiredStateDebounced(boolean desiredDetach, long nowElapsed) {
        if (desiredDetach != lastDesiredOverlayDetach) {
            lastDesiredOverlayDetach = desiredDetach;
            overlayDesiredStateSinceElapsedMs = nowElapsed > 0L ? nowElapsed : 1L;
            return false;
        }
        long since = overlayDesiredStateSinceElapsedMs;
        if (since <= 0L || nowElapsed < since) {
            overlayDesiredStateSinceElapsedMs = nowElapsed > 0L ? nowElapsed : 1L;
            return false;
        }
        return (nowElapsed - since) >= OVERLAY_STATE_DEBOUNCE_MS;
    }

    private static boolean isOverlayDesiredStateDebouncedFor(boolean desiredDetach, long nowElapsed, long debounceMs) {
        if (desiredDetach != lastDesiredOverlayDetach) {
            lastDesiredOverlayDetach = desiredDetach;
            overlayDesiredStateSinceElapsedMs = nowElapsed > 0L ? nowElapsed : 1L;
            return false;
        }
        long since = overlayDesiredStateSinceElapsedMs;
        if (since <= 0L || nowElapsed < since) {
            overlayDesiredStateSinceElapsedMs = nowElapsed > 0L ? nowElapsed : 1L;
            return false;
        }
        return (nowElapsed - since) >= debounceMs;
    }

    static void resetOverlayDebounceForTest() {
        lastDesiredOverlayDetach = false;
        overlayDesiredStateSinceElapsedMs = 0L;
        lastAppliedLocalDpiPort = -1;
        lastWakeRecoveryStartedAtMs.set(0L);
    }
    private static volatile Context appContext = null;

    static Context getAppContext() {
        return appContext;
    }
    private static volatile ProxyItem startupSavedProxy;
    private static final AtomicBoolean initialized = new AtomicBoolean(false);
    private static final AtomicBoolean fetchingSources = new AtomicBoolean(false);
    private static final java.util.concurrent.atomic.AtomicLong networkProbeEpoch =
            new java.util.concurrent.atomic.AtomicLong();
    private static volatile long lastSourceFetchAt;
    private static volatile long lastSourceFetchAttemptAt = 0L;
    private static volatile int consecutiveEmptySourceFetches = 0;
    static final long[] CELLULAR_EMPTY_SOURCE_BACKOFF_MS = {
        2L * 60_000L,
        5L * 60_000L,
        15L * 60_000L,
        30L * 60_000L
    };
    static final long WIFI_EMPTY_SOURCE_BACKOFF_MS = 2L * 60_000L;
    private static volatile int sourceRound;
    private static volatile SourceBatch lastSourceBatch;
    private static final AtomicBoolean harvestingRelays = new AtomicBoolean(false);
    private static final AtomicBoolean networkCallbackRegistered = new AtomicBoolean(false);
    private static volatile Object networkCallback;
    private static volatile long lastActiveNetworkHandle = -1L;
    private static volatile boolean initialNetworkSeen = false;
    private static volatile boolean defaultNetworkLost = false;
    private static volatile boolean lastNetworkValidated = false;
    private static volatile String lastLinkSignature = "";
    static final long MIN_WATCHDOG_FORCE_RECONNECT_COOLDOWN_MS = 35_000L;
    private static volatile long lastWatchdogForceReconnectElapsedMs = 0L;

    /** True when Android reported default network loss (airplane mode / zero connectivity). */
    public static boolean isNetworkOffline() {
        return defaultNetworkLost;
    }

    static void setNetworkOfflineForTest(boolean offline) {
        defaultNetworkLost = offline;
    }

    private static void publishNetworkWinnerFingerprint(boolean cellular, String iface, boolean overlayVpn) {
        try {
            String fp = ColgramNetworkWinnerCache.buildFingerprint(cellular, iface, overlayVpn);
            ColgramNetworkWinnerCache.setActiveFingerprint(appContext, fp);
        } catch (Throwable ignored) {}
    }

    static boolean shouldSkipWatchdogTick(boolean warpEnabled, boolean inForeground,
                                          boolean networkOffline, boolean screenInteractive) {
        return warpEnabled || !inForeground || networkOffline || !screenInteractive;
    }

    static boolean shouldSuppressWatchdogForceReconnect(boolean hasLiveMainDc,
                                                        boolean hasRecentRx,
                                                        long lastForceReconnectAtMs,
                                                        long nowElapsedMs) {
        if (hasLiveMainDc || hasRecentRx) {
            return true;
        }
        return lastForceReconnectAtMs > 0L
                && nowElapsedMs >= lastForceReconnectAtMs
                && (nowElapsedMs - lastForceReconnectAtMs) < MIN_WATCHDOG_FORCE_RECONNECT_COOLDOWN_MS;
    }

    private static long networkHandleOf(Network network) {
        if (network == null) return -1L;
        if (android.os.Build.VERSION.SDK_INT >= 23) {
            try { return network.getNetworkHandle(); } catch (Throwable ignored) {}
        }
        return network.hashCode();
    }

    // Live-verified fast RU/CIS-reachable public feeds (tested HTTP 200 < 800ms); an entry is never
    // marked working until Telegram's protocol check succeeds.
    private static final String[] PROXY_SOURCES_MTPROTO_LINKS = {
        "https://fastly.jsdelivr.net/gh/ALIILAPRO/MTProtoProxy@main/mtproto.txt",
        "https://fastly.jsdelivr.net/gh/SoliSpirit/mtproto@master/all_proxies.txt",
        "https://cdn.jsdelivr.net/gh/neobxod/mtproto-for-telegram@master/all_proxies.txt",
        "https://gcore.jsdelivr.net/gh/dubblebyte/free-mtproto-proxies@main/all_proxies.txt",
        "https://fastly.jsdelivr.net/gh/tgmtproxy/telegram-mtproto-proxy-list@main/proxies.txt",
        "https://zakky8.github.io/mtproto-proxy-pro/censorship_resistant.txt",
        "https://gcore.jsdelivr.net/gh/SoliSpirit/mtproto@master/all_proxies.txt",
        "https://gcore.jsdelivr.net/gh/ALIILAPRO/MTProtoProxy@main/mtproto.txt",
        "https://gcore.jsdelivr.net/gh/tgmtproxy/telegram-mtproto-proxy-list@main/proxies.txt",
        "https://fastly.jsdelivr.net/gh/dubblebyte/free-mtproto-proxies@main/all_proxies.txt",
        "https://cdn.jsdelivr.net/gh/SoliSpirit/mtproto@master/all_proxies.txt",
        "https://cdn.jsdelivr.net/gh/ALIILAPRO/MTProtoProxy@main/mtproto.txt",
        "https://raw.githubusercontent.com/ALIILAPRO/MTProtoProxy/main/mtproto.txt",
        "https://raw.githubusercontent.com/SoliSpirit/mtproto/master/all_proxies.txt",
        "https://raw.githubusercontent.com/dubblebyte/free-mtproto-proxies/main/all_proxies.txt",
        "https://raw.githubusercontent.com/tgmtproxy/telegram-mtproto-proxy-list/main/proxies.txt",
    };
    private static final String[] PROXY_SOURCES_MTPROTO_JSON = {
        "https://fastly.jsdelivr.net/gh/dubblebyte/free-mtproto-proxies@master/proxies.json",
        "https://gcore.jsdelivr.net/gh/dubblebyte/free-mtproto-proxies@master/proxies.json",
        "https://cdn.jsdelivr.net/gh/dubblebyte/free-mtproto-proxies@master/proxies.json",
        "https://zakky8.github.io/mtproto-proxy-pro/proxies.json",
    };
    private static final String[] PROXY_SOURCES_SOCKS = {
        "https://fastly.jsdelivr.net/gh/monosans/proxy-list@main/proxies/socks5.txt",
        "https://api.openproxylist.xyz/socks5.txt",
        "https://api.proxyscrape.com/v4/free-proxy-list/get?request=display_proxies&protocol=socks5&proxy_format=ipport&format=text&timeout=5000",
        "https://proxylist.geonode.com/api/proxy-list?protocols=socks5&limit=80&page=1&sort_by=lastChecked&sort_type=desc",
        "https://fastly.jsdelivr.net/gh/vakhov/fresh-proxy-list@master/socks5.txt",
        "https://fastly.jsdelivr.net/gh/ErcinDedeoglu/proxies@main/proxies/socks5.txt",
        "https://gcore.jsdelivr.net/gh/Zaeem20/FREE_PROXIES_LIST@master/socks5.txt",
        "https://proxyspace.pro/socks5.txt",
        "https://cdn.jsdelivr.net/gh/proxifly/free-proxy-list@main/proxies/protocols/socks5/data.txt",
        "https://gcore.jsdelivr.net/gh/TheSpeedX/PROXY-List@master/socks5.txt",
        "https://api.proxyscrape.com/v2/?request=displayproxies&protocol=socks5&timeout=5000&country=all",
        "https://gcore.jsdelivr.net/gh/monosans/proxy-list@main/proxies/socks5.txt",
        "https://cdn.jsdelivr.net/gh/proxyscrape/free-proxy-list@main/proxies/protocols/socks5/data.txt",
        "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/socks5.txt",
    };

    /** Reachable public tunnels let us test and, if needed, chain a Telegram proxy. */
    private static final String[] RELAY_SOURCES_HTTP = {
        "https://gcore.jsdelivr.net/gh/monosans/proxy-list@main/proxies/http.txt",
        "https://fastly.jsdelivr.net/gh/vakhov/fresh-proxy-list@master/http.txt",
        "https://gcore.jsdelivr.net/gh/TheSpeedX/PROXY-List@master/http.txt",
        "https://cdn.jsdelivr.net/gh/Zaeem20/FREE_PROXIES_LIST@master/http.txt",
        "https://cdn.jsdelivr.net/gh/iplocate/free-proxy-list@main/protocols/http.txt",
        "https://cdn.jsdelivr.net/gh/proxifly/free-proxy-list@main/proxies/protocols/http/data.txt",
        "https://raw.githubusercontent.com/iplocate/free-proxy-list/main/protocols/http.txt",
        "https://raw.githubusercontent.com/proxifly/free-proxy-list/main/proxies/protocols/http/data.txt",
        "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/http.txt",
        "https://raw.githubusercontent.com/hproxy-com/free-proxy-list/main/http.txt",
        "https://raw.githubusercontent.com/jetkai/proxy-list/main/online-proxies/txt/proxies-http.txt",
        "https://raw.githubusercontent.com/zloi-user/hideip.me/main/http.txt",
        "https://raw.githubusercontent.com/Thordata/awesome-free-proxy-list/HEAD/proxies/http.txt",
        "https://raw.githubusercontent.com/ProxyScrape/free-proxy-list/HEAD/proxies/protocols/http/data.txt",
        "https://raw.githubusercontent.com/VPSLabCloud/VPSLab-Free-Proxy-List/HEAD/http_all.txt",
        "https://raw.githubusercontent.com/sakha1370/OpenRay/HEAD/output/kind/http.txt",
        "https://raw.githubusercontent.com/Zaeem20/FREE_PROXIES_LIST/HEAD/http.txt",
        "https://raw.githubusercontent.com/monosans/proxy-list/HEAD/proxies/http.txt"
    };
    /** CG38 RC3: Deduplicated fast curated SOCKS5 relay feeds (zero mirror duplication in wave 0). */
    static final String[] RELAY_SOURCES_SOCKS = {
        "https://fastly.jsdelivr.net/gh/monosans/proxy-list@main/proxies/socks5.txt",
        "https://api.openproxylist.xyz/socks5.txt",
        "https://api.proxyscrape.com/v4/free-proxy-list/get?request=display_proxies&protocol=socks5&proxy_format=ipport&format=text&timeout=5000",
        "https://proxylist.geonode.com/api/proxy-list?protocols=socks5&limit=80&page=1&sort_by=lastChecked&sort_type=desc",
        "https://fastly.jsdelivr.net/gh/vakhov/fresh-proxy-list@master/socks5.txt",
        "https://fastly.jsdelivr.net/gh/ErcinDedeoglu/proxies@main/proxies/socks5.txt",
        "https://gcore.jsdelivr.net/gh/Zaeem20/FREE_PROXIES_LIST@master/socks5.txt",
        "https://proxyspace.pro/socks5.txt",
        "https://cdn.jsdelivr.net/gh/proxifly/free-proxy-list@main/proxies/protocols/socks5/data.txt",
        "https://gcore.jsdelivr.net/gh/TheSpeedX/PROXY-List@master/socks5.txt",
    };
    private static final int MAX_RELAYS = 16;
    private static final int MAX_STARTUP_MTPROTO_FEEDS = 3;
    private static final int MAX_STARTUP_JSON_FEEDS = 2;
    /**
     * Six SOCKS feeds, not three.
     *
     * <p>The first three entries in the list are raw harvested lists - "TheSpeedX/SOCKS-List",
     * "hookzof/socks5_list" and "r00tee/Proxy-List" - and they deliver host:port pairs with nothing
     * behind them. Every SOCKS entry they contributed in a measured run died on arrival:
     *
     * <p>    native check 45.95.233.88:1082      -> dead (1)
     * <p>    native check 151.243.224.12:1080    -> dead (3)
     * <p>    native check 172.81.111.156:10001  -> dead (3)
     * <p>    native check 152.32.219.123:10808  -> dead (2)
     *
     * <p>So the startup budget was spent entirely on lists that cannot produce a usable node, while
     * the sources that filter for liveness - "jetkai/proxy-list/online-proxies" among them - sit
     * further down and were never fetched. Six costs a few more requests at startup and is what it
     * takes to reach a feed whose entries answer.
     */
    private static final int MAX_STARTUP_SOCKS_FEEDS = 6;
    private static final int MAX_STARTUP_RELAY_FEEDS = 4;

    /** Separate budgets stop generic SOCKS lists from evicting every MTProto candidate. */
    // Bounded per-feed sampling keeps a much wider source set without turning one giant list
    // into a minute-long probe sweep: 20 x 75 links + 4 x 100 JSON; 19 x 65 SOCKS.
    private static final int MAX_MTPROTO_CANDIDATES = 512;
    private static final int MAX_SOCKS_CANDIDATES = 512;
    /** Reserve one separate slot for the verified local-over-relay SOCKS route. */
    private static final int MAX_LOCAL_RELAY_ROUTES = 1;
    private static final int MAX_POOL_SIZE = 1 + MAX_MTPROTO_CANDIDATES
            + MAX_SOCKS_CANDIDATES + MAX_LOCAL_RELAY_ROUTES;
    /** How many entries the stock proxy list (and Telegram's own rotator) gets to see.
     *
     * Publishing the whole pool (1700+ entries) pushed Telegram's own proxy screen controls
     * — "Использовать прокси" and "Использовать прокси для звонков" — below a mile-long list,
     * which read as "the buttons disappeared". The rotator only ever needs the best few, so
     * the stock screen gets the top of the pool, verified entries first. */
    private static final int MAX_PUBLISHED_TO_STOCK = 60;
    private static final String KEY_PROXY_MANUALLY_DISABLED = "colgram_proxy_manually_disabled";

    /**
     * True while Colgram, not the user, has taken Telegram's own rotator off.
     *
     * <p>Read by {@link #enableStockRotation(Context)} to refuse to hand the rotator back while the
     * route that displaced it is still being applied. Only an explicit stock-proxy action clears it.
     */
    private static volatile boolean stockRotationPausedByColgram = false;
    /** Entries verified alive and kept across restarts. */
    private static final int MAX_REMEMBERED_ALIVE = 64;
    /** Maximum freshly-verified working SOCKS5/HTTP relays persisted for strict-L3 LTE fallback. */
    private static final int MAX_REMEMBERED_RELAYS = 40;
    private static final Object periodicTasksLock = new Object();
    private static java.util.concurrent.ScheduledFuture<?> localRouteWatchTask;
    private static java.util.concurrent.ScheduledFuture<?> poolSweepTask;
    private static java.util.concurrent.ScheduledFuture<?> healthCheckTask;
    private static java.util.concurrent.ScheduledFuture<?> watchdogTask;
    private static java.util.concurrent.ScheduledFuture<?> feedRefreshTask;

    private static ProxyItem loadStartupSavedProxy(Context ctx) {
        if (ctx == null) return null;
        try {
            SharedPreferences startupPrefs = ctx.getSharedPreferences("mainconfig", Context.MODE_PRIVATE);
            if (safePrefBoolean(startupPrefs, "proxy_enabled", false)
                    && !safePrefBoolean(startupPrefs, "proxy_auto_applied", false)) {
                return findSavedProxy(startupPrefs);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean hasExternalSavedStartupProxy(ProxyItem saved) {
        return !ColgramConfig.isWarpEnabled() && !isUserProxyDisabled()
                && saved != null && !isInternalLoopbackEndpoint(saved);
    }

    private static void detectInitialTransportFastSync(Context context) {
        if (context == null) return;
        try {
            Object service = context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (!(service instanceof ConnectivityManager)) return;
            ConnectivityManager manager = (ConnectivityManager) service;
            android.net.NetworkCapabilities caps = null;
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                Network active = manager.getActiveNetwork();
                if (active != null) {
                    caps = manager.getNetworkCapabilities(active);
                }
            }
            if (caps == null || caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                caps = findPhysicalNetworkCapabilities(manager);
            }
            if (caps != null && !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                int transport = classifyTransport(caps);
                if (transport != TRANSPORT_NONE) {
                    lastConfirmedTransport = transport;
                }
                boolean cellular = (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)
                        && !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI))
                        || isMeteredWifiHotspot(caps);
                ColgramDpiBypass.setCellularNetwork(cellular);
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Main entry point — called from ColgramHookHandler.init() on app startup.
     */
    public static void activateBuiltinProxy(final Context context) {
        if (context == null || !initialized.compareAndSet(false, true)) return;
        appContext = context.getApplicationContext();
        processActivationAtElapsedMs = safeClockMs();
        // Handed to the MASQUE client so its availability probe can answer from the package without
        // loading the library into this process - see ColgramMasqueNative.isAvailableForProbe().
        ColgramMasqueNative.setProbeContext(appContext);
        // Detect active physical transport synchronously (<1ms single Binder read) BEFORE setAppContext()
        // and startImmediately() so persisted transport hints & WSS warmUp immediately use the right
        // transport without a subsequent PREWARMED_POOL.clearAll() wipe.
        detectInitialTransportFastSync(appContext);
        // Bind 127.0.0.1:9876 synchronously (<2ms loopback ServerSocket bind) and resolve any saved
        // external proxy BEFORE ConnectionsManager.init() so tgnet never dials blocked direct DC IPs
        // or tears down sessions twice on cold start.
        if (isNetPulseV2()) {
            try { ColgramDpiBypass.setAppContext(appContext); } catch (Throwable t) { Log.e(TAG, "DPI setAppContext failed", t); }
            try { ColgramTelegramDcAddresses.init(appContext); } catch (Throwable t) { Log.e(TAG, "V2 DcAddresses init failed", t); }
            boolean coldThirdPartyVpn = false;
            Network coldPhysNet = null;
            android.net.NetworkCapabilities coldPhysCaps = null;
            long coldPhysHandle = 0L;
            try {
                if (android.os.Build.VERSION.SDK_INT >= 23 && appContext != null) {
                    Object svc = appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
                    if (svc instanceof ConnectivityManager) {
                        ConnectivityManager cm = (ConnectivityManager) svc;
                        Network activeNet = cm.getActiveNetwork();
                        android.net.NetworkCapabilities ac = activeNet != null ? cm.getNetworkCapabilities(activeNet) : null;
                        if (NetworkCallbackBridge.isThirdPartyVpnCaps(ac)) {
                            coldThirdPartyVpn = true;
                        } else if (activeNet != null && ac != null
                                && !ac.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                                && ac.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                            coldPhysNet = activeNet;
                            coldPhysCaps = ac;
                            coldPhysHandle = networkHandleOf(activeNet);
                        }
                    }
                }
            } catch (Throwable ignored) {}
            if (!coldThirdPartyVpn
                    && (ColgramWarpMasqueTunnel.hasAuthoritativeExternalVpn(appContext)
                            || (shouldDetachLocalBaseForOverlay(appContext) && hasThirdPartyVpn(appContext)))) {
                coldThirdPartyVpn = true;
            }
            final boolean seededCellular = ColgramDpiBypass.isCellularNetwork();
            if (coldThirdPartyVpn) {
                NetworkCallbackBridge.seedThirdPartyVpnState(true);
                lastSystemVpnResult = true;
                lastSystemVpnCheckedAtMs = safeClockMs();
                lastActiveNetworkHandle = -1L;
                try { ColgramDpiBypass.primeOverlayVpnHint(true); } catch (Throwable ignored) {}
                try { org.colgram.core.net.MasqueH2Engine.setSuspendedForExternalVpn(true); } catch (Throwable ignored) {}
                try { org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(null, 0L); } catch (Throwable ignored) {}
            } else {
                try { org.colgram.core.net.MasqueH2Engine.setSuspendedForExternalVpn(false); } catch (Throwable ignored) {}
                if (coldPhysNet != null) {
                    lastActiveNetworkHandle = coldPhysHandle;
                    int coldTransport = classifyTransport(coldPhysCaps);
                    if (coldTransport != TRANSPORT_NONE) {
                        lastConfirmedTransport = coldTransport;
                    }
                    try {
                        org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(coldPhysNet, coldPhysHandle);
                    } catch (Throwable ignored) {}
                }
                try { org.colgram.core.net.MasqueH2Engine.seedInitialTransport(seededCellular); } catch (Throwable ignored) {}
                try { ColgramDpiBypass.startImmediately(); } catch (Throwable t) { Log.e(TAG, "V2 startImmediately failed", t); }
            }
            try {
                ProxyItem savedAtBoot = loadStartupSavedProxy(appContext);
                startupSavedProxy = savedAtBoot;
                boolean syncLocalBaseEnsured = false;
                if (hasExternalSavedStartupProxy(savedAtBoot)) {
                    final long startupEpoch = ColgramRouteEpoch.snapshot();
                    final ProxyItem savedExt = savedAtBoot;
                    if (mainHandler != null) {
                        mainHandler.post(() -> selectUserProxyForEpoch(appContext, savedExt, startupEpoch, false));
                    } else {
                        selectUserProxyForEpoch(appContext, savedExt, startupEpoch, false);
                    }
                } else if (coldThirdPartyVpn || shouldDetachLocalBaseForOverlay(appContext)) {
                    try { detachLocalBaseRouteForOverlay(appContext, "cold-start-overlay"); } catch (Throwable t) { Log.e(TAG, "V2 detachLocalBaseRouteForOverlay failed", t); }
                } else if (ColgramDpiBypass.isBound() && !ColgramConfig.isWarpEnabled()) {
                    try {
                        ensureLocalBaseRoute(appContext);
                        syncLocalBaseEnsured = true;
                    } catch (Throwable t) { Log.e(TAG, "V2 ensureLocalBaseRoute failed", t); }
                }
                coldStartLocalBaseRouteEnsured.set(syncLocalBaseEnsured);
            } catch (Throwable t) {
                Log.e(TAG, "V2 cold-start proxy route setup failed", t);
            }
            ensureMasqueConnectedListenerRegistered();
            ensureV2OverlayWatchdogRunning();
            if (!coldThirdPartyVpn && ColgramDpiBypass.isCellularNetwork() != seededCellular) {
                try {
                    org.colgram.core.net.MasqueH2Engine.onNetworkChanged(
                            !defaultNetworkLost, ColgramDpiBypass.isCellularNetwork(), false);
                } catch (Throwable ignored) {}
            }
            startupBootstrapExecutor.execute(() -> {
                try { registerNetworkCallback(appContext); } catch (Throwable t) { Log.e(TAG, "registerNetworkCallback failed", t); }
            });
            return;
        }
        try { ColgramDpiBypass.setAppContext(appContext); } catch (Throwable t) { Log.e(TAG, "DPI setAppContext failed", t); }
        boolean v1ColdExternalVpn = hasSystemVpn(appContext)
                || ColgramWarpMasqueTunnel.hasAuthoritativeExternalVpn(appContext)
                || hasThirdPartyVpn(appContext);
        if (!v1ColdExternalVpn) {
            try { ColgramDpiBypass.startImmediately(); } catch (Throwable t) { Log.e(TAG, "Sync DPI startImmediately failed", t); }
        }
        try {
            ProxyItem savedAtBoot = loadStartupSavedProxy(appContext);
            startupSavedProxy = savedAtBoot;
            boolean syncLocalBaseEnsured = false;
            if (!hasExternalSavedStartupProxy(savedAtBoot)) {
                if (v1ColdExternalVpn || shouldDetachLocalBaseForOverlay(appContext)) {
                    try { detachLocalBaseRouteForOverlay(appContext, "cold-start-overlay"); } catch (Throwable t) { Log.e(TAG, "Sync detachLocalBaseRouteForOverlay failed", t); }
                } else if (ColgramDpiBypass.isBound() && !ColgramConfig.isWarpEnabled()) {
                    try {
                        ensureLocalBaseRoute(appContext);
                        syncLocalBaseEnsured = true;
                    } catch (Throwable t) { Log.e(TAG, "Sync ensureLocalBaseRoute failed", t); }
                }
            }
            coldStartLocalBaseRouteEnsured.set(syncLocalBaseEnsured);
        } catch (Throwable t) {
            Log.e(TAG, "Cold-start proxy route setup failed", t);
        }
        scheduleBackgroundProxyCheck(PROXY_START_DELAY_MS);
        startupBootstrapExecutor.execute(() -> {
            try { ColgramDpiBypass.setAppContext(appContext); } catch (Throwable t) { Log.e(TAG, "DPI setAppContext failed", t); }
            try { registerNetworkCallback(appContext); } catch (Throwable t) { Log.e(TAG, "registerNetworkCallback failed", t); }
            try { ColgramTelegramDcAddresses.init(appContext); } catch (Throwable t) { Log.e(TAG, "DcAddresses init failed", t); }
            try {
                boolean extVpnNow = hasSystemVpn(appContext)
                        || ColgramWarpMasqueTunnel.hasAuthoritativeExternalVpn(appContext)
                        || hasThirdPartyVpn(appContext);
                if (!ColgramDpiBypass.isBound() && !extVpnNow) {
                    ColgramDpiBypass.startImmediately();
                }
                if (ColgramDpiBypass.awaitReady(500L)
                        && !hasExternalSavedStartupProxy(startupSavedProxy)
                        && !ColgramConfig.isWarpEnabled()
                        && currentActiveProxy == null
                        && !coldStartLocalBaseRouteEnsured.get()) {
                    if (coldStartLocalBaseRouteEnsured.compareAndSet(false, true)) {
                        if (mainHandler != null) mainHandler.post(() -> ensureLocalBaseRoute(appContext));
                        else ensureLocalBaseRoute(appContext);
                    }
                }
            } catch (Throwable t) {
                Log.e(TAG, "Early DPI startImmediately failed", t);
            }
            try { ColgramDohResolver.prefetchCriticalHosts(); } catch (Throwable ignored) {}
            try { ColgramTelegramWsBridge.warmUp(); } catch (Throwable ignored) {}
            // CG37: Pure local direct bypass (.220 TLS 1.3 spoofed-SNI WSS + local DPI) is 100%
            // self-sufficient on startup. Only probe remembered public L3 relays on cold start when
            // the user opted into auto-proxy OR a recent persisted strict-L3 carrier hint exists.
            try {
                if (ColgramDpiBypass.isCellularNetwork()
                        && !ColgramConfig.isWarpEnabled()
                        && !isBackgroundCellularCatalogSuppressed()
                        && (ColgramConfig.isAutoProxyEnabled()
                                || ColgramDpiBypass.hasRecentPersistedStrictL3Hint())) {
                    if (ColgramDpiBypass.hasRecentPersistedStrictL3Hint()) {
                        // CG42: Immediately pre-start LocalMasqueH2Bridge in parallel on cold start
                        // when strict-L3 LTE hint is persisted so MASQUE is warm before tgnet dials!
                        executor.execute(() -> maybeStartAutoWarpMasqueH2LocalBridge(appContext));
                    }
                    if (!ColgramDpiBypass.isWsPreferredForCurrentTransport()) {
                        ColgramDpiBypass.triggerL3WhitelistProbeAsync();
                    }
                    initVerifiedPool();
                    int probeCap = ColgramDpiBypass.hasRecentPersistedStrictL3Hint() ? 6 : 4;
                    fastProbeRememberedRelaysFirst(probeCap);
                }
            } catch (Throwable ignored) {}
            try {
                if (startupSavedProxy == null) {
                    startupSavedProxy = loadStartupSavedProxy(appContext);
                }
            } catch (Throwable ignored) {}
            try { ColgramBootJobService.scheduleProxyRefresh(appContext); } catch (Throwable ignored) {}
            try { ensureLocalWatchSchedulerRunning(); } catch (Throwable ignored) {}
        });

        // Everything below touches sockets: binding the local DPI listener,
        // probing proxies over TCP, and flipping Telegram's proxy settings (which
        // makes MTProto tear down and rebuild its connections). Running that
        // during application startup races Telegram's native ConnectionSocket for
        // process-wide file descriptors and trips bionic's fdsan guard, aborting
        // the process inside libtmessages.49.so. Defer the whole block until the
        // network stack has settled.
        final long startupEpoch = ColgramRouteEpoch.snapshot();
        STARTUP_DEFERRED.execute(() -> {
            try {
                Thread.sleep(STARTUP_ACTIVATION_DELAY_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
            try {
                activateBuiltinProxyNow(startupEpoch);
            } catch (Throwable t) {
                Log.e(TAG, "Deferred proxy activation failed", t);
            }
        });
    }

    private static void registerNetworkCallback(Context context) {
        if (context == null || !networkCallbackRegistered.compareAndSet(false, true)) return;
        Object service = context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (!(service instanceof ConnectivityManager)) {
            networkCallbackRegistered.set(false);
            return;
        }
        ConnectivityManager manager = (ConnectivityManager) service;
        updateTransportCapabilities(manager, null);
        try {
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                Network activeNet = manager.getActiveNetwork();
                if (activeNet != null) {
                    android.net.NetworkCapabilities activeCaps = manager.getNetworkCapabilities(activeNet);
                    boolean isVpnNet = activeCaps != null
                            && activeCaps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN);
                    boolean thirdPartyVpn = NetworkCallbackBridge.isThirdPartyVpnCaps(activeCaps);
                    NetworkCallbackBridge.seedThirdPartyVpnState(thirdPartyVpn);
                    android.net.NetworkCapabilities physicalCaps =
                            isVpnNet ? findPhysicalNetworkCapabilities(manager) : activeCaps;
                    int initialTransport = classifyTransport(physicalCaps);
                    if (initialTransport != TRANSPORT_NONE) {
                        lastConfirmedTransport = initialTransport;
                    }
                    if (!isVpnNet && !isOwnSystemDpiVpn(activeCaps)) {
                        lastActiveNetworkHandle = networkHandleOf(activeNet);
                        lastNetworkValidated = activeCaps != null
                                && activeCaps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                        lastLinkSignature = linkSignatureOf(manager, activeNet);
                        String iface = interfaceNameOf(lastLinkSignature);
                        if (!iface.isEmpty()) {
                            lastConfirmedIface = iface;
                        }
                        if (isNetPulseV2() && activeCaps != null
                                && activeCaps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                            org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(
                                    activeNet, lastActiveNetworkHandle);
                        }
                    } else if (isNetPulseV2() && thirdPartyVpn) {
                        lastActiveNetworkHandle = -1L;
                        org.colgram.core.net.MasqueH2Engine.setSuspendedForExternalVpn(true);
                        org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(null, 0L);
                        if (appContext != null && shouldDetachLocalBaseForOverlay(appContext)
                                && (!localBaseDetachedForOverlay || !isTgnetProxyDetached())) {
                            detachLocalBaseRouteForOverlay(appContext, "register-callback-third-party-vpn");
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            networkCallback = NetworkCallbackBridge.register(manager);
        } catch (Throwable t) {
            networkCallbackRegistered.set(false);
            Log.w(TAG, "could not observe network changes: " + t);
        }
    }

    private static boolean isOwnVpnPermissionHeld(Context ctx) {
        if (ctx == null) return true;
        return !ColgramWarpMasqueTunnel.hasRevokedMarker(ctx);
    }

    private static boolean hasOwnLiveNonRevokedTun(Context ctx) {
        if (ColgramDpiBypass.activeSystemDpiVpn() != null) {
            return true;
        }
        if (ctx != null && ColgramWarpMasqueTunnel.hasRevokedMarker(ctx)) {
            return false;
        }
        if (ColgramWarpTunnel.isUp() || ColgramWarpMasqueTunnel.isStateUpRaw()) {
            return true;
        }
        if (ctx != null && "starting".equals(ColgramCallSocksTunnel.systemDpiStatus(ctx))) {
            return true;
        }
        return ColgramWarpMasqueTunnel.isStartingOrReconnecting()
                && (ctx == null || ColgramWarpMasqueTunnel.isMasqueProcessAlive(ctx, 0));
    }

    /** Returns true iff ConnectivityManager reports a VPN explicitly owned by another UID (>0, != myUid). */
    private static boolean hasForeignOwnerUidVpn(ConnectivityManager manager) {
        if (manager == null) return false;
        try {
            Network active = manager.getActiveNetwork();
            if (active != null) {
                android.net.NetworkCapabilities caps = manager.getNetworkCapabilities(active);
                if (classifyVpnOwnerUid(caps) < 0) return true;
            }
            Network[] all = manager.getAllNetworks();
            if (all != null) {
                for (Network net : all) {
                    if (net == null || net.equals(active)) continue;
                    android.net.NetworkCapabilities caps = manager.getNetworkCapabilities(net);
                    if (classifyVpnOwnerUid(caps) < 0) return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * Classifies a VPN {@link android.net.NetworkCapabilities} by API 30+ {@code getOwnerUid()}:
     * returns {@code +1} if owned by this app UID (own WARP or System-DPI VPN), {@code -1} if owned
     * by a distinct app UID (third-party VPN), or {@code 0} when unavailable (SDK &lt; 30 / JVM / system).
     */
    private static int classifyVpnOwnerUid(android.net.NetworkCapabilities caps) {
        if (caps == null || !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
            return 0;
        }
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            try {
                int ownerUid = caps.getOwnerUid();
                if (ownerUid > 0) {
                    return ownerUid == android.os.Process.myUid() ? 1 : -1;
                }
            } catch (Throwable ignored) {}
        }
        return 0;
    }

    private static boolean isOwnWarpVpnActuallyOwned(Context ctx) {
        if (ColgramWarpTunnel.isUp()) {
            return true;
        }
        boolean stopping = isOwnWarpVpnStopping();
        boolean startingOrReconnecting = ColgramWarpTunnel.isReconnecting()
                || ColgramWarpMasqueTunnel.isStartingOrReconnecting()
                || ColgramRouteControl.WARP_GATE.isPending();
        if (!stopping && !startingOrReconnecting) {
            return false;
        }
        if (!isOwnVpnPermissionHeld(ctx)
                || (ctx != null && ColgramWarpMasqueTunnel.hasAuthoritativeExternalVpn(ctx))) {
            if (stopping) {
                clearOwnWarpVpnStopping();
            }
            return false;
        }
        // During own-WARP teardown grace, netd may still report our dying tun0 for ~200-500ms
        // after :colgram_masque exits; absence of revoke marker and foreign VPN confirms ownership.
        if (stopping) {
            return true;
        }
        return ctx == null || ColgramWarpMasqueTunnel.isMasqueProcessAlive(ctx, 0);
    }

    private static boolean isOwnSystemDpiVpn(android.net.NetworkCapabilities caps) {
        if (caps == null || !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
            return false;
        }
        if (ColgramDpiBypass.isSubscriptionVpnActive() || isOwnWarpVpnActuallyOwned(appContext)) {
            return false;
        }
        int ownerClass = classifyVpnOwnerUid(caps);
        if (ownerClass < 0) {
            return false;
        }
        String st = ColgramCallSocksTunnel.systemDpiStatus(appContext);
        boolean sysDpiActive = ColgramDpiBypass.activeSystemDpiVpn() != null
                || "starting".equals(st) || "running".equals(st) || "stopping".equals(st);
        if (ownerClass > 0) {
            return sysDpiActive;
        }
        // Fail-closed when ownerClass == 0 (redacted ownerUid <= 0 or API < 30):
        // only claim ownership if Colgram holds a live, non-revoked System-DPI TUN/service.
        return sysDpiActive && (hasOwnLiveNonRevokedTun(appContext)
                || ("running".equals(st) && ColgramDpiBypass.activeSystemDpiVpn() != null));
    }

    public static void onSubscriptionVpnStateChanged(Context context, boolean active) {
        final Context ctx = context != null ? context.getApplicationContext() : appContext;
        if (ctx != null) appContext = ctx;
        ColgramDpiBypass.setSubscriptionVpnActive(active);
        invalidateSystemVpnCache();
        ColgramDpiBypass.invalidateOverlayVpnCache();
        if (active) {
            if (isNetPulseV2()) {
                try { org.colgram.core.net.MasqueH2Engine.setSuspendedForExternalVpn(true); } catch (Throwable ignored) {}
                try { org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(null, 0L); } catch (Throwable ignored) {}
            }
            if (ctx != null && shouldDetachLocalBaseForOverlay(ctx)) {
                detachLocalBaseRouteForOverlay(ctx, "subscription-vpn-up");
            }
            executor.execute(() -> tgnetSoftResume("subscription-vpn-up"));
        } else {
            if (ctx != null && !hasSystemVpn(ctx) && !isWarpActivelyOwningRoute()) {
                if (isNetPulseV2()) {
                    try { org.colgram.core.net.MasqueH2Engine.setSuspendedForExternalVpn(false); } catch (Throwable ignored) {}
                }
                Runnable restore = () -> {
                    if (!ColgramDpiBypass.isSubscriptionVpnActive() && !shouldDetachLocalBaseForOverlay(ctx)) {
                        ensureLocalBaseRoute(ctx);
                    }
                    executor.execute(() -> tgnetSoftResume("subscription-vpn-down"));
                };
                if (mainHandler != null && Looper.myLooper() != Looper.getMainLooper()) {
                    mainHandler.post(restore);
                } else {
                    restore.run();
                }
            }
        }
    }

    private static void persistProxyEnabledStateAllAccounts(Context ctx, boolean enabled) {
        if (ctx == null) return;
        for (int account = 0; account < colgramAccountSlots; account++) {
            ctx.getSharedPreferences(account == 0 ? "mainconfig" : "mainconfig" + account, Context.MODE_PRIVATE)
                    .edit().putBoolean("proxy_enabled", enabled).apply();
        }
    }

    private static final java.util.concurrent.ConcurrentHashMap<Network, android.net.NetworkCapabilities> CACHED_PHYSICAL_CAPS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Network, android.net.LinkProperties> CACHED_PHYSICAL_LP =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final AtomicBoolean physicalCacheCallbackRegistered = new AtomicBoolean(false);
    private static volatile ConnectivityManager.NetworkCallback physicalCacheCallback = null;

    private static boolean linkPropertiesHasGlobalIpv6(android.net.LinkProperties lp) {
        if (lp == null) return false;
        try {
            java.util.List<android.net.LinkAddress> addrs = lp.getLinkAddresses();
            if (addrs == null) return false;
            for (android.net.LinkAddress la : addrs) {
                if (la == null) continue;
                java.net.InetAddress addr = la.getAddress();
                if (!(addr instanceof java.net.Inet6Address)) continue;
                if (addr.isLoopbackAddress() || addr.isLinkLocalAddress()
                        || addr.isSiteLocalAddress() || addr.isAnyLocalAddress()
                        || addr.isMulticastAddress()) {
                    continue;
                }
                byte[] raw = addr.getAddress();
                if (raw != null && raw.length == 16 && ((raw[0] & 0xFE) != 0xFC)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static void publishCachedPhysicalIpv6ToDoh() {
        Network activePhys = null;
        long activeHandle = lastActiveNetworkHandle;
        ConnectivityManager cm = null;
        try {
            if (appContext != null) {
                Object svc = appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (svc instanceof ConnectivityManager) cm = (ConnectivityManager) svc;
            }
        } catch (Throwable ignored) {}
        if (activeHandle != -1L && activeHandle != 0L) {
            for (Network net : CACHED_PHYSICAL_LP.keySet()) {
                if (net != null && networkHandleOf(net) == activeHandle) {
                    activePhys = net;
                    break;
                }
            }
        }
        if (activePhys == null && cm != null) {
            activePhys = findPhysicalNetworkForV2(cm);
        }
        android.net.LinkProperties activeLp = null;
        if (activePhys != null) {
            activeLp = CACHED_PHYSICAL_LP.get(activePhys);
            if (activeLp == null && cm != null) {
                try { activeLp = cm.getLinkProperties(activePhys); } catch (Throwable ignored) {}
            }
        }
        if (activeLp == null) {
            ColgramDohResolver.setActivePhysicalNetworkIpv6(null);
            try { org.colgram.core.net.MasqueH2Engine.setPhysicalNetworkIpv6Available(null); } catch (Throwable ignored) {}
            return;
        }
        Boolean v6State = Boolean.valueOf(linkPropertiesHasGlobalIpv6(activeLp));
        ColgramDohResolver.setActivePhysicalNetworkIpv6(v6State);
        try { org.colgram.core.net.MasqueH2Engine.setPhysicalNetworkIpv6Available(v6State); } catch (Throwable ignored) {}
    }

    private static boolean hasUsableCachedLinkProperties(Network network, ConnectivityManager manager) {
        android.net.LinkProperties lp = network != null ? CACHED_PHYSICAL_LP.get(network) : null;
        if (lp != null) {
            try {
                String iface = lp.getInterfaceName();
                if (iface == null || iface.trim().isEmpty()) return false;
                java.util.List<android.net.LinkAddress> addrs = lp.getLinkAddresses();
                java.util.List<android.net.RouteInfo> routes = lp.getRoutes();
                return (addrs != null && !addrs.isEmpty()) || (routes != null && !routes.isEmpty());
            } catch (Throwable ignored) {}
        }
        return hasUsableLinkProperties(manager, network);
    }

    @SuppressWarnings("deprecation")
    private static Network findPhysicalNetworkForV2(ConnectivityManager manager) {
        if (manager == null || android.os.Build.VERSION.SDK_INT < 23) return null;
        try {
            Network active = manager.getActiveNetwork();
            if (active != null) {
                android.net.NetworkCapabilities ac = CACHED_PHYSICAL_CAPS.get(active);
                if (ac == null) ac = manager.getNetworkCapabilities(active);
                if (ac != null && !ac.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                        && ac.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    return active;
                }
            }
            if (physicalCacheCallbackRegistered.get() && !CACHED_PHYSICAL_CAPS.isEmpty()) {
                Network bestValidated = null;
                Network fallbackWifi = null;
                Network fallbackAny = null;
                for (java.util.Map.Entry<Network, android.net.NetworkCapabilities> e : CACHED_PHYSICAL_CAPS.entrySet()) {
                    Network n = e.getKey();
                    android.net.NetworkCapabilities c = e.getValue();
                    if (n == null || c == null || c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                            || !c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        continue;
                    }
                    boolean wifi = c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI);
                    boolean validated = c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                    if (validated) {
                        if (wifi) return n;
                        if (bestValidated == null) bestValidated = n;
                    } else if (wifi) {
                        if (fallbackWifi == null) fallbackWifi = n;
                    } else if (fallbackAny == null) {
                        fallbackAny = n;
                    }
                }
                if (bestValidated != null) return bestValidated;
                if (fallbackWifi != null) return fallbackWifi;
                if (fallbackAny != null) return fallbackAny;
            }
            Network[] all = manager.getAllNetworks();
            if (all == null) return null;
            Network bestValidated = null;
            Network fallbackWifi = null;
            Network fallbackAny = null;
            for (Network n : all) {
                if (n == null) continue;
                android.net.NetworkCapabilities c = manager.getNetworkCapabilities(n);
                if (c == null || c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                        || !c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    continue;
                }
                boolean wifi = c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI);
                boolean validated = c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                if (validated) {
                    if (wifi) return n;
                    if (bestValidated == null) bestValidated = n;
                } else if (wifi) {
                    if (fallbackWifi == null) fallbackWifi = n;
                } else if (fallbackAny == null) {
                    fallbackAny = n;
                }
            }
            if (bestValidated != null) return bestValidated;
            return fallbackWifi != null ? fallbackWifi : fallbackAny;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean refreshActivePhysicalNetworkForV2(ConnectivityManager manager) {
        if (manager == null || android.os.Build.VERSION.SDK_INT < 23) return false;
        try {
            Network target = findPhysicalNetworkForV2(manager);
            if (target == null) return false;
            android.net.NetworkCapabilities ac = manager.getNetworkCapabilities(target);
            if (ac == null || ac.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                    || !ac.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                return false;
            }
            long handle = networkHandleOf(target);
            lastActiveNetworkHandle = handle;
            defaultNetworkLost = false;
            lastNetworkValidated = ac.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            boolean cellular = (ac.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)
                    && !ac.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI))
                    || isMeteredWifiHotspot(ac);
            ColgramDpiBypass.setCellularNetwork(cellular);
            int tr = classifyTransport(ac);
            if (tr != TRANSPORT_NONE) {
                lastConfirmedTransport = tr;
            }
            String sig = linkSignatureOf(manager, target);
            if (!sig.isEmpty()) {
                lastLinkSignature = sig;
                String iface = interfaceNameOf(sig);
                if (!iface.isEmpty()) lastConfirmedIface = iface;
            }
            org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(target, handle);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isMeteredWifiHotspot(android.net.NetworkCapabilities caps) {
        return caps != null
                && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                && !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
    }

    static final long WIFI_LOST_DEBOUNCE_MS = 1_800L;
    private static volatile long lastLostAtMs = 0L;
    private static volatile long lastVpnLossWipeAtMs = 0L;
    private static final Object LOST_REAP_LOCK = new Object();
    private static java.util.concurrent.ScheduledFuture<?> pendingLostReapTask = null;

    private static String interfaceNameOf(String sig) {
        if (sig == null || sig.isEmpty()) return "";
        int sep = sig.indexOf('|');
        return sep >= 0 ? sig.substring(0, sep) : sig;
    }

    private static void cancelPendingLostReap() {
        synchronized (LOST_REAP_LOCK) {
            if (pendingLostReapTask != null) {
                pendingLostReapTask.cancel(false);
                pendingLostReapTask = null;
            }
        }
    }

    private static void scheduleDebouncedLostTask(long delayMs, Runnable task) {
        synchronized (LOST_REAP_LOCK) {
            if (pendingLostReapTask != null) {
                pendingLostReapTask.cancel(false);
            }
            pendingLostReapTask = scheduler.schedule(() -> {
                synchronized (LOST_REAP_LOCK) {
                    pendingLostReapTask = null;
                }
                task.run();
            }, delayMs, TimeUnit.MILLISECONDS);
        }
    }

    private static void scheduleDebouncedCellularLostReap() {
        scheduleDebouncedLostTask(2_500L, () -> {
            if (defaultNetworkLost && !ColgramDpiBypass.hasRecentRxWithin(5_000L)) {
                ColgramDpiBypass.reapStaleSessions(4_000L, 0L);
                ColgramDpiBypass.clearTransientCooldowns();
            }
        });
    }

    private static String linkSignatureOf(ConnectivityManager manager, Network network) {
        if (manager == null || network == null) return "";
        try {
            return linkSignatureOf(manager.getLinkProperties(network));
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String linkSignatureOf(android.net.LinkProperties lp) {
        if (lp == null) return "";
        try {
            String iface = lp.getInterfaceName();
            java.util.List<java.net.InetAddress> dns = lp.getDnsServers();
            StringBuilder sb = new StringBuilder(iface != null ? iface : "");
            sb.append('|');
            if (dns != null) {
                for (int i = 0; i < dns.size(); i++) {
                    if (i > 0) sb.append(',');
                    java.net.InetAddress addr = dns.get(i);
                    if (addr != null) sb.append(addr.getHostAddress());
                }
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** Isolated holder so host JVM verification of ColgramProxyManager never loads Android NetworkCallback. */
    private static final class NetworkCallbackBridge {
        private static final int MAX_VPN_OFF_CONFIRM_RETRIES = 6;
        private static final long VPN_OFF_CONFIRM_RETRY_MS = 350L;
        private static volatile boolean lastThirdPartyVpnActive = false;
        private static final Object vpnTransitionLock = new Object();
        private static boolean pendingThirdPartyVpnState = false;
        private static java.util.concurrent.ScheduledFuture<?> pendingThirdPartyVpnTask = null;

        private static void seedThirdPartyVpnState(boolean active) {
            synchronized (vpnTransitionLock) {
                if (pendingThirdPartyVpnTask != null) {
                    pendingThirdPartyVpnTask.cancel(false);
                    pendingThirdPartyVpnTask = null;
                }
                lastThirdPartyVpnActive = active;
                pendingThirdPartyVpnState = active;
            }
        }

        private static boolean clearStaleThirdPartyVpnIfConfirmedOff() {
            synchronized (vpnTransitionLock) {
                if (pendingThirdPartyVpnTask != null) {
                    pendingThirdPartyVpnTask.cancel(false);
                    pendingThirdPartyVpnTask = null;
                }
                boolean wasActive = lastThirdPartyVpnActive;
                lastThirdPartyVpnActive = false;
                pendingThirdPartyVpnState = false;
                return wasActive;
            }
        }

        private static boolean isThirdPartyVpnCaps(android.net.NetworkCapabilities caps) {
            if (caps == null || !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                return false;
            }
            if (ColgramDpiBypass.isSubscriptionVpnActive()) {
                return true;
            }
            int ownerClass = classifyVpnOwnerUid(caps);
            if (ownerClass > 0) {
                return false;
            }
            if (ownerClass < 0) {
                return true;
            }
            return !isOwnSystemDpiVpn(caps)
                    && !ColgramWarpTunnel.isUp()
                    && !hasOwnLiveNonRevokedTun(appContext);
        }

        private static boolean queryLiveThirdPartyVpn(ConnectivityManager manager) {
            if (manager == null) return false;
            try {
                Network liveActive = manager.getActiveNetwork();
                android.net.NetworkCapabilities liveCaps = liveActive != null
                        ? manager.getNetworkCapabilities(liveActive) : null;
                return isThirdPartyVpnCaps(liveCaps);
            } catch (Throwable ignored) {
                return false;
            }
        }

        private static void completeV2ThirdPartyVpnOffRecovery(ConnectivityManager manager, String trigger) {
            lastSystemVpnCheckedAtMs = 0L;
            lastSystemVpnResult = false;
            lastCapNetworkHandle = -1L;
            lastCapTransportMask = -1;
            ColgramDpiBypass.invalidateOverlayVpnCache();
            ColgramDpiBypass.primeOverlayVpnHint(false);
            boolean physReady = refreshActivePhysicalNetworkForV2(manager);
            if (!physReady) {
                updateTransportCapabilities(manager, null);
                lastActiveNetworkHandle = -1L;
            }
            if (!ColgramDpiBypass.isSubscriptionVpnActive()) {
                org.colgram.core.net.MasqueH2Engine.setSuspendedForExternalVpn(false);
            }
            if (!ColgramWarpMasqueTunnel.isStartingOrUp() && !ColgramWarpTunnel.isUp()) {
                org.colgram.core.net.MasqueH2Engine.setSuspendedForWarpTun(false);
            }
            if (appContext != null && !shouldDetachLocalBaseForOverlay(appContext)) {
                if (mainHandler != null && Looper.myLooper() != Looper.getMainLooper()) {
                    mainHandler.post(() -> {
                        ensureLocalBaseRoute(appContext);
                        executor.execute(() -> {
                            tgnetDiscardStaleConnections("third-party-vpn-off");
                            tgnetSoftResume("third-party-vpn-off");
                        });
                    });
                } else {
                    ensureLocalBaseRoute(appContext);
                    tgnetDiscardStaleConnections("third-party-vpn-off");
                    tgnetSoftResume("third-party-vpn-off");
                }
            }
            if (physReady || !defaultNetworkLost) {
                org.colgram.core.net.MasqueH2Engine.onNetworkChanged(
                        true, ColgramDpiBypass.isCellularNetwork(), true);
            }
        }

        private static void scheduleThirdPartyVpnTransitionRetry(
                final ConnectivityManager manager, final boolean thirdPartyVpnNow,
                final String trigger, final int nextAttempt, final long delayMs) {
            synchronized (vpnTransitionLock) {
                if (pendingThirdPartyVpnState != thirdPartyVpnNow) {
                    return;
                }
                if (pendingThirdPartyVpnTask != null) {
                    pendingThirdPartyVpnTask.cancel(false);
                    pendingThirdPartyVpnTask = null;
                }
                pendingThirdPartyVpnTask = scheduler.schedule(() -> {
                    synchronized (vpnTransitionLock) {
                        pendingThirdPartyVpnTask = null;
                        if (pendingThirdPartyVpnState != thirdPartyVpnNow) {
                            return;
                        }
                    }
                    executor.execute(() -> {
                        try {
                            handleThirdPartyVpnTransitionOffCallback(manager, thirdPartyVpnNow, trigger, nextAttempt);
                        } catch (Throwable t) {
                            Log.w(TAG, "third-party VPN transition handler failed (" + trigger + ")", t);
                        }
                    });
                }, Math.max(50L, delayMs), TimeUnit.MILLISECONDS);
            }
        }

        private static void dispatchThirdPartyVpnTransitionIfChanged(
                final ConnectivityManager manager, final boolean thirdPartyVpnNow, final String trigger) {
            boolean immediateV2 = false;
            synchronized (vpnTransitionLock) {
                if (thirdPartyVpnNow == lastThirdPartyVpnActive) {
                    if (pendingThirdPartyVpnTask != null) {
                        pendingThirdPartyVpnTask.cancel(false);
                        pendingThirdPartyVpnTask = null;
                    }
                    pendingThirdPartyVpnState = thirdPartyVpnNow;
                    return;
                }
                if (pendingThirdPartyVpnTask != null
                        && !pendingThirdPartyVpnTask.isDone()
                        && pendingThirdPartyVpnState == thirdPartyVpnNow) {
                    return;
                }
                if (pendingThirdPartyVpnTask != null) {
                    pendingThirdPartyVpnTask.cancel(false);
                    pendingThirdPartyVpnTask = null;
                }
                pendingThirdPartyVpnState = thirdPartyVpnNow;
                if (isNetPulseV2()) {
                    boolean liveMatches = (manager == null) || (queryLiveThirdPartyVpn(manager) == thirdPartyVpnNow);
                    if (liveMatches) {
                        immediateV2 = true;
                    } else {
                        pendingThirdPartyVpnTask = scheduler.schedule(() -> {
                            synchronized (vpnTransitionLock) {
                                pendingThirdPartyVpnTask = null;
                                if (pendingThirdPartyVpnState != thirdPartyVpnNow) {
                                    return;
                                }
                            }
                            executor.execute(() -> {
                                try {
                                    handleThirdPartyVpnTransitionOffCallback(manager, thirdPartyVpnNow, trigger, 0);
                                } catch (Throwable t) {
                                    Log.w(TAG, "third-party VPN transition handler failed (" + trigger + ")", t);
                                }
                            });
                        }, VPN_OFF_CONFIRM_RETRY_MS, TimeUnit.MILLISECONDS);
                    }
                } else {
                    long debounceMs = OVERLAY_STATE_DEBOUNCE_MS;
                    isOverlayDesiredStateDebouncedFor(thirdPartyVpnNow, safeClockMs(), debounceMs);
                    pendingThirdPartyVpnTask = scheduler.schedule(() -> {
                        synchronized (vpnTransitionLock) {
                            pendingThirdPartyVpnTask = null;
                            if (pendingThirdPartyVpnState != thirdPartyVpnNow) {
                                return;
                            }
                        }
                        executor.execute(() -> {
                            try {
                                handleThirdPartyVpnTransitionOffCallback(manager, thirdPartyVpnNow, trigger, 0);
                            } catch (Throwable t) {
                                Log.w(TAG, "third-party VPN transition handler failed (" + trigger + ")", t);
                            }
                        });
                    }, debounceMs + 50L, TimeUnit.MILLISECONDS);
                }
            }
            if (immediateV2) {
                executor.execute(() -> {
                    try {
                        handleThirdPartyVpnTransitionOffCallback(manager, thirdPartyVpnNow, trigger, 0);
                    } catch (Throwable t) {
                        Log.w(TAG, "third-party VPN transition handler failed (" + trigger + ")", t);
                    }
                });
            }
        }

        private static void handleThirdPartyVpnTransitionOffCallback(
                ConnectivityManager manager, boolean thirdPartyVpnNow, String trigger, int retryAttempt) {
            if (!isNetPulseV2()) {
                long nowMs = safeClockMs();
                if (!isOverlayDesiredStateDebouncedFor(thirdPartyVpnNow, nowMs, OVERLAY_STATE_DEBOUNCE_MS)) {
                    if (!thirdPartyVpnNow && retryAttempt < MAX_VPN_OFF_CONFIRM_RETRIES) {
                        scheduleThirdPartyVpnTransitionRetry(manager, false, trigger, retryAttempt + 1, 1_000L);
                    }
                    return;
                }
            }
            if (manager != null) {
                try {
                    boolean liveThirdPartyVpn = queryLiveThirdPartyVpn(manager);
                    if (liveThirdPartyVpn != thirdPartyVpnNow) {
                        if (!thirdPartyVpnNow && retryAttempt < MAX_VPN_OFF_CONFIRM_RETRIES) {
                            scheduleThirdPartyVpnTransitionRetry(
                                    manager, false, trigger, retryAttempt + 1, VPN_OFF_CONFIRM_RETRY_MS);
                            return;
                        }
                        synchronized (vpnTransitionLock) {
                            pendingThirdPartyVpnState = lastThirdPartyVpnActive;
                        }
                        return;
                    }
                } catch (Throwable ignored) {}
            }
            boolean authExternal = false;
            boolean ownVpnRevoked = false;
            boolean ownSysDpi = false;
            if (thirdPartyVpnNow && appContext != null) {
                ConnectivityManager cmForOwner = manager;
                if (cmForOwner == null) {
                    try {
                        cmForOwner = appContext.getSystemService(ConnectivityManager.class);
                    } catch (Throwable ignored) {}
                }
                boolean foreignOwnerUid = hasForeignOwnerUidVpn(cmForOwner);
                ownVpnRevoked = ColgramWarpMasqueTunnel.hasRevokedMarker(appContext);
                ownSysDpi = isOwnSystemDpiActive(appContext)
                        || "starting".equals(ColgramCallSocksTunnel.systemDpiStatus(appContext));
                boolean ownWarpStartingOrUp = ColgramWarpTunnel.isUp()
                        || ColgramWarpMasqueTunnel.isStartingOrUp();
                authExternal = foreignOwnerUid
                        || (!ownWarpStartingOrUp && !ownSysDpi
                                && ColgramWarpMasqueTunnel.hasAuthoritativeExternalVpn(appContext));
                if (!authExternal && !ownVpnRevoked && (ownWarpStartingOrUp || ownSysDpi)) {
                    synchronized (vpnTransitionLock) {
                        pendingThirdPartyVpnState = lastThirdPartyVpnActive;
                        lastSystemVpnCheckedAtMs = 0L;
                    }
                    return;
                }
            }
            synchronized (vpnTransitionLock) {
                if (thirdPartyVpnNow == lastThirdPartyVpnActive) {
                    pendingThirdPartyVpnState = lastThirdPartyVpnActive;
                    return;
                }
                cancelPendingLostReap();
                lastThirdPartyVpnActive = thirdPartyVpnNow;
                pendingThirdPartyVpnState = thirdPartyVpnNow;
                lastSystemVpnCheckedAtMs = 0L;
                lastSystemVpnResult = thirdPartyVpnNow;
            }
            if (thirdPartyVpnNow && appContext != null) {
                try {
                    ColgramWarpMasqueTunnel.stopLocalSocksBridge();
                } catch (Throwable ignored) {}
                if (authExternal
                        || ownVpnRevoked
                        || (!ColgramWarpTunnel.isUp()
                                && !ColgramWarpMasqueTunnel.isStartingOrUp()
                                && !ownSysDpi)) {
                    ColgramWarpTunnel.yieldToExternalVpn(
                            appContext,
                            authExternal ? "Активен другой Android VPN"
                                    : (ownVpnRevoked ? "Разрешение Android VPN отозвано" : "Активен другой Android VPN"));
                    if ((authExternal || ownVpnRevoked) && (ownSysDpi || ColgramConfig.isSystemDpiVpnEnabled())) {
                        try { ColgramCallSocksTunnel.stopSystemDpi(appContext); } catch (Throwable ignored) {}
                    }
                    if (authExternal || ownVpnRevoked || !ownSysDpi) {
                        try { ColgramConfig.setSystemDpiVpnEnabled(false); } catch (Throwable ignored) {}
                    }
                }
            }
            if (isNetPulseV2()) {
                if (thirdPartyVpnNow) {
                    lastActiveNetworkHandle = -1L;
                    lastCapNetworkHandle = -1L;
                    lastCapTransportMask = -1;
                    ColgramDpiBypass.primeOverlayVpnHint(true);
                    org.colgram.core.net.MasqueH2Engine.setSuspendedForExternalVpn(true);
                    org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(null, 0L);
                    updateTransportCapabilities(manager, null);
                    if (appContext != null && shouldDetachLocalBaseForOverlay(appContext)) {
                        detachLocalBaseRouteForOverlay(appContext, "third-party-vpn-on:" + trigger);
                    }
                    tgnetDiscardStaleConnections("third-party-vpn-direct");
                    tgnetSoftResume("third-party-vpn-direct");
                } else {
                    completeV2ThirdPartyVpnOffRecovery(manager, trigger);
                }
                return;
            }
            long physHandle = -1L;
            if (!thirdPartyVpnNow && manager != null) {
                try {
                    Network activeNow = manager.getActiveNetwork();
                    android.net.NetworkCapabilities ac = activeNow != null
                            ? manager.getNetworkCapabilities(activeNow) : null;
                    if (activeNow != null && ac != null
                            && !ac.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                            && ac.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        physHandle = networkHandleOf(activeNow);
                        defaultNetworkLost = false;
                    }
                } catch (Throwable ignored) {}
            }
            lastActiveNetworkHandle = physHandle;
            lastCapNetworkHandle = -1L;
            lastCapTransportMask = -1;
            ColgramDpiBypass.primeOverlayVpnHint(thirdPartyVpnNow);
            ColgramDpiBypass.resetL3WhitelistCache();
            ColgramSessionHygiene.resetEgressForNetworkChange();
            ColgramDpiBypass.closeAllActiveSessions();
            if (thirdPartyVpnNow && appContext != null && shouldDetachLocalBaseForOverlay(appContext)) {
                detachLocalBaseRouteForOverlay(appContext, "third-party-vpn-on:" + trigger);
            }
            updateTransportCapabilities(manager, null);
            invalidateNetworkProbeState("overlay transport changed:" + trigger);
            if (!thirdPartyVpnNow && appContext != null && !shouldDetachLocalBaseForOverlay(appContext)) {
                if (mainHandler != null) {
                    mainHandler.post(() -> ensureLocalBaseRoute(appContext));
                } else {
                    ensureLocalBaseRoute(appContext);
                }
            }
        }

        static Object register(final ConnectivityManager manager) {
            ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    try {
                        cancelPendingLostReap();
                        lastSystemVpnCheckedAtMs = 0L;
                        ColgramDpiBypass.invalidateOverlayVpnCache();
                        android.net.NetworkCapabilities caps = null;
                        try { caps = manager.getNetworkCapabilities(network); } catch (Throwable ignored) {}
                        if (isOwnSystemDpiVpn(caps)) {
                            boolean wasFalseExtVpn = clearStaleThirdPartyVpnIfConfirmedOff();
                            if (isNetPulseV2() && (wasFalseExtVpn
                                    || org.colgram.core.net.MasqueH2Engine.isSuspendedForExternalVpn())) {
                                org.colgram.core.net.MasqueH2Engine.setSuspendedForExternalVpn(false);
                            }
                            android.net.NetworkCapabilities physical = findPhysicalNetworkCapabilities(manager);
                            int physTransport = classifyTransport(physical);
                            int prevTransport = lastConfirmedTransport;
                            boolean prevCellular = ColgramDpiBypass.isCellularNetwork();
                            updateTransportCapabilities(manager, null);
                            if (physTransport != TRANSPORT_NONE) {
                                lastConfirmedTransport = physTransport;
                            }
                            boolean crossTransport = (prevTransport != TRANSPORT_NONE && physTransport != TRANSPORT_NONE
                                    && prevTransport != physTransport)
                                    || (ColgramDpiBypass.isCellularNetwork() != prevCellular);
                            if (isNetPulseV2()) {
                                reconcileLocalBaseRouteAfterOverlayChange(appContext);
                                if (crossTransport) {
                                    org.colgram.core.net.MasqueH2Engine.onNetworkChanged(
                                            !defaultNetworkLost, ColgramDpiBypass.isCellularNetwork(), true);
                                    triggerV2HandoverRecovery("v2-vpn-transport-changed");
                                }
                                return;
                            }
                            if (crossTransport
                                    && !shouldDedupeNetworkTransition(lastPhysicalTransitionTransport,
                                            physTransport != TRANSPORT_NONE ? physTransport
                                                    : (ColgramDpiBypass.isCellularNetwork() ? TRANSPORT_CELLULAR : TRANSPORT_WIFI),
                                            lastPhysicalTransitionHandledAtMs, safeClockMs())) {
                                executor.execute(() -> invalidateNetworkProbeState("cellular transport changed"));
                            }
                            return;
                        }
                        boolean thirdPartyVpnNow = isThirdPartyVpnCaps(caps);
                        if (thirdPartyVpnNow != lastThirdPartyVpnActive) {
                            initialNetworkSeen = true;
                            defaultNetworkLost = false;
                            if (!thirdPartyVpnNow && !queryLiveThirdPartyVpn(manager)
                                    && !ColgramDpiBypass.isSubscriptionVpnActive()) {
                                // Live ConnectivityManager already confirms non-VPN: self-heal stale
                                // lastThirdPartyVpnActive = true immediately and do NOT swallow this
                                // physical recovery callback.
                                clearStaleThirdPartyVpnIfConfirmedOff();
                                lastSystemVpnCheckedAtMs = 0L;
                                lastSystemVpnResult = false;
                                ColgramDpiBypass.primeOverlayVpnHint(false);
                                if (isNetPulseV2()) {
                                    if (caps == null || !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                                        org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(
                                                network, networkHandleOf(network));
                                    }
                                    org.colgram.core.net.MasqueH2Engine.setSuspendedForExternalVpn(false);
                                } else if (appContext != null) {
                                    reconcileLocalBaseRouteAfterOverlayChange(appContext);
                                }
                            } else {
                                if (thirdPartyVpnNow && isNetPulseV2()) {
                                    lastActiveNetworkHandle = -1L;
                                    ColgramDpiBypass.primeOverlayVpnHint(true);
                                    org.colgram.core.net.MasqueH2Engine.setSuspendedForExternalVpn(true);
                                    org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(null, 0L);
                                }
                                dispatchThirdPartyVpnTransitionIfChanged(manager, thirdPartyVpnNow, "available");
                                return;
                            }
                        }
                        if (thirdPartyVpnNow) {
                            initialNetworkSeen = true;
                            defaultNetworkLost = false;
                            lastActiveNetworkHandle = -1L;
                            if (isNetPulseV2()) {
                                org.colgram.core.net.MasqueH2Engine.setSuspendedForExternalVpn(true);
                                org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(null, 0L);
                                if (appContext != null && shouldDetachLocalBaseForOverlay(appContext)
                                        && (!localBaseDetachedForOverlay || !isTgnetProxyDetached())) {
                                    detachLocalBaseRouteForOverlay(appContext, "v2-third-party-vpn-available");
                                }
                            }
                            return;
                        }
                        long handle = networkHandleOf(network);
                        boolean validated = caps != null
                                && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                        String linkSig = (caps != null && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN))
                                ? "" : linkSignatureOf(manager, network);
                        int prevTransport = lastConfirmedTransport;
                        String prevIface = !lastConfirmedIface.isEmpty()
                                ? lastConfirmedIface : interfaceNameOf(lastLinkSignature);
                        boolean prevCellular = ColgramDpiBypass.isCellularNetwork();
                        android.net.NetworkCapabilities physicalCaps =
                                (caps != null && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN))
                                        ? findPhysicalNetworkCapabilities(manager) : caps;
                        int newTransport = classifyTransport(physicalCaps);
                        updateTransportCapabilities(manager, network);
                        if (newTransport == TRANSPORT_NONE) {
                            newTransport = ColgramDpiBypass.isCellularNetwork() ? TRANSPORT_CELLULAR : TRANSPORT_WIFI;
                        }
                        boolean cellularChanged = (ColgramDpiBypass.isCellularNetwork() != prevCellular);
                        boolean crossTransport = cellularChanged
                                || (prevTransport != TRANSPORT_NONE && prevTransport != newTransport);
                        lastConfirmedTransport = newTransport;
                        boolean firstStartup = !initialNetworkSeen;
                        initialNetworkSeen = true;
                        boolean wasLost = defaultNetworkLost;
                        defaultNetworkLost = false;
                        boolean handleChanged = (handle != lastActiveNetworkHandle);
                        String newIface = interfaceNameOf(linkSig);
                        boolean linkChanged = !newIface.isEmpty() && !prevIface.isEmpty() && !newIface.equals(prevIface);
                        boolean validatedRecovered = !lastNetworkValidated && validated;
                        lastActiveNetworkHandle = handle;
                        lastNetworkValidated = validated;
                        if (!newIface.isEmpty()) lastConfirmedIface = newIface;
                        if (!linkSig.isEmpty()) lastLinkSignature = linkSig;
                        String newTopologyFp = buildV2TopologyFingerprint(
                                ColgramDpiBypass.isCellularNetwork(),
                                lastConfirmedIface,
                                lastThirdPartyVpnActive);
                        publishNetworkWinnerFingerprint(
                                ColgramDpiBypass.isCellularNetwork(),
                                lastConfirmedIface,
                                lastThirdPartyVpnActive);
                        boolean realTopologyChanged = crossTransport || linkChanged;
                        if (realTopologyChanged && ColgramDpiBypass.isV2RuntimeFallbackActive()) {
                            restoreV2FromRuntimeFallbackIfNeeded("network-available-topology", newTopologyFp, false);
                        }
                        if (isNetPulseV2()) {
                            clearOwnWarpVpnStoppingIfNoVpnActive(manager);
                            if (caps == null || !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                                org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(network, handle);
                            }
                            reconcileLocalBaseRouteAfterOverlayChange(appContext);
                            if (firstStartup && !handleChanged && !crossTransport && !wasLost) {
                                return;
                            }
                            boolean topologyChanged = handleChanged || crossTransport || linkChanged || wasLost;
                            org.colgram.core.net.MasqueH2Engine.onNetworkChanged(
                                    true,
                                    ColgramDpiBypass.isCellularNetwork(),
                                    topologyChanged);
                            if (topologyChanged) {
                                resetV2UpdatingWatchdogState();
                                triggerV2HandoverRecovery(crossTransport ? "v2-transport-changed"
                                        : (wasLost ? "v2-network-recovered"
                                        : (linkChanged ? "v2-link-changed" : "v2-network-available")));
                            }
                            if (isExternalRemoteProxyActive()) {
                                executor.execute(() -> checkAndFailoverActiveProxyFast("v2-network-available"));
                            }
                            return;
                        }
                        if (firstStartup) {
                            // Initial registration callback on startup: record handle without wiping learned state.
                            if (crossTransport) {
                                executor.execute(() -> invalidateNetworkProbeState("cellular transport changed"));
                            }
                            return;
                        }
                        if (!ColgramDpiBypass.wasExplicitlyStopped() && !ColgramDpiBypass.isBound()) {
                            executor.execute(() -> {
                                if (ColgramDpiBypass.restartIfDeadAndWait(1_500L) && appContext != null && mainHandler != null) {
                                    mainHandler.post(() -> ensureLocalBaseRoute(appContext));
                                }
                            });
                        }
                        if (appContext != null) {
                            ColgramWarpTunnel.onNetworkAvailableForAutoRecovery(appContext);
                            ColgramWarpMasqueTunnel.resetLocalBridgeFailStreak("network-available");
                        }
                        ProxyItem activeOnAvailable = currentActiveProxy;
                        if (activeOnAvailable != null && !activeOnAvailable.isLocalDpi() && activeOnAvailable != dcRemapItem) {
                            executor.execute(() -> checkAndFailoverActiveProxyFast("network-available"));
                        }
                        long nowMs = SystemClock.elapsedRealtime();
                        if (!crossTransport) {
                            boolean briefBlip = wasLost && lastLostAtMs > 0L && (nowMs - lastLostAtMs) < 3_000L;
                            boolean sameCellular = ColgramDpiBypass.isCellularNetwork();
                            boolean liveConnection = isTelegramConnected()
                                    || ColgramDpiBypass.hasRecentRxWithin(15_000L)
                                    || ColgramWarpMasqueTunnel.isLocalSocksBridgeHealthy()
                                    || ColgramWarpMasqueTunnel.isLocalSocksBridgeOpenAndUnwedged()
                                    || ColgramDpiBypass.hasLiveEstablishedMainDcSession();
                            if (sameCellular && !linkChanged && (liveConnection || briefBlip)) {
                                ColgramWarpMasqueTunnel.probeLocalBridgeLivenessAsync();
                                if (!isTelegramConnected() && (validatedRecovered || wasLost || handleChanged)) {
                                    executor.execute(() -> {
                                        if (!ColgramConfig.isWarpEnabled() && !ColgramDpiBypass.isOverlayVpnActive()) {
                                            ColgramTelegramWsBridge.racePrewarmMainDcsBlocking(220L);
                                        }
                                        tgnetSoftResume("cellular soft resume");
                                    });
                                }
                                return;
                            }
                            if (!wasLost && !handleChanged && !linkChanged) {
                                if (validatedRecovered && !isTelegramConnected()) {
                                    executor.execute(() -> {
                                        if (!ColgramConfig.isWarpEnabled() && !ColgramDpiBypass.isOverlayVpnActive()) {
                                            ColgramTelegramWsBridge.racePrewarmMainDcsBlocking(180L);
                                        }
                                        tgnetSoftResume("network validated");
                                    });
                                }
                                return;
                            }
                        }
                        final String reason = crossTransport ? "cellular transport changed"
                                : (linkChanged ? "link properties changed" : "network available");
                        executor.execute(() -> invalidateNetworkProbeState(reason));
                    } catch (Throwable t) {
                        Log.w(TAG, "NetworkCallback.onAvailable failed", t);
                    }
                }

                @Override
                public void onCapabilitiesChanged(Network network, android.net.NetworkCapabilities caps) {
                    try {
                        if (caps == null) return;
                        lastSystemVpnCheckedAtMs = 0L;
                        ColgramDpiBypass.invalidateOverlayVpnCache();
                        long nowMs = SystemClock.elapsedRealtime();
                        if (!isOwnSystemDpiVpn(caps)) {
                            boolean thirdPartyVpnNow = isThirdPartyVpnCaps(caps);
                            if (thirdPartyVpnNow != lastThirdPartyVpnActive) {
                                initialNetworkSeen = true;
                                if (!thirdPartyVpnNow && !queryLiveThirdPartyVpn(manager)
                                        && !ColgramDpiBypass.isSubscriptionVpnActive()) {
                                    clearStaleThirdPartyVpnIfConfirmedOff();
                                    lastSystemVpnCheckedAtMs = 0L;
                                    lastSystemVpnResult = false;
                                    ColgramDpiBypass.primeOverlayVpnHint(false);
                                    if (isNetPulseV2()) {
                                        org.colgram.core.net.MasqueH2Engine.setSuspendedForExternalVpn(false);
                                    } else if (appContext != null) {
                                        reconcileLocalBaseRouteAfterOverlayChange(appContext);
                                    }
                                } else {
                                    if (thirdPartyVpnNow && isNetPulseV2()) {
                                        lastActiveNetworkHandle = -1L;
                                        ColgramDpiBypass.primeOverlayVpnHint(true);
                                        org.colgram.core.net.MasqueH2Engine.setSuspendedForExternalVpn(true);
                                        org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(null, 0L);
                                    }
                                    dispatchThirdPartyVpnTransitionIfChanged(manager, thirdPartyVpnNow, "capabilities");
                                    return;
                                }
                            }
                        }
                        if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                            if (isNetPulseV2() && isThirdPartyVpnCaps(caps)) {
                                lastActiveNetworkHandle = -1L;
                                org.colgram.core.net.MasqueH2Engine.setSuspendedForExternalVpn(true);
                                org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(null, 0L);
                                if (appContext != null && shouldDetachLocalBaseForOverlay(appContext)
                                        && (!localBaseDetachedForOverlay || !isTgnetProxyDetached())) {
                                    detachLocalBaseRouteForOverlay(appContext, "v2-third-party-vpn-caps");
                                }
                                return;
                            }
                            if (isOwnSystemDpiVpn(caps) && isNetPulseV2()
                                    && (lastThirdPartyVpnActive
                                            || org.colgram.core.net.MasqueH2Engine.isSuspendedForExternalVpn())) {
                                clearStaleThirdPartyVpnIfConfirmedOff();
                                org.colgram.core.net.MasqueH2Engine.setSuspendedForExternalVpn(false);
                            }
                            // Never clear cellularNetwork when our own VPN/local-DPI TUN comes up;
                            // inspect the underlying physical network instead.
                            long vpnHandle = networkHandleOf(network);
                            android.net.NetworkCapabilities physical = findPhysicalNetworkCapabilities(manager);
                            int physTransport = classifyTransport(physical);
                            boolean physValidated = physical != null
                                    && physical.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                            boolean physInternet = physical != null
                                    && physical.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET);
                            boolean physNotMetered = physical != null
                                    && physical.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
                            int vpnCapMask = (physTransport & 0x0f)
                                    | (physValidated ? 0x10 : 0)
                                    | (physInternet ? 0x20 : 0)
                                    | (physNotMetered ? 0x40 : 0);
                            if (!defaultNetworkLost
                                    && vpnHandle == lastVpnCapHandle
                                    && vpnCapMask == lastVpnCapMask
                                    && !lastThirdPartyVpnActive
                                    && !org.colgram.core.net.MasqueH2Engine.isSuspendedForExternalVpn()) {
                                return;
                            }
                            lastVpnCapHandle = vpnHandle;
                            lastVpnCapMask = vpnCapMask;
                            int prevTransport = lastConfirmedTransport;
                            boolean prevCellular = ColgramDpiBypass.isCellularNetwork();
                            updateTransportCapabilities(manager, null);
                            if (physTransport != TRANSPORT_NONE) {
                                lastConfirmedTransport = physTransport;
                            }
                            boolean validatedRecovered = !lastNetworkValidated && physValidated;
                            lastNetworkValidated = physValidated;
                            boolean crossTransport = (prevTransport != TRANSPORT_NONE && physTransport != TRANSPORT_NONE
                                    && prevTransport != physTransport)
                                    || (ColgramDpiBypass.isCellularNetwork() != prevCellular);
                            if (isNetPulseV2()) {
                                reconcileLocalBaseRouteAfterOverlayChange(appContext);
                                if (crossTransport) {
                                    org.colgram.core.net.MasqueH2Engine.onNetworkChanged(
                                            !defaultNetworkLost, ColgramDpiBypass.isCellularNetwork(), true);
                                    triggerV2HandoverRecovery("v2-vpn-transport-changed");
                                } else if (validatedRecovered) {
                                    defaultNetworkLost = false;
                                    org.colgram.core.net.MasqueH2Engine.onNetworkChanged(
                                            true, ColgramDpiBypass.isCellularNetwork(), false);
                                    triggerV2HandoverRecovery("v2-vpn-validated");
                                }
                                return;
                            }
                            if (crossTransport) {
                                if (!shouldDedupeNetworkTransition(lastPhysicalTransitionTransport,
                                        physTransport != TRANSPORT_NONE ? physTransport
                                                : (ColgramDpiBypass.isCellularNetwork() ? TRANSPORT_CELLULAR : TRANSPORT_WIFI),
                                        lastPhysicalTransitionHandledAtMs, nowMs)) {
                                    lastCapInvalidateAtMs = nowMs;
                                    executor.execute(() -> invalidateNetworkProbeState("cellular transport changed"));
                                }
                            } else if (validatedRecovered && initialNetworkSeen
                                    && !isTelegramConnected()
                                    && (lastCapInvalidateAtMs == 0L || nowMs - lastCapInvalidateAtMs >= 1_500L)) {
                                lastCapInvalidateAtMs = nowMs;
                                executor.execute(() -> tgnetSoftResume("network validated"));
                            }
                            return;
                        }
                        boolean hasWifi = caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI);
                        boolean hasCell = caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR);
                        boolean hasEthernet = caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET);
                        boolean meteredHotspot = isMeteredWifiHotspot(caps);
                        boolean hasInternet = caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET);
                        boolean notMetered = caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
                        boolean validated = caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                        int transportMask = (hasWifi ? 1 : 0) | (hasCell ? 2 : 0) | (meteredHotspot ? 4 : 0)
                                | (hasInternet ? 8 : 0) | (notMetered ? 16 : 0) | (hasEthernet ? 32 : 0);
                        long handle = networkHandleOf(network);

                        // Ignore LTE RSSI / link-bandwidth ticks when handle, (wifi,cell,hotspot), and validation didn't change.
                        if (!defaultNetworkLost
                                && lastActiveNetworkHandle != -1L
                                && handle == lastCapNetworkHandle
                                && transportMask == lastCapTransportMask
                                && validated == lastCapValidated) {
                            return;
                        }

                        int newTransport = classifyTransport(caps);
                        int prevTransport = lastConfirmedTransport;
                        if (newTransport != TRANSPORT_NONE) {
                            lastConfirmedTransport = newTransport;
                        }
                        boolean physicalTransportChanged = (prevTransport != TRANSPORT_NONE
                                && newTransport != TRANSPORT_NONE && prevTransport != newTransport);
                        boolean cellular = (hasCell && !hasWifi) || meteredHotspot;
                        boolean cellularChanged = (cellular != ColgramDpiBypass.isCellularNetwork());
                        boolean crossTransport = cellularChanged || physicalTransportChanged;
                        boolean validatedRecovered = (!lastNetworkValidated && validated);
                        lastNetworkValidated = validated;
                        boolean wasLost = defaultNetworkLost;
                        boolean handleChanged = isNetPulseV2()
                                ? (lastActiveNetworkHandle == -1L || handle != lastActiveNetworkHandle)
                                : (initialNetworkSeen && lastActiveNetworkHandle != -1L && handle != lastActiveNetworkHandle);
                        if (handleChanged) {
                            lastActiveNetworkHandle = handle;
                        }
                        lastCapNetworkHandle = handle;
                        lastCapTransportMask = transportMask;
                        lastCapValidated = validated;
                        if (crossTransport && ColgramDpiBypass.isV2RuntimeFallbackActive()) {
                            String capsTopologyFp = buildV2TopologyFingerprint(
                                    cellular, lastConfirmedIface, lastThirdPartyVpnActive);
                            restoreV2FromRuntimeFallbackIfNeeded("network-caps-topology", capsTopologyFp, false);
                        }
                        if (isNetPulseV2()) {
                            boolean firstStartup = !initialNetworkSeen;
                            initialNetworkSeen = true;
                            defaultNetworkLost = false;
                            lastActiveNetworkHandle = handle;
                            clearOwnWarpVpnStoppingIfNoVpnActive(manager);
                            org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(network, handle);
                            publishCachedPhysicalIpv6ToDoh();
                            if (firstStartup && !handleChanged && !crossTransport && !wasLost) {
                                reconcileLocalBaseRouteAfterOverlayChange(appContext);
                                return;
                            }
                            if (handleChanged || wasLost) {
                                resetV2UpdatingWatchdogState();
                                ColgramDpiBypass.setCellularNetwork(cellular);
                                org.colgram.core.net.MasqueH2Engine.onNetworkChanged(true, cellular, true);
                                triggerV2HandoverRecovery(physicalTransportChanged ? "v2-caps-transport" : "v2-caps-handover");
                            } else if (physicalTransportChanged) {
                                resetV2UpdatingWatchdogState();
                                ColgramDpiBypass.setCellularNetwork(cellular);
                                org.colgram.core.net.MasqueH2Engine.onNetworkChanged(true, cellular, true);
                                triggerV2HandoverRecovery("v2-caps-transport");
                            } else if (cellularChanged) {
                                // Only NOT_METERED flipped on the exact same handle: update hint without tearing down carriers.
                                ColgramDpiBypass.setCellularNetwork(cellular);
                                org.colgram.core.net.MasqueH2Engine.onNetworkChanged(true, cellular, false);
                            } else if (validatedRecovered) {
                                ColgramDpiBypass.setCellularNetwork(cellular);
                                org.colgram.core.net.MasqueH2Engine.onNetworkChanged(true, cellular, false);
                                triggerV2HandoverRecovery("v2-caps-validated");
                            }
                            reconcileLocalBaseRouteAfterOverlayChange(appContext);
                            return;
                        }
                        if (crossTransport) {
                            lastCapInvalidateAtMs = nowMs;
                            ColgramDpiBypass.setCellularNetwork(cellular);
                            Log.i(TAG, "network transport changed: cellular=" + cellular);
                            executor.execute(() -> invalidateNetworkProbeState("cellular transport changed"));
                        } else if (handleChanged) {
                            if (cellular && (isTelegramConnected()
                                    || ColgramDpiBypass.hasRecentRxWithin(15_000L)
                                    || ColgramWarpMasqueTunnel.isLocalSocksBridgeHealthy()
                                    || ColgramWarpMasqueTunnel.isLocalSocksBridgeOpenAndUnwedged()
                                    || ColgramDpiBypass.hasLiveEstablishedMainDcSession())) {
                                ColgramWarpMasqueTunnel.probeLocalBridgeLivenessAsync();
                                return;
                            }
                            lastCapInvalidateAtMs = nowMs;
                            executor.execute(() -> invalidateNetworkProbeState("network available"));
                        } else if (validatedRecovered && initialNetworkSeen
                                && !isTelegramConnected()
                                && (lastCapInvalidateAtMs == 0L || nowMs - lastCapInvalidateAtMs >= 1_500L)) {
                            lastCapInvalidateAtMs = nowMs;
                            Log.i(TAG, "network became validated (soft resume)");
                            executor.execute(() -> tgnetSoftResume("network validated"));
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "NetworkCallback.onCapabilitiesChanged failed", t);
                    }
                }

                @Override
                public void onLinkPropertiesChanged(Network network, android.net.LinkProperties lp) {
                    try {
                        android.net.NetworkCapabilities caps = null;
                        try { caps = manager.getNetworkCapabilities(network); } catch (Throwable ignored) {}
                        if (isOwnSystemDpiVpn(caps)
                                || (caps != null && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN))) {
                            return;
                        }
                        long handle = networkHandleOf(network);
                        boolean handleDiffers = (lastActiveNetworkHandle == -1L)
                                || (handle != 0L && handle != lastActiveNetworkHandle);
                        boolean linkUp = caps != null
                                && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET);
                        boolean linkCellular = ColgramDpiBypass.isCellularNetwork();
                        if (isNetPulseV2()) {
                            if (linkUp) {
                                boolean hasWifi = caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI);
                                boolean hasCell = caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR);
                                linkCellular = (hasCell && !hasWifi) || isMeteredWifiHotspot(caps);
                            }
                            if (handle != 0L && handle != lastActiveNetworkHandle) {
                                if (!linkUp) {
                                    return;
                                }
                                defaultNetworkLost = false;
                                lastActiveNetworkHandle = handle;
                                lastCapNetworkHandle = -1L;
                                lastCapTransportMask = -1;
                                int newLinkTransport = classifyTransport(caps);
                                if (newLinkTransport != TRANSPORT_NONE) {
                                    lastConfirmedTransport = newLinkTransport;
                                }
                                ColgramDpiBypass.setCellularNetwork(linkCellular);
                            }
                            if (handle != 0L && linkUp) {
                                org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(network, handle);
                            }
                        } else if (lastActiveNetworkHandle != -1L && handle != 0L && handle != lastActiveNetworkHandle) {
                            return;
                        }
                        String newSig = linkSignatureOf(lp);
                        if (newSig.isEmpty()) return;
                        String iface = interfaceNameOf(newSig);
                        if (!iface.isEmpty()) lastConfirmedIface = iface;
                        publishNetworkWinnerFingerprint(
                                isNetPulseV2() ? linkCellular : ColgramDpiBypass.isCellularNetwork(),
                                lastConfirmedIface,
                                lastThirdPartyVpnActive);
                        String prevSig = lastLinkSignature;
                        lastLinkSignature = newSig;
                        if (initialNetworkSeen && !prevSig.isEmpty() && !prevSig.equals(newSig)) {
                            // CG63 RC #4: Ignore pure same-interface DNS/RDNSS/IPv6-RA wobbles in BOTH V1 and V2
                            // so link-property churn never tears down active MasqueTcpFlows mid-getDifference().
                            int sepOld = prevSig.indexOf('|');
                            int sepNew = newSig.indexOf('|');
                            String prevIface = sepOld >= 0 ? prevSig.substring(0, sepOld) : prevSig;
                            String newIface = sepNew >= 0 ? newSig.substring(0, sepNew) : newSig;
                            long nowMs = SystemClock.elapsedRealtime();
                            if (isNetPulseV2()) {
                                if (!linkUp) {
                                    return;
                                }
                                if (prevIface.equals(newIface) && !handleDiffers) {
                                    return;
                                }
                                if (lastLinkInvalidateAtMs > 0L && nowMs - lastLinkInvalidateAtMs < 1_000L) {
                                    return;
                                }
                                lastLinkInvalidateAtMs = nowMs;
                                defaultNetworkLost = false;
                                if (handleDiffers) {
                                    ColgramDpiBypass.setCellularNetwork(linkCellular);
                                }
                                clearOwnWarpVpnStoppingIfNoVpnActive(manager);
                                reconcileLocalBaseRouteAfterOverlayChange(appContext);
                                org.colgram.core.net.MasqueH2Engine.onNetworkChanged(true, linkCellular, true);
                                triggerV2HandoverRecovery("v2-link-handover");
                                return;
                            }
                            if (prevIface.equals(newIface)
                                    || (lastLinkInvalidateAtMs > 0L && nowMs - lastLinkInvalidateAtMs < 2_000L)) {
                                return;
                            }
                            lastLinkInvalidateAtMs = nowMs;
                            Log.i(TAG, "network link properties changed: " + prevSig + " -> " + newSig);
                            executor.execute(() -> invalidateNetworkProbeState("link properties changed"));
                        } else if (isNetPulseV2() && handleDiffers && linkUp && initialNetworkSeen) {
                            defaultNetworkLost = false;
                            ColgramDpiBypass.setCellularNetwork(linkCellular);
                            clearOwnWarpVpnStoppingIfNoVpnActive(manager);
                            reconcileLocalBaseRouteAfterOverlayChange(appContext);
                            org.colgram.core.net.MasqueH2Engine.onNetworkChanged(true, linkCellular, true);
                            triggerV2HandoverRecovery("v2-link-handle");
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "NetworkCallback.onLinkPropertiesChanged failed", t);
                    }
                }

                @Override
                public void onLost(Network network) {
                    try {
                        lastSystemVpnCheckedAtMs = 0L;
                        lastSystemVpnResult = false;
                        clearOwnWarpVpnStoppingIfNoVpnActive(manager);
                        ColgramDpiBypass.invalidateOverlayVpnCache();
                        boolean hadVpnOrPending;
                        synchronized (vpnTransitionLock) {
                            hadVpnOrPending = lastThirdPartyVpnActive || pendingThirdPartyVpnState;
                        }
                        if (hadVpnOrPending) {
                            try {
                                Network active = manager.getActiveNetwork();
                                android.net.NetworkCapabilities activeCaps = active != null
                                        ? manager.getNetworkCapabilities(active) : null;
                                if (!isThirdPartyVpnCaps(activeCaps)) {
                                    if (isNetPulseV2() && active != null && activeCaps != null
                                            && !activeCaps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                                            && activeCaps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                                        clearStaleThirdPartyVpnIfConfirmedOff();
                                        defaultNetworkLost = false;
                                        refreshActivePhysicalNetworkForV2(manager);
                                        executor.execute(() -> completeV2ThirdPartyVpnOffRecovery(manager, "lost"));
                                        return;
                                    }
                                    dispatchThirdPartyVpnTransitionIfChanged(manager, false, "lost");
                                    if (active != null && activeCaps != null
                                            && activeCaps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                                        if (isNetPulseV2() && localBaseDetachedForOverlay) {
                                            reconcileLocalBaseRouteAfterOverlayChange(appContext);
                                        }
                                        // Underlying physical network is already up: do NOT mark defaultNetworkLost
                                        // or arm WIFI_LOST_DEBOUNCE_MS, which would kill the newly reconnected bypass sockets.
                                        return;
                                    }
                                }
                            } catch (Throwable ignored) {}
                        }
                        if (isNetPulseV2() && localBaseDetachedForOverlay) {
                            reconcileLocalBaseRouteAfterOverlayChange(appContext);
                            try {
                                Network activeNowV2 = manager.getActiveNetwork();
                                android.net.NetworkCapabilities acV2 = activeNowV2 != null
                                        ? manager.getNetworkCapabilities(activeNowV2) : null;
                                if (activeNowV2 != null && acV2 != null
                                        && acV2.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                                        && !acV2.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                                    defaultNetworkLost = false;
                                    return;
                                }
                            } catch (Throwable ignored) {}
                        }
                        long handle = networkHandleOf(network);
                        if (handle != 0L && handle == org.colgram.core.net.MasqueTlsDialer.getActivePhysicalNetworkHandle()) {
                            org.colgram.core.net.MasqueTlsDialer.clearActivePhysicalNetworkIfHandle(handle);
                        }
                        if (lastActiveNetworkHandle != -1L && handle != lastActiveNetworkHandle) {
                            return;
                        }
                        boolean wasCellular = (lastConfirmedTransport == TRANSPORT_CELLULAR)
                                || (lastConfirmedTransport == TRANSPORT_NONE && ColgramDpiBypass.isCellularNetwork());
                        if (isNetPulseV2()) {
                            Network activeNowV2 = null;
                            android.net.NetworkCapabilities acV2 = null;
                            boolean alternateUpV2 = false;
                            try {
                                activeNowV2 = manager.getActiveNetwork();
                                if (activeNowV2 != null && networkHandleOf(activeNowV2) != handle) {
                                    acV2 = manager.getNetworkCapabilities(activeNowV2);
                                    alternateUpV2 = acV2 != null
                                            && acV2.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET);
                                }
                            } catch (Throwable ignored) {}
                            if (alternateUpV2) {
                                applyV2AlternateNetworkOnLost(manager, handle, activeNowV2, acV2);
                                return;
                            }
                            defaultNetworkLost = true;
                            lastLostAtMs = SystemClock.elapsedRealtime();
                            lastNetworkValidated = false;
                            scheduleDebouncedLostTask(V2_LOST_DEBOUNCE_MS, () -> {
                                if (!defaultNetworkLost) {
                                    return;
                                }
                                if (lastActiveNetworkHandle != -1L && lastActiveNetworkHandle != handle) {
                                    return;
                                }
                                lastActiveNetworkHandle = -1L;
                                lastCapNetworkHandle = -1L;
                                lastCapTransportMask = -1;
                                lastVpnCapHandle = -1L;
                                lastVpnCapMask = -1;
                                org.colgram.core.net.MasqueTlsDialer.clearActivePhysicalNetworkIfHandle(handle);
                                org.colgram.core.net.MasqueH2Engine.onNetworkChanged(
                                        false, ColgramDpiBypass.isCellularNetwork(), true);
                            });
                            return;
                        }
                        defaultNetworkLost = true;
                        lastLostAtMs = SystemClock.elapsedRealtime();
                        lastNetworkValidated = false;
                        lastActiveNetworkHandle = -1L;
                        // Never wipe lastConfirmedTransport/lastConfirmedIface or flip cellularNetwork here:
                        // Android brings up LTE before onLost(wifi) fires, so flipping early causes onAvailable(cell)
                        // to hit sameCellular and skip handoff cleanup.
                        if (wasCellular) {
                            scheduleDebouncedCellularLostReap();
                        } else {
                            boolean alternateUp = false;
                            try {
                                Network activeNow = manager.getActiveNetwork();
                                if (activeNow != null && networkHandleOf(activeNow) != handle) {
                                    android.net.NetworkCapabilities ac = manager.getNetworkCapabilities(activeNow);
                                    alternateUp = ac != null
                                            && ac.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET);
                                }
                            } catch (Throwable ignored) {}
                            if (!alternateUp) {
                                scheduleDebouncedLostTask(WIFI_LOST_DEBOUNCE_MS, () -> {
                                    if (defaultNetworkLost && !ColgramDpiBypass.hasRecentRxWithin(3_000L)) {
                                        ColgramDpiBypass.closeAllActiveSessions();
                                        ColgramDpiBypass.closeAllSystemWideSessions();
                                        ColgramDpiBypass.clearTransientCooldowns();
                                    }
                                });
                            }
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "NetworkCallback.onLost failed", t);
                    }
                }
            };
            manager.registerDefaultNetworkCallback(callback);
            org.colgram.core.net.MasqueTlsDialer.setActiveNetworkRefreshHook(() ->
                    executor.execute(() -> refreshActivePhysicalNetworkForV2(manager)));
            if (physicalCacheCallbackRegistered.compareAndSet(false, true)) {
                try {
                    android.net.NetworkRequest physReq = new android.net.NetworkRequest.Builder()
                            .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                            .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                            .build();
                    ConnectivityManager.NetworkCallback physCb = new ConnectivityManager.NetworkCallback() {
                        @Override
                        public void onAvailable(Network net) {
                            if (net == null) return;
                            try {
                                android.net.NetworkCapabilities c = manager.getNetworkCapabilities(net);
                                if (c != null && !c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                                        && c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                                    CACHED_PHYSICAL_CAPS.put(net, c);
                                }
                                android.net.LinkProperties lp = manager.getLinkProperties(net);
                                if (lp != null) {
                                    CACHED_PHYSICAL_LP.put(net, lp);
                                    publishCachedPhysicalIpv6ToDoh();
                                }
                            } catch (Throwable ignored) {}
                        }

                        @Override
                        public void onCapabilitiesChanged(Network net, android.net.NetworkCapabilities caps) {
                            if (net == null) return;
                            if (caps != null && !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                                    && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                                CACHED_PHYSICAL_CAPS.put(net, caps);
                            } else {
                                CACHED_PHYSICAL_CAPS.remove(net);
                            }
                        }

                        @Override
                        public void onLinkPropertiesChanged(Network net, android.net.LinkProperties lp) {
                            if (net == null) return;
                            if (lp != null) {
                                CACHED_PHYSICAL_LP.put(net, lp);
                            } else {
                                CACHED_PHYSICAL_LP.remove(net);
                            }
                            publishCachedPhysicalIpv6ToDoh();
                        }

                        @Override
                        public void onLost(Network net) {
                            if (net == null) return;
                            CACHED_PHYSICAL_CAPS.remove(net);
                            CACHED_PHYSICAL_LP.remove(net);
                            publishCachedPhysicalIpv6ToDoh();
                        }
                    };
                    manager.registerNetworkCallback(physReq, physCb);
                    physicalCacheCallback = physCb;
                } catch (Throwable ignored) {
                    physicalCacheCallbackRegistered.set(false);
                }
            }
            return callback;
        }
    }

    private static void applyV2AlternateNetworkOnLost(ConnectivityManager manager, long lostHandle,
                                                      Network activeNowV2, android.net.NetworkCapabilities acV2) {
        defaultNetworkLost = false;
        lastCapNetworkHandle = -1L;
        lastCapTransportMask = -1;
        if (!acV2.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
            long altHandle = networkHandleOf(activeNowV2);
            boolean altCellular = (acV2.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)
                    && !acV2.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI))
                    || isMeteredWifiHotspot(acV2);
            int altTransport = classifyTransport(acV2);
            if (altTransport == TRANSPORT_NONE) {
                altTransport = altCellular ? TRANSPORT_CELLULAR : TRANSPORT_WIFI;
            }
            boolean altValidated = acV2.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            String altLinkSig = linkSignatureOf(manager, activeNowV2);
            String altIface = interfaceNameOf(altLinkSig);
            lastActiveNetworkHandle = altHandle;
            lastConfirmedTransport = altTransport;
            lastNetworkValidated = altValidated;
            if (!altIface.isEmpty()) lastConfirmedIface = altIface;
            if (!altLinkSig.isEmpty()) lastLinkSignature = altLinkSig;
            ColgramDpiBypass.setCellularNetwork(altCellular);
            publishNetworkWinnerFingerprint(altCellular, lastConfirmedIface, NetworkCallbackBridge.lastThirdPartyVpnActive);
            org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(activeNowV2, altHandle);
            org.colgram.core.net.MasqueH2Engine.onNetworkChanged(true, altCellular, true);
        } else {
            lastActiveNetworkHandle = -1L;
            org.colgram.core.net.MasqueTlsDialer.clearActivePhysicalNetworkIfHandle(lostHandle);
            if (NetworkCallbackBridge.isThirdPartyVpnCaps(acV2)) {
                NetworkCallbackBridge.seedThirdPartyVpnState(true);
                org.colgram.core.net.MasqueH2Engine.setSuspendedForExternalVpn(true);
                org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(null, 0L);
                if (appContext != null && shouldDetachLocalBaseForOverlay(appContext)) {
                    detachLocalBaseRouteForOverlay(appContext, "v2-alt-third-party-vpn");
                }
                executor.execute(() -> {
                    tgnetDiscardStaleConnections("third-party-vpn-direct");
                    tgnetSoftResume("third-party-vpn-direct");
                });
                return;
            }
            updateTransportCapabilities(manager, null);
            org.colgram.core.net.MasqueH2Engine.onNetworkChanged(
                    true, ColgramDpiBypass.isCellularNetwork(), true);
        }
        triggerV2HandoverRecovery("v2-handover-onlost");
    }

    private static void updateTransportCapabilities(ConnectivityManager manager, Network network) {
        if (manager == null) return;
        try {
            Network target = network != null ? network : manager.getActiveNetwork();
            android.net.NetworkCapabilities caps = target != null ? manager.getNetworkCapabilities(target) : null;
            if (caps == null || caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                // Find the underlying physical network so VPN TUN never masks 4G/LTE cellular mode!
                android.net.NetworkCapabilities physical = findPhysicalNetworkCapabilities(manager);
                if (physical != null) caps = physical;
            }
            if (caps != null && !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                boolean cellular = (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)
                        && !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI))
                        || isMeteredWifiHotspot(caps);
                if (cellular != ColgramDpiBypass.isCellularNetwork()) {
                    Log.i(TAG, "physical transport detected: carrierBacked=" + cellular);
                }
                ColgramDpiBypass.setCellularNetwork(cellular);
            }
        } catch (Throwable ignored) {}
    }

    private static boolean hasUsableLinkProperties(ConnectivityManager manager, Network network) {
        if (manager == null || network == null) return false;
        try {
            android.net.LinkProperties lp = manager.getLinkProperties(network);
            if (lp == null) return false;
            String iface = lp.getInterfaceName();
            if (iface == null || iface.trim().isEmpty()) return false;
            java.util.List<android.net.LinkAddress> addrs = lp.getLinkAddresses();
            java.util.List<android.net.RouteInfo> routes = lp.getRoutes();
            return (addrs != null && !addrs.isEmpty()) || (routes != null && !routes.isEmpty());
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Pure physical-transport preference selector: active Wi-Fi with link/routes ALWAYS beats
     * standby Cellular even when Google's captive-portal VALIDATED check stalls on RU Wi-Fi.
     */
    static int selectPreferredPhysicalTransport(boolean hasValidatedWifi, boolean hasWifiWithLink,
                                                boolean hasValidatedOther, boolean hasFallbackWifi,
                                                boolean hasFallbackOther) {
        if (hasValidatedWifi || hasWifiWithLink) return TRANSPORT_WIFI;
        if (hasValidatedOther) return TRANSPORT_CELLULAR;
        if (hasFallbackWifi) return TRANSPORT_WIFI;
        return hasFallbackOther ? TRANSPORT_OTHER : TRANSPORT_NONE;
    }

    @SuppressWarnings("deprecation")
    private static android.net.NetworkCapabilities findPhysicalNetworkCapabilities(ConnectivityManager manager) {
        try {
            Network active = manager.getActiveNetwork();
            if (active != null) {
                android.net.NetworkCapabilities ac = CACHED_PHYSICAL_CAPS.get(active);
                if (ac == null) ac = manager.getNetworkCapabilities(active);
                if (ac != null && !ac.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                        && ac.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        && (ac.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                            || ac.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED))) {
                    return ac;
                }
            }
            if (physicalCacheCallbackRegistered.get() && !CACHED_PHYSICAL_CAPS.isEmpty()) {
                android.net.NetworkCapabilities unvalidatedWifiWithLink = null;
                android.net.NetworkCapabilities bestAnyValidated = null;
                android.net.NetworkCapabilities fallbackWifi = null;
                android.net.NetworkCapabilities fallbackAny = null;
                for (java.util.Map.Entry<Network, android.net.NetworkCapabilities> e : CACHED_PHYSICAL_CAPS.entrySet()) {
                    Network n = e.getKey();
                    android.net.NetworkCapabilities c = e.getValue();
                    if (n == null || c == null || c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                            || !c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        continue;
                    }
                    boolean wifi = c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI);
                    boolean validated = c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                    if (validated) {
                        if (wifi) return c;
                        if (bestAnyValidated == null) bestAnyValidated = c;
                    } else if (wifi) {
                        if (unvalidatedWifiWithLink == null && hasUsableCachedLinkProperties(n, manager)) {
                            unvalidatedWifiWithLink = c;
                        }
                        if (fallbackWifi == null) fallbackWifi = c;
                    } else {
                        if (fallbackAny == null) fallbackAny = c;
                    }
                }
                if (unvalidatedWifiWithLink != null) return unvalidatedWifiWithLink;
                if (bestAnyValidated != null) return bestAnyValidated;
                if (fallbackWifi != null) return fallbackWifi;
                if (fallbackAny != null) return fallbackAny;
            }
            Network[] all = manager.getAllNetworks();
            if (all == null) return null;
            android.net.NetworkCapabilities unvalidatedWifiWithLink = null;
            android.net.NetworkCapabilities bestAnyValidated = null;
            android.net.NetworkCapabilities fallbackWifi = null;
            android.net.NetworkCapabilities fallbackAny = null;
            for (Network n : all) {
                if (n == null) continue;
                android.net.NetworkCapabilities c = manager.getNetworkCapabilities(n);
                if (c == null || c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                        || !c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    continue;
                }
                boolean wifi = c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI);
                boolean validated = c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                if (validated) {
                    if (wifi) return c;
                    if (bestAnyValidated == null) bestAnyValidated = c;
                } else if (wifi) {
                    if (unvalidatedWifiWithLink == null && hasUsableLinkProperties(manager, n)) {
                        unvalidatedWifiWithLink = c;
                    }
                    if (fallbackWifi == null) fallbackWifi = c;
                } else {
                    if (fallbackAny == null) fallbackAny = c;
                }
            }
            if (unvalidatedWifiWithLink != null) return unvalidatedWifiWithLink;
            if (bestAnyValidated != null) return bestAnyValidated;
            return fallbackWifi != null ? fallbackWifi : fallbackAny;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean isNetworkCallbackRegistered() {
        return networkCallbackRegistered.get() && networkCallback != null;
    }

    public static boolean hasRecentForceReconnectWithin(long windowMs) {
        if (windowMs <= 0L) return false;
        long last = lastForceReconnectAtMs;
        long now = safeClockMs();
        return last > 0L && now >= last && (now - last) < windowMs;
    }

    /** Called synchronously from ApplicationLoader's network callback on VPN / system network transitions. */
    public static void onSystemNetworkTransition(Context context, boolean isVpnTransition) {
        if (context != null && appContext == null) {
            appContext = context.getApplicationContext();
        }
        lastSystemVpnCheckedAtMs = 0L;
        ColgramDpiBypass.invalidateOverlayVpnCache();
        Context ctx = context != null ? context.getApplicationContext() : appContext;
        if (isVpnTransition && ctx != null
                && (ColgramCallSocksTunnel.isSystemDpiStartingOrRunning(ctx)
                        || "stopping".equals(ColgramCallSocksTunnel.systemDpiStatus(ctx)))) {
            // colgram-system-dpi excludes org.colgram.messenger, so our own system-DPI TUN
            // transitions must never wipe verified proxies or drop live sessions.
            return;
        }
        if (isNetworkCallbackRegistered()) {
            // NetworkCallbackBridge already owns cross-transport / third-party-VPN teardown and
            // reconnect; deduplicate here so ApplicationLoader never triggers a second session wipe.
            if (!isVpnTransition) {
                ColgramDpiBypass.clearStaleL3WhitelistIfRecovered();
            }
            return;
        }
        if (isVpnTransition) {
            ColgramDpiBypass.resetL3WhitelistCache();
            ColgramSessionHygiene.resetEgressForNetworkChange();
            ColgramDpiBypass.closeAllActiveSessions();
            invalidateNetworkProbeState("overlay transport changed");
        } else {
            ColgramDpiBypass.clearStaleL3WhitelistIfRecovered();
            if (ctx != null) {
                try {
                    ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                    if (cm != null) updateTransportCapabilities(cm, null);
                } catch (Throwable ignored) {}
            }
            tgnetSoftResume("system network transition");
        }
    }

    static boolean isTransportSwitchReason(String reason) {
        return "cellular transport changed".equals(reason)
                || (reason != null && reason.startsWith("overlay transport changed"));
    }

    private static volatile long selfInitiatedWarpStopRouteEpoch = -1L;
    private static volatile long selfInitiatedWarpStopSuppressUntilMs = 0L;
    private static final long SELF_WARP_STOP_EPOCH_SUPPRESS_MS = 5_000L;

    static boolean shouldSuppressNetworkEpochBumpForSelfWarpStop(
            String reason, long activeSelectionRouteEpoch, long suppressedRouteEpoch,
            long suppressUntilMs, long nowMs) {
        if (reason == null || !reason.startsWith("overlay transport changed")) return false;
        if (activeSelectionRouteEpoch < 0L || suppressedRouteEpoch < 0L) return false;
        return activeSelectionRouteEpoch == suppressedRouteEpoch
                && suppressUntilMs > 0L && nowMs <= suppressUntilMs;
    }

    private static List<ProxyItem> snapshotVerifiedPool() {
        synchronized (verifiedPool) {
            return new ArrayList<>(verifiedPool);
        }
    }

    static boolean shouldPreserveHealthyCellularSessionOnFlap(String reason,
                                                              boolean isCellular,
                                                              boolean masqueBridgeHealthy,
                                                              boolean liveEstablishedMainDc) {
        if (!isCellular) return false;
        if ("manual recheck".equals(reason) || isTransportSwitchReason(reason)) return false;
        return masqueBridgeHealthy || liveEstablishedMainDc;
    }

    static void invalidateNetworkProbeStateForTest(String reason) {
        invalidateNetworkProbeState(reason);
    }

    private static void invalidateNetworkProbeState(String reason) {
        // CG42: On cellular->cellular bearer/handle flaps, NEVER nuke healthy MASQUE or live
        // established Main-DC sessions with stopLocalSocksBridge() / closeAllActiveSessions() /
        // resetL3WhitelistCache() — probe liveness non-destructively first!
        if (shouldPreserveHealthyCellularSessionOnFlap(
                reason,
                ColgramDpiBypass.isCellularNetwork(),
                ColgramWarpMasqueTunnel.isLocalSocksBridgeHealthy()
                        || ColgramWarpMasqueTunnel.isLocalSocksBridgeOpenAndUnwedged(),
                ColgramDpiBypass.hasLiveEstablishedMainDcSession())) {
            ColgramDpiBypass.clearTransientCooldowns();
            ColgramWarpMasqueTunnel.probeLocalBridgeLivenessAsync();
            boolean[] reapedSilent = new boolean[1];
            boolean[] reapedStalled = new boolean[1];
            int reaped = ColgramDpiBypass.reapSilentWriteDeadSessions(reapedSilent)
                    + ColgramDpiBypass.reapStalledTcpSessions(reapedStalled);
            if (reaped > 0 && (reapedSilent[0] || reapedStalled[0])) {
                tgnetSoftResume("cellular-flap-reaped-dead");
            } else if (!isTelegramConnected()) {
                tgnetSoftResume("cellular-flap-preserve");
            }
            try {
                Log.i(TAG, "CG42 preserved healthy cellular sessions on flap (" + reason + ")");
            } catch (Throwable ignored) {}
            return;
        }
        ProxySelection activeSel = proxySelection;
        boolean suppressEpochBump = shouldSuppressNetworkEpochBumpForSelfWarpStop(
                reason,
                activeSel != null ? activeSel.routeEpoch : -1L,
                selfInitiatedWarpStopRouteEpoch,
                selfInitiatedWarpStopSuppressUntilMs,
                safeClockMs());
        if (!suppressEpochBump) {
            networkProbeEpoch.incrementAndGet();
        }
        boolean manual = "manual recheck".equals(reason);
        final boolean transportSwitched = isTransportSwitchReason(reason);
        final boolean networkSwitched = "network available".equals(reason)
                || transportSwitched;
        boolean preConnected = !networkSwitched && isTelegramConnected();
        ProxyItem active = currentActiveProxy;
        boolean recentlyAppliedRemote = !manual && active != null && !active.isLocalDpi()
                && SystemClock.elapsedRealtime() - lastApplyAt < 20_000L;
        for (ProxyItem proxy : snapshotVerifiedPool()) {
            if (!manual && !transportSwitched && (preConnected || recentlyAppliedRemote)
                    && (proxy == active || proxy.nativeVerified)) {
                continue;
            }
            if (!manual && !transportSwitched && !networkSwitched && proxy.nativeVerified && proxy.isAvailable) {
                // Keep fresh protocol-verified proxies visible and selectable across transient
                // link-property wobbles; mark catalogProtocolAt=0 so background checks refresh in place.
                proxy.catalogProtocolAt = 0L;
                continue;
            }
            if (!manual && !transportSwitched && proxy.nativeVerified && proxy.isAvailable) {
                proxy.catalogProtocolAt = 0L;
                continue;
            }
            proxy.isAvailable = false;
            proxy.nativeVerified = false;
            proxy.socksConnectOk = false;
            proxy.socksGreetedOk = false;
            proxy.lastCheckAt = 0L;
            proxy.tcpMs = -1;
            proxy.reachability = ProxyItem.Reachability.UNKNOWN;
        }
        if (networkSwitched || manual) {
            stockProxyViaLocalBypass.clear();
        }
        if (active != null && (manual || (!preConnected && !recentlyAppliedRemote))) {
            active.isAvailable = false;
            active.nativeVerified = false;
            active.socksConnectOk = false;
            active.socksGreetedOk = false;
            active.lastCheckAt = 0L;
            active.reachability = ProxyItem.Reachability.UNKNOWN;
        }
        deadRelayUntil.clear();
        if (networkSwitched || manual) {
            synchronized (relayPool) {
                for (ColgramProxyChain.Relay r : relayPool) {
                    if (r != null) {
                        r.dead = false;
                        r.rttMs = -1;
                    }
                }
            }
        }
        boolean fullReset = manual || networkSwitched;
        boolean linkChanged = reason != null && reason.contains("link properties");
        if (fullReset || linkChanged) {
            ColgramDohResolver.onNetworkChanged();
        } else {
            ColgramDohResolver.resetHealth();
        }
        ColgramDcRemap.invalidateFailedProbes();
        if (fullReset) {
            forceReconnectFailureStreak = 0;
            localBaseSoftResumed = false;
            boolean detachOverlayNow = appContext != null && shouldDetachLocalBaseForOverlay(appContext);
            boolean keepStableLocalLoopback = !detachOverlayNow
                    && (active != null && active.isLocalDpi()
                    && ColgramDpiBypass.isBound() && !isTgnetProxyDetached());
            if (manual) {
                ColgramDpiBypass.clearConnectionFailureBackoff();
                ColgramTelegramWsBridge.drainPrewarmedPool();
            } else {
                // Single atomic teardown + epoch bump + hint restore + prewarm inside onTransportSwitch.
                ColgramDpiBypass.onTransportSwitch(ColgramDpiBypass.isCellularNetwork());
            }
            // CG37: Keep 127.0.0.1:9876 proxy signature stable across network switches when the
            // loopback listener never changed ports — avoids destructive native_setProxySettings
            // double-nuke of all 5 tgnet DCs on every Wi-Fi <-> LTE transition!
            if (!keepStableLocalLoopback) {
                colgramResetProxySignatureCached();
            }
        } else {
            ColgramDpiBypass.clearTransientCooldowns();
        }
        directRouteCheckedAt = 0L;
        localRouteUnavailableUntil = 0L;
        if (networkSwitched) {
            recordPhysicalTransitionHandled(
                    lastConfirmedTransport != TRANSPORT_NONE
                            ? lastConfirmedTransport
                            : (ColgramDpiBypass.isCellularNetwork() ? TRANSPORT_CELLULAR : TRANSPORT_WIFI),
                    safeClockMs());
            tgConnectedSinceElapsedMs = 0L;
            l3RelayRound = 0;
            l3ZeroRelayStreak = 0;
            lastL3RelayRefreshAt = 0L;
            l3FirstWinnerSignaled.set(false);
            // Tear down any strict-L3 local WARP MASQUE H2 bridge asynchronously off ConnectivityThread
            // when leaving cellular or when the bridge is no longer healthy/open+unwedged.
            if (!ColgramDpiBypass.isCellularNetwork()
                    || (!ColgramWarpMasqueTunnel.isLocalSocksBridgeHealthy()
                        && !ColgramWarpMasqueTunnel.isLocalSocksBridgeOpenAndUnwedged())) {
                executor.execute(ColgramWarpMasqueTunnel::stopLocalSocksBridge);
            }
            if (autoWarpL3FallbackActive && !ColgramDpiBypass.isCellularNetwork()) {
                autoWarpL3FallbackActive = false;
                final Context downCtx = appContext;
                if (downCtx != null && !ColgramConfig.isWarpEnabled()) {
                    executor.execute(() -> {
                        try { ColgramWarpTunnel.bringDown(downCtx); } catch (Throwable ignored) {}
                    });
                }
            }
            if (appContext != null) {
                ColgramDohResolver.prefetchCriticalHosts();
                if (ColgramDpiBypass.isCellularNetwork() && !ColgramConfig.isWarpEnabled()
                        && !hasSystemVpn(appContext) && !ColgramDpiBypass.isOverlayVpnActive()
                        && ColgramConfig.isAutoProxyEnabled()
                        && !ColgramDpiBypass.isWsPreferredForCurrentTransport()) {
                    if (verifiedPool.isEmpty()) {
                        initVerifiedPool();
                    }
                    executor.execute(ColgramDpiBypass::probeStrictL3WhitelistStatus);
                    executor.execute(ColgramProxyManager::fastProbeCachedRelaysForL3);
                }
            }
        }
        final boolean connected = !networkSwitched && isTelegramConnected();
        if (manual || networkSwitched) {
            lastCatalogCycleFinishedAtMs = 0L;
            lastCatalogCycleCooldownMs = 0L;
            lastSourceFetchAttemptAt = 0L;
            consecutiveEmptySourceFetches = 0;
        }
        if (mainHandler != null) {
            mainHandler.post(() -> {
                localRouteUnavailableUntil = 0L;
                if (networkSwitched) {
                    if (!ColgramDpiBypass.wasExplicitlyStopped() && !ColgramDpiBypass.isBound()) {
                        ColgramDpiBypass.restartIfDead();
                    }
                    if (appContext != null && shouldDetachLocalBaseForOverlay(appContext)) {
                        detachLocalBaseRouteForOverlay(appContext, "network-switched-overlay");
                    } else if (active != null && active.autoSelected && !active.isLocalDpi()
                            && !ColgramConfig.isAutoProxyEnabled() && !isWarpActivelyOwningRoute()
                            && !isUserProxyDisabled() && currentActiveProxy == active) {
                        currentActiveProxy = null;
                        lastAppliedLocalDpiPort = -1;
                        ensureLocalBaseRoute(appContext);
                    } else if (currentActiveProxy == null && !isWarpActivelyOwningRoute()) {
                        ensureLocalBaseRoute(appContext);
                    }
                }
                if (manual || !isBackgroundCatalogSuppressedForDirectBypass()) {
                    publishPoolToStock();
                }
                if (networkSwitched) {
                    // CG37: Race-prewarm hot TLS 1.3 WSS sockets for DC2 + DC4 (<200ms) BEFORE
                    // kicking tgnet so tgnet's first connect() hits a 0ms pre-upgraded WSS socket
                    // instead of a cold dial storm!
                    executor.execute(() -> {
                        if (!ColgramConfig.isWarpEnabled() && !ColgramDpiBypass.isOverlayVpnActive()) {
                            ColgramTelegramWsBridge.racePrewarmMainDcsBlocking(
                                    ColgramDpiBypass.isCellularNetwork() ? 260L : 180L);
                        }
                        tgnetForceReconnect(reason);
                    });
                } else if (manual) {
                    executor.execute(() -> {
                        if (!ColgramConfig.isWarpEnabled() && !ColgramDpiBypass.isOverlayVpnActive()) {
                            ColgramTelegramWsBridge.racePrewarmMainDcsBlocking(
                                    ColgramDpiBypass.isCellularNetwork() ? 260L : 180L);
                        }
                        tgnetSoftResume("manual recheck");
                        tgnetCheckConnection();
                    });
                }
                if (backgroundProxySelection != null) backgroundProxyTick(backgroundProxySelection);
                else if (manual
                        || (!isBackgroundCatalogSuppressedForDirectBypass()
                                && !isPassiveCatalogWorkSuppressedWhenLocalHealthy()
                                && (catalogDiscoveryNeeded()
                                        || (!connected && backgroundRelayOrProxyWorkNeeded(false))))) {
                    scheduleBackgroundProxyCheck(manual ? 0L : PASSIVE_CATALOG_SETTLE_AFTER_CONNECT_MS);
                }
            });
        }
        try {
            Log.i(TAG, "invalidated direct-route probe cache (" + reason + ", cellular=" + ColgramDpiBypass.isCellularNetwork() + ")");
        } catch (Throwable ignored) {}
    }

    private static volatile long lastPhysicalTransitionHandledAtMs = 0L;
    private static volatile int lastPhysicalTransitionTransport = TRANSPORT_NONE;
    static final long NETWORK_TRANSITION_DEDUPE_MS = 2_500L;

    static boolean shouldDedupeNetworkTransition(int prevHandledTransport, int newTransport,
                                                 long lastHandledAtMs, long nowMs) {
        return prevHandledTransport != TRANSPORT_NONE
                && prevHandledTransport == newTransport
                && lastHandledAtMs > 0L
                && nowMs >= lastHandledAtMs
                && (nowMs - lastHandledAtMs) < NETWORK_TRANSITION_DEDUPE_MS;
    }

    private static void recordPhysicalTransitionHandled(int transport, long nowMs) {
        if (transport != TRANSPORT_NONE) {
            lastPhysicalTransitionTransport = transport;
            lastPhysicalTransitionHandledAtMs = nowMs;
        }
    }

    static boolean shouldSkipDoubleWipeOnVpnRecovery(boolean transportChanged, boolean wasLost,
                                                     long lastLossWipeAtMs, long nowMs) {
        return !transportChanged && wasLost && lastLossWipeAtMs > 0L
                && nowMs >= lastLossWipeAtMs && (nowMs - lastLossWipeAtMs) < 5_000L;
    }

    /**
     * Propagates physical interface changes observed inside ColgramVpnService (System-Wide DPI VPN)
     * into bypass session teardown, DNS/UDP flushing, and tgnet reconnection.
     */
    @SuppressWarnings("deprecation")
    private static Network findPhysicalNetwork(ConnectivityManager cm) {
        if (cm == null || android.os.Build.VERSION.SDK_INT < 23) return null;
        try {
            Network active = cm.getActiveNetwork();
            if (active != null) {
                android.net.NetworkCapabilities ac = CACHED_PHYSICAL_CAPS.get(active);
                if (ac == null) ac = cm.getNetworkCapabilities(active);
                if (ac != null && !ac.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                        && ac.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    return active;
                }
            }
            if (physicalCacheCallbackRegistered.get() && !CACHED_PHYSICAL_CAPS.isEmpty()) {
                Network bestValidated = null;
                Network fallback = null;
                for (java.util.Map.Entry<Network, android.net.NetworkCapabilities> e : CACHED_PHYSICAL_CAPS.entrySet()) {
                    Network n = e.getKey();
                    android.net.NetworkCapabilities c = e.getValue();
                    if (n == null || c == null || c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                            || !c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        continue;
                    }
                    if (c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                        if (c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) return n;
                        if (bestValidated == null) bestValidated = n;
                    } else if (fallback == null) {
                        fallback = n;
                    }
                }
                if (bestValidated != null) return bestValidated;
                if (fallback != null) return fallback;
            }
            Network[] all = cm.getAllNetworks();
            if (all == null) return null;
            Network bestValidated = null;
            Network fallback = null;
            for (Network n : all) {
                if (n == null) continue;
                android.net.NetworkCapabilities c = cm.getNetworkCapabilities(n);
                if (c == null || c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                        || !c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    continue;
                }
                if (c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    if (c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) return n;
                    if (bestValidated == null) bestValidated = n;
                } else if (fallback == null) {
                    fallback = n;
                }
            }
            return bestValidated != null ? bestValidated : fallback;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static void onVpnPhysicalNetworkChanged(boolean cellular, boolean hasNetwork) {
        lastSystemVpnCheckedAtMs = 0L;
        if (!hasNetwork) {
            long lostHandle = lastActiveNetworkHandle;
            defaultNetworkLost = true;
            long nowLost = safeClockMs();
            lastLostAtMs = nowLost;
            lastVpnLossWipeAtMs = nowLost;
            lastNetworkValidated = false;
            if (isNetPulseV2()) {
                lastActiveNetworkHandle = -1L;
                lastCapNetworkHandle = -1L;
                lastCapTransportMask = -1;
                if (lostHandle != -1L) {
                    org.colgram.core.net.MasqueTlsDialer.clearActivePhysicalNetworkIfHandle(lostHandle);
                }
                org.colgram.core.net.MasqueH2Engine.onNetworkChanged(false, cellular, true);
            }
            ColgramDpiBypass.closeAllActiveSessions();
            ColgramDpiBypass.closeAllSystemWideSessions();
            ColgramDpiBypass.flushSystemDpiDnsCache();
            ColgramCallUdpRelay.onNetworkChanged();
            return;
        }
        int newTransport = cellular ? TRANSPORT_CELLULAR : TRANSPORT_WIFI;
        Context ctx = appContext;
        ConnectivityManager cm = null;
        if (ctx != null) {
            try {
                cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                int classified = classifyTransport(findPhysicalNetworkCapabilities(cm));
                if (classified != TRANSPORT_NONE) {
                    newTransport = classified;
                }
            } catch (Throwable ignored) {}
        }
        boolean wasLost = defaultNetworkLost;
        int prevTransport = lastConfirmedTransport;
        boolean prevCellular = ColgramDpiBypass.isCellularNetwork();
        defaultNetworkLost = false;
        lastConfirmedTransport = newTransport;
        publishNetworkWinnerFingerprint(cellular, lastConfirmedIface, false);
        ColgramDpiBypass.setCellularNetwork(cellular);
        if (isNetPulseV2() && cm != null) {
            Network physNet = findPhysicalNetwork(cm);
            if (physNet != null) {
                long physHandle = networkHandleOf(physNet);
                lastActiveNetworkHandle = physHandle;
                org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(physNet, physHandle);
            }
        }
        boolean transportChanged = (cellular != prevCellular)
                || (prevTransport != TRANSPORT_NONE && prevTransport != newTransport);
        if (!transportChanged && !wasLost) {
            return;
        }
        if (isNetPulseV2()) {
            if (transportChanged && ColgramDpiBypass.hasActiveSystemDpiListener()) {
                ColgramDpiBypass.onTransportSwitch(cellular);
            }
            org.colgram.core.net.MasqueH2Engine.onNetworkChanged(true, cellular, true);
            triggerV2HandoverRecovery(transportChanged ? "v2-vpn-phys-transport" : "v2-vpn-phys-recovered");
            return;
        }
        long nowVpnMs = safeClockMs();
        if (shouldDedupeNetworkTransition(lastPhysicalTransitionTransport, newTransport,
                lastPhysicalTransitionHandledAtMs, nowVpnMs)) {
            return;
        }
        if (shouldSkipDoubleWipeOnVpnRecovery(transportChanged, wasLost, lastVpnLossWipeAtMs, nowVpnMs)) {
            ColgramDpiBypass.clearTransientCooldowns();
            executor.execute(() -> {
                if (!ColgramConfig.isWarpEnabled() && !ColgramDpiBypass.isOverlayVpnActive()) {
                    ColgramTelegramWsBridge.racePrewarmMainDcsBlocking(180L);
                }
                tgnetSoftResume("vpn handover recovered");
            });
            return;
        }
        invalidateNetworkProbeState(transportChanged ? "cellular transport changed" : "network available");
    }

    static void resetTransportStateForTest() {
        lastConfirmedTransport = TRANSPORT_NONE;
        lastConfirmedIface = "";
        defaultNetworkLost = false;
        lastVpnLossWipeAtMs = 0L;
        lastPhysicalTransitionHandledAtMs = 0L;
        lastPhysicalTransitionTransport = TRANSPORT_NONE;
        lastActiveNetworkHandle = -1L;
        lastNetworkValidated = false;
        lastWatchdogForceReconnectElapsedMs = 0L;
        CACHED_PHYSICAL_CAPS.clear();
        CACHED_PHYSICAL_LP.clear();
        physicalCacheCallbackRegistered.set(false);
        physicalCacheCallback = null;
        ColgramDohResolver.setActivePhysicalNetworkIpv6(null);
    }

    private static final ExecutorService STARTUP_DEFERRED = newBgPool(1, "colgram-proxy-deferred");
    /** Delay before any proxy-side socket work begins. */
    private static final long PROXY_START_DELAY_MS = 10_000L;
    /** Fast settle window before checking persisted built-in proxy config on startup. */
    private static final long STARTUP_ACTIVATION_DELAY_MS = 150L;

    static boolean shouldDeferColdStartSweep(boolean telegramConnected, long processStartMs, long nowMs) {
        if (telegramConnected) return false;
        return processStartMs > 0L && nowMs >= processStartMs
                && (nowMs - processStartMs) < COLD_START_SWEEP_GRACE_MS;
    }

    private static void runOrDeferColdStartCatalogWork() {
        long now = safeClockMs();
        if (shouldDeferColdStartSweep(isTelegramConnected(), processActivationAtElapsedMs, now)) {
            long waitMs = Math.max(1_000L, COLD_START_SWEEP_GRACE_MS - (now - processActivationAtElapsedMs));
            scheduler.schedule(ColgramProxyManager::runOrDeferColdStartCatalogWork, waitMs, TimeUnit.MILLISECONDS);
            return;
        }
        if (ColgramConfig.isBuiltinProxyEnabled()
                && !isBackgroundCatalogSuppressedForDirectBypass()
                && !isBackgroundCellularCatalogSuppressed()
                && !isPassiveCatalogWorkSuppressedWhenLocalHealthy()
                && (catalogDiscoveryNeeded() || backgroundRelayOrProxyWorkNeeded(false))) {
            sweepFast(null);
        }
        if (ColgramDpiBypass.isCellularNetwork() && !ColgramConfig.isWarpEnabled()) {
            if (!ColgramConfig.isBuiltinProxyEnabled()) {
                initVerifiedPool();
            }
            if (!isBackgroundCellularCatalogSuppressed()
                    && (ColgramDpiBypass.isStrictL3WhitelistDetected() || ColgramConfig.isAutoProxyEnabled())) {
                executor.execute(ColgramProxyManager::fastProbeCachedRelaysForL3);
            }
        }
    }

    private static void activateBuiltinProxyNow(long startupEpoch) {
        if (startupSavedProxy == null && appContext != null) {
            startupSavedProxy = loadStartupSavedProxy(appContext);
        }
        ColgramDpiBypass.startImmediately();
        Runnable startupRouteAction = () -> ColgramRouteEpoch.runIfCurrent(startupEpoch, () -> {
            ProxyItem saved = startupSavedProxy;
            if (!ColgramConfig.isWarpEnabled() && !isUserProxyDisabled()
                    && saved != null && !isInternalLoopbackEndpoint(saved)) {
                selectUserProxyForEpoch(appContext, saved, startupEpoch, false);
            } else if (!coldStartLocalBaseRouteEnsured.getAndSet(true)) {
                ensureLocalBaseRoute(appContext);
            }
        });
        if (mainHandler != null) mainHandler.post(startupRouteAction);
        else startupRouteAction.run();
        if (ColgramConfig.isBuiltinProxyEnabled()) {
            initVerifiedPool();
            if (!isBackgroundCatalogSuppressedForDirectBypass()
                    || (startupSavedProxy != null && !isInternalLoopbackEndpoint(startupSavedProxy))) {
                populateSharedConfigProxies();
            }
        }
        // Defer cold-start sweepFast(null) and fastProbeCachedRelaysForL3() until Telegram connects
        // OR >= 8s cold-start grace elapses so 127.0.0.1:9876 stays 100% dedicated to Main-DC connect
        // and updates.getDifference().
        runOrDeferColdStartCatalogWork();

        // Optional source discovery waits until the first screen and cached route are ready, and skips
        // scraping/probing altogether once direct Layer-1 bypass or an active route is connected.
        ColgramOptimizer.scheduleAfterStartup(() -> {
            try {
                if (ColgramConfig.isBuiltinProxyEnabled()
                        && !isBackgroundCatalogSuppressedForDirectBypass()
                        && !isBackgroundCellularCatalogSuppressed()
                        && !isPassiveCatalogWorkSuppressedWhenLocalHealthy()
                        && (catalogDiscoveryNeeded() || backgroundRelayOrProxyWorkNeeded(false))) {
                    fetchAndVerifyAllSources();
                }
            } catch (Throwable t) {
                Log.e(TAG, "Initial proxy fetch error", t);
            }
        });
        ensurePeriodicSchedulersRunning();
    }

    static boolean shouldRecycleLocalBridgeOnWatchStall(boolean strictL3,
                                                        boolean bridgeActive,
                                                        boolean bridgeHealthy,
                                                        boolean recentMainDcRx20s) {
        return strictL3 && bridgeActive && !bridgeHealthy && !recentMainDcRx20s;
    }

    static long computeLocalWatchPeriodSec(boolean foreground, boolean screenInteractive) {
        if (foreground) return 30L;
        return screenInteractive ? 60L : 300L;
    }

    static long computeLocalWatchEffectivePeriodSec(Context ctx, boolean foreground, boolean screenInteractive) {
        long baseSec = computeLocalWatchPeriodSec(foreground, screenInteractive);
        int factor = Math.max(1, ColgramPowerGuard.intervalFactor(ctx));
        if (foreground) {
            if (ctx != null && (ColgramOptimizer.shouldThrottleBackgroundNetwork(ctx)
                    || ColgramPowerGuard.shouldThrottle(ctx))) {
                return baseSec * 2L;
            }
            return baseSec;
        }
        if (!screenInteractive && ColgramConfig.isAlwaysBackgroundEnabled()) {
            return Math.min(1_800L, Math.max(300L, baseSec * factor));
        }
        if (!screenInteractive && factor == 5) {
            return Math.min(1_800L, baseSec * 3L);
        }
        return Math.min(1_800L, baseSec * factor);
    }

    private static volatile long localWatchScheduledPeriodSec = 0L;

    private static void ensureLocalWatchSchedulerRunning() {
        // CG68: Keep lightweight System-DPI reaper/hygiene alive even when NetPulse V2 is active.
        if (isNetPulseV2() && !ColgramDpiBypass.hasActiveSystemDpiListener()) return;
        final boolean foreground = ColgramUiBridge.isAppInForeground();
        final boolean screenOn = appContext == null || ColgramPowerGuard.isScreenInteractive(appContext);
        final long periodSec = computeLocalWatchEffectivePeriodSec(appContext, foreground, screenOn);
        synchronized (periodicTasksLock) {
            boolean needReschedule = (localRouteWatchTask == null
                    || localRouteWatchTask.isCancelled()
                    || localRouteWatchTask.isDone()
                    || localWatchScheduledForForeground != foreground
                    || (!foreground && localWatchScheduledForScreenOn != screenOn)
                    || localWatchScheduledPeriodSec != periodSec);
            if (!needReschedule) return;
            if (localRouteWatchTask != null) {
                localRouteWatchTask.cancel(false);
            }
            localWatchScheduledForForeground = foreground;
            localWatchScheduledForScreenOn = screenOn;
            localWatchScheduledPeriodSec = periodSec;
            localRouteWatchTask = scheduler.scheduleWithFixedDelay(() -> {
                // Event-driven 127.0.0.1:9876 bypass stays alive 24/7 (even in background);
                // offload blocking I/O onto executor so scheduler threads never stall.
                if (isNetPulseV2()) {
                    if (ColgramDpiBypass.hasActiveSystemDpiListener()) {
                        executor.execute(() -> {
                            try {
                                ColgramDpiBypass.reapStaleSystemWideSessions();
                                ColgramDpiBypass.performPeriodicUptimeHygiene();
                            } catch (Throwable ignored) {}
                        });
                    }
                    return;
                }
                final boolean inFg = ColgramUiBridge.isAppInForeground();
                final boolean throttled = ColgramPowerGuard.shouldThrottle(appContext)
                        || (appContext != null && ColgramOptimizer.shouldThrottleBackgroundNetwork(appContext));
                final boolean screenInteractiveNow = appContext == null || ColgramPowerGuard.isScreenInteractive(appContext);
                if (!inFg && ColgramDpiBypass.isBound() && isAnyAccountTelegramConnected()
                        && (throttled || !screenInteractiveNow)) {
                    return;
                }
                executor.execute(() -> {
                    try {
                        if (!ColgramDpiBypass.wasExplicitlyStopped()
                                && (!ColgramDpiBypass.isBound()
                                    || (inFg && currentActiveProxy == null && !shouldDetachLocalBaseForOverlay(appContext)))) {
                            ColgramDpiBypass.restartIfDead();
                            if (mainHandler != null) mainHandler.post(() -> ensureLocalBaseRoute(appContext));
                            else ensureLocalBaseRoute(appContext);
                        }
                        if (ColgramDpiBypass.activeSystemDpiVpn() != null
                                || ColgramDpiBypass.systemWideSessionCountForTest() > 0) {
                            ColgramDpiBypass.reapStaleSystemWideSessions();
                        }
                        if (!isAnyAccountTelegramConnected()) {
                            ProxyItem bgActive = currentActiveProxy;
                            if (bgActive != null && !bgActive.isLocalDpi() && bgActive != dcRemapItem) {
                                checkAndFailoverActiveProxyFast("bg-local-watch");
                            }
                            if (!inFg && ColgramConfig.isAlwaysBackgroundEnabled() && !throttled) {
                                if (shouldRecycleLocalBridgeOnWatchStall(
                                        ColgramDpiBypass.isStrictL3WhitelistDetected(),
                                        ColgramWarpMasqueTunnel.isLocalSocksBridgeActive(),
                                        ColgramWarpMasqueTunnel.isLocalSocksBridgeHealthy()
                                                || ColgramWarpMasqueTunnel.isLocalSocksBridgeOpenAndUnwedged(),
                                        ColgramDpiBypass.hasRecentMainDcRxWithin(20_000L))) {
                                    ColgramWarpMasqueTunnel.recycleLocalBridgeCarrierRateLimited("local-stall");
                                }
                                ColgramDpiBypass.reapStaleSessions(30_000L, 60_000L);
                                tgnetSoftResume("bg-local-watch");
                            } else {
                                if (shouldRecycleLocalBridgeOnWatchStall(
                                        ColgramDpiBypass.isStrictL3WhitelistDetected(),
                                        ColgramWarpMasqueTunnel.isLocalSocksBridgeActive(),
                                        ColgramWarpMasqueTunnel.isLocalSocksBridgeHealthy()
                                                || ColgramWarpMasqueTunnel.isLocalSocksBridgeOpenAndUnwedged(),
                                        ColgramDpiBypass.hasRecentMainDcRxWithin(20_000L))) {
                                    ColgramWarpMasqueTunnel.recycleLocalBridgeCarrierRateLimited("local-stall");
                                }
                                ColgramDpiBypass.reapStaleSessions(45_000L, 0L);
                            }
                        } else if (!isTelegramConnected() && !inFg && ColgramConfig.isAlwaysBackgroundEnabled() && !throttled) {
                            tgnetSoftResume("bg-local-watch-slot-resume");
                        }
                    } catch (Throwable ignored) {}
                });
            }, periodSec, periodSec, TimeUnit.SECONDS);
        }
    }

    static boolean shouldRunPeriodicSweep(boolean inForeground,
                                          boolean throttled,
                                          boolean localDpiBound,
                                          boolean telegramConnected,
                                          boolean proxyScreenVisible,
                                          boolean autoProxyEnabled,
                                          boolean strictL3) {
        if (!inForeground || throttled) return false;
        if (localDpiBound && telegramConnected && !proxyScreenVisible && !autoProxyEnabled && !strictL3) {
            return false;
        }
        return true;
    }

    private static void ensurePeriodicSchedulersRunning() {
        if (isNetPulseV2()) return;
        if (!ColgramUiBridge.isForegroundOrLaunching()) return;
        synchronized (periodicTasksLock) {
            if (poolSweepTask == null || poolSweepTask.isCancelled() || poolSweepTask.isDone()) {
                poolSweepTask = scheduler.scheduleWithFixedDelay(() -> {
                    try {
                        if (isBackgroundCatalogSuppressedForDirectBypass()
                                || !shouldRunPeriodicSweep(
                                        ColgramUiBridge.isAppInForeground(),
                                        ColgramPowerGuard.shouldThrottle(appContext),
                                        ColgramDpiBypass.isBound(),
                                        isTelegramConnected(),
                                        isProxyScreenVisible(),
                                        ColgramConfig.isAutoProxyEnabled(),
                                        ColgramDpiBypass.isStrictL3WhitelistDetected())
                                || (!catalogDiscoveryNeeded() && !backgroundRelayOrProxyWorkNeeded(false))) {
                            return;
                        }
                        if (ColgramConfig.isBuiltinProxyEnabled()) {
                            executor.execute(() -> {
                                try { sweepFast(null); } catch (Throwable t) { Log.w(TAG, "periodic sweep failed", t); }
                            });
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "periodic sweep failed", t);
                    }
                }, 60000, 300000, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
            if (healthCheckTask == null || healthCheckTask.isCancelled() || healthCheckTask.isDone()) {
                healthCheckTask = scheduler.scheduleWithFixedDelay(() -> {
                    try {
                        if (!ColgramConfig.isBuiltinProxyEnabled()) return;
                        if (!ColgramUiBridge.isAppInForeground()) return;
                        ProxyItem active = currentActiveProxy;
                        if (active != null && active.isLocalDpi()) {
                            // Never unbind/rebind or rotate 127.0.0.1:9876 while bound; all failover
                            // runs silently inside ColgramDpiBypass without resetting tgnet!
                            if (ColgramDpiBypass.isBound()) return;
                            Log.w(TAG, "local DPI listener not bound; restarting fixed port 9876");
                            executor.execute(() -> {
                                try {
                                    if (ColgramDpiBypass.restartIfDeadAndWait(3000)) {
                                        localRouteUnavailableUntil = 0L;
                                        if (mainHandler != null) mainHandler.post(() -> ensureLocalBaseRoute(appContext));
                                        else ensureLocalBaseRoute(appContext);
                                    }
                                } catch (Throwable ignored) {}
                            });
                            return;
                        }
                    } catch (Throwable ignored) {}
                }, 30, 45, TimeUnit.SECONDS);
            }
            if (watchdogTask == null || watchdogTask.isCancelled() || watchdogTask.isDone()) {
                watchdogActive = true;
                watchdogTask = scheduler.schedule(
                        ColgramProxyManager::runWatchdogTickAndReschedule,
                        WATCHDOG_ACTIVE_PERIOD_SEC,
                        TimeUnit.SECONDS);
            }
            if (feedRefreshTask == null || feedRefreshTask.isCancelled() || feedRefreshTask.isDone()) {
                feedRefreshTask = scheduler.scheduleWithFixedDelay(() -> {
                    try {
                        if (!ColgramUiBridge.isAppInForeground()
                                || ColgramPowerGuard.shouldThrottle(appContext)
                                || isBackgroundCatalogSuppressedForDirectBypass()
                                || isPassiveCatalogWorkSuppressedWhenLocalHealthy()
                                || (!catalogDiscoveryNeeded() && !backgroundRelayOrProxyWorkNeeded(false))) {
                            return;
                        }
                        executor.execute(() -> {
                            try {
                                fetchAndVerifyAllSources();
                            } catch (Throwable t) {
                                Log.w(TAG, "periodic proxy feed refresh failed", t);
                            }
                        });
                    } catch (Throwable t) {
                        Log.w(TAG, "periodic proxy feed refresh failed", t);
                    }
                }, 20, 20, TimeUnit.MINUTES);
            }
        }
    }

    private static volatile boolean watchdogActive = false;
    private static java.util.concurrent.ScheduledFuture<?> v2OverlayWatchdogTask;
    private static volatile boolean v2OverlayWatchdogActive = false;
    static final long WATCHDOG_ACTIVE_PERIOD_SEC = 8L;
    static final long WATCHDOG_IDLE_THROTTLED_PERIOD_SEC = 12L;
    static final long WATCHDOG_HEALTHY_CONNECTED_PERIOD_SEC = 60L;
    private static final boolean[] watchdogReapSilentFlag = new boolean[1];
    private static final boolean[] watchdogReapStalledFlag = new boolean[1];

    static long computeWatchdogPeriodSec(boolean connected, boolean hasRecentRx, boolean throttleNetWork) {
        return computeWatchdogPeriodSec(connected, hasRecentRx, true, throttleNetWork);
    }

    static long computeWatchdogPeriodSec(boolean connected, boolean hasRecentRx,
                                         boolean liveMainDc, boolean throttleNetWork) {
        if (!connected || !liveMainDc) {
            return WATCHDOG_ACTIVE_PERIOD_SEC;
        }
        if (!hasRecentRx || throttleNetWork) {
            return WATCHDOG_IDLE_THROTTLED_PERIOD_SEC;
        }
        return WATCHDOG_HEALTHY_CONNECTED_PERIOD_SEC;
    }

    private static long nextWatchdogDelaySec() {
        Context ctx = appContext;
        boolean connected = tgnetConnectionState() == TG_STATE_CONNECTED;
        boolean recentRx = ColgramDpiBypass.hasRecentRxWithin(15_000L)
                || ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(15_000L);
        boolean liveMainDc = ColgramDpiBypass.hasLiveEstablishedMainDcSession()
                && !ColgramDpiBypass.hasPendingSilentWriteSession()
                && (!ColgramWarpMasqueTunnel.isLocalSocksBridgeActive()
                    || ColgramWarpMasqueTunnel.isLocalSocksBridgeHealthy()
                    || ColgramWarpMasqueTunnel.isLocalSocksBridgeOpenAndUnwedged());
        boolean throttleNet = ctx != null && (ColgramPowerGuard.shouldThrottle(ctx)
                || ColgramOptimizer.shouldThrottleBackgroundNetwork(ctx));
        return computeWatchdogPeriodSec(connected, recentRx, liveMainDc, throttleNet);
    }

    private static void runWatchdogTickAndReschedule() {
        if (isNetPulseV2()) return;
        try {
            connectionWatchdogTick();
        } catch (Throwable t) {
            Log.w(TAG, "connection watchdog: " + t);
        } finally {
            synchronized (periodicTasksLock) {
                if (watchdogActive && ColgramUiBridge.isForegroundOrLaunching()) {
                    long delaySec = nextWatchdogDelaySec();
                    try {
                        watchdogTask = scheduler.schedule(
                                ColgramProxyManager::runWatchdogTickAndReschedule,
                                delaySec,
                                TimeUnit.SECONDS);
                    } catch (Throwable ignored) {
                        watchdogTask = null;
                    }
                }
            }
        }
    }

    private static void ensureV2OverlayWatchdogRunning() {
        if (!isNetPulseV2() || !ColgramUiBridge.isForegroundOrLaunching()) return;
        if (appContext != null && !ColgramPowerGuard.isScreenInteractive(appContext)) return;
        synchronized (periodicTasksLock) {
            v2OverlayWatchdogActive = true;
            if (v2OverlayWatchdogTask == null || v2OverlayWatchdogTask.isCancelled() || v2OverlayWatchdogTask.isDone()) {
                v2OverlayWatchdogTask = scheduler.schedule(
                        ColgramProxyManager::runV2OverlayWatchdogTickAndReschedule,
                        WATCHDOG_ACTIVE_PERIOD_SEC,
                        TimeUnit.SECONDS);
            }
        }
    }

    public static void nudgeV2OverlayWatchdogFast() {
        if (!isNetPulseV2() || !ColgramUiBridge.isForegroundOrLaunching()) return;
        if (appContext != null && !ColgramPowerGuard.isScreenInteractive(appContext)) return;
        synchronized (periodicTasksLock) {
            if (!v2OverlayWatchdogActive) {
                v2OverlayWatchdogActive = true;
            }
            if (v2OverlayWatchdogTask != null && !v2OverlayWatchdogTask.isDone() && !v2OverlayWatchdogTask.isCancelled()) {
                long remMs = v2OverlayWatchdogTask.getDelay(TimeUnit.MILLISECONDS);
                if (remMs <= 2_500L) return;
                v2OverlayWatchdogTask.cancel(false);
            }
            try {
                v2OverlayWatchdogTask = scheduler.schedule(
                        ColgramProxyManager::runV2OverlayWatchdogTickAndReschedule,
                        2L,
                        TimeUnit.SECONDS);
            } catch (Throwable ignored) {
                v2OverlayWatchdogTask = null;
            }
        }
    }

    private static void stopV2OverlayWatchdog() {
        synchronized (periodicTasksLock) {
            v2OverlayWatchdogActive = false;
            if (v2OverlayWatchdogTask != null) {
                v2OverlayWatchdogTask.cancel(false);
                v2OverlayWatchdogTask = null;
            }
        }
    }

    private static void runV2OverlayWatchdogTickAndReschedule() {
        if (!isNetPulseV2()) return;
        try {
            v2OverlayWatchdogTick();
        } catch (Throwable t) {
            Log.w(TAG, "v2 overlay watchdog: " + t);
        } finally {
            synchronized (periodicTasksLock) {
                boolean screenOnNow = appContext == null || ColgramPowerGuard.isScreenInteractive(appContext);
                if (v2OverlayWatchdogActive && isNetPulseV2()
                        && ColgramUiBridge.isForegroundOrLaunching() && screenOnNow) {
                    int st = tgnetConnectionState();
                    boolean warpRecovering = ColgramConfig.isWarpEnabled() && !ColgramWarpTunnel.isUp();
                    boolean overlayDetachedMismatch = localBaseDetachedForOverlay
                            && !ColgramWarpTunnel.isUp()
                            && !NetworkCallbackBridge.lastThirdPartyVpnActive
                            && !org.colgram.core.net.MasqueH2Engine.isSuspendedForWarpTun()
                            && !org.colgram.core.net.MasqueH2Engine.isSuspendedForExternalVpn();
                    boolean activeOverlayOrRecovering = warpRecovering
                            || overlayDetachedMismatch
                            || st != TG_STATE_CONNECTED
                            || v2UpdatingStallSinceMs > 0L
                            || org.colgram.core.net.MasqueH2Engine.isPersistentFailure();
                    long delaySec = activeOverlayOrRecovering
                            ? WATCHDOG_ACTIVE_PERIOD_SEC
                            : WATCHDOG_HEALTHY_CONNECTED_PERIOD_SEC;
                    try {
                        v2OverlayWatchdogTask = scheduler.schedule(
                                ColgramProxyManager::runV2OverlayWatchdogTickAndReschedule,
                                delaySec,
                                TimeUnit.SECONDS);
                    } catch (Throwable ignored) {
                        v2OverlayWatchdogTask = null;
                    }
                }
            }
        }
    }

    private static void v2OverlayWatchdogTick() {
        Context ctx = appContext;
        if (ctx == null || !isNetPulseV2()) return;
        boolean inForeground = ColgramUiBridge.isForegroundOrLaunching();
        boolean screenInteractive = ColgramPowerGuard.isScreenInteractive(ctx);
        if (shouldSkipWatchdogTick(false, inForeground, defaultNetworkLost, screenInteractive)) {
            overlayStallSinceMs = 0L;
            v2ConnectedSinceMs = 0L;
            return;
        }
        long nowElapsed = SystemClock.elapsedRealtime();
        boolean warpManaged = ColgramConfig.isWarpEnabled() || ColgramWarpTunnel.isUp();
        boolean warpStartingOrUp = ColgramWarpTunnel.isUp() || ColgramWarpMasqueTunnel.isStartingOrUp();
        boolean liveExtVpn = reconcileLiveExternalVpnState(ctx, false);
        if (!warpStartingOrUp && org.colgram.core.net.MasqueH2Engine.isSuspendedForWarpTun()) {
            org.colgram.core.net.MasqueH2Engine.setSuspendedForWarpTun(false);
        }
        if (!liveExtVpn && org.colgram.core.net.MasqueH2Engine.isSuspendedForExternalVpn()) {
            reconcileLiveExternalVpnState(ctx, true);
        }
        int state = tgnetConnectionState();
        if (warpManaged || liveExtVpn) {
            resetV2UpdatingWatchdogState();
            runOverlayHealthWatchdogTick(ctx, warpManaged, state, nowElapsed);
            return;
        }
        overlayStallSinceMs = 0L;
        overlayWarpHealthChecks = 0;
        if (localBaseDetachedForOverlay && currentActiveProxy == null
                && !shouldDetachLocalBaseForOverlay(ctx)) {
            reconcileLocalBaseRouteAfterOverlayChange(ctx);
        }
        // CG63 RC #5: Saved external user proxy under V2 — monitor reachability & failover instead of deadlocking!
        if (isExternalRemoteProxyActive()) {
            resetV2UpdatingWatchdogState();
            if (state != TG_STATE_CONNECTED && state != TG_STATE_WAITING_FOR_NETWORK && state >= 0) {
                boolean probeReady = lastV2ExtProxyProbeAtMs <= 0L
                        || nowElapsed < lastV2ExtProxyProbeAtMs
                        || (nowElapsed - lastV2ExtProxyProbeAtMs) >= V2_EXT_PROXY_STALL_PROBE_COOLDOWN_MS;
                if (probeReady) {
                    lastV2ExtProxyProbeAtMs = nowElapsed;
                    executor.execute(() -> checkAndFailoverActiveProxyFast("v2-watchdog-ext-proxy"));
                }
            } else {
                lastV2ExtProxyProbeAtMs = 0L;
            }
            return;
        }
        // CG63 RC #2 + CG64.5 RC-A/RC-B: Active V2 stall, dial-failure & all-edges-degraded watchdog.
        boolean allEdgesDegraded = false;
        boolean persistentFailure = false;
        boolean dialFailurePersistent = false;
        boolean missingV6Dc24Degraded = false;
        int consecutiveDialFails = 0;
        long unreachableDurationMs = 0L;
        boolean hasRecentMainDcRx = false;
        boolean hasRecentSlot0Rx10s = false;
        boolean slot0HealthVerified = false;
        boolean carrierConnected = false;
        try {
            allEdgesDegraded = org.colgram.core.net.MasqueH2Engine.isAllEdgesDegraded();
            persistentFailure = org.colgram.core.net.MasqueH2Engine.isPersistentFailure();
            missingV6Dc24Degraded = org.colgram.core.net.MasqueH2Engine.isMissingTunnelIpv6Degraded();
            consecutiveDialFails = org.colgram.core.net.MasqueH2Engine.getConsecutiveDialFailures();
            dialFailurePersistent = consecutiveDialFails >= 2;
            unreachableDurationMs = org.colgram.core.net.MasqueH2Engine.getUnreachableDurationMs();
            hasRecentMainDcRx = org.colgram.core.net.MasqueH2Engine.hasRecentMainDcFlowRxWithin(8_000L);
            hasRecentSlot0Rx10s = org.colgram.core.net.MasqueH2Engine.hasRecentSlot0FlowRxWithin(V2_SLOT0_SYNC_RX_GUARD_MS);
            slot0HealthVerified = org.colgram.core.net.MasqueH2Engine.isSlot0HealthVerified();
            carrierConnected = org.colgram.core.net.MasqueH2Engine.isConnected();
        } catch (Throwable ignored) {}

        if (state == TG_STATE_WAITING_FOR_NETWORK || state < 0) {
            boolean hasInternetOrMasque = carrierConnected || hasCatalogNetwork(ctx);
            if (state == TG_STATE_WAITING_FOR_NETWORK && hasInternetOrMasque) {
                if (v2WaitingForNetSinceMs <= 0L || nowElapsed < v2WaitingForNetSinceMs) {
                    v2WaitingForNetSinceMs = nowElapsed;
                } else if ((nowElapsed - v2WaitingForNetSinceMs) >= 5_000L) {
                    v2WaitingForNetSinceMs = nowElapsed;
                    executor.execute(() -> {
                        tgnetSoftResume("v2-waiting-for-net-recovery");
                        tgnetCheckConnection();
                    });
                }
            } else {
                v2WaitingForNetSinceMs = 0L;
            }
            resetV2UpdatingWatchdogState();
            return;
        }
        v2WaitingForNetSinceMs = 0L;
        if (state == TG_STATE_CONNECTED) {
            if (carrierConnected && !persistentFailure) {
                if (v2ConnectedSinceMs == 0L || nowElapsed < v2ConnectedSinceMs) {
                    v2ConnectedSinceMs = nowElapsed;
                }
            } else {
                v2ConnectedSinceMs = 0L;
            }
            long continuousConnectedMs = (v2ConnectedSinceMs > 0L && nowElapsed >= v2ConnectedSinceMs)
                    ? (nowElapsed - v2ConnectedSinceMs)
                    : 0L;
            if (shouldResetV2StallOnConnected(
                    hasRecentMainDcRx,
                    slot0HealthVerified,
                    carrierConnected,
                    persistentFailure,
                    continuousConnectedMs)) {
                resetV2UpdatingWatchdogState();
            }
            return;
        }
        v2ConnectedSinceMs = 0L;

        if (isV2FallbackEligibleTgState(state)) {
            boolean activelyReceivingInUpdating = (state == TG_STATE_UPDATING)
                    && (hasRecentMainDcRx || hasRecentSlot0Rx10s);
            if (!activelyReceivingInUpdating && (v2UpdatingStallSinceMs == 0L || nowElapsed < v2UpdatingStallSinceMs)) {
                v2UpdatingStallSinceMs = nowElapsed;
            }
            long currentStallMs = (v2UpdatingStallSinceMs > 0L && nowElapsed >= v2UpdatingStallSinceMs)
                    ? (nowElapsed - v2UpdatingStallSinceMs)
                    : 0L;
            if (missingV6Dc24Degraded && !hasRecentMainDcRx && !hasRecentSlot0Rx10s) {
                Log.w(TAG, "CG64.7 V2 watchdog: missing srcV6 with DC2/DC4 0-RX blackhole (state=" + state
                        + ", stallMs=" + currentStallMs + "); auto-falling back to V1 direct TLS/WSS bypass");
                triggerV2AutoFallbackToV1(ctx, "v2-missing-ipv6-dc24-blackhole");
                return;
            }
            String fallbackReason = evaluateV2PersistentFailureFallbackReason(
                    state,
                    persistentFailure,
                    dialFailurePersistent,
                    allEdgesDegraded,
                    currentStallMs,
                    unreachableDurationMs,
                    v2UpdatingRotateCycles,
                    hasRecentMainDcRx,
                    carrierConnected);
            if (fallbackReason != null) {
                Log.w(TAG, "CG64.5 V2 watchdog: persistent MASQUE failure (" + fallbackReason
                        + ", state=" + state
                        + ", stallMs=" + currentStallMs
                        + ", unreachableMs=" + unreachableDurationMs
                        + ", allEdgesDegraded=" + allEdgesDegraded
                        + ", dialFails=" + consecutiveDialFails
                        + "); auto-falling back to V1 direct TLS/WSS bypass");
                triggerV2AutoFallbackToV1(ctx, fallbackReason);
                return;
            }
            // Even when carrierConnected==true && !isPersistentFailure(), escalate stuck CONNECTING_TO_PROXY (4)
            // / CONNECTING (1) with 0 Main-DC flow RX: 12s reap/wake -> 20s forceRotateCarrier -> 30s fallback.
            if (state == TG_STATE_CONNECTING_TO_PROXY || state == TG_STATE_CONNECTING) {
                if (hasRecentMainDcRx) {
                    if (slot0HealthVerified) {
                        resetV2UpdatingWatchdogState();
                    }
                    return;
                }
                int connAction = evaluateV2ConnectingStallAction(
                        state,
                        currentStallMs,
                        false,
                        v2UpdatingRecoveryCycles,
                        v2UpdatingRotateCycles,
                        lastV2UpdatingReapAtMs,
                        lastV2UpdatingRotateAtMs,
                        nowElapsed);
                if (connAction == V2_UPDATING_ACTION_REAP_AND_RESUME) {
                    lastV2UpdatingReapAtMs = nowElapsed;
                    v2UpdatingRecoveryCycles++;
                    final int cycle = v2UpdatingRecoveryCycles;
                    Log.w(TAG, "CG64.7 V2 watchdog: state=" + state + " stuck " + currentStallMs
                            + "ms with 0 Main-DC RX (carrierConnected=" + carrierConnected
                            + ", cycle=" + cycle + "); reaping wedged flows + wake pulse");
                    executor.execute(() -> {
                        int reaped = 0;
                        try {
                            reaped = org.colgram.core.net.MasqueH2Engine.reapWedgedInteractiveFlows(V2_CONNECTING_REAP_STALL_MS);
                            org.colgram.core.net.MasqueH2Engine.onWakePulse();
                        } catch (Throwable ignored) {}
                        tgnetSoftResume("v2-connecting-stall reaped=" + reaped + " cycle=" + cycle);
                    });
                } else if (connAction == V2_UPDATING_ACTION_ROTATE_CARRIER) {
                    lastV2UpdatingRotateAtMs = nowElapsed;
                    v2UpdatingRotateCycles++;
                    final int rotCycle = v2UpdatingRotateCycles;
                    Log.w(TAG, "CG64.7 V2 watchdog: state=" + state + " stuck " + currentStallMs
                            + "ms (rotCycle=" + rotCycle + "); forcing MASQUE carrier rotation");
                    executor.execute(() -> {
                        try {
                            org.colgram.core.net.MasqueH2Engine.forceRotateCarrier("v2-connecting-stuck");
                        } catch (Throwable ignored) {}
                        tgnetDiscardStaleConnections("v2-connecting-stuck-rotate");
                        tgnetSoftResume("v2-connecting-stuck-rotate");
                    });
                } else if (connAction == V2_UPDATING_ACTION_FALLBACK_V1) {
                    Log.w(TAG, "CG64.7 V2 watchdog: state=" + state + " stuck " + currentStallMs
                            + "ms after reap+rotate; auto-falling back to V1 direct TLS/WSS bypass");
                    triggerV2AutoFallbackToV1(ctx, "v2-connecting-stuck-fallback");
                }
                return;
            }
        }

        if (state != TG_STATE_UPDATING) {
            return;
        }
        // Protect large admin-group syncs (e.g. 5399 unread): skip discard while ANY flow on slot0 has RX within 10s.
        if (hasRecentMainDcRx || hasRecentSlot0Rx10s) {
            if (slot0HealthVerified) {
                resetV2UpdatingWatchdogState();
            } else {
                v2UpdatingStallSinceMs = 0L;
            }
            return;
        }
        if (v2UpdatingStallSinceMs == 0L || nowElapsed < v2UpdatingStallSinceMs) {
            v2UpdatingStallSinceMs = nowElapsed;
            return;
        }
        long updatingStallMs = nowElapsed - v2UpdatingStallSinceMs;
        int action = evaluateV2UpdatingWatchdogAction(
                state,
                updatingStallMs,
                false,
                allEdgesDegraded,
                v2UpdatingRecoveryCycles,
                v2UpdatingRotateCycles,
                lastV2UpdatingReapAtMs,
                lastV2UpdatingRotateAtMs,
                nowElapsed);
        if (action == V2_UPDATING_ACTION_REAP_AND_RESUME) {
            lastV2UpdatingReapAtMs = nowElapsed;
            v2UpdatingRecoveryCycles++;
            final int cycle = v2UpdatingRecoveryCycles;
            Log.w(TAG, "CG63 V2 watchdog: TG_STATE_UPDATING stuck " + updatingStallMs
                    + "ms with 0 Main-DC RX (cycle=" + cycle + "); reaping wedged flows + discard + soft-resume");
            executor.execute(() -> {
                int reaped = 0;
                try {
                    reaped = org.colgram.core.net.MasqueH2Engine.reapWedgedInteractiveFlows(V2_UPDATING_REAP_STALL_MS);
                } catch (Throwable ignored) {}
                tgnetDiscardStaleConnections("v2-updating-stall");
                tgnetSoftResume("v2-updating-stall reaped=" + reaped + " cycle=" + cycle);
                triggerMessagesControllerDifferenceRecovery();
            });
        } else if (action == V2_UPDATING_ACTION_ROTATE_CARRIER) {
            lastV2UpdatingRotateAtMs = nowElapsed;
            v2UpdatingRotateCycles++;
            final int rotCycle = v2UpdatingRotateCycles;
            Log.w(TAG, "CG63 V2 watchdog: TG_STATE_UPDATING stuck " + updatingStallMs
                    + "ms (cycles=" + v2UpdatingRecoveryCycles + ", allEdgesDegraded=" + allEdgesDegraded
                    + ", rotCycle=" + rotCycle + "); forcing MASQUE carrier rotation");
            executor.execute(() -> {
                try {
                    org.colgram.core.net.MasqueH2Engine.forceRotateCarrier("v2-updating-stuck");
                } catch (Throwable ignored) {}
                tgnetDiscardStaleConnections("v2-updating-stuck-rotate");
                tgnetSoftResume("v2-updating-stuck-rotate");
                triggerMessagesControllerDifferenceRecovery();
            });
        } else if (action == V2_UPDATING_ACTION_FALLBACK_V1) {
            Log.w(TAG, "CG63 V2 watchdog: TG_STATE_UPDATING persisted across carrier rotations ("
                    + updatingStallMs + "ms, allEdgesDegraded=" + allEdgesDegraded
                    + "); switching to V1 direct TLS/WSS DPI bypass");
            triggerV2AutoFallbackToV1(ctx, allEdgesDegraded ? "v2-updating-edges-degraded" : "v2-updating-stuck-fallback");
        }
    }

    private static void stopBackgroundFeedScraping() {
        synchronized (periodicTasksLock) {
            watchdogActive = false;
            v2OverlayWatchdogActive = false;
            java.util.concurrent.ScheduledFuture<?>[] tasks = {
                poolSweepTask, feedRefreshTask, watchdogTask, healthCheckTask, updatingFastCheckTask, v2OverlayWatchdogTask
            };
            for (java.util.concurrent.ScheduledFuture<?> t : tasks) {
                if (t != null) t.cancel(false);
            }
            poolSweepTask = null;
            feedRefreshTask = null;
            watchdogTask = null;
            healthCheckTask = null;
            updatingFastCheckTask = null;
            v2OverlayWatchdogTask = null;
        }
    }

    /** tgnet's ConnectionState* constants, from org.telegram.tgnet.ConnectionsManager. */
    private static final int TG_STATE_CONNECTING = 1;
    private static final int TG_STATE_WAITING_FOR_NETWORK = 2;
    private static final int TG_STATE_CONNECTED = 3;
    private static final int TG_STATE_CONNECTING_TO_PROXY = 4;
    private static final int TG_STATE_UPDATING = 5;
    private static int watchdogUnconnectedTicks = 0;
    private static int localBaseUnconnectedTicks = 0;
    private static int localBaseUpdatingTicks = 0;

    /**
     * Ticks on which the applied node passed every protocol check and still carried nothing.
     *
     * <p>Kept apart from {@link #watchdogUnconnectedTicks} on purpose: that one is cleared by the
     * re-dial branch a few lines below, so sharing it let the two conditions reset each other and
     * neither ever reached its threshold.
     */
    private static int checksPassButUnconnectedTicks = 0;
    private static int watchdogRedials = 0;
    private static int directUnconnectedTicks = 0;
    /** Watchdog ticks spent waiting for the direct remap to produce a connection. */
    private static int dcRemapTicks = 0;
    // The direct remapper searches a bounded set of Telegram-owned addresses. Let that pass
    // finish, then fall back to the remembered/harvested proxy pool instead of pinning the UI
    // to a dead loopback route for a full minute.
    private static final int DC_REMAP_VERDICT_TICKS = 3;
    /** How often to ask Telegram for its published server addresses. */
    private static final long FRESH_ADDRESSES_INTERVAL_MS = 120000L;

    /** True once the remap has had its window and Telegram is still not connected. */
    private static boolean dcRemapGaveUp() {
        return dcRemapTicks >= DC_REMAP_VERDICT_TICKS;
    }

    /**
     * One watchdog pass: if a proxy is applied and Telegram is not connected, either re-dial or
     * move to another node. Three ticks of grace (30 s) before acting, because a normal reconnect
     * is not an outage, and a cap on re-dials so a node that answers but cannot carry traffic gets
     * replaced instead of being poked forever.
     */
    /**
     * True for an applied entry that points at this process's own loopback plumbing but is
     * neither the DPI listener nor the DC remap - i.e. a chain hop whose port died with the
     * previous process. Those are never user choices and must not block rotation.
     */
    private static boolean isStaleLocalHop(ProxyItem item) {
        if (item == null || !"127.0.0.1".equals(item.address)) return false;
        if (item.isLocalDpi()) return false;
        if (item == dcRemapItem) return false;
        if (ColgramProxyChain.isOpen(item.port)) return false;
        return true;
    }

    private static long lastWatchdogTrafficBytes = 0L;
    private static long lastWatchdogMainDcTrafficBytes = 0L;
    private static volatile boolean localBaseSoftResumed = false;

    /**
     * Refreshes bypass state after a prolonged local-base stall without blindly wiping confirmed
     * strict-L3 state or {@code EgressMode}; when L3 SYN blocking is active, runs a non-destructive
     * direct WSS-edge probe and refreshes relays if still blocked.
     */
    static void invokeRefreshBypassAfterLocalStallForTest() {
        refreshBypassAfterLocalStall();
    }

    private static void refreshBypassAfterLocalStall() {
        if (isNetPulseV2()) return;
        localRouteUnavailableUntil = 0L;
        ColgramDpiBypass.reapStaleSessions(25_000L, 120_000L);
        ColgramTelegramWsBridge.drainPrewarmedPool();
        ColgramDpiBypass.clearStaleL3WhitelistIfRecovered();
        if (ColgramDpiBypass.isStrictL3WhitelistDetected()) {
            if (ColgramWarpMasqueTunnel.shouldRecycleUnhealthyLocalBridge(
                    ColgramWarpMasqueTunnel.isLocalSocksBridgeActive(),
                    ColgramWarpMasqueTunnel.isLocalSocksBridgeHealthy(),
                    ColgramWarpMasqueTunnel.isLocalSocksBridgeOpenAndUnwedged())) {
                ColgramWarpMasqueTunnel.recycleLocalBridgeCarrierRateLimited("local-stall");
            }
            ColgramDpiBypass.clearTransientCooldowns();
            executor.execute(() -> {
                boolean directWssOk = ColgramDpiBypass.probeDirectWssEdgeSync();
                if (!directWssOk
                        && ColgramDpiBypass.isStrictL3WhitelistDetected()
                        && ColgramDpiBypass.isInternalL3RelayRescueAllowed()) {
                    maybeStartAutoWarpMasqueH2LocalBridge(appContext);
                    triggerImmediateL3RelayRefresh();
                } else if (directWssOk
                        && !ColgramDpiBypass.isStrictL3WhitelistDetected()
                        && ColgramDpiBypass.probeDirectWssEdgeSync()
                        && !ColgramDpiBypass.isStrictL3WhitelistDetected()) {
                    ColgramWarpMasqueTunnel.stopLocalSocksBridge();
                }
            });
        } else {
            ColgramDpiBypass.resetL3WhitelistCache();
            ColgramDpiBypass.clearTransientCooldowns();
            executor.execute(() -> {
                ColgramDpiBypass.probeStrictL3WhitelistStatus();
                if (!ColgramDpiBypass.isStrictL3WhitelistDetected()
                        && ColgramDpiBypass.probeDirectWssEdgeSync()
                        && ColgramDpiBypass.probeDirectWssEdgeSync()
                        && !ColgramDpiBypass.isStrictL3WhitelistDetected()) {
                    ColgramWarpMasqueTunnel.stopLocalSocksBridge();
                }
            });
        }
        ProxyItem curActive = currentActiveProxy;
        if (curActive == null || !curActive.isLocalDpi() || !ColgramDpiBypass.isBound()) {
            colgramResetProxySignatureCached();
        }
    }

    /**
     * CG37 targeted wedged-Updating recovery predicate: fires when Telegram stays in
     * {@code TG_STATE_UPDATING} with 0 Main-DC RX bytes for {@code >= 8s}, respecting a 10s
     * anti-loop cooldown.
     */
    static boolean shouldTriggerTargetedUpdatingMainDcRst(
            int tgState,
            long updatingContinuousMs,
            boolean hasRecentMainDcRx8s,
            long lastRstAtMs,
            long nowMs) {
        if (tgState != TG_STATE_UPDATING) return false;
        if (hasRecentMainDcRx8s) return false;
        if (updatingContinuousMs < WEDGED_UPDATING_MAIN_DC_SILENT_MS) return false;
        return lastRstAtMs <= 0L || nowMs < lastRstAtMs
                || (nowMs - lastRstAtMs) >= WEDGED_UPDATING_RST_COOLDOWN_MS;
    }

    private static void scheduleFastUpdatingRecheckIfNeeded() {
        if (isNetPulseV2()) return;
        synchronized (periodicTasksLock) {
            if (updatingFastCheckTask != null && !updatingFastCheckTask.isDone() && !updatingFastCheckTask.isCancelled()) {
                return;
            }
            updatingFastCheckTask = scheduler.schedule(() -> {
                synchronized (periodicTasksLock) {
                    updatingFastCheckTask = null;
                }
                try {
                    if (tgnetConnectionState() == TG_STATE_UPDATING) {
                        connectionWatchdogTick();
                    }
                } catch (Throwable ignored) {}
            }, 4L, TimeUnit.SECONDS);
        }
    }

    static int evaluateUpdatingWatchdog(int state, long nowElapsedMs) {
        if (state != TG_STATE_UPDATING) {
            tgUpdatingSinceElapsedMs = 0L;
            tgUpdatingSoftRecovered = false;
            return UPDATING_WATCHDOG_NONE;
        }
        if (tgUpdatingSinceElapsedMs == 0L || nowElapsedMs < tgUpdatingSinceElapsedMs) {
            tgUpdatingSinceElapsedMs = nowElapsedMs;
            tgUpdatingSoftRecovered = false;
            return UPDATING_WATCHDOG_NONE;
        }
        long continuousMs = nowElapsedMs - tgUpdatingSinceElapsedMs;
        if (continuousMs >= UPDATING_HARD_STALL_MS) {
            tgUpdatingSinceElapsedMs = nowElapsedMs;
            tgUpdatingSoftRecovered = false;
            return UPDATING_WATCHDOG_HARD_REFRESH;
        }
        if (continuousMs >= UPDATING_SOFT_RECOVERY_MS && !tgUpdatingSoftRecovered) {
            tgUpdatingSoftRecovered = true;
            return UPDATING_WATCHDOG_SOFT_RECOVER;
        }
        return UPDATING_WATCHDOG_NONE;
    }

    static void resetUpdatingWatchdogForTest() {
        tgUpdatingSinceElapsedMs = 0L;
        tgUpdatingSoftRecovered = false;
    }

    static long getTgUpdatingSinceElapsedMsForTest() {
        return tgUpdatingSinceElapsedMs;
    }

    private static void triggerMessagesControllerDifferenceRecovery() {
        try {
            ensureTgReflection();
            if (tgMcGetInstance == null || tgMcGetDifference == null) return;
            final int account = selectedAccountSlot();
            Runnable diffTask = () -> {
                try {
                    Object mc = tgMcGetInstance.invoke(null, account);
                    if (mc != null) tgMcGetDifference.invoke(mc);
                } catch (Throwable ignored) {}
            };
            if (tgUtilitiesStageQueue != null && tgStageQueuePostRunnable != null) {
                Object sq = tgUtilitiesStageQueue.get(null);
                if (sq != null) {
                    tgStageQueuePostRunnable.invoke(sq, diffTask);
                    return;
                }
            }
            executor.execute(diffTask);
        } catch (Throwable ignored) {}
    }

    private static boolean isWarpActivelyOwningRoute() {
        return ColgramConfig.isWarpEnabled()
                && (ColgramWarpTunnel.isUp() || ColgramRouteControl.WARP_GATE.isPending());
    }

    static final long OWN_WARP_STOP_GRACE_MS = 5_000L;
    private static volatile long ownWarpVpnStoppingUntilMs = 0L;
    private static final Object WARP_STOP_RECONCILE_LOCK = new Object();
    private static java.util.concurrent.ScheduledFuture<?> pendingWarpStopReconcileTask = null;

    public static void markOwnWarpVpnStopping() {
        long until = safeElapsedRealtime() + OWN_WARP_STOP_GRACE_MS;
        ownWarpVpnStoppingUntilMs = until == 0L ? 1L : until;
        lastSystemVpnCheckedAtMs = 0L;
        lastSystemVpnResult = false;
        ColgramDpiBypass.invalidateOverlayVpnCache();
    }

    public static void clearOwnWarpVpnStopping() {
        ownWarpVpnStoppingUntilMs = 0L;
    }

    static boolean isOwnWarpVpnStopping() {
        long until = ownWarpVpnStoppingUntilMs;
        if (until == 0L) return false;
        long now = safeElapsedRealtime();
        if (now <= until) return true;
        ownWarpVpnStoppingUntilMs = 0L;
        return false;
    }

    private static void clearOwnWarpVpnStoppingIfNoVpnActive(ConnectivityManager manager) {
        if (ownWarpVpnStoppingUntilMs == 0L) return;
        try {
            Network active = manager != null ? manager.getActiveNetwork() : null;
            android.net.NetworkCapabilities ac = active != null ? manager.getNetworkCapabilities(active) : null;
            if (ac == null || !ac.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                clearOwnWarpVpnStopping();
                lastSystemVpnCheckedAtMs = 0L;
                lastSystemVpnResult = false;
            }
        } catch (Throwable ignored) {}
    }

    private static void cancelPendingWarpStopReconcile() {
        synchronized (WARP_STOP_RECONCILE_LOCK) {
            if (pendingWarpStopReconcileTask != null) {
                pendingWarpStopReconcileTask.cancel(false);
                pendingWarpStopReconcileTask = null;
            }
        }
    }

    private static void scheduleOwnWarpStopReconcile(final Context context, final long routeEpoch) {
        final Context ctx = context != null ? context.getApplicationContext() : appContext;
        if (ctx == null) return;
        synchronized (WARP_STOP_RECONCILE_LOCK) {
            if (pendingWarpStopReconcileTask != null) {
                pendingWarpStopReconcileTask.cancel(false);
                pendingWarpStopReconcileTask = null;
            }
            pendingWarpStopReconcileTask = scheduler.schedule(() -> {
                synchronized (WARP_STOP_RECONCILE_LOCK) {
                    pendingWarpStopReconcileTask = null;
                }
                if (!ColgramRouteEpoch.isCurrent(routeEpoch)) return;
                reconcileLocalBaseRouteAfterOverlayChange(ctx);
                boolean needSecondReconcile = (localBaseDetachedForOverlay && !ColgramConfig.isWarpEnabled())
                        || (isNetPulseV2() && !ColgramConfig.isWarpEnabled()
                                && (org.colgram.core.net.MasqueH2Engine.isSuspendedForWarpTun()
                                        || org.colgram.core.net.MasqueH2Engine.isSuspendedForExternalVpn()
                                        || !org.colgram.core.net.MasqueH2Engine.isConnected()));
                if (needSecondReconcile) {
                    synchronized (WARP_STOP_RECONCILE_LOCK) {
                        if (pendingWarpStopReconcileTask != null) {
                            pendingWarpStopReconcileTask.cancel(false);
                        }
                        pendingWarpStopReconcileTask = scheduler.schedule(() -> {
                            synchronized (WARP_STOP_RECONCILE_LOCK) {
                                pendingWarpStopReconcileTask = null;
                            }
                            if (!ColgramRouteEpoch.isCurrent(routeEpoch)) return;
                            reconcileLocalBaseRouteAfterOverlayChange(ctx);
                        }, 800L, TimeUnit.MILLISECONDS);
                    }
                }
            }, 400L, TimeUnit.MILLISECONDS);
        }
    }

    private static boolean reconcileLiveExternalVpnState(Context context, boolean forceCacheReset) {
        Context ctx = context != null ? context.getApplicationContext() : appContext;
        Boolean testOvr = testExternalVpnOverride;
        if (testOvr != null) {
            return testOvr;
        }
        if (ctx == null) {
            return NetworkCallbackBridge.lastThirdPartyVpnActive;
        }
        if (forceCacheReset) {
            lastSystemVpnCheckedAtMs = 0L;
            ColgramDpiBypass.invalidateOverlayVpnCache();
        }
        boolean subVpn = ColgramDpiBypass.isSubscriptionVpnActive();
        boolean liveSysVpn = subVpn || hasSystemVpn(ctx);
        boolean ownSystemDpi = !liveSysVpn && isOwnSystemDpiActive(ctx);
        if (!liveSysVpn) {
            boolean wasStaleVpn = NetworkCallbackBridge.clearStaleThirdPartyVpnIfConfirmedOff();
            ColgramDpiBypass.primeOverlayVpnHint(isWarpActiveOrEnabledForOverlay());
            if (isNetPulseV2()) {
                boolean warpCleared = !ColgramConfig.isWarpEnabled()
                        && !ColgramWarpTunnel.isUp()
                        && !ColgramWarpMasqueTunnel.isStartingOrUp()
                        && org.colgram.core.net.MasqueH2Engine.isSuspendedForWarpTun();
                if (wasStaleVpn
                        || warpCleared
                        || org.colgram.core.net.MasqueH2Engine.isSuspendedForExternalVpn()
                        || lastActiveNetworkHandle == -1L
                        || defaultNetworkLost) {
                    ConnectivityManager cm = null;
                    try {
                        Object svc = ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                        if (svc instanceof ConnectivityManager) cm = (ConnectivityManager) svc;
                    } catch (Throwable ignored) {}
                    boolean physOk = refreshActivePhysicalNetworkForV2(cm);
                    if (warpCleared) {
                        org.colgram.core.net.MasqueH2Engine.setSuspendedForWarpTun(false);
                    }
                    if (!ColgramConfig.isWarpEnabled()
                            && (wasStaleVpn || org.colgram.core.net.MasqueH2Engine.isSuspendedForExternalVpn())) {
                        org.colgram.core.net.MasqueH2Engine.setSuspendedForExternalVpn(false);
                    }
                    if (physOk && !ColgramConfig.isWarpEnabled()
                            && (wasStaleVpn || warpCleared || !org.colgram.core.net.MasqueH2Engine.isConnected())) {
                        org.colgram.core.net.MasqueH2Engine.onNetworkChanged(
                                true, ColgramDpiBypass.isCellularNetwork(), true);
                    }
                }
            }
            return false;
        }
        NetworkCallbackBridge.seedThirdPartyVpnState(true);
        ColgramDpiBypass.primeOverlayVpnHint(true);
        if (isNetPulseV2()) {
            org.colgram.core.net.MasqueH2Engine.setSuspendedForExternalVpn(true);
            org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(null, 0L);
        }
        return true;
    }

    static void reconcileLocalBaseRouteAfterOverlayChange(Context context) {
        final Context ctx = context != null ? context.getApplicationContext() : appContext;
        if (ctx == null) return;
        boolean liveExtVpn = reconcileLiveExternalVpnState(ctx, true);
        if (liveExtVpn) {
            if (shouldDetachLocalBaseForOverlay(ctx) && (!localBaseDetachedForOverlay || !isTgnetProxyDetached())) {
                detachLocalBaseRouteForOverlay(ctx, "reconcile-live-external-vpn");
            }
            return;
        }
        if (!localBaseDetachedForOverlay && currentActiveProxy != null && !isTgnetProxyDetached()) return;
        if (shouldDetachLocalBaseForOverlay(ctx)) return;
        Runnable attach = () -> {
            if (shouldDetachLocalBaseForOverlay(ctx)) return;
            if (!localBaseDetachedForOverlay && currentActiveProxy != null && !isTgnetProxyDetached()) return;
            ensureLocalBaseRoute(ctx);
            if (!localBaseDetachedForOverlay && !isTelegramConnected()) {
                executor.execute(() -> {
                    if (!localBaseDetachedForOverlay && !ColgramConfig.isWarpEnabled()) {
                        tgnetSoftResume("overlay-reattach");
                        tgnetCheckConnection();
                    }
                });
            }
        };
        if (mainHandler != null && Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(attach);
        } else {
            attach.run();
        }
    }

    static final long OVERLAY_STALL_THRESHOLD_MS = 15_000L;
    static final long OVERLAY_WARP_FAILOVER_MS = 30_000L;
    static final int OVERLAY_WATCHDOG_NONE = 0;
    static final int OVERLAY_WATCHDOG_NUDGE_EXTERNAL_VPN = 1;
    static final int OVERLAY_WATCHDOG_WARP_VERIFY = 2;
    static final int OVERLAY_WATCHDOG_WARP_FAILOVER = 3;
    private static volatile boolean localBaseDetachedForOverlay = false;
    static volatile Boolean testExternalVpnOverride = null;
    static volatile Boolean testWarpActiveOverride = null;
    static volatile Runnable testOverlayDetachHook = null;
    private static final java.util.concurrent.atomic.AtomicInteger testOverlayDetachCount =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static volatile long overlayStallSinceMs = 0L;
    private static volatile int overlayWarpHealthChecks = 0;
    private static volatile long lastOverlayExternalNudgeAtMs = 0L;

    /**
     * CG40: Pure policy predicate deciding whether {@code tgnet} must detach from the local
     * {@code 127.0.0.1:9876} loopback bypass so MTProto flows natively through an active
     * external third-party VPN or Colgram's own WARP TUN (zero "Подключение прокси").
     */
    static boolean shouldDetachLocalBaseForOverlay(
            boolean warpConnectedOrEnabled,
            boolean externalThirdPartyVpnActive,
            boolean ownSystemDpiActive,
            boolean hasExplicitRemoteProxy) {
        if (hasExplicitRemoteProxy) return false;
        if (ownSystemDpiActive && !warpConnectedOrEnabled) return false;
        return warpConnectedOrEnabled || externalThirdPartyVpnActive;
    }

    private static boolean isWarpActiveOrEnabledForOverlay() {
        Boolean testOvr = testWarpActiveOverride;
        if (testOvr != null) return testOvr;
        // CG47: Only detach local base when WARP TUN is actually connected/up — never flap
        // native_setProxySettings on transient isReconnecting() or WARP_GATE.isPending()!
        return ColgramWarpTunnel.isConnected() || ColgramWarpTunnel.isUp();
    }

    private static boolean isOwnSystemDpiActive(Context ctx) {
        if (ColgramDpiBypass.isSubscriptionVpnActive()) return false;
        return ColgramDpiBypass.activeSystemDpiVpn() != null
                || (ctx != null && (ColgramCallSocksTunnel.isSystemDpiStartingOrRunning(ctx)
                        || "stopping".equals(ColgramCallSocksTunnel.systemDpiStatus(ctx))));
    }

    private static boolean hasThirdPartyVpn(Context ctx) {
        Boolean testOvr = testExternalVpnOverride;
        if (testOvr != null) return testOvr;
        if (ColgramDpiBypass.isSubscriptionVpnActive()) return true;
        if (ctx == null) return false;
        boolean sysVpn = hasSystemVpn(ctx);
        return hasThirdPartyVpnCached(!sysVpn && isOwnSystemDpiActive(ctx), sysVpn);
    }

    private static boolean hasThirdPartyVpnCached(boolean ownSystemDpi, boolean sysVpn) {
        Boolean testOvr = testExternalVpnOverride;
        if (testOvr != null) return testOvr;
        if (ColgramDpiBypass.isSubscriptionVpnActive()) return true;
        if (ownSystemDpi) return false;
        return NetworkCallbackBridge.lastThirdPartyVpnActive || sysVpn;
    }

    static boolean shouldDetachLocalBaseForOverlay(Context ctx) {
        boolean sysVpn = ctx != null && hasSystemVpn(ctx);
        boolean ownSystemDpi = !sysVpn && isOwnSystemDpiActive(ctx);
        if (!ownSystemDpi && ctx != null && testExternalVpnOverride == null
                && !sysVpn && NetworkCallbackBridge.lastThirdPartyVpnActive) {
            lastSystemVpnCheckedAtMs = 0L;
            sysVpn = hasSystemVpn(ctx);
            if (!sysVpn) {
                NetworkCallbackBridge.clearStaleThirdPartyVpnIfConfirmedOff();
                if (isNetPulseV2() && org.colgram.core.net.MasqueH2Engine.isSuspendedForExternalVpn()) {
                    org.colgram.core.net.MasqueH2Engine.setSuspendedForExternalVpn(false);
                }
            }
        }
        boolean externalVpn = !ownSystemDpi && hasThirdPartyVpnCached(ownSystemDpi, sysVpn);
        return shouldDetachLocalBaseForOverlayCached(ownSystemDpi, externalVpn);
    }

    private static boolean shouldDetachLocalBaseForOverlayCached(boolean ownSystemDpi, boolean externalVpn) {
        ProxyItem active = currentActiveProxy;
        boolean hasExplicitRemoteProxy = active != null && !active.isLocalDpi() && active != dcRemapItem;
        boolean warpActiveOrEnabled = isWarpActiveOrEnabledForOverlay();
        return shouldDetachLocalBaseForOverlay(
                warpActiveOrEnabled, externalVpn, ownSystemDpi, hasExplicitRemoteProxy);
    }

    static boolean isLocalBaseDetachedForOverlay() {
        return localBaseDetachedForOverlay;
    }

    static int getTestOverlayDetachCount() {
        return testOverlayDetachCount.get();
    }

    static void resetOverlayDetachStateForTest() {
        localBaseDetachedForOverlay = false;
        testExternalVpnOverride = null;
        testWarpActiveOverride = null;
        testOverlayDetachHook = null;
        testOverlayDetachCount.set(0);
        overlayStallSinceMs = 0L;
        overlayWarpHealthChecks = 0;
        lastOverlayExternalNudgeAtMs = 0L;
        NetworkCallbackBridge.lastThirdPartyVpnActive = false;
        NetworkCallbackBridge.pendingThirdPartyVpnState = false;
        ownWarpVpnStoppingUntilMs = 0L;
        cancelPendingWarpStopReconcile();
    }

    /**
     * Detaches native {@code tgnet} from {@code 127.0.0.1:9876} via
     * {@code ConnectionsManager.setProxySettings(false, null)} ({@code "", 1080}) while an
     * external third-party VPN or Colgram WARP TUN is active, keeping the local bypass listener
     * bound in standby for instant re-attach the moment the VPN disconnects.
     */
    static boolean detachLocalBaseRouteForOverlay(Context context, String reason) {
        ProxyItem active = currentActiveProxy;
        if (active != null && !active.isLocalDpi() && active != dcRemapItem) {
            return false;
        }
        boolean wasAttached = (active != null && (active.isLocalDpi() || active == dcRemapItem))
                || !localBaseDetachedForOverlay
                || !isTgnetProxyDetached();
        if (active != null && (active.isLocalDpi() || active == dcRemapItem)) {
            currentActiveProxy = null;
            lastAppliedLocalDpiPort = -1;
            lastApplyAt = 0L;
        }
        cancelPendingWarpStopReconcile();
        localBaseDetachedForOverlay = true;
        if (!wasAttached) {
            return false;
        }
        boolean detached = false;
        try {
            ensureTgReflection();
            colgramResetProxySignatureCached();
            if (tgCmSetProxySettings != null) {
                tgCmSetProxySettings.invoke(null, false, null);
                detached = true;
            } else if (tgCmNativeSetProxySettings != null) {
                for (int i = 0; i < colgramAccountSlots; i++) {
                    tgCmNativeSetProxySettings.invoke(null, i, "", 1080, "", "", "");
                }
                detached = true;
            }
        } catch (Throwable t) {
            try {
                if (tgCmNativeSetProxySettings != null) {
                    colgramResetProxySignatureCached();
                    for (int i = 0; i < colgramAccountSlots; i++) {
                        tgCmNativeSetProxySettings.invoke(null, i, "", 1080, "", "", "");
                    }
                    detached = true;
                }
            } catch (Throwable ignored) {}
            try { Log.w(TAG, "detachLocalBaseRouteForOverlay fallback (" + reason + "): " + t); } catch (Throwable ignored) {}
        }
        testOverlayDetachCount.incrementAndGet();
        Runnable hook = testOverlayDetachHook;
        if (hook != null) {
            try { hook.run(); } catch (Throwable ignored) {}
        }
        try {
            ColgramDpiBypass.closeAllActiveSessions();
        } catch (Throwable ignored) {}
        try {
            Log.i(TAG, "LOCAL_BASE detached for overlay VPN passthrough (reason=" + reason
                    + ", nativeCleared=" + detached + ")");
        } catch (Throwable ignored) {}
        if (mainHandler != null) {
            mainHandler.post(ColgramProxyManager::notifyProxySettingsChanged);
        }
        return true;
    }

    /**
     * CG40 overlay/WARP health watchdog policy:
     * - Under WARP: if tgnet stays disconnected/connecting >= 15s, trigger WARP live-state verify + nudge;
     *   if still stuck >= 30s after verify, trigger clean WARP bypass failover (never infinite spinner!).
     * - Under external third-party VPN: NEVER kill user's VPN; ensure loopback is detached and nudge
     *   tgnet via checkConnection()/soft-resume when stuck >= 15s.
     */
    static int evaluateOverlayWatchdogAction(boolean warpActive, int tgState,
                                             long stallMs, int healthCheckAttempts) {
        if (tgState < 0 || tgState == TG_STATE_CONNECTED || tgState == TG_STATE_WAITING_FOR_NETWORK) {
            return OVERLAY_WATCHDOG_NONE;
        }
        if (stallMs < OVERLAY_STALL_THRESHOLD_MS) {
            return OVERLAY_WATCHDOG_NONE;
        }
        if (warpActive) {
            if (healthCheckAttempts <= 0) {
                return OVERLAY_WATCHDOG_WARP_VERIFY;
            }
            if (stallMs >= OVERLAY_WARP_FAILOVER_MS) {
                return OVERLAY_WATCHDOG_WARP_FAILOVER;
            }
            return OVERLAY_WATCHDOG_NONE;
        }
        return OVERLAY_WATCHDOG_NUDGE_EXTERNAL_VPN;
    }

    private static void runOverlayHealthWatchdogTick(Context ctx, boolean warpActive,
                                                     int state, long nowElapsed) {
        boolean wantDetach = shouldDetachLocalBaseForOverlay(ctx);
        if (wantDetach && isOverlayDesiredStateDebounced(true, nowElapsed)) {
            ProxyItem cur = currentActiveProxy;
            if ((cur != null && cur.isLocalDpi()) || !localBaseDetachedForOverlay || !isTgnetProxyDetached()) {
                detachLocalBaseRouteForOverlay(ctx, warpActive ? "warp-watchdog-detach" : "ext-vpn-watchdog-detach");
            }
        } else if (!wantDetach) {
            isOverlayDesiredStateDebounced(false, nowElapsed);
        }
        if (state < 0 || state == TG_STATE_CONNECTED || state == TG_STATE_WAITING_FOR_NETWORK) {
            overlayStallSinceMs = 0L;
            overlayWarpHealthChecks = 0;
            return;
        }
        if (overlayStallSinceMs == 0L || nowElapsed < overlayStallSinceMs) {
            overlayStallSinceMs = nowElapsed;
            return;
        }
        long stallMs = nowElapsed - overlayStallSinceMs;
        int action = evaluateOverlayWatchdogAction(warpActive, state, stallMs, overlayWarpHealthChecks);
        if (action == OVERLAY_WATCHDOG_WARP_VERIFY) {
            overlayWarpHealthChecks++;
            Log.w(TAG, "CG40 overlay watchdog: tgnet stuck state=" + state + " for " + stallMs
                    + "ms under WARP; verifying WARP live state + nudging tgnet");
            executor.execute(() -> {
                try { ColgramWarpTunnel.verifyLiveState(ctx); } catch (Throwable ignored) {}
                if (!ColgramWarpTunnel.isUp() && !shouldDetachLocalBaseForOverlay(ctx)) {
                    if (mainHandler != null) mainHandler.post(() -> ensureLocalBaseRoute(ctx));
                }
                tgnetDiscardStaleConnections("warp-overlay-watchdog-verify");
                tgnetSoftResume("warp-overlay-watchdog-verify");
                tgnetCheckConnection();
            });
        } else if (action == OVERLAY_WATCHDOG_WARP_FAILOVER) {
            overlayStallSinceMs = nowElapsed;
            overlayWarpHealthChecks = 0;
            Log.w(TAG, "CG40 overlay watchdog: WARP TUN stalled >=30s with disconnected tgnet; triggering failover");
            executor.execute(() -> {
                try {
                    ColgramWarpTunnel.verifyLiveState(ctx);
                    if (ColgramWarpTunnel.isUp()) {
                        ColgramWarpTunnel.engageBypassFailover(
                                ctx, "Telegram не отвечает через WARP (>30с)", true);
                    } else if (!shouldDetachLocalBaseForOverlay(ctx)) {
                        if (mainHandler != null) mainHandler.post(() -> ensureLocalBaseRoute(ctx));
                    }
                    tgnetSoftResume("warp-overlay-watchdog-failover");
                } catch (Throwable ignored) {}
            });
        } else if (action == OVERLAY_WATCHDOG_NUDGE_EXTERNAL_VPN) {
            if (lastOverlayExternalNudgeAtMs == 0L
                    || nowElapsed < lastOverlayExternalNudgeAtMs
                    || (nowElapsed - lastOverlayExternalNudgeAtMs) >= OVERLAY_STALL_THRESHOLD_MS) {
                lastOverlayExternalNudgeAtMs = nowElapsed;
                Log.i(TAG, "CG40 overlay watchdog: external VPN active & tgnet state=" + state
                        + " for " + stallMs + "ms; ensuring direct passthrough + checkConnection()");
                executor.execute(() -> {
                    tgnetDiscardStaleConnections("ext-vpn-overlay-watchdog-nudge");
                    tgnetSoftResume("ext-vpn-overlay-watchdog-nudge");
                    tgnetCheckConnection();
                });
            }
        }
    }

    private static void connectionWatchdogTick() {
        if (isNetPulseV2()) return;
        if (ColgramDpiBypass.isV2RuntimeFallbackExpired()
                && shouldRestoreV2FromFallback(activeV2FallbackFingerprint, currentV2TopologyFingerprint(), false, safeClockMs())) {
            // Non-sticky runtime fallback cooldown expired: restore NetPulse V2 cleanly.
            restoreV2FromRuntimeFallbackIfNeeded("fallback-cooldown-expired", currentV2TopologyFingerprint(), false);
            return;
        }
        Context ctx = appContext;
        if (ctx == null) return;
        boolean inForeground = ColgramUiBridge.isForegroundOrLaunching();
        boolean screenInteractive = ColgramPowerGuard.isScreenInteractive(ctx);
        boolean warpUp = ColgramConfig.isWarpEnabled() && ColgramWarpTunnel.isUp();
        boolean warpManaged = ColgramConfig.isWarpEnabled() || ColgramWarpTunnel.isUp();
        if (shouldSkipWatchdogTick(false, inForeground, defaultNetworkLost, screenInteractive)) {
            overlayStallSinceMs = 0L;
            return;
        }
        int state = tgnetConnectionState();
        long nowElapsed = SystemClock.elapsedRealtime();
        if (state == TG_STATE_CONNECTED) {
            if (tgConnectedSinceElapsedMs == 0L) tgConnectedSinceElapsedMs = nowElapsed;
        } else {
            tgConnectedSinceElapsedMs = 0L;
        }
        boolean ownSystemDpi = isOwnSystemDpiActive(ctx);
        boolean sysVpn = hasSystemVpn(ctx);
        boolean extVpnNow = hasThirdPartyVpnCached(ownSystemDpi, sysVpn);
        boolean detachOverlayCached = shouldDetachLocalBaseForOverlayCached(ownSystemDpi, extVpnNow);
        if (warpManaged || extVpnNow) {
            runOverlayHealthWatchdogTick(ctx, warpManaged, state, nowElapsed);
            if (shouldSkipWatchdogTick(warpUp || ColgramWarpTunnel.isUp(), inForeground, defaultNetworkLost, screenInteractive)) {
                return;
            }
        } else {
            overlayStallSinceMs = 0L;
            overlayWarpHealthChecks = 0;
            if (localBaseDetachedForOverlay && currentActiveProxy == null
                    && !detachOverlayCached
                    && isOverlayDesiredStateDebounced(false, nowElapsed)) {
                if (mainHandler != null) mainHandler.post(() -> ensureLocalBaseRoute(ctx));
            }
        }
        // Track continuous TG_STATE_UPDATING monotonically so ConnectionTypePush pings never mask
        // a permanently wedged Updating... state forever.
        final int updatingAction = evaluateUpdatingWatchdog(state, nowElapsed);
        updateReconnectCircuitBreaker(state, nowElapsed);
        ProxyItem applied = currentActiveProxy;
        if (applied != null && applied.isLocalDpi()) {
            boolean wantDetachNow = detachOverlayCached;
            if (wantDetachNow && isOverlayDesiredStateDebounced(true, nowElapsed)) {
                detachLocalBaseRouteForOverlay(ctx, "watchdog-local-under-overlay");
                return;
            }
            if (!wantDetachNow) {
                isOverlayDesiredStateDebounced(false, nowElapsed);
            }
            long curTrafficBytes = ColgramDpiBypass.bytesFromTarget();
            boolean activeTrafficFlowing = curTrafficBytes > lastWatchdogTrafficBytes;
            lastWatchdogTrafficBytes = curTrafficBytes;
            long curMainDcBytes = ColgramDpiBypass.mainDcBytesFromTarget();
            boolean activeMainDcFlowing = curMainDcBytes > lastWatchdogMainDcTrafficBytes;
            lastWatchdogMainDcTrafficBytes = curMainDcBytes;
            boolean recentRxTraffic = activeTrafficFlowing || ColgramDpiBypass.hasRecentRxWithin(25_000L);
            boolean recentMainDcRx = activeMainDcFlowing || ColgramDpiBypass.hasRecentMainDcRxWithin(16_000L);
            boolean updatingAlive = recentMainDcRx
                    || (recentRxTraffic && ColgramDpiBypass.hasRecentMainDcRxWithin(45_000L))
                    || ColgramDpiBypass.hasLiveEstablishedMainDcSession();
            if (!ColgramDpiBypass.wasExplicitlyStopped() && !ColgramDpiBypass.isBound()) {
                ColgramDpiBypass.startImmediately();
                mainHandler.post(() -> ensureLocalBaseRoute(ctx));
            }
            if (sysVpn || state < 0
                    || state == TG_STATE_CONNECTED
                    || state == TG_STATE_WAITING_FOR_NETWORK) {
                mainDcStallSinceMs = 0L;
                localBaseSoftResumed = false;
                if (state == TG_STATE_CONNECTED) {
                    lastWedgedUpdatingRstAtMs = 0L;
                    applied.nativeFailures = 0;
                    applied.failedVerdicts = 0;
                    if (!sysVpn) {
                        boolean throttled = ColgramPowerGuard.shouldThrottle(ctx);
                        int tick = ++healthyWatchdogTicks;
                        // CG42: Never blindly skip half-open Main-DC silent-write checks when
                        // TG_STATE_CONNECTED — catches LTE NAT silent-blackholed sendMessage sockets!
                        watchdogReapSilentFlag[0] = false;
                        if (ColgramDpiBypass.reapSilentWriteDeadSessions(watchdogReapSilentFlag) > 0
                                && watchdogReapSilentFlag[0]) {
                            tgnetSoftResume("reaped silent-write main-dc");
                        }
                        if ((tick % (throttled ? 4 : 2)) == 1) {
                            ColgramDpiBypass.checkIdleMainDcKeepaliveIfNeeded();
                            watchdogReapStalledFlag[0] = false;
                            if (ColgramDpiBypass.reapStalledTcpSessions(watchdogReapStalledFlag) > 0
                                    && watchdogReapStalledFlag[0]) {
                                tgnetSoftResume("reaped stalled main-dc");
                            }
                        }
                        if ((tick % (throttled ? 4 : 2)) == 1) {
                            ColgramTelegramWsBridge.maintainForegroundPrewarmIfNeeded(ctx);
                        }
                        if ((tick % (throttled ? 16 : 8)) == 0) {
                            executor.execute(() -> {
                                try {
                                    ColgramDpiBypass.performPeriodicUptimeHygiene();
                                    ColgramTelegramWsBridge.performPeriodicUptimeHygiene();
                                    pruneExpiredDeadRelaysAt(safeClockMs());
                                    if (stockProxyViaLocalBypass.size() > 256) {
                                        stockProxyViaLocalBypass.clear();
                                    }
                                } catch (Throwable ignored) {}
                            });
                        }
                        if ((tick % (throttled ? 8 : 4)) == 0
                                && (ColgramDpiBypass.activeSystemDpiVpn() != null
                                        || ColgramDpiBypass.systemWideSessionCountForTest() > 0)) {
                            ColgramDpiBypass.reapStaleSystemWideSessions();
                        }
                    }
                } else {
                    healthyWatchdogTicks = 0;
                }
                localBaseUnconnectedTicks = 0;
                localBaseUpdatingTicks = 0;
                return;
            }
            healthyWatchdogTicks = 0;
            // CG37: Kill infinite "Обновление..." (<1s recovery after 8s 0-RX Main-DC stall).
            // Runs BEFORE liveForState so 45s LIVE_MAIN_DC_RX_FRESHNESS_MS cannot mask a truly
            // wedged Main-DC socket during TG_STATE_UPDATING! Sends TCP RST (SO_LINGER=0) ONLY to
            // the wedged Main-DC socket(s) + supplies a pre-warmed hot WSS socket + soft-resumes
            // tgnet without resetting healthy sessions or the bound 127.0.0.1:9876 listener.
            if (state == TG_STATE_UPDATING) {
                long updatingContinuousMs = (tgUpdatingSinceElapsedMs > 0L && nowElapsed >= tgUpdatingSinceElapsedMs)
                        ? (nowElapsed - tgUpdatingSinceElapsedMs) : 0L;
                boolean hasRecentMainDcRx8s = activeMainDcFlowing
                        || ColgramDpiBypass.hasRecentMainDcRxWithin(WEDGED_UPDATING_MAIN_DC_SILENT_MS);
                if (shouldTriggerTargetedUpdatingMainDcRst(
                        state, updatingContinuousMs, hasRecentMainDcRx8s, lastWedgedUpdatingRstAtMs, nowElapsed)) {
                    lastWedgedUpdatingRstAtMs = nowElapsed;
                    Log.w(TAG, "CG37 TG_STATE_UPDATING wedged (0 Main-DC RX >="
                            + WEDGED_UPDATING_MAIN_DC_SILENT_MS + "ms); prewarming hot WSS + targeted Main-DC RST");
                    executor.execute(() -> {
                        ColgramDpiBypass.clearTransientCooldowns();
                        ColgramTelegramWsBridge.clearCooldowns();
                        if (!ColgramConfig.isWarpEnabled() && !ColgramDpiBypass.isOverlayVpnActive()) {
                            ColgramTelegramWsBridge.racePrewarmMainDcsBlocking(
                                    ColgramDpiBypass.isCellularNetwork() ? 250L : 180L);
                        }
                        int reapedWedged = ColgramDpiBypass.reapWedgedUpdatingMainDcSessions(
                                WEDGED_UPDATING_MAIN_DC_SILENT_MS);
                        tgnetSoftResume("wedged-updating-main-dc-rst reaped=" + reapedWedged);
                        triggerMessagesControllerDifferenceRecovery();
                    });
                    return;
                }
                if (!hasRecentMainDcRx8s && updatingContinuousMs < WEDGED_UPDATING_MAIN_DC_SILENT_MS) {
                    scheduleFastUpdatingRecheckIfNeeded();
                }
            }
            boolean liveForState = (state == TG_STATE_UPDATING)
                    ? (updatingAlive && updatingAction == UPDATING_WATCHDOG_NONE)
                    : recentRxTraffic;
            if (liveForState) {
                mainDcStallSinceMs = nowElapsed;
                localBaseSoftResumed = false;
                applied.nativeFailures = 0;
                applied.failedVerdicts = 0;
                localBaseUnconnectedTicks = 0;
                localBaseUpdatingTicks = 0;
                return;
            }
            if (state == TG_STATE_UPDATING && updatingAction == UPDATING_WATCHDOG_SOFT_RECOVER) {
                Log.w(TAG, "TG_STATE_UPDATING continuous >=40s (push traffic masked stall); triggering difference recovery + soft-resume");
                ColgramDpiBypass.clearTransientCooldowns();
                triggerMessagesControllerDifferenceRecovery();
                tgnetSoftResume("continuous updating >=40s recovery");
                requestFreshDcAddresses("continuous updating >=40s recovery");
                return;
            }
            if (state == TG_STATE_UPDATING && updatingAction == UPDATING_WATCHDOG_HARD_REFRESH) {
                boolean suppressHard = shouldSuppressWatchdogForceReconnect(
                        ColgramDpiBypass.hasLiveEstablishedMainDcSession(),
                        ColgramDpiBypass.hasRecentRxWithin(20_000L),
                        lastWatchdogForceReconnectElapsedMs,
                        nowElapsed);
                if (suppressHard) {
                    Log.i(TAG, "TG_STATE_UPDATING >=75s: preserving live main-DC/RX (soft recovery instead of reconnect loop)");
                    ColgramDpiBypass.clearTransientCooldowns();
                    triggerMessagesControllerDifferenceRecovery();
                    tgnetSoftResume("continuous updating >=75s live-session guard");
                    return;
                }
                Log.w(TAG, "TG_STATE_UPDATING continuous >=75s; refreshing bypass after local stall and reconnecting");
                localBaseSoftResumed = false;
                mainDcStallSinceMs = nowElapsed;
                lastWatchdogForceReconnectElapsedMs = nowElapsed;
                refreshBypassAfterLocalStall();
                triggerMessagesControllerDifferenceRecovery();
                tgnetForceReconnect("continuous updating >=75s stall");
                requestFreshDcAddresses("continuous updating >=75s stall");
                if (ColgramConfig.isAutoProxyEnabled()) autoConnectIfBlocked();
                return;
            }
            int reaped = ColgramDpiBypass.reapStaleSessions(45_000L, 0L);
            if (mainDcStallSinceMs == 0L) {
                mainDcStallSinceMs = nowElapsed;
            }
            boolean mainDcStallTimedOut = (nowElapsed - mainDcStallSinceMs) >= 25_000L;
            if (reaped > 0) {
                Log.i(TAG, "reaped " + reaped + " half-open local DPI sessions while state=" + state);
            }
            if (state == TG_STATE_UPDATING) {
                localBaseUnconnectedTicks = 0;
                int updatingLimit = ColgramPowerGuard.isThermalThrottled(ctx) ? 4 : 3;
                if (++localBaseUpdatingTicks >= updatingLimit && mainDcStallTimedOut) {
                    localBaseUpdatingTicks = 0;
                    if (!localBaseSoftResumed) {
                        localBaseSoftResumed = true;
                        Log.i(TAG, "TG_STATE_UPDATING quiet >=25s (no main-DC RX); trying soft native_resumeNetwork first");
                        ColgramDpiBypass.clearTransientCooldowns();
                        tgnetSoftResume("local base updating soft-resume");
                        requestFreshDcAddresses("local base updating soft-resume");
                        return;
                    }
                    localBaseSoftResumed = false;
                    mainDcStallSinceMs = nowElapsed;
                    if (shouldSuppressWatchdogForceReconnect(
                            ColgramDpiBypass.hasLiveEstablishedMainDcSession(),
                            ColgramDpiBypass.hasRecentRxWithin(20_000L),
                            lastWatchdogForceReconnectElapsedMs,
                            nowElapsed)) {
                        tgnetSoftResume("local base updating live/cooldown guard");
                    } else {
                        Log.w(TAG, "local base stuck in TG_STATE_UPDATING (zero main-DC RX >=16s); reaping stale sessions and resetting tgnet");
                        lastWatchdogForceReconnectElapsedMs = nowElapsed;
                        refreshBypassAfterLocalStall();
                        tgnetForceReconnect("local base updating stalled");
                    }
                    requestFreshDcAddresses("local base updating stalled");
                    if (ColgramConfig.isAutoProxyEnabled()) autoConnectIfBlocked();
                }
                return;
            }
            localBaseUpdatingTicks = 0;
            int unconnectedLimit = ColgramPowerGuard.isThermalThrottled(ctx) ? 5 : 4;
            if (++localBaseUnconnectedTicks >= unconnectedLimit) {
                localBaseUnconnectedTicks = 0;
                if (!localBaseSoftResumed) {
                    localBaseSoftResumed = true;
                    tgnetSoftResume("local base soft-resume");
                    requestFreshDcAddresses("local base soft-resume");
                    return;
                }
                localBaseSoftResumed = false;
                mainDcStallSinceMs = nowElapsed;
                if (shouldSuppressWatchdogForceReconnect(
                        ColgramDpiBypass.hasLiveEstablishedMainDcSession(),
                        ColgramDpiBypass.hasRecentRxWithin(20_000L),
                        lastWatchdogForceReconnectElapsedMs,
                        nowElapsed)) {
                    tgnetSoftResume("local base live/cooldown guard");
                } else {
                    lastWatchdogForceReconnectElapsedMs = nowElapsed;
                    refreshBypassAfterLocalStall();
                    tgnetForceReconnect("local base stalled");
                }
                requestFreshDcAddresses("local base stalled");
                if (ColgramConfig.isAutoProxyEnabled()) autoConnectIfBlocked();
            }
            return;
        }
        localBaseUpdatingTicks = 0;
        localBaseUnconnectedTicks = 0;
        if (!ColgramConfig.isBuiltinProxyEnabled()) return;
        // The remap deliberately does not write Telegram's proxy prefs (its port dies with the
        // process), so isProxyEnabled() cannot be the only test for "something is carrying
        // connections". Reading it alone meant the watchdog quit on the first tick while the remap
        // was applied: no verdict, no report, no fresh addresses - just a spinner.
        if (!isProxyEnabled(ctx) && !isDcRemapActive() && currentActiveProxy == null) {
            watchdogUnconnectedTicks = 0;
            watchdogRedials = 0;
            int directState = tgnetConnectionState();
            if (directState == TG_STATE_CONNECTED || directState == TG_STATE_UPDATING) {
                directUnconnectedTicks = 0;
                ColgramBypassNotice.clear(ctx);
                return;
            }
            if (!ColgramUiBridge.isAppInForeground() || directState < 0
                    || directState == TG_STATE_WAITING_FOR_NETWORK
                    || ++directUnconnectedTicks < 3) return;
            directUnconnectedTicks = 0;
            // This path previously returned forever: on a fresh install with no proxy,
            // neither fresh DC addresses nor an explanation were ever requested.
            requestFreshDcAddresses("direct connection stalled");
            tgnetCheckConnection();
            if (ColgramConfig.isDcRemapEnabled() && !isUserProxyDisabled()) {
                applyDcRemap(true);
            } else {
                autoConnectIfBlocked();
            }
            return;
        }
        directUnconnectedTicks = 0;
        if (!ColgramUiBridge.isAppInForeground() || state < 0
                || state == TG_STATE_WAITING_FOR_NETWORK) return; // paused/offline: do not strike proxy
        int strikeLimit = (applied == null || applied.autoSelected || applied.isLocalDpi())
                ? 2 : MAX_FAILED_VERDICTS;
        boolean endpointProvenDead = applied != null
                && (applied.nativeFailures >= strikeLimit || applied.failedVerdicts >= strikeLimit);
        boolean connectedState = state == TG_STATE_CONNECTED || state == TG_STATE_UPDATING;
        if (connectedState && !endpointProvenDead) {
            watchdogUnconnectedTicks = 0;
            watchdogRedials = 0;
            dcRemapTicks = 0;
            checksPassButUnconnectedTicks = 0;
            ColgramBypassNotice.clear(ctx);
            return;
        }
        // A node whose checks keep passing while nothing connects is the one case this loop did not
        // handle, and it is the case a pool of free public proxies produces most often. The checks
        // measure the handshake; the connection is a different fact, and a node can be perfectly good
        // at the first and useless at the second. Counting those here is what stops the retry loop
        // from naming the same address five times:
        //
        // 15:33:44  native check ssh.meow0.co.uk:22 -> 145 ms
        // 15:33:44  auto-connecting through ssh.meow0.co.uk:22
        // 15:33:52  auto-connecting through ssh.meow0.co.uk:22
        // 15:33:54  auto-connecting through ssh.meow0.co.uk:22
        if (applied != null && !endpointProvenDead && ++checksPassButUnconnectedTicks >= 3) {
            checksPassButUnconnectedTicks = 0;
            watchdogUnconnectedTicks = 0;
            Log.i(TAG, applied.address + ":" + applied.port
                    + " passes its checks but carries nothing; rotating instead of retrying it");
            onTelegramNotConnected();
            return;
        }
        if (connectedState && endpointProvenDead) {
            // getInstance(0).getConnectionState() is not a per-connection truth: it read
            // "connected" for minutes while the remap it was supposedly using refused every
            // single CONNECT. Trusting it alone meant no verdict, no report and no fallback -
            // an explanation-free spinner. Protocol failures on the applied endpoint outrank it.
            Log.w(TAG, "tgnet says connected but " + applied.address + ":" + applied.port
                    + " failed " + Math.max(applied.nativeFailures, applied.failedVerdicts)
                    + " protocol checks; treating as disconnected");
        }
        if (endpointProvenDead) {
            checksPassButUnconnectedTicks = 0;
        }
        if (isDcRemapActive() && currentActiveProxy == dcRemapItem) {
            // tgnet is the only honest judge of whether the remap carried a real MTProto session:
            // it does the full handshake, so "connected" means an address was found and "still
            // connecting" after a minute means this network has none. Say so, then let the
            // consented fallback run.
            if (++dcRemapTicks >= DC_REMAP_VERDICT_TICKS
                    && dcRemapTicks % DC_REMAP_VERDICT_TICKS == 0) {
                Log.i(TAG, "DC remap verdict: Telegram not connected directly. "
                        + ColgramDcRemap.describe());
                Log.i(TAG, "direct remap exhausted; checking the configured fallback");
                // Worth trying Telegram's own remedy before declaring the network closed: the
                // published addresses rotate precisely because the old ones get blocked, and the
                // native side only asks for them when a real DC connection fails - which never
                // happens while the remap's loopback socket opens happily.
                requestFreshDcAddresses("direct remap exhausted");
                if (ColgramConfig.isAutoProxyEnabled()) autoConnectIfBlocked();
            }
            return;
        }
        if (++watchdogUnconnectedTicks < 5) return;
        watchdogUnconnectedTicks = 0;

        if (ColgramConfig.isWarpEnabled()) {
            tgnetCheckConnection();
            return;
        }
        final ProxyItem active = currentActiveProxy;
        if (active == null) {
            requestFreshDcAddresses("no proxy applied and not connected");
            autoConnectIfBlocked();
            return;
        }
        final int capturedState = state;
        executor.execute(() -> {
            try {
                if (currentActiveProxy != active) return;
                boolean reachable = probeTcp(active.effectiveHost(), active.effectivePort(), 4000) >= 0;
                if (currentActiveProxy != active) return;
                if (!reachable) {
                    // Require two consecutive failures before killing an active user/pool proxy.
                    if (++watchdogRedials < 2) {
                        Log.i(TAG, "applied proxy " + active.address + ":" + active.port
                                + " missed one TCP check while disconnected; retrying before rotation");
                        tgnetCheckConnection();
                        return;
                    }
                    watchdogRedials = 0;
                    Log.i(TAG, "applied proxy " + active.address + ":" + active.port
                            + " stopped answering twice while disconnected; rotating");
                    onVerdict(active, false);
                    return;
                }
                if (watchdogRedials++ < 3) {
                    Log.i(TAG, "applied proxy answers but Telegram is not connected (state "
                            + capturedState + "); asking tgnet to re-dial");
                    tgnetCheckConnection();
                    return;
                }
                Log.i(TAG, "applied proxy " + active.address + ":" + active.port
                        + " answers but carries nothing; rotating to another node");
                watchdogRedials = 0;
                switchToNextProxy(true);
            } catch (Throwable t) {
                Log.w(TAG, "watchdog active-proxy TCP probe failed", t);
            }
        });
    }

    /** Invalidates cached own-vs-third-party VPN classification across lifecycle transitions. */
    public static void invalidateSystemVpnCache() {
        lastSystemVpnCheckedAtMs = 0L;
        lastSystemVpnResult = false;
        ColgramDpiBypass.invalidateOverlayVpnCache();
    }

    static boolean shouldSkipSystemDpiTeardown(boolean active, boolean telegramConnected,
                                               boolean hasActiveDialOrHandshake) {
        return telegramConnected || (active && hasActiveDialOrHandshake);
    }

    /**
     * Atomically flushes pre-TUN / stale sockets and nudges tgnet reconnect when System-DPI
     * attaches or detaches so pre-existing loopback connections never stall on blackholed sockets.
     */
    public static void onSystemDpiTransition(final boolean active) {
        invalidateSystemVpnCache();
        ColgramDpiBypass.invalidateOverlayVpnCache();
        ColgramCallUdpRelay.onNetworkChanged();
        boolean tgConnected = isTelegramConnected();
        if (shouldSkipSystemDpiTeardown(active, tgConnected, ColgramDpiBypass.hasActiveDialOrHandshake())) {
            // org.colgram.messenger is excluded from colgram-system-dpi; keep live or actively
            // dialing sessions intact and only soft-resume if stalled.
            if (!tgConnected) {
                executor.execute(() -> {
                    if (isNetPulseV2()) {
                        try { org.colgram.core.net.MasqueH2Engine.onWakePulse(); } catch (Throwable ignored) {}
                    }
                    if (!isTelegramConnected() && !ColgramDpiBypass.hasRecentRxWithin(5_000L)) {
                        tgnetSoftResume("system-dpi-transition");
                    }
                });
            }
            return;
        }
        if (isNetPulseV2()) {
            try {
                org.colgram.core.net.MasqueH2Engine.onNetworkChanged(
                        !defaultNetworkLost, ColgramDpiBypass.isCellularNetwork(), true);
                if (!tgConnected) {
                    org.colgram.core.net.MasqueH2Engine.onWakePulse();
                }
            } catch (Throwable ignored) {}
        }
        ColgramDpiBypass.closeAllActiveSessions();
        ColgramTelegramWsBridge.drainPrewarmedPool();
        ColgramDohResolver.clearConnectionPool();
        ColgramDpiBypass.resetL3WhitelistCache();
        ColgramDpiBypass.clearTransientCooldowns();
        if (!ColgramDpiBypass.isOverlayVpnActive() && ColgramUiBridge.isForegroundOrLaunching()) {
            ColgramTelegramWsBridge.warmUp();
        }
        executor.execute(() -> {
            tgnetSoftResume("system-dpi-transition");
            try {
                Thread.sleep(600L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
            if (!isTelegramConnected()) {
                lastForceReconnectAtMs = 0L;
                tgnetForceReconnect("system-dpi-transition");
            }
        });
    }

    public static boolean hasExternalSystemVpn(Context context) {
        return hasSystemVpn(context);
    }

    public static boolean canUseLocalBypassForProxy(Context context, String host) {
        if (host == null || host.isEmpty() || isLoopbackHost(host)) return false;
        if (!ColgramDpiBypass.isBound() || hasSystemVpn(context) || ColgramDpiBypass.isOverlayVpnActive()) {
            return false;
        }
        if (isNetPulseV2()) {
            try {
                return org.colgram.core.net.MasqueH2Engine.isConnected();
            } catch (Throwable ignored) {
                return false;
            }
        }
        return true;
    }

    public static boolean canPreferLocalBypassOnly(Context context, String host) {
        return !isNetPulseV2() && canUseLocalBypassForProxy(context, host);
    }

    private static boolean hasSystemVpn(Context context) {
        if (context == null) return false;
        try {
            long nowMs = safeClockMs();
            if (nowMs > 0L && lastSystemVpnCheckedAtMs > 0L && (nowMs - lastSystemVpnCheckedAtMs) < 2_000L) {
                return lastSystemVpnResult;
            }
            // Exclude Colgram's own whole-device local DPI TUN / own live VPN ONLY after
            // inspecting live ConnectivityManager TRANSPORT_VPN + classifyVpnOwnerUid() so a
            // foreign ownerUid is never masked by cached own-VPN shortcuts.
            ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
            if (manager == null) {
                lastSystemVpnResult = false;
                lastSystemVpnCheckedAtMs = nowMs;
                return false;
            }
            boolean sawUnknownOwnerVpn = false;
            boolean sawOwnOwnerVpn = false;
            Network active = manager.getActiveNetwork();
            if (active != null) {
                android.net.NetworkCapabilities capabilities = manager.getNetworkCapabilities(active);
                if (capabilities != null
                        && capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                    int ownerClass = classifyVpnOwnerUid(capabilities);
                    if (ownerClass < 0) {
                        lastSystemVpnResult = true;
                        lastSystemVpnCheckedAtMs = nowMs;
                        return lastSystemVpnResult;
                    }
                    if (ownerClass > 0) {
                        lastSystemVpnResult = false;
                        lastSystemVpnCheckedAtMs = nowMs;
                        return false;
                    }
                    sawUnknownOwnerVpn = true;
                }
            }
            try {
                Network[] all = manager.getAllNetworks();
                if (all != null) {
                    for (Network net : all) {
                        if (net == null || net.equals(active)) continue;
                        android.net.NetworkCapabilities capabilities = manager.getNetworkCapabilities(net);
                        if (capabilities != null
                                && capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                            int ownerClass = classifyVpnOwnerUid(capabilities);
                            if (ownerClass < 0) {
                                lastSystemVpnResult = true;
                                lastSystemVpnCheckedAtMs = nowMs;
                                return lastSystemVpnResult;
                            }
                            if (ownerClass > 0) {
                                sawOwnOwnerVpn = true;
                            } else {
                                sawUnknownOwnerVpn = true;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}
            if (sawOwnOwnerVpn) {
                lastSystemVpnResult = false;
                lastSystemVpnCheckedAtMs = nowMs;
                return false;
            }
            boolean vpned = false;
            if (sawUnknownOwnerVpn) {
                boolean ownLive = hasOwnLiveNonRevokedTun(context);
                vpned = !ownLive;
            }
            lastSystemVpnResult = vpned;
            lastSystemVpnCheckedAtMs = nowMs;
            return vpned;
        } catch (Throwable unavailable) {
            return false;
        }
    }

    private static int selectedAccountSlot() {
        try {
            ensureTgReflection();
            if (tgUcSelectedAccount == null) return 0;
            int account = tgUcSelectedAccount.getInt(null);
            return account >= 0 && account < colgramAccountSlots ? account : 0;
        } catch (ReflectiveOperationException unavailable) {
            return 0;
        }
    }

    static boolean isTelegramApplicationInited() {
        try {
            ensureTgReflection();
            Field f = tgAlApplicationInited;
            if (f == null) return true;
            return f.getBoolean(null);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Non-initializing peek of {@code ConnectionsManager.Instance[slot]}. Never acquires
     * {@code synchronized (ConnectionsManager.class)} or constructs {@code ConnectionsManager}
     * from a background thread before {@code ApplicationLoader.postInitApplication()} has run.
     */
    static Object peekConnectionsManagerInstance(int slot) {
        try {
            ensureTgReflection();
            Field arrField = tgCmInstanceArray;
            if (arrField != null) {
                Object arrObj = arrField.get(null);
                if (arrObj instanceof Object[]) {
                    Object[] arr = (Object[]) arrObj;
                    return (slot >= 0 && slot < arr.length) ? arr[slot] : null;
                }
                return null;
            }
            if (!isTelegramApplicationInited() || tgCmGetInstance == null) {
                return null;
            }
            return tgCmGetInstance.invoke(null, slot);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Telegram's own connection state for the selected account, or -1 when unavailable/uninited. */
    private static int tgnetConnectionState() {
        try {
            ensureTgReflection();
            if (tgCmGetConnectionState == null) return -1;
            Object inst = peekConnectionsManagerInstance(selectedAccountSlot());
            if (inst == null) return -1;
            Object state = tgCmGetConnectionState.invoke(inst);
            return state instanceof Integer ? (Integer) state : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    /** Carrier availability and the selected Telegram account's connection are distinct facts. */
    public static boolean isTelegramConnected() {
        int state = tgnetConnectionState();
        return state == TG_STATE_CONNECTED || state == TG_STATE_UPDATING;
    }

    /** True when ANY activated Telegram account slot (0..colgramAccountSlots-1) is CONNECTED or UPDATING. */
    static boolean isAnyAccountTelegramConnected() {
        try {
            ensureTgReflection();
            if (tgCmGetConnectionState == null) return false;
            int selected = selectedAccountSlot();
            Method ucGet = tgUcGetInstance;
            Method isAct = tgUcIsActivated;
            for (int a = 0; a < colgramAccountSlots; a++) {
                boolean active = (a == selected);
                if (!active && ucGet != null && isAct != null) {
                    try {
                        Object ucInst = ucGet.invoke(null, a);
                        Object res = isAct.invoke(ucInst);
                        active = (res instanceof Boolean) && (Boolean) res;
                    } catch (Throwable ignored) {}
                }
                if (!active) continue;
                Object inst = peekConnectionsManagerInstance(a);
                if (inst == null) continue;
                Object stateObj = tgCmGetConnectionState.invoke(inst);
                if (stateObj instanceof Integer) {
                    int st = (Integer) stateObj;
                    if (st == TG_STATE_CONNECTED || st == TG_STATE_UPDATING) {
                        return true;
                    }
                }
            }
            return false;
        } catch (Throwable ignored) {
            return isTelegramConnected();
        }
    }

    /** Public entry for the settings screen: re-read the network policy right now. */
    public static void recheckConnectionNow() {
        invalidateNetworkProbeState("manual recheck");
    }

    private static volatile long lastForceReconnectAtMs = 0L;
    private static final long FORCE_RECONNECT_COOLDOWN_MS = 4_500L;
    private static final long FORCE_RECONNECT_MAX_BACKOFF_MS = 30_000L;
    private static final long CIRCUIT_BREAKER_RESET_MS = 20_000L;
    private static volatile int forceReconnectFailureStreak = 0;
    private static volatile long continuousConnectedSinceMs = 0L;
    private static volatile long continuousConnectedBaselineBytes = 0L;
    private static final Object forceReconnectLock = new Object();
    private static volatile String pendingForceReconnectReason = null;
    private static java.util.concurrent.ScheduledFuture<?> pendingForceReconnectTask = null;
    private static volatile long lastAutoExitSwitchAtMs = 0L;
    private static volatile ProxyItem lastAutoExitProxy = null;
    private static volatile boolean lastAutoExitReachedConnected = false;
    private static final long AUTO_EXIT_IP_SWITCH_COOLDOWN_MS = 60_000L;

    private static long currentForceReconnectBackoffMs() {
        int shift = Math.min(3, Math.max(0, forceReconnectFailureStreak));
        return Math.min(FORCE_RECONNECT_MAX_BACKOFF_MS, FORCE_RECONNECT_COOLDOWN_MS << shift);
    }

    private static void updateReconnectCircuitBreaker(int state, long nowElapsed) {
        if (state == TG_STATE_CONNECTED) {
            if (currentActiveProxy != null && currentActiveProxy == lastAutoExitProxy) {
                lastAutoExitReachedConnected = true;
            }
            if (continuousConnectedSinceMs == 0L) {
                continuousConnectedSinceMs = nowElapsed;
                continuousConnectedBaselineBytes = ColgramDpiBypass.bytesFromTarget();
            } else if ((nowElapsed - continuousConnectedSinceMs) >= CIRCUIT_BREAKER_RESET_MS
                    && (ColgramDpiBypass.bytesFromTarget() > continuousConnectedBaselineBytes
                            || ColgramDpiBypass.hasRecentRxWithin(CIRCUIT_BREAKER_RESET_MS))) {
                forceReconnectFailureStreak = 0;
            }
        } else if (state != TG_STATE_UPDATING) {
            continuousConnectedSinceMs = 0L;
            continuousConnectedBaselineBytes = 0L;
        }
    }

    private static final int[] TGNET_DISCARD_DC_IDS = { Integer.MAX_VALUE, 1, 2, 3, 4, 5 };
    private static final int[] TGNET_DISCARD_CONN_TYPES = { 1, 64, 8, 2, 4 };

    /**
     * Closes in-flight pre-TUN/pre-VPN {@code SYN_SENT} or wedged sockets inside native {@code tgnet}
     * via {@code ConnectionsManager.native_discardConnection} without toggling
     * {@code native_setNetworkAvailable(false)} (zero "Ожидание сети" flash).
     */
    static void tgnetDiscardStaleConnections(String reason) {
        try {
            ensureTgReflection();
            Method discard = tgCmNativeDiscardConnection;
            if (discard == null) return;
            int selected = selectedAccountSlot();
            Method ucGet = tgUcGetInstance;
            Method isAct = tgUcIsActivated;
            int accounts = 0;
            for (int a = 0; a < colgramAccountSlots; a++) {
                boolean active = (a == selected);
                if (!active && ucGet != null && isAct != null) {
                    try {
                        Object ucInst = ucGet.invoke(null, a);
                        Object res = isAct.invoke(ucInst);
                        active = (res instanceof Boolean) && (Boolean) res;
                    } catch (Throwable ignored) {}
                }
                if (!active) continue;
                if (peekConnectionsManagerInstance(a) == null) continue;
                accounts++;
                for (int dcId : TGNET_DISCARD_DC_IDS) {
                    for (int connType : TGNET_DISCARD_CONN_TYPES) {
                        try {
                            discard.invoke(null, a, dcId, connType);
                        } catch (Throwable ignored) {}
                    }
                }
            }
            if (accounts > 0) {
                try {
                    Log.i(TAG, "TGNET_DISCARD_CONNECTIONS accounts=" + accounts + " reason=" + reason);
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            try { Log.d(TAG, "tgnetDiscardStaleConnections skipped (" + reason + "): " + t); } catch (Throwable ignored) {}
        }
    }

    /** Gently nudges tgnet with native_resumeNetwork(a, false) + checkConnection() without dropping sockets. */
    static void tgnetSoftResume(String reason) {
        testSoftResumeCount.incrementAndGet();
        try {
            ensureTgReflection();
            if (tgCmCheckConnection == null) return;
            int selected = selectedAccountSlot();
            Method nativeResume = tgCmNativeResumeNetwork;
            Method resumeNet = tgCmResumeNetworkMaybe;
            Method checkConn = tgCmCheckConnection;
            Method ucGet = tgUcGetInstance;
            Method isAct = tgUcIsActivated;
            for (int a = 0; a < colgramAccountSlots; a++) {
                boolean active = (a == selected);
                if (!active && ucGet != null && isAct != null) {
                    try {
                        Object ucInst = ucGet.invoke(null, a);
                        Object res = isAct.invoke(ucInst);
                        active = (res instanceof Boolean) && (Boolean) res;
                    } catch (Throwable ignored) {}
                }
                if (!active) continue;
                Object inst = peekConnectionsManagerInstance(a);
                if (inst == null) continue;
                if (nativeResume != null) {
                    try { nativeResume.invoke(null, a, false); } catch (Throwable ignored) {}
                } else if (resumeNet != null) {
                    try { resumeNet.invoke(inst); } catch (Throwable ignored) {}
                }
                checkConn.invoke(inst);
            }
            try { Log.i(TAG, "TGNET_SOFT_RESUME reason=" + reason); } catch (Throwable ignored) {}
        } catch (Throwable t) {
            try { Log.d(TAG, "tgnetSoftResume fallback (" + reason + "): " + t); } catch (Throwable ignored) {}
            tgnetCheckConnection();
        }
    }

    /** Ask tgnet to re-evaluate the network and rebuild its connections. */
    private static void tgnetCheckConnection() {
        try {
            ensureTgReflection();
            if (tgCmCheckConnection == null) return;
            Object inst = peekConnectionsManagerInstance(selectedAccountSlot());
            if (inst == null) return;
            tgCmCheckConnection.invoke(inst);
        } catch (Throwable t) {
            Log.w(TAG, "could not ask tgnet to re-dial: " + t);
        }
    }

    /** Returns {online (0/1), tgNetType (0=mobile, 1=wifi, 2=roaming), slow (0/1)} from ConnectivityManager. */
    @SuppressWarnings("deprecation")
    private static int[] queryOnlineNetworkState(Context ctx) {
        if (ctx == null) return new int[]{1, 0, 0};
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return new int[]{1, 0, 0};
            boolean online = false;
            boolean resolvedViaCaps = false;
            int netType = 0;
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                Network active = cm.getActiveNetwork();
                android.net.NetworkCapabilities caps = active != null ? cm.getNetworkCapabilities(active) : null;
                if (caps == null || caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                    android.net.NetworkCapabilities physical = findPhysicalNetworkCapabilities(cm);
                    if (physical != null) caps = physical;
                }
                if (caps != null && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    resolvedViaCaps = true;
                    online = true;
                    if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                            || caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)) {
                        netType = 1;
                    }
                }
            }
            android.net.NetworkInfo info = null;
            try { info = cm.getActiveNetworkInfo(); } catch (Throwable ignored) {}
            if (!online && info != null && (info.isConnectedOrConnecting() || info.isAvailable())) {
                online = true;
            }
            if (info != null) {
                if (!resolvedViaCaps && (info.getType() == ConnectivityManager.TYPE_WIFI
                        || info.getType() == ConnectivityManager.TYPE_ETHERNET)) {
                    netType = 1;
                } else if (netType == 0 && info.isRoaming()) {
                    netType = 2;
                }
            }
            boolean slow = false;
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                try {
                    Network active = cm.getActiveNetwork();
                    android.net.NetworkCapabilities caps = active != null ? cm.getNetworkCapabilities(active) : null;
                    if (caps == null || caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                        android.net.NetworkCapabilities physical = findPhysicalNetworkCapabilities(cm);
                        if (physical != null) caps = physical;
                    }
                    if (caps != null) {
                        int downKbps = caps.getLinkDownstreamBandwidthKbps();
                        if (downKbps > 0 && downKbps < 1_500) {
                            slow = true;
                        }
                    }
                } catch (Throwable ignored) {}
            }
            if (!slow) {
                try {
                    if (org.colgram.core.net.MasqueH2Engine.getObservedPingRttMs() > 500L
                            || ColgramTelegramWsBridge.getEffectiveLiveRttMs() > 600L) {
                        slow = true;
                    }
                } catch (Throwable ignored) {}
            }
            return new int[]{online ? 1 : 0, netType, slow ? 1 : 0};
        } catch (Throwable ignored) {
            return new int[]{1, 0, 0};
        }
    }

    /**
     * Forces native tgnet across all activated accounts to drop wedged loopback/proxy sockets
     * even when Android's networkType did not change across Wi-Fi <-> 4G/LTE handoffs or Doze sleep.
     */
    static boolean isHardNetworkChangeReason(String reason) {
        return "network available".equals(reason)
                || "cellular transport changed".equals(reason)
                || "manual recheck".equals(reason)
                || "system-dpi-transition".equals(reason)
                || (reason != null && reason.startsWith("overlay transport changed"));
    }

    /**
     * CG38 RC1: Only toggle {@code native_setNetworkAvailable(..., false, ...)} when the OS is truly
     * offline ({@code defaultNetworkLost == true} or ConnectivityManager reports no online network).
     * Toggling it while online pins native {@code tgnet} in {@code ConnectionStateWaitingForNetwork}
     * ("Ожидание сети") for the entire duration of the next dial attempt (~5s loop).
     */
    static boolean shouldToggleNetworkUnavailableOnReconnect(boolean osNetworkOffline, boolean connectivityOnline) {
        return osNetworkOffline || !connectivityOnline;
    }

    private static volatile Boolean testOnlineOverride = null;
    private static final java.util.concurrent.atomic.AtomicInteger testSetNetworkUnavailableCount =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.atomic.AtomicInteger testResetLocalSessionsCount =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.atomic.AtomicInteger testSoftResumeCount =
            new java.util.concurrent.atomic.AtomicInteger(0);

    static void resetReconnectCountersForTest(Boolean onlineOverride) {
        testOnlineOverride = onlineOverride;
        testSetNetworkUnavailableCount.set(0);
        testResetLocalSessionsCount.set(0);
        testSoftResumeCount.set(0);
        lastForceReconnectAtMs = 0L;
        forceReconnectFailureStreak = 0;
    }

    static int getTestSetNetworkUnavailableCount() {
        return testSetNetworkUnavailableCount.get();
    }

    static int getTestResetLocalSessionsCount() {
        return testResetLocalSessionsCount.get();
    }

    static int getTestSoftResumeCount() {
        return testSoftResumeCount.get();
    }

    static void invokeForceReconnectForTest(String reason) {
        tgnetForceReconnect(reason);
    }

    private static void resetWedgedLocalSessionsForReconnect(String reason) {
        testResetLocalSessionsCount.incrementAndGet();
        try {
            boolean hardReset = "manual recheck".equals(reason)
                    || "offline-to-online".equals(reason)
                    || (reason != null && reason.startsWith("overlay transport changed"));
            if (hardReset) {
                ColgramDpiBypass.closeAllActiveSessions();
            } else if (reason != null && reason.contains("updating")) {
                int reaped = ColgramDpiBypass.reapWedgedUpdatingMainDcSessions(WEDGED_UPDATING_MAIN_DC_SILENT_MS);
                if (reaped <= 0) {
                    ColgramDpiBypass.reapStaleSessions(WEDGED_UPDATING_MAIN_DC_SILENT_MS, 0L);
                }
            } else {
                boolean[] reapedMain = new boolean[1];
                int reaped = ColgramDpiBypass.reapStalledTcpSessions(reapedMain)
                        + ColgramDpiBypass.reapSilentWriteDeadSessions(reapedMain)
                        + ColgramDpiBypass.reapWedgedUpdatingMainDcSessions(WEDGED_UPDATING_MAIN_DC_SILENT_MS);
                if (reaped <= 0) {
                    ColgramDpiBypass.reapStaleSessions(WEDGED_UPDATING_MAIN_DC_SILENT_MS, 0L);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void tgnetForceReconnect(String reason) {
        long now = safeClockMs();
        boolean hardNetworkChange = isHardNetworkChangeReason(reason);
        updateReconnectCircuitBreaker(tgnetConnectionState(), now);
        if (!hardNetworkChange
                && (ColgramDpiBypass.hasLiveEstablishedMainDcSession()
                        || (isTelegramConnected() && ColgramDpiBypass.hasRecentRxWithin(25_000L)))) {
            tgnetSoftResume(reason + " (connected+rx)");
            return;
        }
        synchronized (forceReconnectLock) {
            long requiredCooldownMs = hardNetworkChange ? 250L : currentForceReconnectBackoffMs();
            long elapsed = (lastForceReconnectAtMs > 0L && now >= lastForceReconnectAtMs)
                    ? (now - lastForceReconnectAtMs) : Long.MAX_VALUE;
            if (elapsed < requiredCooldownMs) {
                if (hardNetworkChange) {
                    pendingForceReconnectReason = reason != null ? reason : "cooldown retry";
                    if (pendingForceReconnectTask == null
                            || pendingForceReconnectTask.isDone()
                            || pendingForceReconnectTask.isCancelled()) {
                        long delayMs = Math.max(150L, Math.min(650L, requiredCooldownMs - elapsed + 50L));
                        pendingForceReconnectTask = scheduler.schedule(() -> {
                            String pending;
                            synchronized (forceReconnectLock) {
                                pendingForceReconnectTask = null;
                                pending = pendingForceReconnectReason;
                                pendingForceReconnectReason = null;
                            }
                            if (pending != null) {
                                executor.execute(() -> tgnetForceReconnect(pending));
                            }
                        }, delayMs, TimeUnit.MILLISECONDS);
                    }
                } else {
                    try {
                        Log.i(TAG, "TGNET_FORCE_RECONNECT suppressed by circuit breaker backoffMs="
                                + requiredCooldownMs + " elapsedMs=" + elapsed + " reason=" + reason);
                    } catch (Throwable ignored) {}
                    tgnetSoftResume(reason + " (backoff)");
                }
                return;
            }
            lastForceReconnectAtMs = now;
            pendingForceReconnectReason = null;
            if (!hardNetworkChange) {
                forceReconnectFailureStreak = Math.min(3, forceReconnectFailureStreak + 1);
            }
        }
        int[] netState = queryOnlineNetworkState(appContext);
        boolean online = testOnlineOverride != null ? testOnlineOverride : (netState[0] != 0);
        boolean toggleOffline = shouldToggleNetworkUnavailableOnReconnect(defaultNetworkLost, online);
        // CG38 RC1: While OS connectivity is online, NEVER toggle native_setNetworkAvailable(false)
        // (which flashes "Ожидание сети" for ~5s on every retry). Instead RST wedged local sessions
        // via SO_LINGER=0 so tgnet redials cleanly in ConnectionStateConnectingViaProxy + soft-resume.
        if (!toggleOffline) {
            resetWedgedLocalSessionsForReconnect(reason);
            tgnetSoftResume(reason + " (rst-redial)");
            try {
                Log.i(TAG, "TGNET_FORCE_RECONNECT online_rst_redial=true streak="
                        + forceReconnectFailureStreak + " reason=" + reason);
            } catch (Throwable ignored) {}
            return;
        }
        testSetNetworkUnavailableCount.incrementAndGet();
        tgnetSoftResume(reason + " (offline-toggle)");
        try {
            ensureTgReflection();
            if (tgCmSetNetAvail == null || tgCmCheckConnection == null) {
                throw new ClassNotFoundException("ConnectionsManager unavailable");
            }
            java.lang.reflect.Method setNetAvail = tgCmSetNetAvail;
            java.lang.reflect.Method checkConn = tgCmCheckConnection;
            java.lang.reflect.Method resumeNet = tgCmResumeNetworkMaybe;
            java.lang.reflect.Method ucGet = tgUcGetInstance;
            java.lang.reflect.Method isAct = tgUcIsActivated;
            int selected = selectedAccountSlot();
            int netType = netState[1];
            boolean isSlow = netState[2] != 0;
            int nudged = 0;
            for (int a = 0; a < colgramAccountSlots; a++) {
                boolean active = (a == selected);
                if (!active && ucGet != null && isAct != null) {
                    try {
                        Object ucInst = ucGet.invoke(null, a);
                        Object res = isAct.invoke(ucInst);
                        active = (res instanceof Boolean) && (Boolean) res;
                    } catch (Throwable ignored) {}
                }
                if (!active) continue;
                Object inst = peekConnectionsManagerInstance(a);
                if (inst == null) continue;
                try {
                    setNetAvail.invoke(null, a, false, 1, false);
                    if (online) {
                        setNetAvail.invoke(null, a, true, netType, isSlow);
                    } else if (hardNetworkChange && !defaultNetworkLost) {
                        int fallbackType = ColgramDpiBypass.isCellularNetwork() ? 0 : 1;
                        setNetAvail.invoke(null, a, true, fallbackType, false);
                    }
                } finally {
                    checkConn.invoke(inst);
                    if (resumeNet != null) {
                        try { resumeNet.invoke(inst); } catch (Throwable ignored) {}
                    }
                }
                nudged++;
            }
            try {
                Log.i(TAG, "TGNET_FORCE_RECONNECT accounts=" + nudged + " online=" + online
                        + " streak=" + forceReconnectFailureStreak + " reason=" + reason);
            } catch (Throwable ignored) {}
        } catch (Throwable t) {
            try { Log.w(TAG, "tgnetForceReconnect fallback (" + reason + "): " + t); } catch (Throwable ignored) {}
            tgnetCheckConnection();
        }
    }

    private static long lastFreshAddressesAt = -FRESH_ADDRESSES_INTERVAL_MS;

    /** Recreate app-owned MTProto sockets on a new overlay instead of retaining direct retries. */
    public static void onOverlayTransportChanged(Context context, long routeEpoch) {
        Runnable action = () -> {
            if (!ColgramRouteEpoch.isCurrent(routeEpoch)) return;
            lastSystemVpnCheckedAtMs = 0L;
            lastSystemVpnResult = false;
            ColgramDpiBypass.invalidateOverlayVpnCache();
            boolean warpActive = isWarpActiveOrEnabledForOverlay();
            if (isOwnWarpVpnStopping() && !warpActive) {
                if (!ColgramConfig.isWarpEnabled() && "выключен · активен WARP".equals(proxySelectionStatus)) {
                    proxySelectionStatus = "";
                }
                if (isNetPulseV2() && !ColgramConfig.isWarpEnabled()
                        && !ColgramWarpMasqueTunnel.isStartingOrUp()) {
                    try { org.colgram.core.net.MasqueH2Engine.setSuspendedForWarpTun(false); } catch (Throwable ignored) {}
                    ensureV2OverlayWatchdogRunning();
                }
                ColgramDpiBypass.primeOverlayVpnHint(hasThirdPartyVpn(context));
                scheduleOwnWarpStopReconcile(context, routeEpoch);
                return;
            }
            if (isNetPulseV2()) {
                ensureV2OverlayWatchdogRunning();
                boolean extVpnActive = hasThirdPartyVpn(context);
                ColgramDpiBypass.primeOverlayVpnHint(warpActive || extVpnActive);
                if (!ColgramConfig.isWarpEnabled() && "выключен · активен WARP".equals(proxySelectionStatus)) {
                    proxySelectionStatus = "";
                }
                final boolean detachedForOverlay = shouldDetachLocalBaseForOverlay(context);
                if (detachedForOverlay) {
                    if (extVpnActive && !warpActive) {
                        org.colgram.core.net.MasqueH2Engine.setSuspendedForExternalVpn(true);
                    }
                    org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(null, 0L);
                    detachLocalBaseRouteForOverlay(context, "overlay-transport-changed");
                } else {
                    org.colgram.core.net.MasqueH2Engine.setSuspendedForExternalVpn(false);
                    if (!ColgramWarpMasqueTunnel.isStartingOrUp() && !ColgramWarpTunnel.isUp()) {
                        org.colgram.core.net.MasqueH2Engine.setSuspendedForWarpTun(false);
                    }
                    ensureLocalBaseRoute(context);
                }
                executor.execute(() -> {
                    if (!ColgramRouteEpoch.isCurrent(routeEpoch)) return;
                    if (!detachedForOverlay) {
                        try {
                            if (context != null && android.os.Build.VERSION.SDK_INT >= 23) {
                                Object svc = context.getSystemService(Context.CONNECTIVITY_SERVICE);
                                if (svc instanceof ConnectivityManager) {
                                    ConnectivityManager cm = (ConnectivityManager) svc;
                                    if (!refreshActivePhysicalNetworkForV2(cm)) {
                                        updateTransportCapabilities(cm, null);
                                        Network phys = findPhysicalNetworkForV2(cm);
                                        if (phys != null) {
                                            org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(
                                                    phys, networkHandleOf(phys));
                                        }
                                    }
                                }
                            }
                        } catch (Throwable ignored) {}
                        org.colgram.core.net.MasqueH2Engine.onNetworkChanged(
                                !defaultNetworkLost, ColgramDpiBypass.isCellularNetwork(), true);
                    }
                    tgnetDiscardStaleConnections(detachedForOverlay
                            ? "v2-overlay-up" : "v2-overlay-off");
                    tgnetSoftResume("v2 overlay transport changed");
                    if (detachedForOverlay) {
                        tgnetCheckConnection();
                    }
                });
                return;
            }
            boolean extVpnActive = hasThirdPartyVpn(context);
            ColgramDpiBypass.primeOverlayVpnHint(warpActive || extVpnActive);
            invalidateNetworkProbeState("overlay transport changed");
            ColgramDpiBypass.resetRawFailureState();
            if (!ColgramConfig.isWarpEnabled() && "выключен · активен WARP".equals(proxySelectionStatus)) {
                proxySelectionStatus = "";
            }
            final boolean detachedForOverlay = shouldDetachLocalBaseForOverlay(context);
            if (detachedForOverlay) {
                detachLocalBaseRouteForOverlay(context, "overlay-transport-changed");
            } else {
                ensureLocalBaseRoute(context);
            }
            final int account = selectedAccountSlot();
            executor.execute(() -> {
                if (!ColgramRouteEpoch.isCurrent(routeEpoch)) return;
                ColgramDpiBypass.closeAllActiveSessions();
                testResetLocalSessionsCount.incrementAndGet();
                int[] netState = queryOnlineNetworkState(context);
                boolean online = testOnlineOverride != null ? testOnlineOverride : (netState[0] != 0);
                boolean toggleOffline = shouldToggleNetworkUnavailableOnReconnect(defaultNetworkLost, online);
                if (!toggleOffline) {
                    tgnetSoftResume("overlay transport changed");
                    if (detachedForOverlay) {
                        tgnetCheckConnection();
                    }
                    Log.i(TAG, "OVERLAY_RECONNECT account=" + account
                            + " local_base=" + (!detachedForOverlay) + " online_rst_redial=true");
                    return;
                }
                testSetNetworkUnavailableCount.incrementAndGet();
                try {
                    ensureTgReflection();
                    Object instance = peekConnectionsManagerInstance(account);
                    if (instance == null || tgCmSetNetAvail == null || tgCmCheckConnection == null) return;
                    int restoreNetType = netState[1] >= 0 ? netState[1]
                            : (ColgramDpiBypass.isCellularNetwork() ? 0 : 1);
                    boolean restoreSlow = netState[2] != 0;
                    try {
                        tgCmSetNetAvail.invoke(null, account, false, 1, false);
                        tgCmSetNetAvail.invoke(null, account, true, restoreNetType, restoreSlow);
                    } finally {
                        // Always restore the captured account, even if the user changed routes meanwhile.
                        tgCmCheckConnection.invoke(instance);
                    }
                    Log.i(TAG, "OVERLAY_RECONNECT account=" + account + " local_base=" + (!detachedForOverlay)
                            + " native_network_reset=true");
                } catch (Throwable error) {
                    Log.w(TAG, "overlay reconnect failed", error);
                }
            });
        };
        if (mainHandler != null) mainHandler.post(action);
        else action.run();
    }

    /**
     * Ask Telegram for its current server addresses, through Telegram's own mechanism.
     *
     * ConnectionsManager.onRequestNewServerIpAndPort is the callback native tgnet uses when it has
     * run out of addresses to dial: it fetches the signed DnsConfig published as TXT records on
     * apv3.stel.com (Google first, Mozilla as the alternate) and applies the fresh IP:port:secret
     * triples. That is the only censorship bypass Telegram itself ships, it needs no third-party
     * relay, and it is the one thing that can replace a hardcoded 2018 DC list that a block has
     * already learned. Measured on this link: dns.google answers in 276 ms, so the source is
     * reachable - the callback simply was not firing often enough to matter.
     *
     * Rate limited: each call kicks off a network fetch and a reconnect, and doing that every
     * watchdog tick is a storm, not a retry.
     */
    private static synchronized void requestFreshDcAddresses(String reason) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastFreshAddressesAt < FRESH_ADDRESSES_INTERVAL_MS) return;
        lastFreshAddressesAt = now;
        try {
            ensureTgReflection();
            if (tgCmRequestNewIp == null) return;
            // The upstream Google task owns fallback to the Mozilla task. Dispatching both
            // callbacks simultaneously only races Telegram's single currentTask slot.
            tgCmRequestNewIp.invoke(null, 0, selectedAccountSlot());
            Log.i(TAG, "asked Telegram for its current server addresses (" + reason + ")");
        } catch (Throwable t) {
            Log.w(TAG, "could not ask Telegram for fresh addresses: " + t);
        }
    }

    private static void initVerifiedPool() {
        // Seed the local path first, then restore recently working public candidates. The
        // previous initializer erased the alive-node cache on every process start and never
        // called loadRemembered(), so the app lost its working pool before a new feed fetch
        // could finish (or when those feeds were unreachable without a VPN).
        ProxyItem localDpi = new ProxyItem("127.0.0.1", ColgramDpiBypass.activePort(), "", 0);
        if (!containsProxy(localDpi)) {
            verifiedPool.add(localDpi);
        }
        loadRemembered();
    }

    /**
     * Ask Telegram's own native checker which of our candidates actually work.
     *
     * {@code ConnectionsManager.checkProxy(ProxySettings, RequestTimeDelegate)} performs a real
     * MTProto handshake through the proxy (and, for a WEB proxy, runs it through
     * WebProxyTransport first), so it distinguishes an MTProxy from an unrelated daemon that
     * merely has the port open. A plain TCP connect cannot - and Colgram's pool is made of
     * exactly the kind of host where that matters. Upstream uses this same call in
     * ProxyRotationController and ProxyListActivity; reusing it means Colgram's numbers are the
     * ones the stock UI shows too.
     *
     * Checks run one at a time on the main thread because that is how upstream calls them and
     * because the native side serialises them anyway.
     */
    /**
     * Per-check deadline.
     *
     * <p>Twelve seconds, and this used to say twelve while the value was four. The comment was
     * written when four was measured and has not been read since, and four is too short for what
     * {@code checkProxy} actually does: it is a full MTProto handshake to a Telegram DC through the
     * proxy, which on a mobile path means a TCP connect to a third-party SOCKS host, its own upstream,
     * a salt exchange, and an unencrypted request answered by a server on the far side. Four seconds
     * lands in the middle of that on any path with more than one hop, so the deadline fires and
     * {@code onVerdict(item, false)} records a dead node that never had the chance to answer:
     *
     * <p>    native check solar.velvetoak.work:443 -> dead (2)
     * <p>    native check 107.174.30.92:1080     -> dead (2)
     *
     * while the same nodes accept a TCP connection from the device in well under a second - checked
     * directly with nc, every one of them returning RC=0. The verdict was measuring the deadline and
     * not the proxy.
     *
     * <p>The cost is real and is why this is not simply large: the sweep holds a slot per check, so a
     * twelve-second deadline on a pool of dead entries is a sweep that never finishes. That is handled
     * by {@link #NATIVE_TCP_DEAD_SKIP} and by the ordering in {@link #nextProberTarget()}, which only
     * spend the full budget on nodes that already answered TCP - not by shortening the budget for the
     * nodes that did.
     */
    private static final long NATIVE_CHECK_TIMEOUT_MS = 12000L;

    /**
     * How long the parallel sweep may run before the continuous prober joins it.
     *
     * <p>Eight nodes at two slots and four seconds each is about sixteen seconds to drain a short
     * window, and the pool is walked at roughly one per two seconds meanwhile. Fifteen seconds is
     * measured rather than guessed: it is where the fast loop stops producing verdicts on the pools
     * this app actually collects.
     */
    private static final long FAST_SWEEP_DRAIN_MS = 8000L;
    private static final long RECHECK_INTERVAL_MS = 180000L;
    /** Gap between two probes: brisk without rate-limiting endpoints. */
    private static final long PROBE_GAP_MS = 1200L;
    /** Idle wait when every entry in the pool is still fresh. */
    private static final long PROBE_IDLE_MS = 15000L;
    /** Failed verdicts after which a node leaves the pool until the next harvest brings it back. */
    private static final int MAX_FAILED_VERDICTS = 3;

    private static final AtomicBoolean proberRunning = new AtomicBoolean(false);
    private static int proberCursor = 0;

    /**
     * Continuous single-flight protocol probe.
     *
     * A capped sweep cannot cover a pool this size: with a few hundred candidates and eight
     * checks per pass, most entries never get a verdict at all, which is exactly why the settings
     * screen kept showing "10 proxies" worth of information. The prober instead keeps one
     * handshake in flight at a steady pace, so a few hundred entries are re-verified every few
     * minutes and a node that died is noticed without a burst of connections.
     */
    public static void startProber() {
        if (isNetPulseV2()) return;
        if (appContext == null || !proberRunning.compareAndSet(false, true)) return;
        mainHandler.post(proberTick);
    }

    /** Manual "check now": a parallel TCP sweep + full source & catalog refresh. */
    public static void checkPoolNow() {
        markProxyScreenActive();
        lastHealthyCatalogCheckAtMs = 0L;
        lastCatalogCycleFinishedAtMs = 0L;
        lastCatalogCycleCooldownMs = 0L;
        autoCatalogEmptyStreak = 0;
        lastSourceFetchAttemptAt = 0L;
        consecutiveEmptySourceFetches = 0;
        manualCatalogScanRequested = true;
        synchronized (verifiedPool) {
            for (ProxyItem item : verifiedPool) {
                if (item != null && !isFreshProtocolVerified(item)) {
                    item.catalogTcpAt = 0L;
                    item.catalogProtocolAt = 0L;
                }
            }
        }
        if (appContext != null) {
            executor.execute(() -> fetchAndVerifyAllSources(true));
        }
        scheduleBackgroundProxyCheck(0L);
    }

    /** Called when user opens the proxy screen: ensures catalog fills up if fewer than 10 live proxies exist. */
    public static void ensureCatalogPopulated() {
        if (isNetPulseV2()) {
            // Single-protocol V2 rule: opening the proxy list must NEVER kick off background
            // public-proxy scraping, sweeps, or :colgram_proxy_probe unless user explicitly asks.
            hydrateStockProxyListNow();
            return;
        }
        markProxyScreenActive();
        hydrateStockProxyListNow();
        if (appContext == null || !ColgramConfig.isBuiltinProxyEnabled() || isProxySelectionPending()) return;
        if (getSelectableProxies().size() >= 10) return;
        lastHealthyCatalogCheckAtMs = 0L;
        lastCatalogCycleFinishedAtMs = 0L;
        lastCatalogCycleCooldownMs = 0L;
        autoCatalogEmptyStreak = 0;
        manualCatalogScanRequested = true;
        long now = SystemClock.elapsedRealtime();
        boolean feedsFresh = lastSourceFetchAt > 0L && (now - lastSourceFetchAt) < 10L * 60_000L;
        if (verifiedPool.isEmpty() || !feedsFresh) {
            executor.execute(() -> fetchAndVerifyAllSources(true));
        }
        startProber();
        if (backgroundProxySelection == null) {
            scheduleBackgroundProxyCheck(0L);
        }
    }

    /** Kept for the settings row; a manual tap always means "walk the list again". */
    public static void checkPoolNow(boolean force) {
        if (isNetPulseV2() && !force) return;
        checkPoolNow();
    }

    static final int MAX_CELLULAR_SWEEP_CANDIDATES = 32;
    static final int SWEEP_BYPASS_PERMITS_V2 = 2;
    static final long SWEEP_BYPASS_WAIT_V2_MS = 3_000L;
    private static final java.util.concurrent.atomic.AtomicLong directProbeFailedEpoch =
            new java.util.concurrent.atomic.AtomicLong(-1L);

    private static boolean hasDirectProbeFailedThisEpoch() {
        return directProbeFailedEpoch.get() == networkProbeEpoch.get();
    }

    private static void markDirectProbeFailedThisEpoch() {
        directProbeFailedEpoch.set(networkProbeEpoch.get());
    }
    private static final java.util.concurrent.Semaphore SWEEP_BYPASS_SLOTS =
            new java.util.concurrent.Semaphore(2);
    private static final java.util.concurrent.Semaphore SWEEP_BYPASS_SLOTS_V2 =
            new java.util.concurrent.Semaphore(SWEEP_BYPASS_PERMITS_V2);

    static int maxSweepCandidates(boolean cellular, boolean manualScan) {
        return cellular ? MAX_CELLULAR_SWEEP_CANDIDATES : Integer.MAX_VALUE;
    }

    /**
     * Parallel reachability sweep: every pool entry gets a plain TCP connect on its own thread
     * (1.2 s budget), and every entry the blocklist hides gets one attempt through a relay.
     * 24 threads over a 200-entry pool finishes in single-digit seconds, which is what the pool
     * screen needs to show honest numbers instead of a ten-minute crawl.
     *
     * TCP-alive is not protocol-alive: the prober still hands the survivors to Telegram's native
     * checkProxy afterwards, and only a native verdict sets {@code isAvailable}.
     */
    public static void sweepFast(final Runnable onDone) {
        if (appContext == null) return;
        if (ColgramConfig.isMaxAnonymityEnabled()
                && (!manualCatalogScanRequested || !ColgramNetworkPolicy.isSystemTunnelActive())) {
            if (onDone != null && mainHandler != null) mainHandler.post(onDone);
            return;
        }
        if (isNetPulseV2() && !manualCatalogScanRequested) {
            if (onDone != null && mainHandler != null) mainHandler.post(onDone);
            return;
        }
        if (backgroundProxySelection != null || isProxySelectionPending()
                || (!manualCatalogScanRequested && isBackgroundCellularCatalogSuppressed())) {
            if (onDone != null) mainHandler.post(onDone);
            return;
        }
        if (!sweeping.compareAndSet(false, true)) {
            // The remote harvest can finish while the cached-candidate sweep is running.
            // The new entries still need a TCP verdict, not a five-minute wait.
            sweepAgain.set(true);
            return;
        }
        final List<ProxyItem> snapshot = new ArrayList<>(verifiedPool);
        final List<ColgramProxyChain.Relay> relaySnapshot = new ArrayList<>(relayPool);
        final boolean manualSweep = manualCatalogScanRequested;
        final int candidateCap = maxSweepCandidates(ColgramDpiBypass.isCellularNetwork(), manualSweep);

        // Each pass re-checks what this pass has not seen. The flag used to be set once for the life
        // of the process, so a node that failed during the harvest was never asked again -- which is
        // how a pool that had a working member in it still reported none.
        for (ProxyItem item : snapshot) {
            item.fastProbeAttempted = false;
        }
        if (snapshot.isEmpty()) {
            sweeping.set(false);
            if (onDone != null) mainHandler.post(onDone);
            return;
        }
        final List<ProxyItem> eligible = new ArrayList<>(Math.min(snapshot.size(), candidateCap));
        for (final ProxyItem item : snapshot) {
            if (item.type == 2 || item.isLocalDpi()
                    || (isBackgroundCatalogCandidate(item) && item != currentActiveProxy
                        && ((!catalogDiscoveryNeeded() && !ColgramConfig.isAutoProxyEnabled())
                            || isFreshProtocolVerified(item)))) {
                continue;
            }
            eligible.add(item);
            if (eligible.size() >= candidateCap) break;
        }
        if (eligible.isEmpty()) {
            finishSweep(onDone);
            return;
        }
        final java.util.concurrent.atomic.AtomicInteger remaining =
                new java.util.concurrent.atomic.AtomicInteger(eligible.size());
        final java.util.concurrent.atomic.AtomicInteger doneCount =
                new java.util.concurrent.atomic.AtomicInteger(0);
        for (final ProxyItem item : eligible) {
            sweeper.execute(() -> {
                try {
                    if (backgroundProxySelection != null || isProxySelectionPending()
                            || (!manualCatalogScanRequested && isBackgroundCellularCatalogSuppressed())) return;
                    if ("127.0.0.1".equals(item.address)) {
                        int rtt = testProxy(item.address, item.port, SELECTION_TCP_TIMEOUT_MS);
                        item.tcpMs = rtt >= 0 ? rtt : -2;
                        item.tcpCheckedAt = SystemClock.elapsedRealtime();
                        int finished = doneCount.incrementAndGet();
                        if (finished % 10 == 0) postSweepProgress();
                        return;
                    }
                    boolean canTryBypass = manualSweep && manualCatalogScanRequested
                            && backgroundProxySelection == null && !isProxySelectionPending()
                            && allowLocalBypassInCurrentCatalogScan()
                            && canUseLocalBypassForProxy(appContext, item.address);
                    boolean skipDirect = canTryBypass && (isNetPulseV2() || hasDirectProbeFailedThisEpoch());
                    int rtt = skipDirect ? -1 : testProxy(item.address, item.port, Math.min(1_000, SELECTION_TCP_TIMEOUT_MS));
                    if (!skipDirect && rtt < 0 && canTryBypass) {
                        markDirectProbeFailedThisEpoch();
                    }
                    if (backgroundProxySelection != null || isProxySelectionPending()) return;
                    if (rtt >= 0) {
                        item.reachability = ProxyItem.Reachability.DIRECT;
                        item.tcpMs = rtt;
                        item.chainRelay = null;
                        // A live mimic front IS this node's route; the sweep must not wipe it.
                        if (!item.mimicActive) item.chainPort = 0;
                    } else {
                        // Never run testProxyViaLocalBypass during passive background sweeps or when
                        // catalog/selection probes are active; cap manual bypass probes to 2 slots so
                        // sweepFast can never starve CATALOG_BYPASS_SLOTS or falsely mark items DEAD.
                        boolean tryBypassProbe = canTryBypass;
                        if (tryBypassProbe) {
                            final boolean v2Pool = isNetPulseV2();
                            final java.util.concurrent.Semaphore slots =
                                    v2Pool ? SWEEP_BYPASS_SLOTS_V2 : SWEEP_BYPASS_SLOTS;
                            boolean acquired;
                            try {
                                acquired = slots.tryAcquire(SWEEP_BYPASS_WAIT_V2_MS, TimeUnit.MILLISECONDS);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                return;
                            }
                            if (!acquired) {
                                // Bypass slots busy — skip without clobbering candidate state as DEAD.
                                return;
                            }
                            int bypassRtt;
                            try {
                                bypassRtt = testProxyViaLocalBypass(item.address, item.port, 2_500);
                            } finally {
                                slots.release();
                            }
                            if (backgroundProxySelection != null || isProxySelectionPending()) return;
                            if (bypassRtt >= 0) {
                                item.reachability = ProxyItem.Reachability.VIA_LOCAL_BYPASS;
                                item.tcpMs = bypassRtt;
                                item.chainRelay = null;
                                if (!item.mimicActive) item.chainPort = 0;
                                item.tcpCheckedAt = SystemClock.elapsedRealtime();
                                int finished = doneCount.incrementAndGet();
                                if (finished % 10 == 0) postSweepProgress();
                                return;
                            }
                        } else if (!manualSweep && canUseLocalBypassForProxy(appContext, item.address)) {
                            // Passive background sweep skipped bypass probe to avoid traffic/slot burn;
                            // do NOT clobber candidate as DEAD when bypass could still reach it.
                            return;
                        }
                        item.tcpMs = -2;
                        // A previous native success does not make a route that now fails TCP
                        // usable. Clear any old loopback chain before trying a fresh relay; if
                        // none can be opened, keep this candidate out of selection and native
                        // probing until the next reachability sweep. A mimic front dials the
                        // node directly, so it is dead the moment TCP dies with it.
                        item.chainRelay = null;
                        item.chainPort = 0;
                        item.mimicActive = false;
                        ColgramProxyChain.Relay relay = pickRelay(relaySnapshot, item);
                        if (relay != null) {
                            int chainPort = ColgramProxyChain.open(item.address, item.port, relay);
                            if (chainPort > 0) {
                                item.chainRelay = relay;
                                item.chainPort = chainPort;
                                item.tcpMs = relay.rttMs;
                            } else {
                                item.chainRelay = null;
                                item.chainPort = 0;
                            }
                        }
                        if (item.chainRelay == null) {
                            item.reachability = ProxyItem.Reachability.DEAD;
                            item.isAvailable = false;
                            item.nativeVerified = false;
                            item.pingMs = -2;
                        }
                    }
                    item.tcpCheckedAt = SystemClock.elapsedRealtime();
                    int finished = doneCount.incrementAndGet();
                    if (finished % 10 == 0) postSweepProgress();
                } catch (Throwable ignored) {
                } finally {
                    if (remaining.decrementAndGet() == 0) finishSweep(onDone);
                }
            });
        }
    }

    private static void finishSweep(final Runnable onDone) {
        sweeping.set(false);
        postSweepProgress();
        // Publish real, TCP-reachable endpoints now; native verification still gates any auto-use.
        publishPoolToStock();
        // A listening TCP port is not proof of an MTProto proxy. Check survivors through
        // tgnet in parallel; only a successful native verdict may become the live route.
        startFastNativeChecks();
        // The continuous prober starts once the fast sweep has drained, not alongside it.
        //
        // Both were started here together, which put two loops on the same four tgnet check slots: the
        // fast loop's two requests and the prober's one, with the prober's 4 s deadline plus a 3 s gap
        // behind whatever the sweep still had queued. The visible result was the slower of the two
        // governing the pool:
        //
        //   17:15:15  197.221.240.240:80 -> dead
        //   17:15:23  45.74.31.50:5494    -> dead      7 s apart
        //   17:15:30  8.213.128.6:808    -> dead
        //
        // which is the interval of the sequential prober alone. The prober's job is the steady
        // re-check after a pass, and starting it early only took slots from the pass that had not
        // happened yet.
        if (ColgramUiBridge.isAppInForeground() && (isProxyScreenVisible() || ColgramConfig.isAutoProxyEnabled())) {
            mainHandler.postDelayed(ColgramProxyManager::startProber, FAST_SWEEP_DRAIN_MS);
        }
        autoConnectIfBlocked();
        if (sweepAgain.getAndSet(false) && !isNetworkOffline()
                && ColgramUiBridge.isAppInForeground() && isProxyScreenVisible()) {
            sweepFast(null);
        }
        if (onDone != null) mainHandler.post(onDone);
    }

    // tgnet owns only four proxy-check connections (PROXY_CONNECTIONS_COUNT), and the other two are
    // deliberately left free for the continuous prober and Telegram's own proxy screen. This is the
    // real ceiling on parallelism here, and it is worth stating because the obvious "just raise it"
    // makes things worse: overfilling tgnet's queue starts the timeout before a queued check has even
    // reached the network, which paints live candidates "dead" and leaves the UI spinning on stale
    // verdicts.
    //
    // Two in flight with a four second deadline is the shape that measures well. The pool is walked at
    // roughly one node per two seconds instead of one per seven, and nothing is starved:
    //
    // 16:06:35  91.84.109.244:443       -> dead
    // 16:06:42  box.lavazemi5.co.uk:443  -> dead
    // 16:06:49  72.56.102.104:443       -> dead
    //
    /**
     * How many protocol checks may be queued at once.
     *
     * <p>Two was chosen because tgnet's own checker is serial: the second request waits behind the
     * first, so a sweep costs the sum of the timeouts rather than the maximum. Measured over a pool of
     * thirty with two:
     *
     * <pre>
     * native check 2.namenewok.info:2096    -> dead    14:25:04
     * native check f5fe36.proxyhub.co:443   -> dead    14:25:10
     * native check 154.86.119.143:443      -> 106ms   14:25:13
     * native check 176.57.69.182:53627    -> dead    14:25:22
     * </pre>
     *
     * Six to eight seconds between verdicts, and a node that answers in a hundred milliseconds is not
     * reached until the eighth dead one has taken its turn. That is the "proxies load for ages and
     * none of them work" report exactly: the working one was in the pool the whole time, behind the
     * queue.
     *
     * <p>Widened rather than replaced -- the checker is still serial underneath, so raising this
     * queues more requests at once instead of leaving the machine idle on one timeout.
     */
    private static final int FAST_NATIVE_PARALLEL = 4;
    private static final AtomicBoolean fastNativeRunning = new AtomicBoolean(false);
    private static int fastNativeInFlight;

    private static void startFastNativeChecks() {
        if (isNetPulseV2() && !manualCatalogScanRequested) return;
        if (fastNativeRunning.compareAndSet(false, true)) {
            mainHandler.post(fastNativeTick);
        }
    }

    private static final Runnable fastNativeTick = new Runnable() {
        @Override
        public void run() {
            if (appContext == null || isProxySelectionPending()
                    || (isNetPulseV2() && !manualCatalogScanRequested)
                    || (isTelegramConnected()
                    && !catalogDiscoveryNeeded()
                    && (currentActiveProxy == null || currentActiveProxy.nativeFailures < 2))) {
                fastNativeRunning.set(false);
                return;
            }
            int launched = 0;
            for (ProxyItem item : new ArrayList<>(verifiedPool)) {
                if (fastNativeInFlight >= FAST_NATIVE_PARALLEL) break;
                boolean skipRecentlyAppliedActive = item == currentActiveProxy && (isFreshProtocolVerified(item)
                        || SystemClock.elapsedRealtime() - lastApplyAt < ACTIVE_RECHECK_MS);
                if (item.type == 2 || item.isLocalDpi() || item.tcpMs < 0
                        || skipRecentlyAppliedActive
                        || (item != currentActiveProxy && isBackgroundCatalogCandidate(item))
                        || item.fastProbeAttempted || item.nativeProbeInFlight.get()) continue;
                item.fastProbeAttempted = true;
                final AtomicBoolean done = new AtomicBoolean(false);
                fastNativeInFlight++;
                boolean started = checkOne(item, alive -> {
                    if (!done.compareAndSet(false, true)) return;
                    fastNativeInFlight--;
                    onVerdict(item, alive);
                    mainHandler.post(this);
                });
                if (started) {
                    launched++;
                } else {
                    item.fastProbeAttempted = false;
                    fastNativeInFlight--;
                }
            }
            if (launched > 0) Log.i(TAG, "fast native proxy checks started: " + launched);
            if (fastNativeInFlight > 0) {
                // A harvested pool is around two hundred entries and the checker is serial
                // underneath, so this tick rate set the pace of the whole list:
                //
                //   2 in flight, one verdict every 3 s  ->  ~5 minutes for a full pass
                //
                // which is the reported "every proxy says unavailable and then, minutes later,
                // many of them turn available". Nothing was wrong with the nodes: they had simply
                // not been asked yet, and the screen was reporting the absence of an answer as if
                // it were the answer. More in flight and a shorter tick puts a verdict on every
                // node inside a couple of minutes, which is the window a person will sit through.
                mainHandler.postDelayed(this, 800L);
            } else {
                fastNativeRunning.set(false);
            }
        }
    };

    /** How often the node that is currently carrying traffic earns a fresh verdict. */
    private static final long ACTIVE_RECHECK_MS = 20000L;

    /** Production Telegram endpoints, used only to answer "is Telegram reachable at all". */
    private static final String[][] TELEGRAM_DC_ENDPOINTS = {
            {"149.154.175.50", "443"},
            {"149.154.167.50", "443"},
            {"91.108.56.100", "443"},
            {"185.76.151.1", "443"},
    };

    /**
     * What kind of interference this network actually applies, measured rather than assumed.
     *
     * The two cases need opposite fixes: an IP-level drop cannot be beaten by desync at all -
     * only a relay carries it - while an SNI/DPI filter is exactly what the local listener
     * defeats. Telling them apart is the difference between a bypass that works and a button the
     * user presses while nothing can help him.
     */
    public static String describeBlockType() {
        if (isNetPulseV2()) {
            if (ColgramWarpTunnel.isUp()) {
                return "Активен встроенный WARP";
            }
            if (org.colgram.core.net.MasqueH2Engine.isConnected() || isTelegramConnected()) {
                return "WARP MASQUE H2 — обходчик без прокси работает";
            }
            return "Подключение к WARP MASQUE H2";
        }
        if (telegramDirectlyReachable()) {
            return "Telegram доступен напрямую — блокировки нет";
        }
        if (ColgramDpiBypass.isBound()
                && ((ColgramDpiBypass.bytesFromTarget() > 0 && isTelegramConnected())
                        || ColgramTelegramWsBridge.hasWorkedOnCurrentNetwork()
                        || (currentActiveProxy != null && currentActiveProxy.isLocalDpi() && isTelegramConnected()))) {
            return "SNI/DPI-фильтр — обходчик без прокси работает";
        }
        if (ColgramDpiBypass.isStrictL3WhitelistDetected()) {
            return "Оператор включил белый список IP (L3) — локальный обход не пройдёт, нужен RU-релей или прокси";
        }
        if (localBypassUsable()) {
            synchronized (verifiedPool) {
                for (ProxyItem p : verifiedPool) {
                    if (p.isLocalDpi() && p.nativeVerified) {
                        return "SNI/DPI-фильтр — обходчик без прокси работает";
                    }
                }
            }
            return "Серверы Telegram не отвечают напрямую";
        }
        return "Серверы Telegram не отвечают напрямую";
    }

    private static volatile boolean blockedReported;

    /**
     * Say once, in the interface, why the header reads "Соединение..." forever.
     *
     * Measured here: every client DC address is dropped (70 addresses over IPv4 and the IPv6 set,
     * one live host and it is the API, not a DC), so no amount of local desync or retrying can
     * carry the connection - a proxy or a relay has to be chosen. Without a word about that the
     * only signal is a spinner, and the reasonable conclusion is that the app is broken rather
     * than that the network is.
     */
    private static void reportBlockedOnce(Context ctx) {
        if (blockedReported) return;
        blockedReported = true;
        Log.i(TAG, "direct route status: " + describeBlockType());
        ColgramBypassNotice.clear(ctx);
    }

    private static final long DIRECT_ROUTE_CACHE_MS = 20000L;
    private static final Object DIRECT_ROUTE_PROBE_LOCK = new Object();
    private static final AtomicBoolean directRouteRefreshInFlight = new AtomicBoolean(false);
    private static volatile long directRouteCheckedAt;
    private static volatile boolean directRouteReachable;
    private static final long LOCAL_ROUTE_RETRY_MS = 15000L;
    private static volatile long localRouteUnavailableUntil;

    private static boolean isOnMainThread() {
        try {
            Looper main = Looper.getMainLooper();
            return main != null && Looper.myLooper() == main;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void triggerDirectRouteProbeAsync() {
        if (!directRouteRefreshInFlight.compareAndSet(false, true)) {
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    probeDirectRouteBlocking();
                } finally {
                    directRouteRefreshInFlight.set(false);
                }
            });
        } catch (Throwable ignored) {
            directRouteRefreshInFlight.set(false);
        }
    }

    private static boolean probeDirectRouteBlocking() {
        synchronized (DIRECT_ROUTE_PROBE_LOCK) {
            long now = safeClockMs();
            long checkedAt = directRouteCheckedAt;
            if (checkedAt > 0L && now >= checkedAt && (now - checkedAt) < DIRECT_ROUTE_CACHE_MS) {
                return directRouteReachable;
            }
            for (String[] endpoint : TELEGRAM_DC_ENDPOINTS) {
                try {
                    if (testProxy(endpoint[0], Integer.parseInt(endpoint[1]), 1200) >= 0) {
                        directRouteReachable = true;
                        directRouteCheckedAt = safeClockMs();
                        return true;
                    }
                } catch (Throwable ignored) {
                }
            }
            directRouteReachable = false;
            directRouteCheckedAt = safeClockMs();
            return false;
        }
    }

    private static boolean telegramDirectlyReachable() {
        if (isNetPulseV2()) return false;
        long now = safeClockMs();
        long checkedAt = directRouteCheckedAt;
        if (checkedAt > 0L && now >= checkedAt && (now - checkedAt) < DIRECT_ROUTE_CACHE_MS) {
            return directRouteReachable;
        }
        if (isOnMainThread()) {
            triggerDirectRouteProbeAsync();
            return directRouteReachable;
        }
        return probeDirectRouteBlocking();
    }

    /**
     * The bypass actually bypassing: when every Telegram endpoint is unreachable and no proxy is
     * applied, connect through the best node the protocol check confirmed. Without this the pool
     * could hold a working proxy while the app sat on "Соединение..." forever - which is exactly
     * what "the bypass finds proxies but never connects to them" meant. It only ever fires when
     * the direct route is dead, so on an open network nothing changes.
     */
    private static void autoConnectIfBlocked() {
        if (isNetPulseV2()) return;
        Context ctx = appContext;
        if (ctx == null || !ColgramConfig.isBuiltinProxyEnabled() || ColgramConfig.isWarpEnabled()) return;
        ProxyItem active = currentActiveProxy;
        boolean carriesProxy = active != null && active != dcRemapItem && !active.isLocalDpi();
        if (isProxyEnabled(ctx) && carriesProxy) return;
        if (isProxyEnabled(ctx) && active == null) {
            Log.w(TAG, "proxy_enabled is set but no proxy is active; recovering from stale preference");
        }
        if (active != null && active.autoSelected && !shouldFallbackFromLocalDpi(active)) return;
        if (!telegramDirectlyReachable()) {
            reportBlockedOnce(ctx);
        }
        // He switches the proxy off by hand; a background task that switches it back on is not a
        // bypass, it is an override. Opt-in only.
        if (!ColgramConfig.isAutoProxyEnabled()) return;
        // The direct remap is the same request taken further: "connect without sitting on a
        // proxy". Auto-connecting a public node behind it would undo that, so the remap gets its
        // own window first and only escalates if Telegram still is not connected.
        if (isDcRemapActive() && !dcRemapGaveUp()) return;
        connectThroughBestNode();
    }

    /**
     * Apply the best node without consulting the auto-proxy switch.
     *
     * The remap uses this when it has *proven* the direct route dead. That is not overriding him
     * on a guess - but it must not write his switch either, or a single exhaustion would turn
     * "обход без прокси" back into "сидеть на прокси" permanently.
     */
    /**
     * CG37 strict local-first direct bypass preference: when our local on-device direct bypass
     * (127.0.0.1:9876 -> .220 TLS 1.3 spoofed-SNI WSS + local DPI split) is usable and proven
     * working, NEVER silently replace it with a slow third-party catalog proxy/MTProxy unless the
     * user explicitly picked a custom remote proxy.
     */
    static boolean shouldPreferLocalDirectOverRemoteCatalog(
            boolean localDpiUsable,
            boolean localDirectProvenWorking,
            boolean userExplicitlySelectedRemote) {
        return localDpiUsable && localDirectProvenWorking && !userExplicitlySelectedRemote;
    }

    private static void connectThroughBestNode() {
        if (isNetPulseV2()) return;
        final long routeEpoch = ColgramRouteEpoch.snapshot();
        if (!ColgramConfig.isAutoProxyEnabled() || isUserProxyDisabled()) return;
        if (ColgramConfig.isWarpEnabled()) {
            Log.i(TAG, "WARP was selected while candidates were being checked; skipping proxy auto-connect");
            return;
        }
        // The local desync listener wins when it has actually completed a handshake: no third
        // party sees anything, and it is the only path that works with no proxy at all, which is
        // what the "анонимный обход без прокси" switch promises.
        ProxyItem chosen = null;
        if (localBypassUsable()) {
                for (ProxyItem p : new ArrayList<>(verifiedPool)) {
                if (p.isLocalDpi() && p.nativeVerified) {
                    chosen = p;
                    break;
                }
            }
        }
        // A verified remote node beats the local front when there is one.
        //
        // The local front won unconditionally whenever it was bound, and "bound" is not the same as
        // "works": isBound() only says a socket is listening. On a network that filters egress the
        // desync strategies it tries all fail, and a measured run shows the app preferring it anyway:
        //
        // 15:33:44  Applying proxy: ssh.meow0.co.uk:22 (type=1)   <- verified, 145 ms
        // 15:33:47  Applying proxy: 127.0.0.1:9876 (type=0)      <- local front, replaced it
        // 15:33:50  native check ssh.meow0.co.uk:22 -> 196 ms     <- still working, still not used
        // 15:33:52  Telegram unreachable directly; auto-connecting through ssh.meow0.co.uk:22
        //
        // and the same node is named again three seconds later without ever having been rotated away.
        // The local front keeps priority only while nothing better exists.
        ProxyItem activeRoute = currentActiveProxy;
        boolean activeLocalFailedHard = activeRoute == null
                || !activeRoute.isLocalDpi()
                || ((activeRoute.nativeFailures >= 3 || ColgramDpiBypass.isStrictL3WhitelistDetected())
                    && !ColgramDpiBypass.hasRecentRxWithin(15_000L));
        boolean localDirectProven = chosen != null && chosen.isLocalDpi()
                && (shouldPreferLocalDirectOverRemoteCatalog(
                        localBypassUsable(),
                        ColgramDpiBypass.hasWorkingStrategy()
                                || ColgramTelegramWsBridge.hasWorkedOnCurrentNetwork()
                                || ColgramDpiBypass.hasLiveEstablishedMainDcSession(),
                        false)
                    || !activeLocalFailedHard);
        if (chosen == null || (chosen.isLocalDpi() && !localDirectProven && pickVerifiedAliveNow(1) != null)) {
            ProxyItem remote = pickVerifiedAliveNow(6);
            if (remote != null && !remote.isLocalDpi()) {
                if (chosen != null) {
                    Log.i(TAG, "preferring the verified node " + remote.address + ":" + remote.port
                            + " over the local desync front, which is only bound");
                }
                chosen = remote;
            }
        }
        if (chosen == null) {
            // Live candidates only: a stale nativeVerified flag from an hour-old check made
            // the fallback dial long-dead nodes and park the header on "Соединение...".
            chosen = pickVerifiedAliveNow(6);
        }
        if (chosen == null) {
            Log.w(TAG, "no node to fall back to: pool=" + verifiedPool.size()
                    + " candidates have no successful native verdict yet");
            return;
        }
        final ProxyItem picked = chosen;
        if (!picked.isLocalDpi()) {
            long nowExit = safeClockMs();
            if (lastAutoExitReachedConnected
                    && lastAutoExitSwitchAtMs > 0L && nowExit >= lastAutoExitSwitchAtMs
                    && (nowExit - lastAutoExitSwitchAtMs) < AUTO_EXIT_IP_SWITCH_COOLDOWN_MS) {
                Log.i(TAG, "holding exit-IP switch cooldown to protect MTProto auth_key stability");
                return;
            }
            lastAutoExitSwitchAtMs = nowExit;
            lastAutoExitProxy = picked;
            lastAutoExitReachedConnected = false;
        }
        if (!autoConnectPending.compareAndSet(false, true)) return;
        picked.autoSelected = true;
        Log.i(TAG, "Telegram unreachable directly; auto-connecting through "
                + (picked.isLocalDpi() ? "local desync bypass" : picked.address + ":" + picked.port)
                + (picked.nativeVerified ? "" : " (не проверена нативно)"));
        mainHandler.post(() -> {
            try {
                // Multiple native verdicts can arrive before this runnable applies the first
                // endpoint. Do not tear down a fresh connection for a slightly faster second.
                if (!ColgramRouteEpoch.isCurrent(routeEpoch) || !ColgramConfig.isAutoProxyEnabled()
                        || isUserProxyDisabled() || ColgramConfig.isWarpEnabled()) return;
                ProxyItem routeInUse = currentActiveProxy;
                if (routeInUse == null || shouldFallbackFromLocalDpi(routeInUse)) {
                    ColgramRouteEpoch.runIfCurrent(routeEpoch, () -> {
                        if (ColgramConfig.isAutoProxyEnabled() && !isUserProxyDisabled() && !ColgramConfig.isWarpEnabled()) forceApplyProxy(picked);
                    });
                } else {
                    Log.i(TAG, "verified fallback held; the active route is not a failed local DPI route");
                }
            } finally {
                autoConnectPending.set(false);
            }
        });
    }

    /**
     * A listening loopback SOCKS port is not a route to a Telegram DC that the carrier drops.
     * Keep local desync as the preferred private path while it can work, then allow the existing
     * opt-in failover to replace it with a protocol-verified endpoint. Previously the fallback
     * found a real proxy but the non-null loopback route prevented it from ever being applied.
     */
    private static boolean shouldFallbackFromLocalDpi(ProxyItem active) {
        if (active == null || !active.isLocalDpi() || !ColgramConfig.isAutoProxyEnabled()) return false;
        if (tgnetConnectionState() == TG_STATE_CONNECTED) return false;
        return !localBypassUsable() || active.nativeFailures >= 3
                || active.failedVerdicts >= MAX_FAILED_VERDICTS;
    }

    private static volatile ProxyItem dcRemapItem = null;

    /**
     * Turn the direct-address remap on or off.
     *
     * On: bind the loopback endpoint and hand tgnet a SOCKS5 setting that points at it, through
     * the same stock path a real proxy uses - so the plumbing, the persistence and the reconnect
     * are the ones Telegram already trusts. The entry is deliberately kept out of verifiedPool:
     * a pool entry can be rotated away on a failed verdict, and this one is not a node somebody
     * else runs.
     */
    public static void applyDcRemap(final boolean enabled) {
        Context ctx = appContext;
        if (ctx == null) return;
        if (enabled && ColgramConfig.isWarpEnabled()) {
            Log.i(TAG, "WARP is selected; skipping automatic direct-route remap");
            return;
        }
        if (!enabled) {
            if (dcRemapItem == null) return;
            setUserProxyDisabled(true);
            dcRemapItem = null;
            ColgramDcRemap.stop();
            disableProxy(ctx);
            Log.i(TAG, "DC remap switched off");
            return;
        }
        if (isUserProxyDisabled()) {
            Log.i(TAG, "DC remap auto-apply skipped after the proxy switch was turned off");
            return;
        }
        int port = ColgramDcRemap.start();
        if (port <= 0) {
            Log.w(TAG, "DC remap could not bind; nothing applied");
            return;
        }
        ProxyItem item = new ProxyItem("127.0.0.1", port, "", 0);
        item.localDpiRoute = false;
        dcRemapItem = item;
        lastApplyAt = 0L;                       // an explicit switch is never a duplicate
        forceApplyProxy(item);
        Log.i(TAG, "DC remap applied through 127.0.0.1:" + port);
    }

    /** Explicit settings action; background watchdog calls must preserve the user's off toggle. */
    public static void applyDcRemapFromUser(final boolean enabled) {
        if (enabled) {
            setUserProxyDisabled(false);
            if (ColgramConfig.isWarpEnabled()) {
                ColgramConfig.setWarpEnabled(false);
                ColgramWarpTunnel.bringDown(appContext);
            }
        }
        applyDcRemap(enabled);
    }

    /**
     * True while the remap is what the user asked to carry the connection.
     *
     * Deliberately not compared against currentActiveProxy: a failed native verdict clears that
     * field, and then this reported "off" while the remap was still applied - which silenced the
     * watchdog exactly when it had something to say.
     */
    public static boolean isDcRemapActive() {
        return dcRemapItem != null;
    }

    public static String describeDcRemap() {
        return ColgramDcRemap.describe();
    }

    /**
     * The notice's "Включить обход" button enables the local desync route and clears the notice.
     * It never opts the user into switching to a public proxy when that local route fails.
     */
    public static void enableBypassFromNotification(final Context context) {
        if (context == null) return;
        if (appContext == null) appContext = context.getApplicationContext();
        ColgramBypassNotice.clear(context);
        setDpiBypassEnabled(appContext, true);
    }

    private static final long PROXY_SCREEN_ACTIVE_WINDOW_MS = 30_000L;
    private static final long SWEEP_PROGRESS_DEBOUNCE_MS = 1_000L;
    private static volatile long lastProxyScreenInteractionAtMs = 0L;
    private static volatile long lastSweepProgressPostAtMs = 0L;

    public static void markProxyScreenActive() {
        lastProxyScreenInteractionAtMs = safeClockMs();
    }

    static boolean isProxyScreenVisible() {
        if (manualCatalogScanRequested || isProxySelectionPending()) return true;
        long last = lastProxyScreenInteractionAtMs;
        if (last <= 0L) return false;
        long now = safeClockMs();
        return now >= last && (now - last) <= PROXY_SCREEN_ACTIVE_WINDOW_MS;
    }

    static boolean shouldPostSweepProgress(boolean proxyScreenVisible, long nowMs, long lastPostMs) {
        if (!proxyScreenVisible) return false;
        return lastPostMs <= 0L || nowMs < lastPostMs || (nowMs - lastPostMs) >= SWEEP_PROGRESS_DEBOUNCE_MS;
    }

    /** Live UI refresh while the sweep runs, debounced >=1000ms and skipped when ProxyListActivity is not visible. */
    private static void postSweepProgress() {
        long now = safeClockMs();
        if (!shouldPostSweepProgress(isProxyScreenVisible(), now, lastSweepProgressPostAtMs)) {
            return;
        }
        lastSweepProgressPostAtMs = now;
        if (mainHandler != null) {
            mainHandler.post(ColgramProxyManager::dispatchProxySettingsChanged);
        } else {
            dispatchProxySettingsChanged();
        }
    }

    /** Best relay for a blocked entry: alive, not dead, lowest measured RTT. */
    private static ColgramProxyChain.Relay pickRelay(List<ColgramProxyChain.Relay> relays, ProxyItem item) {
        if (item == null) return null;
        return ColgramProxyChain.pickReachableRelay(relays, item.address, item.port, 1000);
    }

    private static final Runnable proberTick = new Runnable() {
        @Override
        public void run() {
            if (isNetPulseV2()) {
                proberRunning.set(false);
                return;
            }
            if (!ColgramUiBridge.isAppInForeground() && !manualCatalogScanRequested) {
                proberRunning.set(false);
                return;
            }
            if (!manualCatalogScanRequested && scheduledCatalogCheck == null && !isProxySelectionPending()) {
                if (isInAutoCatalogCooldown()
                        || (!catalogDiscoveryNeeded()
                            && isTelegramConnected() && (currentActiveProxy == null || currentActiveProxy.isLocalDpi())
                            && (!ColgramDpiBypass.isStrictL3WhitelistDetected() || getReachableRelays().size() >= 2))
                        || hasMetCatalogStopTarget(getSelectableProxies(), AUTO_CATALOG_STOP_TARGET)) {
                    proberRunning.set(false);
                    return;
                }
            }
            if (isProxySelectionPending()) {
                mainHandler.postDelayed(this, PROBE_GAP_MS);
                return;
            }
            final ProxyItem target = nextProberTarget();
            if (target == null) {
                mainHandler.postDelayed(this, PROBE_IDLE_MS * ColgramPowerGuard.intervalFactor(appContext));
                return;
            }
            final AtomicBoolean done = new AtomicBoolean(false);
            Runnable finish = () -> {
                if (!done.compareAndSet(false, true)) return;
                mainHandler.postDelayed(this, PROBE_GAP_MS * ColgramPowerGuard.intervalFactor(appContext));
            };
            boolean started;
            try {
                started = checkOne(target, alive -> {
                    onVerdict(target, alive);
                    finish.run();
                });
            } catch (Throwable t) {
                started = false;
            }
            if (!started) {
                finish.run();
                return;
            }
        }
    };

    /**
     * Next entry that deserves a protocol handshake; null when nothing does.
     *
     * The sweep's TCP verdict orders this: a node that answers TCP but has no protocol verdict
     * yet goes first, because that is exactly the set the user sees as "found working proxies"
     * and expects to be connectable. Stale protocol verdicts come second, everything else waits.
     */
    private static ProxyItem nextProberTarget() {
        final long now = SystemClock.elapsedRealtime();
        final List<ProxyItem> snapshot = new ArrayList<>(verifiedPool);
        final int size = snapshot.size();
        if (size == 0) return null;
        // The applied proxy is checked before anything else, every tick.
        //
        // The comment by the 30-second health check claims the prober re-verifies the applied node
        // "inside a two-minute window"; it does not. The prober walks the pool one entry per tick,
        // and a harvested pool is ~200 entries at ~15 s per verdict, so a full cycle is around
        // fifty minutes. Measured on 2026-09-23: seven nodes were called alive at ~100 ms while the
        // header sat on "Соединение..." - the node actually carrying the tunnel had simply not been
        // looked at since it died. Rotation is driven by that verdict, so nothing rotated.
        ProxyItem applied = currentActiveProxy;
        if (applied != null && applied.type != 2 && !applied.isLocalDpi()
                && applied.tcpMs != -2
                && (!isTelegramConnected() || !applied.nativeVerified || applied.nativeFailures > 0)
                && now - applied.lastCheckAt >= ACTIVE_RECHECK_MS) {
            return applied;
        }
        ProxyItem tcpAlive = null;
        ProxyItem stale = null;
        for (int step = 0; step < size; step++) {
            int idx = (proberCursor + step) % size;
            ProxyItem p = snapshot.get(idx);
            // A WEB entry needs a WebView bridge per check and the pool never holds one; the
            // user's own WEB proxy is exercised where it is actually applied.
            if (p.type == 2) continue;
            if (p != applied && isBackgroundCatalogCandidate(p)) continue;
            // A TCP-dead endpoint cannot complete an MTProto handshake. Retrying it through
            // checkProxy consumed the full 12s timeout for every stale feed entry, so a mostly
            // dead 200-node list looked like it was being checked forever.
            if (p.tcpMs == -2) continue;
            if (p.nativeProbeInFlight.get()) continue;
            // The local desync listener IS worth a protocol check: it is the only candidate with
            // no third party in the path, and excluding it from probing meant it could never earn
            // a verdict, so the "no proxy" bypass was never applied and never tested.
            if (p.isLocalDpi() && !localBypassUsable()) continue;
            boolean fresh = p.lastCheckAt > 0 && now - p.lastCheckAt < RECHECK_INTERVAL_MS;
            if (p.tcpMs >= 0 && !fresh) {
                tcpAlive = p;
                proberCursor = (idx + 1) % size;
                break;
            }
            if (stale == null && !fresh) stale = p;
        }
        ProxyItem target = tcpAlive != null ? tcpAlive : stale;
        if (target != null && tcpAlive == null) {
            proberCursor = (snapshot.indexOf(target) + 1) % Math.max(1, size);
        }
        return target;
    }

    /**
     * One verdict, applied everywhere it matters: the item's own state, the pool's size, and the
     * rotation decision when the node that just failed is the one carrying traffic.
     */
    private static void onVerdict(ProxyItem item, boolean alive) {
        item.lastCheckAt = SystemClock.elapsedRealtime();
        if (alive) {
            if (item.reachability == ProxyItem.Reachability.UNKNOWN) {
                item.reachability = (item.baseFront != null && item.baseFront.isViaLocalBypass())
                        ? ProxyItem.Reachability.VIA_LOCAL_BYPASS
                        : ProxyItem.Reachability.DIRECT;
            }
            stockProxyViaLocalBypass.put(proxyIdentity(item),
                    item.reachability == ProxyItem.Reachability.VIA_LOCAL_BYPASS);
            item.isAvailable = true;
            item.nativeVerified = true;
            if (item.type == 0) item.socksConnectOk = true;
            item.nativeFailures = 0;
            item.failedVerdicts = 0;
            if (item.isLocalDpi()) localRouteUnavailableUntil = 0L;
            if (isLocalRelayRoute(item)) relayFallbackFailures.set(0);
            rememberAlive();
            ProxyItem applied = currentActiveProxy;
            boolean userSelectedRoute = applied != null && applied != dcRemapItem
                    && !applied.isLocalDpi() && !applied.autoSelected;
            if (!ColgramConfig.isWarpEnabled() && !isUserProxyDisabled()
                    && item.autoSelected && isLocalRelayRoute(item) && !containsProxy(item)
                    && !telegramDirectlyReachable() && !userSelectedRoute
                    && ColgramConfig.isAutoProxyEnabled()) {
                // A full pool must not make a real, native-verified tunnel unusable.
                forceApplyProxy(item);
            }
            if (!ColgramConfig.isWarpEnabled() && !isUserProxyDisabled()
                    && applied != null && applied != item && applied.autoSelected
                    && !applied.nativeVerified && !isTelegramConnected()
                    && SystemClock.elapsedRealtime() - lastApplyAt >= 5000L
                    && ColgramConfig.isAutoProxyEnabled()) {
                // The startup TCP-only route was a false positive. Replace it with the
                // first endpoint that completed Telegram's own protocol check.
                item.autoSelected = true;
                forceApplyProxy(item);
            }
            // A proven node is worth connecting through right now when the direct route is
            // dead; waiting for the next scheduled sweep left the app on "connecting" for
            // minutes with a working proxy sitting in the pool. Off-main: the reachability
            // test inside opens sockets.
            executor.execute(() -> autoConnectIfBlocked());
        } else {
            if (item == currentActiveProxy && isTelegramConnected()) {
                Log.i(TAG, "ignoring negative check for connected proxy " + item.address + ":" + item.port);
                return;
            }
            item.nativeVerified = false;
            item.isAvailable = false;
            item.socksConnectOk = false;
            item.pingMs = -2;
            item.reachability = ProxyItem.Reachability.DEAD;
            stockProxyViaLocalBypass.remove(proxyIdentity(item));
            item.failedVerdicts++;
            if (item.failedVerdicts == 1 && isLocalRelayRoute(item)
                    && ColgramConfig.isAutoProxyEnabled()) {
                scheduleRelayFallbackRetry();
            }
            if (item.isLocalDpi() && item.failedVerdicts >= 3) {
                if (!ColgramTelegramWsBridge.hasWorkedOnCurrentNetwork()
                        && ColgramDpiBypass.bytesFromTarget() == 0L) {
                    localRouteUnavailableUntil = SystemClock.elapsedRealtime() + LOCAL_ROUTE_RETRY_MS;
                    executor.execute(ColgramDpiBypass::probeStrictL3WhitelistStatus);
                }
            }
            if (tryMimicFront(item)) return;
            if (item.failedVerdicts >= MAX_FAILED_VERDICTS) {
                item.isAvailable = false;
                item.pingMs = -2;
            }
        }
        Log.i(TAG, "native check " + item.address + ":" + item.port + " -> "
                + (alive ? item.pingMs + "ms" : "dead (" + item.failedVerdicts + ")"));
        mainHandler.post(ColgramProxyManager::publishPoolToStock);
        if (item == currentActiveProxy && !alive) {
            reportProxyFailure();
            if (!ColgramConfig.isAutoProxyEnabled() && !isInternalLoopbackEndpoint(item)) {
                if (item.failedVerdicts >= MAX_FAILED_VERDICTS && item.nativeFailures >= 2) {
                    disableFailedProxyRoute(ColgramRouteEpoch.snapshot());
                } else {
                    Log.i(TAG, "keeping manual proxy " + item.address + ":" + item.port
                            + " until strike threshold (" + item.failedVerdicts + "/" + MAX_FAILED_VERDICTS + ")");
                }
            } else switchToNextProxy();
        }
        prunePool();
    }

    /**
     * Give a node whose FakeTLS handshake failed a second chance through the TLS mimic front.
     *
     * The TCP socket opening but the handshake dying is the signature of a TSPU that recognised
     * tgnet's fixed ClientHello - the node itself is fine. The front rewrites that hello into a
     * browser fingerprint and sends it fragmented, which is what gets public MTProxies through
     * signature-based filtering without a VPN. The verdict still comes from Telegram's own
     * checker: only a handshake that genuinely succeeds promotes the node.
     *
     * @return true when a mimic check was started (the node's fate is decided asynchronously)
     */
    private static boolean tryMimicFront(ProxyItem item) {
        if (isNetPulseV2()) return false;
        if (appContext == null || item == null || item.mimicTried) return false;
        if (item.type != 1 || !item.fakeTls) return false;
        if (!ColgramConfig.isDpiBypassEnabled() || !ColgramConfig.isTlsMimicEnabled()) return false;
        item.mimicTried = true;
        // CG41 #14: Always run TCP probe off mainHandler on executor so UI thread never hits
        // NetworkOnMainThreadException when onVerdict() triggers mimic rescue.
        executor.execute(() -> {
            if (probeTcp(item.address, item.port, 1500) < 0) {
                Log.i(TAG, "mimic front skipped for " + item.address + ":" + item.port
                        + " (no TCP route to the node itself)");
                if (item.failedVerdicts >= MAX_FAILED_VERDICTS) {
                    item.isAvailable = false;
                    item.pingMs = -2;
                }
                prunePool();
                return;
            }
            int port = ColgramProxyChain.openMimicFront(item.address, item.port);
            if (port <= 0) {
                Log.w(TAG, "mimic front could not bind for " + item.address);
                return;
            }
            ProxyItem shadow = new ProxyItem("127.0.0.1", port, item.secret, 1);
            shadow.autoSelected = true;
            boolean started = checkOne(shadow, alive -> onMimicVerdict(item, port, alive));
            if (!started) Log.w(TAG, "mimic check could not start for " + item.address);
        });
        return true;
    }

    private static void onMimicVerdict(ProxyItem item, int frontPort, boolean alive) {
        if (alive) {
            item.chainPort = frontPort;
            item.mimicActive = true;
            item.isAvailable = true;
            item.nativeVerified = true;
            item.lastCheckAt = SystemClock.elapsedRealtime();
            item.verifiedEndpoint = probeEndpoint(item);
            item.nativeFailures = 0;
            item.failedVerdicts = 0;
            item.pingMs = Math.max(1, item.tcpMs > 0 ? item.tcpMs : item.pingMs > 0 ? item.pingMs : 1);
            Log.i(TAG, "mimic front carries " + item.address + ":" + item.port
                    + " through 127.0.0.1:" + frontPort + " — handshake now passes");
            rememberAlive();
            publishPoolToStock();
            executor.execute(() -> autoConnectIfBlocked());
        } else {
            item.mimicActive = false;
            item.chainPort = 0;
            if (item.failedVerdicts >= MAX_FAILED_VERDICTS) {
                item.isAvailable = false;
                item.pingMs = -2;
            }
            Log.i(TAG, "mimic front did not rescue " + item.address + ":" + item.port);
        }
    }

    /**
     * Drop nodes that have failed enough times to stop being interesting. The user's own applied
     * proxy is never dropped, and the harvest re-adds anything the lists still advertise.
     */
    private static void prunePool() {
        List<ProxyItem> newlyQuarantined = null;
        synchronized (verifiedPool) {
            for (int i = verifiedPool.size() - 1; i >= 0; i--) {
                ProxyItem p = verifiedPool.get(i);
                // The active entry is kept so its failure can be read; the local desync front is kept
                // because it is not a candidate to begin with.
                if (p == currentActiveProxy || p.isLocalDpi()) continue;
                // Everything else goes once it has failed enough times -- and it goes into a quarantine
                // with a deadline rather than out of memory.
                if (p.failedVerdicts >= MAX_FAILED_VERDICTS) {
                    p.failedVerdicts = 0;
                    p.nativeFailures = 0;
                    p.isAvailable = false;
                    p.pingMs = -1;
                    p.nextEligibleAt = SystemClock.elapsedRealtime() + NODE_QUARANTINE_MS;
                    verifiedPool.remove(i);
                    if (newlyQuarantined == null) newlyQuarantined = new ArrayList<>();
                    newlyQuarantined.add(p);
                    if (proberCursor > 0) proberCursor--;
                }
            }
        }
        if (newlyQuarantined != null) {
            // Acquire quarantined AFTER releasing verifiedPool to prevent AB-BA lock inversion with releaseQuarantine().
            synchronized (quarantined) {
                for (ProxyItem p : newlyQuarantined) {
                    quarantined.add(p);
                    if (quarantined.size() > MAX_QUARANTINED) quarantined.remove(0);
                }
            }
        }
        releaseQuarantine();
    }

    /**
     * Nodes that failed their run, waiting out a cooldown before they are asked again.
     *
     * <p>Bounded, so a pool made entirely of dead endpoints cannot grow without limit; the oldest is
     * dropped and the harvest brings it back if the lists still carry it.
     */
    private static final java.util.List<ProxyItem> quarantined =
            java.util.Collections.synchronizedList(new java.util.ArrayList<ProxyItem>());
    private static final int MAX_QUARANTINED = 400;
    private static final long NODE_QUARANTINE_MS = 5L * 60L * 1000L;

    private static void releaseQuarantine() {
        if (quarantined.isEmpty()) return;
        long now = SystemClock.elapsedRealtime();
        synchronized (quarantined) {
            java.util.Iterator<ProxyItem> it = quarantined.iterator();
            while (it.hasNext()) {
                ProxyItem p = it.next();
                if (p.nextEligibleAt > now) continue;
                it.remove();
                // Back into the pool with a clean slate, so it is judged afresh rather than on the
                // three failures that put it here.
                p.appliedOnce = false;
                synchronized (verifiedPool) {
                    if (!containsProxy(p)) verifiedPool.add(p);
                }
            }
        }
    }

    /**
     * Verified-alive nodes are remembered across restarts. Without this every launch starts
     * blind: the pool is re-seeded from lists, nothing has a verdict yet, and the first thing the
     * user does - turn the proxy on - lands on an unverified host.
     */
    private static final String PROXY_PREFS = "colgram_proxies";
    private static final String KEY_ALIVE = "alive_nodes";
    private static final String KEY_REMEMBERED_RELAYS = "remembered_relays";

    private static final AtomicBoolean rememberAliveQueued = new AtomicBoolean(false);
    private static final AtomicBoolean rememberRelaysQueued = new AtomicBoolean(false);

    private static void rememberAlive() {
        rememberRelays();
        final Context ctx = appContext;
        if (ctx == null) return;
        if (!rememberAliveQueued.compareAndSet(false, true)) return;
        executor.execute(() -> {
            rememberAliveQueued.set(false);
            try {
                StringBuilder sb = new StringBuilder();
                int saved = 0;
                for (ProxyItem p : new ArrayList<>(verifiedPool)) {
                    // Chain fronts use ephemeral in-process ports; never restore them after a reboot.
                    if (!p.isAvailable || p.isLocalDpi() || p.type == 2
                            || isInternalLoopbackEndpoint(p)) continue;
                    if (saved++ > 0) sb.append('\n');
                    sb.append(p.type).append('|').append(p.address).append('|').append(p.port)
                            .append('|').append(p.secret).append('|').append(p.pingMs);
                    if (saved >= MAX_REMEMBERED_ALIVE) break;
                }
                ctx.getSharedPreferences(PROXY_PREFS, Context.MODE_PRIVATE).edit()
                        .putString(KEY_ALIVE, sb.toString()).apply();
            } catch (Throwable ignored) {}
        });
    }

    private static final AtomicBoolean prewarmingWifiRelays = new AtomicBoolean(false);

    private static int countRememberedRelays() {
        int n = 0;
        synchronized (relayPool) {
            for (ColgramProxyChain.Relay r : relayPool) {
                if (r != null && !r.dead && r.rttMs >= 0) n++;
            }
        }
        synchronized (verifiedPool) {
            for (ProxyItem p : verifiedPool) {
                if (p != null && p.type == 0 && p.port > 0 && !p.isLocalDpi()
                        && !isInternalLoopbackEndpoint(p) && p.chainRelay == null
                        && (p.socksConnectOk || p.socksGreetedOk || (p.isAvailable && p.pingMs > 0))) {
                    n++;
                }
            }
        }
        return n;
    }

    /** Proactively probes & persists up to MAX_REMEMBERED_RELAYS (40) working SOCKS5 relays while on Wi-Fi. */
    private static void prewarmWifiSocksRelaysAsync() {
        if (ColgramDpiBypass.isStrictL3WhitelistDetected() || !ColgramUiBridge.isAppInForeground()) return;
        if (ColgramConfig.isMaxAnonymityEnabled()) return;
        if (backgroundProxySelection != null || isProxySelectionPending() || manualCatalogScanRequested) return;
        if (selectionTcpSlots.availablePermits() < 4) return;
        if (!ColgramConfig.isAutoProxyEnabled() && isTelegramConnected()) return;
        if (ColgramTrafficSaver.isStrictDataSaverActive()) return;
        if (ColgramPowerGuard.isPowerSaveMode(appContext) || ColgramPowerGuard.isCoolLockActive(appContext)) return;
        if (countRememberedRelays() >= MAX_REMEMBERED_RELAYS) return;
        if (!prewarmingWifiRelays.compareAndSet(false, true)) return;
        executor.execute(() -> {
            try {
                final List<ProxyItem> candidates = new ArrayList<>();
                synchronized (verifiedPool) {
                    for (ProxyItem p : verifiedPool) {
                        if (p == null || p.type != 0 || p.port <= 0 || p.isLocalDpi()
                                || isInternalLoopbackEndpoint(p) || p.chainRelay != null) continue;
                        if (p.socksConnectOk || p.socksGreetedOk || p.pingMs == -2 || p.tcpMs == -2) continue;
                        if (isRelayDead(p.address, p.port)) continue;
                        candidates.add(p);
                        // CG68/CG86: Cap prewarm batch to 4 sockets so selectionTcpWorkers are never starved.
                        if (candidates.size() >= 4) break;
                    }
                }
                if (candidates.isEmpty()) return;
                final java.util.concurrent.atomic.AtomicInteger remaining =
                        new java.util.concurrent.atomic.AtomicInteger(candidates.size());
                final CountDownLatch done = new CountDownLatch(1);
                for (final ProxyItem item : candidates) {
                    if (!selectionTcpSlots.tryAcquire()) {
                        if (remaining.decrementAndGet() == 0) done.countDown();
                        continue;
                    }
                    selectionTcpWorkers.execute(() -> {
                        try {
                            if (!ColgramDpiBypass.isStrictL3WhitelistDetected()
                                    && backgroundProxySelection == null && !isProxySelectionPending()) {
                                SelectionTcpResult res = probePublicCandidateTcp(item);
                                if (res != null && (res.greeted || res.ready)) {
                                    item.catalogPinnedAddress = res.address;
                                    item.tcpMs = res.rtt;
                                    item.tcpCheckedAt = SystemClock.elapsedRealtime();
                                    item.socksGreetedOk = res.greeted;
                                    item.socksConnectOk = res.ready;
                                }
                            }
                        } catch (Throwable ignored) {
                        } finally {
                            selectionTcpSlots.release();
                            if (remaining.decrementAndGet() == 0) done.countDown();
                        }
                    });
                }
                done.await(9_000L, TimeUnit.MILLISECONDS);
                rememberRelays();
            } catch (Throwable ignored) {
            } finally {
                prewarmingWifiRelays.set(false);
            }
        });
    }

    private static final java.util.Set<String> provenRelayKeys =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

    /** Immediately persists a relay that has actually carried live Telegram traffic. */
    public static void rememberProvenL3Relay(ColgramProxyChain.Relay relay) {
        if (relay == null || relay.host == null || relay.host.isEmpty() || relay.port <= 0) return;
        if (isLoopbackHost(relay.host)) return;
        String k = (relay.socks ? "S|" : "H|") + relay.host + "|" + relay.port;
        provenRelayKeys.add(k);
        deadRelayUntil.remove(relay.host + ":" + relay.port);
        relay.dead = false;
        if (relay.rttMs < 0) relay.rttMs = 300;
        synchronized (relayPool) {
            if (!relayPool.contains(relay) && relayPool.size() < MAX_RELAYS) {
                relayPool.add(relay);
            }
        }
        final Context ctx = appContext;
        if (ctx != null) {
            try {
                SharedPreferences prefs = ctx.getSharedPreferences(PROXY_PREFS, Context.MODE_PRIVATE);
                java.util.LinkedHashMap<String, String> lines = new java.util.LinkedHashMap<>();
                lines.put(k, k + "|" + Math.max(1, relay.rttMs) + "|1|1");
                String prev = prefs.getString(KEY_REMEMBERED_RELAYS, "");
                if (prev != null && !prev.isEmpty()) {
                    for (String row : prev.split("\n")) {
                        String[] p = row.split("\\|", 6);
                        if (p.length >= 3) {
                            String rk = p[0] + "|" + p[1] + "|" + p[2];
                            lines.putIfAbsent(rk, row);
                        }
                        if (lines.size() >= MAX_REMEMBERED_RELAYS) break;
                    }
                }
                StringBuilder sb = new StringBuilder();
                for (String row : lines.values()) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(row);
                }
                prefs.edit().putString(KEY_REMEMBERED_RELAYS, sb.toString()).apply();
            } catch (Throwable ignored) {}
        }
    }

    /** Persist up to 40 reachable SOCKS5/HTTP relays so Wi-Fi -> strict-L3 LTE transitions keep warm relays. */
    private static void rememberRelays() {
        final Context ctx = appContext;
        if (ctx == null) return;
        if (!rememberRelaysQueued.compareAndSet(false, true)) return;
        executor.execute(() -> {
            rememberRelaysQueued.set(false);
            try {
                java.util.LinkedHashMap<String, String> lines = new java.util.LinkedHashMap<>();
                final List<ColgramProxyChain.Relay> relaySnap;
                synchronized (relayPool) {
                    relaySnap = new ArrayList<>(relayPool);
                }
                relaySnap.sort((a, b) -> {
                    String ka = a != null ? ((a.socks ? "S|" : "H|") + a.host + "|" + a.port) : "";
                    String kb = b != null ? ((b.socks ? "S|" : "H|") + b.host + "|" + b.port) : "";
                    boolean pa = provenRelayKeys.contains(ka);
                    boolean pb = provenRelayKeys.contains(kb);
                    if (pa != pb) return pa ? -1 : 1;
                    return Integer.compare(
                            a != null && a.rttMs >= 0 ? a.rttMs : Integer.MAX_VALUE,
                            b != null && b.rttMs >= 0 ? b.rttMs : Integer.MAX_VALUE);
                });
                for (ColgramProxyChain.Relay r : relaySnap) {
                    if (r == null || r.dead || r.rttMs < 0 || r.host == null || r.host.isEmpty() || r.port <= 0) {
                        continue;
                    }
                    if (isLoopbackHost(r.host) || isRelayDead(r.host, r.port)) continue;
                    String k = (r.socks ? "S|" : "H|") + r.host + "|" + r.port;
                    lines.putIfAbsent(k, k + "|" + r.rttMs + "|1|1");
                    if (lines.size() >= MAX_REMEMBERED_RELAYS) break;
                }
                if (lines.size() < MAX_REMEMBERED_RELAYS) {
                    List<ProxyItem> snap;
                    synchronized (verifiedPool) {
                        snap = new ArrayList<>(verifiedPool);
                    }
                    snap.sort((a, b) -> {
                        int ra = ((a.isAvailable && a.pingMs > 0) || a.socksConnectOk) ? 0
                                : (a.socksGreetedOk ? 1 : (a.isAvailable ? 2 : 3));
                        int rb = ((b.isAvailable && b.pingMs > 0) || b.socksConnectOk) ? 0
                                : (b.socksGreetedOk ? 1 : (b.isAvailable ? 2 : 3));
                        if (ra != rb) return Integer.compare(ra, rb);
                        int ta = a.tcpMs >= 0 ? a.tcpMs : (a.pingMs > 0 ? a.pingMs : Integer.MAX_VALUE);
                        int tb = b.tcpMs >= 0 ? b.tcpMs : (b.pingMs > 0 ? b.pingMs : Integer.MAX_VALUE);
                        return Integer.compare(ta, tb);
                    });
                    for (ProxyItem p : snap) {
                        if (p == null || p.type != 0 || p.port <= 0 || p.isLocalDpi()
                                || isInternalLoopbackEndpoint(p) || p.chainRelay != null) continue;
                        if (!(p.socksConnectOk || p.socksGreetedOk || p.isAvailable || p.tcpMs >= 0)) continue;
                        String host = (p.catalogPinnedAddress != null && !p.catalogPinnedAddress.isEmpty())
                                ? p.catalogPinnedAddress : p.address;
                        if (host == null || host.isEmpty() || isRelayDead(host, p.port)) continue;
                        int rtt = p.tcpMs >= 0 ? p.tcpMs : (p.pingMs > 0 ? p.pingMs : 500);
                        String connectFlag = (p.socksConnectOk || (p.isAvailable && p.pingMs > 0)) ? "1" : "0";
                        String greetFlag = (p.socksGreetedOk || p.socksConnectOk || p.isAvailable) ? "1" : "0";
                        String k = "S|" + host + "|" + p.port;
                        lines.putIfAbsent(k, k + "|" + rtt + "|" + connectFlag + "|" + greetFlag);
                        if (lines.size() >= MAX_REMEMBERED_RELAYS) break;
                    }
                }
                if (!lines.isEmpty()) {
                    StringBuilder sb = new StringBuilder();
                    for (String row : lines.values()) {
                        if (sb.length() > 0) sb.append('\n');
                        sb.append(row);
                    }
                    ctx.getSharedPreferences(PROXY_PREFS, Context.MODE_PRIVATE).edit()
                            .putString(KEY_REMEMBERED_RELAYS, sb.toString()).apply();
                }
            } catch (Throwable ignored) {}
        });
    }

    private static void loadRemembered() {
        Context ctx = appContext;
        if (ctx == null) return;
        try {
            SharedPreferences prefs = ctx.getSharedPreferences(PROXY_PREFS, Context.MODE_PRIVATE);
            String relayBlob = prefs.getString(KEY_REMEMBERED_RELAYS, "");
            if (relayBlob != null && !relayBlob.isEmpty()) {
                int loadedRelays = 0;
                for (String line : relayBlob.split("\n")) {
                    if (loadedRelays >= MAX_REMEMBERED_RELAYS) break;
                    String[] parts = line.split("\\|", 6);
                    if (parts.length < 3) continue;
                    try {
                        boolean socks = "S".equals(parts[0]);
                        String host = parts[1];
                        int port = Integer.parseInt(parts[2]);
                        if (host == null || host.isEmpty() || port <= 0) continue;
                        loadedRelays++;
                        // Always restore cached relays as unprobed at boot so stale relays never spoof
                        // getReachableRelays() or waste cold-start timeouts before fastProbeCachedRelaysForL3().
                        if (socks) {
                            ProxyItem p = new ProxyItem(host, port, "", 0);
                            p.tcpMs = -1;
                            p.catalogPinnedAddress = host;
                            p.socksConnectOk = false;
                            p.socksGreetedOk = false;
                            p.isAvailable = false;
                            p.lastCheckAt = 0L;
                            addCandidate(p);
                        }
                        ColgramProxyChain.Relay relay = new ColgramProxyChain.Relay(host, port, socks, "", "");
                        relay.rttMs = -1;
                        relay.dead = false;
                        synchronized (relayPool) {
                            if (relayPool.size() < MAX_RELAYS && !relayPool.contains(relay)) {
                                relayPool.add(relay);
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            }
            String blob = prefs.getString(KEY_ALIVE, "");
            if (blob == null || blob.isEmpty()) return;
            long staleBefore = SystemClock.elapsedRealtime() - REMEMBERED_VALID_MS;
            boolean removedStaleLoopback = false;
            StringBuilder sanitized = new StringBuilder();
            for (String line : blob.split("\n")) {
                String[] parts = line.split("\\|", 5);
                if (parts.length < 4) continue;
                ProxyItem p;
                try {
                    p = new ProxyItem(parts[1], Integer.parseInt(parts[2]), parts[3],
                            Integer.parseInt(parts[0]));
                } catch (Throwable e) {
                    continue;
                }
                if (isInternalLoopbackEndpoint(p)) {
                    removedStaleLoopback = true;
                    Log.i(TAG, "discarding stale process-local proxy cache entry");
                    continue;
                }
                if (parts.length == 5) {
                    try {
                        p.pingMs = Integer.parseInt(parts[4]);
                    } catch (Throwable ignored) {}
                }
                // A previous run's verdict is a recheck hint, not current availability. Marking
                // it live made dead remembered nodes outrank newly TCP-reachable candidates.
                p.isAvailable = false;
                p.lastCheckAt = staleBefore;
                addCandidate(p);
                if (sanitized.length() > 0) sanitized.append('\n');
                sanitized.append(line);
            }
            if (removedStaleLoopback) {
                prefs.edit().putString(KEY_ALIVE, sanitized.toString()).apply();
            }
        } catch (Throwable ignored) {}
    }

    /** How long a remembered verdict is trusted before the prober re-checks it (30 min). */
    private static final long REMEMBERED_VALID_MS = 1_800_000L;

    private static final java.util.Map<ProxyItem, Object> nativeProbeOwners =
            java.util.Collections.synchronizedMap(new java.util.IdentityHashMap<>());

    private static boolean finishNativeProbe(ProxyItem item, Object owner) {
        synchronized (nativeProbeOwners) {
            if (nativeProbeOwners.get(item) != owner) return false;
            nativeProbeOwners.remove(item);
            item.nativeProbeInFlight.set(false);
            return true;
        }
    }

    private static void closeFrontQuietly(ColgramLocalTcpFront front) {
        if (front != null) {
            try { front.close(); } catch (Throwable ignored) {}
        }
    }

    private static boolean checkOne(final ProxyItem item, final AvailabilityHandler onResult) {
        return checkOneInternal(item, false, onResult);
    }

    private static final long DIRECT_BYPASS_RETRY_DELAY_MS = 5_000L;

    private static boolean checkOneInternal(final ProxyItem item, final boolean viaBypassRetry,
                                            final AvailabilityHandler onResult) {
        final Object owner = new Object();
        synchronized (nativeProbeOwners) {
            // Leave native slots available for Telegram's own screen and never queue six
            // checks behind its four physical check connections.
            if (nativeProbeOwners.size() >= FAST_NATIVE_PARALLEL
                    || !item.nativeProbeInFlight.compareAndSet(false, true)) return false;
            nativeProbeOwners.put(item, owner);
        }
        final String checkedEndpoint = probeEndpoint(item);
        final long checkedNetwork = networkProbeEpoch.get();
        final boolean eligibleForBypass = !isInternalLoopbackEndpoint(item)
                && item.type != 2 && item.chainPort == 0 && item.baseFront == null;
        final boolean forceBypass = eligibleForBypass
                && canUseLocalBypassForProxy(appContext, item.address)
                && (viaBypassRetry
                    || item.reachability == ProxyItem.Reachability.VIA_LOCAL_BYPASS
                    || canPreferLocalBypassOnly(appContext, item.address));
        ColgramLocalTcpFront openedFront = null;
        if (forceBypass) {
            try {
                openedFront = new ColgramLocalTcpFront(item.address, item.port, true);
            } catch (IOException | IllegalArgumentException unavailable) {
                openedFront = null;
            }
        }
        final ColgramLocalTcpFront ephemeralFront = openedFront;
        final Runnable[] directBypassCutoffRef = {null};
        final Runnable[] timeoutRef = {null};
        final Runnable timeout = () -> {
            if (directBypassCutoffRef[0] != null) mainHandler.removeCallbacks(directBypassCutoffRef[0]);
            if (timeoutRef[0] != null) mainHandler.removeCallbacks(timeoutRef[0]);
            if (!finishNativeProbe(item, owner)) return;
            closeFrontQuietly(ephemeralFront);
            if (ephemeralFront == null && !viaBypassRetry && eligibleForBypass
                    && checkedNetwork == networkProbeEpoch.get()
                    && canUseLocalBypassForProxy(appContext, item.address)
                    && checkOneInternal(item, true, onResult)) {
                return;
            }
            item.pingMs = -2;
            item.reachability = ProxyItem.Reachability.DEAD;
            onResult.onResult(false);
        };
        timeoutRef[0] = timeout;
        final boolean scheduleEarlyBypassRetry = ephemeralFront == null && !viaBypassRetry
                && eligibleForBypass && ColgramDpiBypass.isBound()
                && canUseLocalBypassForProxy(appContext, item.address);
        final Runnable directBypassCutoff = scheduleEarlyBypassRetry ? timeout::run : null;
        directBypassCutoffRef[0] = directBypassCutoff;
        try {
            Class<?> cmClass = Class.forName("org.telegram.tgnet.ConnectionsManager");
            Class<?> rtdClass = Class.forName("org.telegram.tgnet.RequestTimeDelegate");
            final Object settings = ephemeralFront != null
                    ? buildProxySettingsEndpoint(item, "127.0.0.1", ephemeralFront.port())
                    : buildProxySettings(item, item.baseFront == null);
            if (settings == null) {
                closeFrontQuietly(ephemeralFront);
                finishNativeProbe(item, owner);
                return false;
            }

            final Object delegate = java.lang.reflect.Proxy.newProxyInstance(
                    rtdClass.getClassLoader(),
                    new Class<?>[]{rtdClass},
                    (proxy, method, args) -> {
                        if ("run".equals(method.getName())) {
                            final long time = (args == null || args.length == 0
                                    || !(args[0] instanceof Number)) ? -1L : ((Number) args[0]).longValue();
                            mainHandler.post(() -> {
                                if (!finishNativeProbe(item, owner)) return;
                                mainHandler.removeCallbacks(timeout);
                                if (directBypassCutoff != null) mainHandler.removeCallbacks(directBypassCutoff);
                                closeFrontQuietly(ephemeralFront);
                                boolean alive = time >= 0 && checkedNetwork == networkProbeEpoch.get()
                                        && checkedEndpoint.equals(probeEndpoint(item));
                                if (!alive && ephemeralFront == null && !viaBypassRetry && eligibleForBypass
                                        && checkedNetwork == networkProbeEpoch.get()
                                        && checkedEndpoint.equals(probeEndpoint(item))
                                        && canUseLocalBypassForProxy(appContext, item.address)
                                        && checkOneInternal(item, true, onResult)) {
                                    return;
                                }
                                item.pingMs = alive ? (int) Math.min(Integer.MAX_VALUE, Math.max(0L, time)) : -2;
                                if (alive) {
                                    item.verifiedEndpoint = checkedEndpoint;
                                    item.reachability = (ephemeralFront != null
                                            || (item.baseFront != null && item.baseFront.isViaLocalBypass()))
                                            ? ProxyItem.Reachability.VIA_LOCAL_BYPASS
                                            : ProxyItem.Reachability.DIRECT;
                                    stockProxyViaLocalBypass.put(proxyIdentity(item),
                                            item.reachability == ProxyItem.Reachability.VIA_LOCAL_BYPASS);
                                } else {
                                    item.reachability = ProxyItem.Reachability.DEAD;
                                }
                                onResult.onResult(alive);
                            });
                        }
                        return null;
                    });

            Object cm = peekConnectionsManagerInstance(0);
            if (cm == null) {
                throw new IllegalStateException("ConnectionsManager[0] not initialized yet");
            }
            cmClass.getMethod("checkProxy", settings.getClass(), rtdClass).invoke(cm, settings, delegate);
            // Native checks can remain pending on a silent peer; every caller needs the
            // same bounded failure, including mimic/private-route checks outside the sweeps.
            mainHandler.postDelayed(timeout, NATIVE_CHECK_TIMEOUT_MS);
            if (directBypassCutoff != null) {
                mainHandler.postDelayed(directBypassCutoff, DIRECT_BYPASS_RETRY_DELAY_MS);
            }
            return true;
        } catch (Throwable t) {
            mainHandler.removeCallbacks(timeout);
            if (directBypassCutoff != null) mainHandler.removeCallbacks(directBypassCutoff);
            closeFrontQuietly(ephemeralFront);
            finishNativeProbe(item, owner);
            Log.w(TAG, "native proxy check unavailable: " + t.getMessage());
            return false;
        }
    }

    private interface AvailabilityHandler {
        void onResult(boolean alive);
    }

    /**
     * Build upstream's own ProxySettings value object for one of our items, through its public
     * builder, so the native layer, the stock screen and Colgram all describe a proxy the same
     * way. Returns null if the classes moved.
     */
    private static Object buildProxySettings(ProxyItem item) {
        return buildProxySettings(item, true);
    }

    /**
     * Build the public proxy identity for Telegram's saved list. Runtime routes may use a
     * process-local SOCKS front at 127.0.0.1, but a saved list entry must point at the actual
     * upstream proxy so it remains meaningful after this process exits.
     */
    private static Object buildProxyListSettings(ProxyItem item) {
        if (item == null || isLoopbackHost(item.address)) return null;
        return buildProxySettings(item, false);
    }

    private static Object buildProxySettings(ProxyItem item, boolean useEffectiveEndpoint) {
        return buildProxySettingsEndpoint(item,
                useEffectiveEndpoint ? item.effectiveHost() : item.address,
                useEffectiveEndpoint ? item.effectivePort() : item.port);
    }

    private static Object buildProxySettingsEndpoint(ProxyItem item, String host, int port) {
        try {
            Class<?> psClass = Class.forName("org.telegram.utils.proxy.ProxySettings");
            Class<?> pstClass = Class.forName("org.telegram.utils.proxy.ProxySettings$Type");
            String typeName = item.type == 2 ? "WEB" : (item.type == 1 ? "MTPROTO" : "SOCKS5");
            Object typeObj = Enum.valueOf((Class<Enum>) pstClass, typeName);

            Object builder = psClass.getDeclaredMethod("builder").invoke(null);
            Class<?> bClass = builder.getClass();
            bClass.getDeclaredMethod("setType", pstClass).invoke(builder, typeObj);
            bClass.getDeclaredMethod("setAddress", String.class).invoke(builder, host);
            bClass.getDeclaredMethod("setPort", int.class).invoke(builder, port);
            bClass.getDeclaredMethod("setSecret", String.class)
                    .invoke(builder, item.secret == null ? "" : item.secret);
            bClass.getDeclaredMethod("setUser", String.class).invoke(builder, item.user);
            bClass.getDeclaredMethod("setPassword", String.class).invoke(builder, item.password);
            return bClass.getDeclaredMethod("build").invoke(builder);
        } catch (Throwable t) {
            Log.w(TAG, "buildProxySettings failed for " + item.address, t);
            return null;
        }
    }

    public static Object buildLocalFrontProxySettings(Object proxyInfo, int frontPort) {
        ProxyItem item = itemFromProxyInfo(proxyInfo);
        if (item == null || frontPort < 1 || frontPort > 65535) return null;
        return buildProxySettingsEndpoint(item, "127.0.0.1", frontPort);
    }

    public static boolean isViaLocalBypass(Object proxyInfo) {
        ProxyItem item = itemFromProxyInfo(proxyInfo);
        if (item == null) return false;
        Boolean tracked = stockProxyViaLocalBypass.get(proxyIdentity(item));
        if (tracked != null) return tracked;
        ProxyItem pooled = findPoolCandidate(item);
        return pooled != null && pooled.reachability == ProxyItem.Reachability.VIA_LOCAL_BYPASS;
    }

    public static void markViaLocalBypass(Object proxyInfo, boolean viaBypass) {
        ProxyItem item = itemFromProxyInfo(proxyInfo);
        if (item == null) return;
        String id = proxyIdentity(item);
        if (viaBypass) {
            stockProxyViaLocalBypass.put(id, Boolean.TRUE);
        } else {
            stockProxyViaLocalBypass.put(id, Boolean.FALSE);
        }
        ProxyItem pooled = findPoolCandidate(item);
        if (pooled != null) {
            pooled.reachability = viaBypass
                    ? ProxyItem.Reachability.VIA_LOCAL_BYPASS
                    : ProxyItem.Reachability.DIRECT;
        }
    }

    /**
     * Switch to the next available proxy in the pool and apply it.
     */
    /**
     * Timestamp of the last rotation. onProxyError() can fire on every failed connection
     * attempt, so without this a flapping proxy would spin the entire pool in a second and
     * land on a random entry rather than the next one.
     */
    private static volatile long lastRotationAt = 0L;
    /**
     * Rate limit between rotations. Deliberately long: onProxyError fires PER FAILED
     * CONNECTION ATTEMPT, and Telegram retries aggressively on its own. A short debounce
     * (this was 3 s) means the pool is walked over and over, and every step is a fresh
     * outbound connection to a dead host. Through an emulator's NAT that becomes a
     * connection storm that starves the HOST machine's networking - observed for real.
     */
    /**
     * Minimum gap between two proxy switches.
     *
     * <p>Thirty seconds, with eight rotations allowed per five-minute window, is a contradiction that
     * reads as "it tries for a while and then gives up": eight changes at thirty seconds each consume
     * the entire budget in four minutes, the ninth is refused, and the app then holds a dead route
     * until the window rolls over. Measured on a pool of thirty with a dozen verified members, every
     * one of which had just answered a protocol check:
     *
     * <pre>
     * 14:50:37  auto-connecting through 154.86.119.143:443
     * 14:50:37  auto-connecting through ssh.meow0.co.uk:22
     * 14:50:38  auto-connecting through px.cryptocurency.wiki:443
     * 14:51:37  auto-connecting through px.cryptocurency.wiki:443   <- the same one, a minute later
     * </pre>
     *
     * Four verified proxies were available at that moment and the app was still cycling between two of
     * them, which is the "the servers do not answer" report: they did answer, and the rotation budget
     * was spent before it reached them.
     *
     * <p>Long enough to avoid a storm, short enough to finish a pass. The existing rotation budget is
     * what actually bounds the rate; this only needs to keep a failed connect from turning into a
     * tight loop.
     */
    private static final long ROTATION_DEBOUNCE_MS = 2500L;

    /** When the local DPI bypass was applied, so it can be given a fair chance. */
    private static volatile long localDpiAppliedAt = 0L;
    /**
     * How long the local desync listener gets before we rotate away from it.
     *
     * Its adaptive strategy prober needs several connections to find a strategy that gets
     * through. Rotating on the first failure both defeats the prober and drives the storm,
     * so the two features have to be ordered: let the prober work first.
     */
    private static final long LOCAL_DPI_GRACE_MS = 45000L;

    /** Hard cap on rotations per window - a pool must never be walked in a loop. */
    /**
     * Rotations allowed per window.
     *
     * <p>Eight, against a pool that is routinely thirty to two hundred and thirty entries, is not a
     * pass over the pool -- it is a fifth of one, spent in the first four minutes of a five minute
     * window. Raised so a sweep can actually reach the verified entries that arrive after it.
     */
    private static final int MAX_ROTATIONS_PER_WINDOW = 24;
    private static final long ROTATION_WINDOW_MS = 5 * 60 * 1000L;
    private static int rotationBudget = MAX_ROTATIONS_PER_WINDOW;
    private static volatile long budgetWindowStart = 0L;

    /**
     * Rotate to the next proxy in the pool.
     *
     * Called from two places now:
     *   * ConnectionsManager.onProxyError() - Telegram's native layer reports a failed
     *     proxy connection here. This is the trigger that was missing: rotation used to be
     *     driven ONLY by the 5-minute periodic health check, so with 8 pool entries a user
     *     whose proxies were all dead waited up to 40 minutes to reach a working one, and
     *     it looked like Colgram simply never cycled them.
     *   * the periodic health check, as a backstop.
     */
    /**
     * Called from ConnectionsManager.onProxyError(): Telegram's native layer failed a connection
     * while going through the currently applied proxy.
     *
     * This is the one failure signal that travelled the whole proxy path, so it now decides
     * whether an entry counts as a candidate. Before it existed, availability came only from the
     * startup sweep: a node that worked once and died an hour later stayed "alive" in Colgram's
     * bookkeeping and the rotator kept offering it.
     *
     * Two failures, not one: a single drop is what a mobile network looks like, and demoting on
     * the first one makes the pool shrink itself into nothing.
     */
    /**
     * Whether the stock "proxy unavailable" alert belongs on his screen right now.
     *
     * It does when the failing endpoint is one he put there himself - then the dialog is
     * information he needs. It does not when the endpoint was chosen by the bypass: the rotation
     * that follows is already fixing it, and a dialog on top of a self-healing transport is what
     * made the bypass feel broken ("какого хуя ошибка, я ничего не трогал").
     */
    public static boolean shouldShowProxyAlert() {
        ProxyItem active = currentActiveProxy;
        if (active == null) return true;
        if (active.autoSelected || active.isLocalDpi() || active == dcRemapItem) return false;
        return true;
    }

        /**
     * Called when Telegram reports it is not connected and a proxy is applied.
     *
     * <p>The rotation used to be driven only by a node failing its own protocol check, which meant a
     * node that answers the check but cannot actually carry a session was never replaced: the app
     * stayed on it, and every re-connect attempt named the same address. Measured:
     *
     * <pre>
     * 15:33:44  native check ssh.meow0.co.uk:22 -> 145 ms
     * 15:33:44  auto-connecting through ssh.meow0.co.uk:22
     * 15:33:50  auto-connecting through ssh.meow0.co.uk:22
     * 15:33:52  auto-connecting through ssh.meow0.co.uk:22
     * 15:33:54  auto-connecting through ssh.meow0.co.uk:22
     * </pre>
     *
     * Four attempts on one node, and the node passing its check each time. Passing a protocol check
     * and carrying a session are different facts, and only the second one was being asked about --
     * never, so the answer was always yes.
     */
    public static void onTelegramNotConnected() {
        Context ctx = appContext;
        if (ctx == null) return;
        if (isTelegramConnected()) return;
        if (currentActiveProxy == null) return;
        if (isDcRemapActive() && !ColgramConfig.isAutoProxyEnabled()) return;
        final ProxyItem stuck = currentActiveProxy;
        Log.i(TAG, "not connected through " + stuck.address + ":" + stuck.port
                + "; counting it and rotating rather than retrying the same node");
        executor.execute(() -> {
            if (isTelegramConnected() || currentActiveProxy != stuck) return;
            stuck.nativeFailures++;
            if (stuck.nativeFailures >= 2) {
                stuck.isAvailable = false;
                stuck.pingMs = -2;
            }
            switchToNextProxy(stuck.nativeFailures >= 2);
        });
    }

public static void reportProxyFailure() {
        ProxyItem active = currentActiveProxy;
        if (active == null) return;
        if (active.isLocalDpi()) {
            // The local bypass used to be exempt from failure counting, so when it could not
            // carry traffic the app just sat on "Соединение..." with no explanation. Three
            // native failures through it is the measurement that says what kind of block this
            // is - and the user gets told instead of watching a spinner.
            active.nativeFailures++;
            if (ColgramDpiBypass.isBound() && !ColgramDpiBypass.isStrictL3WhitelistDetected()
                    && !ColgramDpiBypass.isOverlayVpnActive() && !isNetPulseV2()) {
                ColgramTelegramWsBridge.warmUp();
            }
            if (active.nativeFailures == 3) {
                // The measurement, recorded honestly: this network refuses the destination
                // outright, so no amount of packet shaping from Java will carry it. The bypass is
                // not swapped for a relay here - that would make it the very thing it claims not
                // to be. It says so and stops.
                Log.w(TAG, "local desync bypass failed three handshakes: " + describeBlockType());
            }
            return;
        }
        active.nativeFailures++;
        if (active.nativeFailures < 2) return;
        active.isAvailable = false;
        active.pingMs = -2;
        Log.w(TAG, "native proxy failures recorded for " + active.address + ":" + active.port
                + "; dropping it from the preferred candidates");
    }

    public static void switchToNextProxy() {
        switchToNextProxy(false);
    }

    /**
     * @param force rotate even when the applied proxy has not accumulated two failures yet;
     *              used when the user asks for a different node explicitly.
     */
    public static synchronized void switchToNextProxy(boolean force) {
        if (isNetPulseV2()) {
            // CG63 RC #5: Only skip under V2 when local loopback 127.0.0.1:9876 owns traffic.
            // If a user-saved external proxy is active and fails >=2 times (or forced), fail back
            // to the local V2 route instead of deadlocking silently.
            ProxyItem activeExt = currentActiveProxy;
            if (!isExternalRemoteProxyActive() || activeExt == null) {
                return;
            }
            if (!force && activeExt.nativeFailures < 2 && activeExt.failedVerdicts < 2) {
                Log.i(TAG, "CG63 V2 holding external proxy " + activeExt.address + ":" + activeExt.port
                        + " after " + activeExt.nativeFailures + " native failures; awaiting 2nd failure");
                return;
            }
            fallbackDeadExternalProxyToLocalV2(activeExt, force ? "v2-switch-forced" : "v2-switch-native-errors");
            return;
        }
        final long routeEpoch = ColgramRouteEpoch.snapshot();
        Context rotateCtx = appContext;
        if (!force && isWarpActivelyOwningRoute()) {
            Log.i(TAG, "WARP is selected; background proxy rotation is suppressed");
            return;
        }
        if (!force && (currentActiveProxy == null || currentActiveProxy.isLocalDpi())
                && ColgramDpiBypass.isBound()
                && !ColgramConfig.isAutoProxyEnabled()) {
            Log.i(TAG, "local DPI route active; holding pure direct bypass without automatic public-proxy fallback");
            return;
        }
        if (isDcRemapActive() && !ColgramConfig.isAutoProxyEnabled()) {
            // The remap failing its native verdict means "no Telegram address answers here", not
            // "try somebody else's proxy". Rotating would replace the route he picked with a
            // public node - the exact behaviour that made "it switches my proxy behind my back"
            // a complaint. The watchdog reports the verdict instead.
            Log.i(TAG, "direct remap is active; not replacing it with a pool proxy");
            return;
        }
        if (rotateCtx != null && !isProxyEnabled(rotateCtx) && !ColgramConfig.isAutoProxyEnabled()) {
            // The proxy is off because the user put it off. Rotation exists to keep a running
            // tunnel alive; with nothing applied it would silently turn the proxy back on.
            Log.i(TAG, "proxy is switched off by the user; not rotating or applying anything");
            return;
        }
        if (verifiedPool.isEmpty()) {
            // Pool genuinely empty: nothing to rotate to. Re-seed and re-fetch instead of
            // returning silently, which is what made this look like a dead feature.
            Log.w(TAG, "switchToNextProxy: pool empty, re-seeding and re-fetching");
            initVerifiedPool();
            executor.execute(() -> {
                try {
                    fetchAndVerifyAllSources();
                } catch (Throwable t) {
                    Log.w(TAG, "re-fetch after empty pool failed", t);
                }
            });
            disableFailedProxyRoute(routeEpoch);
            return;
        }

        // Hold a user-configured node unless automatic recovery is enabled and the node has
        // actually failed. A permanent hold left Telegram spinning on a dead custom proxy.
        if (currentActiveProxy != null && currentActiveProxy != dcRemapItem
                && !verifiedPool.contains(currentActiveProxy)) {
            if (isStaleLocalHop(currentActiveProxy)) {
                // A loopback endpoint from a previous process is not a choice the user made.
                // Letting rotation treat it as one parked the app on a dead 127.0.0.1 forever.
                Log.w(TAG, "applied entry " + currentActiveProxy.address + ":"
                        + currentActiveProxy.port + " is a local hop from an earlier process;"
                        + " rotating away from it");
                currentActiveProxy = null;
                lastAppliedLocalDpiPort = -1;
            } else if (!ColgramConfig.isAutoProxyEnabled()
                    || (!force && currentActiveProxy.nativeFailures < 2
                    && currentActiveProxy.failedVerdicts < 2)) {
                Log.i(TAG, "holding user-configured proxy " + currentActiveProxy.address
                        + " (type=" + currentActiveProxy.type + "); it is not in the managed pool");
                return;
            } else {
                Log.i(TAG, "failed user-configured proxy " + currentActiveProxy.address
                        + "; trying verified fallback without changing saved settings");
            }
        }

        // One failed handshake is not a verdict. Observed on the emulator: three nodes that the
        // startup sweep measured at 95-173 ms each reported a failure within a minute of being
        // applied, and rotating on every one of those spent the whole 4-per-window budget in two
        // minutes and left the app parked on a dead proxy. Free MTProxies throttle extra
        // connections, so require two strikes before moving.
        if (!force && currentActiveProxy != null && !currentActiveProxy.isLocalDpi()
                && currentActiveProxy.nativeFailures > 0 && currentActiveProxy.nativeFailures < 2) {
            Log.i(TAG, "holding " + currentActiveProxy.address
                    + " after one failure; two are needed before rotating");
            return;
        }

        long now = SystemClock.elapsedRealtime();

        // Give the local desync listener time to find a working strategy before abandoning
        // it. Without this the prober never gets to finish and we rotate into dead public
        // proxies on the very first failure.
        if (currentActiveProxy != null && currentActiveProxy.isLocalDpi()
                && localBypassUsable()
                && !ColgramDpiBypass.hasWorkingStrategy()
                && localDpiAppliedAt > 0
                && now - localDpiAppliedAt < LOCAL_DPI_GRACE_MS) {
            Log.d(TAG, "Holding the local DPI bypass: desync strategy search still running");
            return;
        }

        if (now - lastRotationAt < ROTATION_DEBOUNCE_MS) {
            return;
        }
        if (!force && lastAutoExitReachedConnected
                && lastAutoExitSwitchAtMs > 0L && now >= lastAutoExitSwitchAtMs
                && (now - lastAutoExitSwitchAtMs) < AUTO_EXIT_IP_SWITCH_COOLDOWN_MS) {
            Log.i(TAG, "holding automatic proxy rotation (60s exit-IP stability cooldown)");
            return;
        }

        // Hard budget. Walking the pool repeatedly is what turns a dead proxy list into a
        // connection storm; once the budget is spent we hold whatever we have and let the
        // 5-minute health check resume later.
        if (budgetWindowStart == 0L || now - budgetWindowStart > ROTATION_WINDOW_MS) {
            budgetWindowStart = now;
            rotationBudget = MAX_ROTATIONS_PER_WINDOW;
        }
        if (rotationBudget <= 0) {
            Log.w(TAG, "Rotation budget spent for this window; holding current proxy");
            disableFailedProxyRoute(routeEpoch);
            return;
        }
        rotationBudget--;
        lastRotationAt = now;

        int currentIndex = -1;
        synchronized (verifiedPool) {
            for (int i = 0; i < verifiedPool.size(); i++) {
                if (verifiedPool.get(i).equals(currentActiveProxy)) {
                    currentIndex = i;
                    break;
                }
            }
        }
        // Only protocol-verified endpoints can carry the automatic route. A TCP-open
        // host that has never completed Telegram's check is not a working proxy.
        ProxyItem next = selectProxy(currentActiveProxy);
        if (next == null) {
            next = roundRobinNext(currentIndex);
        }
        if (next == null) {
            // Every verdict-based candidate is gone: dial-test live ones before declaring
            // the pool empty and parking on "Соединение..." until the next harvest.
            next = pickVerifiedAliveNow(4);
            if (next != null) next.autoSelected = true;
        }
        if (next == null) {
            Log.w(TAG, "no verified rotation candidate; releasing failed route and re-fetching");
            disableFailedProxyRoute(routeEpoch);
            executor.execute(() -> {
                try {
                    fetchAndVerifyAllSources();
                } catch (Throwable ignored) {}
            });
            return;
        }
        Log.d(TAG, "Rotating proxy to: " + next);
        // The rotator chose this endpoint, not he did - so it is not written to his settings and
        // his own saved entry survives the rotation to be restored on the next start.
        next.autoSelected = true;

        final ProxyItem target = next;
        mainHandler.post(() -> ColgramRouteEpoch.runIfCurrent(routeEpoch, () -> {
            if (ColgramConfig.isWarpEnabled() || (!force && (isUserProxyDisabled()
                    || (!ColgramConfig.isAutoProxyEnabled() && (appContext == null || !isProxyEnabled(appContext)))))) return;
            forceApplyProxy(target);
            if (currentActiveProxy == target) proxySelectionStatus = "Прокси включён: " + target;
        }));
    }

    private static void disableFailedProxyRoute(long routeEpoch) {
        if (isNetPulseV2()) return;
        mainHandler.post(() -> ColgramRouteEpoch.runIfCurrent(routeEpoch, () -> {
            ProxyItem failed = currentActiveProxy;
            if (failed == null || isInternalLoopbackEndpoint(failed)
                    || isFreshProtocolVerified(failed)) return;
            disableProxy(appContext);
            proxySelectionStatus = "Прокси недоступен; соединение через него выключено";
            notifyProxySettingsChanged();
        }));
    }

    /** The in-process 127.0.0.1 DPI-bypass entry, if the pool has one. */
    private static ProxyItem findLocalDpiProxy() {
        for (ProxyItem p : new ArrayList<>(verifiedPool)) {
            if (p.isLocalDpi()) return p;
        }
        return null;
    }

    /**
     * Whether the in-process desync listener is a legitimate target right now. The user has to
     * have switched it on AND the socket has to be accepting; otherwise applying it hands
     * Telegram a proxy that cannot answer, which reads as "the proxy does not turn on".
     */
    private static boolean localBypassUsable() {
        return ColgramConfig.isDpiBypassEnabled() && ColgramDpiBypass.isBound()
                && SystemClock.elapsedRealtime() >= localRouteUnavailableUntil;
    }

    /**
     * Best verified pool entry to apply right now, preferring fake-TLS and then latency.
     *
     * It used to return the first alive entry in insertion order, which on a pool this size means
     * "whichever host happened to be added first", not "the fastest one that works".
     */
    private static ProxyItem selectProxy(ProxyItem skip) {
        ProxyItem best = null;
        // Same hazard as pickVerifiedAliveNow: index-walking a list the sweep prunes from another
        // thread skips entries and throws ConcurrentModificationException the moment the size moves
        // under the loop. A snapshot makes the walk safe without synchronising every caller.
        for (ProxyItem p : new ArrayList<>(verifiedPool)) {
            if (p.equals(skip) || p.isLocalDpi()) continue;
            if (isFreshProtocolVerified(p)) {
                if (best == null || betterCandidate(p, best)) best = p;
            }
        }
        return best;
    }

    private static String probeEndpoint(ProxyItem proxy) {
        return proxy.type + "|" + (proxy.baseFront == null ? proxy.effectiveHost() : proxy.address)
                + "|" + (proxy.baseFront == null ? proxy.effectivePort() : proxy.port)
                + "|" + proxy.secret + "|" + proxy.user + "|" + proxy.password;
    }

    private static boolean isFreshProtocolVerified(ProxyItem proxy) {
        return proxy != null && proxy.verifiedEndpoint.equals(probeEndpoint(proxy))
                && ColgramProxyPolicy.isSelectable(rankingState(proxy), proxy.lastCheckAt,
                safeClockMs(), REMEMBERED_VALID_MS);
    }

    /** Ordinary public choices allow direct or local-DPI-front backed routes, never external relays. */
    private static boolean isPubliclySelectable(ProxyItem proxy) {
        return proxy != null && !isInternalLoopbackEndpoint(proxy) && proxy.chainRelay == null
                && proxy.chainPort == 0 && !proxy.mimicActive
                && proxy.reachability != ProxyItem.Reachability.DEAD
                && isFreshProtocolVerified(proxy);
    }

    static boolean isPubliclySelectableForTest(ProxyItem proxy) {
        return isPubliclySelectable(proxy);
    }

    public static List<ProxyItem> getSelectableProxies() {
        List<ProxyItem> sorted = new ArrayList<>();
        for (ProxyItem proxy : snapshotVerifiedPool()) {
            if (isPubliclySelectable(proxy)) sorted.add(proxy);
        }
        sortCandidates(sorted);
        List<ProxyItem> result = new ArrayList<>(sorted.size());
        java.util.HashSet<String> seenHostPort = new java.util.HashSet<>();
        for (ProxyItem proxy : sorted) {
            String key = proxy.type + "|" + proxy.address + "|" + proxy.port;
            if (seenHostPort.add(key)) {
                result.add(proxy);
            }
        }
        return result;
    }

    /**
     * Native-verified first, then WebSocket bridges (they ride a CDN and survive IP blocks),
     * then fake-TLS, then lower latency. A node that has actually completed a protocol handshake
     * beats one that merely accepted a socket: "found a working proxy but never connects" was the
     * rotator offering TCP-open nodes that had never spoken MTProto.
     */
    private static ColgramProxyPolicy.State rankingState(ProxyItem item) {
        return new ColgramProxyPolicy.State(item.nativeVerified, item.isAvailable, item.pingMs,
                item.tcpMs, item.nextEligibleAt, item.address, item.port, item.type);
    }

    private static boolean betterCandidate(ProxyItem a, ProxyItem b) {
        int comparison = ColgramProxyPolicy.compare(rankingState(a), rankingState(b), SystemClock.elapsedRealtime());
        return comparison < 0 || (comparison == 0 && a.secret.compareTo(b.secret) < 0);
    }

    private static void sortCandidates(List<ProxyItem> candidates) {
        if (candidates == null || candidates.size() <= 1) return;
        final long now = safeClockMs();
        final java.util.IdentityHashMap<ProxyItem, ColgramProxyPolicy.State> states = new java.util.IdentityHashMap<>(candidates.size());
        final java.util.IdentityHashMap<ProxyItem, Integer> order = new java.util.IdentityHashMap<>(candidates.size());
        int idx = 0;
        for (ProxyItem item : candidates) {
            if (item != null) {
                states.put(item, rankingState(item));
                order.put(item, idx++);
            }
        }
        candidates.sort((a, b) -> {
            if (a == b) return 0;
            if (a == null) return 1;
            if (b == null) return -1;
            ColgramProxyPolicy.State sa = states.get(a);
            ColgramProxyPolicy.State sb = states.get(b);
            if (sa == null && sb == null) return Integer.compare(System.identityHashCode(a), System.identityHashCode(b));
            if (sa == null) return 1;
            if (sb == null) return -1;
            int comparison = ColgramProxyPolicy.compare(sa, sb, now);
            if (comparison != 0) return comparison;
            String secA = a.secret != null ? a.secret : "";
            String secB = b.secret != null ? b.secret : "";
            int secCmp = secA.compareTo(secB);
            if (secCmp != 0) return secCmp;
            Integer oa = order.get(a);
            Integer ob = order.get(b);
            if (oa != null && ob != null) return Integer.compare(oa, ob);
            return Integer.compare(System.identityHashCode(a), System.identityHashCode(b));
        });
    }

    /** Next protocol-verified entry after {@code currentIndex}. */
    private static ProxyItem roundRobinNext(int currentIndex) {
        List<ProxyItem> snapshot = new ArrayList<>(verifiedPool);
        int size = snapshot.size();
        for (int step = 1; step <= size; step++) {
            ProxyItem p = snapshot.get(Math.floorMod(currentIndex + step, size));
            if (p.equals(currentActiveProxy) || p.isLocalDpi()) continue;
            if (!isFreshProtocolVerified(p)) continue;
            return p;
        }
        return null;
    }

    static boolean shouldStampLastSourceFetchAt(int availableFeedsCount) {
        return availableFeedsCount > 0;
    }

    static long computeEmptySourceFetchBackoffMs(int emptyStreak, boolean cellular) {
        if (emptyStreak <= 0) return 0L;
        if (!cellular) return WIFI_EMPTY_SOURCE_BACKOFF_MS;
        int idx = Math.min(emptyStreak - 1, CELLULAR_EMPTY_SOURCE_BACKOFF_MS.length - 1);
        return CELLULAR_EMPTY_SOURCE_BACKOFF_MS[idx];
    }

    static boolean isSourceFetchAttemptRateLimited(long lastAttemptAtMs, long nowMs,
                                                   int emptyStreak, boolean cellular, boolean foreground) {
        if (foreground || lastAttemptAtMs <= 0L || nowMs < lastAttemptAtMs) return false;
        long minGap = emptyStreak > 0
                ? computeEmptySourceFetchBackoffMs(emptyStreak, cellular)
                : 60_000L;
        return (nowMs - lastAttemptAtMs) < minGap;
    }

    static void recordSourceFetchAttemptOutcomeForTest(int availableFeedsCount, long nowMs) {
        lastSourceFetchAttemptAt = nowMs;
        if (shouldStampLastSourceFetchAt(availableFeedsCount)) {
            lastSourceFetchAt = nowMs;
            consecutiveEmptySourceFetches = 0;
        } else {
            consecutiveEmptySourceFetches = Math.min(8, consecutiveEmptySourceFetches + 1);
        }
    }

    static void resetSourceFetchBackoffForTest() {
        lastSourceFetchAt = 0L;
        lastSourceFetchAttemptAt = 0L;
        consecutiveEmptySourceFetches = 0;
    }

    static long getLastSourceFetchAttemptAtForTest() {
        return lastSourceFetchAttemptAt;
    }

    static int getConsecutiveEmptySourceFetchesForTest() {
        return consecutiveEmptySourceFetches;
    }

    /** Harvest public routes, then let Telegram verify candidates before any auto-connect. */
    private static void fetchAndVerifyAllSources() {
        fetchAndVerifyAllSources(false);
    }

    private static void fetchAndVerifyAllSources(boolean foreground) {
        if (ColgramConfig.isMaxAnonymityEnabled()
                && (!foreground || !ColgramNetworkPolicy.isSystemTunnelActive())) {
            return;
        }
        if (isNetPulseV2()) {
            if (!manualCatalogScanRequested && !isProxySelectionPending()) return;
            // Allow manual fetchAndVerifyAllSources(true) even while MasqueH2Engine is CONNECTING.
            if (!foreground && org.colgram.core.net.MasqueH2Engine.getState()
                    != org.colgram.core.net.MasqueH2Engine.State.CONNECTED) {
                return;
            }
        }
        if (!foreground && isBackgroundCellularCatalogSuppressed()) return;
        if (!foreground && !catalogDiscoveryNeeded() && !backgroundRelayOrProxyWorkNeeded(false)) return;
        if (!foreground && isPassiveCatalogWorkSuppressedWhenLocalHealthy()) return;
        if (!fetchingSources.compareAndSet(false, true)) return;
        try {
            long now = SystemClock.elapsedRealtime();
            if (lastSourceFetchAt != 0 && now - lastSourceFetchAt < (foreground ? 5_000L : 60_000L)) return;
            if (isSourceFetchAttemptRateLimited(lastSourceFetchAttemptAt, now, consecutiveEmptySourceFetches,
                    ColgramDpiBypass.isCellularNetwork(), foreground)) {
                return;
            }
            if (appContext != null) {
                SharedPreferences prefs = appContext.getSharedPreferences("colgram_sources", Context.MODE_PRIVATE);
                sourceRound = prefs.getInt("round", 0);
                prefs.edit().putInt("round", sourceRound == Integer.MAX_VALUE ? 0 : sourceRound + 1).apply();
            }
            final int before = verifiedPool.size();
            fetchSourceFeedsConcurrently();
            long finishedAt = SystemClock.elapsedRealtime();
            lastSourceFetchAttemptAt = finishedAt;
            int availableFeeds = lastSourceBatch.available.get();
            if (shouldStampLastSourceFetchAt(availableFeeds)) {
                lastSourceFetchAt = finishedAt;
                consecutiveEmptySourceFetches = 0;
            } else {
                consecutiveEmptySourceFetches = Math.min(8, consecutiveEmptySourceFetches + 1);
            }
            Log.i(TAG, "proxy harvest: " + before + " -> " + verifiedPool.size()
                    + " unverified candidates; HTTPS feeds=" + availableFeeds
                    + "/" + lastSourceBatch.total + " emptyStreak=" + consecutiveEmptySourceFetches);
            final boolean allowChainedSweep = foreground || (ColgramUiBridge.isAppInForeground() && isProxyScreenVisible());
            final boolean v2NeedFollowup = isNetPulseV2() && lastSourceBatch != null
                    && lastSourceBatch.parsed.get() > 0
                    && (backgroundProxySelection == null || backgroundProxySelection.tcpFinished == 0);
            mainHandler.post(() -> {
                if (allowChainedSweep) {
                    startProber();
                }
                publishPoolToStock();
                if (backgroundProxySelection != null) {
                    backgroundProxyTick(backgroundProxySelection);
                } else if (v2NeedFollowup && !isProxySelectionPending()) {
                    scheduleBackgroundProxyCheck(250L);
                } else if (allowChainedSweep && !isProxySelectionPending() && getSelectableProxies().size() < 10) {
                    scheduleBackgroundProxyCheck(250L);
                }
                if (allowChainedSweep && backgroundProxySelection == null && !isProxySelectionPending()
                        && !isNetPulseV2()
                        && !sweeping.get()
                        && (foreground || !isBackgroundCellularCatalogSuppressed())) {
                    sweepFast(null);
                }
            });
            boolean canRunBgL3Harvest = !isNetworkOffline()
                    && !ColgramPowerGuard.isDeviceIdle(appContext)
                    && (ColgramPowerGuard.isScreenInteractive(appContext) || hasActiveBackgroundBotOrBroadcast(appContext));
            if (!foreground && canRunBgL3Harvest
                    && (ColgramConfig.isAutoProxyEnabled() || isL3RelayRescueWorkNeeded())
                    && harvestingRelays.compareAndSet(false, true)) {
                executor.execute(() -> {
                    try {
                        if (ColgramConfig.isAutoProxyEnabled() || isL3RelayRescueWorkNeeded()) {
                            harvestRelays();
                        }
                    } finally {
                        harvestingRelays.set(false);
                    }
                });
            }
        } finally {
            fetchingSources.set(false);
        }
    }

    private static final ThreadLocal<SourceBatch> CURRENT_SOURCE_BATCH = new ThreadLocal<>();

    private static final class SourceBatch {
        final int total;
        final java.util.concurrent.atomic.AtomicInteger available = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger finished = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger parsed = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.ConcurrentHashMap<String, String> outcomes = new java.util.concurrent.ConcurrentHashMap<>();
        final java.util.Set<java.net.HttpURLConnection> activeConnections =
                java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

        SourceBatch(int total) { this.total = total; }

        void disconnectAll() {
            for (java.net.HttpURLConnection conn : activeConnections) {
                if (conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored) {}
                }
            }
            activeConnections.clear();
        }
    }

    private interface SourceParser { int parse(String sourceUrl, String body, int limit); }

    private static final AtomicBoolean feedReadyNotifyQueued = new AtomicBoolean(false);

    private static void runFeedReadyNotify() {
        feedReadyNotifyQueued.set(false);
        publishPoolToStock();
        ProxySelection sel = proxySelection;
        if (sel != null) proxySelectionTick(sel);
        ProxySelection bg = backgroundProxySelection;
        if (bg != null) backgroundProxyTick(bg);
        if (ColgramConfig.isBuiltinProxyEnabled()) startProber();
    }

    private static void notifyFeedCandidatesReady() {
        if (mainHandler == null) return;
        if (feedReadyNotifyQueued.compareAndSet(false, true)) {
            mainHandler.postDelayed(ColgramProxyManager::runFeedReadyNotify, 120L);
        }
    }

    private static Runnable feedTask(SourceBatch batch, String url, int limit, SourceParser parser) {
        return () -> {
            CURRENT_SOURCE_BATCH.set(batch);
            try {
                if (!manualCatalogScanRequested && isBackgroundCellularCatalogSuppressed()) {
                    batch.outcomes.put(url, "SKIPPED_BG_CELLULAR");
                    return;
                }
                String body = httpGet(url);
                if (Thread.currentThread().isInterrupted()) return;
                if (!manualCatalogScanRequested && isBackgroundCellularCatalogSuppressed()) return;
                batch.available.incrementAndGet();
                int count = parser.parse(url, body, limit);
                if (count > 0 && !Thread.currentThread().isInterrupted()) {
                    batch.parsed.incrementAndGet();
                    notifyFeedCandidatesReady();
                }
                batch.outcomes.put(url, count > 0 ? "OK · кандидатов " + count : "EMPTY_OR_UNSUPPORTED_FORMAT");
                Log.i(TAG, "PROXY_SOURCE " + url + " parsed=" + count);
            } catch (IOException failure) {
                batch.outcomes.put(url, failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage());
                Log.i(TAG, "proxy feed unavailable: " + url + " (" + failure.getClass().getSimpleName()
                        + ": " + failure.getMessage() + ")");
            } finally {
                CURRENT_SOURCE_BATCH.remove();
                batch.finished.incrementAndGet();
            }
        };
    }

    /** Start independent providers early and make parsed candidates available without a batch join. */
    private static void fetchSourceFeedsConcurrently() {
        final int mtLimit = Math.min(6, PROXY_SOURCES_MTPROTO_LINKS.length);
        final int socksLimit = Math.min(6, PROXY_SOURCES_SOCKS.length);
        final int jsonLimit = Math.min(2, PROXY_SOURCES_MTPROTO_JSON.length);
        final SourceBatch batch = new SourceBatch(mtLimit + jsonLimit + socksLimit);
        lastSourceBatch = batch;
        final List<Runnable> tasks = new ArrayList<>(mtLimit + jsonLimit + socksLimit);
        final int round = Math.max(0, sourceRound);
        final String[] mtChosen = new String[mtLimit];
        final String[] socksChosen = new String[socksLimit];
        final String[] jsonChosen = new String[jsonLimit];
        int count = Math.max(socksLimit, mtLimit);
        for (int i = 0; i < count; i++) {
            if (i < mtLimit) {
                String u = PROXY_SOURCES_MTPROTO_LINKS[(round + i) % PROXY_SOURCES_MTPROTO_LINKS.length];
                mtChosen[i] = u;
                tasks.add(feedTask(batch, u, 140, ColgramProxyManager::fetchProxiesLinkList));
            }
            if (i < socksLimit) {
                String u = PROXY_SOURCES_SOCKS[(round + i) % PROXY_SOURCES_SOCKS.length];
                socksChosen[i] = u;
                tasks.add(feedTask(batch, u, 140, ColgramProxyManager::fetchSocksList));
            }
        }
        for (int i = 0; i < jsonLimit; i++) {
            String u = PROXY_SOURCES_MTPROTO_JSON[(round + i) % PROXY_SOURCES_MTPROTO_JSON.length];
            jsonChosen[i] = u;
            tasks.add(feedTask(batch, u, 140, ColgramProxyManager::fetchProxiesJson));
        }
        runSourceFetchTasks(tasks, "proxy feed");
        for (String u : mtChosen) batch.outcomes.putIfAbsent(u, "TIMEOUT (batch deadline)");
        for (String u : jsonChosen) batch.outcomes.putIfAbsent(u, "TIMEOUT (batch deadline)");
        for (String u : socksChosen) batch.outcomes.putIfAbsent(u, "TIMEOUT (batch deadline)");
    }

    public static String getSourceDiagnostics() {
        SourceBatch batch = lastSourceBatch;
        if (batch == null) return "Источники ещё не загружались";
        StringBuilder result = new StringBuilder("HTTPS: ").append(batch.available.get()).append('/')
                .append(batch.total).append(" · с кандидатами: ").append(batch.parsed.get());
        java.util.TreeMap<String, String> ordered = new java.util.TreeMap<>(batch.outcomes);
        for (java.util.Map.Entry<String, String> row : ordered.entrySet())
            result.append("\n\n").append(row.getKey()).append("\n").append(row.getValue());
        return result.toString();
    }

    private static int selectFeedWindow(List<ProxyItem> candidates, int limit) {
        for (int index : ColgramProxyPolicy.feedIndices(candidates.size(), limit, sourceRound))
            addFeedCandidate(candidates.get(index));
        return candidates.size();
    }

    /**
     * Independent HTTPS feed requests used to block each other in a serial loop. Run the
     * bounded feed batch together so one stalled source no longer delays every healthy one.
     */
    private static void runSourceFetchTasks(List<Runnable> tasks, String label) {
        if (tasks == null || tasks.isEmpty()) return;
        final boolean throttlePassive = isPassiveCatalogThrottled();
        final CountDownLatch finished = new CountDownLatch(tasks.size());
        final List<java.util.concurrent.Future<?>> submitted = new ArrayList<>(tasks.size());
        for (final Runnable task : tasks) {
            submitted.add(sourceFetchers.submit(() -> {
                boolean acquired = false;
                try {
                    if (throttlePassive) {
                        passiveFeedSlots.acquire();
                        acquired = true;
                    }
                    task.run();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } catch (Throwable t) {
                    Log.w(TAG, label + " task failed", t);
                } finally {
                    if (acquired) passiveFeedSlots.release();
                    finished.countDown();
                }
            }));
        }
        try {
            if (!finished.await(SOURCE_BATCH_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                Log.i(TAG, label + " batch deadline: unfinished=" + finished.getCount());
                SourceBatch activeBatch = lastSourceBatch;
                if (activeBatch != null) {
                    activeBatch.disconnectAll();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            Log.w(TAG, label + " batch interrupted");
            SourceBatch activeBatch = lastSourceBatch;
            if (activeBatch != null) {
                activeBatch.disconnectAll();
            }
        } finally {
            for (java.util.concurrent.Future<?> future : submitted) {
                if (!future.isDone()) future.cancel(true);
            }
        }
    }

    /**
     * Refresh feeds from a persistent OS job when Android has stopped the app process.
     * Parsing, TCP screening, and native Telegram verdicts use the same pipeline as foreground
     * refreshes, so background candidates are measured rather than trusted from a source list.
     */
    public static void refreshProxySourcesInBackground(final Context context, final Runnable onComplete) {
        final Context ctx = context != null ? context.getApplicationContext() : appContext;
        if (ctx == null) {
            if (onComplete != null) onComplete.run();
            return;
        }
        if (appContext == null) appContext = ctx;
        ColgramConfig.init(ctx);
        if (!ColgramConfig.isBuiltinProxyEnabled() || isNetPulseV2()) {
            if (onComplete != null) onComplete.run();
            return;
        }
        mainHandler.post(() -> beginScheduledCatalogCheck(onComplete));
    }

    /**
     * Pull tunnel lists and stream-probe them on dedicated L3 workers so the very first verified
     * relay is published in <2-3s without waiting for slow/stalled feeds to finish.
     */
    private static void harvestRelays() {
        if (isNetPulseV2()) return;
        final List<ColgramProxyChain.Relay> existingUnprobed = new ArrayList<>();
        synchronized (relayPool) {
            for (int i = relayPool.size() - 1; i >= 0; i--) {
                ColgramProxyChain.Relay existing = relayPool.get(i);
                if (existing == null || existing.dead || isRelayDead(existing.host, existing.port)) {
                    relayPool.remove(i);
                } else if (existing.rttMs < 0) {
                    existingUnprobed.add(existing);
                }
            }
            if (relayPool.size() >= MAX_RELAYS) {
                for (int i = relayPool.size() - 1; i >= 0 && relayPool.size() >= MAX_RELAYS; i--) {
                    ColgramProxyChain.Relay existing = relayPool.get(i);
                    if (existing != null && existing.rttMs < 0) {
                        relayPool.remove(i);
                    }
                }
            }
        }

        final int waveRound = sourceRound + l3RelayRound;
        sourceRound++;
        l3RelayRound++;

        final List<String> feedUrls = new ArrayList<>();
        final List<Boolean> feedIsSocks = new ArrayList<>();
        // Cap strict-L3 relay harvest to the 3 fastest feeds (2 SOCKS + 1 HTTP) and max 20 relays/pass.
        final int socksFeedCap = Math.min(2, MAX_STARTUP_RELAY_FEEDS);
        final int httpFeedCap = Math.min(1, MAX_STARTUP_RELAY_FEEDS);
        for (int index : ColgramProxyPolicy.feedIndices(RELAY_SOURCES_SOCKS.length, socksFeedCap, waveRound)) {
            feedUrls.add(RELAY_SOURCES_SOCKS[index]);
            feedIsSocks.add(Boolean.TRUE);
        }
        for (int index : ColgramProxyPolicy.feedIndices(RELAY_SOURCES_HTTP.length, httpFeedCap, waveRound)) {
            feedUrls.add(RELAY_SOURCES_HTTP[index]);
            feedIsSocks.add(Boolean.FALSE);
        }

        final java.util.Set<String> seenCandidates =
                java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
        final java.util.concurrent.atomic.AtomicInteger probedCount = new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicInteger liveFound = new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicInteger activeTasks =
                new java.util.concurrent.atomic.AtomicInteger(existingUnprobed.size() + feedUrls.size());
        final java.util.concurrent.CountDownLatch waveGate = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicBoolean discoveryFinishedFired =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        if (activeTasks.get() == 0) {
            relayDiscoveryFinished();
            return;
        }

        for (final ColgramProxyChain.Relay relay : existingUnprobed) {
            seenCandidates.add(relay.key());
            l3RelayProbers.execute(() -> {
                try {
                    if (liveFound.get() >= 4) return;
                    int rtt = probeRelayProtocol(relay, relayProbeTimeoutMs(relay.socks));
                    recordL3HarvestProbeOutcome(relay, rtt, liveFound, waveGate);
                } finally {
                    finishL3HarvestTask(activeTasks, waveGate, discoveryFinishedFired);
                }
            });
        }

        for (int i = 0; i < feedUrls.size(); i++) {
            final String feedUrl = feedUrls.get(i);
            final boolean isSocks = Boolean.TRUE.equals(feedIsSocks.get(i));
            l3FeedFetchers.execute(() -> {
                try {
                    if (liveFound.get() >= 4) return;
                    List<ColgramProxyChain.Relay> source = new ArrayList<>();
                    collectRelayFeed(feedUrl, isSocks, source);
                    if (source.size() > 1) {
                        Collections.shuffle(source);
                    }
                    for (final ColgramProxyChain.Relay relay : source) {
                        if (liveFound.get() >= 4) break;
                        if (relay == null || isRelayDead(relay.host, relay.port)) continue;
                        if (!seenCandidates.add(relay.key())) continue;
                        if (probedCount.incrementAndGet() > MAX_L3_HARVEST_RELAYS_PER_PASS) break;
                        activeTasks.incrementAndGet();
                        l3RelayProbers.execute(() -> {
                            try {
                                if (liveFound.get() >= 4) return;
                                int rtt = probeRelayProtocol(relay, relayProbeTimeoutMs(relay.socks));
                                recordL3HarvestProbeOutcome(relay, rtt, liveFound, waveGate);
                            } finally {
                                finishL3HarvestTask(activeTasks, waveGate, discoveryFinishedFired);
                            }
                        });
                    }
                } finally {
                    finishL3HarvestTask(activeTasks, waveGate, discoveryFinishedFired);
                }
            });
        }

        try {
            waveGate.await(L3_HARVEST_WAVE_AWAIT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        if (liveFound.get() > 0 || getRelayCount() > 0) {
            l3ZeroRelayStreak = 0;
        } else {
            l3ZeroRelayStreak++;
        }
        if (liveFound.get() > 0 && discoveryFinishedFired.compareAndSet(false, true)) {
            relayDiscoveryFinished();
        }
    }

    private static void recordL3HarvestProbeOutcome(
            ColgramProxyChain.Relay relay,
            int rtt,
            java.util.concurrent.atomic.AtomicInteger liveFound,
            java.util.concurrent.CountDownLatch waveGate) {
        relay.rttMs = rtt;
        relay.dead = rtt < 0;
        if (rtt >= 0) {
            synchronized (relayPool) {
                if (!relayPool.contains(relay)) {
                    if (relayPool.size() >= MAX_RELAYS) {
                        for (int i = relayPool.size() - 1; i >= 0; i--) {
                            ColgramProxyChain.Relay old = relayPool.get(i);
                            if (old == null || old.dead || old.rttMs < 0) {
                                relayPool.remove(i);
                                break;
                            }
                        }
                    }
                    if (relayPool.size() < MAX_RELAYS) {
                        relayPool.add(relay);
                    }
                }
            }
            if (liveFound.incrementAndGet() >= 4) {
                waveGate.countDown();
            }
            onL3RelayVerifiedLive(relay, true);
        } else {
            markRelayDead(relay.host, relay.port);
        }
    }

    private static void finishL3HarvestTask(
            java.util.concurrent.atomic.AtomicInteger activeTasks,
            java.util.concurrent.CountDownLatch waveGate,
            java.util.concurrent.atomic.AtomicBoolean discoveryFinishedFired) {
        if (activeTasks.decrementAndGet() == 0) {
            waveGate.countDown();
            if (discoveryFinishedFired.compareAndSet(false, true)) {
                relayDiscoveryFinished();
            }
        }
    }

    private static void collectRelayFeed(String url, boolean socks, List<ColgramProxyChain.Relay> found) {
        try {
            String body;
            try {
                body = httpGetL3Fast(url, 4_500);
            } catch (IOException fastErr) {
                if (ColgramDpiBypass.isStrictL3WhitelistDetected()) throw fastErr;
                body = httpGet(url);
            }
            List<ColgramProxyChain.Relay> source = new ArrayList<>();
            collectRelays(body, socks, source, url.contains("/zloi-user/hideip.me/"));
            synchronized (found) {
                found.addAll(source);
            }
        } catch (Throwable t) {
            Log.w(TAG, "relay source failed: " + url + " (" + t.getMessage() + ")");
        }
    }

    /** Do not sweep blocked proxies against relays whose own reachability check is still pending. */
    private static void relayDiscoveryFinished() {
        // The TCP sweep above is parallel. Once it finishes, re-run candidate chaining and check
        // the relays for a real Telegram route; the earlier feed sweep may have raced these checks
        // and marked every blocked candidate dead before a single relay had a verdict.
        rememberRelays();
        boolean l3Healthy = ColgramDpiBypass.isL3RelayCascadeActive() && isTelegramConnected();
        boolean allowFollowupSweep = !l3Healthy
                && ColgramUiBridge.isAppInForeground()
                && !isNetworkOffline()
                && !ColgramPowerGuard.isDeviceIdle(appContext)
                && (isProxyScreenVisible() || ColgramConfig.isAutoProxyEnabled());
        if (mainHandler != null) {
            mainHandler.post(() -> {
                if (allowFollowupSweep && !sweeping.get()) {
                    startProber();
                    sweepFast(null);
                }
                publishPoolToStock();
            });
        }
        if (!l3Healthy && ColgramUiBridge.isAppInForeground()
                && !isNetworkOffline()
                && !ColgramPowerGuard.isDeviceIdle(appContext)
                && (isProxyScreenVisible() || ColgramConfig.isAutoProxyEnabled() || isL3RelayRescueWorkNeeded())) {
            scheduler.schedule(ColgramProxyManager::probeRelayFallbacks, 5, TimeUnit.SECONDS);
        }
    }

    /**
     * If public MTProto nodes are all blocked from this network, test reachable HTTP/SOCKS
     * relays against Telegram's DCs and expose one verified route as a local SOCKS5 endpoint.
     * Telegram's own native checkProxy then decides whether that route is usable before it is
     * ever selected.
     */
    private static void probeRelayFallbacks() {
        if (isNetPulseV2()) return;
        if (appContext == null || ColgramConfig.isWarpEnabled()
                || !relayFallbackProbeRunning.compareAndSet(false, true)) return;
        executor.execute(() -> {
            try {
                List<ColgramProxyChain.Relay> relays = getReachableRelays();
                if (relays.isEmpty()) {
                    Log.i(TAG, "no reachable public relay could open a Telegram DC tunnel");
                    return;
                }
                int start = Math.floorMod(relayFallbackCursor.get(), relays.size());
                for (int relayStep = 0; relayStep < relays.size(); relayStep++) {
                    int relayIndex = (start + relayStep) % relays.size();
                    ColgramProxyChain.Relay relay = relays.get(relayIndex);
                    if (relay.dead) continue;
                    for (String[] endpoint : TELEGRAM_DC_ENDPOINTS) {
                        int rtt = ColgramProxyChain.probe(relay, endpoint[0],
                                Integer.parseInt(endpoint[1]), 2500);
                        if (rtt < 0) continue;
                        int localPort = ColgramProxyChain.openSocks5Front(relay);
                        if (localPort <= 0) continue;

                        ProxyItem candidate = new ProxyItem("127.0.0.1", localPort, "", 0);
                        candidate.autoSelected = true;
                        candidate.chainRelay = relay;
                        candidate.tcpMs = rtt;
                        candidate.tcpCheckedAt = SystemClock.elapsedRealtime();
                        boolean added = addCandidate(candidate);
                        ProxyItem route = findPoolCandidate(candidate);
                        if (route == null && !added && removeDormantRelayRoute()) {
                            added = addCandidate(candidate);
                            route = findPoolCandidate(candidate);
                        }
                        if (route == null && added) route = candidate;
                        if (route == null) {
                            relayFallbackCursor.set((relayIndex + 1) % relays.size());
                            // Do not claim a TCP-open front is a usable route when its reserved
                            // slot belongs to a protocol-verified bridge.
                            Log.i(TAG, "Telegram DC route found, but the reserved relay-route slot is occupied");
                            return;
                        }
                        route.chainRelay = relay;
                        route.autoSelected = true;
                        route.tcpMs = rtt;
                        route.tcpCheckedAt = SystemClock.elapsedRealtime();
                        relayFallbackCursor.set((relayIndex + 1) % relays.size());
                        if (added) {
                            synchronized (verifiedPool) {
                                int index = verifiedPool.indexOf(route);
                                if (index > 1) {
                                    verifiedPool.remove(index);
                                    verifiedPool.add(1, route);
                                }
                                proberCursor = 1;
                            }
                        }
                        Log.i(TAG, "Telegram DC route found through " + relay
                                + "; native verification "
                                + (route.nativeVerified ? "already passed" : "queued for local relay route"));
                        final ProxyItem verifiedRoute = route;
                        mainHandler.post(() -> {
                            if (!verifiedRoute.nativeVerified && !verifiedRoute.nativeProbeInFlight.get()
                                    && !checkOne(verifiedRoute, alive -> onVerdict(verifiedRoute, alive))) {
                                Log.w(TAG, "could not start the immediate native check for local relay route "
                                        + verifiedRoute.port);
                            }
                            startProber();
                            publishPoolToStock();
                            sweepFast(null);
                        });
                        if (findPoolCandidate(verifiedRoute) != null) {
                            scheduleRelayRouteAutoApply(verifiedRoute, 12);
                        }
                        return;
                    }
                }
                relayFallbackCursor.set((start + 1) % relays.size());
                Log.i(TAG, "no reachable public relay could open a Telegram DC tunnel");
            } catch (Throwable t) {
                Log.w(TAG, "relay-to-Telegram route probe failed", t);
            } finally {
                relayFallbackProbeRunning.set(false);
            }
        });
    }

    /** Advance to another measured relay when Telegram rejects a local SOCKS route's handshake. */
    private static void scheduleRelayFallbackRetry() {
        if (isNetPulseV2()) return;
        int relayCount = getReachableRelays().size();
        if (relayCount <= 1) {
            relayFallbackFailures.set(0);
            return;
        }
        int attempt = relayFallbackFailures.incrementAndGet();
        if (attempt >= relayCount) {
            relayFallbackFailures.set(0);
            Log.w(TAG, "all reachable relay candidates failed Telegram's native handshake");
            return;
        }
        if (relayFallbackRetryPending.compareAndSet(false, true)) {
            scheduler.schedule(() -> {
                relayFallbackRetryPending.set(false);
                probeRelayFallbacks();
            }, 1200, TimeUnit.MILLISECONDS);
        }
    }

    /** Apply a relay only after Telegram's native protocol check proves that it carries MTProto. */
    private static void scheduleRelayRouteAutoApply(final ProxyItem candidate, final int attemptsRemaining) {
        if (isNetPulseV2()) return;
        if (candidate == null || attemptsRemaining <= 0) return;
        scheduler.schedule(() -> mainHandler.post(() -> {
            if (tgnetConnectionState() == TG_STATE_CONNECTED || currentActiveProxy == candidate
                    || candidate.failedVerdicts > 0 || !ColgramConfig.isAutoProxyEnabled()
                    || isUserProxyDisabled() || ColgramConfig.isWarpEnabled()) return;
            if (!candidate.nativeVerified) {
                if (attemptsRemaining > 1) {
                    scheduleRelayRouteAutoApply(candidate, attemptsRemaining - 1);
                } else {
                    Log.w(TAG, "not applying relay route without a successful Telegram native verdict");
                }
                return;
            }
            ProxyItem active = currentActiveProxy;
            boolean userSelectedRoute = active != null && active != dcRemapItem
                    && !active.isLocalDpi() && !active.autoSelected;
            if (userSelectedRoute) return;
            if (isDcRemapActive() && !dcRemapGaveUp()) {
                scheduleRelayRouteAutoApply(candidate, attemptsRemaining - 1);
                return;
            }
            forceApplyProxy(candidate);
            Log.i(TAG, "auto-applied the native-verified Telegram relay route after direct recovery stalled");
        }), 5, TimeUnit.SECONDS);
    }

    /** Parses host:port lines or Geonode JSON lists out of a relay feed. */
    private static void collectRelays(String body, boolean socks, List<ColgramProxyChain.Relay> out, boolean countryColumn) {
        if (body == null) return;
        int cap = Math.max(MAX_RELAYS * 3, MAX_L3_HARVEST_RELAYS_PER_PASS * 2);
        String trimmed = body.trim();
        if (trimmed.startsWith("{")) {
            try {
                JSONObject root = new JSONObject(trimmed);
                JSONArray data = root.optJSONArray("data");
                if (data != null) {
                    for (int i = 0; i < data.length(); i++) {
                        JSONObject row = data.optJSONObject(i);
                        if (row == null) continue;
                        String ip = row.optString("ip", "").trim();
                        int port = row.optInt("port", 0);
                        if (port <= 0) {
                            try { port = Integer.parseInt(row.optString("port", "0").trim()); }
                            catch (NumberFormatException ignored) {}
                        }
                        if (port < 1 || port > 65535 || !ColgramProxyPolicy.isPublicHost(ip)) continue;
                        boolean duplicate = false;
                        for (ColgramProxyChain.Relay existing : out) {
                            if (existing.host.equals(ip) && existing.port == port && existing.socks == socks) {
                                duplicate = true;
                                break;
                            }
                        }
                        if (!duplicate) out.add(new ColgramProxyChain.Relay(ip, port, socks));
                        if (out.size() >= cap) return;
                    }
                    if (!out.isEmpty()) return;
                }
            } catch (Throwable ignored) {}
        }
        for (String line : body.split("\\r?\\n")) {
            ColgramProxyPolicy.Endpoint endpoint = ColgramProxyPolicy.parseEndpoint(line, socks ? "socks5" : "http", countryColumn);
            if (endpoint == null) continue;
            boolean duplicate = false;
            for (ColgramProxyChain.Relay existing : out) {
                if (existing.host.equals(endpoint.host) && existing.port == endpoint.port && existing.socks == socks) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) out.add(new ColgramProxyChain.Relay(endpoint.host, endpoint.port, socks));
            if (out.size() >= cap) return;
        }
    }

    private static boolean isLocalRelayRoute(ProxyItem item) {
        return item != null && item.type == 0 && isLoopbackHost(item.address)
                && ColgramProxyChain.isOpen(item.port);
    }

    /** Find an already pooled endpoint without conflating a coincident host/port across types. */
    private static ProxyItem findPoolCandidate(ProxyItem candidate) {
        if (candidate == null) return null;
        synchronized (verifiedPool) {
            for (ProxyItem item : verifiedPool) {
                if (item.equals(candidate)) return item;
            }
        }
        return null;
    }

    /** Replace only a dormant local bridge when its single reserved slot blocks another relay. */
    private static boolean removeDormantRelayRoute() {
        long now = SystemClock.elapsedRealtime();
        synchronized (verifiedPool) {
            for (int i = verifiedPool.size() - 1; i >= 0; i--) {
                ProxyItem old = verifiedPool.get(i);
                if (!isInternalLoopbackEndpoint(old) || old.isLocalDpi()) continue;
                boolean checkedRecently = old.nativeVerified
                        && now - old.lastCheckAt < RECHECK_INTERVAL_MS;
                if (checkedRecently || (old == currentActiveProxy
                        && tgnetConnectionState() == TG_STATE_CONNECTED)) continue;
                verifiedPool.remove(i);
                if (proberCursor > i) proberCursor--;
                return true;
            }
        }
        return false;
    }

    /**
     * Insert one candidate, keeping the pool inside its ceiling.
     *
     * Eviction prefers a node that has already failed over one that has never been probed, so a
     * long list of unverified hosts cannot push out the few that actually work.
     */
    private static boolean addCandidate(ProxyItem item) {
        if (item == null || item.address == null || item.address.isEmpty()) return false;
        if (item.type != 2 && (item.port <= 0 || item.port > 65535
                || ColgramProxyPolicy.normalizeHost(item.address) == null)) return false;
        // Remembered before the pool checks, so an endpoint rejected here is remembered too: a
        // candidate the app fetched and then dropped for capacity is not a proxy the user chose
        // either, and findSavedProxy() has to be able to tell the two apart.
        rememberHarvested(item.address, item.port);
        if (isLoopbackHost(item.address) && !item.isLocalDpi() && !isLocalRelayRoute(item)) {
            Log.i(TAG, "ignoring external loopback proxy candidate");
            return false;
        }
        synchronized (verifiedPool) {
            if (containsProxy(item)) return false;
            int limit = item.type == 1 ? MAX_MTPROTO_CANDIDATES
                    : MAX_SOCKS_CANDIDATES + (isLocalRelayRoute(item) ? 1 : 0);
            int sameType = 0;
            for (ProxyItem p : verifiedPool) {
                if (!p.isLocalDpi() && p.type == item.type) sameType++;
            }
            if (sameType >= limit || verifiedPool.size() >= MAX_POOL_SIZE) {
                // Only replace a failed entry of the same transport. The previous generic
                // eviction let two large SOCKS lists wipe out all harvested MTProxies.
                int victim = -1;
                for (int i = 0; i < verifiedPool.size(); i++) {
                    ProxyItem p = verifiedPool.get(i);
                    if (p.type == item.type && p != currentActiveProxy && !isInternalLoopbackEndpoint(p)
                            && !p.nativeProbeInFlight.get() && ColgramProxyPolicy.isReplaceable(
                                    rankingState(p), p.failedVerdicts, MAX_FAILED_VERDICTS)) {
                        victim = i;
                        break;
                    }
                }
                if (victim < 0) return false;
                verifiedPool.remove(victim);
                if (proberCursor > victim) proberCursor--;
            }
            verifiedPool.add(item);
        }
        return true;
    }

    /**
     * Direct, TLS-verified fetch from an explicitly registered public source, never a third-party proxy.
     * Uses DoH resolution + TLS SNI-splitting so Russian 4G TSPU filtering cannot block proxy feeds,
     * with an automatic retry through our own in-process loopback DPI listener (127.0.0.1) if needed.
     */
    private static int dpiBypassFeedBudgetMs() {
        return ColgramDpiBypass.isCellularNetwork() ? 10_000 : 8_500;
    }

    private static String httpGetViaDpiBypassBridge(java.net.URL url, int budgetMs) throws IOException {
        int port = ColgramDpiBypass.activePort();
        if (port <= 0) throw new IOException("Local DPI bypass port unavailable");
        java.net.Proxy localDpi = new java.net.Proxy(java.net.Proxy.Type.SOCKS,
                new InetSocketAddress("127.0.0.1", port));
        int bounded = Math.max(1_200, Math.min(10_000, budgetMs));
        java.net.Proxy domainBridge = ColgramDohResolver.createProtectedConnectProxy(
                ColgramDpiBypass.activeSystemDpiVpn(), localDpi, null, bounded, bounded);
        return httpGetOnce(url, domainBridge, false, bounded);
    }

    private static String httpGet(String sourceUrl) throws IOException {
        java.net.URL url = new java.net.URL(sourceUrl);
        if (!"https".equals(url.getProtocol()) || url.getUserInfo() != null) {
            throw new IOException("expected an HTTPS source");
        }
        final long feedDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(14_000L);
        boolean strictL3 = ColgramDpiBypass.isStrictL3WhitelistDetected();
        boolean manualOrExplicit = manualCatalogScanRequested || isProxySelectionPending();
        ColgramDpiBypass.setCatalogBypassManualMode(manualOrExplicit || strictL3);
        boolean allowBypassBridgeFirst = shouldAllowLocalBypassForCatalogProbe(manualOrExplicit, strictL3);
        boolean v2Connecting = isNetPulseV2()
                && org.colgram.core.net.MasqueH2Engine.getState() == org.colgram.core.net.MasqueH2Engine.State.CONNECTING;
        IOException firstFailure = null;
        if (allowBypassBridgeFirst
                && ColgramDpiBypass.isBound() && !hasSystemVpn(appContext) && !ColgramDpiBypass.isOverlayVpnActive()) {
            try {
                return httpGetViaDpiBypassBridge(url, dpiBypassFeedBudgetMs());
            } catch (IOException ignoredLocal) {
                firstFailure = ignoredLocal;
            }
        }
        if ((v2Connecting || (isNetPulseV2()
                && org.colgram.core.net.MasqueH2Engine.getState() == org.colgram.core.net.MasqueH2Engine.State.CONNECTING))
                && (!manualOrExplicit || ColgramNetworkPolicy.mustForbidDirectClearnet())) {
            throw firstFailure != null ? firstFailure : new IOException("MASQUE engine connecting");
        }
        if (strictL3) {
            List<ColgramProxyChain.Relay> relays = getReachableRelays();
            int triedRelays = 0;
            for (ColgramProxyChain.Relay relay : relays) {
                int remMs = (int) TimeUnit.NANOSECONDS.toMillis(feedDeadlineNanos - System.nanoTime());
                if (remMs < 1_200) break;
                if (relay == null || relay.dead || relay.port <= 0) continue;
                if (relay.username != null && !relay.username.isEmpty()) continue;
                try {
                    java.net.Proxy relayProxy = new java.net.Proxy(
                            relay.socks ? java.net.Proxy.Type.SOCKS : java.net.Proxy.Type.HTTP,
                            new InetSocketAddress(relay.host, relay.port));
                    return httpGetOnce(url, relayProxy, false, Math.min(remMs, 4_500));
                } catch (IOException ignoredRelay) {
                    if (firstFailure == null) firstFailure = ignoredRelay;
                }
                if (++triedRelays >= 2) break;
            }
        }
        int remBeforeSplit = (int) TimeUnit.NANOSECONDS.toMillis(feedDeadlineNanos - System.nanoTime());
        if (remBeforeSplit >= 1_200) {
            try {
                String desyncBody = httpGetViaNativeMultiSplit(url, Math.min(remBeforeSplit, 4_500));
                if (desyncBody != null) return desyncBody;
            } catch (IOException desyncErr) {
                if (firstFailure == null) firstFailure = desyncErr;
            }
        }
        int remBeforeDirect = (int) TimeUnit.NANOSECONDS.toMillis(feedDeadlineNanos - System.nanoTime());
        if (remBeforeDirect >= 1_200) {
            try {
                return httpGetOnce(url, java.net.Proxy.NO_PROXY, true, Math.min(remBeforeDirect, 4_500));
            } catch (IOException directErr) {
                if (firstFailure == null) firstFailure = directErr;
            }
        }
        if (!strictL3) {
            List<ColgramProxyChain.Relay> relays = getReachableRelays();
            int triedRelays = 0;
            for (ColgramProxyChain.Relay relay : relays) {
                int remMs = (int) TimeUnit.NANOSECONDS.toMillis(feedDeadlineNanos - System.nanoTime());
                if (remMs < 1_200) break;
                if (relay == null || relay.dead || relay.port <= 0) continue;
                if (relay.username != null && !relay.username.isEmpty()) continue;
                try {
                    java.net.Proxy relayProxy = new java.net.Proxy(
                            relay.socks ? java.net.Proxy.Type.SOCKS : java.net.Proxy.Type.HTTP,
                            new InetSocketAddress(relay.host, relay.port));
                    return httpGetOnce(url, relayProxy, false, Math.min(remMs, 4_000));
                } catch (IOException ignoredRelay) {
                }
                if (++triedRelays >= 2) break;
            }
        }
        throw firstFailure != null ? firstFailure : new IOException("feed deadline exceeded");
    }

    static boolean shouldUseLoopbackBridgeInL3FastFetch(boolean strictL3, boolean localBound,
                                                        boolean systemVpn, boolean overlayVpn) {
        return !strictL3 && localBound && !systemVpn && !overlayVpn;
    }

    /** Fast cold-start L3 feed fetcher with bounded per-feed connect/read budget (never stalls 6-8s). */
    private static String httpGetL3Fast(String sourceUrl, int budgetMs) throws IOException {
        java.net.URL url = new java.net.URL(sourceUrl);
        if (!"https".equals(url.getProtocol()) || url.getUserInfo() != null) {
            throw new IOException("expected an HTTPS source");
        }
        int bounded = Math.max(1_200, budgetMs);
        final boolean strictL3 = ColgramDpiBypass.isStrictL3WhitelistDetected();
        // CG38 RC3: Never route L3 feed fetches through 127.0.0.1:9876 when strictL3WhitelistDetected
        // is active; dial public relay feeds DIRECTLY (NO_PROXY / native multi-split) first!
        if (!strictL3 && ColgramDpiBypass.isBound() && !hasSystemVpn(appContext) && !ColgramDpiBypass.isOverlayVpnActive()) {
            try {
                return httpGetViaDpiBypassBridge(url, Math.min(bounded, dpiBypassFeedBudgetMs()));
            } catch (IOException ignoredLocal) {}
        }
        if (strictL3) {
            try {
                return httpGetOnce(url, java.net.Proxy.NO_PROXY, false, Math.min(bounded, 3_000));
            } catch (IOException ignoredDirect) {}
        }
        try {
            String desyncBody = httpGetViaNativeMultiSplit(url, bounded);
            if (desyncBody != null) return desyncBody;
        } catch (IOException ignored) {}
        return httpGetOnce(url, java.net.Proxy.NO_PROXY, true, bounded);
    }

    /**
     * Native {@code MODE_MULTI_SPLIT_SNI} + DoH IP fetch so packet-level SNI split bypasses
     * OkHttp's plain-socket limitation ({@code createSocket(Socket, ...)} never opens {@code NativeSocket}).
     */
    private static String httpGetViaNativeMultiSplit(java.net.URL url, int budgetMs) throws IOException {
        final String host = url.getHost();
        if (host == null || host.isEmpty()) return null;
        final int port = url.getPort() > 0 ? url.getPort() : 443;
        final String file = (url.getFile() == null || url.getFile().isEmpty()) ? "/" : url.getFile();
        java.net.InetAddress[] addrs = ColgramConfig.isDohEnabled()
                ? ColgramDohResolver.resolveWithIpv6(host)
                : (ColgramNetworkPolicy.mustForbidSystemDns()
                    ? ColgramDohResolver.resolve(host)
                    : ColgramDohResolver.resolveOrSystem(host));
        if ((addrs == null || addrs.length == 0) && ColgramConfig.isDohEnabled()
                && !ColgramNetworkPolicy.mustForbidSystemDns()) {
            addrs = ColgramDohResolver.resolveOrSystem(host);
        }
        if (addrs == null || addrs.length == 0) return null;

        final boolean allowV6 = ColgramDohResolver.hasGlobalRoutableIpv6() || ColgramConfig.isIpv6BypassEnabled();
        final boolean nativeAvailable = ColgramNativeDesync.isAvailable();
        android.net.VpnService sysVpn = ColgramDpiBypass.activeSystemDpiVpn();
        ColgramNativeDesync.FdProtector fdProt = sysVpn != null ? sysVpn::protect : null;
        ColgramDohResolver.SocketProtector sockProt = sysVpn != null ? sysVpn::protect : null;
        boolean fastMode = budgetMs <= 2_800;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1_200, budgetMs));
        IOException lastErr = null;
        int triedIps = 0;
        int maxIps = 2;
        for (java.net.InetAddress addr : addrs) {
            if (addr == null) continue;
            if (addr instanceof java.net.Inet6Address && !allowV6) continue;
            if (triedIps++ >= maxIps) break;
            String ip = addr.getHostAddress();
            int remainingMs = (int) Math.max(800L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
            if (remainingMs <= 900 && triedIps > 1) break;
            final String sni = host;
            // Bounded 2-mode mini-ladder (2 IPs x 2 modes = max 4 attempts): native MODE_MULTI_SPLIT_SNI -> Java TLS split
            final int[] nativeModes = nativeAvailable
                    ? new int[]{ColgramNativeDesync.MODE_MULTI_SPLIT_SNI, -1}
                    : new int[]{-1};
            for (int mode : nativeModes) {
                int stepRemMs = (int) TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (stepRemMs < 700) break;
                javax.net.ssl.SSLSocket ssl = null;
                Socket base = null;
                try {
                    if (mode >= 0) {
                        int cTimeout = Math.min(stepRemMs, fastMode ? 1_600 : 2_500);
                        ColgramNativeDesync.NativeSocket ns;
                        try {
                            ns = ColgramNativeDesync.connect(ip, port, cTimeout, 0, 0, fdProt);
                        } catch (IOException | RuntimeException protErr) {
                            if (fdProt == null) throw protErr;
                            Log.w(TAG, "feed native protected connect failed on self-excluded app; retrying unprotected");
                            ns = ColgramNativeDesync.connect(ip, port, cTimeout, 0, 0, null);
                        }
                        base = ColgramNativeDesync.wrapForFirstTlsHello(
                                ns, mode, 0,
                                true, true, ColgramDpiBypass.isCellularNetwork(), 0);
                        javax.net.ssl.SSLSocketFactory sf = ColgramNativeDesync.createEngineSslSocketFactory();
                        ssl = (javax.net.ssl.SSLSocket) sf.createSocket(base, sni, port, true);
                    } else {
                        ColgramDohResolver.SocketProtector softSockProt = sockProt != null
                                ? s -> {
                                    if (!sockProt.protect(s)) {
                                        Log.w(TAG, "feed Java protect(Socket) returned false on self-excluded app; continuing");
                                    }
                                    return true;
                                } : null;
                        javax.net.ssl.SSLSocketFactory sf =
                                ColgramDohResolver.createSniFragmentingFactory(ip, sni, softSockProt);
                        ssl = (javax.net.ssl.SSLSocket) sf.createSocket(ip, port);
                    }
                    try {
                        javax.net.ssl.SSLParameters params = ssl.getSSLParameters();
                        params.setServerNames(Collections.<javax.net.ssl.SNIServerName>singletonList(
                                new javax.net.ssl.SNIHostName(sni)));
                        ssl.setSSLParameters(params);
                    } catch (Throwable ignored) {}
                    ssl.setTcpNoDelay(true);
                    ssl.setSoTimeout(Math.max(800, Math.min(stepRemMs, fastMode ? 1_800 : 2_800)));
                    ssl.startHandshake();
                    if (!javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.getSession())) {
                        throw new IOException("TLS hostname mismatch for " + host);
                    }
                    java.io.OutputStream out = ssl.getOutputStream();
                    String req = "GET " + file + " HTTP/1.1\r\n"
                            + "Host: " + host + "\r\n"
                            + "User-Agent: " + ColgramSessionHygiene.getStableAndroidWebUa() + "\r\n"
                            + "Accept-Encoding: gzip\r\n"
                            + "Connection: close\r\n\r\n";
                    out.write(req.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                    out.flush();
                    java.io.InputStream in = ssl.getInputStream();
                    return readHttpResponseBodyBounded(in, SOURCE_MAX_BYTES, deadline);
                } catch (IOException io) {
                    lastErr = io;
                } catch (Throwable t) {
                    lastErr = new IOException(t.getMessage(), t);
                } finally {
                    if (ssl != null) try { ssl.close(); } catch (Throwable ignored) {}
                    if (base != null) try { base.close(); } catch (Throwable ignored) {}
                }
            }
        }
        if (lastErr != null) throw lastErr;
        return null;
    }

    private static String readHttpResponseBodyBounded(java.io.InputStream in, int maxBytes, long deadlineNanos)
            throws IOException {
        java.io.ByteArrayOutputStream hdr = new java.io.ByteArrayOutputStream(512);
        int window = 0;
        while (hdr.size() < 16384) {
            if (System.nanoTime() > deadlineNanos) throw new IOException("feed HTTP header timeout");
            int b = in.read();
            if (b < 0) throw new IOException("unexpected EOF in HTTP headers");
            hdr.write(b);
            window = (window << 8) | (b & 0xff);
            if (window == 0x0d0a0d0a) break;
        }
        String headerText = hdr.toString(java.nio.charset.StandardCharsets.ISO_8859_1.name());
        String[] lines = headerText.split("\r\n");
        if (lines.length == 0) throw new IOException("empty HTTP status");
        String[] statusParts = lines[0].split(" ");
        int status = -1;
        if (statusParts.length >= 2) {
            try { status = Integer.parseInt(statusParts[1]); } catch (NumberFormatException ignored) {}
        }
        if (status < 200 || status >= 300) throw new IOException("HTTP " + status);
        boolean chunked = false;
        boolean gzip = false;
        long contentLength = -1L;
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon <= 0) continue;
            String name = lines[i].substring(0, colon).trim().toLowerCase(java.util.Locale.US);
            String val = lines[i].substring(colon + 1).trim();
            if ("transfer-encoding".equals(name) && val.toLowerCase(java.util.Locale.US).contains("chunked")) {
                chunked = true;
            } else if ("content-encoding".equals(name) && val.toLowerCase(java.util.Locale.US).contains("gzip")) {
                gzip = true;
            } else if ("content-length".equals(name)) {
                try { contentLength = Long.parseLong(val); } catch (NumberFormatException ignored) {}
            }
        }
        if (contentLength > maxBytes) throw new IOException("feed exceeds byte budget");
        if (!chunked) {
            if (gzip) {
                try (java.util.zip.GZIPInputStream gz = new java.util.zip.GZIPInputStream(in)) {
                    return ColgramProxyPolicy.readBounded(gz, maxBytes, deadlineNanos);
                }
            }
            return ColgramProxyPolicy.readBounded(in, maxBytes, deadlineNanos);
        }
        java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream(4096);
        byte[] buf = new byte[4096];
        while (true) {
            String sizeLine = readAsciiLine(in, deadlineNanos);
            if (sizeLine == null) break;
            int semi = sizeLine.indexOf(';');
            if (semi >= 0) sizeLine = sizeLine.substring(0, semi);
            sizeLine = sizeLine.trim();
            if (sizeLine.isEmpty()) continue;
            int chunkLen;
            try {
                chunkLen = Integer.parseInt(sizeLine, 16);
            } catch (NumberFormatException nfe) {
                throw new IOException("invalid chunk header");
            }
            if (chunkLen == 0) break;
            if (body.size() + chunkLen > maxBytes) throw new IOException("feed exceeds byte budget");
            int rem = chunkLen;
            while (rem > 0) {
                if (System.nanoTime() > deadlineNanos) throw new IOException("feed body timeout");
                int n = in.read(buf, 0, Math.min(rem, buf.length));
                if (n < 0) throw new IOException("truncated HTTP chunk");
                body.write(buf, 0, n);
                rem -= n;
            }
            readAsciiLine(in, deadlineNanos);
        }
        return decodeFeedBytesMaybeGzip(body.toByteArray(), gzip, maxBytes);
    }

    static String decodeFeedBytesMaybeGzip(byte[] raw, boolean isGzip, int maxBytes) throws IOException {
        if (raw == null || raw.length == 0) return "";
        if (!isGzip) {
            if (raw.length > maxBytes) throw new IOException("feed exceeds byte budget");
            return new String(raw, java.nio.charset.StandardCharsets.UTF_8);
        }
        try (java.util.zip.GZIPInputStream gz = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(raw));
             java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(Math.min(maxBytes, Math.max(256, raw.length * 4)))) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = gz.read(buf)) != -1) {
                if (n > maxBytes - out.size()) throw new IOException("feed exceeds byte budget");
                out.write(buf, 0, n);
            }
            return out.toString(java.nio.charset.StandardCharsets.UTF_8.name());
        }
    }

    private static String readAsciiLine(java.io.InputStream in, long deadlineNanos) throws IOException {
        java.io.ByteArrayOutputStream line = new java.io.ByteArrayOutputStream(64);
        while (line.size() < 4096) {
            if (System.nanoTime() > deadlineNanos) throw new IOException("feed timeout");
            int b = in.read();
            if (b < 0) return line.size() == 0 ? null : line.toString("US-ASCII");
            if (b == '\n') {
                byte[] raw = line.toByteArray();
                int len = (raw.length > 0 && raw[raw.length - 1] == '\r') ? raw.length - 1 : raw.length;
                return new String(raw, 0, len, java.nio.charset.StandardCharsets.US_ASCII);
            }
            line.write(b);
        }
        throw new IOException("HTTP line too long");
    }

    private static String httpGetOnce(java.net.URL url, java.net.Proxy proxy,
                                      boolean useSniSplit, int budgetMs) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1_200, budgetMs));
        final String host = url.getHost();
        final boolean isSocksProxy = proxy != null && proxy.type() == java.net.Proxy.Type.SOCKS;
        final boolean hasNonDirectProxy = proxy != null && proxy.type() != java.net.Proxy.Type.DIRECT;
        java.net.URL targetUrl = url;
        String pinnedIp = null;
        // Preserve domain routing (ATYP=3) for SOCKS5 and HTTP-bridge proxy paths; use DoH IP pinning only on direct paths.
        if (!isSocksProxy && ColgramConfig.isDohEnabled() && !hasNonDirectProxy && !ColgramDohResolver.isIpLiteral(host)) {
            java.net.InetAddress resolved = ColgramDohResolver.resolveOrNull(host);
            if (!(resolved instanceof java.net.Inet4Address)) {
                java.net.InetAddress[] all = ColgramDohResolver.resolve(host);
                if (all != null) {
                    for (java.net.InetAddress a : all) {
                        if (a instanceof java.net.Inet4Address) {
                            resolved = a;
                            break;
                        }
                    }
                }
            }
            if (resolved instanceof java.net.Inet4Address) {
                pinnedIp = resolved.getHostAddress();
                String file = url.getFile();
                if (file == null || file.isEmpty()) file = "/";
                targetUrl = new java.net.URL("https", pinnedIp, url.getPort() > 0 ? url.getPort() : 443, file);
            } else if (proxy == java.net.Proxy.NO_PROXY && ColgramDpiBypass.isStrictL3WhitelistDetected()) {
                // Allow system DNS fallback for non-Telegram public relay feeds on strict-L3 carriers
                // (e.g. jsdelivr/openproxylist/proxyscrape) while never trusting carrier DNS for Telegram.
                String lowerHost = host.toLowerCase(java.util.Locale.ROOT);
                if (lowerHost.contains("telegram") || lowerHost.endsWith(".t.me")) {
                    throw new IOException("DoH unresolved on strict-L3 network for " + host);
                }
            }
        }
        try {
            javax.net.ssl.HttpsURLConnection connection =
                    (javax.net.ssl.HttpsURLConnection) targetUrl.openConnection(proxy);
            final SourceBatch activeFeedBatch = CURRENT_SOURCE_BATCH.get();
            if (activeFeedBatch != null) {
                activeFeedBatch.activeConnections.add(connection);
            }
            try {
                connection.setInstanceFollowRedirects(false);
                int timeoutFloorMs = budgetMs <= 2_800 ? 1_200 : 4_500;
                int timeoutMs = Math.max(timeoutFloorMs, Math.min(budgetMs, 10_000));
                connection.setConnectTimeout(timeoutMs);
                connection.setReadTimeout(timeoutMs);
                connection.setRequestProperty("Host", host);
                connection.setRequestProperty("User-Agent", ColgramSessionHygiene.getStableAndroidWebUa());
                connection.setRequestProperty("Accept-Encoding", "gzip");
                connection.setRequestProperty("Connection", "close");
                if (useSniSplit) {
                    try {
                        connection.setSSLSocketFactory(ColgramDohResolver.createSniFragmentingFactory(pinnedIp, host, null));
                    } catch (Exception ignored) {
                    }
                } else if (isSocksProxy || pinnedIp != null) {
                    try {
                        connection.setSSLSocketFactory(ColgramDohResolver.createSniOverrideFactory(host, proxy));
                    } catch (Exception ignored) {
                    }
                } else if (proxy == java.net.Proxy.NO_PROXY) {
                    final android.net.VpnService sysVpn = ColgramDpiBypass.activeSystemDpiVpn();
                    if (sysVpn != null) {
                        final javax.net.ssl.SSLSocketFactory baseFactory = connection.getSSLSocketFactory();
                        connection.setSSLSocketFactory(new javax.net.ssl.SSLSocketFactory() {
                            private Socket protectSock(Socket s) {
                                if (s != null && !s.isConnected() && !sysVpn.protect(s)) {
                                    Log.w(TAG, "httpGetOnce protect(Socket) returned false on self-excluded app; continuing");
                                }
                                return s;
                            }
                            @Override public String[] getDefaultCipherSuites() { return baseFactory.getDefaultCipherSuites(); }
                            @Override public String[] getSupportedCipherSuites() { return baseFactory.getSupportedCipherSuites(); }
                            @Override public Socket createSocket() throws IOException { return protectSock(baseFactory.createSocket()); }
                            @Override public Socket createSocket(Socket s, String h, int p, boolean autoClose) throws IOException {
                                // Never call VpnService.protect() on an already-connected wrapped socket.
                                return baseFactory.createSocket(s, h, p, autoClose);
                            }
                            @Override public Socket createSocket(String h, int p) throws IOException { return protectSock(baseFactory.createSocket(h, p)); }
                            @Override public Socket createSocket(String h, int p, java.net.InetAddress la, int lp) throws IOException {
                                return protectSock(baseFactory.createSocket(h, p, la, lp));
                            }
                            @Override public Socket createSocket(java.net.InetAddress h, int p) throws IOException { return protectSock(baseFactory.createSocket(h, p)); }
                            @Override public Socket createSocket(java.net.InetAddress a, int p, java.net.InetAddress la, int lp) throws IOException {
                                return protectSock(baseFactory.createSocket(a, p, la, lp));
                            }
                        });
                    }
                }
                if (pinnedIp != null) {
                    connection.setHostnameVerifier((ignoredHost, session) ->
                            javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier().verify(host, session));
                }
                int status = connection.getResponseCode();
                if (status < 200 || status >= 300) throw new IOException("HTTP " + status);
                if (connection.getContentLengthLong() > SOURCE_MAX_BYTES) throw new IOException("feed exceeds byte budget");
                String ce = connection.getContentEncoding();
                boolean isGzip = ce != null && ce.toLowerCase(java.util.Locale.US).contains("gzip");
                try (java.io.InputStream bodyIn = isGzip
                        ? new java.util.zip.GZIPInputStream(connection.getInputStream())
                        : connection.getInputStream()) {
                    return ColgramProxyPolicy.readBounded(bodyIn, SOURCE_MAX_BYTES, deadline);
                }
            } finally {
                if (activeFeedBatch != null) {
                    activeFeedBatch.activeConnections.remove(connection);
                }
                connection.disconnect();
            }
        } catch (IOException socksOrDnsFailure) {
            if (!isSocksProxy) throw socksOrDnsFailure;
            int timeoutMs = Math.max(2_500, Math.min(budgetMs, 10_000));
            java.net.Proxy domainBridge = ColgramDohResolver.createProtectedConnectProxy(
                    ColgramDpiBypass.activeSystemDpiVpn(), proxy, null, timeoutMs, timeoutMs);
            return httpGetOnce(url, domainBridge, false, budgetMs);
        }
    }

    private static final Pattern PROXY_LINK_LIST_RE = Pattern.compile(
            "(?:tg://|https?://t\\.me/|https?://telegram\\.me/)(proxy|socks)\\?[^\\s\"'<>]+",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern BARE_PROXY_PARAM_RE = Pattern.compile(
            "server=([^&\\s]+)&port=(\\d+)&secret=([^&\\s]+)");

    /** t.me/proxy and tg://socks links, in any parameter order. Web endpoints remain manual. */
    private static int fetchProxiesLinkList(String sourceUrl, String body, int limit) {
        List<ProxyItem> candidates = new ArrayList<>();
        if (body == null || body.isEmpty()) return 0;
        Matcher link = PROXY_LINK_LIST_RE.matcher(body);
        while (link.find()) {
            ProxyItem candidate = proxyFromLink(link.group().replace("&#38;", "&").replace("&amp;", "&"), link.group(1));
            if (candidate != null) candidates.add(candidate);
        }
        if (candidates.isEmpty()) {
            Matcher bare = BARE_PROXY_PARAM_RE.matcher(body);
            while (bare.find()) {
                ProxyItem candidate = proxyFromLink("tg://proxy?" + bare.group(), "proxy");
                if (candidate != null) candidates.add(candidate);
            }
        }
        return selectFeedWindow(candidates, limit);
    }

    private static ProxyItem proxyFromLink(String url, String kind) {
        String server = param(url, "server");
        if (server == null) return null;
        server = server.replaceAll("\\.$", "");
        if (!ColgramProxyPolicy.isPublicHost(server)) return null;
        int port;
        try { port = Integer.parseInt(param(url, "port")); }
        catch (RuntimeException invalid) { return null; }
        if (port < 1 || port > 65535) return null;
        boolean socks = kind.equalsIgnoreCase("socks");
        String secret = ColgramMtprotoSecrets.canonicalHex(param(url, "secret"));
        return !socks && secret == null ? null : new ProxyItem(server, port, socks ? "" : secret, socks ? 0 : 1);
    }

    private static String param(String url, String name) {
        int q = url.indexOf('?');
        if (q < 0) return null;
        for (String pair : url.substring(q + 1).split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            if (pair.substring(0, eq).equalsIgnoreCase(name)) return pair.substring(eq + 1);
        }
        return null;
    }

    /** Public SOCKS5 host:port or Geonode JSON lists are only candidate input, not verified routes. */
    private static int fetchSocksList(String sourceUrl, String body, int limit) {
        if (body == null || body.isEmpty()) return 0;
        List<ProxyItem> candidates = new ArrayList<>();
        String trimmed = body.trim();
        if (trimmed.startsWith("{")) {
            try {
                JSONObject root = new JSONObject(trimmed);
                JSONArray data = root.optJSONArray("data");
                if (data != null) {
                    for (int i = 0; i < data.length(); i++) {
                        JSONObject row = data.optJSONObject(i);
                        if (row == null) continue;
                        String ip = row.optString("ip", "").trim();
                        int port = row.optInt("port", 0);
                        if (port <= 0) {
                            try { port = Integer.parseInt(row.optString("port", "0").trim()); }
                            catch (NumberFormatException ignored) {}
                        }
                        if (port >= 1 && port <= 65535 && ColgramProxyPolicy.isPublicHost(ip)) {
                            candidates.add(new ProxyItem(ip, port, "", 0));
                        }
                    }
                    if (!candidates.isEmpty()) return selectFeedWindow(candidates, limit);
                }
            } catch (Exception ignored) {}
        }
        for (String line : body.split("\\r?\\n")) {
            ColgramProxyPolicy.Endpoint endpoint = ColgramProxyPolicy.parseEndpoint(line, "socks5",
                    sourceUrl.contains("/zloi-user/hideip.me/"));
            if (endpoint != null && ColgramProxyPolicy.isPublicHost(endpoint.host))
                candidates.add(new ProxyItem(endpoint.host, endpoint.port, "", 0));
        }
        return selectFeedWindow(candidates, limit);
    }

    private static int fetchProxiesJson(String sourceUrl, String body, int limit) {
        if (body == null || body.isEmpty()) return 0;
        List<ProxyItem> candidates = new ArrayList<>();
        try {
            JSONArray arr;
            try { arr = new JSONArray(body); }
            catch (Exception notArray) { arr = new JSONObject(body).optJSONArray("proxies"); }
            if (arr == null) return 0;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.optJSONObject(i);
                if (obj == null) continue;
                String server = obj.optString("server", obj.optString("host", ""));
                int port = obj.optInt("port", 0);
                String secret = ColgramMtprotoSecrets.canonicalHex(obj.optString("secret", ""));
                if (!ColgramProxyPolicy.isPublicHost(server) || port < 1 || port > 65535) continue;
                if (secret != null) candidates.add(new ProxyItem(server, port, secret, 1));
                else if (obj.optString("type", "").equalsIgnoreCase("socks5"))
                    candidates.add(new ProxyItem(server, port, "", 0));
            }
        } catch (Exception invalid) { Log.w(TAG, "Invalid proxy feed format: " + sourceUrl); }
        return selectFeedWindow(candidates, limit);
    }

    private static boolean addFeedCandidate(ProxyItem candidate) {
        return !Thread.currentThread().isInterrupted()
                && ColgramProxyPolicy.isPublicHost(candidate.address)
                && addCandidate(candidate);
    }

    /** TCP reachability of a relay, for callers that must pick a transport. */
    public static int probeTcp(String host, int port, int timeoutMs) {
        return testProxy(host, port, timeoutMs);
    }

    /**
     * Protocol-validates a candidate L3 relay so auth-walled, HTTP-blockpage, or silent TCP ports
     * never poison {@link #relayPool}: SOCKS5 relays must accept a no-auth greeting
     * ({@code 05 01 00 -> 05 00}), and HTTP CONNECT relays must grant a {@code 2xx} tunnel to
     * {@code kws2.web.telegram.org:443} via segmented headers.
     */
    static int probeRelayProtocol(ColgramProxyChain.Relay relay, int timeoutMs) {
        if (relay == null || relay.host == null || relay.host.isEmpty() || relay.port <= 0) return -1;
        int effTimeout = Math.max(400, timeoutMs);
        long start = System.currentTimeMillis();
        try (Socket socket = new Socket(java.net.Proxy.NO_PROXY)) {
            socket.setTcpNoDelay(true);
            android.net.VpnService sysVpn = ColgramDpiBypass.activeSystemDpiVpn();
            if (sysVpn != null && !sysVpn.protect(socket)) return -1;
            java.net.InetAddress targetAddr = ColgramDohResolver.isIpLiteral(relay.host)
                    ? java.net.InetAddress.getByName(relay.host)
                    : (sysVpn != null
                        ? ColgramDohResolver.resolveProtected(relay.host, sysVpn::protect, sysVpn::protect)
                        : (ColgramNetworkPolicy.mustForbidSystemDns()
                            ? ColgramDohResolver.resolveOrNull(relay.host)
                            : java.net.InetAddress.getByName(relay.host)));
            if (targetAddr == null && sysVpn == null && !ColgramNetworkPolicy.mustForbidSystemDns()) {
                targetAddr = java.net.InetAddress.getByName(relay.host);
            }
            if (targetAddr == null) return -1;
            socket.connect(new InetSocketAddress(targetAddr, relay.port), effTimeout);
            int remaining = (int) Math.max(300L, effTimeout - Math.max(0L, System.currentTimeMillis() - start));
            socket.setSoTimeout(remaining);
            java.io.OutputStream out = socket.getOutputStream();
            java.io.InputStream in = socket.getInputStream();
            if (relay.socks) {
                out.write(new byte[]{5, 1, 0});
                out.flush();
                int ver = ColgramSocks5Codec.readByte(in);
                int method = ColgramSocks5Codec.readByte(in);
                if (ver != 5 || method != 0) return -1;
                if (!ColgramSocks5Codec.requestDomainConnectAfterAuth(
                        out, in, "kws2.web.telegram.org", 443)) {
                    return -1;
                }
            } else {
                ColgramSocks5Codec.writeHttpConnectSegmented(
                        out, "kws2.web.telegram.org", 443, relay.username, relay.password);
                if (!readHttpConnect2xxResponse(in)) return -1;
            }
            return Math.max(1, (int) (System.currentTimeMillis() - start));
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static boolean readHttpConnect2xxResponse(java.io.InputStream in) throws IOException {
        String status = readAsciiLineBounded(in, 4096);
        if (status == null || !status.regionMatches(true, 0, "HTTP/", 0, 5)) return false;
        int space = status.indexOf(' ');
        if (space < 0 || space + 4 > status.length()) return false;
        char c0 = status.charAt(space + 1);
        char c1 = status.charAt(space + 2);
        char c2 = status.charAt(space + 3);
        if (c0 != '2' || c1 < '0' || c1 > '9' || c2 < '0' || c2 > '9') return false;
        if (space + 4 < status.length() && status.charAt(space + 4) != ' ') return false;
        for (int i = 0; i < 64; i++) {
            String header = readAsciiLineBounded(in, 4096);
            if (header == null) return false;
            if (header.isEmpty()) return true;
        }
        return false;
    }

    private static String readAsciiLineBounded(java.io.InputStream in, int maxLen) throws IOException {
        StringBuilder line = new StringBuilder(64);
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') {
                int len = line.length();
                if (len > 0 && line.charAt(len - 1) == '\r') line.setLength(len - 1);
                return line.toString();
            }
            if (line.length() >= maxLen) throw new IOException("HTTP line too long");
            line.append((char) c);
        }
        return line.length() == 0 ? null : line.toString();
    }

    private static int testProxy(String host, int port, int timeoutMs) {
        if (host == null || host.isEmpty() || port <= 0) return -1;
        long start = System.currentTimeMillis();
        try (Socket socket = new Socket(java.net.Proxy.NO_PROXY)) {
            socket.setTcpNoDelay(true);
            boolean loopback = isLoopbackHost(host);
            android.net.VpnService sysVpn = ColgramDpiBypass.activeSystemDpiVpn();
            if (!loopback && sysVpn != null && !sysVpn.protect(socket)) {
                Log.d(TAG, "testProxy protect(Socket) returned false on self-excluded app; continuing");
            }
            java.net.InetAddress targetAddr = null;
            if (loopback || ColgramDohResolver.isIpLiteral(host)) {
                targetAddr = java.net.InetAddress.getByName(host);
            } else if (sysVpn != null) {
                targetAddr = ColgramDohResolver.resolveProtected(host, sysVpn::protect, sysVpn::protect);
            } else if (ColgramNetworkPolicy.mustForbidSystemDns()) {
                targetAddr = ColgramDohResolver.resolveOrNull(host);
            }
            if (targetAddr == null && sysVpn == null && !ColgramConfig.isStrictProxySecurityEnabled()) {
                if (!ColgramNetworkPolicy.mustForbidSystemDns()) {
                    targetAddr = java.net.InetAddress.getByName(host);
                }
            }
            if (targetAddr == null) return -1;
            socket.connect(new InetSocketAddress(targetAddr, port), timeoutMs);
            return (int) (System.currentTimeMillis() - start);
        } catch (Exception e) {
            return -1;
        }
    }

    private static Socket openProxyHopViaLocalBypass(String host, int port, int timeoutMs) throws IOException {
        if (!canUseLocalBypassForProxy(appContext, host) || port < 1 || port > 65535) {
            return null;
        }
        int bypassPort = ColgramDpiBypass.activePort();
        if (bypassPort <= 0 || bypassPort == port || ColgramLocalTcpFront.isActiveFrontPort(port)) {
            return null;
        }
        Socket socket = new Socket(java.net.Proxy.NO_PROXY);
        try {
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress("127.0.0.1", bypassPort), Math.min(1_200, Math.max(400, timeoutMs)));
            socket.setSoTimeout(Math.max(800, timeoutMs));
            java.io.OutputStream out = socket.getOutputStream();
            java.io.InputStream in = socket.getInputStream();
            out.write(new byte[]{0x05, 0x02, ColgramDpiBypass.PROXY_HOP_BYPASS_METHOD, 0x00});
            out.flush();
            int ver = in.read();
            int method = in.read();
            if (ver != 5 || ((byte) method != ColgramDpiBypass.PROXY_HOP_BYPASS_METHOD && method != 0)) {
                socket.close();
                return null;
            }
            String cleanHost = host.trim();
            boolean connected;
            if (ColgramDohResolver.isIpLiteral(cleanHost)) {
                byte[] ip = java.net.InetAddress.getByName(cleanHost).getAddress();
                connected = ColgramSocks5Codec.requestConnect(out, in::read, ip, port);
            } else {
                connected = ColgramSocks5Codec.requestDomainConnectAfterAuth(out, in, cleanHost, port);
            }
            if (!connected) {
                socket.close();
                return null;
            }
            return socket;
        } catch (Throwable failed) {
            try { socket.close(); } catch (Throwable ignored) {}
            return null;
        }
    }

    private static int testProxyViaLocalBypass(String host, int port, int timeoutMs) {
        long start = System.currentTimeMillis();
        try (Socket socket = openProxyHopViaLocalBypass(host, port, timeoutMs)) {
            if (socket == null) return -1;
            return (int) Math.max(1L, System.currentTimeMillis() - start);
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * Apply proxy into Telegram's native layer, SharedPreferences, and SharedConfig.
     */
    /**
     * Open a loopback forwarder when the node itself is unreachable from here but a relay can
     * reach it, and point the item at the local port. Telegram then connects to 127.0.0.1 exactly
     * as it does to WebProxyTransport's WebSocket bridge, and the blocked node carries traffic.
     * A node that answers directly is never chained: the extra hop only costs latency.
     */
    private static void resolveChain(ProxyItem proxy) {
        proxy.chainPort = 0;
        if (isInternalLoopbackEndpoint(proxy) || proxy.type == 2) return;
        if (proxy.type == 1 && proxy.mimicActive) {
            // Re-open the browser-fingerprint front: the port the verdict was measured on is
            // the only endpoint proven to pass the handshake for this node.
            int port = ColgramProxyChain.openMimicFront(proxy.address, proxy.port);
            if (port > 0) {
                proxy.chainPort = port;
                Log.i(TAG, "mimic front re-opened for " + proxy.address + ":" + proxy.port
                        + " at 127.0.0.1:" + port);
                return;
            }
            proxy.mimicActive = false;
        }
        if (proxy.chainRelay == null) return;
        // The background health check selected this relay. Never re-probe a
        // blocked host from a UI route commit while cancellation waits on it.
        int port = ColgramProxyChain.open(proxy.address, proxy.port, proxy.chainRelay);
        if (port > 0) {
            proxy.chainPort = port;
            Log.i(TAG, "chained " + proxy.address + ":" + proxy.port + " through "
                    + proxy.chainRelay + " at 127.0.0.1:" + port);
        } else {
            proxy.chainRelay = null;
        }
    }

    private static volatile long lastApplyAt = 0L;

    public static void forceApplyProxy(ProxyItem proxy) {
        forceApplyProxyChecked(proxy);
    }

    private static boolean forceApplyProxyChecked(ProxyItem proxy) {
        if (proxy == null) return false;
        if (!isInternalLoopbackEndpoint(proxy) && !isFreshProtocolVerified(proxy)) {
            Log.w(TAG, "skipping proxy application without a current Telegram protocol verdict");
            return false;
        }
        // Reset the counters only on the first application of a node, never on a re-apply.
        //
        // Resetting on every application was worse than not resetting at all: the check that decides
        // whether a node works runs *after* this, and the next rotation applies it again before its
        // verdict has been recorded. So a node that never worked was measured, found dead, then had
        // its count cleared by the rotation that reacted to that verdict, and measured again from
        // one. Measured:
        //
        //   18:11:10  native check 173.212.245.154:443 -> dead (1)
        //   18:11:13  native check 217.144.187.230:443  -> dead (1)
        //   ... 100 checks, every one of them the first failure of a node, pool down to 1 entry.
        //
        // A node gets one clean slate, when it enters the pool. After that the count is the only
        // thing standing between a dead entry and a pool that never shrinks.
        if (!proxy.appliedOnce) {
            proxy.appliedOnce = true;
            proxy.failedVerdicts = 0;
            proxy.nativeFailures = 0;
        }
        // A probe/rotation can finish after the user enabled WARP. Never let a background
        // proxy result silently turn their selected VPN off; explicit proxy actions clear WARP
        // in their UI entry point before reaching this method.
        if (isWarpActivelyOwningRoute() && !proxy.isLocalDpi()) {
            Log.i(TAG, "WARP is selected; ignoring background remote proxy application");
            return false;
        }
        long now = SystemClock.elapsedRealtime();
        if (proxy.isLocalDpi() && currentActiveProxy != null && currentActiveProxy.isLocalDpi()
                && currentActiveProxy.effectivePort() == proxy.effectivePort()
                && ColgramDpiBypass.isBound()
                && !isTgnetProxyDetached()) {
            // Permanent fixed loopback 127.0.0.1:9876 is already active: NEVER re-apply
            // setProxySettings and tear down all 5 tgnet DCs ("Обновление..." loop).
            return true;
        }
        if (proxy == currentActiveProxy && now - lastApplyAt < 10000L
                && !(proxy.isLocalDpi() && isTgnetProxyDetached())) {
            // The same node asked for twice inside one grace window. Every alive verdict posts an
            // auto-connect, and re-pushing the proxy tears Telegram's connections down again for
            // no reason - the log used to read "Applying proxy" three times in a second.
            return true;
        }
        Context ctx = appContext;
        if (ctx == null) return false;
        resolveChain(proxy);
        if (!isInternalLoopbackEndpoint(proxy) && !isFreshProtocolVerified(proxy)) return false;
        if (!isInternalLoopbackEndpoint(proxy) && proxy.type != 2 && proxy.chainPort == 0) {
            boolean useBypass = proxy.reachability == ProxyItem.Reachability.VIA_LOCAL_BYPASS
                    && canUseLocalBypassForProxy(ctx, proxy.address);
            try {
                if (proxy.baseFront == null || proxy.baseFront.port() == 0
                        || proxy.baseFront.isViaLocalBypass() != useBypass) {
                    if (proxy.baseFront != null) {
                        proxy.baseFront.close();
                        proxy.baseFront = null;
                    }
                    proxy.baseFront = new ColgramLocalTcpFront(proxy.address, proxy.port, useBypass);
                }
            } catch (Throwable failed) {
                Log.e(TAG, "Could not attach the local base to the selected proxy", failed);
                return false;
            }
        }
        ProxyItem previous = currentActiveProxy;
        if (previous != null && previous != proxy && previous.baseFront != null) {
            previous.baseFront.close(); previous.baseFront = null;
        }
        if (isInternalLoopbackEndpoint(proxy) || proxy == dcRemapItem) {
            // Stop the stock rotator before touching SharedConfig's list. Its background pass
            // can otherwise mutate the same ArrayList while stale localhost entries are pruned.
            disableStockRotation(ctx);
        }
        if (proxy.isLocalDpi()) {
            // Start the grace window: the desync strategy prober needs several connections
            // to find a strategy that gets through, and rotating away before then defeats
            // it (see switchToNextProxy).
            localDpiAppliedAt = SystemClock.elapsedRealtime();
        }
        if (proxy != lastAutoExitProxy) {
            lastAutoExitReachedConnected = false;
        }
        Log.d(TAG, "Applying proxy: " + proxy.address + ":" + proxy.port + " (type=" + proxy.type + ")");

        try {
            // 2. Apply through Telegram's OWN entry point.
            //
            // This used to call native_setProxySettings directly by reflection for every
            // account. That skipped the whole Java-side method, and the Java side is where
            // two things live:
            //
            //   * ProxySettings.Type.WEB support. ConnectionsManager.setProxySettings starts
            //     WebProxyTransport, a local WebSocket-to-TCP bridge, and hands tgnet the
            //     loopback port it bound. A wss:// proxy is the one class of bypass that
            //     survives an IP-level block without a VPN and without a server of your own,
            //     because the traffic looks like ordinary HTTPS to a CDN. Bypassing the Java
            //     method made WEB unreachable from Colgram no matter what the user typed.
            //   * The per-account loop keyed off UserConfig.MAX_ACCOUNT_COUNT rather than our
            //     own constant, so the two paths could not disagree about how many slots exist.
            //
            // Runtime-selected endpoints are deliberately not persisted in step 1. Build the
            // setting from the selected item, not from stale preferences: otherwise the stock
            // method accepts an empty/old setting and silently disables the tunnel.
            boolean appliedThroughStockPath = false;
            boolean appliedThroughNativePath = false;
            ensureTgReflection();
            try {
                Object settings = buildProxySettings(proxy);
                if (settings == null || tgPsIsValid == null
                        || !Boolean.TRUE.equals(tgPsIsValid.invoke(settings))) {
                    throw new IllegalArgumentException("Invalid selected proxy: " + proxy.address);
                }

                if (tgCmSetProxySettings == null) {
                    throw new ClassNotFoundException("ConnectionsManager.setProxySettings unavailable");
                }
                if (proxy.isLocalDpi()) {
                    if (proxy.effectivePort() != lastAppliedLocalDpiPort || isTgnetProxyDetached()) {
                        colgramResetProxySignatureCached();
                    }
                }
                tgCmSetProxySettings.invoke(null, true, settings);
                appliedThroughStockPath = true;
                lastAppliedLocalDpiPort = proxy.isLocalDpi() ? proxy.effectivePort() : -1;
                Log.i(TAG, "proxy applied via ConnectionsManager.setProxySettings (type="
                        + proxy.type + ", " + proxy.address + ")");
                // A tunnel is in place, by his hand or by the notice's button: the "Telegram is
                // unreachable" notice has nothing left to say.
                ColgramBypassNotice.clear(appContext);
            } catch (Throwable t) {
                Log.e(TAG, "stock setProxySettings failed, falling back to native", t);
            }

            if (!appliedThroughStockPath) {
                // Keep the previous behaviour as a last resort so a refactor upstream cannot
                // leave users with no way to set a proxy at all.
                try {
                    if (proxy.type == 2) throw new IllegalStateException("WEB needs WebProxyTransport");
                    if (tgCmNativeSetProxySettings == null) {
                        throw new ClassNotFoundException("native_setProxySettings unavailable");
                    }
                    colgramResetProxySignatureCached();
                    for (int i = 0; i < colgramAccountSlots; i++) {
                        tgCmNativeSetProxySettings.invoke(null, i, proxy.effectiveHost(), proxy.effectivePort(),
                                proxy.user, proxy.password, proxy.secret);
                    }
                    appliedThroughNativePath = true;
                    lastAppliedLocalDpiPort = proxy.isLocalDpi() ? proxy.effectivePort() : -1;
                } catch (Throwable t) {
                    Log.e(TAG, "ConnectionsManager native_setProxySettings error", t);
                }
            }
            if (!appliedThroughStockPath && !appliedThroughNativePath) {
                Log.e(TAG, "selected proxy was not applied: " + proxy.address + ":" + proxy.port);
                return false;
            }
            // 1. Persist proxy settings in SharedPreferences for every account slot.
            //
            // Skipped for the remap: its endpoint is 127.0.0.1 on a port that dies with the
            // process, so writing it into Telegram's own prefs made the next start restore a
            // socket nothing listens on, report it dead, and hold it as "the proxy the user
            // configured". The remap is restored from its own switch instead (see init).
            // Only a proxy he picked himself goes into Telegram's settings. An endpoint chosen by
            // auto-connect or by rotation is runtime state: persisting it made it come back on the
            // next start as "the proxy the user configured", so a build that had once dialled a
            // node for him kept him on that node even after he switched the behaviour off - and
            // the header said "Подключение прокси..." to a proxy he never chose. The local desync
            // listener is skipped for the same reason plus one: writing it flips Telegram's own
            // "Использовать прокси" on, which is what made "обход без прокси" read as a proxy.
            // The bypass is re-applied from its own switch on every start, so it does not need to
            // live in his settings to work.
            // Persist proxy_enabled for EVERY applied route, auto-selected included:
            // the header read "подключен" while the stock switch stayed grey, because the
            // switch reads this key. What the user disables with the switch is the route.
            if (proxy != dcRemapItem && !proxy.isLocalDpi()) {
                // Clear "the user turned this off" in the same breath that turns the route on.
                //
                // Two flags answer the same question and were written by different callers:
                // proxy_enabled is what Telegram's own switch reads, and
                // colgram_proxy_manually_disabled is Colgram's own memory of the switch being
                // tapped off. forceApplyProxy wrote the first and never the second, so a route that
                // came up by itself - the auto-connect the report also complains about - left both
                // on disk at once:
                //
                //   proxy_enabled                      = true
                //   colgram_proxy_manually_disabled    = true
                //
                // A switch that reads "on" over a route whose own manager is told "the user turned
                // this off" is the reported "I switch it off and it turns itself back on": the next
                // pass through init() reads the second flag and decides the user wanted it off, and
                // the rotator applies a node anyway. Whichever writer ran last wins, and nothing on
                // screen can tell you which.
                setUserProxyDisabled(false);
                for (int a = 0; a < colgramAccountSlots; a++) {
                    String prefName = a == 0 ? "mainconfig" : ("mainconfig" + a);
                    SharedPreferences preferences =
                            ctx.getSharedPreferences(prefName, Context.MODE_PRIVATE);
                    // The node itself, never the loopback hop that reaches it: a chained proxy
                    // used to be stored as 127.0.0.1:<ephemeral port>, so the next start restored
                    // a port nothing listens on.
                    preferences.edit()
                            .putBoolean("proxy_enabled", true)
                            .putString("proxy_ip", proxy.address)
                            .putInt("proxy_port", proxy.port)
                            .putString("proxy_user", proxy.user)
                            .putString("proxy_pass", proxy.password)
                            .putString("proxy_secret", proxy.secret)
                            .putInt("proxy_type", proxy.type)
                            .putBoolean("proxy_auto_applied", proxy.autoSelected)
                            .apply();
                }
            }

            currentActiveProxy = proxy;
            lastApplyAt = now;

            // SharedConfig and its ArrayList are owned by Telegram's main thread. Startup and
            // background retry callers must not mutate that list from their worker threads.
            Runnable updateStockState = () -> updateSharedConfigProxyState(proxy);
            if (Looper.myLooper() == Looper.getMainLooper()) updateStockState.run();
            else mainHandler.post(updateStockState);
            mainHandler.post(ColgramProxyManager::notifyProxySettingsChanged);
            return true;

        } catch (Exception e) {
            Log.e(TAG, "forceApplyProxy error", e);
            return false;
        }
    }

    private static final long PROXY_SELECTION_TIMEOUT_MS = 25_000L;
    private static final int MAX_SELECTION_TCP_CHECKS = 140;
    private static final int MAX_SELECTION_GUEST_CHECKS = 32;
    private static final int SELECTION_TCP_TIMEOUT_MS = 1_800;
    private static final int CELLULAR_SELECTION_TCP_TIMEOUT_MS = 2_000;
    private static final int MAX_BACKGROUND_TCP_CHECKS = 120;
    private static final int MAX_CELLULAR_BACKGROUND_TCP_CHECKS = 15;
    private static final int MAX_BACKGROUND_GUEST_CHECKS = 60;
    private static final int MAX_CELLULAR_BACKGROUND_GUEST_CHECKS = 10;
    private static final int AUTO_CATALOG_STOP_TARGET = 5;
    private static final int AUTO_CATALOG_FAST_TARGET = 3;
    private static final int BACKGROUND_PROXY_TARGET_COUNT = 12;
    private static final long BACKGROUND_PROXY_CHECK_WINDOW_MS = 24_000L;
    private static final long MANUAL_CATALOG_CHECK_WINDOW_MS = 25_000L;
    private static final long BACKGROUND_PROXY_GRACE_DRAIN_MS = 6_000L;
    private static final long AUTO_CATALOG_COOLDOWN_WIFI_MS = 10L * 60_000L;
    private static final long AUTO_CATALOG_COOLDOWN_CELLULAR_MS = 20L * 60_000L;
    private static final long AUTO_CATALOG_EMPTY_BACKOFF_WIFI_MS = 60_000L;
    private static final long AUTO_CATALOG_EMPTY_BACKOFF_CELLULAR_MS = 60_000L;
    static final long[] AUTO_CATALOG_EMPTY_BACKOFF_STEPS_MS = {
            30_000L, 60_000L, 180_000L, 300_000L
    };
    private static final long BACKGROUND_PROXY_BUSY_RETRY_MS = 4_000L;
    private static final long BACKGROUND_PROXY_IDLE_MS = 10L * 60_000L;
    private static final long BACKGROUND_PROXY_READY_MS = 10L * 60_000L;
    private static final long BACKGROUND_PROXY_FEED_INTERVAL_MS = 10L * 60_000L;
    private static final long BACKGROUND_PROXY_TCP_RECHECK_MS = 10L * 60_000L;
    private static final long BACKGROUND_PROXY_NEGATIVE_RECHECK_MS = 10L * 60_000L;
    private static final long BACKGROUND_PROXY_POSITIVE_RECHECK_MS = 10L * 60_000L;
    private static final ColgramOperationGate proxySelectionGate = new ColgramOperationGate();
    private static volatile ProxySelection proxySelection;
    private static volatile ProxySelection backgroundProxySelection;
    private static volatile String proxySelectionStatus = "";
    private static volatile String backgroundProxyStatus = "Проверка каталога запланирована";
    private static long backgroundProxyScheduledAt = Long.MAX_VALUE;
    private static final Runnable backgroundProxyRunner = ColgramProxyManager::runBackgroundProxyCheck;
    private static ScheduledCatalogCheck scheduledCatalogCheck;
    private static volatile boolean manualCatalogScanRequested = false;

    private static final class ScheduledCatalogCheck {
        final Runnable completed;
        final Runnable timeout;
        ScheduledCatalogCheck(Runnable completed) {
            this.completed = completed;
            timeout = () -> { if (scheduledCatalogCheck == this) finishScheduledCatalogCheck(true); };
        }
    }

    private static volatile long lastHealthyCatalogCheckAtMs = 0L;
    private static volatile long lastCatalogCycleFinishedAtMs = 0L;
    private static volatile long lastCatalogCycleCooldownMs = 0L;
    private static volatile int autoCatalogEmptyStreak = 0;

    static long computeAutoCatalogCooldownMs(boolean cellular, int selectableCount) {
        return computeAutoCatalogCooldownMs(cellular, selectableCount, autoCatalogEmptyStreak);
    }

    static long computeAutoCatalogCooldownMs(boolean cellular, int selectableCount, int emptyStreak) {
        if (selectableCount <= 0) {
            int idx = Math.max(0, Math.min(emptyStreak, AUTO_CATALOG_EMPTY_BACKOFF_STEPS_MS.length - 1));
            return AUTO_CATALOG_EMPTY_BACKOFF_STEPS_MS[idx];
        }
        return cellular ? AUTO_CATALOG_COOLDOWN_CELLULAR_MS : AUTO_CATALOG_COOLDOWN_WIFI_MS;
    }

    static int backgroundTcpCheckLimit(boolean cellular, boolean manualScan) {
        return (cellular && !manualScan) ? MAX_CELLULAR_BACKGROUND_TCP_CHECKS : MAX_BACKGROUND_TCP_CHECKS;
    }

    static int backgroundGuestCheckLimit(boolean cellular, boolean manualScan) {
        return (cellular && !manualScan) ? MAX_CELLULAR_BACKGROUND_GUEST_CHECKS : MAX_BACKGROUND_GUEST_CHECKS;
    }

    static boolean shouldAllowAutoGuestProbeSpawn(boolean manualScan,
                                                  boolean selectionPending,
                                                  boolean autoProxyEnabled,
                                                  boolean strictL3,
                                                  boolean localDpiBound,
                                                  boolean telegramConnected) {
        if (manualScan || selectionPending || autoProxyEnabled || strictL3) return true;
        return !(localDpiBound && telegramConnected);
    }

    static boolean shouldExtendBackgroundGraceDrain(long nowMs, long deadlineMs, boolean alreadyExtended,
                                                    int guestInFlight, int selectableCount) {
        return !alreadyExtended && nowMs >= deadlineMs && guestInFlight > 0 && selectableCount == 0;
    }

    private static long autoCatalogCooldownMs() {
        return computeAutoCatalogCooldownMs(ColgramDpiBypass.isCellularNetwork(), getSelectableProxies().size());
    }

    private static boolean isInAutoCatalogCooldown() {
        long finishedAt = lastCatalogCycleFinishedAtMs;
        if (finishedAt <= 0L) return false;
        long now = safeClockMs();
        long cooldown = lastCatalogCycleCooldownMs > 0L ? lastCatalogCycleCooldownMs : autoCatalogCooldownMs();
        return now >= finishedAt && (now - finishedAt) < cooldown;
    }

    private static int countFastSelectableProxies(List<ProxyItem> selectable) {
        if (selectable == null || selectable.isEmpty()) return 0;
        int fast = 0;
        for (ProxyItem p : selectable) {
            if (p != null && p.pingMs >= 0 && p.pingMs <= ColgramProxyPolicy.FAST_PING_THRESHOLD_MS) {
                fast++;
            }
        }
        return fast;
    }

    private static boolean hasMetCatalogStopTarget(List<ProxyItem> selectable, int stopTarget) {
        return selectable != null && selectable.size() >= stopTarget
                && countFastSelectableProxies(selectable) >= AUTO_CATALOG_FAST_TARGET;
    }

    private static boolean isL3RelayRescueWorkNeeded() {
        return ColgramDpiBypass.isStrictL3WhitelistDetected()
                && ColgramDpiBypass.isInternalL3RelayRescueAllowed()
                && getReachableRelays().size() < 2;
    }

    static boolean shouldAllowLocalBypassForCatalogProbe(boolean manualOrExplicitSelection, boolean strictL3Whitelist) {
        // Both automatic and manual catalog discovery route through Colgram's dedicated bounded
        // CATALOG_BYPASS_SLOTS lane (4 passive / 8 manual) without requiring System-Wide VPN.
        return true;
    }

    static boolean shouldAllowLocalBypassForCatalogProbe(boolean manualOrExplicitSelection,
                                                         boolean strictL3Whitelist,
                                                         boolean localDpiBound,
                                                         boolean hasSystemVpn,
                                                         boolean overlayVpnActive) {
        return localDpiBound && !hasSystemVpn && !overlayVpnActive
                && shouldAllowLocalBypassForCatalogProbe(manualOrExplicitSelection, strictL3Whitelist);
    }

    private static boolean allowLocalBypassInCurrentCatalogScan() {
        boolean manualOrExplicit = manualCatalogScanRequested || isProxySelectionPending();
        boolean strictL3 = ColgramDpiBypass.isStrictL3WhitelistDetected();
        ColgramDpiBypass.setCatalogBypassManualMode(manualOrExplicit || strictL3);
        return shouldAllowLocalBypassForCatalogProbe(
                manualOrExplicit,
                strictL3,
                ColgramDpiBypass.isBound(),
                hasSystemVpn(appContext),
                ColgramDpiBypass.isOverlayVpnActive());
    }

    static boolean shouldThrottlePassiveCatalogForLiveDpi(boolean manualOrExplicitSelection,
                                                          boolean strictL3Whitelist,
                                                          boolean autoProxyEnabled,
                                                          boolean localDpiBound) {
        return !manualOrExplicitSelection && !strictL3Whitelist && !autoProxyEnabled && localDpiBound;
    }

    private static boolean isPassiveCatalogThrottled() {
        return shouldThrottlePassiveCatalogForLiveDpi(
                manualCatalogScanRequested || isProxySelectionPending(),
                ColgramDpiBypass.isStrictL3WhitelistDetected(),
                ColgramConfig.isAutoProxyEnabled(),
                ColgramDpiBypass.isBound());
    }

    static long passiveCatalogDeferDelayMs(boolean manualOrScheduled,
                                           boolean strictL3Whitelist,
                                           boolean autoProxyEnabled,
                                           boolean localDpiBound,
                                           boolean preLogin,
                                           int tgState,
                                           long connectedSinceMs,
                                           long processStartMs,
                                           long nowMs) {
        if (manualOrScheduled || strictL3Whitelist || autoProxyEnabled || !localDpiBound) {
            return 0L;
        }
        if (tgState == TG_STATE_CONNECTED) {
            long settled = (connectedSinceMs > 0L && nowMs >= connectedSinceMs) ? (nowMs - connectedSinceMs) : 0L;
            if (settled < PASSIVE_CATALOG_SETTLE_AFTER_CONNECT_MS) {
                return Math.max(1_000L, PASSIVE_CATALOG_SETTLE_AFTER_CONNECT_MS - settled);
            }
            return 0L;
        }
        long sinceStart = (processStartMs > 0L && nowMs >= processStartMs) ? (nowMs - processStartMs) : 0L;
        if (preLogin) {
            return sinceStart < PASSIVE_CATALOG_SETTLE_AFTER_CONNECT_MS
                    ? (PASSIVE_CATALOG_SETTLE_AFTER_CONNECT_MS - sinceStart) : 0L;
        }
        if (sinceStart < 45_000L) {
            return 5_000L;
        }
        return 0L;
    }

    private static long computePassiveCatalogSettleWaitMs() {
        long now = safeClockMs();
        int state = tgnetConnectionState();
        if (state == TG_STATE_CONNECTED && tgConnectedSinceElapsedMs == 0L) {
            tgConnectedSinceElapsedMs = now;
        }
        return passiveCatalogDeferDelayMs(
                manualCatalogScanRequested || scheduledCatalogCheck != null || isProxySelectionPending(),
                ColgramDpiBypass.isStrictL3WhitelistDetected(),
                ColgramConfig.isAutoProxyEnabled(),
                ColgramDpiBypass.isBound(),
                explicitPreLogin(),
                state,
                tgConnectedSinceElapsedMs,
                processActivationAtElapsedMs,
                now);
    }

    static boolean catalogDiscoveryNeeded() {
        return ColgramConfig.isBuiltinProxyEnabled()
                && !isInAutoCatalogCooldown()
                && !hasMetCatalogStopTarget(getSelectableProxies(), AUTO_CATALOG_STOP_TARGET);
    }

    private static boolean backgroundRelayOrProxyWorkNeeded(boolean manual) {
        if (manual || manualCatalogScanRequested) return true;
        boolean l3RescueNeeded = isL3RelayRescueWorkNeeded();
        boolean catalogNeeded = catalogDiscoveryNeeded();
        // Passive catalog auto-discovery runs whenever built-in catalog needs verified nodes
        // (even while always-on local DPI works and system-wide VPN is OFF). Auto-switching
        // stays strictly gated behind ColgramConfig.isAutoProxyEnabled().
        if (!catalogNeeded && !ColgramConfig.isAutoProxyEnabled() && !l3RescueNeeded) return false;
        if (scheduledCatalogCheck != null) {
            return catalogNeeded || l3RescueNeeded || ColgramConfig.isAutoProxyEnabled();
        }
        if (!ColgramUiBridge.isAppInForeground()) return false;
        // Hard thermal/battery cooldown after ANY automatic cycle (10m Wi-Fi / 20m cellular),
        // even if fewer than 5 proxies passed — never spin the LTE modem & CPU endlessly!
        if (isInAutoCatalogCooldown() && !l3RescueNeeded) return false;
        if (catalogNeeded) return true;
        if (l3RescueNeeded) return true;
        if (hasMetCatalogStopTarget(getSelectableProxies(), AUTO_CATALOG_STOP_TARGET)) {
            boolean l3Blocked = ColgramDpiBypass.isStrictL3WhitelistDetected();
            if (!l3Blocked || getReachableRelays().size() >= 2) return false;
        }
        boolean l3Blocked = ColgramDpiBypass.isStrictL3WhitelistDetected();
        if (l3Blocked && getReachableRelays().size() < 2) return true;
        if (isTelegramConnected() && (!l3Blocked || getReachableRelays().size() >= 2)) return false;
        if (ColgramDpiBypass.bytesFromTarget() > 0 && !l3Blocked) return false;
        return true;
    }

    static boolean shouldSuppressBackgroundCellularCatalogWork(
            boolean inForeground, boolean manualScan, boolean cellular,
            boolean telegramConnected, boolean localDpiBound,
            boolean strictL3, boolean autoProxyEnabled) {
        return !inForeground && !manualScan && cellular
                && telegramConnected && localDpiBound && !strictL3 && !autoProxyEnabled;
    }

    /**
     * CG37 strict zero-churn gate: while pure direct on-device bypass (127.0.0.1:9876) owns the
     * route and the user has neither opened ProxyListActivity, requested a manual scan, nor opted
     * into automatic external proxies (and strict L3 SYN blackholing is not confirmed), suppress ALL
     * background public MTProxy/SOCKS5 scraping, sweeping, and native proxy-check cycles — even
     * during cold startup, network transitions, or brief Updating windows.
     */
    static boolean shouldSuppressBackgroundCatalogForDirectBypass(
            boolean localDpiActive,
            boolean proxyScreenVisible,
            boolean manualScan,
            boolean autoProxyEnabled,
            boolean strictL3Detected) {
        return localDpiActive && !proxyScreenVisible && !manualScan
                && !autoProxyEnabled && !strictL3Detected;
    }

    private static boolean isBackgroundCatalogSuppressedForDirectBypass() {
        ProxyItem active = currentActiveProxy;
        boolean localActive = ColgramDpiBypass.isBound() && (active == null || active.isLocalDpi());
        return shouldSuppressBackgroundCatalogForDirectBypass(
                localActive,
                isProxyScreenVisible(),
                manualCatalogScanRequested,
                ColgramConfig.isAutoProxyEnabled(),
                ColgramDpiBypass.isStrictL3WhitelistDetected());
    }

    static boolean shouldSuppressPassiveCatalogWorkWhenLocalHealthy(
            boolean localDpiBound,
            boolean telegramConnected,
            boolean proxyScreenVisible,
            boolean manualScan,
            boolean autoProxyEnabled,
            boolean strictL3) {
        return localDpiBound && telegramConnected
                && !proxyScreenVisible && !manualScan
                && !autoProxyEnabled && !strictL3;
    }

    private static boolean isPassiveCatalogWorkSuppressedWhenLocalHealthy() {
        return shouldSuppressPassiveCatalogWorkWhenLocalHealthy(
                ColgramDpiBypass.isBound(),
                isTelegramConnected(),
                isProxyScreenVisible(),
                manualCatalogScanRequested,
                ColgramConfig.isAutoProxyEnabled(),
                ColgramDpiBypass.isStrictL3WhitelistDetected());
    }

    private static boolean isBackgroundCellularCatalogSuppressed() {
        return shouldSuppressBackgroundCellularCatalogWork(
                ColgramUiBridge.isForegroundOrLaunching(),
                manualCatalogScanRequested,
                ColgramDpiBypass.isCellularNetwork(),
                isTelegramConnected(),
                ColgramDpiBypass.isBound(),
                ColgramDpiBypass.isStrictL3WhitelistDetected(),
                ColgramConfig.isAutoProxyEnabled());
    }

    private static boolean hasActiveBackgroundBotOrBroadcast(Context ctx) {
        if (ColgramColemailerEngine.isBackgroundBroadcastActive()) return true;
        if (ctx == null) return false;
        try {
            for (int acc = 0; acc < 5; acc++) {
                String token = ColgramBotSync.getBotToken(ctx, acc);
                if (token != null && !token.isEmpty()) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean catalogChecksAllowed() {
        boolean l3RescueNeeded = isL3RelayRescueWorkNeeded();
        boolean catalogNeeded = catalogDiscoveryNeeded();
        if (!manualCatalogScanRequested && !catalogNeeded
                && !ColgramConfig.isAutoProxyEnabled() && !l3RescueNeeded) {
            return false;
        }
        if (!manualCatalogScanRequested) {
            if (isNetworkOffline() || ColgramPowerGuard.isDeviceIdle(appContext)) return false;
            if (!ColgramUiBridge.isAppInForeground()
                    && !ColgramPowerGuard.isScreenInteractive(appContext)
                    && !hasActiveBackgroundBotOrBroadcast(appContext)) {
                return false;
            }
        }
        if (!ColgramUiBridge.isAppInForeground() && !manualCatalogScanRequested) {
            if (isBackgroundCellularCatalogSuppressed()) return false;
            if (scheduledCatalogCheck == null) return false;
            if (!catalogNeeded && ColgramDpiBypass.isBound()
                    && !ColgramDpiBypass.isStrictL3WhitelistDetected()) {
                return false;
            }
        }
        if (scheduledCatalogCheck != null || manualCatalogScanRequested) return true;
        if (!ColgramUiBridge.isAppInForeground()) return false;
        if (isInAutoCatalogCooldown() && !l3RescueNeeded) return false;
        if (!backgroundRelayOrProxyWorkNeeded(false)) return false;
        if (backgroundProxySelection != null) {
            return !hasMetCatalogStopTarget(getSelectableProxies(), AUTO_CATALOG_STOP_TARGET);
        }
        long now = SystemClock.elapsedRealtime();
        if (currentActiveProxy != null && ColgramDpiBypass.isBound()
                && hasMetCatalogStopTarget(getSelectableProxies(), AUTO_CATALOG_STOP_TARGET)
                && !l3RescueNeeded
                && lastHealthyCatalogCheckAtMs > 0L && (now - lastHealthyCatalogCheckAtMs) < autoCatalogCooldownMs()) {
            return false;
        }
        return true;
    }

    private static void beginScheduledCatalogCheck(Runnable completed) {
        finishScheduledCatalogCheck(true);
        scheduledCatalogCheck = new ScheduledCatalogCheck(completed);
        mainHandler.postDelayed(scheduledCatalogCheck.timeout, BACKGROUND_PROXY_CHECK_WINDOW_MS + 15_000L);
        scheduleBackgroundProxyCheck(0L);
    }

    private static void finishScheduledCatalogCheck(boolean notify) {
        ScheduledCatalogCheck job = scheduledCatalogCheck;
        scheduledCatalogCheck = null;
        if (job == null) return;
        if (mainHandler != null) mainHandler.removeCallbacks(job.timeout);
        if (notify && job.completed != null) job.completed.run();
        if (!ColgramUiBridge.isAppInForeground() && backgroundProxySelection != null) {
            backgroundProxyTick(backgroundProxySelection);
        }
    }

    static void setScheduledCatalogCheckForTest(Runnable completed) {
        scheduledCatalogCheck = completed != null ? new ScheduledCatalogCheck(completed) : null;
    }

    static void finishScheduledCatalogCheckForTest(boolean notify) {
        finishScheduledCatalogCheck(notify);
    }

    public static void cancelScheduledCatalogCheck() {
        mainHandler.post(() -> finishScheduledCatalogCheck(false));
    }

    static final int FAST_WAKE_PROXY_PROBE_TIMEOUT_MS = 1_200;

    private static boolean isCurrentNetworkSlowForProbe() {
        try {
            if (org.colgram.core.net.MasqueH2Engine.getObservedPingRttMs() > 500L) {
                return true;
            }
            if (ColgramTelegramWsBridge.getLastHandshakeRttMs() > 600) {
                return true;
            }
            Context ctx = appContext;
            if (ctx != null) {
                return queryOnlineNetworkState(ctx)[2] != 0;
            }
        } catch (Throwable ignored) {}
        return false;
    }
    private static final AtomicBoolean fastProxyFailoverInFlight = new AtomicBoolean(false);
    private static final java.util.concurrent.atomic.AtomicInteger fastProxyProbeFailures =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static volatile ProxyItem fastProxyProbeFailedFor = null;

    /** Checks whether a remote proxy's local loopback front/chain hop is still alive (0ms check). */
    static boolean isLoopbackFrontAlive(ProxyItem proxy) {
        if (proxy == null) return false;
        if (proxy.baseFront != null) {
            int frontPort = proxy.baseFront.port();
            if (frontPort <= 0 || !ColgramLocalTcpFront.isActiveFrontPort(frontPort)) {
                return false;
            }
        }
        if (proxy.chainPort > 0 && !ColgramProxyChain.isOpen(proxy.chainPort)) {
            return false;
        }
        return true;
    }

    static void setBaseFrontForTest(ProxyItem proxy, ColgramLocalTcpFront front) {
        if (proxy != null) {
            proxy.baseFront = front;
        }
    }

    /**
     * Fast (<=1500ms) active proxy liveness check used on wake/resume/network-available so a
     * built-in/external proxy that died in background fails over cleanly without stalling or
     * false-killing healthy LTE proxies on brief RTT spikes.
     */
    static boolean isActiveRemoteProxyReachableFast(ProxyItem proxy, int timeoutMs) {
        if (proxy == null || proxy.isLocalDpi() || proxy == dcRemapItem) return true;
        if (!isLoopbackFrontAlive(proxy)) return false;
        int clampedMs = Math.max(50, Math.min(1_500, timeoutMs));
        if (proxy.type == 2) {
            if (proxy.address == null || proxy.address.trim().isEmpty()) return false;
            String webAddr = proxy.address.trim();
            if (webAddr.startsWith("wss://")) webAddr = webAddr.substring(6);
            else if (webAddr.startsWith("ws://")) webAddr = webAddr.substring(5);
            else if (webAddr.startsWith("https://")) webAddr = webAddr.substring(8);
            int slash = webAddr.indexOf('/');
            String hostOnly = slash > 0 ? webAddr.substring(0, slash) : webAddr;
            int effectivePort = proxy.port > 0 ? proxy.port : 443;
            int colon = hostOnly.lastIndexOf(':');
            if (colon > 0 && hostOnly.indexOf(']') < colon) {
                try {
                    int parsed = Integer.parseInt(hostOnly.substring(colon + 1));
                    if (parsed > 0 && parsed <= 65535) {
                        effectivePort = parsed;
                        hostOnly = hostOnly.substring(0, colon);
                    }
                } catch (NumberFormatException ignored) {}
            }
            if (hostOnly.isEmpty()) return false;
            return testProxy(hostOnly, effectivePort, clampedMs) >= 0;
        }
        if (proxy.reachability == ProxyItem.Reachability.VIA_LOCAL_BYPASS) {
            if (!ColgramDpiBypass.isBound()) return false;
            if (isNetPulseV2()) {
                try {
                    if (!org.colgram.core.net.MasqueH2Engine.isConnected()) return false;
                } catch (Throwable ignored) {
                    return false;
                }
            }
            int loopbackPort = proxy.baseFront != null && proxy.baseFront.port() > 0
                    ? proxy.baseFront.port()
                    : ColgramDpiBypass.activePort();
            return testProxy("127.0.0.1", loopbackPort, clampedMs) >= 0;
        }
        if (proxy.chainPort > 0) {
            return testProxy("127.0.0.1", proxy.chainPort, clampedMs) >= 0;
        }
        return testProxy(proxy.address, proxy.port, clampedMs) >= 0;
    }

    /**
     * Pure failover target selector: chooses the healthiest verified remote proxy from {@code pool}
     * (excluding {@code deadProxy}), or falls back to the local DPI/WSS bridge ({@code 127.0.0.1:9876})
     * when no verified remote candidate is ready so messaging never drops into a dead state.
     */
    static ProxyItem selectFastFailoverTarget(ProxyItem deadProxy, List<ProxyItem> pool, boolean localBypassUsable) {
        ProxyItem bestRemote = null;
        ProxyItem localDpi = null;
        if (pool != null) {
            for (ProxyItem p : pool) {
                if (p == null) continue;
                if (p.isLocalDpi()) {
                    if (localDpi == null) localDpi = p;
                    continue;
                }
                if (p.equals(deadProxy)) continue;
                if (p.reachability == ProxyItem.Reachability.DEAD) continue;
                if (p.isAvailable && p.nativeVerified && p.tcpMs != -2) {
                    if (bestRemote == null || betterCandidate(p, bestRemote)) {
                        bestRemote = p;
                    }
                }
            }
        }
        if (bestRemote != null) return bestRemote;
        return localBypassUsable ? localDpi : null;
    }

    /**
     * Detects a dead built-in/external proxy on wake, resume, or network change (<=1500ms probe,
     * requiring 2 consecutive failures and skipping while connected with recent RX < 10s) and
     * fails over cleanly (never holding any lock across socket I/O).
     */
    private static void checkAndFailoverActiveProxyFast(final String reason) {
        final ProxyItem active = currentActiveProxy;
        if (active == null || active.isLocalDpi() || active == dcRemapItem) return;
        if (isNetPulseV2() && isInternalLoopbackEndpoint(active)) return;
        if (isWarpActivelyOwningRoute() || isProxySelectionPending()) return;
        if (tgnetConnectionState() == TG_STATE_CONNECTED && ColgramDpiBypass.hasRecentRxWithin(10_000L)) {
            fastProxyProbeFailures.set(0);
            fastProxyProbeFailedFor = null;
            return;
        }
        if (!fastProxyFailoverInFlight.compareAndSet(false, true)) return;
        final int probeTimeoutMs = isCurrentNetworkSlowForProbe() ? 3_000 : FAST_WAKE_PROXY_PROBE_TIMEOUT_MS;
        try {
            if (isActiveRemoteProxyReachableFast(active, probeTimeoutMs)) {
                if (fastProxyProbeFailedFor == active) {
                    fastProxyProbeFailures.set(0);
                    fastProxyProbeFailedFor = null;
                }
                // CG63 RC #5: Under V2, a TCP-reachable saved external proxy can still hang getDifference
                // (TG_STATE_UPDATING with 0 RX or native errors). If Telegram has reported native errors
                // on this external proxy, fail over to the local V2 route rather than deadlocking!
                if (isNetPulseV2() && active.nativeFailures >= 2 && tgnetConnectionState() != TG_STATE_CONNECTED) {
                    fallbackDeadExternalProxyToLocalV2(active, reason + "-native-stall");
                }
                return;
            }
            int fails;
            if (fastProxyProbeFailedFor == active) {
                fails = fastProxyProbeFailures.incrementAndGet();
            } else {
                fastProxyProbeFailedFor = active;
                fastProxyProbeFailures.set(1);
                fails = 1;
            }
            int requiredFails = (!ColgramConfig.isAutoProxyEnabled() && !active.autoSelected) ? 3 : 2;
            if (fails < requiredFails) {
                Log.i(TAG, "active proxy " + active.address + ":" + active.port
                        + " failed " + fails + "/" + requiredFails + " fast probe(s) on " + reason);
                return;
            }
            fastProxyProbeFailures.set(0);
            fastProxyProbeFailedFor = null;
            if (isNetPulseV2()) {
                active.nativeFailures++;
                fallbackDeadExternalProxyToLocalV2(active, reason);
                return;
            }
            Log.w(TAG, "active proxy " + active.address + ":" + active.port
                    + " dead on " + reason + "; failing over");
            active.isAvailable = false;
            active.tcpMs = -2;
            active.nativeFailures++;
            if (active.baseFront != null) {
                try { active.baseFront.close(); } catch (Throwable ignored) {}
                active.baseFront = null;
            }
            final long epoch = ColgramRouteEpoch.snapshot();
            final List<ProxyItem> snapshot = new ArrayList<>(verifiedPool);
            ProxyItem candidate = selectFastFailoverTarget(active, snapshot, !ColgramDpiBypass.wasExplicitlyStopped());
            if (candidate != null && !candidate.isLocalDpi()) {
                if (!isActiveRemoteProxyReachableFast(candidate, probeTimeoutMs)) {
                    candidate.isAvailable = false;
                    candidate.tcpMs = -2;
                    candidate = null;
                }
            }
            final ProxyItem healthyNext = (candidate != null && !candidate.isLocalDpi()) ? candidate : null;
            if (healthyNext != null) {
                healthyNext.autoSelected = true;
                if (mainHandler != null) {
                    mainHandler.post(() -> ColgramRouteEpoch.runIfCurrent(epoch, () -> {
                        if (currentActiveProxy != active || isWarpActivelyOwningRoute()) return;
                        forceApplyProxy(healthyNext);
                        if (currentActiveProxy == healthyNext) {
                            proxySelectionStatus = "Прокси переключён: " + healthyNext;
                        }
                        executor.execute(() -> tgnetSoftResume("fast-proxy-failover:" + reason));
                    }));
                }
                return;
            }
            if (!ColgramDpiBypass.wasExplicitlyStopped() && !ColgramDpiBypass.isBound()) {
                ColgramDpiBypass.restartIfDeadAndWait(250L);
            }
            final Context ctx = appContext;
            if (ctx != null && mainHandler != null) {
                mainHandler.post(() -> ColgramRouteEpoch.runIfCurrent(epoch, () -> {
                    if (currentActiveProxy != active || isWarpActivelyOwningRoute()) return;
                    currentActiveProxy = null;
                    lastAppliedLocalDpiPort = -1;
                    persistProxyEnabledStateAllAccounts(ctx, false);
                    ensureLocalBaseRoute(ctx);
                    proxySelectionStatus = "Прокси недоступен · переключено на локальный обход (WSS/DPI)";
                    notifyProxySettingsChanged();
                    executor.execute(() -> tgnetSoftResume("fast-local-failover:" + reason));
                }));
            }
        } catch (Throwable t) {
            Log.w(TAG, "fast proxy failover error (" + reason + "): " + t.getMessage());
        } finally {
            fastProxyFailoverInFlight.set(false);
        }
    }

    private static volatile long lastBackgroundedAtMs = 0L;
    static final long CONNECTED_QUIET_WAKE_VERIFY_DELAY_MS = 3_500L;
    static final long CONNECTED_QUIET_WAKE_AWAY_MS = 15_000L;
    static final long WAKE_MAIN_DC_PUSH_RX_FRESHNESS_MS = 120_000L;

    static boolean shouldScheduleConnectedQuietWakeVerify(
            int tgState, long awayMs, boolean fromScreenOn, boolean hasRecentMainDcRx15s) {
        return tgState == TG_STATE_CONNECTED
                && (fromScreenOn || awayMs >= CONNECTED_QUIET_WAKE_AWAY_MS)
                && !hasRecentMainDcRx15s;
    }

    static boolean shouldRecoverStaleConnectedOnWake(int tgState, boolean hasRecentMainDcOrPushRx28s) {
        return tgState == TG_STATE_CONNECTED && !hasRecentMainDcOrPushRx28s;
    }

    private static final Runnable postWakeVerifyRunner = () -> {
        if (isNetPulseV2()) return;
        if (!ColgramUiBridge.isAppInForeground() || appContext == null) return;
        if (isWarpActivelyOwningRoute() || hasSystemVpn(appContext)) return;
        int state = tgnetConnectionState();
        if (state == TG_STATE_WAITING_FOR_NETWORK || state < 0) return;
        if (state == TG_STATE_CONNECTED) {
            if (ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(WAKE_MAIN_DC_PUSH_RX_FRESHNESS_MS)) return;
            executor.execute(() -> {
                int curState = tgnetConnectionState();
                if (curState != TG_STATE_CONNECTED
                        || ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(WAKE_MAIN_DC_PUSH_RX_FRESHNESS_MS)) {
                    return;
                }
                if (ColgramWarpMasqueTunnel.isLocalSocksBridgeActive()) {
                    ColgramWarpMasqueTunnel.probeLocalBridgeLivenessOnWakeAsync(1_500L);
                    if (!ColgramWarpMasqueTunnel.isLocalSocksBridgeHealthy()
                            && !ColgramWarpMasqueTunnel.isLocalSocksBridgeOpenAndUnwedged()) {
                        ColgramWarpMasqueTunnel.recycleLocalBridgeCarrierRateLimited("post-wake-connected-unhealthy");
                    }
                }
                boolean[] reapedSilent = new boolean[1];
                boolean[] reapedStalled = new boolean[1];
                int r1 = ColgramDpiBypass.reapSilentWriteDeadSessions(reapedSilent);
                int r2 = ColgramDpiBypass.reapStalledTcpSessions(reapedStalled);
                boolean staleRx = shouldRecoverStaleConnectedOnWake(
                        tgnetConnectionState(),
                        ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(WAKE_MAIN_DC_PUSH_RX_FRESHNESS_MS));
                if (reapedSilent[0] || reapedStalled[0]
                        || (staleRx && tryAcquireWakeRecoveryWindow(safeElapsedRealtime()))) {
                    if (!ColgramConfig.isWarpEnabled()
                            && !ColgramDpiBypass.isOverlayVpnActive()
                            && !ColgramDpiBypass.isStrictL3WhitelistDetected()) {
                        ColgramTelegramWsBridge.racePrewarmMainDcsBlocking(180L);
                    }
                    ColgramDpiBypass.checkIdleMainDcKeepaliveIfNeeded();
                    ColgramDpiBypass.notifyMainDcHealthCallback(true, safeElapsedRealtime());
                    tgnetCheckConnection();
                    triggerMessagesControllerDifferenceRecovery();
                    tgnetSoftResume("post-wake connected-quiet-rx reaped=" + (r1 + r2)
                            + " staleRx=" + staleRx);
                }
            });
            return;
        }
        boolean healthyRx = (state == TG_STATE_UPDATING)
                ? ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(15_000L)
                : ColgramDpiBypass.hasRecentRxWithin(25_000L);
        if (healthyRx) return;
        executor.execute(() -> {
            int curState = tgnetConnectionState();
            if (curState == TG_STATE_CONNECTED || curState == TG_STATE_WAITING_FOR_NETWORK || curState < 0) return;
            if (curState == TG_STATE_UPDATING && ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(15_000L)) return;
            if (curState == TG_STATE_UPDATING) {
                ColgramDpiBypass.reapWedgedUpdatingMainDcSessions(WEDGED_UPDATING_MAIN_DC_SILENT_MS);
            }
            ColgramDpiBypass.reapStaleSessions(25_000L, 120_000L);
            ColgramDpiBypass.clearTransientCooldowns();
            if (!ColgramDpiBypass.wasExplicitlyStopped() && !ColgramDpiBypass.isBound()) {
                ColgramDpiBypass.restartIfDeadAndWait(1_500L);
                mainHandler.post(() -> ensureLocalBaseRoute(appContext));
            }
            checkAndFailoverActiveProxyFast("post-wake");
            if (!ColgramConfig.isWarpEnabled() && !ColgramDpiBypass.isOverlayVpnActive()) {
                ColgramTelegramWsBridge.racePrewarmMainDcsBlocking(180L);
            }
            tgnetSoftResume("post-wake soft-resume state=" + curState);
        });
    };

    /** Pauses heavy background feed scraping while keeping 127.0.0.1:9876 bypass & passive watchdog alive 24/7. */
    public static void onAppBackgrounded() {
        if (isNetPulseV2()) {
            stopV2OverlayWatchdog();
            org.colgram.core.net.MasqueH2Engine.onBackground();
            return;
        }
        lastBackgroundedAtMs = safeClockMs();
        healthyWatchdogTicks = 0;
        if (isBackgroundCellularCatalogSuppressed()) {
            sweepAgain.set(false);
        }
        ColgramTelegramWsBridge.onBackgroundPause();
        ColgramDpiBypass.retuneLiveSocketsKeepalive(ColgramDpiBypass.isScreenInteractiveForKeepalive(), false);
        stopBackgroundFeedScraping();
        if (mainHandler == null) return;
        mainHandler.post(() -> {
            if (ColgramUiBridge.isAppInForeground()) return;
            mainHandler.removeCallbacks(postWakeVerifyRunner);
            stopBackgroundFeedScraping();
            ensureLocalWatchSchedulerRunning();
            backgroundProxyScheduledAt = Long.MAX_VALUE;
            mainHandler.removeCallbacks(backgroundProxyRunner);
            ProxySelection bg = backgroundProxySelection;
            if (bg != null) {
                mainHandler.removeCallbacks(bg.tick);
                backgroundProxySelection = null;
            }
            ColgramGuestProxyProbe.releaseIdleConnection();
            finishScheduledCatalogCheck(true);
        });
    }

    /** Called by ScreenReceiver on ACTION_SCREEN_OFF to shift sockets to eco keepalive immediately. */
    public static void onScreenTurnedOff() {
        if (isNetPulseV2()) {
            stopV2OverlayWatchdog();
            org.colgram.core.net.MasqueH2Engine.onScreenStateChanged(false);
            return;
        }
        ColgramDpiBypass.retuneLiveSocketsKeepalive(false, ColgramUiBridge.isAppInForeground());
        ColgramTelegramWsBridge.onBackgroundPause();
        ensureLocalWatchSchedulerRunning();
    }

    static long computeWakeIdleReapThresholdMs(boolean connected, long awayMs) {
        if (connected) return 0L;
        return awayMs >= 45_000L ? 180_000L : 120_000L;
    }

    /** Called by ScreenReceiver on ACTION_SCREEN_ON to recycle strictly dead/idle carrier sockets without dropping connected sessions. */
    public static void onScreenTurnedOn() {
        if (isNetPulseV2()) {
            lastSystemVpnCheckedAtMs = 0L;
            ensureV2OverlayWatchdogRunning();
            if (appContext != null) {
                final Context ctx = appContext;
                executor.execute(() -> {
                    ColgramWarpTunnel.onForegroundOrWake(ctx);
                    boolean liveExtVpn = reconcileLiveExternalVpnState(ctx, true);
                    if (!liveExtVpn) {
                        org.colgram.core.net.MasqueH2Engine.onScreenStateChanged(true);
                    }
                    reconcileLocalBaseRouteAfterOverlayChange(ctx);
                });
            } else {
                org.colgram.core.net.MasqueH2Engine.onScreenStateChanged(true);
            }
            return;
        }
        final boolean fg = ColgramUiBridge.isAppInForeground();
        ColgramDpiBypass.retuneLiveSocketsKeepalive(true, fg);
        if (mainHandler == null || appContext == null) return;
        ensureLocalWatchSchedulerRunning();
        final boolean sysVpn = ColgramDpiBypass.activeSystemDpiVpn() != null;
        final boolean hasBots = ColgramForegroundService.hasConfiguredBotTokens();
        if (!fg && !sysVpn && !hasBots && !ColgramConfig.isAlwaysBackgroundEnabled()) {
            return;
        }
        executor.execute(() -> {
            ColgramWarpTunnel.onForegroundOrWake(appContext);
            if (ColgramWarpMasqueTunnel.isLocalSocksBridgeActive()) {
                ColgramWarpMasqueTunnel.probeLocalBridgeLivenessOnWakeAsync(2_000L);
            }
            ColgramDpiBypass.clearTransientCooldowns();
            ColgramTelegramWsBridge.clearCooldowns();
            int preState = tgnetConnectionState();
            boolean[] reapedMainDc = new boolean[1];
            boolean[] reapedSilent = new boolean[1];
            ColgramDpiBypass.reapSilentWriteDeadSessions(reapedSilent);
            if (preState == TG_STATE_CONNECTED) {
                // Never reap healthy connected Main-DC sockets on 45s quiet RX; reap only silent-write/stalled sockets.
                ColgramDpiBypass.reapStalledTcpSessions(reapedMainDc);
            } else {
                long disconnectedIdleMs = ColgramDpiBypass.isCellularNetwork() ? 180_000L : 120_000L;
                ColgramDpiBypass.reapStaleSessionsReportMainDc(30_000L, disconnectedIdleMs, reapedMainDc);
            }
            reapedMainDc[0] |= reapedSilent[0];
            if (!ColgramDpiBypass.wasExplicitlyStopped() && !ColgramDpiBypass.isBound()) {
                ColgramDpiBypass.restartIfDeadAndWait(1_500L);
                mainHandler.post(() -> ensureLocalBaseRoute(appContext));
            }
            checkAndFailoverActiveProxyFast("screen-on");
            int state = tgnetConnectionState();
            boolean staleConnectedPushRx = shouldRecoverStaleConnectedOnWake(
                    state,
                    ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(WAKE_MAIN_DC_PUSH_RX_FRESHNESS_MS));
            if (reapedMainDc[0] || (state != TG_STATE_CONNECTED && state != TG_STATE_UPDATING)
                    || (staleConnectedPushRx && tryAcquireWakeRecoveryWindow(safeElapsedRealtime()))) {
                ColgramDpiBypass.clearStaleL3WhitelistIfRecovered();
                if (!ColgramDpiBypass.isStrictL3WhitelistDetected()) {
                    ColgramDpiBypass.resetL3WhitelistCache();
                }
                if (staleConnectedPushRx || reapedMainDc[0]) {
                    if (!ColgramConfig.isWarpEnabled()
                            && !ColgramDpiBypass.isOverlayVpnActive()
                            && !ColgramDpiBypass.isStrictL3WhitelistDetected()) {
                        ColgramTelegramWsBridge.warmMainDcOnScreenOn();
                    }
                    ColgramDpiBypass.checkIdleMainDcKeepaliveIfNeeded();
                    ColgramDpiBypass.notifyMainDcHealthCallback(true, safeElapsedRealtime());
                    tgnetCheckConnection();
                    triggerMessagesControllerDifferenceRecovery();
                }
                tgnetSoftResume("screen turned on state=" + state
                        + " reapedMain=" + reapedMainDc[0]
                        + " stalePushRx=" + staleConnectedPushRx);
            } else if (shouldScheduleConnectedQuietWakeVerify(
                    preState, 0L, true, ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(WAKE_MAIN_DC_PUSH_RX_FRESHNESS_MS))) {
                if (!ColgramConfig.isWarpEnabled()
                        && !ColgramDpiBypass.isOverlayVpnActive()
                        && !ColgramDpiBypass.isStrictL3WhitelistDetected()) {
                    ColgramTelegramWsBridge.warmMainDcOnScreenOn();
                }
                mainHandler.removeCallbacks(postWakeVerifyRunner);
                mainHandler.postDelayed(postWakeVerifyRunner, CONNECTED_QUIET_WAKE_VERIFY_DELAY_MS);
            }
        });
    }

    static boolean shouldResetL3CacheOnForeground(boolean strictL3Detected, long processActivationMs,
                                                  long nowMs, boolean l3ProbeInFlightOrFresh) {
        if (strictL3Detected) return false;
        boolean withinColdStart = processActivationMs > 0L
                && nowMs >= processActivationMs
                && (nowMs - processActivationMs) < 10_000L;
        return !(withinColdStart && l3ProbeInFlightOrFresh);
    }

    /** Resumes foreground discovery without forcing reconnect while already connected/updating. */
    public static void onAppForegrounded() {
        if (isNetPulseV2()) {
            lastSystemVpnCheckedAtMs = 0L;
            ensureV2OverlayWatchdogRunning();
            if (!ColgramWarpTunnel.isUp()
                    && !NetworkCallbackBridge.lastThirdPartyVpnActive
                    && !ColgramDpiBypass.isSubscriptionVpnActive()) {
                try { org.colgram.core.net.MasqueH2Engine.onForeground(); } catch (Throwable ignored) {}
            }
            if (appContext != null) {
                final Context ctx = appContext;
                executor.execute(() -> {
                    ColgramWarpTunnel.onForegroundOrWake(ctx);
                    boolean liveExtVpn = reconcileLiveExternalVpnState(ctx, true);
                    if (!liveExtVpn) {
                        org.colgram.core.net.MasqueH2Engine.onForeground();
                    }
                    reconcileLocalBaseRouteAfterOverlayChange(ctx);
                    if (isExternalRemoteProxyActive()) {
                        checkAndFailoverActiveProxyFast("v2-foreground-resume");
                    }
                });
            }
            return;
        }
        healthyWatchdogTicks = 0;
        // Clear cooldowns synchronously BEFORE LaunchActivity.onResume() triggers native_resumeNetwork().
        ColgramDpiBypass.clearTransientCooldowns();
        ColgramTelegramWsBridge.clearCooldowns();
        ColgramDpiBypass.retuneLiveSocketsKeepalive(ColgramDpiBypass.isScreenInteractiveForKeepalive(), true);
        if (mainHandler == null || appContext == null) return;
        final long bgAt = lastBackgroundedAtMs;
        final long now = safeClockMs();
        final long awayMs = (bgAt > 0L && now >= bgAt) ? (now - bgAt) : 0L;
        mainHandler.post(() -> {
            if (!ColgramUiBridge.isAppInForeground()) return;
            ColgramDpiBypass.retuneLiveSocketsKeepalive(ColgramDpiBypass.isScreenInteractiveForKeepalive(), true);
            ensureLocalWatchSchedulerRunning();
            ensurePeriodicSchedulersRunning();
            localRouteUnavailableUntil = 0L;
            mainHandler.removeCallbacks(postWakeVerifyRunner);
            executor.execute(() -> {
                ColgramWarpTunnel.onForegroundOrWake(appContext);
                ColgramWarpMasqueTunnel.resetLocalBridgeFailStreak("foreground-resume");
                if (ColgramWarpMasqueTunnel.isLocalSocksBridgeActive()) {
                    ColgramWarpMasqueTunnel.probeLocalBridgeLivenessOnWakeAsync(2_000L);
                }
                ColgramTelegramWsBridge.onForegroundResume();
                int preState = tgnetConnectionState();
                boolean[] reapedMainDc = new boolean[1];
                boolean[] reapedSilent = new boolean[1];
                ColgramDpiBypass.reapSilentWriteDeadSessions(reapedSilent);
                if (preState != TG_STATE_CONNECTED) {
                    long idleReapMs = computeWakeIdleReapThresholdMs(false, awayMs);
                    long disconnectedIdleMs = awayMs >= 45_000L ? Math.max(180_000L, idleReapMs) : 120_000L;
                    ColgramDpiBypass.reapStaleSessionsReportMainDc(30_000L, disconnectedIdleMs, reapedMainDc);
                } else {
                    // Never reap healthy connected Main-DC sockets on 45s quiet RX; reap only silent-write/kernel-stalled sockets.
                    ColgramDpiBypass.reapStalledTcpSessions(reapedMainDc);
                }
                reapedMainDc[0] |= reapedSilent[0];
                if (!ColgramDpiBypass.wasExplicitlyStopped() && !ColgramDpiBypass.isBound()) {
                    ColgramDpiBypass.restartIfDeadAndWait(1_500L);
                    mainHandler.post(() -> ensureLocalBaseRoute(appContext));
                }
                checkAndFailoverActiveProxyFast("foreground-resume");
                int state = tgnetConnectionState();
                boolean updatingHealthy = !reapedMainDc[0]
                        && (state == TG_STATE_UPDATING
                        && awayMs < 30_000L
                        && ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(15_000L));
                boolean staleConnectedPushRx = shouldRecoverStaleConnectedOnWake(
                        state,
                        ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(WAKE_MAIN_DC_PUSH_RX_FRESHNESS_MS));
                if (reapedMainDc[0] || (state != TG_STATE_CONNECTED && !updatingHealthy)
                        || (staleConnectedPushRx && tryAcquireWakeRecoveryWindow(safeElapsedRealtime()))) {
                    ColgramDpiBypass.clearStaleL3WhitelistIfRecovered();
                    if (shouldResetL3CacheOnForeground(
                            ColgramDpiBypass.isStrictL3WhitelistDetected(),
                            processActivationAtElapsedMs,
                            safeClockMs(),
                            ColgramDpiBypass.isL3ProbeInFlightOrFresh())) {
                        ColgramDpiBypass.resetL3WhitelistCache();
                    }
                    if (!ColgramConfig.isWarpEnabled() && !ColgramDpiBypass.isOverlayVpnActive()) {
                        ColgramTelegramWsBridge.racePrewarmMainDcsBlocking(
                                ColgramDpiBypass.isCellularNetwork() ? 240L : 170L);
                    }
                    if (staleConnectedPushRx || reapedMainDc[0]) {
                        ColgramDpiBypass.checkIdleMainDcKeepaliveIfNeeded();
                        ColgramDpiBypass.notifyMainDcHealthCallback(true, safeElapsedRealtime());
                        tgnetCheckConnection();
                        triggerMessagesControllerDifferenceRecovery();
                    }
                    tgnetSoftResume("app foregrounded awayMs=" + awayMs + " state=" + state
                            + " reapedMain=" + reapedMainDc[0]
                            + " stalePushRx=" + staleConnectedPushRx);
                } else if (shouldScheduleConnectedQuietWakeVerify(
                        preState, awayMs, false, ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(WAKE_MAIN_DC_PUSH_RX_FRESHNESS_MS))) {
                    if (!ColgramConfig.isWarpEnabled()
                            && !ColgramDpiBypass.isOverlayVpnActive()
                            && !ColgramDpiBypass.isStrictL3WhitelistDetected()) {
                        ColgramTelegramWsBridge.warmMainDcOnScreenOn();
                    }
                }
            });
            int curState = tgnetConnectionState();
            boolean curUpdatingHealthy = (curState == TG_STATE_UPDATING
                    && awayMs < 30_000L
                    && ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(15_000L));
            if (curState != TG_STATE_CONNECTED && !curUpdatingHealthy) {
                mainHandler.postDelayed(postWakeVerifyRunner, 6_500L);
            } else if (shouldScheduleConnectedQuietWakeVerify(
                    curState, awayMs, false, ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(WAKE_MAIN_DC_PUSH_RX_FRESHNESS_MS))) {
                mainHandler.postDelayed(postWakeVerifyRunner, CONNECTED_QUIET_WAKE_VERIFY_DELAY_MS);
            }
            if (!isBackgroundCatalogSuppressedForDirectBypass()
                    && (catalogDiscoveryNeeded() || backgroundRelayOrProxyWorkNeeded(false))) {
                long fgNow = safeClockMs();
                if (shouldDeferColdStartSweep(curState == TG_STATE_CONNECTED, processActivationAtElapsedMs, fgNow)) {
                    long deferMs = Math.max(1_500L, COLD_START_SWEEP_GRACE_MS - (fgNow - processActivationAtElapsedMs));
                    scheduleBackgroundProxyCheck(deferMs);
                } else {
                    startProber();
                    scheduleBackgroundProxyCheck(1_500L);
                }
            }
        });
    }

    private static final class ProxySelection {
        final long token;
        final long routeEpoch;
        long deadline;
        boolean graceDrainExtended = false;
        boolean deadlineStarted = false;
        boolean v2FollowupArmed = false;
        long network = networkProbeEpoch.get();
        final long started = SystemClock.elapsedRealtime();
        final ProxyItem requested;
        final boolean explicit;
        final java.util.Set<ProxyItem> nativeAttempted = new java.util.HashSet<>();
        final java.util.Set<ProxyItem> guestAttempted = new java.util.HashSet<>();
        final java.util.Set<ProxyItem> protocolTargets = new java.util.HashSet<>();
        final java.util.Set<ProxyItem> tcpAttempted = new java.util.HashSet<>();
        final java.util.Map<ProxyItem, String> tcpReachable = new java.util.HashMap<>();
        final boolean guestEligible;
        final boolean catalogOnly;
        Runnable timeout;
        Runnable tick;
        int inFlight;
        int tcpFinished;
        int tcpOpen;
        int socksAttempted;
        int socksReady;
        int socksConnected;
        int protocolAnswered;
        int guestAttempts;
        int guestInFlight;
        boolean guestPending;
        String guestResult = "not-started";
        volatile long lastUiStatusAt;
        final AtomicBoolean backgroundSortQueued = new AtomicBoolean(false);
        volatile long lastSortAt;

        ProxySelection(long token, long routeEpoch, ProxyItem requested) {
            this(token, routeEpoch, requested, true);
        }

        ProxySelection(long token, long routeEpoch, ProxyItem requested, boolean explicit) {
            this.token = token;
            this.routeEpoch = routeEpoch;
            this.requested = requested;
            this.explicit = explicit;
            this.deadline = started + PROXY_SELECTION_TIMEOUT_MS;
            // Allow isolated 5-lane :colgram_proxy_probe (with true IPC CANCEL + bypass-first)
            // for MTProto/SOCKS5 selection even when logged in so selectPublicProxy never piles
            // uncancelled native checks onto tgnet's 4 physical check sockets.
            this.guestEligible = (requested == null || requested.type != 2);
            this.catalogOnly = false;
        }

        ProxySelection() {
            token = -1L;
            routeEpoch = -1L;
            requested = null;
            explicit = false;
            // Defer starting the 25s verification deadline until the first candidates arrive.
            deadlineStarted = false;
            deadline = started + 60_000L;
            guestEligible = true;
            catalogOnly = true;
        }
    }

    public static boolean isProxySelectionPending() {
        ProxySelection selection = proxySelection;
        return selection != null && selectionIsCurrent(selection);
    }

    public static String getProxySelectionStatus() {
        return proxySelectionStatus;
    }

    public static String getBackgroundProxyStatus() {
        if (!isNetPulseV2()) {
            markProxyScreenActive();
        }
        if (!ColgramConfig.isBuiltinProxyEnabled()) return "Фоновая проверка отключена";
        SourceBatch batch = lastSourceBatch;
        return backgroundProxyStatus + " · Доступно: " + getSelectableProxies().size()
                + (batch == null ? "" : " · Списки с кандидатами: " + batch.parsed.get() + "/" + batch.total);
    }

    public static void cancelProxySelection() {
        ProxySelection old = proxySelection;
        proxySelectionGate.cancel();
        proxySelection = null;
        if (old != null && old.timeout != null) mainHandler.removeCallbacks(old.timeout);
        if (old != null && old.tick != null) mainHandler.removeCallbacks(old.tick);
        if (old != null) {
            ColgramGuestProxyProbe.releaseIdleConnection();
            proxySelectionStatus = "Проверка прокси отменена";
            mainHandler.post(ColgramProxyManager::notifyProxySettingsChanged);
            scheduleBackgroundProxyCheck(BACKGROUND_PROXY_BUSY_RETRY_MS);
        }
    }

    private static boolean selectionIsCurrent(ProxySelection selection) {
        return proxySelection == selection && proxySelectionGate.isPending()
                && proxySelectionGate.isCurrent(selection.token)
                && ColgramRouteEpoch.isCurrent(selection.routeEpoch);
    }

    private static boolean preflightIsCurrent(ProxySelection selection) {
        return selection.catalogOnly
                ? backgroundProxySelection == selection && !isProxySelectionPending()
                    && ColgramConfig.isBuiltinProxyEnabled() && catalogChecksAllowed()
                : selectionIsCurrent(selection);
    }

    private static void scheduleBackgroundProxyCheck(long delayMs) {
        if (isNetPulseV2() && !manualCatalogScanRequested) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(() -> scheduleBackgroundProxyCheck(delayMs));
            return;
        }
        long deadline = SystemClock.elapsedRealtime() + delayMs;
        if (deadline >= backgroundProxyScheduledAt) return;
        backgroundProxyScheduledAt = deadline;
        mainHandler.removeCallbacks(backgroundProxyRunner);
        mainHandler.postDelayed(backgroundProxyRunner, delayMs);
    }

    private static void runBackgroundProxyCheck() {
        if (isNetPulseV2() && !manualCatalogScanRequested) return;
        backgroundProxyScheduledAt = Long.MAX_VALUE;
        Context context = appContext;
        if (ColgramConfig.isMaxAnonymityEnabled()
                && (!manualCatalogScanRequested || !ColgramNetworkPolicy.isSystemTunnelActive())) {
            finishScheduledCatalogCheck(true);
            return;
        }
        if (context == null || !ColgramConfig.isBuiltinProxyEnabled() || !catalogChecksAllowed()
                || isNetworkOffline()
                || (!manualCatalogScanRequested && (ColgramPowerGuard.isDeviceIdle(context)
                        || ColgramPowerGuard.shouldThrottle(context)))
                || !hasCatalogNetwork(context)) {
            finishScheduledCatalogCheck(true);
            if (ColgramUiBridge.isAppInForeground() && !isNetworkOffline()) {
                long idleDelay = Math.max(BACKGROUND_PROXY_IDLE_MS, 5L * 60_000L);
                scheduleBackgroundProxyCheck(idleDelay);
            }
            return;
        }
        if (isProxySelectionPending()) {
            scheduleBackgroundProxyCheck(BACKGROUND_PROXY_BUSY_RETRY_MS);
            return;
        }
        long settleWaitMs = computePassiveCatalogSettleWaitMs();
        if (settleWaitMs > 0L) {
            scheduleBackgroundProxyCheck(settleWaitMs);
            return;
        }
        if (!shouldAllowAutoGuestProbeSpawn(
                manualCatalogScanRequested || isProxyScreenVisible(),
                isProxySelectionPending(),
                ColgramConfig.isAutoProxyEnabled(),
                ColgramDpiBypass.isStrictL3WhitelistDetected(),
                ColgramDpiBypass.isBound(),
                isTelegramConnected())) {
            finishScheduledCatalogCheck(true);
            return;
        }
        if (backgroundProxySelection != null) return;
        if (verifiedPool.isEmpty()) initVerifiedPool();
        releaseQuarantine();
        ProxySelection selection = new ProxySelection();
        backgroundProxySelection = selection;
        selection.tick = () -> backgroundProxyTick(selection);
        Log.i(TAG, "PROXY_BACKGROUND_START network=" + selection.network
                + " proxy_enabled=" + isProxyEnabled(context));
        boolean sourceRateLimited = isSourceFetchAttemptRateLimited(
                lastSourceFetchAttemptAt, selection.started, consecutiveEmptySourceFetches,
                ColgramDpiBypass.isCellularNetwork(), manualCatalogScanRequested);
        if (!sourceRateLimited && (lastSourceFetchAt == 0 || verifiedPool.size() < 40 || manualCatalogScanRequested
                || selection.started - lastSourceFetchAt >= BACKGROUND_PROXY_FEED_INTERVAL_MS)) {
            executor.execute(() -> fetchAndVerifyAllSources(manualCatalogScanRequested));
        }
        backgroundProxyTick(selection);
    }

    private static boolean hasCatalogNetwork(Context context) {
        try {
            ConnectivityManager manager = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network network = manager == null ? null : manager.getActiveNetwork();
            android.net.NetworkCapabilities capabilities = network == null ? null : manager.getNetworkCapabilities(network);
            return capabilities != null && capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private static boolean isBackgroundCatalogCandidate(ProxyItem item) {
        return item != null && item.type != 2 && isDirectSelectionCandidate(item) && item.publicHost;
    }

    private static long catalogTcpAt(ProxyItem candidate, long network) {
        return candidate.catalogNetwork == network ? candidate.catalogTcpAt : 0L;
    }

    private static long catalogProtocolAt(ProxyItem candidate, long network) {
        return candidate.catalogNetwork == network ? candidate.catalogProtocolAt : 0L;
    }

    private static void enterCatalogNetwork(ProxyItem candidate, long network) {
        if (candidate.catalogNetwork == network) return;
        candidate.catalogTcpAt = candidate.catalogProtocolAt = 0L;
        candidate.catalogPinnedAddress = null;
        candidate.catalogNetwork = network;
    }

    private static void sortCatalogProbeOrder(List<ProxyItem> candidates, long now, long network) {
        if (candidates == null || candidates.size() <= 1) return;
        sortCandidates(candidates);
        final boolean l3Blocked = ColgramDpiBypass.isStrictL3WhitelistDetected();
        final boolean cellular = ColgramDpiBypass.isCellularNetwork();
        final java.util.Set<ProxyItem> expiringSoon = new java.util.HashSet<>();
        final java.util.Set<ProxyItem> due = new java.util.HashSet<>();
        for (ProxyItem candidate : candidates) {
            if (candidate == null) continue;
            if (candidate.nativeVerified && candidate.lastCheckAt > 0 && now - candidate.lastCheckAt >= BACKGROUND_PROXY_POSITIVE_RECHECK_MS) {
                due.add(candidate);
                if (now - candidate.lastCheckAt >= REMEMBERED_VALID_MS - 120_000L) {
                    expiringSoon.add(candidate);
                }
            }
        }
        final java.util.IdentityHashMap<ProxyItem, long[]> snapshot = new java.util.IdentityHashMap<>(candidates.size());
        long origIdx = 0L;
        for (ProxyItem item : candidates) {
            if (item == null) continue;
            long tcp = catalogTcpAt(item, network);
            long proto = catalogProtocolAt(item, network);
            int tier = expiringSoon.contains(item) ? 0
                    : (tcp == 0L || (item.catalogPinnedAddress != null && proto == 0L)) ? 1
                    : due.contains(item) ? 2 : 3;
            // When mobile tower L3-drops Telegram SYNs, prioritize SOCKS5 (type == 0) candidates so
            // Layer-2 L3 relays populate within 2-4 seconds; otherwise on cellular prioritize FakeTLS MTProto.
            long l3TypePriority = l3Blocked
                    ? (item.type == 0 ? 0L : 1L)
                    : (cellular ? ((item.type == 1 && item.fakeTls) ? 0L : (item.type == 0 ? 1L : 2L)) : 0L);
            snapshot.put(item, new long[]{tier, l3TypePriority, tcp, origIdx++});
        }
        candidates.sort((a, b) -> {
            if (a == b) return 0;
            if (a == null) return 1;
            if (b == null) return -1;
            long[] sa = snapshot.get(a);
            long[] sb = snapshot.get(b);
            if (sa == null && sb == null) return Integer.compare(System.identityHashCode(a), System.identityHashCode(b));
            if (sa == null) return 1;
            if (sb == null) return -1;
            int cmp = Long.compare(sa[0], sb[0]);
            if (cmp != 0) return cmp;
            cmp = Long.compare(sa[1], sb[1]);
            if (cmp != 0) return cmp;
            cmp = Long.compare(sa[2], sb[2]);
            if (cmp != 0) return cmp;
            return Long.compare(sa[3], sb[3]);
        });
    }

    private static void backgroundProxyTick(ProxySelection selection) {
        mainHandler.removeCallbacks(selection.tick);
        if (backgroundProxySelection != selection) return;
        if (!preflightIsCurrent(selection) || selection.network != networkProbeEpoch.get()) {
            finishBackgroundProxyCheck(selection, BACKGROUND_PROXY_BUSY_RETRY_MS);
            return;
        }
        final long now = SystemClock.elapsedRealtime();
        if (now >= selection.deadline) {
            if (shouldExtendBackgroundGraceDrain(now, selection.deadline, selection.graceDrainExtended,
                    selection.guestInFlight, getSelectableProxies().size())) {
                selection.graceDrainExtended = true;
                selection.deadline = now + BACKGROUND_PROXY_GRACE_DRAIN_MS;
                Log.i(TAG, "PROXY_BACKGROUND grace drain +" + BACKGROUND_PROXY_GRACE_DRAIN_MS
                        + "ms for " + selection.guestInFlight + " in-flight probes");
                mainHandler.postDelayed(selection.tick, 500L);
                return;
            }
            finishBackgroundProxyCheck(selection, BACKGROUND_PROXY_IDLE_MS);
            return;
        }
        if (!selection.backgroundSortQueued.compareAndSet(false, true)) {
            mainHandler.postDelayed(selection.tick, 350L);
            return;
        }
        final long sortWaitMs = selection.lastSortAt == 0L ? 0L : Math.max(0L, 650L - (now - selection.lastSortAt));
        executor.execute(() -> {
            boolean posted = false;
            try {
                if (sortWaitMs > 0L) {
                    try {
                        Thread.sleep(Math.min(sortWaitMs, 400L));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                if (backgroundProxySelection != selection || !preflightIsCurrent(selection)
                        || selection.network != networkProbeEpoch.get()) {
                    return;
                }
                final long sortNow = SystemClock.elapsedRealtime();
                final List<ProxyItem> candidates = new ArrayList<>(verifiedPool);
                candidates.removeIf(candidate -> candidate == currentActiveProxy || !isBackgroundCatalogCandidate(candidate));
                sortCatalogProbeOrder(candidates, sortNow, selection.network);
                boolean anyDue = false;
                for (ProxyItem c : candidates) {
                    if (c.nativeVerified && c.lastCheckAt > 0
                            && sortNow - c.lastCheckAt >= BACKGROUND_PROXY_POSITIVE_RECHECK_MS) {
                        anyDue = true;
                        break;
                    }
                }
                final boolean hasDue = anyDue;
                posted = mainHandler.post(() -> {
                    selection.backgroundSortQueued.set(false);
                    if (backgroundProxySelection != selection) return;
                    if (!preflightIsCurrent(selection) || selection.network != networkProbeEpoch.get()) {
                        finishBackgroundProxyCheck(selection, BACKGROUND_PROXY_BUSY_RETRY_MS);
                        return;
                    }
                    long tickNow = SystemClock.elapsedRealtime();
                    if (tickNow >= selection.deadline) {
                        if (shouldExtendBackgroundGraceDrain(tickNow, selection.deadline, selection.graceDrainExtended,
                                selection.guestInFlight, getSelectableProxies().size())) {
                            selection.graceDrainExtended = true;
                            selection.deadline = tickNow + BACKGROUND_PROXY_GRACE_DRAIN_MS;
                            Log.i(TAG, "PROXY_BACKGROUND grace drain +" + BACKGROUND_PROXY_GRACE_DRAIN_MS
                                    + "ms for " + selection.guestInFlight + " in-flight probes");
                            mainHandler.postDelayed(selection.tick, 500L);
                            return;
                        }
                        finishBackgroundProxyCheck(selection, BACKGROUND_PROXY_IDLE_MS);
                        return;
                    }
                    selection.lastSortAt = tickNow;
                    if (selection.catalogOnly && !selection.deadlineStarted && !candidates.isEmpty()) {
                        selection.deadlineStarted = true;
                        selection.deadline = tickNow + (manualCatalogScanRequested
                                ? MANUAL_CATALOG_CHECK_WINDOW_MS : BACKGROUND_PROXY_CHECK_WINDOW_MS);
                    }
                    int stopTarget = manualCatalogScanRequested ? BACKGROUND_PROXY_TARGET_COUNT : AUTO_CATALOG_STOP_TARGET;
                    if (hasMetCatalogStopTarget(getSelectableProxies(), stopTarget) && !hasDue && !selection.guestPending) {
                        finishBackgroundProxyCheck(selection, autoCatalogCooldownMs());
                        return;
                    }
                    if (!selection.graceDrainExtended) {
                        scheduleSelectionTcp(selection, candidates);
                    }
                    // On cellular without strict L3 whitelist: prioritize FakeTLS MTProto (~75% MTProto / 25% SOCKS5)
                    // with guestInFlight up to MAX_PARALLEL (5). Keep SOCKS5 priority when strict L3 whitelist IS detected.
                    boolean l3Blocked = ColgramDpiBypass.isStrictL3WhitelistDetected();
                    boolean launchedAnyThisTick = false;
                    boolean cellularNow = ColgramDpiBypass.isCellularNetwork();
                    boolean allowGuestSpawn = !selection.graceDrainExtended && shouldAllowAutoGuestProbeSpawn(
                            manualCatalogScanRequested || isProxyScreenVisible(),
                            isProxySelectionPending(),
                            ColgramConfig.isAutoProxyEnabled(),
                            l3Blocked,
                            ColgramDpiBypass.isBound(),
                            isTelegramConnected());
                    int maxGuestLanes = isPassiveCatalogThrottled()
                            ? PASSIVE_GUEST_PROBE_CONCURRENCY : ColgramGuestProxyProbe.MAX_PARALLEL;
                    int effectiveGuestBudget = Math.min(MAX_BACKGROUND_GUEST_CHECKS,
                            backgroundGuestCheckLimit(cellularNow, manualCatalogScanRequested));
                    while (allowGuestSpawn
                            && selection.guestInFlight < ColgramGuestProxyProbe.MAX_PARALLEL
                            && selection.guestInFlight < maxGuestLanes
                            && selection.guestAttempts < MAX_BACKGROUND_GUEST_CHECKS
                            && selection.guestAttempts < effectiveGuestBudget
                            && selection.deadline - tickNow >= 2_500L) {
                        int preferredType;
                        if (l3Blocked) {
                            preferredType = (selection.guestAttempts % 2) == 0 ? 0 : 1;
                        } else if (cellularNow) {
                            preferredType = (selection.guestAttempts % 4) != 3 ? 1 : 0;
                        } else {
                            preferredType = (selection.guestAttempts % 2) == 0 ? 1 : 0;
                        }
                        boolean launchedThisPass = false;
                        for (int pass = 0; pass < 2 && !launchedThisPass; pass++) {
                            int type = pass == 0 ? preferredType : 1 - preferredType;
                            ProxyItem bestSource = null;
                            String bestPinned = null;
                            int bestScore = Integer.MAX_VALUE;
                            for (ProxyItem source : candidates) {
                                if (source.type != type || source.nativeProbeInFlight.get() || source.nextEligibleAt > tickNow) continue;
                                long last = catalogProtocolAt(source, selection.network);
                                long recheck = source.nativeVerified ? BACKGROUND_PROXY_POSITIVE_RECHECK_MS : BACKGROUND_PROXY_NEGATIVE_RECHECK_MS;
                                if (last != 0L && tickNow - last < recheck) continue;
                                String pinnedAddress = selection.tcpReachable.get(source);
                                if (pinnedAddress == null && catalogTcpAt(source, selection.network) != 0L
                                        && tickNow - source.catalogTcpAt < BACKGROUND_PROXY_TCP_RECHECK_MS) {
                                    pinnedAddress = source.catalogPinnedAddress;
                                }
                                if (pinnedAddress == null) continue;
                                ProxyItem candidate = pinSelectionCandidate(source, pinnedAddress);
                                if (selection.guestAttempted.contains(candidate)) continue;
                                int rtt = source.tcpMs >= 0 ? source.tcpMs : 3000;
                                int bonus = (source.type == 1 && source.fakeTls) ? 0 : (source.type == 0 ? 150 : 600);
                                int score = bonus + rtt;
                                if (score < bestScore) {
                                    bestScore = score;
                                    bestSource = source;
                                    bestPinned = pinnedAddress;
                                }
                            }
                            if (bestSource != null) {
                                ProxyItem candidate = pinSelectionCandidate(bestSource, bestPinned);
                                if (startBackgroundGuestProbe(selection, bestSource, candidate)) {
                                    launchedThisPass = true;
                                    launchedAnyThisTick = true;
                                }
                            }
                        }
                        if (!launchedThisPass) break;
                    }
                    if (tickNow - selection.lastUiStatusAt >= 900L) {
                        selection.lastUiStatusAt = tickNow;
                        backgroundProxyStatus = "Проверяю в фоне · " + selectionProgress(selection);
                    }
                    boolean tcpDrained = selection.tcpFinished == selection.tcpAttempted.size()
                            && (selection.tcpAttempted.size() > 0 || verifiedPool.size() <= 1);
                    if (hasMetCatalogStopTarget(getSelectableProxies(), stopTarget) && !selection.guestPending) {
                        finishBackgroundProxyCheck(selection, autoCatalogCooldownMs());
                        return;
                    }
                    if (!selection.guestPending && !launchedAnyThisTick && tcpDrained
                            && !fetchingSources.get() && tickNow - selection.started >= 6_000L) {
                        finishBackgroundProxyCheck(selection, autoCatalogCooldownMs());
                        return;
                    }
                    mainHandler.postDelayed(selection.tick, 500L);
                });
            } finally {
                if (!posted) selection.backgroundSortQueued.set(false);
            }
        });
    }

    private static final int DIRECT_MTPROTO_BYPASS_PREFER_THRESHOLD = 1;
    private static volatile long directMtprotoBypassEpoch = -1L;
    private static volatile int consecutiveDirectMtprotoDpiResets = 0;

    static boolean shouldPreferBypassForProtocolProbe(ProxyItem candidate,
                                                      long probeNetworkEpoch,
                                                      boolean localBypassReady) {
        if (candidate == null) return false;
        if (candidate.reachability == ProxyItem.Reachability.VIA_LOCAL_BYPASS) return true;
        if (candidate.type != 0 && candidate.type != 1) return false;
        if (localBypassReady && !isInternalLoopbackEndpoint(candidate)) return true;
        return directMtprotoBypassEpoch == probeNetworkEpoch
                && consecutiveDirectMtprotoDpiResets >= DIRECT_MTPROTO_BYPASS_PREFER_THRESHOLD;
    }

    static boolean shouldPreferBypassForBackgroundProbe(ProxyItem candidate, long probeNetworkEpoch) {
        if (candidate == null) return false;
        if (isNetPulseV2()) return false;
        boolean localBypassReady = canPreferLocalBypassOnly(appContext, candidate.address);
        return shouldPreferBypassForProtocolProbe(candidate, probeNetworkEpoch, localBypassReady);
    }

    static void recordDirectMtprotoProbeOutcome(long probeNetworkEpoch, boolean hadDirectTcp,
                                                boolean preferBypass, boolean alive, boolean viaLocalBypass) {
        if (preferBypass) return;
        if (directMtprotoBypassEpoch != probeNetworkEpoch) {
            directMtprotoBypassEpoch = probeNetworkEpoch;
            consecutiveDirectMtprotoDpiResets = 0;
        }
        if (alive && !viaLocalBypass) {
            consecutiveDirectMtprotoDpiResets = 0;
        } else if (alive && viaLocalBypass) {
            // Direct attempt failed and local DPI bypass rescued it -> immediately prefer bypass on this network.
            consecutiveDirectMtprotoDpiResets = DIRECT_MTPROTO_BYPASS_PREFER_THRESHOLD;
        } else if (!alive && hadDirectTcp) {
            consecutiveDirectMtprotoDpiResets = Math.min(10, consecutiveDirectMtprotoDpiResets + 1);
        }
    }

    private static boolean startBackgroundGuestProbe(ProxySelection selection, ProxyItem source, ProxyItem candidate) {
        final String endpoint = probeEndpoint(candidate);
        final boolean hadDirectTcp = candidate.reachability == ProxyItem.Reachability.DIRECT;
        final boolean preferBypass = (selection.requested == null || !isNetPulseV2())
                && shouldPreferBypassForBackgroundProbe(candidate, selection.network);
        final boolean allowBypassHop = allowLocalBypassInCurrentCatalogScan();
        final ColgramGuestProxyProbe.RouteResult routeCallback = (time, reason, viaLocalBypass) -> {
                    if (backgroundProxySelection != selection) return;
                    selection.guestInFlight--;
                    selection.guestPending = selection.guestInFlight > 0;
                    if (preflightIsCurrent(selection) && selection.network == networkProbeEpoch.get()
                            && source != currentActiveProxy && endpoint.equals(probeEndpoint(candidate))) {
                        boolean alive = time >= 0;
                        if (candidate.type == 1 || candidate.type == 0) {
                            recordDirectMtprotoProbeOutcome(selection.network, hadDirectTcp, preferBypass, alive, viaLocalBypass);
                        }
                        ProxyItem measured = source;
                        selection.guestResult = alive ? "verified" : reason;
                        if (alive) {
                            selection.protocolAnswered++;
                            candidate.pingMs = (int) Math.min(Integer.MAX_VALUE, time);
                            candidate.verifiedEndpoint = endpoint;
                            candidate.reachability = viaLocalBypass
                                    ? ProxyItem.Reachability.VIA_LOCAL_BYPASS
                                    : ProxyItem.Reachability.DIRECT;
                            measured = storePinnedCandidate(source, candidate);
                        } else {
                            candidate.reachability = ProxyItem.Reachability.DEAD;
                        }
                        enterCatalogNetwork(measured, selection.network);
                        if (measured != source) {
                            measured.catalogTcpAt = source.catalogTcpAt;
                            measured.catalogPinnedAddress = measured.address;
                        }
                        measured.catalogProtocolAt = SystemClock.elapsedRealtime();
                        if (alive) {
                            measured.lastCheckAt = measured.catalogProtocolAt;
                            measured.nativeVerified = measured.isAvailable = true;
                            if (measured.type == 0) measured.socksConnectOk = true;
                            measured.reachability = viaLocalBypass
                                    ? ProxyItem.Reachability.VIA_LOCAL_BYPASS
                                    : ProxyItem.Reachability.DIRECT;
                            stockProxyViaLocalBypass.put(proxyIdentity(measured), viaLocalBypass);
                            measured.failedVerdicts = 0;
                            rememberAlive();
                            // Keep 127.0.0.1:9876 pinned (zero port churn): newly verified SOCKS5 relays
                            // immediately feed ColgramDpiBypass's internal Layer-2 L3 cascade!
                            if (ColgramDpiBypass.isStrictL3WhitelistDetected()
                                    && !ColgramDpiBypass.isL3RelayCascadeActive()
                                    && !isTelegramConnected() && !isUserProxyDisabled()
                                    && ColgramConfig.isAutoProxyEnabled()) {
                                applyEmergencyVerifiedProxyIfL3Blocked();
                            }
                        } else {
                            if (measured.failedVerdicts < MAX_FAILED_VERDICTS) measured.failedVerdicts++;
                            boolean keepVerified = measured.nativeVerified
                                    && measured.verifiedEndpoint.equals(probeEndpoint(measured))
                                    && measured.failedVerdicts < 2;
                            if (!keepVerified) {
                                measured.lastCheckAt = measured.catalogProtocolAt;
                                measured.nativeVerified = measured.isAvailable = false;
                                measured.socksConnectOk = false;
                                measured.pingMs = -2;
                                measured.reachability = ProxyItem.Reachability.DEAD;
                            }
                        }
                        publishPoolToStock();
                        notifyProxySettingsChanged();
                    }
                    backgroundProxyTick(selection);
                };
        boolean started = allowBypassHop
                ? ColgramGuestProxyProbe.checkThroughBase(appContext, candidate.address, candidate.port,
                        candidate.user, candidate.password, candidate.secret, true, preferBypass, routeCallback)
                : ColgramGuestProxyProbe.check(appContext, candidate.address, candidate.port,
                        candidate.user, candidate.password, candidate.secret, true,
                        (time, reason) -> routeCallback.complete(time, reason, false));
        if (started) {
            selection.guestInFlight++;
            selection.guestPending = true;
            selection.guestAttempts++;
            selection.guestAttempted.add(candidate);
            selection.protocolTargets.add(candidate);
            selection.guestResult = "pending";
            Log.i(TAG, "PROXY_BACKGROUND_CHECK telegram_attempt=" + selection.guestAttempts + " type=" + candidate.type
                    + " parallel=" + selection.guestInFlight);
        }
        return started;
    }

    private static void finishBackgroundProxyCheck(ProxySelection selection, long delayMs) {
        if (backgroundProxySelection != selection) return;
        mainHandler.removeCallbacks(selection.tick);
        backgroundProxySelection = null;
        boolean wasManual = manualCatalogScanRequested;
        boolean stillFetching = fetchingSources.get();
        boolean rearmV2Followup = wasManual && (stillFetching
                || (isNetPulseV2() && selection.tcpFinished == 0
                        && lastSourceBatch != null && lastSourceBatch.parsed.get() > 0
                        && !selection.v2FollowupArmed));
        if (rearmV2Followup) {
            selection.v2FollowupArmed = true;
        }
        if (!stillFetching && !rearmV2Followup) {
            manualCatalogScanRequested = false;
        }
        long finishedNow = SystemClock.elapsedRealtime();
        lastCatalogCycleFinishedAtMs = finishedNow;
        int freshCount = getSelectableProxies().size();
        long cycleCooldown;
        if (freshCount <= 0) {
            int streakForCooldown = autoCatalogEmptyStreak;
            autoCatalogEmptyStreak = Math.min(8, streakForCooldown + 1);
            cycleCooldown = computeAutoCatalogCooldownMs(ColgramDpiBypass.isCellularNetwork(), freshCount, streakForCooldown);
        } else {
            autoCatalogEmptyStreak = 0;
            cycleCooldown = computeAutoCatalogCooldownMs(ColgramDpiBypass.isCellularNetwork(), freshCount, 0);
        }
        lastCatalogCycleCooldownMs = cycleCooldown;
        if (freshCount >= AUTO_CATALOG_STOP_TARGET) {
            lastHealthyCatalogCheckAtMs = finishedNow;
        }
        ColgramGuestProxyProbe.releaseIdleConnection();
        rememberRelays();
        if (!ColgramDpiBypass.isCellularNetwork() && !ColgramPowerGuard.shouldThrottle(appContext)
                && (ColgramConfig.isAutoProxyEnabled() || !isTelegramConnected())) {
            prewarmWifiSocksRelaysAsync();
        }
        backgroundProxyStatus = "Фоновая проверка · " + selectionProgress(selection);
        Log.i(TAG, "PROXY_BACKGROUND " + selectionDiagnostic(selection)
                + " fresh=" + freshCount + " manual=" + wasManual
                + " route_changed=false proxy_enabled=" + isProxyEnabled(appContext));
        publishPoolToStock();
        notifyProxySettingsChanged();
        finishScheduledCatalogCheck(true);
        if (rearmV2Followup) {
            scheduleBackgroundProxyCheck(350L);
        } else if (!isNetPulseV2() && ColgramUiBridge.isAppInForeground()) {
            long nextDelay = freshCount <= 0 ? cycleCooldown : Math.max(delayMs, cycleCooldown);
            scheduleBackgroundProxyCheck(nextDelay);
        }
    }

    /** Explicit public-proxy mode: no endpoint reaches JNI until its protocol check succeeds. */
    public static void selectPublicProxy(Context context) {
        markProxyScreenActive();
        selectUserProxyForEpoch(context, null, ColgramRouteEpoch.next(), true);
    }

    /** A saved/manual entry stays saved on failure, but is not installed without a verdict. */
    public static void selectUserProxy(Context context, String address, int port, String secret,
                                       int type, String user, String password) {
        markProxyScreenActive();
        ProxyItem requested = new ProxyItem(address, port, secret, type, user, password);
        ProxyItem pooled = findPoolCandidate(requested);
        if (pooled != null) {
            requested = pooled;
        } else if (Boolean.TRUE.equals(stockProxyViaLocalBypass.get(proxyIdentity(requested)))) {
            requested.reachability = ProxyItem.Reachability.VIA_LOCAL_BYPASS;
        }
        selectUserProxyForEpoch(context, requested, ColgramRouteEpoch.next(), true);
    }

    private static void selectUserProxyForEpoch(Context context, ProxyItem requested,
                                                long routeEpoch, boolean explicit) {
        Context ctx = context != null ? context.getApplicationContext() : appContext;
        if (ctx == null) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(() -> selectUserProxyForEpoch(ctx, requested, routeEpoch, explicit));
            return;
        }
        if (!ColgramRouteEpoch.isCurrent(routeEpoch)) return;
        if (!explicit && (ColgramConfig.isWarpEnabled()
                || isUserProxyDisabled() || isProxySelectionPending())) return;
        appContext = ctx;
        if (backgroundProxySelection != null) {
            finishBackgroundProxyCheck(backgroundProxySelection, BACKGROUND_PROXY_BUSY_RETRY_MS);
        }
        cancelProxySelection();
        final boolean hadSubVpn = ColgramDpiBypass.isSubscriptionVpnActive();
        final String sysDpiSt = ColgramCallSocksTunnel.systemDpiStatus(ctx);
        final boolean hadSysDpi = ColgramDpiBypass.activeSystemDpiVpn() != null
                || "running".equals(sysDpiSt) || "starting".equals(sysDpiSt);
        final boolean hadWarpToStop = explicit && (ColgramConfig.isWarpEnabled()
                || ColgramWarpTunnel.isUp()
                || ColgramWarpTunnel.isReconnecting());
        final boolean hadOverlayToStop = explicit && (hadWarpToStop || hadSubVpn || hadSysDpi);
        if (explicit) {
            ColgramConfig.setAutoProxyEnabled(false);
            ColgramConfig.setDcRemapEnabled(false);
            ColgramConfig.setIpv6BypassEnabled(false);
            dpiRequestGeneration.incrementAndGet();
            ColgramDpiBypass.startImmediately();
            dcRemapItem = null;
            ColgramDcRemap.stop();
            ColgramConfig.setWarpEnabled(false);
            ColgramWarpTunnel.cancelPendingStart();
            if (hadOverlayToStop) {
                selfInitiatedWarpStopRouteEpoch = routeEpoch;
                selfInitiatedWarpStopSuppressUntilMs = safeClockMs() + SELF_WARP_STOP_EPOCH_SUPPRESS_MS;
            }
            ColgramCallSocksTunnel.stopSystemDpi(ctx);
            try {
                Class.forName("org.colgram.singbox.ColgramVpnService")
                        .getMethod("stopProfile", Context.class, String.class)
                        .invoke(null, ctx, ColgramSubscriptionStore.profileLocation(ctx));
            } catch (Throwable ignored) { }
            // Keep the old saved identity, but release a stale active route while checking.
            disableProxy(ctx);
            setUserProxyDisabled(false);
        } else {
            // Cold-start restore: never wipe persisted proxy_enabled=true before verification finishes.
            ProxyItem old = currentActiveProxy;
            currentActiveProxy = null;
            lastAppliedLocalDpiPort = -1;
            lastApplyAt = 0L;
            if (old != null && old.baseFront != null) { old.baseFront.close(); old.baseFront = null; }
        }
        final ProxySelection selection = new ProxySelection(proxySelectionGate.begin(), routeEpoch, requested, explicit);
        proxySelection = selection;
        proxySelectionStatus = hadOverlayToStop ? "Останавливаю VPN…" : "Проверяю прокси (до 25 с)";
        selection.timeout = () -> finishProxySelection(selection, null,
                "Рабочий прокси не найден за 25 с; прокси выключен");
        selection.tick = () -> proxySelectionTick(selection);
        mainHandler.postDelayed(selection.timeout, PROXY_SELECTION_TIMEOUT_MS);
        notifyProxySettingsChanged();
        if (hadOverlayToStop) {
            executor.execute(() -> {
                if (!ColgramRouteEpoch.isCurrent(routeEpoch)) return;
                if (hadWarpToStop) {
                    try { ColgramWarpTunnel.bringDown(ctx); } catch (Throwable ignored) {}
                }
                if (hadSysDpi) {
                    try { ColgramCallSocksTunnel.awaitStopped(ctx, 1200L); } catch (Throwable ignored) {}
                }
                long waitEnd = SystemClock.elapsedRealtime() + 1500L;
                while (ColgramRouteEpoch.isCurrent(routeEpoch) && SystemClock.elapsedRealtime() < waitEnd) {
                    if (!ColgramWarpTunnel.isUp() && !ColgramDpiBypass.isSubscriptionVpnActive()) break;
                    try { Thread.sleep(50L); } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                mainHandler.post(() -> {
                    if (!selectionIsCurrent(selection) || !ColgramRouteEpoch.isCurrent(routeEpoch)) return;
                    selection.network = networkProbeEpoch.get();
                    proxySelectionStatus = "Проверяю прокси (до 25 с)";
                    notifyProxySettingsChanged();
                    if (requested == null) {
                        if (verifiedPool.isEmpty()) initVerifiedPool();
                        executor.execute(() -> fetchAndVerifyAllSources(true));
                    }
                    proxySelectionTick(selection);
                });
            });
            return;
        }
        if (requested == null) {
            if (verifiedPool.isEmpty()) initVerifiedPool();
            executor.execute(() -> fetchAndVerifyAllSources(true));
        }
        proxySelectionTick(selection);
    }

    private static boolean isDirectSelectionCandidate(ProxyItem item) {
        // Explicit public mode never introduces a secondary relay or a process-local front.
        return !isInternalLoopbackEndpoint(item) && item.chainRelay == null
                && item.chainPort == 0 && !item.mimicActive;
    }

    private static final class SelectionTcpResult {
        final String address;
        final int rtt;
        final boolean greeted;
        final boolean ready;
        final boolean viaLocalBypass;

        SelectionTcpResult(String address, int rtt, boolean greeted, boolean ready) {
            this(address, rtt, greeted, ready, false);
        }

        SelectionTcpResult(String address, int rtt, boolean greeted, boolean ready, boolean viaLocalBypass) {
            this.address = address;
            this.rtt = rtt;
            this.greeted = greeted;
            this.ready = ready;
            this.viaLocalBypass = viaLocalBypass;
        }
    }

    private static final int SOCKS_CONNECT_STAGE_BUDGET_MS = 2400;
    private static final int BYPASS_SELECTION_TCP_TIMEOUT_MS = 2_800;
    private static final int CELLULAR_BYPASS_SELECTION_TCP_TIMEOUT_MS = 3_500;

    static int bypassSelectionTcpBudgetMs() {
        return ColgramDpiBypass.isCellularNetwork()
                ? CELLULAR_BYPASS_SELECTION_TCP_TIMEOUT_MS
                : BYPASS_SELECTION_TCP_TIMEOUT_MS;
    }

    private static int selectionTcpBudgetMs() {
        return ColgramDpiBypass.isCellularNetwork() ? CELLULAR_SELECTION_TCP_TIMEOUT_MS : SELECTION_TCP_TIMEOUT_MS;
    }

    private static int remainingSelectionTcp(long started) {
        return remainingDeadline(started, selectionTcpBudgetMs());
    }

    private static int remainingDeadline(long startedAt, int budgetMs) {
        return (int) Math.max(0, budgetMs - (SystemClock.elapsedRealtime() - startedAt));
    }

    private static SelectionTcpResult probePublicCandidateTcpViaBypass(
            ProxyItem candidate, java.net.InetAddress address) {
        final int bypassBudget = bypassSelectionTcpBudgetMs();
        if (bypassBudget <= 200 || address == null) return null;
        final long bypassStarted = SystemClock.elapsedRealtime();
        String numeric = address.getHostAddress();
        try (Socket socket = openProxyHopViaLocalBypass(numeric, candidate.port, bypassBudget)) {
            if (socket == null) return null;
            int rtt = (int) Math.max(1L, SystemClock.elapsedRealtime() - bypassStarted);
            if (candidate.type != 0) {
                return new SelectionTcpResult(numeric, rtt, false, true, true);
            }
            if (remainingDeadline(bypassStarted, bypassBudget) <= 0) return null;
            socket.getOutputStream().write(new byte[]{5, 1, 0});
            socket.getOutputStream().flush();
            int version = readSelectionSocksByteWithDeadline(socket, bypassStarted, bypassBudget);
            int method = readSelectionSocksByteWithDeadline(socket, bypassStarted, bypassBudget);
            if (version == 5 && method == 0) {
                final long connectStarted = SystemClock.elapsedRealtime();
                if (ColgramSocks5Codec.requestConnect(socket.getOutputStream(),
                        () -> readSelectionSocksByteWithDeadline(socket, connectStarted, SOCKS_CONNECT_STAGE_BUDGET_MS),
                        ColgramTelegramDcAddresses.bootstrapIpv4(), 443)) {
                    return new SelectionTcpResult(numeric, rtt, true, true, true);
                }
                int wssRem = Math.min(2_600, Math.max(1_400, remainingDeadline(bypassStarted, bypassBudget)));
                if (probeRelayViaWssOverSocksViaBypass(numeric, candidate.port, wssRem)) {
                    return new SelectionTcpResult(numeric, rtt, true, true, true);
                }
                return new SelectionTcpResult(numeric, rtt, true, false, true);
            }
        } catch (IOException ignored) {}
        return null;
    }

    private static boolean probeRelayViaWssOverSocksViaBypass(String relayNumeric, int relayPort, int budgetMs) {
        if (relayNumeric == null || relayNumeric.isEmpty() || relayPort <= 0 || budgetMs < 1_000) return false;
        String[] targets = {"kws2.web.telegram.org", "149.154.167.220"};
        long started = SystemClock.elapsedRealtime();
        for (String target : targets) {
            int rem = remainingDeadline(started, budgetMs);
            if (rem < 900) break;
            Socket sock = null;
            ColgramTelegramWsBridge.WsSession sess = null;
            try {
                sock = openProxyHopViaLocalBypass(relayNumeric, relayPort, Math.min(1_800, rem));
                if (sock == null) continue;
                int ioRem = remainingDeadline(started, budgetMs);
                if (ioRem < 600) break;
                sock.setSoTimeout(Math.min(2_200, ioRem));
                if (!ColgramSocks5Codec.requestConnectHost(
                        sock.getOutputStream(), sock.getInputStream(), target, 443, null, null)) {
                    continue;
                }
                sess = ColgramTelegramWsBridge.dialViaRelaySocket(
                        sock, 2, "kws2.web.telegram.org", relayNumeric + ":" + relayPort);
                if (sess != null) {
                    return true;
                }
            } catch (Throwable ignored) {
            } finally {
                if (sess != null) {
                    sess.close();
                } else if (sock != null) {
                    try { sock.close(); } catch (Throwable ignored) {}
                }
            }
        }
        return false;
    }

    private static SelectionTcpResult probePublicCandidateTcp(ProxyItem candidate) {
        final long started = SystemClock.elapsedRealtime();
        SelectionTcpResult reachable = null;
        java.net.InetAddress firstPublic = null;
        try {
            android.net.VpnService candidateSysVpn = ColgramDpiBypass.activeSystemDpiVpn();
            java.net.InetAddress[] resolved = ColgramDohResolver.isIpLiteral(candidate.address)
                    ? java.net.InetAddress.getAllByName(candidate.address)
                    : (candidateSysVpn != null
                        ? ColgramDohResolver.resolveProtectedAll(
                            candidate.address, candidateSysVpn::protect, candidateSysVpn::protect,
                            ColgramDohResolver.hasGlobalRoutableIpv6())
                        : (ColgramNetworkPolicy.mustForbidSystemDns()
                            ? ColgramDohResolver.resolve(candidate.address)
                            : ColgramDohResolver.resolveOrSystem(candidate.address)));
            if (resolved == null) return null;
            for (java.net.InetAddress address : resolved) {
                if (ColgramProxyPolicy.isPublicAddress(address)) {
                    firstPublic = address;
                    break;
                }
            }
            boolean preferBypassFirst = firstPublic != null
                    && allowLocalBypassInCurrentCatalogScan()
                    && canUseLocalBypassForProxy(appContext, candidate.address);
            if (preferBypassFirst) {
                SelectionTcpResult bypassed = probePublicCandidateTcpViaBypass(candidate, firstPublic);
                if (bypassed != null && bypassed.ready) {
                    return bypassed;
                }
                if (bypassed != null) {
                    reachable = bypassed;
                }
                if (hasDirectProbeFailedThisEpoch()) {
                    return reachable;
                }
            }
            int directConnectBudget = ColgramDpiBypass.isCellularNetwork() ? 1_600 : 1_200;
            for (java.net.InetAddress address : resolved) {
                int remaining = remainingSelectionTcp(started);
                if (remaining <= 0) break;
                if (!ColgramProxyPolicy.isPublicAddress(address)) continue;
                if (firstPublic == null) firstPublic = address;
                try (Socket socket = new Socket(java.net.Proxy.NO_PROXY)) {
                    socket.setTcpNoDelay(true);
                    android.net.VpnService sysVpn = ColgramDpiBypass.activeSystemDpiVpn();
                    if (sysVpn != null && !sysVpn.protect(socket)) {
                        Log.d(TAG, "probePublicCandidateTcp protect(Socket) returned false on self-excluded app; continuing");
                    }
                    socket.connect(new InetSocketAddress(address, candidate.port), Math.min(directConnectBudget, remaining));
                    String numeric = address.getHostAddress();
                    int rtt = (int) (SystemClock.elapsedRealtime() - started);
                    if (candidate.type != 0) return new SelectionTcpResult(numeric, rtt, false, true, false);
                    if (reachable == null) reachable = new SelectionTcpResult(numeric, rtt, false, false, false);
                    // A public SOCKS5 feed supplies no credentials. Only accept a no-auth greeting.
                    // This is a transport filter, not proof that Telegram is reachable.
                    if (remainingSelectionTcp(started) <= 0) break;
                    socket.getOutputStream().write(new byte[]{5, 1, 0});
                    int version = readSelectionSocksByteWithDeadline(socket, started, selectionTcpBudgetMs());
                    int method = readSelectionSocksByteWithDeadline(socket, started, selectionTcpBudgetMs());
                    if (version == 5 && method == 0) {
                        reachable = new SelectionTcpResult(numeric, rtt, true, false, false);
                        final long connectStarted = SystemClock.elapsedRealtime();
                        if (ColgramSocks5Codec.requestConnect(socket.getOutputStream(),
                                () -> readSelectionSocksByteWithDeadline(socket, connectStarted, SOCKS_CONNECT_STAGE_BUDGET_MS),
                                ColgramTelegramDcAddresses.bootstrapIpv4(), 443)) {
                            return new SelectionTcpResult(numeric, rtt, true, true, false);
                        }
                        if (remainingSelectionTcp(started) >= 1400 && probeRelayViaWssOverSocks(address, candidate.port, remainingSelectionTcp(started))) {
                            return new SelectionTcpResult(numeric, rtt, true, true, false);
                        }
                    }
                } catch (IOException ignored) {
                    if (preferBypassFirst) {
                        markDirectProbeFailedThisEpoch();
                        break;
                    }
                }
            }
            if (!preferBypassFirst && (reachable == null || !reachable.ready) && firstPublic != null
                    && allowLocalBypassInCurrentCatalogScan()
                    && canUseLocalBypassForProxy(appContext, candidate.address)) {
                SelectionTcpResult bypassed = probePublicCandidateTcpViaBypass(candidate, firstPublic);
                if (bypassed != null && (bypassed.ready || reachable == null)) {
                    return bypassed;
                }
            }
        } catch (IOException | SecurityException ignored) { }
        return reachable;
    }

    private static boolean probeRelayViaWssOverSocks(java.net.InetAddress relayAddr, int relayPort, int budgetMs) {
        if (relayAddr == null || relayPort <= 0 || budgetMs < 1000) return false;
        String[] targets = {"kws2.web.telegram.org", "149.154.167.220"};
        android.net.VpnService sysVpn = ColgramDpiBypass.activeSystemDpiVpn();
        long started = SystemClock.elapsedRealtime();
        for (String target : targets) {
            int rem = remainingDeadline(started, budgetMs);
            if (rem < 900) break;
            Socket sock = null;
            ColgramTelegramWsBridge.WsSession sess = null;
            try {
                sock = new Socket(java.net.Proxy.NO_PROXY);
                sock.setTcpNoDelay(true);
                if (sysVpn != null && !sysVpn.protect(sock)) {
                    Log.d(TAG, "probeRelayViaWssOverSocks protect(Socket) returned false on self-excluded app; continuing");
                }
                sock.connect(new InetSocketAddress(relayAddr, relayPort), Math.min(1_800, rem));
                sock.setSoTimeout(Math.min(2_200, remainingDeadline(started, budgetMs)));
                if (!ColgramSocks5Codec.requestConnectHost(
                        sock.getOutputStream(), sock.getInputStream(), target, 443, null, null)) {
                    continue;
                }
                sess = ColgramTelegramWsBridge.dialViaRelaySocket(
                        sock, 2, "kws2.web.telegram.org", relayAddr.getHostAddress() + ":" + relayPort);
                if (sess != null) {
                    return true;
                }
            } catch (Throwable ignored) {
            } finally {
                if (sess != null) {
                    sess.close();
                } else if (sock != null) {
                    try { sock.close(); } catch (Throwable ignored) {}
                }
            }
        }
        return false;
    }

    private static int readSelectionSocksByteWithDeadline(Socket socket, long startedAt, int budgetMs) throws IOException {
        int remaining = remainingDeadline(startedAt, budgetMs);
        if (remaining <= 0) throw new IOException("SOCKS5 stage deadline");
        socket.setSoTimeout(remaining);
        return ColgramSocks5Codec.readByte(socket.getInputStream());
    }

    /** Main-thread budget. This path takes newly downloaded candidates without waiting for other feeds. */
    private static void scheduleSelectionTcp(ProxySelection selection, List<ProxyItem> candidates) {
        if (selection.requested != null) return;
        final long now = SystemClock.elapsedRealtime();
        final List<ProxyItem> direct = new ArrayList<>();
        for (ProxyItem item : candidates) {
            if (item.type == 2 || !isDirectSelectionCandidate(item)
                    || item.nextEligibleAt > now || selection.tcpAttempted.contains(item)) continue;
            if (selection.catalogOnly) {
                long checkedAt = catalogTcpAt(item, selection.network);
                long threshold = item.nativeVerified ? BACKGROUND_PROXY_POSITIVE_RECHECK_MS
                        : BACKGROUND_PROXY_TCP_RECHECK_MS;
                if (checkedAt != 0L && now - checkedAt < threshold) continue;
            }
            direct.add(item);
        }
        // Reserve slots for fresh feed rows even if old endpoints refuse immediately.
        final boolean cellular = ColgramDpiBypass.isCellularNetwork();
        int budget = selection.catalogOnly
                ? backgroundTcpCheckLimit(cellular, manualCatalogScanRequested)
                : MAX_SELECTION_TCP_CHECKS;
        // Allow up to 10 concurrent TCP slots on cellular when discovering proxies; on cellular
        // without strict L3 whitelist prioritize FakeTLS MTProto (~75% MTProto / 25% SOCKS5).
        final int maxActiveTcp = (selection.catalogOnly && isPassiveCatalogThrottled())
                ? PASSIVE_SELECTION_TCP_CONCURRENCY
                : (cellular ? CELLULAR_TCP_PARALLEL : SELECTION_TCP_PARALLEL);
        final int minReservedPermits = Math.max(
                (!cellular && selection.catalogOnly) ? 2 : 0,
                SELECTION_TCP_PARALLEL - maxActiveTcp);
        final boolean l3Blocked = ColgramDpiBypass.isStrictL3WhitelistDetected();
        while (!direct.isEmpty() && selection.tcpAttempted.size() < budget
                && selectionTcpSlots.availablePermits() > minReservedPermits
                && selectionTcpSlots.tryAcquire()) {
            int preferredType;
            if (l3Blocked) {
                preferredType = (selection.tcpAttempted.size() % 2) == 0 ? 0 : 1;
            } else if (cellular) {
                preferredType = (selection.tcpAttempted.size() % 4) != 3 ? 1 : 0;
            } else {
                preferredType = (selection.tcpAttempted.size() % 2) == 0 ? 1 : 0;
            }
            int index = 0;
            if (!isFreshProtocolVerified(direct.get(0))) {
                int fallbackIdx = -1;
                for (int i = 0; i < direct.size(); i++) {
                    ProxyItem item = direct.get(i);
                    if (item.type == preferredType) {
                        if (preferredType == 0 || item.fakeTls) {
                            index = i;
                            fallbackIdx = -1;
                            break;
                        }
                        if (fallbackIdx < 0) fallbackIdx = i;
                    }
                }
                if (fallbackIdx >= 0) index = fallbackIdx;
            }
            ProxyItem candidate = direct.remove(index);
            selection.tcpAttempted.add(candidate);
            selectionTcpWorkers.execute(() -> {
                SelectionTcpResult result = null;
                try {
                    if (preflightIsCurrent(selection) && selection.network == networkProbeEpoch.get()) {
                        result = probePublicCandidateTcp(candidate);
                    }
                } finally {
                    final SelectionTcpResult measured = result;
                    selectionTcpSlots.release();
                    mainHandler.post(() -> {
                        if (!preflightIsCurrent(selection) || selection.network != networkProbeEpoch.get()) return;
                        selection.tcpFinished++;
                        if (measured != null) {
                            selection.tcpOpen++;
                            if (candidate.type == 0) {
                                selection.socksAttempted++;
                                if (measured.greeted) {
                                    selection.socksReady++;
                                    candidate.socksGreetedOk = true;
                                } else if (!candidate.isAvailable) {
                                    candidate.socksGreetedOk = false;
                                }
                                if (measured.ready) {
                                    selection.socksConnected++;
                                    candidate.socksConnectOk = true;
                                } else if (!candidate.isAvailable) {
                                    candidate.socksConnectOk = false;
                                }
                            }
                            if (measured.ready) {
                                candidate.reachability = measured.viaLocalBypass
                                        ? ProxyItem.Reachability.VIA_LOCAL_BYPASS
                                        : ProxyItem.Reachability.DIRECT;
                                stockProxyViaLocalBypass.put(proxyIdentity(candidate), measured.viaLocalBypass);
                                selection.tcpReachable.put(candidate, measured.address);
                            }
                        } else if (candidate.type == 0 && !candidate.isAvailable) {
                            candidate.socksConnectOk = false;
                            candidate.socksGreetedOk = false;
                            candidate.reachability = ProxyItem.Reachability.DEAD;
                        } else {
                            candidate.reachability = ProxyItem.Reachability.DEAD;
                        }
                        long finishedAt = SystemClock.elapsedRealtime();
                        if (selection.catalogOnly) {
                            enterCatalogNetwork(candidate, selection.network);
                            candidate.catalogTcpAt = finishedAt;
                            if (measured != null && (measured.ready || measured.greeted)) {
                                candidate.catalogPinnedAddress = measured.address;
                                candidate.tcpMs = measured.rtt;
                                candidate.tcpCheckedAt = finishedAt;
                            } else {
                                candidate.catalogPinnedAddress = null;
                                if (!isFreshProtocolVerified(candidate)) {
                                    candidate.tcpMs = -2;
                                    candidate.tcpCheckedAt = finishedAt;
                                }
                            }
                            mainHandler.removeCallbacks(selection.tick);
                            mainHandler.postDelayed(selection.tick, measured != null && measured.ready ? 150L : 400L);
                        } else {
                            candidate.tcpMs = measured != null && measured.ready ? measured.rtt : -2;
                            candidate.tcpCheckedAt = finishedAt;
                            if (measured != null && measured.ready) {
                                proxySelectionTick(selection);
                            } else {
                                mainHandler.removeCallbacks(selection.tick);
                                mainHandler.postDelayed(selection.tick, 180L);
                            }
                        }
                    });
                }
            });
        }
    }

    private static boolean explicitPreLogin() {
        if (tgnetConnectionState() == TG_STATE_CONNECTED) return false;
        try {
            Class<?> userConfig = Class.forName("org.telegram.messenger.UserConfig");
            Object count = userConfig.getMethod("getActivatedAccountsCount").invoke(null);
            return count instanceof Integer && ((Integer) count) == 0;
        } catch (ReflectiveOperationException ignored) {
            return false;
        }
    }

    private static void onSelectionProtocolResult(ProxySelection selection, ProxyItem source,
                                                  ProxyItem candidate, boolean alive) {
        if (!selectionIsCurrent(selection) || selection.network != networkProbeEpoch.get()) return;
        ProxyItem proven = candidate;
        if (alive) {
            selection.protocolAnswered++;
            proven = storePinnedCandidate(source, candidate);
            onVerdict(proven, true);
        } else {
            onVerdict(source, false);
        }
        if (alive && isPubliclySelectable(proven)) {
            finishProxySelection(selection, proven, "");
        } else if (selection.requested != null && selection.inFlight == 0) {
            finishProxySelection(selection, null, "Прокси не прошёл проверку Telegram; сохранён, но выключен");
        } else proxySelectionTick(selection);
    }

    private static ProxyItem pinSelectionCandidate(ProxyItem source, String pinnedAddress) {
        if (pinnedAddress == null || pinnedAddress.equals(source.address)) return source;
        ProxyItem target = new ProxyItem(pinnedAddress, source.port, source.secret, source.type,
                source.user, source.password);
        target.tcpMs = source.tcpMs;
        target.tcpCheckedAt = source.tcpCheckedAt;
        target.reachability = source.reachability;
        return target;
    }

    private static ProxyItem storePinnedCandidate(ProxyItem source, ProxyItem candidate) {
        if (candidate == source) return source;
        // The proved public address is the one saved/applied, not a later DNS answer.
        rememberHarvested(candidate.address, candidate.port);
        synchronized (verifiedPool) {
            int index = verifiedPool.indexOf(source);
            ProxyItem existing = findPoolCandidate(candidate);
            if (existing != null && isDirectSelectionCandidate(existing)
                    && !existing.nativeProbeInFlight.get()) {
                existing.pingMs = candidate.pingMs;
                existing.tcpMs = candidate.tcpMs;
                existing.tcpCheckedAt = candidate.tcpCheckedAt;
                existing.verifiedEndpoint = candidate.verifiedEndpoint;
                existing.reachability = candidate.reachability;
                if (index >= 0) verifiedPool.remove(index);
                return existing;
            }
            if (index >= 0 && existing == null) {
                verifiedPool.set(index, candidate);
            } else if (existing == null) {
                addCandidate(candidate);
            }
            return candidate;
        }
    }

    private static boolean startGuestSelectionProbe(ProxySelection selection, ProxyItem source, ProxyItem candidate) {
        if (!selection.guestEligible || selection.guestInFlight >= ColgramGuestProxyProbe.MAX_PARALLEL
                || selection.guestAttempts >= MAX_SELECTION_GUEST_CHECKS
                || selection.guestAttempted.contains(candidate)
                || selection.deadline - SystemClock.elapsedRealtime() < 3_500L
                || candidate.type == 2) return false;
        final String endpoint = probeEndpoint(candidate);
        final boolean hadDirectTcp = candidate.reachability == ProxyItem.Reachability.DIRECT;
        final boolean preferBypass = (selection.requested == null || !isNetPulseV2())
                && shouldPreferBypassForBackgroundProbe(candidate, selection.network);
        boolean started = ColgramGuestProxyProbe.checkThroughBase(appContext, candidate.address, candidate.port,
                candidate.user, candidate.password, candidate.secret, selection.requested == null, preferBypass,
                (time, reason, viaLocalBypass) -> mainHandler.post(() -> {
                    if (!selectionIsCurrent(selection) || selection.network != networkProbeEpoch.get()) return;
                    selection.inFlight--;
                    selection.guestInFlight--;
                    selection.guestPending = selection.guestInFlight > 0;
                    boolean alive = time >= 0 && endpoint.equals(probeEndpoint(candidate));
                    if (candidate.type == 1 || candidate.type == 0) {
                        recordDirectMtprotoProbeOutcome(selection.network, hadDirectTcp, preferBypass, alive, viaLocalBypass);
                    }
                    selection.guestResult = alive ? "verified" : reason;
                    if (alive) {
                        candidate.pingMs = (int) Math.min(Integer.MAX_VALUE, time);
                        candidate.verifiedEndpoint = endpoint;
                        candidate.reachability = viaLocalBypass
                                ? ProxyItem.Reachability.VIA_LOCAL_BYPASS
                                : ProxyItem.Reachability.DIRECT;
                        stockProxyViaLocalBypass.put(proxyIdentity(candidate), viaLocalBypass);
                    } else {
                        candidate.reachability = ProxyItem.Reachability.DEAD;
                    }
                    onSelectionProtocolResult(selection, source, candidate, alive);
                }));
        if (started) {
            selection.guestInFlight++;
            selection.guestPending = true;
            selection.guestAttempts++;
            selection.guestAttempted.add(candidate);
            selection.guestResult = "pending";
        }
        return started;
    }

    private static String selectionProgress(ProxySelection selection) {
        SourceBatch batch = lastSourceBatch;
        String https = batch == null ? "—" : batch.available.get() + "/" + batch.total;
        String tcp = selection.requested != null ? "—" : selection.tcpOpen + "/" + selection.tcpFinished;
        return (selection.requested != null ? "" : "Источники: " + https + " · TCP: " + tcp
                + " · SOCKS5 CONNECT: " + selection.socksConnected + "/" + selection.socksReady + " · ")
                + "Telegram: " + selection.protocolAnswered + "/" + selection.protocolTargets.size();
    }

    private static String selectionDiagnostic(ProxySelection selection) {
        SourceBatch batch = lastSourceBatch;
        return "sources=" + (batch == null ? "0/0" : batch.available.get() + "/" + batch.total)
                + " sourceFinished=" + (batch == null ? 0 : batch.finished.get())
                + " tcp=" + selection.tcpOpen + "/" + selection.tcpFinished
                + " socks=" + selection.socksReady + "/" + selection.socksAttempted
                + " socksConnect=" + selection.socksConnected + "/" + selection.socksReady
                + " telegram=" + selection.protocolAnswered + "/" + selection.protocolTargets.size()
                + " guest=" + selection.guestResult + "/" + selection.guestAttempts;
    }

    private static void proxySelectionTick(ProxySelection selection) {
        mainHandler.removeCallbacks(selection.tick);
        if (!selectionIsCurrent(selection)) {
            if (proxySelection == selection) cancelProxySelection();
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now >= selection.deadline) {
            selection.timeout.run();
            return;
        }
        if (selection.network != networkProbeEpoch.get()) {
            finishProxySelection(selection, null, "Сеть изменилась во время проверки; прокси выключен");
            return;
        }
        int protocolLimit = selection.guestEligible ? ColgramGuestProxyProbe.MAX_PARALLEL : FAST_NATIVE_PARALLEL;
        if (selection.requested == null && selection.lastSortAt != 0L && now - selection.lastSortAt < 250L
                && selection.tcpFinished < selection.tcpAttempted.size() && selection.inFlight >= protocolLimit) {
            mainHandler.postDelayed(selection.tick, 250L);
            return;
        }
        selection.lastSortAt = now;
        List<ProxyItem> candidates = selection.requested == null
                ? new ArrayList<>(verifiedPool) : new ArrayList<>(Collections.singletonList(selection.requested));
        sortCandidates(candidates);
        scheduleSelectionTcp(selection, candidates);
        for (ProxyItem candidate : candidates) {
            if (!isDirectSelectionCandidate(candidate)) continue;
            if (isPubliclySelectable(candidate)) {
                finishProxySelection(selection, candidate, "");
                return;
            }
            if (selection.inFlight >= protocolLimit) continue;
            if (candidate.nextEligibleAt > now) continue;
            String pinnedAddress = selection.tcpReachable.get(candidate);
            if (selection.requested == null && pinnedAddress == null) continue;
            final ProxyItem target = pinSelectionCandidate(candidate, pinnedAddress);
            boolean started = startGuestSelectionProbe(selection, candidate, target);
            // Fresh unauthenticated clients have no temporary DC key for native ping.
            // Running a keyless ping in parallel only delays/poisons the isolated verdict.
            if (!started && !selection.guestEligible && !selection.nativeAttempted.contains(target)
                    && !selection.guestAttempted.contains(target) && !candidate.nativeProbeInFlight.get()) {
                started = checkOne(target, alive -> {
                    selection.inFlight--;
                    onSelectionProtocolResult(selection, candidate, target, alive);
                });
                if (started) selection.nativeAttempted.add(target);
            }
            if (started) {
                selection.protocolTargets.add(target);
                selection.inFlight++;
            }
        }
        if (selection.requested == null && SystemClock.elapsedRealtime() - selection.lastUiStatusAt >= 900L) {
            selection.lastUiStatusAt = SystemClock.elapsedRealtime();
            proxySelectionStatus = "Проверяю прокси: " + selectionProgress(selection);
        }
        if (selectionIsCurrent(selection)) {
            mainHandler.postDelayed(selection.tick, 250L);
        }
    }

    private static void finishProxySelection(ProxySelection selection, ProxyItem chosen, String failure) {
        if (!selectionIsCurrent(selection)) return;
        ColgramRouteEpoch.runIfCurrent(selection.routeEpoch, () -> {
            if (!selectionIsCurrent(selection)) return;
            if (chosen != null && isPubliclySelectable(chosen)) {
                chosen.autoSelected = selection.requested == null;
                forceApplyProxy(chosen);
                if (currentActiveProxy == chosen) {
                    proxySelectionStatus = "Прокси включён: " + chosen;
                } else {
                    proxySelectionStatus = "Настройки прокси не применились; прокси выключен";
                    setUserProxyDisabled(true);
                }
            } else {
                if (selection.explicit) {
                    proxySelectionStatus = failure + ". " + selectionProgress(selection);
                    setUserProxyDisabled(true);
                } else {
                    // Cold-start transient failure: keep saved manual proxy enabled on disk and
                    // temporarily route over local bypass until next network wake.
                    proxySelectionStatus = "Сохранённый прокси временно недоступен · активен локальный обход";
                    if (appContext != null && !shouldDetachLocalBaseForOverlay(appContext)) {
                        ensureLocalBaseRoute(appContext);
                    }
                }
            }
            Log.i(TAG, "PROXY_DIAG outcome=" + (currentActiveProxy == chosen && chosen != null ? "enabled" : "disabled")
                    + " " + selectionDiagnostic(selection));
            proxySelectionGate.finish(selection.token);
            mainHandler.removeCallbacks(selection.timeout);
            mainHandler.removeCallbacks(selection.tick);
            proxySelection = null;
            ColgramGuestProxyProbe.releaseIdleConnection();
            scheduleBackgroundProxyCheck(BACKGROUND_PROXY_BUSY_RETRY_MS);
            notifyProxySettingsChanged();
            startFastNativeChecks();
            if (selection.requested == null && ColgramConfig.isBuiltinProxyEnabled()
                    && backgroundProxySelection == null) sweepFast(null);
        });
    }

    public static boolean isProxyEnabled(Context context) {
        Context ctx = context != null
                ? (context.getApplicationContext() != null ? context.getApplicationContext() : context)
                : appContext;
        if (ctx == null) return false;
        try {
            SharedPreferences preferences = ctx.getSharedPreferences("mainconfig", Context.MODE_PRIVATE);
            return safePrefBoolean(preferences, "proxy_enabled", false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean safePrefBoolean(SharedPreferences prefs, String key, boolean defVal) {
        if (prefs == null) return defVal;
        try {
            return prefs.getBoolean(key, defVal);
        } catch (ClassCastException cce) {
            try { prefs.edit().remove(key).apply(); } catch (Throwable ignored) {}
            return defVal;
        } catch (Throwable t) {
            return defVal;
        }
    }

    private static int safePrefInt(SharedPreferences prefs, String key, int defVal) {
        if (prefs == null) return defVal;
        try {
            return prefs.getInt(key, defVal);
        } catch (ClassCastException cce) {
            try { prefs.edit().remove(key).apply(); } catch (Throwable ignored) {}
            return defVal;
        } catch (Throwable t) {
            return defVal;
        }
    }

    private static String safePrefString(SharedPreferences prefs, String key, String defVal) {
        if (prefs == null) return defVal;
        try {
            return prefs.getString(key, defVal);
        } catch (ClassCastException cce) {
            try { prefs.edit().remove(key).apply(); } catch (Throwable ignored) {}
            return defVal;
        } catch (Throwable t) {
            return defVal;
        }
    }

    /** True when Colgram has a runtime route applied, including an internal loopback route. */
    public static boolean hasActiveRouteForUi() {
        return currentActiveProxy != null || dcRemapItem != null;
    }

    /** Keep Telegram's stock proxy switch and Colgram's live-route state in sync. */
    public static void onStockProxyToggle(boolean enabled) {
        final long routeEpoch = ColgramRouteEpoch.next();
        Context ctx = appContext;
        if (ctx == null) return;
        if (enabled) {
            selectUserProxyForEpoch(ctx, null, routeEpoch, true);
            return;
        }
        cancelProxySelection();
        setUserProxyDisabled(true);
        ColgramConfig.setAutoProxyEnabled(false);
        ProxyItem active = currentActiveProxy;
        ColgramDpiBypass.startImmediately();
        if (dcRemapItem != null) {
            dcRemapItem = null;
            ColgramDcRemap.stop();
        }
        disableProxy(ctx);
        notifyProxySettingsChanged();
    }

    private static boolean isUserProxyDisabled() {
        Context ctx = appContext;
        if (ctx == null) return false;
        try {
            return safePrefBoolean(ctx.getSharedPreferences("mainconfig", Context.MODE_PRIVATE),
                    KEY_PROXY_MANUALLY_DISABLED, false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void setUserProxyDisabled(boolean disabled) {
        Context ctx = appContext;
        if (ctx != null) {
            ctx.getSharedPreferences("mainconfig", Context.MODE_PRIVATE).edit()
                    .putBoolean(KEY_PROXY_MANUALLY_DISABLED, disabled).apply();
        }
    }

    public static synchronized void toggleProxy(final Context context) {
        final long routeEpoch = ColgramRouteEpoch.next();
        Context ctx = context != null ? context.getApplicationContext() : appContext;
        if (ctx == null) return;
        boolean wasPending = proxySelectionGate.isPending();
        cancelProxySelection();
        if (wasPending || (currentActiveProxy != null && !currentActiveProxy.isLocalDpi())) {
            setUserProxyDisabled(true);
            ColgramConfig.setAutoProxyEnabled(false);
            ColgramDpiBypass.startImmediately();
            if (dcRemapItem != null) {
                dcRemapItem = null;
                ColgramDcRemap.stop();
            }
            disableProxy(ctx);
            return;
        }
        SharedPreferences prefs = ctx.getSharedPreferences("mainconfig", Context.MODE_PRIVATE);
        ProxyItem saved = safePrefBoolean(prefs, "proxy_auto_applied", false) ? null : findSavedProxy(prefs);
        if (saved != null && isInternalLoopbackEndpoint(saved)) saved = null;
        selectUserProxyForEpoch(ctx, saved, routeEpoch, true);
    }

    /**
     * The proxy the user last selected, as Telegram itself persists it.
     *
     * Keys are the stock ones written by forceApplyProxy below and read by ProxySettings, so
     * a proxy added through Telegram's own proxy screen is honoured too, not just ours.
     * Returns null when nothing is stored or the stored entry is not in the pool.
     */
    private static ProxyItem findSavedProxy(SharedPreferences mainPrefs) {
        try {
            String ip = mainPrefs.getString("proxy_ip", "");
            int port = mainPrefs.getInt("proxy_port", 0);
            int type = mainPrefs.getInt("proxy_type", -1);
            String secret = mainPrefs.getString("proxy_secret", "");
            if (ip == null || ip.isEmpty()) return null;
            // A WEB proxy has no port at all - ProxySettings forces it to 0 and tgnet is given
            // the loopback port that WebProxyTransport bound instead. Rejecting port <= 0 here
            // would silently discard exactly the proxy type that beats an IP block.
            if (type != 2 && port <= 0) return null;
            String expectedSecret = secret == null ? "" : secret;
            String expectedUser = mainPrefs.getString("proxy_user", "");
            String expectedPass = mainPrefs.getString("proxy_pass", "");
            synchronized (verifiedPool) {
                for (ProxyItem p : verifiedPool) {
                    if (p.address.equals(ip) && p.port == port && p.type == type
                            && p.secret.equals(expectedSecret)
                            && p.user.equals(expectedUser)
                            && p.password.equals(expectedPass)) return p;
                }
            }
            // A saved endpoint that IS in the pool but has failed is not a user-entered proxy - it is
            // a dead node this app wrote itself, and handing it back is how the phone ends up on a
            // server with no connection while the row claims a proxy is on:
            //
            //   proxy_ip = 46.146.220.247   <- a harvested node, three failures and gone from the pool
            //   alive_nodes = ...             <- ten working nodes, none of them this one
            //
            // The entry is gone because prunePool() removed it, so the loop above could not match it,
            // and the fallback below treated a remembered address as a deliberate hand-typed choice.
            // Nothing distinguishes the two from here except the fact that a hand-typed proxy was never
            // in the pool to begin with - so it is checked against the ones that were, before being
            // accepted as new.
            if (everHarvested(ip, port)) {
                Log.i(TAG, "saved proxy " + ip + ":" + port + " was harvested and has since failed; "
                        + "not applying it as a user-entered proxy");
                return null;
            }
            // Not in the pool (e.g. a user-entered private proxy, which has no reason to be
            // there). Honour the choice anyway rather than quietly substituting something else.
            ProxyItem custom = new ProxyItem(ip, port, secret, type,
                    mainPrefs.getString("proxy_user", ""), mainPrefs.getString("proxy_pass", ""));
            custom.isAvailable = false;
            custom.pingMs = -1;
            Log.i(TAG, "saved proxy is not in the pool; applying it as a user-configured entry");
            return custom;
        } catch (Throwable t) {
            Log.w(TAG, "findSavedProxy failed: " + t.getMessage());
            return null;
        }
    }

    /**
     * Whether this app ever harvested this endpoint itself.
     *
     * <p>The distinction that matters when a saved proxy is no longer in the pool: a node the harvest
     * brought in and that has since failed, or a server the user typed by hand. The two look identical
     * in preferences - an address and a port - and only one of them is a choice worth honouring. So the
     * addresses are remembered, and a remembered one that is not in the pool is a node that failed
     * rather than a proxy the user is entitled to have.
     *
     * <p>Bounded, because it is a set that only ever grows and a pool that rotates for months would
     * otherwise accumulate every address ever seen.
     */
    private static final java.util.Set<String> harvestedEndpoints =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<String>());
    private static final int HARVEST_MEMORY_LIMIT = 1500;

    private static void rememberHarvested(String address, int port) {
        // Two feed threads reach this at once, and synchronizedSet only guards a single operation
        // - not add() beside an iterator(). The combined sequence threw
        // ConcurrentModificationException out of both, which killed the feed task that was in
        // flight; measured on the device as
        //
        //   W ColgramProxyManager: proxy feed task failed
        //   W ColgramProxyManager: java.util.ConcurrentModificationException
        //       at java.util.LinkedHashMap$LinkedHashIterator.remove(LinkedHashMap.java:1074)
        //       at org.colgram.core.ColgramProxyManager.rememberHarvested(...:3491)
        //
        // so a whole source of candidates was dropped on the floor and the pool stayed nearly
        // empty - the reported "proxies load forever and none are available". Holding the lock
        // across the add, the size check and the eviction makes the whole thing one atomic step.
        synchronized (harvestedEndpoints) {
            harvestedEndpoints.add(address + ":" + port);
            if (harvestedEndpoints.size() > HARVEST_MEMORY_LIMIT) {
                java.util.Iterator<String> it = harvestedEndpoints.iterator();
                it.next();
                it.remove();
            }
        }
    }

    private static boolean everHarvested(String address, int port) {
        return harvestedEndpoints.contains(address + ":" + port);
    }

    /** Kept for older callers. The foundation is mandatory and has no OFF transition. */
    private static final java.util.concurrent.atomic.AtomicLong dpiRequestGeneration = new java.util.concurrent.atomic.AtomicLong();

    public static void setDpiBypassEnabled(Context context, boolean enabled) {
        // Compatibility entry point. Removing a selected overlay never stops the base.
        ColgramConfig.setDpiBypassEnabled(true);
        ensureLocalBaseRoute(context);
    }

    public static void ensureLocalBaseRoute(Context context) {
        Context ctx = context != null ? context.getApplicationContext() : appContext;
        if (ctx == null) return;
        ColgramDpiBypass.setAppContext(ctx);
        if (Looper.myLooper() != Looper.getMainLooper()) {
            if (shouldDetachLocalBaseForOverlay(ctx)) {
                if (mainHandler != null) mainHandler.post(() -> ensureLocalBaseRoute(ctx));
                else detachLocalBaseRouteForOverlay(ctx, "ensure-local-base-overlay");
                return;
            }
            if (!ColgramDpiBypass.isBound()) {
                ColgramDpiBypass.startImmediately();
                ColgramDpiBypass.awaitReady(2500L);
            }
            if (mainHandler != null) mainHandler.post(() -> ensureLocalBaseRoute(ctx));
            return;
        }
        ProxyItem active = currentActiveProxy;
        if (active != null && !active.isLocalDpi()) return; // Never replace the selected overlay.
        if (shouldDetachLocalBaseForOverlay(ctx)) {
            detachLocalBaseRouteForOverlay(ctx, "ensure-local-base-overlay");
            return;
        }
        if (!ColgramDpiBypass.isBound()) {
            executor.execute(() -> {
                ColgramDpiBypass.startImmediately();
                if (ColgramDpiBypass.awaitReady(2500L) && mainHandler != null) {
                    mainHandler.post(() -> ensureLocalBaseRoute(ctx));
                }
            });
            return;
        }
        int port = ColgramDpiBypass.activePort();
        if (port <= 0) {
            return;
        }
        localRouteUnavailableUntil = 0L;
        if (active != null && active.port == port && !isTgnetProxyDetached()) {
            localBaseDetachedForOverlay = false;
            return;
        }
        ProxyItem local = new ProxyItem("127.0.0.1", port, "", 0);
        local.localDpiRoute = true;
        if (forceApplyProxyChecked(local)) {
            localBaseDetachedForOverlay = false;
            Log.i(TAG, "LOCAL_BASE attached; Telegram protocol not yet verified");
        } else {
            Log.w(TAG, "LOCAL_BASE attach failed; keeping localBaseDetachedForOverlay=" + localBaseDetachedForOverlay);
        }
    }

    /** Called after Telegram's native proxy settings were cleared (deleteProxy / proxyErrorDialog). */
    public static void onTelegramProxyCleared() {
        final Context ctx = appContext;
        if (mainHandler != null && Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(ColgramProxyManager::onTelegramProxyCleared);
            return;
        }
        ProxyItem old = currentActiveProxy;
        currentActiveProxy = null;
        lastAppliedLocalDpiPort = -1;
        lastApplyAt = 0L;
        if (old != null && old.baseFront != null) {
            old.baseFront.close();
            old.baseFront = null;
        }
        colgramResetProxySignatureCached();
        if (ctx != null && !ColgramConfig.isWarpEnabled()) {
            ensureLocalBaseRoute(ctx);
        }
        notifyProxySettingsChanged();
    }

    /**
     * The settings row now reports the bypass instead of switching it, so tapping it has to do
     * something useful: confirm the listener is bound and accepting, and rebind it if it is not.
     *
     * The listener is the app's only permanent private route, and a dead 127.0.0.1:9876 with no
     * way to notice is how it failed silently before. The check runs off the main thread because
     * it opens a socket.
     */
    public static void recheckBypassListener() {
        lastSystemVpnCheckedAtMs = 0L;
        v2FallbackPins.clear();
        activeV2FallbackFingerprint = "";
        v2LocalProxyErrorStreak.set(0);
        if (ColgramDpiBypass.isV2RuntimeFallbackActive() && ColgramConfig.isNetPulseMobileV2Enabled()) {
            restoreV2FromRuntimeFallbackIfNeeded("user-recheck", currentV2TopologyFingerprint(), true);
            return;
        }
        if (isNetPulseV2()) {
            boolean liveExtVpn = reconcileLiveExternalVpnState(appContext, true);
            org.colgram.core.net.MasqueH2Engine.setCustomEdgeEndpoint(ColgramConfig.getCustomMasqueEdge());
            if (liveExtVpn) {
                if (appContext != null && shouldDetachLocalBaseForOverlay(appContext)) {
                    detachLocalBaseRouteForOverlay(appContext, "recheck-external-vpn");
                }
                executor.execute(() -> tgnetSoftResume("recheck-external-vpn-direct"));
                return;
            }
            boolean bound = org.colgram.core.net.MasqueH2Engine.isBound();
            if (!bound) {
                org.colgram.core.net.MasqueH2Engine.start(appContext);
            }
            if (!bound || localBaseDetachedForOverlay || isTgnetProxyDetached() || currentActiveProxy == null) {
                if (mainHandler != null && Looper.myLooper() != Looper.getMainLooper()) {
                    mainHandler.post(() -> ensureLocalBaseRoute(appContext));
                } else {
                    ensureLocalBaseRoute(appContext);
                }
            }
            org.colgram.core.net.MasqueH2Engine.onWakePulse();
            executor.execute(() -> tgnetSoftResume("recheck-v2-bypass"));
            return;
        }
        reconcileLiveExternalVpnState(appContext, true);
        if (localBaseDetachedForOverlay && appContext != null && !shouldDetachLocalBaseForOverlay(appContext)) {
            if (mainHandler != null && Looper.myLooper() != Looper.getMainLooper()) {
                mainHandler.post(() -> ensureLocalBaseRoute(appContext));
            } else {
                ensureLocalBaseRoute(appContext);
            }
        }
        localRouteUnavailableUntil = 0L;
        if (!isNetworkOffline()) {
            ColgramWarpMasqueTunnel.resetLocalBridgeFailStreak("user-recheck");
        }
        executor.execute(() -> {
            if (!ColgramDpiBypass.isBound()) {
                Log.w(TAG, "the desync listener is down; rebinding 127.0.0.1:"
                        + ColgramDpiBypass.activePort());
                ColgramDpiBypass.startImmediately();
                ColgramDpiBypass.awaitReady(10000);
                mainHandler.post(() -> ensureLocalBaseRoute(appContext));
            }
            int ping = testProxy("127.0.0.1", ColgramDpiBypass.activePort(), 350);
            Log.i(TAG, "desync listener re-check: bound=" + ColgramDpiBypass.isBound()
                    + ", ping=" + ping + "ms");
            Context context = appContext;
            ProxyItem active = currentActiveProxy;
            if (context != null && active != null && active.isLocalDpi() && !hasSystemVpn(context)
                    && !ColgramConfig.isWarpEnabled() && tgnetConnectionState() != TG_STATE_CONNECTED) {
                ColgramDpiBypass.clearTransientCooldowns();
                ColgramTelegramWsBridge.clearCooldowns();
                // CG37: Race-prewarm hot DC2+DC4 TLS 1.3 WSS sockets FIRST (<220ms) and immediately
                // soft-resume tgnet instead of blocking 4s+ on synchronous L3 SYN diagnostics!
                int hotReady = ColgramTelegramWsBridge.racePrewarmMainDcsBlocking(
                        ColgramDpiBypass.isCellularNetwork() ? 250L : 180L);
                tgnetSoftResume("local base recheck hotReady=" + hotReady);
                requestFreshDcAddresses("local base recheck");
                tgnetCheckConnection();
                if (hotReady == 0 && !ColgramTelegramWsBridge.hasWorkedOnCurrentNetwork()) {
                    executor.execute(() -> {
                        if (ColgramDpiBypass.probeStrictL3WhitelistStatus()
                                && ColgramDpiBypass.isInternalL3RelayRescueAllowed()
                                && getReachableRelays().isEmpty()) {
                            lastL3RelayRefreshAt = 0L;
                            triggerImmediateL3RelayRefresh();
                        }
                    });
                }
            }
        });
    }

    public static void disableProxy(Context context) {
        Context ctx = context != null ? context.getApplicationContext() : appContext;
        if (ctx == null) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            long requested = ColgramRouteEpoch.snapshot();
            mainHandler.post(() -> ColgramRouteEpoch.runIfCurrent(requested, () -> disableProxy(ctx)));
            return;
        }
        for (int account = 0; account < colgramAccountSlots; account++) {
            ctx.getSharedPreferences(account == 0 ? "mainconfig" : "mainconfig" + account, Context.MODE_PRIVATE)
                    .edit().putBoolean("proxy_enabled", false).apply();
        }
        ProxyItem old = currentActiveProxy;
        currentActiveProxy = null;
        lastAppliedLocalDpiPort = -1;
        lastApplyAt = 0L;
        if (old != null && old.baseFront != null) { old.baseFront.close(); old.baseFront = null; }
        if (proxySelectionStatus.startsWith("Прокси включён") || "выключен · активен WARP".equals(proxySelectionStatus)) {
            proxySelectionStatus = ColgramConfig.isWarpEnabled() ? "выключен · активен WARP" : "";
        }
        lastSystemVpnCheckedAtMs = 0L;
        if (shouldDetachLocalBaseForOverlay(ctx)) {
            detachLocalBaseRouteForOverlay(ctx, "disable-proxy-overlay");
        } else {
            ensureLocalBaseRoute(ctx);
        }
        notifyProxySettingsChanged();
    }

    /**
     * Synchronous wrapper around {@link #disableProxy(Context)} so callers switching into WARP
     * finish disabling any external proxy before starting the tunnel.
     */
    public static void disableProxySync(Context context) {
        final Context ctx = context != null ? context.getApplicationContext() : appContext;
        if (ctx == null) return;
        if (mainHandler == null) {
            Log.w(TAG, "disableProxySync: mainHandler unavailable");
            return;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            disableProxy(ctx);
            return;
        }
        final long requested = ColgramRouteEpoch.snapshot();
        final CountDownLatch done = new CountDownLatch(1);
        boolean posted = mainHandler.post(() -> {
            try {
                if (ColgramRouteEpoch.isCurrent(requested)) {
                    disableProxy(ctx);
                }
            } finally {
                done.countDown();
            }
        });
        if (!posted) {
            return;
        }
        try {
            if (!done.await(2_000L, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "disableProxySync timed out waiting for main looper");
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Publish Colgram's candidate proxies into Telegram's OWN persisted list.
     *
     * This used to inject ProxyInfo objects into the in-memory SharedConfig.proxyList only.
     * Two consequences made that useless: nothing was ever written to the "proxy_list"
     * preference, so the entries disappeared on the next start; and forceApplyProxy() calls
     * SharedConfig.loadProxyList(), which CLEARS proxyList and rebuilds it from that
     * preference - so Colgram's entries were wiped the first time it ran, and the stock
     * screen, the stock rotator and the drawer all saw an empty list. Going through
     * SharedConfig.addProxy() means the entries persist, de-duplicate, and are visible to
     * everything upstream.
     *
     * Outside bypass mode it also arms upstream's ProxyRotationController. That class checks every
     * entry with the native protocol checker and switches to the lowest-ping working one when
     * Telegram stalls in ConnectionStateConnectingToProxy. During a local bypass, candidates still
     * belong in the user's proxy list, but stock rotation must stay paused so it cannot replace the
     * active bypass route behind the user's back.
     */

    private static volatile long lastPublishedSignature = Long.MIN_VALUE;
    private static volatile long lastPublishedAt = 0L;
    private static volatile ProxyItem lastPublishedActive = null;
    private static final Runnable deferredPublishPoolRunnable = ColgramProxyManager::publishPoolToStock;

    /**
     * Synchronously projects all currently verified working proxies (with live green availability
     * and ping) onto {@code SharedConfig.proxyList} without hitting the 6s/10s background publish
     * debounce. Called on Connection Settings create/resume so re-entering the screen never shows
     * a zeroed or stale-red proxy list.
     */
    public static void hydrateStockProxyListNow() {
        if (!isNetPulseV2()) {
            markProxyScreenActive();
            if (getSelectableProxies().isEmpty()) {
                lastCatalogCycleFinishedAtMs = 0L;
                lastCatalogCycleCooldownMs = 0L;
                lastHealthyCatalogCheckAtMs = 0L;
            }
        }
        Context ctx = appContext;
        if (ctx == null) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(ColgramProxyManager::hydrateStockProxyListNow);
            return;
        }
        publishPoolToStockInternal(true);
    }

    private static void publishPoolToStock() {
        publishPoolToStockInternal(false);
    }

    private static void publishPoolToStockInternal(boolean forceImmediate) {
        Context ctx = appContext;
        if (ctx == null) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(() -> publishPoolToStockInternal(forceImmediate));
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (!forceImmediate && backgroundProxySelection != null && lastPublishedAt > 0 && now - lastPublishedAt < 6_000L) {
            mainHandler.removeCallbacks(deferredPublishPoolRunnable);
            mainHandler.postDelayed(deferredPublishPoolRunnable, Math.max(300L, 6_000L - (now - lastPublishedAt)));
            return;
        }
        mainHandler.removeCallbacks(deferredPublishPoolRunnable);
        List<ProxyItem> selectable = getSelectableProxies();
        long signature = 17L;
        int selectableCount = 0;
        for (ProxyItem p : selectable) {
            if (isPubliclySelectable(p)) {
                selectableCount++;
                if (selectableCount <= MAX_PUBLISHED_TO_STOCK) {
                    signature = signature * 31L + p.address.hashCode();
                    signature = signature * 31L + p.port;
                    signature = signature * 31L + p.type;
                    signature = signature * 31L + (p.pingMs / 25);
                }
            }
        }
        long dedupWindowMs = forceImmediate ? 2_000L : 10_000L;
        if (lastPublishedAt > 0 && now >= lastPublishedAt && (now - lastPublishedAt) < dedupWindowMs
                && signature == lastPublishedSignature && currentActiveProxy == lastPublishedActive) {
            hydrateExistingStockRuntimeStatus(selectable);
            return;
        }
        lastPublishedSignature = signature;
        lastPublishedAt = now;
        lastPublishedActive = currentActiveProxy;
        try {
            disableStockRotation(ctx);
            Class<?> scClass = Class.forName("org.telegram.messenger.SharedConfig");
            Class<?> piClass = Class.forName("org.telegram.messenger.SharedConfig$ProxyInfo");
            Class<?> psClass = Class.forName("org.telegram.utils.proxy.ProxySettings");
            scClass.getDeclaredMethod("loadProxyList").invoke(null);
            removeInternalLoopbackProxies(scClass);
            removeUnselectableManagedProxies(scClass);
            java.lang.reflect.Constructor<?> constructor = piClass.getConstructor(psClass);
            Method addProxy = scClass.getDeclaredMethod("addProxy", piClass);
            java.util.Set<String> managed = readProxyIdentities(KEY_MANAGED_PROXIES);
            java.util.List<String> recentManaged = new ArrayList<>();
            long publishedAtMs = SystemClock.elapsedRealtime();
            int published = 0;
            for (ProxyItem p : selectable) {
                if (!isPubliclySelectable(p)) continue;
                if (published >= MAX_PUBLISHED_TO_STOCK) break;
                Object settings = buildProxyListSettings(p);
                if (settings == null) continue;
                Object info = addProxy.invoke(null, constructor.newInstance(settings));
                if (info == null) continue;
                info.getClass().getField("available").setBoolean(info, true);
                info.getClass().getField("checking").setBoolean(info, false);
                info.getClass().getField("ping").setLong(info, p.pingMs);
                info.getClass().getField("availableCheckTime").setLong(info, publishedAtMs);
                if (!isManuallySavedProxy(p)) {
                    String id = proxyIdentity(p);
                    managed.add(id);
                    recentManaged.add(id);
                }
                published++;
            }
            if (managed.size() > HARVEST_MEMORY_LIMIT) {
                java.util.Set<String> trimmed = new java.util.LinkedHashSet<>(HARVEST_MEMORY_LIMIT);
                for (String id : recentManaged) {
                    if (trimmed.size() >= HARVEST_MEMORY_LIMIT) break;
                    trimmed.add(id);
                }
                for (String id : managed) {
                    if (trimmed.size() >= HARVEST_MEMORY_LIMIT) break;
                    trimmed.add(id);
                }
                managed = trimmed;
            }
            sortStockProxyListAscendingByPing(scClass, piClass);
            ctx.getSharedPreferences(PROXY_PREFS, Context.MODE_PRIVATE).edit()
                    .putStringSet(KEY_MANAGED_PROXIES, managed).apply();
            scClass.getDeclaredMethod("saveProxyList").invoke(null);
            Log.i(TAG, "published " + published + " protocol-verified proxy choices");
            // Only Colgram's generation-owned selection/rotation may activate pool entries.
            // Stock rotation has no ownership token and must not race an explicit Direct/WARP.
        } catch (Throwable error) {
            Log.e(TAG, "publishPoolToStock error", error);
        }
    }

    /** Re-applies live verified availability/ping onto existing SharedConfig.proxyList objects without disk I/O. */
    private static void hydrateExistingStockRuntimeStatus(List<ProxyItem> selectable) {
        if (selectable == null || selectable.isEmpty()) return;
        try {
            Class<?> scClass = Class.forName("org.telegram.messenger.SharedConfig");
            Class<?> piClass = Class.forName("org.telegram.messenger.SharedConfig$ProxyInfo");
            Object listObj = scClass.getDeclaredField("proxyList").get(null);
            if (!(listObj instanceof List)) return;
            java.util.HashMap<String, ProxyItem> byKey = new java.util.HashMap<>(selectable.size() * 2);
            for (ProxyItem p : selectable) {
                if (p == null || !isPubliclySelectable(p)) continue;
                byKey.putIfAbsent(p.type + "|" + p.address + "|" + p.port, p);
            }
            if (byKey.isEmpty()) return;
            Field availField = piClass.getField("available");
            Field checkingField = piClass.getField("checking");
            Field pingField = piClass.getField("ping");
            Field checkTimeField = piClass.getField("availableCheckTime");
            long now = SystemClock.elapsedRealtime();
            List<?> stockList = (List<?>) listObj;
            synchronized (stockList) {
                for (Object info : stockList) {
                    ProxyItem parsed = itemFromProxyInfo(info);
                    if (parsed == null) continue;
                    ProxyItem verified = byKey.get(parsed.type + "|" + parsed.address + "|" + parsed.port);
                    if (verified != null) {
                        availField.setBoolean(info, true);
                        checkingField.setBoolean(info, false);
                        if (verified.pingMs > 0) {
                            pingField.setLong(info, verified.pingMs);
                        }
                        checkTimeField.setLong(info, Math.max(1L, verified.lastCheckAt > 0L ? verified.lastCheckAt : now));
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void sortStockProxyListAscendingByPing(Class<?> scClass, Class<?> piClass) {
        try {
            Object listObj = scClass.getDeclaredField("proxyList").get(null);
            Object currentObj = scClass.getDeclaredField("currentProxy").get(null);
            if (!(listObj instanceof List)) return;
            @SuppressWarnings("unchecked")
            List<Object> stockList = (List<Object>) listObj;
            final Field availField = piClass.getField("available");
            final Field pingField = piClass.getField("ping");
            synchronized (stockList) {
                stockList.sort((a, b) -> {
                    if (a == b) return 0;
                    if (a == currentObj) return -1;
                    if (b == currentObj) return 1;
                    if (a == null) return 1;
                    if (b == null) return -1;
                    try {
                        boolean availA = availField.getBoolean(a);
                        boolean availB = availField.getBoolean(b);
                        if (availA != availB) return availA ? -1 : 1;
                        long pingA = pingField.getLong(a);
                        long pingB = pingField.getLong(b);
                        long effA = pingA > 0L ? pingA : Long.MAX_VALUE;
                        long effB = pingB > 0L ? pingB : Long.MAX_VALUE;
                        return Long.compare(effA, effB);
                    } catch (Throwable ignored) {
                        return 0;
                    }
                });
            }
        } catch (Throwable ignored) {
        }
    }

    private static final String KEY_MANAGED_PROXIES = "managed_proxy_identities";
    private static final String KEY_MANUAL_PROXIES = "manual_proxy_identities";

    private static java.util.Set<String> readProxyIdentities(String key) {
        Context ctx = appContext;
        return ctx == null ? new java.util.HashSet<>() : new java.util.HashSet<>(
                ctx.getSharedPreferences(PROXY_PREFS, Context.MODE_PRIVATE)
                        .getStringSet(key, Collections.emptySet()));
    }

    private static String proxyIdentity(ProxyItem proxy) {
        String existing = proxy.cachedIdentity;
        if (existing != null) return existing;
        try {
            String identity = proxy.type + "|" + proxy.address + "|" + proxy.port
                    + "|" + proxy.secret + "|" + proxy.user + "|" + proxy.password;
            byte[] hash = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(64);
            for (byte part : hash) result.append(String.format(java.util.Locale.ROOT, "%02x", part & 255));
            String computed = result.toString();
            proxy.cachedIdentity = computed;
            return computed;
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void rememberManualProxy(ProxyItem proxy) {
        if (appContext == null || isInternalLoopbackEndpoint(proxy)) return;
        java.util.Set<String> manual = readProxyIdentities(KEY_MANUAL_PROXIES);
        manual.add(proxyIdentity(proxy));
        appContext.getSharedPreferences(PROXY_PREFS, Context.MODE_PRIVATE).edit()
                .putStringSet(KEY_MANUAL_PROXIES, manual).apply();
    }

    /** Only the manual editor/link flow may promote a saved entry to a user-owned record. */
    public static void markManuallySavedProxy(Context context, Object proxyInfo) {
        if (context == null) return;
        ProxyItem proxy = itemFromProxyInfo(proxyInfo);
        if (proxy == null) return;
        if (appContext == null) appContext = context.getApplicationContext();
        rememberManualProxy(proxy);
    }

    private static boolean isManuallySavedProxy(ProxyItem proxy) {
        if (readProxyIdentities(KEY_MANUAL_PROXIES).contains(proxyIdentity(proxy))) return true;
        Context ctx = appContext;
        if (ctx == null || everHarvested(proxy.address, proxy.port)) return false;
        try {
            SharedPreferences prefs = ctx.getSharedPreferences("mainconfig", Context.MODE_PRIVATE);
            return !safePrefBoolean(prefs, "proxy_auto_applied", false)
                    && proxy.address.equals(safePrefString(prefs, "proxy_ip", ""))
                    && proxy.port == safePrefInt(prefs, "proxy_port", 0)
                    && proxy.type == safePrefInt(prefs, "proxy_type", -1);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static ProxyItem itemFromProxyInfo(Object info) {
        if (info == null) return null;
        try {
            Object settings = info.getClass().getField("settings").get(info);
            Class<?> type = settings.getClass();
            String name = String.valueOf(type.getMethod("getType").invoke(settings));
            return new ProxyItem(String.valueOf(type.getMethod("getAddress").invoke(settings)),
                    ((Number) type.getMethod("getPort").invoke(settings)).intValue(),
                    String.valueOf(type.getMethod("getSecret").invoke(settings)),
                    "WEB".equals(name) ? 2 : "MTPROTO".equals(name) ? 1 : 0,
                    String.valueOf(type.getMethod("getUser").invoke(settings)),
                    String.valueOf(type.getMethod("getPassword").invoke(settings)));
        } catch (Throwable ignored) { return null; }
    }

    /** Manual entries remain editable; harvested candidates are visible only while verified. */
    public static boolean isProxyCatalogVisible(Object proxyInfo) {
        ProxyItem item = itemFromProxyInfo(proxyInfo);
        if (item == null || isInternalLoopbackEndpoint(item)) return false;
        if (readProxyIdentities(KEY_MANUAL_PROXIES).contains(proxyIdentity(item))) return true;
        // An older version persisted feed entries without provenance. Do not assume an
        // unknown row is a user-owned route, and do not remove it until proven managed.
        return isPubliclySelectable(findPoolCandidate(item));
    }

    /** Stock pings cannot independently age out managed rows that the catalog verifies. */
    public static boolean usesCatalogVerifier(Object proxyInfo) {
        ProxyItem item = itemFromProxyInfo(proxyInfo);
        return item != null && item.type != 2 && everHarvested(item.address, item.port)
                && !readProxyIdentities(KEY_MANUAL_PROXIES).contains(proxyIdentity(item));
    }

    private static void removeUnselectableManagedProxies(Class<?> sharedConfigClass) throws Exception {
        Object value = sharedConfigClass.getDeclaredField("proxyList").get(null);
        if (!(value instanceof List)) return;
        List<?> list = (List<?>) value;
        Object current = sharedConfigClass.getDeclaredField("currentProxy").get(null);
        synchronized (list) {
            for (int index = list.size() - 1; index >= 0; index--) {
                Object info = list.get(index);
                if (isProxyCatalogVisible(info)) continue;
                ProxyItem hidden = itemFromProxyInfo(info);
                if (hidden == null || !everHarvested(hidden.address, hidden.port)
                        && !readProxyIdentities(KEY_MANAGED_PROXIES).contains(proxyIdentity(hidden))) continue;
                list.remove(index);
                if (current == info) sharedConfigClass.getDeclaredField("currentProxy").set(null, null);
            }
        }
    }

    /** Feed stock protocol verdicts back into the shared candidate state, not a parallel fiction. */
    public static void onStockProxyCheckResult(Object proxyInfo, long time) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(() -> onStockProxyCheckResult(proxyInfo, time));
            return;
        }
        ProxyItem identity = itemFromProxyInfo(proxyInfo);
        if (identity == null) return;
        ProxyItem item = findPoolCandidate(identity);
        if (item == null && identity.equals(currentActiveProxy)) item = currentActiveProxy;
        if (item == null) return;
        if (item != currentActiveProxy && usesCatalogVerifier(proxyInfo)) return;
        // The stock checker tests the public identity, never our process-local chain front.
        if (item.chainPort > 0 || item.chainRelay != null || item.mimicActive) return;
        if (time < 0 && item == currentActiveProxy && isTelegramConnected()) return;
        item.pingMs = time >= 0 ? (int) Math.min(Integer.MAX_VALUE, time) : -2;
        if (time >= 0) {
            item.verifiedEndpoint = probeEndpoint(item);
            if (isViaLocalBypass(proxyInfo)) {
                item.reachability = ProxyItem.Reachability.VIA_LOCAL_BYPASS;
            } else if (item.reachability == ProxyItem.Reachability.UNKNOWN) {
                item.reachability = ProxyItem.Reachability.DIRECT;
            }
        } else if (item != currentActiveProxy || !isTelegramConnected()) {
            stockProxyViaLocalBypass.remove(proxyIdentity(item));
            item.reachability = ProxyItem.Reachability.DEAD;
        }
        onVerdict(item, time >= 0);
    }

    private static void updateSharedConfigProxyState(ProxyItem proxy) {
        try {
            disableStockRotation(appContext);
            Class<?> scClass = Class.forName("org.telegram.messenger.SharedConfig");
            Class<?> piClass = Class.forName("org.telegram.messenger.SharedConfig$ProxyInfo");
            Class<?> psClass = Class.forName("org.telegram.utils.proxy.ProxySettings");

            // Preserve in-memory SharedConfig.proxyList runtime availability/ping fields instead
            // of forcing proxyListLoaded=false (which cleared all ProxyInfo verdicts to red Unavailable).
            scClass.getDeclaredMethod("loadProxyList").invoke(null);
            int removedLoopback = removeInternalLoopbackProxies(scClass);
            boolean currentWasCleared = false;

            Object settings = buildProxyListSettings(proxy);
            if (settings != null) {
                java.lang.reflect.Constructor<?> piCtor = piClass.getConstructor(psClass);
                Method addProxy = scClass.getDeclaredMethod("addProxy", piClass);
                Object info = addProxy.invoke(null, piCtor.newInstance(settings));
                if (info != null && !isInternalLoopbackEndpoint(proxy)) {
                    Field current = scClass.getDeclaredField("currentProxy");
                    current.setAccessible(true);
                    current.set(null, info);
                    if (proxy != null && proxy.isAvailable && proxy.pingMs > 0) {
                        try {
                            info.getClass().getField("available").setBoolean(info, true);
                            info.getClass().getField("checking").setBoolean(info, false);
                            info.getClass().getField("ping").setLong(info, proxy.pingMs);
                            info.getClass().getField("availableCheckTime").setLong(info, SystemClock.elapsedRealtime());
                        } catch (Throwable ignored) {}
                    }
                }
            } else if (isInternalLoopbackEndpoint(proxy)) {
                Field current = scClass.getDeclaredField("currentProxy");
                current.setAccessible(true);
                if (current.get(null) != null) {
                    current.set(null, null);
                    currentWasCleared = true;
                }
            }
            hydrateExistingStockRuntimeStatus(getSelectableProxies());
            boolean skipLoopbackSave = isInternalLoopbackEndpoint(proxy)
                    && proxy.effectivePort() == org.colgram.core.net.MasqueH2Engine.DEFAULT_LOCAL_PORT
                    && removedLoopback == 0
                    && !currentWasCleared
                    && (!isTgAppInitedSafe() || isMainconfigLoopbackEnabled(appContext, proxy.effectivePort()));
            if (!skipLoopbackSave) {
                scClass.getDeclaredMethod("saveProxyList").invoke(null);
            }
            if (isInternalLoopbackEndpoint(proxy) || proxy == dcRemapItem) {
                disableStockRotation(appContext);
            } else {
                enableStockRotation(appContext);
            }
        } catch (Throwable t) {
            Log.e(TAG, "SharedConfig proxy state error", t);
        }
    }

    private static boolean isTgAppInitedSafe() {
        try {
            ensureTgReflection();
            if (tgAlApplicationInited == null) return false;
            return tgAlApplicationInited.getBoolean(null);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isMainconfigLoopbackEnabled(Context ctx, int port) {
        if (ctx == null) return false;
        try {
            SharedPreferences prefs = ctx.getSharedPreferences("mainconfig", Context.MODE_PRIVATE);
            return safePrefBoolean(prefs, "proxy_enabled", false)
                    && "127.0.0.1".equals(safePrefString(prefs, "proxy_ip", ""))
                    && safePrefInt(prefs, "proxy_port", 0) == port;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static final long NOTIFY_DEBOUNCE_MS = 1_200L;
    private static volatile long lastNotifyAt = 0L;
    private static final AtomicBoolean notifyPending = new AtomicBoolean(false);

    public static void notifyProxySettingsChanged() {
        if (mainHandler == null) return;
        long elapsed = safeClockMs() - lastNotifyAt;
        if (elapsed >= NOTIFY_DEBOUNCE_MS) {
            notifyPending.set(false);
            try {
                if (Looper.myLooper() != Looper.getMainLooper()) {
                    mainHandler.post(ColgramProxyManager::dispatchProxySettingsChanged);
                    return;
                }
            } catch (Throwable ignored) {
                mainHandler.post(ColgramProxyManager::dispatchProxySettingsChanged);
                return;
            }
            dispatchProxySettingsChanged();
            return;
        }
        if (notifyPending.compareAndSet(false, true)) {
            mainHandler.postDelayed(() -> {
                if (notifyPending.compareAndSet(true, false)) {
                    dispatchProxySettingsChanged();
                }
            }, Math.max(100L, NOTIFY_DEBOUNCE_MS - elapsed));
        }
    }

    private static void dispatchProxySettingsChanged() {
        lastNotifyAt = safeClockMs();
        if (mainHandler == null) return;
        try {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                mainHandler.post(ColgramProxyManager::dispatchProxySettingsChanged);
                return;
            }
        } catch (Throwable ignored) {
            mainHandler.post(ColgramProxyManager::dispatchProxySettingsChanged);
            return;
        }
        try {
            ensureTgReflection();
            if (tgNcGetGlobalInstance == null || tgNcProxyChangedId == null || tgNcPostNotificationName == null) return;
            Object globalNc = tgNcGetGlobalInstance.invoke(null);
            int changed = tgNcProxyChangedId.getInt(null);
            tgNcPostNotificationName.invoke(globalNc, changed, new Object[0]);
        } catch (Throwable ignored) {}
    }

    /**
     * Remove loopback listeners left in Telegram's serialized proxy list by older builds.
     * A 127.0.0.1:<ephemeral-port> entry is private to this process and cannot be an external
     * proxy; keeping it in SharedConfig makes it look like the harvested pool consists of dead
     * proxies and restores a stale port after restart.
     */
    private static int removeInternalLoopbackProxies(Class<?> sharedConfigClass) {
        if (sharedConfigClass == null) return 0;
        try {
            Field listField = sharedConfigClass.getDeclaredField("proxyList");
            listField.setAccessible(true);
            Object value = listField.get(null);
            if (!(value instanceof List)) return 0;

            List<?> proxyList = (List<?>) value;
            int removed = 0;
            synchronized (proxyList) {
                // Reverse-index removal avoids fail-fast iterators while Telegram has a
                // previously queued controller callback. Nulls also break saveProxyList's sort.
                for (int i = proxyList.size() - 1; i >= 0; i--) {
                    Object item = proxyList.get(i);
                    if (item == null || isLoopbackProxyInfo(item)) {
                        proxyList.remove(i);
                        removed++;
                    }
                }
            }

            boolean changed = removed > 0;
            Field currentField = sharedConfigClass.getDeclaredField("currentProxy");
            currentField.setAccessible(true);
            Object current = currentField.get(null);
            if (current != null && isLoopbackProxyInfo(current)) {
                currentField.set(null, null);
                changed = true;
            }
            if (changed) {
                sharedConfigClass.getDeclaredMethod("saveProxyList").invoke(null);
                Log.i(TAG, "removed " + removed + " stale loopback proxy entries from Telegram's saved list");
            }
            return removed;
        } catch (Throwable t) {
            Log.w(TAG, "could not clean stale loopback entries from Telegram's proxy list: " + t);
            return 0;
        }
    }

    private static boolean isLoopbackProxyInfo(Object proxyInfo) {
        if (proxyInfo == null) return false;
        try {
            Field settingsField = proxyInfo.getClass().getField("settings");
            Object settings = settingsField.get(proxyInfo);
            if (settings == null) return false;
            Method addressMethod = settings.getClass().getMethod("getAddress");
            return isLoopbackHost(String.valueOf(addressMethod.invoke(settings)));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void enableStockRotation(Context ctx) {
        try {
            if (!ColgramConfig.isAutoProxyEnabled() || isUserProxyDisabled()
                    || currentActiveProxy == null || !isFreshProtocolVerified(currentActiveProxy)) return;
            // Refuse whenever something else owns the route. This function is the only writer of the
            // flag, so a guard here covers every call site at once - and the call sites could not
            // each be trusted to know, because the two that fire from the publication path are
            // background tasks running against state that was true when they started and is not now.
            //
            // WARP, the local desync listener and the direct remap each replace the whole route, and
            // Telegram's rotator will pick a node and hand the phone to it. That is how the proxy
            // switched itself on beside a WARP tunnel the user had just turned on.
            if (ColgramConfig.isWarpEnabled()) {
                Log.i(TAG, "WARP owns the route; leaving Telegram's rotator paused");
                return;
            }
            if (currentActiveProxy != null
                    && ((currentActiveProxy.isLocalDpi() && localBypassUsable())
                    || isInternalLoopbackEndpoint(currentActiveProxy)) || isDcRemapActive()) {
                Log.i(TAG, "a Colgram route owns traffic; leaving Telegram's rotator paused");
                return;
            }
            // The latch, not the live route. disableStockRotation() is called from the bypass
            // start path and enableStockRotation() runs from the pool-publication path a few
            // milliseconds later - before forceApplyProxy() has set currentActiveProxy. The guard
            // above reads null there and lets the rotator back on, which is the flip-flop measured
            // on the device four times in ten seconds:
            //
            //   20:09:30.175  Telegram stock rotation paused while a Colgram bypass route owns traffic
            //   20:09:30.186  Telegram's own proxy checker and rotator enabled
            //   20:09:30.357  Telegram stock rotation paused while a Colgram bypass route owns traffic
            //   20:09:30.358  Telegram's own proxy checker and rotator enabled
            //
            // Whichever won last decided the proxy behaviour. Only his hand on the proxy row or an
            // explicit teardown clears the latch.
            if (stockRotationPausedByColgram) {
                Log.i(TAG, "Colgram still owns the route; leaving Telegram's rotator paused");
                return;
            }
            Class<?> scClass = Class.forName("org.telegram.messenger.SharedConfig");
            Field enabled = scClass.getDeclaredField("proxyRotationEnabled");
            enabled.setAccessible(true);
            if (enabled.getBoolean(null)) return;
            enabled.setBoolean(null, true);
            // SharedConfig.loadConfig() reads this key from the "userconfing" file - that
            // spelling is upstream's, not a typo of mine - not from mainconfig.
            ctx.getSharedPreferences("userconfing", Context.MODE_PRIVATE).edit()
                    .putBoolean("proxyRotationEnabled", true).apply();
            Log.i(TAG, "Telegram's own proxy checker and rotator enabled");
        } catch (Throwable t) {
            Log.w(TAG, "could not enable stock proxy rotation: " + t.getMessage());
        }
    }

    private static boolean isLoopbackHost(String host) {
        if (host == null) return false;
        String normalized = host.trim();
        return normalized.startsWith("127.")
                || "::1".equals(normalized)
                || "0:0:0:0:0:0:0:1".equalsIgnoreCase(normalized)
                || "localhost".equalsIgnoreCase(normalized);
    }

    private static boolean isInternalLoopbackEndpoint(ProxyItem proxy) {
        return proxy != null && isLoopbackHost(proxy.address);
    }

    private static void disableStockRotation(Context ctx) {
        if (ctx == null) return;
        try {
            stockRotationPausedByColgram = true;
            Class<?> scClass = Class.forName("org.telegram.messenger.SharedConfig");
            Field enabled = scClass.getDeclaredField("proxyRotationEnabled");
            enabled.setAccessible(true);
            enabled.setBoolean(null, false);
            ctx.getSharedPreferences("userconfing", Context.MODE_PRIVATE).edit()
                    .putBoolean("proxyRotationEnabled", false).apply();
            Log.i(TAG, "Telegram stock rotation paused while a Colgram bypass route owns traffic");
        } catch (Throwable t) {
            Log.w(TAG, "could not pause stock rotation: " + t.getMessage());
        }
    }

    /**
     * Entry point kept for the patched call sites (login screen, proxy list screen).
     */
    public static void populateSharedConfigProxies() {
        if (isNetPulseV2() && !manualCatalogScanRequested && !isProxySelectionPending()) {
            ProxyItem active = currentActiveProxy;
            if (active == null || active.isLocalDpi()) {
                return;
            }
        }
        if (verifiedPool.isEmpty()) {
            initVerifiedPool();
        }
        mainHandler.post(() -> publishPoolToStock());
    }

    private static boolean containsProxy(ProxyItem item) {
        synchronized (verifiedPool) {
            for (ProxyItem p : verifiedPool) {
                if (p.equals(item)) return true;
            }
        }
        return false;
    }

    public static ProxyItem getCurrentActiveProxy() { return currentActiveProxy; }
    public static List<ProxyItem> getVerifiedPool() {
        List<ProxyItem> result = snapshotVerifiedPool();
        sortCandidates(result);
        return result;
    }

    /** Entries the native protocol checker actually confirmed working. */
    public static int getAliveCount() {
        int c = 0;
        for (ProxyItem p : snapshotVerifiedPool()) if (isFreshProtocolVerified(p)) c++;
        return c;
    }

    /** Entries that have been checked and failed, with no relay that can reach them either. */
    public static int getDeadCount() {
        int c = 0;
        synchronized (verifiedPool) {
            for (ProxyItem p : verifiedPool) {
                if (p.chainRelay != null) continue;
                if (p.pingMs == -2 || p.tcpMs == -2) c++;
            }
        }
        return c;
    }

    /** Entries no verdict exists for yet. */
    public static int getUncheckedCount() {
        int c = 0;
        synchronized (verifiedPool) {
            for (ProxyItem p : verifiedPool) if (p.pingMs == -1 && p.tcpMs == -1) c++;
        }
        return c;
    }

    /** Entries a direct socket cannot reach but a relay can: usable only through a chain. */
    public static int getChainedCount() {
        int c = 0;
        synchronized (verifiedPool) {
            for (ProxyItem p : verifiedPool) if (p.chainRelay != null) c++;
        }
        return c;
    }

    /** Tunnels currently known to answer from here. */
    public static int getRelayCount() {
        int c = 0;
        synchronized (relayPool) {
            for (ColgramProxyChain.Relay r : relayPool) if (!r.dead && r.rttMs >= 0) c++;
        }
        return c;
    }

    static final int MAX_L3_HARVEST_FEEDS_PER_PASS = 3;
    static final int MAX_L3_HARVEST_RELAYS_PER_PASS = 48;
    static final int L3_RELAY_PROBE_SOCKS_TIMEOUT_MS = 2_500;
    static final int L3_RELAY_PROBE_HTTP_TIMEOUT_MS = 2_800;
    static final long L3_HARVEST_WAVE_AWAIT_MS = 6_500L;
    private static final long L3_RELAY_REFRESH_COOLDOWN_MS = 90_000L;
    private static final long DEAD_RELAY_TTL_MS = 180_000L;
    private static final long L3_EMERGENCY_WARP_COOLDOWN_MS = 30_000L;
    private static final int TIER2_RELAY_RTT_OFFSET_MS = 600;
    private static volatile long lastL3RelayRefreshAt = 0L;
    private static volatile long lastEmergencyWarpProbeAt = 0L;
    private static volatile boolean autoWarpL3FallbackActive = false;
    private static volatile int l3RelayRound = 0;
    private static volatile int l3ZeroRelayStreak = 0;
    private static final java.util.concurrent.atomic.AtomicBoolean l3FirstWinnerSignaled =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final java.util.Map<String, Long> deadRelayUntil =
            new java.util.concurrent.ConcurrentHashMap<>();

    static int relayProbeTimeoutMs(boolean socks) {
        return socks ? L3_RELAY_PROBE_SOCKS_TIMEOUT_MS : L3_RELAY_PROBE_HTTP_TIMEOUT_MS;
    }

    /**
     * CG38 Universal Auto WARP MASQUE H2 Rescue predicate: spins up the zero-VPN-permission local
     * SOCKS5 WARP MASQUE H2 bridge ({@code 127.0.0.1:<port>}) whenever strict-L3 carrier blocking is
     * confirmed with zero direct Layer-1 success and no user VPN/WARP already active.
     */
    static boolean shouldAutoStartWarpMasqueLocalBridge(
            boolean strictL3Detected,
            boolean directWorkedOnEpoch,
            boolean userWarpEnabled,
            boolean externalSystemVpn,
            boolean overlayVpnActive,
            boolean networkOffline,
            boolean rescueAllowed) {
        return strictL3Detected && !directWorkedOnEpoch && !userWarpEnabled
                && !externalSystemVpn && !overlayVpnActive && !networkOffline && rescueAllowed;
    }

    static boolean maybeStartAutoWarpMasqueH2LocalBridge(Context ctx) {
        boolean strictL3 = ColgramDpiBypass.isStrictL3WhitelistDetected()
                || (ColgramDpiBypass.isCellularNetwork()
                        && ColgramDpiBypass.hasRecentPersistedStrictL3Hint());
        boolean directWorked = ColgramDpiBypass.isDirectAlreadyWorkingOnEpoch(ColgramDpiBypass.currentNetworkEpoch());
        boolean userWarp = ColgramConfig.isWarpEnabled() || ColgramWarpTunnel.isUp();
        boolean extVpn = hasSystemVpn(ctx);
        boolean overlay = ColgramDpiBypass.isOverlayVpnActive();
        boolean rescueAllowed = ColgramConfig.isAutoProxyEnabled() || ColgramDpiBypass.isInternalL3RelayRescueAllowed();
        if (!shouldAutoStartWarpMasqueLocalBridge(
                strictL3, directWorked, userWarp, extVpn, overlay, defaultNetworkLost, rescueAllowed)) {
            return false;
        }
        if (ColgramWarpMasqueTunnel.isLocalSocksBridgeActive()) {
            if (ColgramWarpMasqueTunnel.shouldRecycleUnhealthyLocalBridge(
                    true,
                    ColgramWarpMasqueTunnel.isLocalSocksBridgeHealthy(),
                    ColgramWarpMasqueTunnel.isLocalSocksBridgeOpenAndUnwedged())) {
                ColgramWarpMasqueTunnel.recycleLocalBridgeCarrierRateLimited("unhealthy-bridge");
            }
            return true;
        }
        ColgramWarpMasqueTunnel.startLocalSocksBridgeAsync(ctx, ColgramProxyManager::onWarpMasqueLocalBridgeReady);
        return true;
    }

    static void onWarpMasqueLocalBridgeReady() {
        int port = ColgramWarpMasqueTunnel.activeLocalSocksPort();
        if (port <= 0) return;
        l3ZeroRelayStreak = 0;
        ColgramDpiBypass.notifyL3RelayReady();
        ColgramDpiBypass.clearTransientCooldowns();
        ColgramTelegramWsBridge.prewarmMasqueDirectMtprotoAsync(port);
        try {
            Log.i(TAG, "CG40 auto WARP MASQUE H2 local relay ready at 127.0.0.1:" + port + " (direct MTProto)");
        } catch (Throwable ignored) {}
        if (appContext != null && ColgramDpiBypass.isStrictL3WhitelistDetected() && !isTelegramConnected()) {
            executor.execute(() -> tgnetSoftResume("warp-masque-h2-ready"));
        }
    }

    static ColgramProxyChain.Relay activeWarpMasqueLocalRelayForTest() {
        return activeWarpMasqueLocalRelay();
    }

    private static ColgramProxyChain.Relay activeWarpMasqueLocalRelay() {
        if (!ColgramDpiBypass.isStrictL3WhitelistDetected()) return null;
        if (ColgramConfig.isWarpEnabled() || hasSystemVpn(appContext) || ColgramDpiBypass.isOverlayVpnActive()) {
            return null;
        }
        if (!ColgramWarpMasqueTunnel.isLocalSocksBridgeHealthy()
                && !ColgramWarpMasqueTunnel.isLocalSocksBridgeOpenAndUnwedged()) {
            return null;
        }
        int port = ColgramWarpMasqueTunnel.activeLocalSocksPort();
        if (port <= 0) return null;
        ColgramProxyChain.Relay relay = new ColgramProxyChain.Relay("127.0.0.1", port, true);
        relay.rttMs = 1;
        relay.dead = false;
        return relay;
    }

    private static boolean hasAnyActiveVpnTransport(Context ctx) {
        if (ctx == null) return false;
        try {
            ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
            if (cm == null) return false;
            Network active = cm.getActiveNetwork();
            if (active != null) {
                android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                if (caps != null && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                    return true;
                }
            }
            Network[] all = cm.getAllNetworks();
            if (all != null) {
                for (Network net : all) {
                    if (net == null) continue;
                    android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                    if (caps != null && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * When strict-L3 LTE has zero live relays for >= 8s, immediately starts the zero-VPN-permission
     * local WARP MASQUE H2 SOCKS5 bridge (and, if no VPN transport is active and consent was not
     * revoked, considers full-tunnel WARP/MASQUE as emergency fallback without ever touching an
     * active third-party VPN).
     */
    public static void triggerEmergencyWarpProbeIfAvailable() {
        if (isNetPulseV2()) return;
        final Context ctx = appContext;
        if (ctx == null || ColgramConfig.isWarpEnabled() || ColgramWarpTunnel.isUp()) {
            return;
        }
        if (hasAnyActiveVpnTransport(ctx)
                || ColgramWarpMasqueTunnel.hasAuthoritativeExternalVpn(ctx)
                || hasSystemVpn(ctx)
                || hasThirdPartyVpn(ctx)) {
            return;
        }
        maybeStartAutoWarpMasqueH2LocalBridge(ctx);
        if (!ColgramWarpTunnel.isBackendAvailable()) {
            return;
        }
        String sysSt = ColgramCallSocksTunnel.systemDpiStatus(ctx);
        if (ColgramDpiBypass.activeSystemDpiVpn() != null
                || "starting".equals(sysSt) || "running".equals(sysSt)) {
            return;
        }
        long now = safeClockMs();
        if (lastEmergencyWarpProbeAt > 0L && now - lastEmergencyWarpProbeAt < L3_EMERGENCY_WARP_COOLDOWN_MS) {
            return;
        }
        lastEmergencyWarpProbeAt = now;
        try {
            if (ColgramWarpMasqueTunnel.hasRevokedMarker(ctx)
                    || hasAnyActiveVpnTransport(ctx)
                    || ColgramWarpMasqueTunnel.hasAuthoritativeExternalVpn(ctx)
                    || hasSystemVpn(ctx)
                    || hasThirdPartyVpn(ctx)
                    || ColgramWarpMasqueTunnel.isLocalSocksBridgeActive()) {
                return;
            }
            Log.w(TAG, "strict-L3 0-relay: triggering emergency WARP/MASQUE L3 fallback");
            final long epoch = ColgramRouteEpoch.snapshot();
            executor.execute(() -> {
                try {
                    String st = ColgramCallSocksTunnel.systemDpiStatus(ctx);
                    if (!ColgramWarpMasqueTunnel.hasRevokedMarker(ctx)
                            && !hasAnyActiveVpnTransport(ctx)
                            && !ColgramWarpMasqueTunnel.hasAuthoritativeExternalVpn(ctx)
                            && !hasSystemVpn(ctx)
                            && !hasThirdPartyVpn(ctx)
                            && !ColgramDpiBypass.isOverlayVpnActive()
                            && ColgramDpiBypass.activeSystemDpiVpn() == null
                            && !"starting".equals(st) && !"running".equals(st)
                            && ColgramDpiBypass.isStrictL3WhitelistDetected()
                            && !ColgramWarpMasqueTunnel.isLocalSocksBridgeActive()
                            && getReachableRelays().isEmpty()
                            && !isTelegramConnected()
                            && !ColgramWarpTunnel.isUp()) {
                        ColgramWarpTunnel.bringUp(ctx, epoch);
                        if (ColgramWarpTunnel.isUp()) {
                            autoWarpL3FallbackActive = true;
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "emergency WARP/MASQUE L3 fallback unavailable: " + t.getMessage());
                }
            });
        } catch (Throwable ignored) {}
    }

    private static final AtomicBoolean coldStartLocalBaseRouteEnsured = new AtomicBoolean(false);

    private static long safeElapsedRealtime() {
        try {
            return SystemClock.elapsedRealtime();
        } catch (Throwable ignored) {
            return System.nanoTime() / 1_000_000L;
        }
    }

    private static long safeClockMs() {
        try {
            return SystemClock.elapsedRealtime();
        } catch (Throwable ignored) {
            return System.currentTimeMillis();
        }
    }

    private static String relayDeathKey(String host, int port) {
        if (host == null || port <= 0) return "";
        return host.trim().toLowerCase(java.util.Locale.ROOT) + ":" + port;
    }

    private static boolean isRelayDead(String host, int port) {
        String key = relayDeathKey(host, port);
        if (key.isEmpty()) return false;
        Long until = deadRelayUntil.get(key);
        if (until == null) return false;
        if (safeClockMs() >= until) {
            deadRelayUntil.remove(key, until);
            return false;
        }
        return true;
    }

    private static final int MAX_DEAD_RELAY_ENTRIES = 512;

    /**
     * CG43: Scrubs expired entries from {@code deadRelayUntil} AND restores {@code r.dead = false}
     * on matching {@code relayPool} relays once their penalty TTL elapses so fast relays never stay
     * permanently dead after a transient LTE hiccup.
     */
    static int pruneExpiredDeadRelaysAt(long nowMs) {
        int pruned = 0;
        java.util.Set<String> revivedKeys = null;
        for (java.util.Map.Entry<String, Long> e : deadRelayUntil.entrySet()) {
            Long until = e.getValue();
            if (until == null || nowMs >= until) {
                if (deadRelayUntil.remove(e.getKey(), until)) {
                    pruned++;
                    if (revivedKeys == null) revivedKeys = new java.util.HashSet<>();
                    revivedKeys.add(e.getKey());
                }
            }
        }
        if (revivedKeys != null && !revivedKeys.isEmpty()) {
            synchronized (relayPool) {
                for (ColgramProxyChain.Relay r : relayPool) {
                    if (r != null && r.dead && revivedKeys.contains(relayDeathKey(r.host, r.port))) {
                        r.dead = false;
                    }
                }
            }
        }
        return pruned;
    }

    static int deadRelayMapSizeForTest() {
        return deadRelayUntil.size();
    }

    static void putDeadRelayUntilForTest(String host, int port, long untilMs) {
        String key = relayDeathKey(host, port);
        if (!key.isEmpty()) deadRelayUntil.put(key, untilMs);
    }

    /** Marks a dead/silent relay endpoint invalid for 90s so cascade rotation skips it. */
    public static void markRelayDead(String host, int port) {
        String key = relayDeathKey(host, port);
        if (key.isEmpty()) return;
        long now = safeClockMs();
        if (deadRelayUntil.size() >= MAX_DEAD_RELAY_ENTRIES) {
            pruneExpiredDeadRelaysAt(now);
            if (deadRelayUntil.size() >= MAX_DEAD_RELAY_ENTRIES) {
                deadRelayUntil.clear();
            }
        }
        deadRelayUntil.put(key, now + DEAD_RELAY_TTL_MS);
        String trimmed = host.trim();
        synchronized (relayPool) {
            for (ColgramProxyChain.Relay r : relayPool) {
                if (r != null && r.port == port && r.host != null && r.host.equalsIgnoreCase(trimmed)) {
                    r.dead = true;
                }
            }
        }
        synchronized (verifiedPool) {
            for (ProxyItem p : verifiedPool) {
                if (p != null && p.port == port && !p.nativeVerified
                        && ((p.address != null && p.address.equalsIgnoreCase(trimmed))
                            || (p.catalogPinnedAddress != null && p.catalogPinnedAddress.equalsIgnoreCase(trimmed)))) {
                    p.socksConnectOk = false;
                }
            }
        }
    }

    private static boolean isLiveCatalogSocksRelay(ProxyItem p) {
        if (p == null || p.type != 0 || p.port <= 0) return false;
        if (p.isLocalDpi() || isInternalLoopbackEndpoint(p)) return false;
        if (p.chainRelay != null || p.chainPort > 0) return false;
        if (p.isAvailable && p.pingMs > 0) return true;
        return p.socksConnectOk && p.pingMs != -2;
    }

    private static boolean isTier2GreetedSocksRelay(ProxyItem p) {
        if (p == null || p.type != 0 || p.port <= 0) return false;
        if (p.isLocalDpi() || isInternalLoopbackEndpoint(p)) return false;
        if (p.chainRelay != null || p.chainPort > 0) return false;
        // Never discard a greeted SOCKS5 relay just because raw MTProto guest probe timed out (-2);
        // HTTPS/WSS edges (kws*.web.telegram.org:443) still succeed through it, and genuine
        // relay failures are handled separately by markRelayDead(host, port).
        return p.socksGreetedOk;
    }

    private static void putFastestRelay(java.util.Map<String, ColgramProxyChain.Relay> byKey,
                                        ColgramProxyChain.Relay relay) {
        if (relay == null || isRelayDead(relay.host, relay.port)) return;
        String key = relay.key();
        ColgramProxyChain.Relay prev = byKey.get(key);
        if (prev == null || relay.rttMs < prev.rttMs) {
            byKey.put(key, relay);
        }
    }

    static boolean shouldQuarantineTier2PublicSocksRelays() {
        return ColgramWarpMasqueTunnel.isLocalSocksBridgeStarting()
                || ColgramWarpMasqueTunnel.isLocalSocksBridgeHealthy()
                || ColgramWarpMasqueTunnel.isLocalSocksBridgeOpenAndUnwedged();
    }

    static boolean isTier2PublicSocksRelayHostPort(String host, int port) {
        if (host == null || host.isEmpty() || port <= 0) return false;
        String trimmed = host.trim();
        List<ProxyItem> snap;
        synchronized (verifiedPool) {
            snap = new ArrayList<>(verifiedPool);
        }
        boolean matchedTier2 = false;
        for (ProxyItem p : snap) {
            if (p == null || p.port != port) continue;
            boolean hostMatch = (p.address != null && p.address.equalsIgnoreCase(trimmed))
                    || (p.catalogPinnedAddress != null && p.catalogPinnedAddress.equalsIgnoreCase(trimmed));
            if (!hostMatch) continue;
            if (isLiveCatalogSocksRelay(p)) return false;
            if (isTier2GreetedSocksRelay(p)) matchedTier2 = true;
        }
        return matchedTier2;
    }

    private static ColgramProxyChain.Relay buildRelayFromCatalogItem(ProxyItem p, int rttOffsetMs) {
        String host = (p.catalogPinnedAddress != null && !p.catalogPinnedAddress.isEmpty())
                ? p.catalogPinnedAddress : p.address;
        if (host == null || host.isEmpty() || isRelayDead(host, p.port)) return null;
        int baseRtt = p.pingMs > 0 ? p.pingMs : (p.tcpMs > 0 ? p.tcpMs : (p.tcpMs == 0 ? 1 : 500));
        ColgramProxyChain.Relay relay = new ColgramProxyChain.Relay(host, p.port, true, p.user, p.password);
        relay.rttMs = baseRtt + rttOffsetMs;
        relay.dead = false;
        return relay;
    }

    /**
     * Reachable tunnels, fastest first, for callers that need to carry encrypted traffic or
     * plain HTTP(S): the Layer-2 L3-relay cascade, the bot API, the mail providers, the proxy
     * lists. Includes Tier-1 verified/CONNECT relays sorted first, followed by Tier-2 no-auth
     * greeted SOCKS5 relays when Tier-1 is scarce, deduplicated and sorted by RTT.
     */
    public static List<ColgramProxyChain.Relay> getReachableRelays() {
        java.util.LinkedHashMap<String, ColgramProxyChain.Relay> byKey = new java.util.LinkedHashMap<>();
        synchronized (relayPool) {
            for (ColgramProxyChain.Relay r : relayPool) {
                if (r == null || r.dead || r.rttMs < 0) continue;
                putFastestRelay(byKey, r);
            }
        }
        List<ProxyItem> poolSnapshot;
        synchronized (verifiedPool) {
            poolSnapshot = new ArrayList<>(verifiedPool);
        }
        for (ProxyItem p : poolSnapshot) {
            if (!isLiveCatalogSocksRelay(p)) continue;
            putFastestRelay(byKey, buildRelayFromCatalogItem(p, 0));
        }
        // CG42: Quarantine unverified Tier-2 public SOCKS5 proxies while LocalMasqueH2Bridge
        // is starting or healthy so Main-DC never spills onto broken scraped public relays!
        if (!shouldQuarantineTier2PublicSocksRelays()) {
            for (ProxyItem p : poolSnapshot) {
                if (!isTier2GreetedSocksRelay(p)) continue;
                ColgramProxyChain.Relay tier2 = buildRelayFromCatalogItem(p, TIER2_RELAY_RTT_OFFSET_MS);
                if (tier2 != null && !byKey.containsKey(tier2.key())) {
                    byKey.put(tier2.key(), tier2);
                }
            }
        }
        List<ColgramProxyChain.Relay> out = new ArrayList<>(byKey.values());
        for (ColgramProxyChain.Relay r : out) {
            ColgramProxyChain.applyStabilityStats(r);
        }
        out.sort(ColgramProxyChain::compareRelaysByStability);
        // CG38: Always prioritize the zero-churn local WARP MASQUE H2 SOCKS5 bridge at slot 0
        // under strict-L3 carriers so Telegram never churns on volatile free public SOCKS5 lists.
        ColgramProxyChain.Relay warpLocal = activeWarpMasqueLocalRelay();
        if (warpLocal != null) {
            out.add(0, warpLocal);
        }
        return out;
    }

    /** Emergency Layer-2 fallback when strict L3 whitelist blocks both Layer-1 and L3 cascade relays. */
    private static void applyEmergencyVerifiedProxyIfL3Blocked() {
        if (isNetPulseV2()) return;
        if (!ColgramConfig.isAutoProxyEnabled()) return;
        if (appContext == null || ColgramConfig.isWarpEnabled() || isUserProxyDisabled()) return;
        if (!ColgramDpiBypass.isStrictL3WhitelistDetected() || ColgramDpiBypass.isL3RelayCascadeActive()
                || isTelegramConnected()) {
            return;
        }
        List<ProxyItem> candidates = getSelectableProxies();
        ProxyItem picked = null;
        for (ProxyItem p : candidates) {
            if (p != null && !p.isLocalDpi() && !isInternalLoopbackEndpoint(p) && isFreshProtocolVerified(p)) {
                picked = p;
                break;
            }
        }
        if (picked == null) return;
        final ProxyItem target = picked;
        if (!autoConnectPending.compareAndSet(false, true)) return;
        target.autoSelected = true;
        Log.w(TAG, "L3 emergency fallback: applying verified proxy " + target.address + ":" + target.port);
        mainHandler.post(() -> {
            try {
                if (!ColgramDpiBypass.isStrictL3WhitelistDetected() || ColgramDpiBypass.isL3RelayCascadeActive()
                        || isTelegramConnected() || isUserProxyDisabled() || ColgramConfig.isWarpEnabled()) {
                    return;
                }
                forceApplyProxy(target);
            } finally {
                autoConnectPending.set(false);
            }
        });
    }

    private static void onL3RelayVerifiedLive(ColgramProxyChain.Relay relay, boolean fromFastWave) {
        if (relay == null || relay.dead || relay.rttMs < 0) return;
        l3ZeroRelayStreak = 0;
        deadRelayUntil.remove(relayDeathKey(relay.host, relay.port));
        ColgramDpiBypass.notifyL3RelayReady();
        ColgramDpiBypass.clearTransientCooldowns();
        if (l3FirstWinnerSignaled.compareAndSet(false, true)) {
            Log.i(TAG, "L3 first live relay ready (" + (fromFastWave ? "harvest" : "cache")
                    + "): " + relay.host + ":" + relay.port + " rtt=" + relay.rttMs + "ms");
            rememberRelays();
            if (appContext != null && mainHandler != null) {
                if (ColgramDpiBypass.isStrictL3WhitelistDetected() && !isTelegramConnected()) {
                    executor.execute(() -> tgnetSoftResume("l3-first-relay-ready"));
                }
                mainHandler.post(ColgramProxyManager::publishPoolToStock);
            }
        }
    }

    static long l3RelayRefreshCooldownMs() {
        int streak = l3ZeroRelayStreak;
        if (streak <= 0) return 15_000L;
        if (streak == 1) return 30_000L;
        if (streak == 2) return 60_000L;
        return L3_RELAY_REFRESH_COOLDOWN_MS;
    }

    static boolean shouldAllowL3RelayRefresh(boolean foregroundOrLaunching,
                                             boolean hasSystemDpiVpn,
                                             boolean foregroundServiceRunning,
                                             boolean telegramConnected) {
        return foregroundOrLaunching || hasSystemDpiVpn || (foregroundServiceRunning && !telegramConnected);
    }

    static boolean shouldAllowL3RelayRefresh(boolean foregroundOrLaunching,
                                             boolean hasSystemDpiVpn,
                                             boolean foregroundServiceRunning,
                                             boolean telegramConnected,
                                             boolean networkOffline,
                                             boolean deviceIdle,
                                             boolean screenInteractive,
                                             boolean activeBotsOrBroadcast) {
        if (networkOffline || deviceIdle) return false;
        if (!shouldAllowL3RelayRefresh(foregroundOrLaunching, hasSystemDpiVpn, foregroundServiceRunning, telegramConnected)) {
            return false;
        }
        return foregroundOrLaunching || hasSystemDpiVpn || screenInteractive || activeBotsOrBroadcast;
    }

    static boolean escapePausedLocalBridgeIfNeeded() {
        if (ColgramWarpMasqueTunnel.isLocalSocksBridgeActive()
                && !ColgramWarpMasqueTunnel.isLocalSocksBridgeOpenAndUnwedged()
                && ColgramWarpMasqueTunnel.isLocalBridgeReconnectPaused()) {
            ColgramWarpMasqueTunnel.resetLocalBridgeFailStreak("l3-refresh-cooldown-escape");
            return true;
        }
        return false;
    }

    /**
     * Immediately warms the SOCKS5/relay pool AND local WARP MASQUE H2 bridge (non-overlapping,
     * rate-limited) when a mobile tower is confirmed to L3-drop Telegram SYNs.
     */
    public static void triggerImmediateL3RelayRefresh() {
        if (isNetPulseV2()) return;
        Context ctx = appContext;
        if (ctx == null || mainHandler == null || isProxySelectionPending()) return;
        if (!shouldAllowL3RelayRefresh(
                ColgramUiBridge.isForegroundOrLaunching(),
                ColgramDpiBypass.activeSystemDpiVpn() != null,
                ColgramForegroundService.isServiceRunning(),
                isTelegramConnected(),
                isNetworkOffline(),
                ColgramPowerGuard.isDeviceIdle(ctx),
                ColgramPowerGuard.isScreenInteractive(ctx),
                hasActiveBackgroundBotOrBroadcast(ctx))) {
            return;
        }
        if (!ColgramConfig.isAutoProxyEnabled() && !ColgramDpiBypass.isInternalL3RelayRescueAllowed()) return;
        // Spin up built-in zero-churn local WARP MASQUE H2 SOCKS5 bridge in parallel with L3 relay harvest.
        maybeStartAutoWarpMasqueH2LocalBridge(ctx);
        int reachableCount = getReachableRelays().size();
        if (reachableCount >= 4) return;
        long now;
        try {
            now = SystemClock.elapsedRealtime();
        } catch (Throwable ignored) {
            now = System.currentTimeMillis();
        }
        escapePausedLocalBridgeIfNeeded();
        long cooldownMs = reachableCount == 0
                ? l3RelayRefreshCooldownMs()
                : Math.max(30_000L, l3RelayRefreshCooldownMs());
        if (lastL3RelayRefreshAt > 0L && now - lastL3RelayRefreshAt < cooldownMs) return;
        lastL3RelayRefreshAt = now;
        l3FirstWinnerSignaled.set(false);
        fastProbeCachedRelaysForL3();
        if (backgroundProxySelection == null && !isInAutoCatalogCooldown()) {
            lastHealthyCatalogCheckAtMs = 0L;
            scheduleBackgroundProxyCheck(0L);
        }
        if (harvestingRelays.compareAndSet(false, true)) {
            executor.execute(() -> {
                try {
                    harvestRelays();
                } finally {
                    harvestingRelays.set(false);
                }
            });
        }
    }

    /** Lightweight parallel probe of ONLY remembered proven relays on cellular cold start. */
    private static void fastProbeRememberedRelaysFirst() {
        fastProbeRememberedRelaysFirst(6);
    }

    private static void fastProbeRememberedRelaysFirst(int maxRemembered) {
        if (maxRemembered <= 0) return;
        final List<ColgramProxyChain.Relay> relaySnap;
        synchronized (relayPool) {
            relaySnap = new ArrayList<>(relayPool);
        }
        if (relaySnap.isEmpty()) return;
        int probedRelays = 0;
        for (final ColgramProxyChain.Relay relay : relaySnap) {
            if (relay == null || relay.rttMs >= 0 || isRelayDead(relay.host, relay.port)) continue;
            if (++probedRelays > maxRemembered) break;
            l3RelayProbers.execute(() -> {
                int rtt = probeRelayProtocol(relay, relayProbeTimeoutMs(relay.socks));
                relay.rttMs = rtt;
                relay.dead = rtt < 0;
                if (rtt >= 0) {
                    onL3RelayVerifiedLive(relay, false);
                } else {
                    markRelayDead(relay.host, relay.port);
                }
            });
        }
    }

    /** Fast parallel TCP+SOCKS5 probe of cached/remembered relays when L3 blocking is detected. */
    private static void fastProbeCachedRelaysForL3() {
        final int maxTargets = ColgramDpiBypass.isCellularNetwork() ? 12 : 20;
        // Probe remembered proven relays FIRST before arbitrary catalog entries so known-good
        // mobile relays wake in ~150-400ms instead of waiting behind slow catalog entries.
        final List<ColgramProxyChain.Relay> relaySnap;
        synchronized (relayPool) {
            relaySnap = new ArrayList<>(relayPool);
        }
        int probedRelays = 0;
        for (final ColgramProxyChain.Relay relay : relaySnap) {
            if (relay == null || relay.rttMs >= 0 || isRelayDead(relay.host, relay.port)) continue;
            if (++probedRelays > maxTargets) break;
            l3RelayProbers.execute(() -> {
                int rtt = probeRelayProtocol(relay, relayProbeTimeoutMs(relay.socks));
                relay.rttMs = rtt;
                relay.dead = rtt < 0;
                if (rtt >= 0) {
                    onL3RelayVerifiedLive(relay, false);
                } else {
                    markRelayDead(relay.host, relay.port);
                }
            });
        }
        final List<ProxyItem> socksTargets = new ArrayList<>();
        synchronized (verifiedPool) {
            for (ProxyItem p : verifiedPool) {
                if (p == null || p.type != 0 || p.port <= 0 || p.isLocalDpi()
                        || isInternalLoopbackEndpoint(p) || p.chainRelay != null) continue;
                if (isRelayDead(p.address, p.port)) continue;
                if (p.socksGreetedOk && p.socksConnectOk) continue;
                socksTargets.add(p);
                if (socksTargets.size() >= maxTargets) break;
            }
        }
        for (final ProxyItem item : socksTargets) {
            l3RelayProbers.execute(() -> {
                SelectionTcpResult res = probePublicCandidateTcp(item);
                if (res == null) return;
                item.catalogPinnedAddress = res.address;
                item.tcpMs = res.rtt;
                try {
                    item.tcpCheckedAt = SystemClock.elapsedRealtime();
                } catch (Throwable ignored) {
                    item.tcpCheckedAt = System.currentTimeMillis();
                }
                item.socksGreetedOk = res.greeted;
                item.socksConnectOk = res.ready;
                if (res.greeted) {
                    Log.i(TAG, "L3 fast-probe relay ready: " + res.address + ":" + item.port
                            + " connect=" + res.ready + " rtt=" + res.rtt + "ms");
                }
                if (res.ready) {
                    ColgramProxyChain.Relay live = buildRelayFromCatalogItem(item, 0);
                    if (live != null) {
                        onL3RelayVerifiedLive(live, false);
                    }
                }
            });
        }
    }

    static void clearPoolsForTest() {
        deadRelayUntil.clear();
        provenRelayKeys.clear();
        l3RelayRound = 0;
        l3ZeroRelayStreak = 0;
        autoCatalogEmptyStreak = 0;
        lastL3RelayRefreshAt = 0L;
        l3FirstWinnerSignaled.set(false);
        autoWarpL3FallbackActive = false;
        testOnlineOverride = null;
        synchronized (relayPool) {
            relayPool.clear();
        }
        synchronized (verifiedPool) {
            verifiedPool.clear();
        }
    }

    static void addPoolItemForTest(ProxyItem item) {
        if (item == null) return;
        synchronized (verifiedPool) {
            verifiedPool.add(item);
        }
    }

    static void addRelayForTest(ColgramProxyChain.Relay relay) {
        if (relay == null) return;
        synchronized (relayPool) {
            relayPool.add(relay);
        }
    }

    /**
     * Loopback port of a relay front that can deliver {@code host:port}, for the DPI
     * listener's gateway fallback. Opens (or reuses) the chain the same way sweep does, so
     * the relay-miss cache and per-relay bookkeeping stay in one place. Returns 0 when no
     * measured relay could be engaged.
     */
    public static int openRelayRouteFor(String host, int port) {
        List<ColgramProxyChain.Relay> relays = getReachableRelays();
        if (relays.isEmpty()) return 0;
        ColgramProxyChain.Relay relay = ColgramProxyChain.pickReachableRelay(
                relays, host, port, 2500);
        if (relay == null) return 0;
        return ColgramProxyChain.open(host, port, relay);
    }

    /**
     * A node worth dialling RIGHT NOW. Stale verdicts are the "random dead proxy" bug:
     * nativeVerified survived from an hour-old check while the node died, and the auto
     * fallback grabbed exactly those. Every candidate gets a fresh TCP dial before it can
     * be applied; verdict staleness orders the attempts.
     */
    private static ProxyItem pickVerifiedAliveNow(int maxTcpChecks) {
        List<ProxyItem> candidates = getSelectableProxies();
        return candidates.isEmpty() ? null : candidates.get(0);
    }

    /**
     * The stock "Использовать прокси" switch goes through here: it applies a LIVE verified
     * node instead of SharedConfig.currentProxy, which can be a process-local loopback left
     * behind by the bypass route. Applies through the regular forceApplyProxy path, so
     * persistence and WARP exclusion behave exactly like a user-picked node.
     *
     * @return false when no candidate survived a fresh TCP dial (nothing to enable)
     */
    public static boolean applyBestVerifiedNow() {
        List<ProxyItem> candidates = getSelectableProxies();
        if (candidates.isEmpty()) {
            checkPoolNow();
            return false;
        }
        ProxyItem picked = candidates.get(0);
        picked.autoSelected = true;
        forceApplyProxy(picked);
        return currentActiveProxy == picked;
    }

    /** Cheap gate for the listener's gateway fallback: is there anything to hand off to. */
    public static boolean hasReachableRelays() {
        if (activeWarpMasqueLocalRelay() != null) return true;
        synchronized (relayPool) {
            for (ColgramProxyChain.Relay r : relayPool) {
                if (r != null && !r.dead && r.rttMs >= 0 && !isRelayDead(r.host, r.port)) return true;
            }
        }
        synchronized (verifiedPool) {
            for (ProxyItem p : verifiedPool) {
                if (!isLiveCatalogSocksRelay(p) && !isTier2GreetedSocksRelay(p)) continue;
                String host = (p.catalogPinnedAddress != null && !p.catalogPinnedAddress.isEmpty())
                        ? p.catalogPinnedAddress : p.address;
                if (host != null && !host.isEmpty() && !isRelayDead(host, p.port)) return true;
            }
        }
        return false;
    }

    /** Human-readable state of one ping result. */
    public static String describePing(ProxyItem item) {
        if (item == null) return "нет";
        if (item.chainRelay != null) {
            return "через ретранслятор " + item.chainRelay.host + " (" + item.chainRelay.rttMs + " мс)";
        }
        if (item.pingMs >= 0) return item.pingMs + " мс";
        if (item.tcpMs >= 0) return "TCP " + item.tcpMs + " мс";
        if (item.tcpMs == -2) return "недоступен напрямую";
        return "не проверен";
    }

    /** Entries that carry a fake-TLS secret, i.e. the handshake looks like ordinary HTTPS. */
    public static int getFakeTlsCount() {
        int c = 0;
        synchronized (verifiedPool) {
            for (ProxyItem p : verifiedPool) if (p.fakeTls) c++;
        }
        return c;
    }

    public static int getPoolSize() {
        return verifiedPool.size();
    }
}
