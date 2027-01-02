package org.colgram.core;

import android.util.Log;
import android.os.SystemClock;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * ColgramDpiBypass — Embedded Local SOCKS5 Proxy with Adaptive TCP Desync.
 *
 * Evades TSPU / RKN DPI by mangling the shape of our own outgoing packets so the DPI
 * mis-parses the stream while the real destination reassembles it correctly.
 *
 * 1. Multiple desync strategies (splitting at randomised offsets, TLS-record splitting,
 *    TCP urgent/OOB bytes), auto-probed per connection — see the strategy block below.
 * 2. Bounded direct dialing of the requested port and known same-DC aliases.
 * 3. Completely local (127.0.0.1:9876): no third-party server in the path at all.
 *
 * Why local matters: a proxy is a server somebody runs, and its operator sees your IP,
 * timing and volume by design. This listener is the only option with NO third party in
 * the chain, so it is both the most private and the only one that cannot be switched off
 * by a host going down. That is why it is preferred over public proxies rather than
 * treated as a last resort.
 *
 * Honest limits, so nobody has to rediscover them:
 *   * A DPI that blocks by DESTINATION (Russian "white list" drills) is not defeated by
 *     desync at all — the packet shape is irrelevant when the address itself is refused.
 *   * The strongest known technique, a decoy packet with a low IP TTL that reaches the DPI
 *     but expires before the destination, needs setsockopt(IP_TTL) and therefore JNI.
 *     Java cannot set IP TTL. See the notes in the project memory.
 */
public class ColgramDpiBypass {

    private static final String TAG = "ColgramDpiBypass";
    public static final int LOCAL_PORT = 9876;
    /**
     * The port the listener actually bound.
     *
     * <p>It starts at LOCAL_PORT and moves only when that port is held by something this process did
     * not let go of. The field exists because the alternative - failing to bind and reporting the
     * bypass down - is the exact symptom of the bypass not working, so a busy preferred port has to be
     * survivable. Everything that hands the port to Telegram reads this rather than the constant.
     */
    private static volatile int activePort = LOCAL_PORT;
    private static volatile ServerSocket serverSocket;
    private static volatile boolean isRunning = false;
    /** True only once the socket is actually bound and accepting. */
    private static volatile boolean bound = false;
    private static volatile boolean startScheduled = false;
    private static Thread deferredStart;
    private static final Object READY_LOCK = new Object();
    /** Near-instant local proxy bind delay while keeping deferred async contract. */
    private static final long START_DELAY_MS = 50L;
    private static final String HINT_PREFS_NAME = "colgram_bypass_hints";
    private static volatile boolean hintsLoaded = false;
    private static volatile int cellularWssFragHint = -1;
    private static volatile int cellularWssSniHint = 0;
    private static volatile int wifiWssFragHint = -1;
    private static volatile int wifiWssSniHint = 0;
    private static volatile boolean cellularWssPreferredHint = false;
    private static volatile boolean wifiWssPreferredHint = false;
    private static volatile long cellularStrictL3HintAtWallMs = 0L;
    private static volatile long lastDirectLayer1SuccessEpoch = -1L;
    static final long L3_PERSISTED_HINT_TTL_MS = 2L * 60L * 60L * 1000L;
    static void setThreadPriorityQuiet(int priority) {
        try {
            android.os.Process.setThreadPriority(priority);
        } catch (Throwable ignored) {}
    }

    private static ExecutorService createBoundedDaemonPool(int maxThreads, long keepAliveSec,
                                                           final String prefix, final int androidPriority) {
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(
                0, maxThreads, keepAliveSec, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.SynchronousQueue<>(),
                new java.util.concurrent.ThreadFactory() {
                    private final java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger(1);
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(() -> {
                            setThreadPriorityQuiet(androidPriority);
                            r.run();
                        }, prefix + seq.getAndIncrement());
                        t.setDaemon(true);
                        t.setUncaughtExceptionHandler((th, ex) -> safeLogW(prefix + "err: " + ex));
                        return t;
                    }
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static ExecutorService createBoundedQueuedDaemonPool(int maxThreads, int queueCapacity, long keepAliveSec,
                                                                 final String prefix, final int androidPriority) {
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(
                maxThreads, maxThreads, keepAliveSec, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>(queueCapacity),
                new java.util.concurrent.ThreadFactory() {
                    private final java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger(1);
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(() -> {
                            setThreadPriorityQuiet(androidPriority);
                            r.run();
                        }, prefix + seq.getAndIncrement());
                        t.setDaemon(true);
                        t.setUncaughtExceptionHandler((th, ex) -> safeLogW(prefix + "err: " + ex));
                        return t;
                    }
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static boolean submitToPool(ExecutorService pool, Runnable task, String label) {
        if (task == null) return false;
        try {
            pool.execute(task);
            return true;
        } catch (Throwable rejectedOrOom) {
            Log.w(TAG, label + " submission rejected: " + rejectedOrOom.getClass().getSimpleName());
            return false;
        }
    }

    private static final int MAX_WORKER_POOL_THREADS = 24;
    private static final ExecutorService workerPool =
            createBoundedDaemonPool(MAX_WORKER_POOL_THREADS, 90L, "colgram-dpi-worker-",
                    android.os.Process.THREAD_PRIORITY_LESS_FAVORABLE);

    private static final int MAX_OVERFLOW_WORKER_THREADS = 24;
    private static final ExecutorService overflowWorkerPool =
            createBoundedDaemonPool(MAX_OVERFLOW_WORKER_THREADS, 45L, "colgram-dpi-worker-burst-",
                    android.os.Process.THREAD_PRIORITY_LESS_FAVORABLE);

    // CG48: Short-lived (15s keepAlive, 0 idle) startup-burst spill tier so total non-system-wide
    // worker capacity (24 + 24 + 48 = 96) exceeds CallListener's aligned cap (64) and never starves startup bursts.
    private static final int MAX_STARTUP_BURST_WORKER_THREADS = 48;
    private static final ExecutorService startupBurstWorkerPool =
            createBoundedDaemonPool(MAX_STARTUP_BURST_WORKER_THREADS, 15L, "colgram-dpi-worker-spill-",
                    android.os.Process.THREAD_PRIORITY_LESS_FAVORABLE);

    static int overflowWorkerPoolCapacityForTest() {
        return MAX_OVERFLOW_WORKER_THREADS;
    }

    static int totalWorkerBurstCapacityForTest() {
        return MAX_WORKER_POOL_THREADS + MAX_OVERFLOW_WORKER_THREADS + MAX_STARTUP_BURST_WORKER_THREADS;
    }

    private static final int MAX_SYSTEM_WIDE_WORKER_THREADS = 512;
    private static final ExecutorService systemWideWorkerPool =
            createBoundedDaemonPool(MAX_SYSTEM_WIDE_WORKER_THREADS, 60L, "colgram-sysvpn-worker-",
                    android.os.Process.THREAD_PRIORITY_DEFAULT);

    static boolean canAcceptSystemWideWorkerPair() {
        if (!(systemWideWorkerPool instanceof java.util.concurrent.ThreadPoolExecutor)) {
            return true;
        }
        java.util.concurrent.ThreadPoolExecutor tpe =
                (java.util.concurrent.ThreadPoolExecutor) systemWideWorkerPool;
        int active = tpe.getActiveCount();
        if (active >= MAX_SYSTEM_WIDE_WORKER_THREADS - 4) {
            reapStaleSystemWideSessions();
            active = tpe.getActiveCount();
        }
        return active < MAX_SYSTEM_WIDE_WORKER_THREADS - 2;
    }

    static boolean executeWorker(Runnable task) {
        if (task == null) return false;
        try {
            workerPool.execute(task);
            return true;
        } catch (Throwable rejected) {
            // Primary pool full (e.g. burst of channel audio + main DC WSS streams):
            // reap stale sessions and spill into bounded burst pools so live sessions post-05 00 OK never die.
            reapStaleSessions(45_000L, 0L);
            try {
                overflowWorkerPool.execute(task);
                return true;
            } catch (Throwable overflowRejected) {
                return submitToPool(startupBurstWorkerPool, task, "worker-startup-spill");
            }
        }
    }

    static boolean executeWorker(Runnable task, boolean systemWide) {
        return systemWide
                ? submitToPool(systemWideWorkerPool, task, "syswide-worker")
                : executeWorker(task);
    }

    // CG50 P0-3: Reserve 8 HANDSHAKE_SLOTS strictly for Main-DC / Push so Media-DC/HTTPS/proxyHop bursts
    // (capped at NON_MAIN_HANDSHAKE_CAP = 24) can never starve acceptClients() or Main-DC reconnects.
    private static final int MAX_HANDSHAKE_POOL_THREADS = 32;
    static final int MAIN_DC_RESERVED_HANDSHAKE_SLOTS = 8;
    static final int NON_MAIN_HANDSHAKE_CAP = MAX_HANDSHAKE_POOL_THREADS - MAIN_DC_RESERVED_HANDSHAKE_SLOTS;
    private static final ExecutorService handshakePool =
            createBoundedDaemonPool(MAX_HANDSHAKE_POOL_THREADS, 90L, "colgram-dpi-hs-",
                    android.os.Process.THREAD_PRIORITY_LESS_FAVORABLE);

    private static final int MAX_SYSTEM_WIDE_HANDSHAKE_THREADS = 64;
    private static final int SYSTEM_WIDE_HANDSHAKE_QUEUE_CAP = 128;
    private static final ExecutorService systemWideHandshakePool =
            createBoundedQueuedDaemonPool(MAX_SYSTEM_WIDE_HANDSHAKE_THREADS,
                    SYSTEM_WIDE_HANDSHAKE_QUEUE_CAP, 60L, "colgram-sys-hs-",
                    android.os.Process.THREAD_PRIORITY_DEFAULT);

    static final int CATALOG_BYPASS_PASSIVE_CAP = 6;
    static final int CATALOG_BYPASS_MANUAL_CAP = 12;
    private static final int MAX_CATALOG_BYPASS_THREADS = 8;
    private static final ExecutorService catalogBypassPool =
            createBoundedDaemonPool(MAX_CATALOG_BYPASS_THREADS, 45L, "colgram-cat-dpi-",
                    android.os.Process.THREAD_PRIORITY_BACKGROUND);
    private static final java.util.concurrent.Semaphore CATALOG_BYPASS_SLOTS =
            new java.util.concurrent.Semaphore(CATALOG_BYPASS_MANUAL_CAP);
    private static final Object CATALOG_SLOT_LOCK = new Object();
    private static final java.util.concurrent.atomic.AtomicInteger catalogBypassActive =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static volatile boolean catalogBypassManualMode = false;
    private static final ThreadLocal<Boolean> PENDING_CATALOG_SLOT = new ThreadLocal<>();

    public static void setCatalogBypassManualMode(boolean manual) {
        catalogBypassManualMode = manual;
        synchronized (CATALOG_SLOT_LOCK) {
            CATALOG_SLOT_LOCK.notifyAll();
        }
    }

    static int currentCatalogBypassLimit(boolean passive) {
        return passive ? CATALOG_BYPASS_PASSIVE_CAP : CATALOG_BYPASS_MANUAL_CAP;
    }

    static boolean acquireCatalogBypassSlot(boolean passive, long timeoutMs) {
        long deadlineNs = System.nanoTime()
                + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
        synchronized (CATALOG_SLOT_LOCK) {
            while (true) {
                int limit = currentCatalogBypassLimit(passive);
                if (catalogBypassActive.get() < limit && CATALOG_BYPASS_SLOTS.tryAcquire()) {
                    catalogBypassActive.incrementAndGet();
                    return true;
                }
                long remNs = deadlineNs - System.nanoTime();
                if (remNs <= 0L) {
                    return false;
                }
                long waitMs = Math.max(1L, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remNs));
                try {
                    CATALOG_SLOT_LOCK.wait(waitMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
    }

    static void releaseCatalogBypassSlot() {
        synchronized (CATALOG_SLOT_LOCK) {
            catalogBypassActive.updateAndGet(v -> v > 0 ? v - 1 : 0);
            CATALOG_BYPASS_SLOTS.release();
            CATALOG_SLOT_LOCK.notifyAll();
        }
    }

    static boolean executeCatalogBypass(Runnable task) {
        return submitToPool(catalogBypassPool, task, "catalog-bypass");
    }

    static boolean executeHandshake(Runnable task) {
        return submitToPool(handshakePool, task, "handshake");
    }

    static boolean executeHandshake(Runnable task, boolean systemWide) {
        return systemWide
                ? submitToPool(systemWideHandshakePool, task, "syswide-handshake")
                : submitToPool(handshakePool, task, "handshake");
    }

    private static final int MAX_DIAL_RACE_THREADS = 96;
    private static final ExecutorService dialRacePool =
            createBoundedDaemonPool(MAX_DIAL_RACE_THREADS, 90L, "colgram-dpi-dial-",
                    android.os.Process.THREAD_PRIORITY_DEFAULT);

    static boolean executeDialRace(Runnable task) {
        return submitToPool(dialRacePool, task, "dial race");
    }

    private static final int MAX_L3_PROBE_THREADS = 8;
    private static final int L3_PROBE_QUEUE_CAP = 32;
    private static final ExecutorService l3ProbePool =
            createBoundedQueuedDaemonPool(MAX_L3_PROBE_THREADS, L3_PROBE_QUEUE_CAP, 30L, "colgram-l3-probe-",
                    android.os.Process.THREAD_PRIORITY_LESS_FAVORABLE);

    static boolean executeL3Probe(Runnable task) {
        return submitToPool(l3ProbePool, task, "l3 probe");
    }

    static int maxL3ProbeThreadsForTest() {
        return MAX_L3_PROBE_THREADS;
    }

    private static final java.util.concurrent.atomic.AtomicLong lastRxTimestampMs =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private static final java.util.concurrent.atomic.AtomicLong lastMainDcRxTimestampMs =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private static final java.util.concurrent.atomic.AtomicLong lastMainDcControlRxTimestampMs =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private static final java.util.concurrent.atomic.AtomicLong lastMainDcOrPushRxTimestampMs =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private static volatile Runnable mainDcHealthCallback;
    private static final java.util.concurrent.atomic.AtomicLong lastMainDcProactiveHealthCallbackAtMs =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private static final java.util.concurrent.atomic.AtomicInteger mainDcProactiveCallbackStreak =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.atomic.AtomicLong lastMainDcImmediateHealthCallbackAtMs =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private static final ExecutorService MAIN_DC_HEALTH_CALLBACK_EXECUTOR =
            createBoundedQueuedDaemonPool(2, 8, 30L, "colgram-maindc-cb-",
                    android.os.Process.THREAD_PRIORITY_DEFAULT);
    private static final long IDLE_MAIN_DC_MIN_RESCHEDULE_MS = 2_000L;

    static int maxWorkerPoolThreadsForTest() {
        return MAX_WORKER_POOL_THREADS;
    }

    static int maxHandshakePoolThreadsForTest() {
        return MAX_HANDSHAKE_POOL_THREADS;
    }

    static int handshakeSlotsCapForTest() {
        return MAX_HANDSHAKE_POOL_THREADS;
    }

    static int nonMainHandshakeCapForTest() {
        return NON_MAIN_HANDSHAKE_CAP;
    }

    static int mainDcReservedHandshakeSlotsForTest() {
        return MAIN_DC_RESERVED_HANDSHAKE_SLOTS;
    }

    static int availableHandshakeSlotsForTest() {
        return HANDSHAKE_SLOTS.availablePermits();
    }

    static int availableNonMainHandshakeSlotsForTest() {
        return NON_MAIN_HANDSHAKE_SLOTS.availablePermits();
    }

    static boolean tryAcquireNonMainHandshakeSlotForTest() {
        return NON_MAIN_HANDSHAKE_SLOTS.tryAcquire();
    }

    static void releaseNonMainHandshakeSlotForTest() {
        NON_MAIN_HANDSHAKE_SLOTS.release();
    }

    static int maxDialRaceThreadsForTest() {
        return MAX_DIAL_RACE_THREADS;
    }

    static int maxSystemWideWorkerThreadsForTest() {
        return MAX_SYSTEM_WIDE_WORKER_THREADS;
    }

    static int systemWideClientCapForTest() {
        return SYSTEM_WIDE_CLIENT_CAP;
    }

    private static final int SYSTEM_WIDE_CLIENT_CAP = 256;
    static final int SYSTEM_WIDE_TELEGRAM_RESERVED_CLIENTS = 32;
    static final int SYSTEM_WIDE_NON_TG_HANDSHAKE_CAP = 96;
    private static final java.util.concurrent.Semaphore SYSTEM_WIDE_NON_TG_HANDSHAKE_SLOTS =
            new java.util.concurrent.Semaphore(SYSTEM_WIDE_NON_TG_HANDSHAKE_CAP);
    static final int SYSTEM_WIDE_PER_HOST_DIAL_CAP = 16;
    private static final long SYSTEM_WIDE_PER_HOST_WAIT_MS = 150L;
    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>
            systemWidePerHostDials = new java.util.concurrent.ConcurrentHashMap<>();

    private static String normalizePerHostDialKey(String host) {
        if (host == null) return "";
        String h = host.trim().toLowerCase(java.util.Locale.US);
        while (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        return h;
    }

    private static boolean tryAcquireSystemWideHostDialSlot(String hostKey) {
        if (hostKey == null || hostKey.isEmpty()) return true;
        if (systemWidePerHostDials.size() >= MAX_TRACKED_MAP_ENTRIES) {
            systemWidePerHostDials.entrySet().removeIf(e -> e.getValue() == null || e.getValue().get() <= 0);
        }
        java.util.concurrent.atomic.AtomicInteger ctr = systemWidePerHostDials.computeIfAbsent(
                hostKey, k -> new java.util.concurrent.atomic.AtomicInteger(0));
        long deadline = safeElapsedRealtime() + SYSTEM_WIDE_PER_HOST_WAIT_MS;
        while (true) {
            int cur = ctr.get();
            if (cur < SYSTEM_WIDE_PER_HOST_DIAL_CAP) {
                if (ctr.compareAndSet(cur, cur + 1)) {
                    return true;
                }
                continue;
            }
            long rem = deadline - safeElapsedRealtime();
            if (rem <= 0L) return false;
            try {
                Thread.sleep(Math.min(15L, rem));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    private static void releaseSystemWideHostDialSlot(String hostKey) {
        if (hostKey == null || hostKey.isEmpty()) return;
        java.util.concurrent.atomic.AtomicInteger ctr = systemWidePerHostDials.get(hostKey);
        if (ctr == null) return;
        if (ctr.decrementAndGet() <= 0) {
            systemWidePerHostDials.remove(hostKey, ctr);
        }
    }

    static final long MASQUE_L3_FAILOVER_TTL_MS = 10L * 60_000L;
    static final long VIDEO_MASQUE_L3_FAILOVER_TTL_MS = 90_000L;
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> masqueL3FailoverCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static String ipv4Prefix24Key(String host) {
        if (host == null || !ColgramDohResolver.isIpLiteral(host) || host.indexOf(':') >= 0) return null;
        String[] parts = host.trim().split("\\.");
        if (parts.length != 4) return null;
        return parts[0] + "." + parts[1] + "." + parts[2] + ".0/24";
    }

    private static boolean isAnyDeskTarget(String host, int port) {
        if (port == 6568 || port == 7070) return true;
        String h = normalizePerHostDialKey(host);
        return h.equals("anydesk.com") || h.endsWith(".anydesk.com") || h.endsWith(".net.anydesk.com");
    }

    /** Records an L3-blocked host (and its IPv4 /24 prefix) for 10 min proactive MASQUE routing. */
    public static void recordMasqueL3Failover(String host) {
        String h = normalizePerHostDialKey(host);
        if (h.isEmpty() || isLoopbackHost(h) || isDomesticDirectHost(h)) return;
        long now = System.currentTimeMillis();
        if (masqueL3FailoverCache.size() >= MAX_TRACKED_MAP_ENTRIES) {
            masqueL3FailoverCache.entrySet().removeIf(e -> e.getValue() == null || now >= e.getValue());
        }
        long expiresAt = now + MASQUE_L3_FAILOVER_TTL_MS;
        masqueL3FailoverCache.put(h, expiresAt);
        String prefix24 = ipv4Prefix24Key(h);
        if (prefix24 != null) {
            masqueL3FailoverCache.put(prefix24, expiresAt);
        }
    }

    /**
     * Records an L3-blocked host using SNI context: for video streaming CDNs (YouTube/googlevideo),
     * caches ONLY the exact host/IP with a short 90s TTL so one stalled GGC IP never poisons an
     * entire Google /24 onto Telegram's MASQUE carrier.
     */
    public static void recordMasqueL3Failover(String host, String sniHost) {
        boolean isVideo = isYoutubeStreamingDomain(host) || isYoutubeStreamingDomain(sniHost)
                || isVideoStreamStallDomain(host) || isVideoStreamStallDomain(sniHost);
        if (!isVideo) {
            recordMasqueL3Failover(host);
            return;
        }
        String h = normalizePerHostDialKey(host);
        if (h.isEmpty() || isLoopbackHost(h) || isDomesticDirectHost(h)) return;
        long now = System.currentTimeMillis();
        if (masqueL3FailoverCache.size() >= MAX_TRACKED_MAP_ENTRIES) {
            masqueL3FailoverCache.entrySet().removeIf(e -> e.getValue() == null || now >= e.getValue());
        }
        masqueL3FailoverCache.put(h, now + VIDEO_MASQUE_L3_FAILOVER_TTL_MS);
    }

    /** True for AnyDesk targets or hosts/prefixes cached after L3 failure into MasqueH2Engine. */
    public static boolean shouldProactivelyRouteViaMasque(String host, int port) {
        return isProactiveMasqueTarget(host, port);
    }

    static boolean isProactiveMasqueTarget(String host, int port) {
        if (isAnyDeskTarget(host, port)) return true;
        String h = normalizePerHostDialKey(host);
        if (h.isEmpty() || isLoopbackHost(h) || isDomesticDirectHost(h)) return false;
        long now = System.currentTimeMillis();
        Long exp = masqueL3FailoverCache.get(h);
        if (exp != null) {
            if (now < exp) return true;
            masqueL3FailoverCache.remove(h, exp);
        }
        String prefix24 = ipv4Prefix24Key(h);
        if (prefix24 != null) {
            Long pexp = masqueL3FailoverCache.get(prefix24);
            if (pexp != null) {
                if (now < pexp) return true;
                masqueL3FailoverCache.remove(prefix24, pexp);
            }
        }
        return false;
    }

    private static volatile java.lang.reflect.Method vpnCurrentPhysicalHandleMethod;
    private static volatile boolean vpnCurrentPhysicalHandleLookedUp;

    private static long currentPhysicalNetworkHandle() {
        try {
            if (!vpnCurrentPhysicalHandleLookedUp) {
                vpnCurrentPhysicalHandleLookedUp = true;
                vpnCurrentPhysicalHandleMethod = Class.forName("org.colgram.singbox.ColgramVpnService")
                        .getMethod("currentPhysicalNetworkHandle");
            }
            if (vpnCurrentPhysicalHandleMethod != null) {
                Object val = vpnCurrentPhysicalHandleMethod.invoke(null);
                if (val instanceof Long) {
                    long h = ((Long) val).longValue();
                    return h > 0L ? h : 0L;
                }
            }
        } catch (Throwable ignored) {}
        return 0L;
    }

    private static boolean isMeteredOrCellularForTuning() {
        if (cellularNetwork) return true;
        android.content.Context ctx = appContext;
        if (ctx != null) {
            try {
                android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                        ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
                if (cm != null && cm.isActiveNetworkMetered()) {
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        return false;
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<Integer>>
            unconfirmedProbeInFlight = new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_TRACKED_MAP_ENTRIES = 512;
    // Admission backpressure aligned with MAX_HANDSHAKE_POOL_THREADS (32 total: 24 non-Main cap + 8 Main-DC reserved).
    private static final java.util.concurrent.Semaphore HANDSHAKE_SLOTS =
            new java.util.concurrent.Semaphore(MAX_HANDSHAKE_POOL_THREADS);
    private static final java.util.concurrent.Semaphore NON_MAIN_HANDSHAKE_SLOTS =
            new java.util.concurrent.Semaphore(NON_MAIN_HANDSHAKE_CAP);
    static final int CLIENT_SOCKS_GREETING_TIMEOUT_MS = 5_000;
    static final long BULK_MEDIA_DIAL_WAIT_MS = 2_500L;
    static final long HANDLE_CLIENT_DIAL_BUDGET_WIFI_MS = 6_000L;
    static final long HANDLE_CLIENT_DIAL_BUDGET_CELLULAR_MS = 8_000L;

    static long handleClientDialBudgetMs(boolean cellular) {
        return cellular ? HANDLE_CLIENT_DIAL_BUDGET_CELLULAR_MS : HANDLE_CLIENT_DIAL_BUDGET_WIFI_MS;
    }

    static long remainingDialBudgetMs(long deadlineMs, long nowMs) {
        if (deadlineMs <= 0L) return Long.MAX_VALUE;
        return Math.max(0L, deadlineMs - nowMs);
    }

    static boolean hasRemainingDialBudget(long deadlineMs) {
        return deadlineMs <= 0L || (deadlineMs - safeElapsedRealtime()) >= 250L;
    }

    static int boundedDialTimeoutMs(long deadlineMs, int maxTimeoutMs) {
        if (deadlineMs <= 0L) return maxTimeoutMs;
        long rem = deadlineMs - safeElapsedRealtime();
        if (rem < 250L) return 0;
        return (int) Math.min(maxTimeoutMs, rem);
    }

    static boolean shouldFallbackToWssOverL3(boolean wsCapableDest, boolean triedWss, boolean hasSession) {
        return wsCapableDest && !triedWss && !hasSession;
    }
    private static final long REJECT_RETRY_DELAY_MS = 120L;
    private static final long CONNECT_FAILURE_BASE_DELAY_MS = 400L;
    private static final long CONNECT_FAILURE_MAX_DELAY_MS = 4000L;
    private static final long DIAL_FAIL_LOG_INTERVAL_MS = 30_000L;
    private static final java.util.Map<String, Long> dialFailLastLogAt =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final long DESYNC_OK_FAST_LOG_INTERVAL_MS = 60_000L;
    private static final java.util.Map<String, Long> desyncOkFastLastLogAt =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static boolean shouldLogDesyncOkFast(String hostKey, long nowMs) {
        if (hostKey == null || hostKey.isEmpty()) return false;
        if (desyncOkFastLastLogAt.size() >= MAX_TRACKED_MAP_ENTRIES) {
            desyncOkFastLastLogAt.clear();
        }
        Long prev = desyncOkFastLastLogAt.get(hostKey);
        if (prev == null || nowMs < prev || (nowMs - prev) >= DESYNC_OK_FAST_LOG_INTERVAL_MS) {
            desyncOkFastLastLogAt.put(hostKey, nowMs);
            return true;
        }
        return false;
    }
    private static final long[] V2_CALL_DEAD_DC_BACKOFF_MS = {4_000L, 8_000L, 16_000L, 30_000L, 60_000L};
    private static final java.util.Map<String, Integer> v2CallFailStreak =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<String, Long> v2CallNextAllowedAt =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final ColgramConnectFailureBackoff connectFailures =
            new ColgramConnectFailureBackoff(CONNECT_FAILURE_BASE_DELAY_MS,
                    CONNECT_FAILURE_MAX_DELAY_MS, 12);
    static final int DIAL_GROUPS_TOTAL = 28;
    static final int DIAL_GROUPS_TELEGRAM_RESERVED = 12;
    /** Cap concurrent bulk media/News dials so Main-DC messaging always has instant slots (<100ms). */
    static final int BULK_MEDIA_DIAL_CAP = 24;
    /** CG46: Extended cold-dial burst pool (hot prewarmed Media-DC hits bypass this semaphore at 0ms). */
    static final int BULK_MEDIA_DIAL_BURST_CAP = BULK_MEDIA_DIAL_CAP * 2;
    static final int AMBIGUOUS_HOST_PEEK_TIMEOUT_MS = 40;
    static final int AMBIGUOUS_HOST_FIRST_BYTE_TIMEOUT_MS = 150;
    private static final java.util.concurrent.Semaphore BULK_MEDIA_DIAL_SLOTS =
            new java.util.concurrent.Semaphore(BULK_MEDIA_DIAL_BURST_CAP, true);

    static int availableBulkMediaDialSlotsForTest() {
        return BULK_MEDIA_DIAL_SLOTS.availablePermits();
    }

    static int availableDialGroupPermitsForTest() {
        return DIAL_GROUPS.availablePermits();
    }
    private static final java.util.concurrent.Semaphore DIAL_GROUPS =
            new java.util.concurrent.Semaphore(28);
    private static final java.util.concurrent.Semaphore NON_TG_DIAL_GROUPS =
            new java.util.concurrent.Semaphore(DIAL_GROUPS_TOTAL - DIAL_GROUPS_TELEGRAM_RESERVED);
    private static final int UPSTREAM_WAIT = 0, UPSTREAM_DIAL = 1, UPSTREAM_NO_SOCKET = 2,
            UPSTREAM_SOCKET = 3, UPSTREAM_SILENT = 4, UPSTREAM_REPLY = 5;
    private static volatile int upstreamState = UPSTREAM_WAIT;
    private static final long SILENT_ENDPOINT_TTL_MS = 30_000L;
    private static final java.util.Map<String, Long> silentEndpoints =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<String, Integer> silentEndpointCounts =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_DC_BUCKETS = 12; // 0 = other, 1..5 = generic DC 1..5, 6..10 = media DC 1..5
    private static final java.util.concurrent.atomic.AtomicIntegerArray dcRawReplied =
            new java.util.concurrent.atomic.AtomicIntegerArray(MAX_DC_BUCKETS);
    private static final java.util.concurrent.atomic.AtomicIntegerArray dcRawFailed =
            new java.util.concurrent.atomic.AtomicIntegerArray(MAX_DC_BUCKETS);
    private static final java.util.concurrent.atomic.AtomicIntegerArray dcWsPreferred =
            new java.util.concurrent.atomic.AtomicIntegerArray(MAX_DC_BUCKETS);
    private static volatile long lastTunCheckAt = 0L;
    private static volatile boolean cachedTunUp = false;
    private static volatile android.content.Context appContext;

    private static final String[] RU_WHITELIST_PROBE_HOSTS = {"vk.com", "ya.ru"};
    private static final String[] RU_WHITELIST_FALLBACK_IPS = {"87.240.132.72", "77.88.55.242"};
    private static final long L3_WHITELIST_CACHE_MS = 30_000L;
    private static final long L3_WHITELIST_DETECTED_CACHE_MS = 45_000L;
    private static final long L3_RELAY_ACTIVE_WINDOW_MS = 90_000L;
    private static final long L3_RELAY_PENALTY_MS = 180_000L;
    private static final int L3_RELAY_CONNECT_TIMEOUT_MS = 2500;
    private static final int L3_CELLULAR_RELAY_CONNECT_TIMEOUT_MS = 3200;
    private static final int L3_RELAY_MAX_CANDIDATES = 4;
    private static final int L3_DIRECT_RECOVERY_PROBE_MS = 900;
    static final int L3_CELLULAR_SYN_PROBE_TIMEOUT_MS = 1800;
    private static final long L3_ZERO_RELAY_WARP_TRIGGER_MS = 8_000L;
    static final long L3_SEARCH_EXHAUSTED_MS = 10_000L;
    private static final int STREAM_COPY_BUFFER_BYTES = 32768;
    static final int HIGH_SPEED_RELAY_BUFFER_BYTES = 65536;
    private static final int RELAY_BUF_POOL_MAX = 24;
    private static final int HIGH_SPEED_RELAY_BUF_POOL_MAX = 32;
    private static final java.util.concurrent.ConcurrentLinkedQueue<byte[]> RELAY_BUF_POOL =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final java.util.concurrent.atomic.AtomicInteger RELAY_BUF_POOL_SIZE =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.ConcurrentLinkedQueue<byte[]> HIGH_SPEED_RELAY_BUF_POOL =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final java.util.concurrent.atomic.AtomicInteger HIGH_SPEED_RELAY_BUF_POOL_SIZE =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final int UDP_BUF_POOL_MAX = 4;
    private static final java.util.concurrent.ConcurrentLinkedQueue<byte[]> UDP_BUF_POOL =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final java.util.concurrent.atomic.AtomicInteger UDP_BUF_POOL_SIZE =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final int FIRST_REPLY_BUF_BYTES = 16384;
    private static final int FIRST_REPLY_BUF_POOL_MAX = 16;
    private static final java.util.concurrent.ConcurrentLinkedQueue<byte[]> FIRST_REPLY_BUF_POOL =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final java.util.concurrent.atomic.AtomicInteger FIRST_REPLY_BUF_POOL_SIZE =
            new java.util.concurrent.atomic.AtomicInteger(0);

    private static byte[] borrowPooledBuffer(java.util.concurrent.ConcurrentLinkedQueue<byte[]> pool,
                                             java.util.concurrent.atomic.AtomicInteger size,
                                             int capacity) {
        byte[] buf = pool.poll();
        if (buf != null) {
            size.decrementAndGet();
            return buf;
        }
        return new byte[capacity];
    }

    private static void recyclePooledBuffer(byte[] buf,
                                            java.util.concurrent.ConcurrentLinkedQueue<byte[]> pool,
                                            java.util.concurrent.atomic.AtomicInteger size,
                                            int expectedLength,
                                            int maxEntries) {
        if (buf == null || buf.length != expectedLength) return;
        if (size.get() >= maxEntries) return;
        if (size.incrementAndGet() <= maxEntries) {
            pool.offer(buf);
        } else {
            size.decrementAndGet();
        }
    }

    static byte[] borrowRelayBuffer() {
        return borrowPooledBuffer(RELAY_BUF_POOL, RELAY_BUF_POOL_SIZE, STREAM_COPY_BUFFER_BYTES);
    }

    static void recycleRelayBuffer(byte[] buf) {
        recyclePooledBuffer(buf, RELAY_BUF_POOL, RELAY_BUF_POOL_SIZE, STREAM_COPY_BUFFER_BYTES, RELAY_BUF_POOL_MAX);
    }

    static byte[] borrowHighSpeedRelayBuffer() {
        return borrowPooledBuffer(HIGH_SPEED_RELAY_BUF_POOL, HIGH_SPEED_RELAY_BUF_POOL_SIZE, HIGH_SPEED_RELAY_BUFFER_BYTES);
    }

    static void recycleHighSpeedRelayBuffer(byte[] buf) {
        recyclePooledBuffer(buf, HIGH_SPEED_RELAY_BUF_POOL, HIGH_SPEED_RELAY_BUF_POOL_SIZE,
                HIGH_SPEED_RELAY_BUFFER_BYTES, HIGH_SPEED_RELAY_BUF_POOL_MAX);
    }

    static byte[] borrowUdpBuffer() {
        return borrowPooledBuffer(UDP_BUF_POOL, UDP_BUF_POOL_SIZE, 65535);
    }

    static void recycleUdpBuffer(byte[] buf) {
        recyclePooledBuffer(buf, UDP_BUF_POOL, UDP_BUF_POOL_SIZE, 65535, UDP_BUF_POOL_MAX);
    }

    static byte[] borrowFirstReplyBuffer() {
        return borrowPooledBuffer(FIRST_REPLY_BUF_POOL, FIRST_REPLY_BUF_POOL_SIZE, FIRST_REPLY_BUF_BYTES);
    }

    static void recycleFirstReplyBuffer(byte[] buf) {
        recyclePooledBuffer(buf, FIRST_REPLY_BUF_POOL, FIRST_REPLY_BUF_POOL_SIZE,
                FIRST_REPLY_BUF_BYTES, FIRST_REPLY_BUF_POOL_MAX);
    }

    static int firstReplyPoolSizeForTest() {
        return FIRST_REPLY_BUF_POOL_SIZE.get();
    }

    static final int MAX_ACTIVE_SESSIONS = 160;
    static final int MAX_SYSTEM_WIDE_SESSIONS = 384;
    static final int SYSTEM_WIDE_EAGER_REAP_THRESHOLD = 160;
    static final long SYSTEM_WIDE_IDLE_REAP_MS = 180_000L;
    private static volatile long lastEagerSysWideReapAtMs = 0L;
    private static volatile long l3WhitelistCheckedAt = 0L;
    private static volatile boolean strictL3WhitelistDetected = false;
    private static volatile long strictL3ZeroRelaysSinceMs = 0L;
    private static volatile long lastL3RelaySuccessAt = 0L;
    private static volatile String activeL3RelayLabel = "";
    /**
     * Single sticky Layer-2 L3 relay pinned for Telegram DC traffic so concurrent MTProto DC
     * connections always share ONE exit IP and never trigger AUTH_KEY_DUPLICATED.
     */
    private static volatile ColgramProxyChain.Relay pinnedTelegramL3Relay = null;
    private static final Object L3_RELAY_READY_LOCK = new Object();
    private static volatile long lastL3RelayReadySeq = 0L;
    private static final java.util.concurrent.atomic.AtomicBoolean l3AwaitInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    static final long L3_AWAIT_REARM_COOLDOWN_MS = 4_000L;
    static final long L3_ZERO_RELAY_AWAIT_MS = 2_500L;
    static final long L3_MASQUE_FAST_AWAIT_MS = 800L;

    /**
     * CG40: Caps strict-L3 zero-relay wait budget to crisp fast failover (&lt;= 800ms) instead of
     * stalling 2.5s per dial, while keeping {@link #notifyL3RelayReady()} wakeup instant (&lt;5ms).
     */
    static long effectiveL3RelayAwaitBudgetMs(long requestedMaxMs, boolean masqueBridgeActive) {
        if (requestedMaxMs <= 0L) return 0L;
        return Math.min(requestedMaxMs, L3_MASQUE_FAST_AWAIT_MS);
    }
    static final long L3_ZERO_RELAY_DIRECT_PROBE_INTERVAL_MS = 15_000L;
    static final int L3_ZERO_RELAY_DIRECT_PROBE_TIMEOUT_MS = 900;
    static final long L3_ZERO_RELAY_PACE_FG_MS = 1_500L;
    static final long L3_ZERO_RELAY_PACE_BG_MS = 1_500L;
    private static volatile long l3AwaitCooldownUntilMs = 0L;
    private static volatile long strictL3LastDirectProbeAtMs = 0L;
    private static final java.util.concurrent.atomic.AtomicBoolean strictL3DirectProbeInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    static final java.util.concurrent.atomic.AtomicInteger rawBackoffDialCallsForTest =
            new java.util.concurrent.atomic.AtomicInteger(0);
    static final java.util.concurrent.atomic.AtomicInteger strictL3StormSuppressedForTest =
            new java.util.concurrent.atomic.AtomicInteger(0);
    static final java.util.concurrent.atomic.AtomicInteger strictL3DirectProbeCallsForTest =
            new java.util.concurrent.atomic.AtomicInteger(0);

    /** Wakes any in-flight handleClient() waiting for the first verified L3 relay. */
    public static void notifyL3RelayReady() {
        synchronized (L3_RELAY_READY_LOCK) {
            l3AwaitCooldownUntilMs = 0L;
            lastL3RelayReadySeq++;
            L3_RELAY_READY_LOCK.notifyAll();
        }
    }

    /**
     * Waits up to {@code maxWaitMs} for a verified L3 relay (or local WARP MASQUE bridge) with
     * single-flight gating and a short {@link #L3_AWAIT_REARM_COOLDOWN_MS} re-arm cooldown on
     * timeout (never permanently disabled for the whole epoch after one miss).
     */
    static boolean awaitL3RelayReady(long maxWaitMs) {
        if (maxWaitMs <= 0L) return false;
        try {
            java.util.List<ColgramProxyChain.Relay> existing = ColgramProxyManager.getReachableRelays();
            if (existing != null && !existing.isEmpty()) return true;
        } catch (Throwable ignored) {}
        final long entryEpoch = currentNetworkEpoch();
        final long now = safeElapsedRealtime();
        if (maxWaitMs >= 500L && now < l3AwaitCooldownUntilMs) {
            return false;
        }
        if (!l3AwaitInFlight.compareAndSet(false, true)) {
            return false;
        }
        boolean found = false;
        try {
            long effectiveWaitMs = effectiveL3RelayAwaitBudgetMs(
                    maxWaitMs, ColgramWarpMasqueTunnel.isLocalSocksBridgeActive());
            long deadline = safeElapsedRealtime() + effectiveWaitMs;
            synchronized (L3_RELAY_READY_LOCK) {
                long startSeq = lastL3RelayReadySeq;
                while (lastL3RelayReadySeq == startSeq && !stoppedExplicitly) {
                    try {
                        java.util.List<ColgramProxyChain.Relay> existing = ColgramProxyManager.getReachableRelays();
                        if (existing != null && !existing.isEmpty()) {
                            found = true;
                            return true;
                        }
                    } catch (Throwable ignored) {}
                    long rem = deadline - safeElapsedRealtime();
                    if (rem <= 0L) break;
                    try {
                        L3_RELAY_READY_LOCK.wait(rem);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
                try {
                    java.util.List<ColgramProxyChain.Relay> existing = ColgramProxyManager.getReachableRelays();
                    if (existing != null && !existing.isEmpty()) {
                        found = true;
                        return true;
                    }
                } catch (Throwable ignored) {}
                found = lastL3RelayReadySeq != startSeq;
                return found;
            }
        } finally {
            if (!found && maxWaitMs >= 500L && currentNetworkEpoch() == entryEpoch && !stoppedExplicitly) {
                l3AwaitCooldownUntilMs = safeElapsedRealtime() + L3_AWAIT_REARM_COOLDOWN_MS;
            }
            l3AwaitInFlight.set(false);
        }
    }

    /**
     * Sleeps up to {@code maxMs} to pace strict-L3 zero-relay rejects while keeping CPU &lt;1%,
     * waking immediately (&lt;5ms) as soon as {@link #notifyL3RelayReady()} fires or L3 clears.
     */
    private static void sleepInterruptibleByL3Ready(long maxMs) {
        if (maxMs <= 0L) return;
        long deadline = safeElapsedRealtime() + maxMs;
        synchronized (L3_RELAY_READY_LOCK) {
            long startSeq = lastL3RelayReadySeq;
            while (lastL3RelayReadySeq == startSeq && !stoppedExplicitly && strictL3WhitelistDetected) {
                long rem = deadline - safeElapsedRealtime();
                if (rem <= 0L) break;
                try {
                    L3_RELAY_READY_LOCK.wait(rem);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /**
     * CG38 RC4 anti-storm gate: when strict L3 carrier SYN blackholing is confirmed on the active
     * network and zero usable relays or local MASQUE upstreams are available, suppresses the
     * 26-socket WSS + 18-socket raw {@code connectWithBackoff} SYN storm on Telegram dials.
     */
    static boolean shouldSuppressDirectSynStormForStrictL3ZeroRelays(
            boolean strictL3Detected, boolean hasUsableRelays,
            boolean isTelegramOrWsTarget, boolean overlayActive, boolean proxyHop) {
        return strictL3Detected && !hasUsableRelays && isTelegramOrWsTarget && !overlayActive && !proxyHop;
    }

    static boolean shouldRunStrictL3DirectRecoveryProbe(long nowMs) {
        if (!strictL3WhitelistDetected) return false;
        long last = strictL3LastDirectProbeAtMs;
        return last <= 0L || nowMs < last || (nowMs - last) >= L3_ZERO_RELAY_DIRECT_PROBE_INTERVAL_MS;
    }

    static void setStrictL3LastDirectProbeAtForTest(long atMs) {
        strictL3LastDirectProbeAtMs = atMs;
    }

    static void resetL3AwaitCooldownForTest() {
        l3AwaitCooldownUntilMs = 0L;
    }

    /**
     * Single-flight lightweight direct recovery probe (at most 1 TCP SYN to
     * {@code 149.154.167.220:443} every 15s) used when strict-L3 has 0 relays. If the carrier
     * lifts L3 blackholing or the user switches back to Wi-Fi, SYN + WSS recovers immediately
     * without launching a 26-socket SYN storm on every {@code tgnet} connect.
     */
    private static ColgramTelegramWsBridge.WsSession tryRateLimitedStrictL3DirectRecoveryProbe(
            String destHost, boolean wsCapableDest, boolean isMedia,
            ColgramDohResolver.SocketProtector protector) {
        long now = safeElapsedRealtime();
        if (!shouldRunStrictL3DirectRecoveryProbe(now)) {
            return null;
        }
        if (!strictL3DirectProbeInFlight.compareAndSet(false, true)) {
            return null;
        }
        strictL3LastDirectProbeAtMs = now;
        strictL3DirectProbeCallsForTest.incrementAndGet();
        Socket probe = null;
        boolean handedOff = false;
        try {
            probe = new Socket(java.net.Proxy.NO_PROXY);
            probe.setTcpNoDelay(true);
            tuneSocketBuffers(probe);
            if (protector != null && !protector.protect(probe)) {
                return null;
            }
            connectTracked(probe, new InetSocketAddress("149.154.167.220", 443),
                    L3_ZERO_RELAY_DIRECT_PROBE_TIMEOUT_MS);
            applyAdaptiveKeepaliveToSocket(probe, false, !isMedia);
            int normDc = ColgramTelegramDcAddresses.dcIdFor(destHost);
            if (wsCapableDest && ColgramTelegramWsBridge.isSharedEdgeAllowedForDc(normDc)) {
                ColgramTelegramWsBridge.WsSession wsSess =
                        ColgramTelegramWsBridge.dialWithConnectedSocket(probe, destHost, isMedia);
                handedOff = true;
                if (wsSess != null) {
                    onDirectLayer1Success();
                    safeLogI("L3_ZERO_RELAY_DIRECT_RECOVERY_WS_OK edge=149.154.167.220:443");
                    return wsSess;
                }
            }
            resetL3WhitelistCache();
            safeLogI("L3_ZERO_RELAY_DIRECT_SYN_CLEARED edge=149.154.167.220:443");
            return null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (!handedOff) {
                closeQuietly(probe);
            }
            strictL3DirectProbeInFlight.set(false);
        }
    }
    private static final java.util.concurrent.CopyOnWriteArrayList<ActiveSession> ACTIVE_SESSIONS =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    private static final java.util.concurrent.CopyOnWriteArrayList<ActiveSession> SYSTEM_WIDE_SESSIONS =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    private static final java.util.Set<Socket> ACTIVE_DIAL_SOCKETS =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
    private static final java.util.concurrent.atomic.AtomicLong networkEpoch =
            new java.util.concurrent.atomic.AtomicLong(0L);

    static long currentNetworkEpoch() {
        return networkEpoch.get();
    }

    static long bumpNetworkEpoch() {
        return networkEpoch.incrementAndGet();
    }

    static void trackDialSocket(Socket socket) {
        if (socket != null) {
            ACTIVE_DIAL_SOCKETS.add(socket);
        }
    }

    static void untrackDialSocket(Socket socket) {
        if (socket != null) {
            ACTIVE_DIAL_SOCKETS.remove(socket);
        }
    }

    static final int TRAFFIC_TAG_BYPASS = 0x4347_0300;

    static void setThreadTrafficTagSafe(int tag) {
        try {
            android.net.TrafficStats.setThreadStatsTag(tag);
        } catch (Throwable ignored) {}
    }

    static void tagSocketSafe(Socket socket, int tag) {
        if (socket == null || socket instanceof ColgramNativeDesync.NativeSocket) return;
        try {
            android.net.TrafficStats.setThreadStatsTag(tag);
            android.net.TrafficStats.tagSocket(socket);
        } catch (Throwable ignored) {}
    }

    /** Track a dialing socket so closeAllActiveSessions() aborts hung old-network dials immediately. */
    static void connectTracked(Socket socket, java.net.SocketAddress endpoint, int timeoutMs) throws java.io.IOException {
        connectTracked(socket, endpoint, timeoutMs, TRAFFIC_TAG_BYPASS);
    }

    static void connectTracked(Socket socket, java.net.SocketAddress endpoint, int timeoutMs,
                               int trafficTag) throws java.io.IOException {
        if (socket == null) throw new java.io.IOException("null socket");
        trackDialSocket(socket);
        try {
            setThreadTrafficTagSafe(trafficTag);
            socket.connect(endpoint, timeoutMs);
            tagSocketSafe(socket, trafficTag);
        } finally {
            untrackDialSocket(socket);
        }
    }

    static int activeDialSocketCountForTest() {
        return ACTIVE_DIAL_SOCKETS.size();
    }

    /**
     * CG63 runtime-only V1 fallback state: when Cloudflare MASQUE repeatedly fails all edges
     * (e.g. TSPU 16 KB cap on an ISP), {@link ColgramProxyManager} engages a temporary reversible
     * fallback to V1 direct TLS/WSS DPI bypass without overwriting the persisted V2 user preference.
     * Cleared automatically on cooldown expiry or network topology change.
     */
    private static volatile boolean v2RuntimeFallbackToV1 = false;
    private static volatile long v2RuntimeFallbackUntilMs = 0L;
    private static volatile String v2RuntimeFallbackReason = "";

    public static boolean isV2RuntimeFallbackActive() {
        return v2RuntimeFallbackToV1;
    }

    public static boolean isV2RuntimeFallbackExpired() {
        if (!v2RuntimeFallbackToV1) return false;
        long until = v2RuntimeFallbackUntilMs;
        if (until == Long.MAX_VALUE) return false;
        return until > 0L && safeElapsedRealtime() >= until;
    }

    public static String getV2RuntimeFallbackReason() {
        return isV2RuntimeFallbackActive() ? v2RuntimeFallbackReason : "";
    }

    public static synchronized boolean engageV2RuntimeFallbackToV1(long cooldownMs, String reason) {
        long now = safeElapsedRealtime();
        boolean sticky = (cooldownMs == Long.MAX_VALUE);
        long clamped = sticky ? Long.MAX_VALUE : Math.max(60_000L, cooldownMs);
        long until = sticky ? Long.MAX_VALUE : (now + clamped);
        boolean wasActive = v2RuntimeFallbackToV1;
        v2RuntimeFallbackToV1 = true;
        v2RuntimeFallbackUntilMs = until;
        v2RuntimeFallbackReason = reason != null ? reason : "v2-edges-degraded";
        if (wasActive && isBound() && !org.colgram.core.net.MasqueH2Engine.isRunning()) {
            return false;
        }
        safeLogW("CG63 V2->V1 runtime fallback ENGAGED reason=" + v2RuntimeFallbackReason
                + " cooldownMs=" + (sticky ? "STICKY" : String.valueOf(clamped)));
        try {
            org.colgram.core.net.MasqueH2Engine.stop();
        } catch (Throwable ignored) {}
        stoppedExplicitly = false;
        if (deferredStart != null) deferredStart.interrupt();
        deferredStart = null;
        startScheduled = false;
        if (!isBound()) {
            startNow();
        }
        return isBound();
    }

    public static synchronized boolean clearV2RuntimeFallbackToV1(String reason) {
        if (!v2RuntimeFallbackToV1) return false;
        v2RuntimeFallbackToV1 = false;
        v2RuntimeFallbackUntilMs = 0L;
        v2RuntimeFallbackReason = "";
        safeLogI("CG63 V2->V1 runtime fallback CLEARED reason=" + (reason != null ? reason : "restore"));
        if (!ColgramConfig.isNetPulseMobileV2Enabled()) {
            return true;
        }
        // Tear down V1 loopback ServerSocket on 127.0.0.1:9876 cleanly before handing port back to MasqueH2Engine.
        ++listenerGeneration;
        isRunning = false;
        bound = false;
        synchronized (READY_LOCK) {
            READY_LOCK.notifyAll();
        }
        startScheduled = false;
        if (deferredStart != null) deferredStart.interrupt();
        deferredStart = null;
        closeQuietly(serverSocket);
        serverSocket = null;
        activePort = LOCAL_PORT;
        upstreamState = UPSTREAM_WAIT;
        for (ActiveSession s : ACTIVE_SESSIONS) {
            if (s != null) {
                try { s.closeNow(); } catch (Throwable ignored) {}
            }
        }
        for (Socket dial : new java.util.ArrayList<>(ACTIVE_DIAL_SOCKETS)) {
            if (dial != null && ACTIVE_DIAL_SOCKETS.remove(dial)) {
                closeQuietly(dial);
            }
        }
        stoppedExplicitly = false;
        org.colgram.core.net.MasqueH2Engine.setCustomEdgeEndpoint(ColgramConfig.getCustomMasqueEdge());
        org.colgram.core.net.MasqueH2Engine.start(appContext);
        return true;
    }

    public static boolean isNetPulseV2Active() {
        return ColgramConfig.isNetPulseMobileV2Enabled() && !isV2RuntimeFallbackActive();
    }

    private static boolean isNetPulseV2() {
        return isNetPulseV2Active();
    }

    /** Track 3 telemetry contract: live count of active relayed sessions. */
    public static int getActiveSessionCount() {
        if (isNetPulseV2()) {
            return org.colgram.core.net.MasqueH2Engine.getActiveSessionCount();
        }
        return ACTIVE_SESSIONS.size();
    }

    /** Live count of isolated System-Wide VPN sessions (excluded from Telegram watchdog/reapers). */
    public static int getSystemWideSessionCount() {
        return SYSTEM_WIDE_SESSIONS.size();
    }

    /** Track 3 telemetry contract: concise live bypass mode label for Custom UI / Settings. */
    public static String getLiveModeLabel() {
        if (isNetPulseV2()) {
            return org.colgram.core.net.MasqueH2Engine.getLiveModeLabel();
        }
        if (!bound) {
            return "Standby";
        }
        String net = ColgramTelegramWsBridge.isCellularNetwork() ? "Mobile" : "Wi-Fi";
        if (strictL3WhitelistDetected) {
            String label = activeL3RelayLabel;
            if (label != null && !label.isEmpty()) {
                return net + " • L3 Relay (" + label + ")";
            }
            if (isL3SearchExhausted()) {
                return net + " • L3 Blocked (WARP/VPN)";
            }
            return net + " • Strict L3 Relay";
        }
        if (activeSystemDpiVpn != null) {
            return net + " • System VPN + Desync v6";
        }
        if (ColgramTelegramWsBridge.hasWorkedOnCurrentNetwork()) {
            return net + " • WSS Edge + Desync v6";
        }
        return ColgramNativeDesync.isAvailable()
                ? (net + " • Native Desync v6")
                : (net + " • Java Split v6");
    }

    /** Honest live status string for NetPulse-Mobile V2 hero subtitle / status views. */
    public static String unifiedUserStatus() {
        if (isNetPulseV2()) {
            return org.colgram.core.net.MasqueH2Engine.unifiedUserStatus();
        }
        return upstreamStatus();
    }

    /** Plain-language unified status pill for user-facing hero cards and telemetry headers. */
    public static String unifiedUserStatus(boolean systemWideActive, boolean externalVpn,
                                           boolean warpActive, boolean userProxyActive) {
        if (warpActive) return "WARP";
        if (externalVpn) return "VPN";
        if (userProxyActive) return "ПРОКСИ";
        if (isNetPulseV2()) {
            if (systemWideActive) return "ВСЕ ПРИЛОЖЕНИЯ";
            return org.colgram.core.net.MasqueH2Engine.isHealthyForUserUi() ? "АКТИВЕН" : "ПОДКЛЮЧЕНИЕ";
        }
        if (!bound) return "ПОДКЛЮЧЕНИЕ";
        if (systemWideActive) return "ВСЕ ПРИЛОЖЕНИЯ";
        if (isL3RelayCascadeActive()
                || bytesFromTarget() > 0
                || ColgramTelegramWsBridge.hasWorkedOnCurrentNetwork()
                || strategyFound) {
            return "АКТИВЕН";
        }
        return "ПОДКЛЮЧЕНИЕ";
    }

    static boolean isWsPreferredForTransport(boolean cellular) {
        return cellular ? cellularWssPreferredHint : wifiWssPreferredHint;
    }

    static boolean isWsPreferredForCurrentTransport() {
        if (!hintsLoaded) {
            loadPersistedHintsIfNeeded(resolveAppContext());
        }
        return isWsPreferredForTransport(cellularNetwork);
    }

    static void setWsPreferredForTransportForTest(boolean cellular, boolean preferred) {
        if (cellular) cellularWssPreferredHint = preferred;
        else wifiWssPreferredHint = preferred;
    }

    static boolean isWsPreferredAnyBucket() {
        if (isWsPreferredForCurrentTransport()) return true;
        for (int i = 0; i < dcWsPreferred.length(); i++) {
            if (dcWsPreferred.get(i) != 0) return true;
        }
        return false;
    }

    private static final long MAX_ACTIVE_UPLOAD_UNREPLIED_MS = 60_000L;
    static final long MIN_ESTABLISHED_REPLY_EXPECTING_TX_BYTES = 48L;
    static final long MIN_ESTABLISHED_PENDING_REAP_MS = 8_000L;
    static final long MIN_ESTABLISHED_NON_STALLED_PENDING_REAP_MS = 65_000L;
    static final long LIVE_MAIN_DC_RX_FRESHNESS_MS = 45_000L;
    static final long LIVE_MAIN_DC_MAX_PENDING_TX_MS = 20_000L;
    static final long MAIN_DC_STALLED_REAP_QUIET_RX_MS = 20_000L;
    /** CG50 P0-1: Non-stalled Main-DC wedged-Updating silent-RX threshold (25s; fast <25s reap requires kernelStalled). */
    static final long UPDATING_WEDGED_MAIN_DC_SILENT_RX_MS = 25_000L;
    /** CG47/CG50: One-shot deadline-driven silent-write watchdog (0Hz idle, zero per-TX TCP_INFO syscalls). */
    static final long SILENT_WRITE_WATCHDOG_PERIOD_MS = 1_000L;
    static final long SILENT_WRITE_MIN_RESCHEDULE_MS = 100L;
    static final long SILENT_WRITE_KERNEL_POLL_MS = 15_000L;
    static final long SILENT_WRITE_MIN_TX_BYTES = 48L;
    /** CG50/CG64: Pre-57s /apiws keepalive in FG (42s); screen-off 180s, Doze 300s (no 45s BG wake). */
    static final long IDLE_MAIN_DC_KEEPALIVE_THRESHOLD_MS = 42_000L;
    static final long IDLE_MAIN_DC_SCREEN_OFF_THRESHOLD_MS = 90_000L;
    static final long IDLE_MAIN_DC_SCREEN_OFF_ECO_THRESHOLD_MS = 90_000L;
    static final long IDLE_MAIN_DC_DOZE_THRESHOLD_MS = 150_000L;
    static final long MAIN_DC_KEEPALIVE_CALLBACK_COOLDOWN_MS = 10_000L;
    static final long MAIN_DC_KEEPALIVE_CALLBACK_MAX_COOLDOWN_MS = 60_000L;
    static final long MAIN_DC_IMMEDIATE_CALLBACK_COOLDOWN_MS = 2_500L;

    static long computeMainDcProactiveCooldownMs(int streak) {
        if (streak <= 0) return MAIN_DC_KEEPALIVE_CALLBACK_COOLDOWN_MS;
        int shift = Math.min(streak, 4);
        return Math.min(MAIN_DC_KEEPALIVE_CALLBACK_MAX_COOLDOWN_MS,
                MAIN_DC_KEEPALIVE_CALLBACK_COOLDOWN_MS << shift);
    }

    static long effectiveIdleMainDcThresholdMs(boolean screenInteractive, boolean deviceIdle) {
        return effectiveIdleMainDcThresholdMs(
                screenInteractive, deviceIdle, ColgramConfig.isAlwaysBackgroundEnabled());
    }

    static long effectiveIdleMainDcThresholdMs(boolean screenInteractive, boolean deviceIdle,
                                               boolean alwaysBackground) {
        if (deviceIdle) return IDLE_MAIN_DC_DOZE_THRESHOLD_MS;
        if (!screenInteractive) {
            return alwaysBackground
                    ? IDLE_MAIN_DC_SCREEN_OFF_THRESHOLD_MS
                    : IDLE_MAIN_DC_SCREEN_OFF_ECO_THRESHOLD_MS;
        }
        return IDLE_MAIN_DC_KEEPALIVE_THRESHOLD_MS;
    }

    private static long currentIdleMainDcThresholdMs() {
        android.content.Context ctx = appContext;
        boolean doze = ctx != null && ColgramPowerGuard.isDeviceIdle(ctx);
        return effectiveIdleMainDcThresholdMs(
                isScreenInteractiveForKeepalive(), doze, ColgramConfig.isAlwaysBackgroundEnabled());
    }
    static final long SILENT_WRITE_MAIN_DC_DIRECT_PROBE_MS = 2_500L;
    static final long SILENT_WRITE_MAIN_DC_L3_PROBE_MS = 3_000L;
    static final long SILENT_WRITE_STALLED_MAIN_DC_DIRECT_MS = 2_500L;
    static final long SILENT_WRITE_STALLED_MAIN_DC_L3_MS = 3_500L;
    static final long SILENT_WRITE_STALLED_UNESTABLISHED_MAIN_DC_DIRECT_MS = 4_500L;
    static final long SILENT_WRITE_STALLED_UNESTABLISHED_MAIN_DC_L3_MS = 5_500L;
    static final long SILENT_WRITE_STALLED_MEDIA_DC_MS = 6_000L;
    static final long SILENT_WRITE_MAIN_DC_DIRECT_MS = 65_000L;
    static final long SILENT_WRITE_MAIN_DC_L3_MS = 90_000L;
    static final long SILENT_WRITE_UNESTABLISHED_MAIN_DC_DIRECT_MS = 7_500L;
    static final long SILENT_WRITE_UNESTABLISHED_MAIN_DC_L3_MS = 9_000L;
    static final long SILENT_WRITE_MEDIA_DC_MS = 65_000L;
    static final long STRICT_L3_DIRECT_REPROMOTE_INTERVAL_MS = 180_000L;
    static final long L3_RAW_SILENT_STREAK_DECAY_MS = 120_000L;
    static final long HOST_STRATEGY_STALE_UNCONFIRMED_TTL_MS = 30L * 60_000L;
    static final long L3_RELAY_FAIL_WINDOW_TTL_MS = 60_000L;
    static final int L3_PUBLIC_RELAY_FIRST_READ_TIMEOUT_MS = 2_200;
    static final int L3_MASQUE_LOOPBACK_FIRST_READ_TIMEOUT_MS = 4_000;
    static volatile Runnable silentWriteReplenishHookForTest;
    static volatile java.util.function.Consumer<Boolean> silentWritePreReapProbeHookForTest;
    static volatile java.util.function.Predicate<java.io.Closeable> tcpStallProbeForTest;

    static void setSilentWriteReplenishHookForTest(Runnable hook) {
        silentWriteReplenishHookForTest = hook;
    }

    static void setSilentWritePreReapProbeHookForTest(java.util.function.Consumer<Boolean> hook) {
        silentWritePreReapProbeHookForTest = hook;
    }

    static int l3RelayFirstReadTimeoutMs(boolean encryptedLoopbackRelay) {
        return encryptedLoopbackRelay
                ? L3_MASQUE_LOOPBACK_FIRST_READ_TIMEOUT_MS
                : L3_PUBLIC_RELAY_FIRST_READ_TIMEOUT_MS;
    }

    private static boolean isHighRttSlowLink() {
        try {
            if (org.colgram.core.net.MasqueH2Engine.getObservedPingRttMs() > 400L) {
                return true;
            }
            if (ColgramTelegramWsBridge.getEffectiveLiveRttMs() > 500L) {
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    static int computeColdUnverifiedRawTimeoutMs(long observedRttMs) {
        if (observedRttMs > 180L) {
            return (int) Math.min(3_500L, Math.max(firstReplyTimeoutMs(), observedRttMs * 3L + 400L));
        }
        return 450;
    }

    static long silentWritePreReapProbeThresholdMs(boolean viaL3Relay) {
        return viaL3Relay ? SILENT_WRITE_MAIN_DC_L3_PROBE_MS : SILENT_WRITE_MAIN_DC_DIRECT_PROBE_MS;
    }

    static long silentWriteThresholdMs(boolean mainDc, boolean viaL3Relay) {
        if (!mainDc) return SILENT_WRITE_MEDIA_DC_MS;
        return viaL3Relay ? SILENT_WRITE_MAIN_DC_L3_MS : SILENT_WRITE_MAIN_DC_DIRECT_MS;
    }

    static long silentWriteThresholdMs(boolean mainDc, boolean viaL3Relay,
                                       boolean established, boolean kernelStalled) {
        if (!mainDc) {
            if (established) {
                return kernelStalled
                        ? SILENT_WRITE_STALLED_MEDIA_DC_MS
                        : (viaL3Relay ? SILENT_WRITE_MAIN_DC_L3_MS : SILENT_WRITE_MEDIA_DC_MS);
            }
            return SILENT_WRITE_STALLED_MEDIA_DC_MS;
        }
        if (established) {
            if (kernelStalled) {
                return viaL3Relay
                        ? SILENT_WRITE_STALLED_MAIN_DC_L3_MS
                        : SILENT_WRITE_STALLED_MAIN_DC_DIRECT_MS;
            }
            return viaL3Relay ? SILENT_WRITE_MAIN_DC_L3_MS : SILENT_WRITE_MAIN_DC_DIRECT_MS;
        }
        if (kernelStalled) {
            return viaL3Relay
                    ? SILENT_WRITE_STALLED_UNESTABLISHED_MAIN_DC_L3_MS
                    : SILENT_WRITE_STALLED_UNESTABLISHED_MAIN_DC_DIRECT_MS;
        }
        if (isHighRttSlowLink()) {
            return 14_000L;
        }
        return viaL3Relay
                ? SILENT_WRITE_UNESTABLISHED_MAIN_DC_L3_MS
                : SILENT_WRITE_UNESTABLISHED_MAIN_DC_DIRECT_MS;
    }

    static long silentWriteUnestablishedMainDcThresholdMs(boolean viaL3Relay) {
        return viaL3Relay ? SILENT_WRITE_UNESTABLISHED_MAIN_DC_L3_MS : SILENT_WRITE_UNESTABLISHED_MAIN_DC_DIRECT_MS;
    }

    static void setTcpStallProbeForTest(java.util.function.Predicate<java.io.Closeable> probe) {
        tcpStallProbeForTest = probe;
    }

    private static Socket extractUpstreamSocket(java.io.Closeable upstream) {
        if (upstream instanceof ColgramNativeDesync.NativeSocket) {
            return (ColgramNativeDesync.NativeSocket) upstream;
        }
        if (upstream instanceof ColgramTelegramWsBridge.WsSession) {
            ColgramTelegramWsBridge.WsSession ws = (ColgramTelegramWsBridge.WsSession) upstream;
            if (ws.rawSocket != null) return ws.rawSocket;
            return ws.socket;
        }
        if (upstream instanceof Socket) {
            return (Socket) upstream;
        }
        return null;
    }

    static boolean isSessionUpstreamTcpStalled(ActiveSession s) {
        if (s == null) return false;
        java.io.Closeable u = s.upstream;
        if (u == null) return false;
        java.util.function.Predicate<java.io.Closeable> hook = tcpStallProbeForTest;
        if (hook != null) {
            try {
                return hook.test(u);
            } catch (Throwable ignored) {
                return false;
            }
        }
        Socket sock = extractUpstreamSocket(u);
        return sock != null && ColgramNativeDesync.isSocketTcpStalled(sock);
    }

    static final long MEDIA_DC_STALLED_REAP_QUIET_RX_MS = 8_000L;

    /**
     * Unified TCP stall predicate shared across all stall/stale session checks and live Main-DC
     * probes: suppresses transient stall hints on established Main-DC sessions with fresh RX
     * (< MAIN_DC_STALLED_REAP_QUIET_RX_MS) and active media/system-wide streams with recent RX
     * (< MEDIA_DC_STALLED_REAP_QUIET_RX_MS) so brief LTE packet loss never tears down live chats
     * or channel audio mid-stream.
     */
    static boolean isSessionEffectivelyStalled(ActiveSession s, long nowMs) {
        if (s == null || !isSessionUpstreamTcpStalled(s)) return false;
        if (s.hasReceivedUpstreamRx) {
            long graceMs = s.mainDc ? MAIN_DC_STALLED_REAP_QUIET_RX_MS : MEDIA_DC_STALLED_REAP_QUIET_RX_MS;
            if ((nowMs - s.lastRxAtMs) < graceMs) {
                return false;
            }
        }
        return true;
    }

    static final class ActiveSession {
        final Socket client;
        volatile java.io.Closeable upstream;
        final boolean telegram;
        volatile boolean mainDc;
        volatile boolean viaL3Relay;
        final boolean systemWide;
        final long createdAtMs;
        volatile long lastTxAtMs;
        volatile long lastRxAtMs;
        volatile long pendingReplySinceMs;
        volatile long firstUnansweredTxAtMs;
        volatile long silentProbeFiredForTxAtMs;
        volatile boolean manageWatchdog;
        volatile boolean writingUpstream;
        volatile boolean hasExplicitTxSizes;
        volatile long txBytesSinceReply;
        volatile boolean hasReceivedUpstreamRx;
        private final java.util.concurrent.atomic.AtomicBoolean closed =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        ActiveSession(Socket client, java.io.Closeable upstream, boolean telegram, long nowMs) {
            this(client, upstream, telegram, false, false, nowMs);
        }

        ActiveSession(Socket client, java.io.Closeable upstream, boolean telegram, boolean mainDc, long nowMs) {
            this(client, upstream, telegram, mainDc, false, nowMs);
        }

        ActiveSession(Socket client, java.io.Closeable upstream, boolean telegram,
                      boolean mainDc, boolean systemWide, long nowMs) {
            this.client = client;
            this.upstream = upstream;
            this.telegram = telegram;
            this.mainDc = mainDc;
            this.systemWide = systemWide;
            this.createdAtMs = nowMs;
            this.lastTxAtMs = nowMs;
            this.lastRxAtMs = nowMs;
            this.pendingReplySinceMs = 0L;
        }

        void setUpstream(java.io.Closeable next) {
            if (next != null) {
                this.upstream = next;
            }
        }

        void updateMainDcFromObfuscated2RawDc(int rawDcId) {
            if (ColgramTelegramWsBridge.Obfuscated2FrameSplitter.normalizeDcId(rawDcId) > 0) {
                this.mainDc = !ColgramTelegramWsBridge.Obfuscated2FrameSplitter.isMediaDcId(rawDcId);
                if (this.mainDc && manageWatchdog && telegram && !systemWide) {
                    scheduleIdleMainDcWatchdogIfNeeded();
                }
            }
        }

        void onClientTx(long nowMs) {
            this.lastTxAtMs = nowMs;
            if (upstream instanceof ColgramTelegramWsBridge.WsSession) {
                ((ColgramTelegramWsBridge.WsSession) upstream).lastTxAtMs = nowMs;
            }
            if (pendingReplySinceMs == 0L) {
                pendingReplySinceMs = nowMs;
            }
            boolean armedFresh = false;
            if (!hasExplicitTxSizes && firstUnansweredTxAtMs == 0L) {
                firstUnansweredTxAtMs = nowMs;
                armedFresh = true;
            }
            if (armedFresh && manageWatchdog && telegram && !systemWide) {
                scheduleSilentWriteWatchdogIfNeeded();
            }
        }

        void onClientTx(long nowMs, int txBytes) {
            this.hasExplicitTxSizes = true;
            if (txBytes <= 0) {
                this.lastTxAtMs = nowMs;
                return;
            }
            this.txBytesSinceReply += txBytes;
            boolean armedFresh = false;
            if (firstUnansweredTxAtMs == 0L
                    && (txBytes >= SILENT_WRITE_MIN_TX_BYTES
                        || this.txBytesSinceReply >= SILENT_WRITE_MIN_TX_BYTES)) {
                firstUnansweredTxAtMs = nowMs;
                armedFresh = true;
            }
            this.lastTxAtMs = nowMs;
            if (upstream instanceof ColgramTelegramWsBridge.WsSession) {
                ((ColgramTelegramWsBridge.WsSession) upstream).lastTxAtMs = nowMs;
            }
            if (pendingReplySinceMs == 0L
                    && (!hasReceivedUpstreamRx
                        || this.txBytesSinceReply >= MIN_ESTABLISHED_REPLY_EXPECTING_TX_BYTES)) {
                pendingReplySinceMs = nowMs;
            }
            // CG50 P0-2: Only schedule silent-write watchdog on 0 -> now transition, never per TX chunk.
            if (armedFresh && manageWatchdog && telegram && !systemWide) {
                scheduleSilentWriteWatchdogIfNeeded();
            }
        }

        void onUpstreamControlRx(long nowMs) {
            lastRxAtMs = nowMs;
            if (upstream instanceof ColgramTelegramWsBridge.WsSession) {
                ((ColgramTelegramWsBridge.WsSession) upstream).recordUpstreamActivityAt(nowMs);
            }
            if (!systemWide) {
                lastRxTimestampMs.set(nowMs);
                if (mainDc) {
                    // Track WS control frames separately so PING/PONG never masks stalled MTProto app RX.
                    lastMainDcControlRxTimestampMs.set(nowMs);
                }
            }
        }

        void onUpstreamRx(long nowMs) {
            boolean hadUnanswered = firstUnansweredTxAtMs > 0L;
            hasReceivedUpstreamRx = true;
            lastRxAtMs = nowMs;
            if (upstream instanceof ColgramTelegramWsBridge.WsSession) {
                ((ColgramTelegramWsBridge.WsSession) upstream).recordUpstreamActivityAt(nowMs);
            }
            pendingReplySinceMs = 0L;
            firstUnansweredTxAtMs = 0L;
            silentProbeFiredForTxAtMs = 0L;
            txBytesSinceReply = 0L;
            if (!systemWide) {
                lastRxTimestampMs.set(nowMs);
                if (mainDc) {
                    lastMainDcRxTimestampMs.set(nowMs);
                    lastMainDcOrPushRxTimestampMs.set(nowMs);
                    mainDcProactiveCallbackStreak.set(0);
                }
                // CG50 P0-2: Only scan ACTIVE_SESSIONS to park watchdog when firstUnansweredTxAtMs
                // actually transitioned >0 -> 0 (eliminates per-64KB-RX scan during downloads).
                if (hadUnanswered && manageWatchdog && telegram && isSilentWriteWatchdogRunningForTest()) {
                    maybeStopSilentWriteWatchdogIfIdle();
                }
            }
        }

        boolean closeNow() {
            if (!closed.compareAndSet(false, true)) return false;
            (systemWide ? SYSTEM_WIDE_SESSIONS : ACTIVE_SESSIONS).remove(this);
            if (!systemWide) {
                maybeStopSilentWriteWatchdogIfIdle();
                maybeStopIdleMainDcWatchdogIfEmpty();
            }
            closeQuietly(upstream);
            abortClientSocketFast(client);
            return true;
        }
    }

    static boolean classifyMainDcFromObfuscated2(int rawDcId, boolean fallbackMainDc) {
        if (ColgramTelegramWsBridge.Obfuscated2FrameSplitter.normalizeDcId(rawDcId) > 0) {
            return !ColgramTelegramWsBridge.Obfuscated2FrameSplitter.isMediaDcId(rawDcId);
        }
        return fallbackMainDc;
    }

    static boolean resolveReplayMediaDcHint(String destHost, byte[] replayBytes, boolean fallbackIsMedia) {
        int rawDcHint = (replayBytes != null && replayBytes.length >= 64)
                ? ColgramTelegramWsBridge.extractRawDcFromObfuscated2(replayBytes, replayBytes.length)
                : 0;
        int effectiveSignedDc = ColgramTelegramDcAddresses.resolveEffectiveSignedDc(destHost, rawDcHint);
        if (effectiveSignedDc != 0) {
            return effectiveSignedDc < 0;
        }
        if (ColgramTelegramWsBridge.Obfuscated2FrameSplitter.normalizeDcId(rawDcHint) > 0) {
            return ColgramTelegramWsBridge.isMediaDcId(rawDcHint);
        }
        return fallbackIsMedia;
    }

    static ActiveSession registerActiveSession(Socket client, java.io.Closeable upstream, boolean telegram) {
        return registerActiveSession(client, upstream, telegram, false, false);
    }

    static ActiveSession registerActiveSession(Socket client, java.io.Closeable upstream,
                                               boolean telegram, boolean mainDc) {
        return registerActiveSession(client, upstream, telegram, mainDc, false);
    }

    static ActiveSession registerActiveSession(Socket client, java.io.Closeable upstream,
                                               boolean telegram, boolean mainDc, boolean systemWide) {
        ActiveSession session = registerActiveSessionAt(
                client, upstream, telegram, mainDc, systemWide, safeElapsedRealtime());
        session.manageWatchdog = true;
        if (!systemWide && telegram) {
            scheduleSilentWriteWatchdogIfNeeded();
            if (mainDc) {
                scheduleIdleMainDcWatchdogIfNeeded();
            }
        }
        return session;
    }

    static ActiveSession registerActiveSessionAt(Socket client, java.io.Closeable upstream,
                                                 boolean telegram, long nowMs) {
        return registerActiveSessionAt(client, upstream, telegram, false, false, nowMs);
    }

    static ActiveSession registerActiveSessionAt(Socket client, java.io.Closeable upstream,
                                                 boolean telegram, boolean mainDc, long nowMs) {
        return registerActiveSessionAt(client, upstream, telegram, mainDc, false, nowMs);
    }

    static ActiveSession registerActiveSessionAt(Socket client, java.io.Closeable upstream,
                                                 boolean telegram, boolean mainDc,
                                                 boolean systemWide, long nowMs) {
        ActiveSession session = new ActiveSession(client, upstream, telegram, mainDc, systemWide, nowMs);
        if (systemWide) {
            SYSTEM_WIDE_SESSIONS.add(session);
            if (SYSTEM_WIDE_SESSIONS.size() >= SYSTEM_WIDE_EAGER_REAP_THRESHOLD) {
                long prev = lastEagerSysWideReapAtMs;
                if (prev == 0L || nowMs < prev || (nowMs - prev) >= 2_000L) {
                    lastEagerSysWideReapAtMs = nowMs;
                    reapStaleSystemWideSessionsAt(nowMs, SYSTEM_WIDE_IDLE_REAP_MS);
                }
            }
            evictOverflowSystemWideSessionsLocked();
        } else {
            ACTIVE_SESSIONS.add(session);
            evictOverflowSessionsLocked();
            if (mainDc && cellularNetwork) {
                retuneSessionKeepalive(session, cellularKeepaliveMode(false));
            }
        }
        return session;
    }

    static int sessionEvictTierForTest(ActiveSession s, long nowMs) {
        return sessionEvictTier(s, nowMs);
    }

    private static int sessionEvictTier(ActiveSession s, long nowMs) {
        if (s.client == null || s.client.isClosed()) return 7;
        if (!s.telegram) {
            if (!s.writingUpstream
                    && s.pendingReplySinceMs > 0L
                    && (nowMs - s.pendingReplySinceMs) >= 15_000L
                    && (nowMs - s.lastTxAtMs) >= 15_000L) {
                return 6;
            }
            return 5;
        }
        boolean ignoreTinyAckPending = s.hasReceivedUpstreamRx
                && s.hasExplicitTxSizes
                && s.txBytesSinceReply < MIN_ESTABLISHED_REPLY_EXPECTING_TX_BYTES;
        boolean stalled = !ignoreTinyAckPending
                && !s.writingUpstream
                && s.pendingReplySinceMs > 0L
                && (nowMs - s.pendingReplySinceMs) >= 15_000L
                && (nowMs - s.lastTxAtMs) >= 15_000L;
        if (!s.mainDc) {
            // Bulk Media/CDN sessions ALWAYS evict ahead of live Main-DC messaging sessions.
            if (stalled) return 4;
            if (s.pendingReplySinceMs == 0L || ignoreTinyAckPending) return 3;
            return 2;
        }
        if (stalled) return 2;
        if (s.pendingReplySinceMs == 0L || ignoreTinyAckPending) return 1;
        return 0; // Fresh Main-DC messaging (<15s awaiting reply or actively transmitting): protect until last.
    }

    private static void evictOverflowList(java.util.concurrent.CopyOnWriteArrayList<ActiveSession> list, int cap) {
        long nowMs = safeElapsedRealtime();
        while (list.size() > cap) {
            ActiveSession victim = null;
            int vTier = -1;
            for (ActiveSession s : list) {
                if (s == null) continue;
                int sTier = sessionEvictTier(s, nowMs);
                if (victim == null || sTier > vTier) {
                    victim = s;
                    vTier = sTier;
                    continue;
                }
                if (sTier == vTier) {
                    long sAge = s.pendingReplySinceMs > 0L ? s.pendingReplySinceMs : s.lastRxAtMs;
                    long vAge = victim.pendingReplySinceMs > 0L ? victim.pendingReplySinceMs : victim.lastRxAtMs;
                    if (sAge < vAge) victim = s;
                }
            }
            if (victim == null) break;
            if (!victim.closeNow()) {
                list.remove(victim);
            }
        }
    }

    private static void evictOverflowSessionsLocked() {
        long nowMs = safeElapsedRealtime();
        while (ACTIVE_SESSIONS.size() > MAX_ACTIVE_SESSIONS) {
            ActiveSession victim = null;
            int vTier = -1;
            for (ActiveSession s : ACTIVE_SESSIONS) {
                if (s == null) continue;
                int sTier = sessionEvictTier(s, nowMs);
                if (victim == null || sTier > vTier) {
                    victim = s;
                    vTier = sTier;
                    continue;
                }
                if (sTier == vTier) {
                    long sAge = s.pendingReplySinceMs > 0L ? s.pendingReplySinceMs : s.lastRxAtMs;
                    long vAge = victim.pendingReplySinceMs > 0L ? victim.pendingReplySinceMs : victim.lastRxAtMs;
                    if (sAge < vAge) victim = s;
                }
            }
            if (victim == null) break;
            if (!victim.closeNow()) {
                ACTIVE_SESSIONS.remove(victim);
            }
        }
    }

    private static void evictOverflowSystemWideSessionsLocked() {
        evictOverflowList(SYSTEM_WIDE_SESSIONS, MAX_SYSTEM_WIDE_SESSIONS);
    }

    static void unregisterActiveSession(ActiveSession session) {
        if (session != null) {
            (session.systemWide ? SYSTEM_WIDE_SESSIONS : ACTIVE_SESSIONS).remove(session);
            if (!session.systemWide) {
                maybeStopSilentWriteWatchdogIfIdle();
                if (session.mainDc) {
                    maybeStopIdleMainDcWatchdogIfEmpty();
                }
            }
        }
    }

    private static final Object SILENT_WRITE_WATCHDOG_LOCK = new Object();
    private static volatile java.util.concurrent.ScheduledThreadPoolExecutor silentWriteScheduler;
    private static volatile java.util.concurrent.ScheduledFuture<?> silentWriteWatchdogTask;
    private static volatile long silentWriteNextDeadlineMs = 0L;

    static boolean hasPendingSilentWriteSession() {
        if (ACTIVE_SESSIONS.isEmpty()) return false;
        for (ActiveSession s : ACTIVE_SESSIONS) {
            if (s == null || !s.telegram || s.systemWide) continue;
            if (!s.hasReceivedUpstreamRx && !s.mainDc) continue;
            if (s.client == null || s.client.isClosed()) continue;
            long unansweredSince = s.firstUnansweredTxAtMs;
            if (unansweredSince <= 0L) continue;
            if (s.hasExplicitTxSizes && s.txBytesSinceReply < SILENT_WRITE_MIN_TX_BYTES) continue;
            if (s.hasReceivedUpstreamRx && s.lastRxAtMs >= unansweredSince) continue;
            return true;
        }
        return false;
    }

    static long computeNextSilentWriteCheckDelayMs(long nowMs) {
        if (ACTIVE_SESSIONS.isEmpty()) return -1L;
        long earliestDeadlineMs = Long.MAX_VALUE;
        for (ActiveSession s : ACTIVE_SESSIONS) {
            if (s == null || !s.telegram || s.systemWide) continue;
            if (!s.hasReceivedUpstreamRx && !s.mainDc) continue;
            if (s.client == null || s.client.isClosed()) continue;
            long unansweredSince = s.firstUnansweredTxAtMs;
            if (unansweredSince <= 0L) continue;
            if (s.hasExplicitTxSizes && s.txBytesSinceReply < SILENT_WRITE_MIN_TX_BYTES) continue;
            if (s.hasReceivedUpstreamRx && s.lastRxAtMs >= unansweredSince) continue;
            // CG50 P0-2: Pure arithmetic deadline — NEVER call isSessionUpstreamTcpStalled(s)
            // (ParcelFileDescriptor.fromSocket + dup + getsockopt(TCP_INFO) + close) on the TX hot path!
            // TCP_INFO is probed strictly inside runSilentWriteWatchdogTick() -> reapSilentWriteDeadSessions().
            long hardDeadlineMs = unansweredSince + silentWriteThresholdMs(
                    s.mainDc, s.viaL3Relay, s.hasReceivedUpstreamRx, false);
            long deadlineMs = hardDeadlineMs;
            if (s.mainDc && s.silentProbeFiredForTxAtMs != unansweredSince) {
                long probeDeadlineMs = unansweredSince + silentWritePreReapProbeThresholdMs(s.viaL3Relay);
                if (probeDeadlineMs < deadlineMs) {
                    deadlineMs = probeDeadlineMs;
                }
            } else if (s.hasReceivedUpstreamRx) {
                long stallCheckFloorMs = unansweredSince + silentWriteThresholdMs(
                        s.mainDc, s.viaL3Relay, true, true);
                long nextPollMs = Math.max(stallCheckFloorMs, nowMs + SILENT_WRITE_KERNEL_POLL_MS);
                if (nextPollMs < deadlineMs) {
                    deadlineMs = nextPollMs;
                }
            }
            if (deadlineMs < earliestDeadlineMs) {
                earliestDeadlineMs = deadlineMs;
            }
        }
        if (earliestDeadlineMs == Long.MAX_VALUE) {
            return -1L;
        }
        return Math.max(SILENT_WRITE_MIN_RESCHEDULE_MS, earliestDeadlineMs - nowMs);
    }

    static void scheduleSilentWriteWatchdogIfNeeded() {
        if (isNetPulseV2()) return;
        long now = safeElapsedRealtime();
        long delayMs = computeNextSilentWriteCheckDelayMs(now);
        if (delayMs < 0L) {
            maybeStopSilentWriteWatchdogIfIdle();
            return;
        }
        ensureSilentWriteWatchdogStarted(now, delayMs);
    }

    private static void ensureSilentWriteWatchdogStarted(long nowMs, long delayMs) {
        if (isNetPulseV2()) return;
        if (ACTIVE_SESSIONS.isEmpty()) return;
        long targetDeadlineMs = nowMs + delayMs;
        synchronized (SILENT_WRITE_WATCHDOG_LOCK) {
            if (ACTIVE_SESSIONS.isEmpty()) return;
            java.util.concurrent.ScheduledFuture<?> existing = silentWriteWatchdogTask;
            if (existing != null && !existing.isCancelled() && !existing.isDone()) {
                if (silentWriteNextDeadlineMs > 0L && targetDeadlineMs >= silentWriteNextDeadlineMs - 200L) {
                    return;
                }
                existing.cancel(false);
            }
            scheduleSilentWriteOneShotLocked(targetDeadlineMs, delayMs);
        }
    }

    private static void scheduleSilentWriteOneShotLocked(long targetDeadlineMs, long delayMs) {
        java.util.concurrent.ScheduledThreadPoolExecutor sched = silentWriteScheduler;
        if (sched == null || sched.isShutdown()) {
            sched = new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
                Thread t = new Thread(r, "colgram-silent-tx-wd");
                t.setDaemon(true);
                t.setUncaughtExceptionHandler((th, ex) ->
                        safeLogW("Silent-write watchdog uncaught: " + ex));
                return t;
            });
            sched.setKeepAliveTime(5L, java.util.concurrent.TimeUnit.SECONDS);
            sched.allowCoreThreadTimeOut(true);
            sched.setRemoveOnCancelPolicy(true);
            silentWriteScheduler = sched;
        }
        silentWriteNextDeadlineMs = targetDeadlineMs;
        silentWriteWatchdogTask = sched.schedule(
                ColgramDpiBypass::runSilentWriteWatchdogTick,
                Math.max(SILENT_WRITE_MIN_RESCHEDULE_MS, delayMs),
                java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    private static void maybeStopSilentWriteWatchdogIfIdle() {
        if (hasPendingSilentWriteSession()) return;
        synchronized (SILENT_WRITE_WATCHDOG_LOCK) {
            if (hasPendingSilentWriteSession()) return;
            java.util.concurrent.ScheduledFuture<?> task = silentWriteWatchdogTask;
            silentWriteWatchdogTask = null;
            silentWriteNextDeadlineMs = 0L;
            if (task != null) {
                task.cancel(false);
            }
        }
    }

    static boolean isSilentWriteWatchdogRunningForTest() {
        java.util.concurrent.ScheduledFuture<?> task = silentWriteWatchdogTask;
        return task != null && !task.isCancelled() && !task.isDone();
    }

    private static void runSilentWriteWatchdogTick() {
        try {
            if (!hasPendingSilentWriteSession()) {
                maybeStopSilentWriteWatchdogIfIdle();
                return;
            }
            reapSilentWriteDeadSessions();
            long now = safeElapsedRealtime();
            long nextDelayMs = computeNextSilentWriteCheckDelayMs(now);
            synchronized (SILENT_WRITE_WATCHDOG_LOCK) {
                if (nextDelayMs < 0L) {
                    silentWriteWatchdogTask = null;
                    silentWriteNextDeadlineMs = 0L;
                    return;
                }
                scheduleSilentWriteOneShotLocked(now + nextDelayMs, nextDelayMs);
            }
        } catch (Throwable ignored) {}
    }

    private static final Object IDLE_MAIN_DC_WATCHDOG_LOCK = new Object();
    private static volatile java.util.concurrent.ScheduledThreadPoolExecutor idleMainDcScheduler;
    private static volatile java.util.concurrent.ScheduledFuture<?> idleMainDcWatchdogTask;

    static boolean hasLiveMainDcSession() {
        if (ACTIVE_SESSIONS.isEmpty()) return false;
        for (ActiveSession s : ACTIVE_SESSIONS) {
            if (s == null || !s.telegram || s.systemWide || !s.mainDc) continue;
            if (s.client != null && s.client.isClosed()) continue;
            return true;
        }
        return false;
    }

    static boolean isInteractiveOrAlwaysBackgroundActive() {
        if (ColgramUiBridge.isAppInForeground()) {
            return true;
        }
        android.content.Context ctx = appContext;
        if (ctx != null && (ColgramPowerGuard.isDeviceIdle(ctx) || ColgramPowerGuard.shouldThrottle(ctx))) {
            return false;
        }
        // CG64: Do not wake Java/tgnet in screen-off BG even with alwaysBackground enabled;
        // OS SO_KEEPALIVE (180s/300s) + server TL_updatesTooLong still wake immediately.
        return isScreenInteractiveForKeepalive();
    }

    private static long sessionLatestActivityMs(ActiveSession s) {
        long latest = Math.max(s.createdAtMs, Math.max(s.lastTxAtMs, s.lastRxAtMs));
        if (s.upstream instanceof ColgramTelegramWsBridge.WsSession) {
            ColgramTelegramWsBridge.WsSession ws = (ColgramTelegramWsBridge.WsSession) s.upstream;
            latest = Math.max(latest, Math.max(ws.createdAtMs, Math.max(ws.lastTxAtMs, ws.lastRxAtMs)));
        }
        return latest;
    }

    private static long computeNextIdleMainDcCheckDelayMs(long nowMs) {
        long thresholdMs = currentIdleMainDcThresholdMs();
        if (isOverlayVpnActive() || !isInteractiveOrAlwaysBackgroundActive()) {
            return thresholdMs;
        }
        long maxRemaining = Long.MIN_VALUE;
        boolean anyLive = false;
        for (ActiveSession s : ACTIVE_SESSIONS) {
            if (s == null || !s.telegram || s.systemWide || !s.mainDc) continue;
            if (s.client != null && s.client.isClosed()) {
                ACTIVE_SESSIONS.remove(s);
                continue;
            }
            if (s.upstream instanceof ColgramTelegramWsBridge.WsSession
                    && ((ColgramTelegramWsBridge.WsSession) s.upstream).isClosed()) {
                ACTIVE_SESSIONS.remove(s);
                continue;
            }
            anyLive = true;
            long latest = sessionLatestActivityMs(s);
            long elapsed = (latest > 0L && nowMs >= latest) ? (nowMs - latest) : 0L;
            long remaining = thresholdMs - elapsed;
            if (remaining > maxRemaining) {
                maxRemaining = remaining;
            }
        }
        if (!anyLive || maxRemaining == Long.MIN_VALUE) {
            return thresholdMs;
        }
        if (maxRemaining <= 0L) {
            return computeMainDcProactiveCooldownMs(mainDcProactiveCallbackStreak.get());
        }
        return Math.max(IDLE_MAIN_DC_MIN_RESCHEDULE_MS, maxRemaining);
    }

    static void scheduleIdleMainDcWatchdogIfNeeded() {
        if (isNetPulseV2()) return;
        if (!hasLiveMainDcSession()) {
            maybeStopIdleMainDcWatchdogIfEmpty();
            return;
        }
        synchronized (IDLE_MAIN_DC_WATCHDOG_LOCK) {
            if (!hasLiveMainDcSession()) {
                maybeStopIdleMainDcWatchdogIfEmpty();
                return;
            }
            java.util.concurrent.ScheduledFuture<?> existing = idleMainDcWatchdogTask;
            if (existing != null && !existing.isCancelled() && !existing.isDone()) {
                return;
            }
            scheduleIdleMainDcOneShotLocked(computeNextIdleMainDcCheckDelayMs(safeElapsedRealtime()));
        }
    }

    private static void scheduleIdleMainDcOneShotLocked(long delayMs) {
        if (isNetPulseV2()) return;
        java.util.concurrent.ScheduledThreadPoolExecutor sched = idleMainDcScheduler;
        if (sched == null || sched.isShutdown()) {
            sched = new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
                Thread t = new Thread(r, "colgram-idle-maindc-wd");
                t.setDaemon(true);
                t.setUncaughtExceptionHandler((th, ex) ->
                        safeLogW("Idle Main-DC watchdog uncaught: " + ex));
                return t;
            });
            sched.setKeepAliveTime(5L, java.util.concurrent.TimeUnit.SECONDS);
            sched.allowCoreThreadTimeOut(true);
            sched.setRemoveOnCancelPolicy(true);
            idleMainDcScheduler = sched;
        }
        idleMainDcWatchdogTask = sched.schedule(
                ColgramDpiBypass::runIdleMainDcWatchdogTick,
                Math.max(IDLE_MAIN_DC_MIN_RESCHEDULE_MS, delayMs),
                java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    private static void maybeStopIdleMainDcWatchdogIfEmpty() {
        if (hasLiveMainDcSession()) return;
        synchronized (IDLE_MAIN_DC_WATCHDOG_LOCK) {
            if (hasLiveMainDcSession()) return;
            java.util.concurrent.ScheduledFuture<?> task = idleMainDcWatchdogTask;
            idleMainDcWatchdogTask = null;
            if (task != null) {
                task.cancel(false);
            }
        }
    }

    static boolean isIdleMainDcWatchdogRunningForTest() {
        java.util.concurrent.ScheduledFuture<?> task = idleMainDcWatchdogTask;
        return task != null && !task.isCancelled() && !task.isDone();
    }

    private static void runIdleMainDcWatchdogTick() {
        try {
            if (!hasLiveMainDcSession()) {
                maybeStopIdleMainDcWatchdogIfEmpty();
                return;
            }
            checkIdleMainDcKeepaliveIfNeeded();
            if (!hasLiveMainDcSession()) {
                maybeStopIdleMainDcWatchdogIfEmpty();
                return;
            }
            synchronized (IDLE_MAIN_DC_WATCHDOG_LOCK) {
                if (!hasLiveMainDcSession()) {
                    idleMainDcWatchdogTask = null;
                    return;
                }
                scheduleIdleMainDcOneShotLocked(computeNextIdleMainDcCheckDelayMs(safeElapsedRealtime()));
            }
        } catch (Throwable ignored) {}
    }

    public static boolean checkIdleMainDcKeepaliveIfNeeded() {
        if (isNetPulseV2()) {
            org.colgram.core.net.MasqueH2Engine.onWakePulse();
            return org.colgram.core.net.MasqueH2Engine.isConnected();
        }
        return checkIdleMainDcKeepaliveAt(safeElapsedRealtime(), isInteractiveOrAlwaysBackgroundActive());
    }

    static boolean checkIdleMainDcKeepaliveAt(long nowMs, boolean interactiveOrAlwaysBg) {
        if (isOverlayVpnActive() || !interactiveOrAlwaysBg) return false;
        boolean anyLive = false;
        boolean allIdle = true;
        long thresholdMs = currentIdleMainDcThresholdMs();
        for (ActiveSession s : ACTIVE_SESSIONS) {
            if (s == null || !s.telegram || s.systemWide || !s.mainDc) continue;
            if (s.client != null && s.client.isClosed()) {
                ACTIVE_SESSIONS.remove(s);
                continue;
            }
            if (s.upstream instanceof ColgramTelegramWsBridge.WsSession
                    && ((ColgramTelegramWsBridge.WsSession) s.upstream).isClosed()) {
                ACTIVE_SESSIONS.remove(s);
                continue;
            }
            anyLive = true;
            long latestActivityMs = sessionLatestActivityMs(s);
            if (latestActivityMs <= 0L || nowMs < latestActivityMs
                    || (nowMs - latestActivityMs) < thresholdMs) {
                allIdle = false;
            }
        }
        if (anyLive && allIdle) {
            return notifyMainDcHealthCallback(false, nowMs);
        }
        return false;
    }

    static boolean notifyMainDcHealthCallback(boolean immediate, long nowMs) {
        final Runnable cb = mainDcHealthCallback;
        if (cb == null) return false;
        synchronized (IDLE_MAIN_DC_WATCHDOG_LOCK) {
            if (immediate) {
                long prevImm = lastMainDcImmediateHealthCallbackAtMs.get();
                if (prevImm > 0L && nowMs >= prevImm
                        && (nowMs - prevImm) < MAIN_DC_IMMEDIATE_CALLBACK_COOLDOWN_MS) {
                    return false;
                }
                lastMainDcImmediateHealthCallbackAtMs.set(nowMs);
            } else {
                long prev = lastMainDcProactiveHealthCallbackAtMs.get();
                long cooldownMs = computeMainDcProactiveCooldownMs(mainDcProactiveCallbackStreak.get());
                if (prev > 0L && nowMs >= prev
                        && (nowMs - prev) < cooldownMs) {
                    return false;
                }
                lastMainDcProactiveHealthCallbackAtMs.set(nowMs);
                mainDcProactiveCallbackStreak.incrementAndGet();
            }
        }
        return submitToPool(MAIN_DC_HEALTH_CALLBACK_EXECUTOR, () -> {
            try {
                cb.run();
            } catch (Throwable ignored) {}
        }, "maindc-health-cb");
    }

    static boolean onMainDcUpstreamClosedUnexpectedly(ActiveSession tracked, boolean clientClosedFirst) {
        if (tracked == null || !tracked.telegram || tracked.systemWide || !tracked.mainDc) {
            return false;
        }
        if (clientClosedFirst || tracked.closed.get()) {
            return false;
        }
        if (tracked.client != null && tracked.client.isClosed()) {
            return false;
        }
        return notifyMainDcHealthCallback(true, safeElapsedRealtime());
    }

    /**
     * CG45 Active Per-Session Silent-Write Dead-Peer Watchdog:
     * 0Hz when idle (0 unanswered TX); ticks at 1Hz only while unanswered TX is in-flight,
     * fires a non-destructive Main-DC prewarm/probe once at 2.5s (direct) / 3.0s (L3),
     * gates fast Main-DC silent-write reaps (2.5s direct / 3.5s L3) strictly on kernel-confirmed
     * upstream TCP stall ({@link #isSessionUpstreamTcpStalled(ActiveSession)} and {@code !writingUpstream}),
     * and raises un-stalled hard ceilings to 9.0s (direct) / 10.5s (L3) / 7.5s-9.0s (unestablished)
     * so healthy slow LTE RPCs and 19s {@code TL_ping_delay_disconnect} never suffer false TCP-RSTs.
     */
    public static int reapSilentWriteDeadSessions() {
        return reapSilentWriteDeadSessions(null);
    }

    public static int reapSilentWriteDeadSessions(boolean[] outReapedMainDc) {
        if (isNetPulseV2()) {
            if (outReapedMainDc != null && outReapedMainDc.length > 0) {
                outReapedMainDc[0] = false;
            }
            return 0;
        }
        return reapSilentWriteDeadSessionsAt(safeElapsedRealtime(), outReapedMainDc);
    }

    static int reapSilentWriteDeadSessionsAt(long nowMs, boolean[] outReapedMainDc) {
        if (isOverlayVpnActive()) {
            if (outReapedMainDc != null && outReapedMainDc.length > 0) {
                outReapedMainDc[0] = false;
            }
            return 0;
        }
        int reaped = 0;
        boolean reapedMain = false;
        boolean reapedMainL3 = false;
        for (ActiveSession s : ACTIVE_SESSIONS) {
            if (s == null || !s.telegram || s.systemWide) continue;
            if (!s.hasReceivedUpstreamRx && !s.mainDc) continue;
            if (s.client == null || s.client.isClosed()) continue;
            long unansweredSince = s.firstUnansweredTxAtMs;
            if (unansweredSince <= 0L) continue;
            if (s.hasExplicitTxSizes && s.txBytesSinceReply < SILENT_WRITE_MIN_TX_BYTES) continue;
            if (s.hasReceivedUpstreamRx && s.lastRxAtMs >= unansweredSince) continue;
            if (nowMs < unansweredSince) continue;
            boolean kernelStalled = !s.writingUpstream && isSessionUpstreamTcpStalled(s);
            long thresholdMs = silentWriteThresholdMs(
                    s.mainDc, s.viaL3Relay, s.hasReceivedUpstreamRx, kernelStalled);
            long elapsedMs = nowMs - unansweredSince;
            if (elapsedMs < thresholdMs) {
                if (s.mainDc) {
                    long probeMs = silentWritePreReapProbeThresholdMs(s.viaL3Relay);
                    if (elapsedMs >= probeMs && s.silentProbeFiredForTxAtMs != unansweredSince) {
                        s.silentProbeFiredForTxAtMs = unansweredSince;
                        triggerSubThresholdMainDcPrewarm(s.viaL3Relay);
                    }
                }
                continue;
            }
            if (s.writingUpstream && (nowMs - s.lastTxAtMs) < thresholdMs) {
                continue;
            }
            // Protect active large media uploads that are continuously pushing TX bytes.
            if (!s.mainDc
                    && s.hasExplicitTxSizes
                    && s.txBytesSinceReply >= 8_192L
                    && (nowMs - s.lastTxAtMs) < 2_500L
                    && elapsedMs < MAX_ACTIVE_UPLOAD_UNREPLIED_MS) {
                continue;
            }
            if (s.closeNow()) {
                reaped++;
                if (s.mainDc) {
                    reapedMain = true;
                    if (s.viaL3Relay) reapedMainL3 = true;
                }
            }
        }
        if (outReapedMainDc != null && outReapedMainDc.length > 0) {
            outReapedMainDc[0] = reapedMain;
        }
        if (reaped > 0) {
            safeLogW("REAPED_SILENT_WRITE_DEAD_SESSIONS count=" + reaped
                    + " mainDc=" + reapedMain
                    + " remaining=" + ACTIVE_SESSIONS.size());
            if (reapedMain) {
                triggerAsyncHotPoolReplenishAfterSilentWriteReap(reapedMainL3);
            }
        }
        return reaped;
    }

    private static void triggerSubThresholdMainDcPrewarm(final boolean viaL3Relay) {
        if (viaL3Relay && !isOverlayVpnActive()) {
            ColgramWarpMasqueTunnel.probeLocalBridgeLivenessOnWakeAsync(1_500L);
        }
        java.util.function.Consumer<Boolean> hook = silentWritePreReapProbeHookForTest;
        if (hook != null) {
            try { hook.accept(viaL3Relay); } catch (Throwable ignored) {}
            return;
        }
        if (isOverlayVpnActive()) return;
        executeL3Probe(() -> {
            try {
                if (viaL3Relay || strictL3WhitelistDetected) {
                    int masquePort = ColgramWarpMasqueTunnel.activeLocalSocksPort();
                    if (masquePort > 0 && (ColgramWarpMasqueTunnel.isLocalSocksBridgeHealthy()
                            || ColgramWarpMasqueTunnel.isLocalSocksBridgeOpenAndUnwedged())) {
                        ColgramTelegramWsBridge.maintainL3HotPrewarmIfNeeded(appContext);
                    }
                } else {
                    ColgramTelegramWsBridge.warmMainDc();
                }
            } catch (Throwable ignored) {}
        });
    }

    private static void triggerAsyncHotPoolReplenishAfterSilentWriteReap(final boolean viaL3Relay) {
        if (viaL3Relay && !isOverlayVpnActive()) {
            ColgramWarpMasqueTunnel.probeLocalBridgeLivenessOnWakeAsync(1_500L);
        }
        Runnable hook = silentWriteReplenishHookForTest;
        if (hook != null) {
            try { hook.run(); } catch (Throwable ignored) {}
            return;
        }
        if (isOverlayVpnActive()) return;
        executeL3Probe(() -> {
            try {
                if (viaL3Relay || strictL3WhitelistDetected) {
                    int masquePort = ColgramWarpMasqueTunnel.activeLocalSocksPort();
                    if (masquePort > 0 && (ColgramWarpMasqueTunnel.isLocalSocksBridgeHealthy()
                            || ColgramWarpMasqueTunnel.isLocalSocksBridgeOpenAndUnwedged())) {
                        ColgramTelegramWsBridge.maintainL3HotPrewarmIfNeeded(appContext);
                    }
                } else {
                    ColgramTelegramWsBridge.warmUp();
                }
            } catch (Throwable ignored) {}
        });
    }

    /**
     * Reaps dead/half-open proxy sessions whose upstream stopped replying after client writes
     * AND whose client also stopped pushing TX bytes for {@code maxPendingReplyMs} (protecting
     * live big-file uploads actively pushing chunks up to a 60s hard ceiling), and (when
     * {@code maxIdleMs > 0}) recycles pre-sleep NAT-expired idle sockets on wake.
     * Never sends client WebSocket PING frames (Telegram /apiws drops on client PING).
     */
    public static int reapStaleSessions(long maxPendingReplyMs, long maxIdleMs) {
        if (isNetPulseV2()) return 0;
        return reapStaleSessionsAt(safeElapsedRealtime(), maxPendingReplyMs, maxIdleMs, null);
    }

    public static int reapStaleSessionsReportMainDc(long maxPendingReplyMs, long maxIdleMs,
                                                    boolean[] outReapedMainDc) {
        if (isNetPulseV2()) {
            if (outReapedMainDc != null && outReapedMainDc.length > 0) {
                outReapedMainDc[0] = false;
            }
            return 0;
        }
        return reapStaleSessionsAt(safeElapsedRealtime(), maxPendingReplyMs, maxIdleMs, outReapedMainDc);
    }

    /**
     * Lightweight kernel TCP_INFO reap safe to run even while Main DC is TG_STATE_CONNECTED:
     * closes only dead-client or kernel-stalled sockets (e.g. silently blackholed Media DCs)
     * without disturbing healthy Main DC connections.
     */
    public static int reapStalledTcpSessions() {
        return reapStalledTcpSessions(null);
    }

    public static int reapStalledTcpSessions(boolean[] outReapedMainDc) {
        if (isNetPulseV2()) {
            if (outReapedMainDc != null && outReapedMainDc.length > 0) {
                outReapedMainDc[0] = false;
            }
            return 0;
        }
        return reapStalledTcpSessionsAt(safeElapsedRealtime(), outReapedMainDc);
    }

    static int reapStalledTcpSessionsAt(long nowMs, boolean[] outReapedMainDc) {
        int reaped = 0;
        boolean reapedMain = false;
        for (ActiveSession s : ACTIVE_SESSIONS) {
            if (s == null) continue;
            boolean deadClient = s.client != null && s.client.isClosed();
            boolean tcpStalled = !deadClient && isSessionEffectivelyStalled(s, nowMs);
            if (deadClient || tcpStalled) {
                if (s.closeNow()) {
                    reaped++;
                    if (s.mainDc) reapedMain = true;
                }
            }
        }
        if (outReapedMainDc != null && outReapedMainDc.length > 0) {
            outReapedMainDc[0] = reapedMain;
        }
        if (reaped > 0) {
            safeLogI("REAPED_STALLED_TCP_SESSIONS count=" + reaped + " mainDc=" + reapedMain
                    + " remaining=" + ACTIVE_SESSIONS.size());
        }
        return reaped;
    }

    /**
     * CG37 targeted recovery for stuck {@code TG_STATE_UPDATING} ("Обновление..."): immediately
     * TCP-RSTs ({@code SO_LINGER=0} via {@link ActiveSession#closeNow()}) ONLY Telegram Main-DC
     * sessions that have received 0 upstream RX bytes for {@code >= maxSilentRxMs} (default 8s),
     * while leaving healthy Main-DC sessions, Media-DC streams, and the bound 127.0.0.1:9876
     * loopback listener completely untouched.
     */
    public static int reapWedgedUpdatingMainDcSessions(long maxSilentRxMs) {
        if (isNetPulseV2()) {
            if (isOverlayVpnActive()) return 0;
            long thresholdMs = Math.max(4_000L, maxSilentRxMs);
            int reaped = org.colgram.core.net.MasqueH2Engine.reapWedgedInteractiveFlows(thresholdMs);
            if (reaped > 0) {
                safeLogW("CG63 V2 REAPED_WEDGED_UPDATING_FLOWS count=" + reaped
                        + " silentThresholdMs=" + thresholdMs);
            }
            return reaped;
        }
        return reapWedgedUpdatingMainDcSessionsAt(safeElapsedRealtime(), maxSilentRxMs);
    }

    static int reapWedgedUpdatingMainDcSessionsAt(long nowMs, long maxSilentRxMs) {
        if (isOverlayVpnActive()) return 0;
        long requestedThresholdMs = Math.max(4_000L, maxSilentRxMs);
        int reaped = 0;
        for (ActiveSession s : ACTIVE_SESSIONS) {
            if (s == null || !s.telegram || !s.mainDc || s.systemWide) continue;
            if (s.client == null || s.client.isClosed()) continue;
            // CG41 P1-1: NEVER reap a healthy idle Main-DC session without an unreplied TX request!
            if (s.pendingReplySinceMs <= 0L) continue;
            // CG42: Require >= 48B TX since last reply so tiny transport acks during slow LTE sync
            // never trigger unnecessary RSTs.
            if (s.hasExplicitTxSizes && s.txBytesSinceReply < MIN_ESTABLISHED_REPLY_EXPECTING_TX_BYTES) {
                continue;
            }
            boolean kernelStalled = !s.writingUpstream && isSessionUpstreamTcpStalled(s);
            // CG50 P0-1: Established quiet Main-DC sessions (e.g. after >=88B TL_msgs_ack) with healthy
            // kernel TCP_INFO must NOT be RST'd at 8s; require >= 25s non-stalled quiet RX while keeping
            // fast <25s reap when kernelStalled == true, writingUpstream is wedged, or !hasReceivedUpstreamRx.
            long effectiveThresholdMs = (s.hasReceivedUpstreamRx && !kernelStalled && !s.writingUpstream)
                    ? Math.max(requestedThresholdMs, UPDATING_WEDGED_MAIN_DC_SILENT_RX_MS)
                    : requestedThresholdMs;
            long pendingMs = nowMs >= s.pendingReplySinceMs ? (nowMs - s.pendingReplySinceMs) : 0L;
            if (pendingMs < effectiveThresholdMs) continue;
            // CG41 #15: Allow reaping even when writingUpstream == true once TX write has stalled >= thresholdMs.
            if (s.writingUpstream) {
                long txStalledMs = nowMs >= s.lastTxAtMs ? (nowMs - s.lastTxAtMs) : 0L;
                if (txStalledMs < effectiveThresholdMs) continue;
            }
            long silentRxMs = nowMs >= s.lastRxAtMs ? (nowMs - s.lastRxAtMs) : 0L;
            if (silentRxMs >= effectiveThresholdMs) {
                if (s.closeNow()) {
                    reaped++;
                }
            }
        }
        if (reaped > 0) {
            safeLogW("REAPED_WEDGED_UPDATING_MAIN_DC count=" + reaped
                    + " silentThresholdMs=" + requestedThresholdMs
                    + " remaining=" + ACTIVE_SESSIONS.size());
        }
        return reaped;
    }

    public static boolean hasLiveEstablishedMainDcSession() {
        if (isNetPulseV2()) {
            return org.colgram.core.net.MasqueH2Engine.isConnected()
                    && org.colgram.core.net.MasqueH2Engine.hasRecentMainDcFlowRxWithin(LIVE_MAIN_DC_RX_FRESHNESS_MS);
        }
        return hasLiveEstablishedMainDcSessionAt(safeElapsedRealtime(), false);
    }

    static boolean hasLiveEstablishedDirectMainDcSession() {
        return hasLiveEstablishedMainDcSessionAt(safeElapsedRealtime(), true);
    }

    static boolean hasLiveEstablishedMainDcSessionAt(long nowMs) {
        return hasLiveEstablishedMainDcSessionAt(nowMs, false);
    }

    static boolean hasLiveEstablishedMainDcSessionAt(long nowMs, boolean directOnly) {
        for (ActiveSession s : ACTIVE_SESSIONS) {
            if (s == null || !s.telegram || !s.mainDc || !s.hasReceivedUpstreamRx) continue;
            if (directOnly && s.viaL3Relay) continue;
            if (s.client != null && s.client.isClosed()) continue;
            if (isSessionEffectivelyStalled(s, nowMs)) continue;
            if (s.pendingReplySinceMs > 0L && (nowMs - s.pendingReplySinceMs) >= LIVE_MAIN_DC_MAX_PENDING_TX_MS) {
                continue;
            }
            if ((nowMs - s.lastRxAtMs) < LIVE_MAIN_DC_RX_FRESHNESS_MS) {
                return true;
            }
        }
        return false;
    }

    static int reapStaleSessionsAt(long nowMs, long maxPendingReplyMs, long maxIdleMs) {
        return reapStaleSessionsAt(nowMs, maxPendingReplyMs, maxIdleMs, null);
    }

    static int reapStaleSessionsAt(long nowMs, long maxPendingReplyMs, long maxIdleMs,
                                   boolean[] outReapedMainDc) {
        int reaped = 0;
        boolean reapedMain = false;
        for (ActiveSession s : ACTIVE_SESSIONS) {
            if (s == null) continue;
            boolean deadClient = s.client != null && s.client.isClosed();
            boolean kernelStalled = !deadClient && !s.writingUpstream && isSessionUpstreamTcpStalled(s);
            boolean tcpStalled = !deadClient && isSessionEffectivelyStalled(s, nowMs);
            boolean recentUploadBurst = !s.hasExplicitTxSizes || s.txBytesSinceReply >= 2048L;
            boolean activeUploadWindow = s.writingUpstream
                    || (recentUploadBurst && (nowMs - s.lastTxAtMs) < maxPendingReplyMs);
            boolean ignoreEstablishedAck = s.hasReceivedUpstreamRx
                    && s.hasExplicitTxSizes
                    && s.txBytesSinceReply < MIN_ESTABLISHED_REPLY_EXPECTING_TX_BYTES;
            // CG50 P0-1: Never kill healthy established sessions at 4s/8s/10s when !kernelStalled
            // (MTProto TL_msgs_ack is >=88B and expects no server reply); gate fast reaps on kernelStalled
            // or unestablished initial handshakes.
            long establishedFloorMs = (kernelStalled || tcpStalled)
                    ? MIN_ESTABLISHED_PENDING_REAP_MS
                    : MIN_ESTABLISHED_NON_STALLED_PENDING_REAP_MS;
            long effectivePendingThresholdMs = s.hasReceivedUpstreamRx
                    ? Math.max(maxPendingReplyMs, establishedFloorMs)
                    : maxPendingReplyMs;
            boolean pendingStall = !ignoreEstablishedAck
                    && maxPendingReplyMs > 0L
                    && s.pendingReplySinceMs > 0L
                    && (nowMs - s.pendingReplySinceMs) >= effectivePendingThresholdMs
                    && (!s.hasReceivedUpstreamRx || (nowMs - s.lastRxAtMs) >= effectivePendingThresholdMs)
                    && (!activeUploadWindow
                            || (nowMs - s.pendingReplySinceMs) >= Math.max(effectivePendingThresholdMs, MAX_ACTIVE_UPLOAD_UNREPLIED_MS));
            boolean idleExpired = maxIdleMs > 0L
                    && (nowMs - s.lastRxAtMs) >= maxIdleMs;
            if (deadClient || tcpStalled || pendingStall || idleExpired) {
                if (s.closeNow()) {
                    reaped++;
                    if (s.mainDc) reapedMain = true;
                }
            }
        }
        if (outReapedMainDc != null && outReapedMainDc.length > 0) {
            outReapedMainDc[0] = reapedMain;
        }
        if (reaped > 0) {
            safeLogI("REAPED_STALE_SESSIONS count=" + reaped + " mainDc=" + reapedMain
                    + " remaining=" + ACTIVE_SESSIONS.size()
                    + " maxPendingMs=" + maxPendingReplyMs + " maxIdleMs=" + maxIdleMs);
        }
        return reaped;
    }

    public static int closeAllActiveSessions() {
        if (isNetPulseV2()) return 0;
        networkEpoch.incrementAndGet();
        uiActiveNotifiedForRun.set(false);
        lastRxTimestampMs.set(0L);
        lastMainDcRxTimestampMs.set(0L);
        lastMainDcOrPushRxTimestampMs.set(0L);
        lastMainDcProactiveHealthCallbackAtMs.set(0L);
        mainDcProactiveCallbackStreak.set(0);
        int closed = ColgramTelegramWsBridge.drainPrewarmedPool();
        for (ActiveSession s : ACTIVE_SESSIONS) {
            if (s != null && s.closeNow()) {
                closed++;
            }
        }
        maybeStopSilentWriteWatchdogIfIdle();
        maybeStopIdleMainDcWatchdogIfEmpty();
        for (Socket dial : new java.util.ArrayList<>(ACTIVE_DIAL_SOCKETS)) {
            if (dial != null && ACTIVE_DIAL_SOCKETS.remove(dial)) {
                closeQuietly(dial);
                closed++;
            }
        }
        return closed;
    }

    static int activeSessionCountForTest() {
        return ACTIVE_SESSIONS.size();
    }

    static int systemWideSessionCountForTest() {
        return SYSTEM_WIDE_SESSIONS.size();
    }

    public static int reapStaleSystemWideSessions() {
        return reapStaleSystemWideSessionsAt(safeElapsedRealtime(), SYSTEM_WIDE_IDLE_REAP_MS);
    }

    static int reapStaleSystemWideSessionsAt(long nowMs, long maxIdleMs) {
        int reaped = 0;
        for (ActiveSession s : SYSTEM_WIDE_SESSIONS) {
            if (s == null) continue;
            boolean deadClient = s.client == null || s.client.isClosed();
            boolean tcpStalled = !deadClient && isSessionEffectivelyStalled(s, nowMs);
            boolean pendingStall = !deadClient && !s.writingUpstream
                    && s.pendingReplySinceMs > 0L
                    && (nowMs - s.pendingReplySinceMs) >= 45_000L
                    && (nowMs - s.lastTxAtMs) >= 45_000L;
            long lastActivity = Math.max(s.lastRxAtMs, s.lastTxAtMs);
            boolean idleExpired = maxIdleMs > 0L && (nowMs - lastActivity) >= maxIdleMs;
            if (deadClient || tcpStalled || pendingStall || idleExpired) {
                if (s.closeNow()) {
                    reaped++;
                }
            }
        }
        if (reaped > 0) {
            safeLogI("REAPED_STALE_SYSWIDE_SESSIONS count=" + reaped
                    + " remaining=" + SYSTEM_WIDE_SESSIONS.size() + " maxIdleMs=" + maxIdleMs);
        }
        return reaped;
    }

    public static boolean hasActiveDialOrHandshake() {
        return !ACTIVE_DIAL_SOCKETS.isEmpty()
                || !ACTIVE_SESSIONS.isEmpty()
                || HANDSHAKE_SLOTS.availablePermits() < MAX_HANDSHAKE_POOL_THREADS;
    }

    public static boolean isL3ProbeInFlightOrFresh() {
        if (l3ProbeInFlight.get()) return true;
        long checkedAt = l3WhitelistCheckedAt;
        if (checkedAt <= 0L) return false;
        long now = safeElapsedRealtime();
        long cacheWindow = strictL3WhitelistDetected ? L3_WHITELIST_DETECTED_CACHE_MS : L3_WHITELIST_CACHE_MS;
        return now >= checkedAt && (now - checkedAt) < cacheWindow;
    }

    public static int closeAllSystemWideSessions() {
        int closed = 0;
        for (ActiveSession s : SYSTEM_WIDE_SESSIONS) {
            if (s != null && s.closeNow()) {
                closed++;
            }
        }
        return closed;
    }

    public static void resetL3WhitelistCache() {
        l3WhitelistCheckedAt = 0L;
        strictL3WhitelistDetected = false;
        strictL3ZeroRelaysSinceMs = 0L;
        l3AwaitCooldownUntilMs = 0L;
        strictL3LastDirectProbeAtMs = 0L;
        activeL3RelayLabel = "";
        lastL3RelaySuccessAt = 0L;
        pinnedTelegramL3Relay = null;
        ColgramSessionHygiene.resetEgressForNetworkChange();
    }

    public static void resetForTest() {
        resetL3WhitelistCache();
        clearConnectionFailureBackoff();
        clearTransientCooldowns();
        invalidateOverlayVpnCache();
        setActiveSystemDpiVpn(null);
        setCellularNetwork(false);
        clearNonWssEndpointsForTest();
    }

    /**
     * Clears a latched strict-L3 whitelist state if an overlay VPN took over or if relays remained
     * empty past the stall recovery window, allowing Layer-1 desync/WSS to probe again.
     */
    public static boolean clearStaleL3WhitelistIfRecovered() {
        if (!strictL3WhitelistDetected) return false;
        if (isOverlayVpnActive()) {
            resetL3WhitelistCache();
            return true;
        }
        long now = safeElapsedRealtime();
        long zeroSince = strictL3ZeroRelaysSinceMs;
        boolean zeroStale = zeroSince > 0L && (now - zeroSince) >= 15_000L;
        boolean hasRelays = false;
        try {
            hasRelays = ColgramProxyManager.hasReachableRelays();
        } catch (Throwable ignored) {}
        if (zeroStale && !hasRelays) {
            resetL3WhitelistCache();
            return true;
        }
        return false;
    }

    static void clearPinnedTelegramL3Relay() {
        pinnedTelegramL3Relay = null;
    }

    static String pinnedTelegramL3RelayKeyForTest() {
        ColgramProxyChain.Relay r = pinnedTelegramL3Relay;
        return r == null ? "" : normalizeRelayKey(r.host, r.port);
    }
    private static final java.util.concurrent.atomic.AtomicInteger l3RawMtprotoSilentStreak =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static volatile long lastL3RawMtprotoSilentAtMs = 0L;
    private static volatile long lastStrictL3RepromoteProbeAtMs = 0L;
    private static final java.util.concurrent.atomic.AtomicBoolean strictL3RepromoteInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final java.util.concurrent.atomic.AtomicBoolean l3ProbeInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final java.util.Map<String, Long> l3RelayPenaltyUntil =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<String, Long> l3RelayFailWindowStartMs =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicBoolean l3PinDiscoveryInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final Object L3_PIN_MONITOR = new Object();
    private static final java.util.concurrent.atomic.AtomicBoolean l3MediaPinDiscoveryInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final Object L3_MEDIA_PIN_MONITOR = new Object();
    static final long L3_PIN_WAIT_CAP_MS = 600L;

    static long l3PinWaitCapMs(boolean isMainDc, boolean hasLocalMasqueRelay) {
        if (hasLocalMasqueRelay) return 0L;
        return L3_PIN_WAIT_CAP_MS;
    }
    private static final long IP_SNI_HINT_TTL_MS = 10 * 60_000L;
    private static final class SniHintEntry {
        final String sni;
        final long expiresAtMs;
        SniHintEntry(String sni, long expiresAtMs) {
            this.sni = sni;
            this.expiresAtMs = expiresAtMs;
        }
    }
    private static final java.util.Map<String, SniHintEntry> ipToSniHint =
            new java.util.concurrent.ConcurrentHashMap<>();

    static void recordIpToSniHint(String ip, String sni) {
        if (ip == null || sni == null || sni.isEmpty() || !ColgramDohResolver.isIpLiteral(ip)) return;
        long now = safeElapsedRealtime();
        if (ipToSniHint.size() >= MAX_TRACKED_MAP_ENTRIES) {
            ipToSniHint.entrySet().removeIf(e -> e.getValue() == null || now >= e.getValue().expiresAtMs);
            if (ipToSniHint.size() >= MAX_TRACKED_MAP_ENTRIES) ipToSniHint.clear();
        }
        ipToSniHint.put(ip.trim(), new SniHintEntry(sni.trim(), now + IP_SNI_HINT_TTL_MS));
    }

    static String lookupIpToSniHint(String ip) {
        if (ip == null || ip.isEmpty() || !ColgramDohResolver.isIpLiteral(ip)) return null;
        SniHintEntry entry = ipToSniHint.get(ip.trim());
        if (entry == null) return null;
        if (safeElapsedRealtime() >= entry.expiresAtMs) {
            ipToSniHint.remove(ip.trim(), entry);
            return null;
        }
        return entry.sni;
    }

    private static final java.util.Map<Socket, String> l3RelayLabelsBySocket =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private static final java.util.Map<Socket, ColgramProxyChain.Relay> l3DeferredSuccessRelayBySocket =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private static final java.util.Map<Socket, Boolean> l3PreconnectedPoolSockets =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    // CG39 RC2 + CG41 P0-2A + CG43: Track consecutive Main-DC (+2/+4) loopback WARP MASQUE H2 dial failures
    // to trigger carrier recycle ONLY when Main-DC has had no recent RX within 6s.
    static final int LOOPBACK_BRIDGE_FAIL_RECYCLE_THRESHOLD = 2;
    static final long LOOPBACK_BRIDGE_FAIL_WINDOW_MS = 10_000L;
    static final long LOOPBACK_BRIDGE_MAIN_DC_RX_GUARD_MS = 6_000L;
    private static final Object LOOPBACK_BRIDGE_FAIL_LOCK = new Object();
    private static long loopbackBridgeFailWindowStartMs = 0L;
    private static int loopbackBridgeFailCount = 0;

    static void resetLoopbackBridgeFailStreak() {
        synchronized (LOOPBACK_BRIDGE_FAIL_LOCK) {
            loopbackBridgeFailWindowStartMs = 0L;
            loopbackBridgeFailCount = 0;
        }
    }

    static boolean isMainDcRecycleTarget(String targetHost, boolean mediaTarget) {
        if (mediaTarget || targetHost == null || targetHost.isEmpty()) return false;
        int signedDc = ColgramTelegramDcAddresses.signedDcIdFor(targetHost);
        return signedDc == 2 || signedDc == 4;
    }

    static boolean recordLoopbackBridgeDialFailureAt(long nowMs) {
        return recordLoopbackBridgeDialFailureAt(nowMs, true);
    }

    static boolean recordLoopbackBridgeDialFailureAt(long nowMs, boolean mainDcTarget) {
        if (!mainDcTarget) {
            return false;
        }
        if (hasRecentMainDcRxWithinAt(nowMs, LOOPBACK_BRIDGE_MAIN_DC_RX_GUARD_MS)) {
            return false;
        }
        boolean recycle = false;
        synchronized (LOOPBACK_BRIDGE_FAIL_LOCK) {
            if (loopbackBridgeFailWindowStartMs == 0L || nowMs < loopbackBridgeFailWindowStartMs
                    || (nowMs - loopbackBridgeFailWindowStartMs) > LOOPBACK_BRIDGE_FAIL_WINDOW_MS) {
                loopbackBridgeFailWindowStartMs = nowMs;
                loopbackBridgeFailCount = 1;
            } else {
                loopbackBridgeFailCount++;
            }
            if (loopbackBridgeFailCount >= LOOPBACK_BRIDGE_FAIL_RECYCLE_THRESHOLD) {
                loopbackBridgeFailWindowStartMs = 0L;
                loopbackBridgeFailCount = 0;
                recycle = true;
            }
        }
        if (recycle) {
            if (ColgramWarpMasqueTunnel.shouldRecycleUnhealthyLocalBridge(
                    ColgramWarpMasqueTunnel.isLocalSocksBridgeActive(),
                    ColgramWarpMasqueTunnel.isLocalSocksBridgeHealthy(),
                    ColgramWarpMasqueTunnel.isLocalSocksBridgeOpenAndUnwedged())) {
                ColgramWarpMasqueTunnel.recycleLocalBridgeCarrierRateLimited("dpi-fail-streak");
            }
        }
        return recycle;
    }

    public static void setAppContext(android.content.Context context) {
        if (context != null) {
            android.content.Context app = context.getApplicationContext();
            appContext = app != null ? app : context;
            if (isNetPulseV2() && !hasActiveCallOrSystemDpiListener()) {
                return;
            }
            try {
                ColgramTelegramDcAddresses.init(appContext);
            } catch (Throwable ignored) {}
            loadPersistedHintsIfNeeded(appContext);
        }
    }

    private static synchronized void loadPersistedHintsIfNeeded(android.content.Context ctx) {
        if (ctx == null || hintsLoaded) return;
        hintsLoaded = true;
        try {
            android.content.SharedPreferences prefs = ctx.getSharedPreferences(
                    HINT_PREFS_NAME, android.content.Context.MODE_PRIVATE);
            if (prefs == null) return;
            int cellStrat = ColgramConfig.safeGetInt(prefs, "cell_strat", -1);
            int wifiStrat = ColgramConfig.safeGetInt(prefs, "wifi_strat", -1);
            if (cellStrat >= 0 && cellStrat < STRATEGY_COUNT) {
                cellularPreferredStrategy = cellStrat;
                if (cellularNetwork) currentStrategy = cellStrat;
            }
            if (wifiStrat >= 0 && wifiStrat < STRATEGY_COUNT) {
                wifiPreferredStrategy = wifiStrat;
                if (!cellularNetwork) currentStrategy = wifiStrat;
            }
            int cFrag = ColgramConfig.safeGetInt(prefs, "cell_ws_frag", -1);
            int cSni = ColgramConfig.safeGetInt(prefs, "cell_ws_sni", 0);
            int wFrag = ColgramConfig.safeGetInt(prefs, "wifi_ws_frag", -1);
            int wSni = ColgramConfig.safeGetInt(prefs, "wifi_ws_sni", 0);
            cellularWssPreferredHint = ColgramConfig.safeGetBoolean(prefs, "cell_ws_pref", false);
            wifiWssPreferredHint = ColgramConfig.safeGetBoolean(prefs, "wifi_ws_pref", false);
            cellularStrictL3HintAtWallMs = Math.max(0L, ColgramConfig.safeGetLong(prefs, "cell_l3_hint_at", 0L));
            if (cFrag >= 0) {
                cellularWssFragHint = cFrag;
                cellularWssSniHint = cSni;
                ColgramTelegramWsBridge.restoreBypassHint(true, cFrag, cSni);
            }
            if (wFrag >= 0) {
                wifiWssFragHint = wFrag;
                wifiWssSniHint = wSni;
                ColgramTelegramWsBridge.restoreBypassHint(false, wFrag, wSni);
            }
        } catch (Throwable ignored) {}
    }

    static void persistDesyncStrategyHint(boolean cellular, int strategy) {
        if (strategy < 0 || strategy >= STRATEGY_COUNT) return;
        synchronized (ColgramDpiBypass.class) {
            if (cellular) {
                cellularPreferredStrategy = strategy;
            } else {
                wifiPreferredStrategy = strategy;
            }
        }
        android.content.Context ctx = resolveAppContext();
        if (ctx != null) {
            try {
                android.content.SharedPreferences prefs = ctx.getSharedPreferences(
                        HINT_PREFS_NAME, android.content.Context.MODE_PRIVATE);
                if (prefs != null) {
                    prefs.edit().putInt(cellular ? "cell_strat" : "wifi_strat", strategy).apply();
                }
            } catch (Throwable ignored) {}
        }
    }

    static void persistWssHint(boolean cellular, int fragMode, int sniCursor) {
        if (cellular) {
            cellularWssFragHint = fragMode;
            cellularWssSniHint = sniCursor;
        } else {
            wifiWssFragHint = fragMode;
            wifiWssSniHint = sniCursor;
        }
        android.content.Context ctx = resolveAppContext();
        if (ctx != null) {
            try {
                android.content.SharedPreferences prefs = ctx.getSharedPreferences(
                        HINT_PREFS_NAME, android.content.Context.MODE_PRIVATE);
                if (prefs != null) {
                    prefs.edit()
                            .putInt(cellular ? "cell_ws_frag" : "wifi_ws_frag", fragMode)
                            .putInt(cellular ? "cell_ws_sni" : "wifi_ws_sni", sniCursor)
                            .apply();
                }
            } catch (Throwable ignored) {}
        }
    }

    static void persistWssTransportPreferred(boolean cellular, boolean preferred) {
        boolean prev = cellular ? cellularWssPreferredHint : wifiWssPreferredHint;
        if (cellular) {
            cellularWssPreferredHint = preferred;
        } else {
            wifiWssPreferredHint = preferred;
        }
        if (prev == preferred) return;
        android.content.Context ctx = resolveAppContext();
        if (ctx != null) {
            try {
                android.content.SharedPreferences prefs = ctx.getSharedPreferences(
                        HINT_PREFS_NAME, android.content.Context.MODE_PRIVATE);
                if (prefs != null) {
                    prefs.edit().putBoolean(cellular ? "cell_ws_pref" : "wifi_ws_pref", preferred).apply();
                }
            } catch (Throwable ignored) {}
        }
    }

    static boolean hasRecentPersistedStrictL3Hint() {
        if (!hintsLoaded) {
            loadPersistedHintsIfNeeded(resolveAppContext());
        }
        return hasRecentPersistedStrictL3HintAt(System.currentTimeMillis());
    }

    static boolean hasRecentPersistedStrictL3HintAt(long nowWallMs) {
        long at = cellularStrictL3HintAtWallMs;
        return at > 0L && nowWallMs >= at && (nowWallMs - at) <= L3_PERSISTED_HINT_TTL_MS;
    }

    static void setCellularStrictL3HintAtForTest(long wallMs) {
        cellularStrictL3HintAtWallMs = Math.max(0L, wallMs);
        hintsLoaded = true;
    }

    private static void persistCellularStrictL3Hint(boolean active) {
        long next = active ? System.currentTimeMillis() : 0L;
        long prev = cellularStrictL3HintAtWallMs;
        if (active && prev > 0L && next >= prev && (next - prev) < 60_000L) {
            return;
        }
        if (!active && prev == 0L) {
            return;
        }
        cellularStrictL3HintAtWallMs = next;
        android.content.Context ctx = resolveAppContext();
        if (ctx != null) {
            try {
                android.content.SharedPreferences prefs = ctx.getSharedPreferences(
                        HINT_PREFS_NAME, android.content.Context.MODE_PRIVATE);
                if (prefs != null) {
                    if (active) {
                        prefs.edit().putLong("cell_l3_hint_at", next).apply();
                    } else {
                        prefs.edit().remove("cell_l3_hint_at").apply();
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    private static synchronized void clearPersistedHints() {
        cellularWssFragHint = -1;
        cellularWssSniHint = 0;
        wifiWssFragHint = -1;
        wifiWssSniHint = 0;
        cellularWssPreferredHint = false;
        wifiWssPreferredHint = false;
        cellularStrictL3HintAtWallMs = 0L;
        hintsLoaded = false;
        android.content.Context ctx = resolveAppContext();
        if (ctx != null) {
            try {
                android.content.SharedPreferences prefs = ctx.getSharedPreferences(
                        HINT_PREFS_NAME, android.content.Context.MODE_PRIVATE);
                if (prefs != null) prefs.edit().clear().apply();
            } catch (Throwable ignored) {}
        }
    }

    static void resetPersistedHintsForTest() {
        clearPersistedHints();
    }

    static int preferredStrategyForTest(boolean cellular) {
        return cellular ? cellularPreferredStrategy : wifiPreferredStrategy;
    }

    static int wssFragHintForTest(boolean cellular) {
        return cellular ? cellularWssFragHint : wifiWssFragHint;
    }

    static android.content.Context resolveAppContext() {
        android.content.Context ctx = appContext;
        if (ctx != null) return ctx;
        try {
            ctx = ColgramProxyManager.getAppContext();
            if (ctx != null) {
                appContext = ctx;
                return ctx;
            }
        } catch (Throwable ignored) {}
        try {
            ctx = ColgramPythonEngine.appContext();
            if (ctx != null) {
                appContext = ctx;
                return ctx;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** True when the last L3 diagnostic proved RU-whitelist TCP SYN works while ALL Telegram WSS edges are dropped. */
    public static boolean isStrictL3WhitelistDetected() {
        if (isNetPulseV2() && !hasActiveCallOrSystemDpiListener()) return false;
        return strictL3WhitelistDetected;
    }

    private static boolean isMaxAnonymityEnabledSafe() {
        try {
            return ColgramConfig.isMaxAnonymityEnabled();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** True when automatic single-pinned internal encrypted L3 relay rescue is permitted. */
    public static boolean isInternalL3RelayRescueAllowed() {
        if (!isMaxAnonymityEnabledSafe()) {
            return true;
        }
        try {
            return ColgramConfig.isAutoProxyEnabled();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** True when strict L3 blocking is confirmed, no relay is active, and bridge search is exhausted or disallowed. */
    public static boolean isL3SearchExhausted() {
        if (isNetPulseV2()) return false;
        return isL3SearchExhaustedAt(safeElapsedRealtime());
    }

    static boolean isL3SearchExhaustedAt(long nowMs) {
        if (!strictL3WhitelistDetected || isL3RelayCascadeActive()) {
            return false;
        }
        if (!isInternalL3RelayRescueAllowed()) {
            return true;
        }
        long since = strictL3ZeroRelaysSinceMs;
        return since > 0L && (nowMs - since) >= L3_SEARCH_EXHAUSTED_MS;
    }

    static void setStrictL3ZeroRelaysSinceForTest(long sinceMs) {
        strictL3ZeroRelaysSinceMs = sinceMs;
    }

    /** True when automatic Layer-2 L3-relay cascade is actively carrying traffic on an L3-blocked network. */
    public static boolean isL3RelayCascadeActive() {
        if (isNetPulseV2()) {
            return org.colgram.core.net.MasqueH2Engine.isConnected();
        }
        long last = lastL3RelaySuccessAt;
        return strictL3WhitelistDetected && last > 0L
                && (safeElapsedRealtime() - last) <= L3_RELAY_ACTIVE_WINDOW_MS;
    }

    public static String getActiveL3RelayLabel() {
        return activeL3RelayLabel;
    }

    /**
     * Non-destructive direct WSS edge check for watchdog/recovery paths. Verifies an actual
     * TLS + HTTP 101 WebSocket upgrade response from a Telegram edge before calling
     * {@link #onDirectLayer1Success()}; never clears {@code strictL3WhitelistDetected} on SYN alone.
     */
    public static boolean probeDirectWssEdgeSync() {
        if (isNetPulseV2()) return false;
        android.net.VpnService sysVpn = activeSystemDpiVpn;
        ColgramDohResolver.SocketProtector prot = sysVpn != null ? sysVpn::protect : null;
        ColgramNativeDesync.FdProtector fdProt = sysVpn != null ? sysVpn::protect : null;
        ColgramTelegramWsBridge.WsSession sess = null;
        try {
            sess = ColgramTelegramWsBridge.dialFreshForDc(2, prot, fdProt);
            if (sess != null) {
                onDirectLayer1Success();
                l3WhitelistCheckedAt = safeElapsedRealtime();
                return true;
            }
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(sess);
        }
        return false;
    }

    static boolean probeDirectWssEdgeSync(java.util.List<String> edgeIps, int port, int timeoutMs) {
        if (edgeIps == null || edgeIps.isEmpty()) {
            return false;
        }
        boolean ok = probeAnyTcpSyn(edgeIps, port, Math.max(100, timeoutMs));
        if (ok) {
            onDirectLayer1Success();
            l3WhitelistCheckedAt = safeElapsedRealtime();
            return true;
        }
        return false;
    }

    /** Called whenever any direct Layer-1 Telegram TCP/WSS path succeeds; snaps back to 100% pure local bypass. */
    static void onDirectLayer1Success() {
        strictL3WhitelistDetected = false;
        strictL3ZeroRelaysSinceMs = 0L;
        activeL3RelayLabel = "";
        lastL3RelaySuccessAt = 0L;
        pinnedTelegramL3Relay = null;
        lastDirectLayer1SuccessEpoch = currentNetworkEpoch();
        l3RawMtprotoSilentStreak.set(0);
        lastL3RawMtprotoSilentAtMs = 0L;
        lastStrictL3RepromoteProbeAtMs = 0L;
        l3RelayPenaltyUntil.clear();
        persistCellularStrictL3Hint(false);
        ColgramSessionHygiene.recordEgressMode(
                ColgramSessionHygiene.EgressMode.LOCAL_DIRECT_OR_WSS, "direct-layer1");
        notifyUiBypassStatusChangedDebounced();
    }

    static void setStrictL3WhitelistForTest(boolean detected) {
        strictL3WhitelistDetected = detected;
        long now = detected ? safeElapsedRealtime() : 0L;
        l3WhitelistCheckedAt = now;
        strictL3ZeroRelaysSinceMs = now;
        strictL3LastDirectProbeAtMs = now;
        l3AwaitCooldownUntilMs = 0L;
        l3RelayPenaltyUntil.clear();
        if (detected) {
            lastDirectLayer1SuccessEpoch = -1L;
        } else {
            activeL3RelayLabel = "";
            lastL3RelaySuccessAt = 0L;
        }
    }

    private static String normalizeRelayKey(String host, int port) {
        if (host == null || port <= 0) return "";
        return host.trim().toLowerCase(java.util.Locale.US) + ":" + port;
    }

    static boolean isL3RelayPenalized(String host, int port) {
        String key = normalizeRelayKey(host, port);
        if (key.isEmpty()) return false;
        Long until = l3RelayPenaltyUntil.get(key);
        if (until == null) return false;
        if (safeElapsedRealtime() >= until) {
            l3RelayPenaltyUntil.remove(key, until);
            return false;
        }
        return true;
    }

    private static void penalizeL3Relay(String relayLabel) {
        penalizeL3Relay(relayLabel, false);
    }

    private static void penalizeL3Relay(String relayLabel, boolean mainDcTarget) {
        if (relayLabel == null || relayLabel.isEmpty()) return;
        int colon = relayLabel.lastIndexOf(':');
        if (colon <= 0 || colon + 1 >= relayLabel.length()) return;
        String host = relayLabel.substring(0, colon);
        int port;
        try {
            port = Integer.parseInt(relayLabel.substring(colon + 1));
        } catch (NumberFormatException ignored) {
            return;
        }
        markRelayFailed(host, port, mainDcTarget);
    }

    static void markRelayFailed(String host, int port) {
        markRelayFailed(host, port, true);
    }

    static void markRelayFailed(String host, int port, boolean mainDcTarget) {
        if (isLoopbackHost(host) && port > 0 && ColgramWarpMasqueTunnel.activeLocalSocksPort() == port) {
            // CG39 RC2 + CG41 P0-2A: Never blacklist loopback permanently, and ONLY recycle a
            // wedged MASQUE H2 carrier on Main-DC (+2/+4) failures when Main-DC has no recent RX.
            recordLoopbackBridgeDialFailureAt(safeElapsedRealtime(), mainDcTarget);
            return;
        }
        String key = normalizeRelayKey(host, port);
        if (key.isEmpty()) return;
        long now = safeElapsedRealtime();
        int consecFails = ColgramProxyChain.recordRelayFailure(host, port);
        boolean proven = ColgramProxyChain.relaySuccessfulSessions(host, port) >= 1
                || ColgramProxyChain.relayActiveStreams(host, port) > 0;
        int activeStreams = ColgramProxyChain.relayActiveStreams(host, port);
        if (proven) {
            l3RelayFailWindowStartMs.putIfAbsent(key, now);
            long firstFailAt = l3RelayFailWindowStartMs.getOrDefault(key, now);
            boolean thresholdMet = consecFails >= 3
                    && (activeStreams == 0 || (now - firstFailAt) >= 6_000L);
            if (!thresholdMet) {
                return;
            }
        }
        l3RelayFailWindowStartMs.remove(key);
        if (l3RelayPenaltyUntil.size() >= MAX_TRACKED_MAP_ENTRIES) {
            l3RelayPenaltyUntil.entrySet().removeIf(e -> now >= e.getValue());
            if (l3RelayPenaltyUntil.size() >= MAX_TRACKED_MAP_ENTRIES) l3RelayPenaltyUntil.clear();
        }
        l3RelayPenaltyUntil.put(key, now + L3_RELAY_PENALTY_MS);
        ColgramProxyChain.Relay pinned = pinnedTelegramL3Relay;
        if (pinned != null && key.equalsIgnoreCase(normalizeRelayKey(pinned.host, pinned.port))) {
            pinnedTelegramL3Relay = null;
        }
        if (key.equalsIgnoreCase(activeL3RelayLabel)) {
            lastL3RelaySuccessAt = 0L;
            activeL3RelayLabel = "";
        }
        try {
            ColgramProxyManager.markRelayDead(host, port);
        } catch (Throwable ignored) {}
    }

    static boolean evaluateStrictL3Whitelist(boolean ruWhitelistReachable, boolean anyTelegramEdgeReachable) {
        return ruWhitelistReachable && !anyTelegramEdgeReachable;
    }

    private static boolean hasGlobalIpv6Safe() {
        boolean v6 = false;
        try {
            v6 = ColgramDohResolver.hasGlobalRoutableIpv6();
        } catch (Throwable ignored) {}
        if (v6) return true;
        try {
            return ColgramConfig.isIpv6BypassEnabled();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Collects verified Telegram WSS edge IPs across DC 2/1/5 for L3 SYN reachability probing.
     * When {@code includeIpv6} is true, includes verified IPv6 WSS edges alongside IPv4 so
     * IPv6-routed mobile carriers stay on Layer 1 without firing a false L3-block.
     */
    static java.util.List<String> buildL3ProbeEdgeIps(boolean includeIpv6) {
        java.util.LinkedHashSet<String> tgEdgeIps = new java.util.LinkedHashSet<>();
        boolean hasV6 = false;
        for (int dc : new int[]{2, 1, 5}) {
            try {
                String[] ips = ColgramTelegramWsBridge.getVerifiedWssEdgeIpsForDc(dc);
                if (ips != null) {
                    boolean pickedV4 = false;
                    boolean pickedV6 = false;
                    for (String ip : ips) {
                        if (ip == null || ip.isEmpty()) continue;
                        boolean isV6 = ip.indexOf(':') >= 0;
                        if (!isV6 && !pickedV4) {
                            tgEdgeIps.add(ip);
                            pickedV4 = true;
                        } else if (isV6 && includeIpv6 && !pickedV6) {
                            tgEdgeIps.add(ip);
                            pickedV6 = true;
                            hasV6 = true;
                        }
                        if (pickedV4 && (!includeIpv6 || pickedV6)) break;
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (tgEdgeIps.isEmpty()) {
            tgEdgeIps.add("149.154.167.220");
            tgEdgeIps.add("149.154.174.100");
            tgEdgeIps.add("149.154.170.100");
        }
        if (includeIpv6 && !hasV6) {
            tgEdgeIps.add("2001:67c:4e8:f004::9");
        }
        return new java.util.ArrayList<>(tgEdgeIps);
    }

    static java.util.List<String> buildL3ProbeDcIps(boolean includeIpv6) {
        java.util.LinkedHashSet<String> dcIps = new java.util.LinkedHashSet<>();
        String[] dcSeeds = {"149.154.167.51", "149.154.175.50", "149.154.175.100", "149.154.167.91", "149.154.171.5"};
        for (String seed : dcSeeds) {
            String[] aliases = ColgramTelegramDcAddresses.candidatesFor(seed);
            int v4 = 0;
            int v6 = 0;
            for (String ip : aliases) {
                if (ip == null || ip.isEmpty()) continue;
                boolean isV6 = ip.indexOf(':') >= 0;
                if (isV6) {
                    if (includeIpv6 && v6 < 1) {
                        dcIps.add(ip);
                        v6++;
                    }
                } else if (v4 < 2) {
                    dcIps.add(ip);
                    v4++;
                }
            }
        }
        return new java.util.ArrayList<>(dcIps);
    }

    static java.util.List<String> selectBoundedL3ProbeIps(java.util.List<String> full,
                                                          boolean includeIpv6, int maxCount) {
        if (full == null || full.isEmpty() || maxCount <= 0) {
            return java.util.Collections.emptyList();
        }
        java.util.List<String> v4 = new java.util.ArrayList<>(maxCount);
        java.util.List<String> v6 = new java.util.ArrayList<>(maxCount);
        for (String ip : full) {
            if (ip == null || ip.isEmpty()) continue;
            if (ip.indexOf(':') >= 0) {
                if (includeIpv6 && v6.size() < maxCount) v6.add(ip);
            } else if (v4.size() < maxCount) {
                v4.add(ip);
            }
        }
        java.util.List<String> picked = new java.util.ArrayList<>(maxCount);
        if (includeIpv6 && maxCount >= 2 && !v4.isEmpty() && !v6.isEmpty()) {
            picked.add(v4.get(0));
            picked.add(v6.get(0));
            return picked;
        }
        for (String ip : v4) {
            if (picked.size() >= maxCount) break;
            picked.add(ip);
        }
        for (String ip : v6) {
            if (picked.size() >= maxCount) break;
            picked.add(ip);
        }
        return picked;
    }

    static boolean isDirectAlreadyWorkingOnEpoch(long entryEpoch) {
        return lastDirectLayer1SuccessEpoch == entryEpoch
                || ColgramTelegramWsBridge.hasWorkedOnCurrentNetwork();
    }

    /**
     * Lightweight L3-whitelist diagnostic on dedicated bounded {@code l3ProbePool}:
     * compares TCP SYN reachability of 2 literal RU endpoints against 2 verified Telegram WSS edge
     * IPs and 2 Telegram DC IPs (port 443 first, checking 5222/80 only if 443 fails), capping
     * concurrent sockets at <= 6 with zero cold DoH lookups and immediate losing-socket cancellation.
     */
    public static boolean probeStrictL3WhitelistStatus() {
        if (isNetPulseV2() && !hasActiveCallOrSystemDpiListener()) return false;
        if (isOverlayVpnActive()) {
            resetL3WhitelistCache();
            return false;
        }
        final long entryEpoch = currentNetworkEpoch();
        if (isDirectAlreadyWorkingOnEpoch(entryEpoch)) {
            strictL3WhitelistDetected = false;
            strictL3ZeroRelaysSinceMs = 0L;
            l3WhitelistCheckedAt = safeElapsedRealtime();
            return false;
        }
        long now = safeElapsedRealtime();
        long cacheWindow = strictL3WhitelistDetected ? L3_WHITELIST_DETECTED_CACHE_MS : L3_WHITELIST_CACHE_MS;
        if (l3WhitelistCheckedAt > 0L && now - l3WhitelistCheckedAt < cacheWindow) {
            return strictL3WhitelistDetected;
        }
        boolean includeIpv6 = hasGlobalIpv6Safe();
        final int synTimeoutMs = cellularNetwork ? Math.min(L3_CELLULAR_SYN_PROBE_TIMEOUT_MS, 1600) : 1200;
        final java.util.List<String> tgEdgeIps = selectBoundedL3ProbeIps(buildL3ProbeEdgeIps(includeIpv6), includeIpv6, 2);
        final java.util.List<String> tgDcIps = selectBoundedL3ProbeIps(buildL3ProbeDcIps(includeIpv6), includeIpv6, 2);
        final boolean includeRuFallbackIps = !isMaxAnonymityEnabledSafe();
        // Use ONLY literal RU IPs (87.240.132.72, 77.88.55.242) — zero cold DoH lookups inside SYN probe.
        final java.util.List<String> ruTargets = new java.util.ArrayList<>(RU_WHITELIST_FALLBACK_IPS.length);
        if (includeRuFallbackIps) {
            for (String ip : RU_WHITELIST_FALLBACK_IPS) ruTargets.add(ip);
        }

        final java.util.concurrent.atomic.AtomicBoolean ruResult = new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.CountDownLatch ruDone = new java.util.concurrent.CountDownLatch(1);
        final boolean ruStarted = !ruTargets.isEmpty() && executeL3Probe(() -> {
            try {
                ruResult.set(probeAnyTcpSyn(ruTargets, 443, synTimeoutMs));
            } finally {
                ruDone.countDown();
            }
        });
        if (ruTargets.isEmpty()) {
            ruDone.countDown();
        }

        final java.util.concurrent.atomic.AtomicBoolean tgDc443Ok = new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.CountDownLatch dc443Done = new java.util.concurrent.CountDownLatch(1);
        final boolean dc443Started = executeL3Probe(() -> {
            try {
                if (!isDirectAlreadyWorkingOnEpoch(entryEpoch) && probeAnyTcpSyn(tgDcIps, 443, synTimeoutMs)) {
                    tgDc443Ok.set(true);
                }
            } finally {
                dc443Done.countDown();
            }
        });

        boolean anyTgSyn = probeAnyTcpSyn(tgEdgeIps, 443, synTimeoutMs);
        if (!anyTgSyn && dc443Started) {
            try {
                dc443Done.await(synTimeoutMs + 200L, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            anyTgSyn = tgDc443Ok.get();
        } else if (!anyTgSyn && !dc443Started) {
            anyTgSyn = probeAnyTcpSyn(tgDcIps, 443, synTimeoutMs);
        }

        // Only probe secondary Telegram DC ports (5222/80) if port 443 failed on both edges & DCs.
        if (!anyTgSyn && !isDirectAlreadyWorkingOnEpoch(entryEpoch) && currentNetworkEpoch() == entryEpoch) {
            int secondaryTimeoutMs = Math.min(900, synTimeoutMs);
            final java.util.concurrent.atomic.AtomicBoolean secOk = new java.util.concurrent.atomic.AtomicBoolean(false);
            final java.util.concurrent.CountDownLatch secDone = new java.util.concurrent.CountDownLatch(2);
            for (final int dcPort : new int[]{5222, 80}) {
                if (!executeL3Probe(() -> {
                    try {
                        if (!secOk.get() && !isDirectAlreadyWorkingOnEpoch(entryEpoch)
                                && probeAnyTcpSyn(tgDcIps, dcPort, secondaryTimeoutMs)) {
                            secOk.set(true);
                        }
                    } finally {
                        secDone.countDown();
                    }
                })) {
                    secDone.countDown();
                }
            }
            try {
                secDone.await(secondaryTimeoutMs + 200L, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            anyTgSyn = secOk.get();
        }

        if (anyTgSyn || isDirectAlreadyWorkingOnEpoch(entryEpoch)) {
            if (currentNetworkEpoch() == entryEpoch && !isOverlayVpnActive()) {
                strictL3WhitelistDetected = false;
                strictL3ZeroRelaysSinceMs = 0L;
                l3WhitelistCheckedAt = safeElapsedRealtime();
                if (ColgramSessionHygiene.getActiveEgressMode() == ColgramSessionHygiene.EgressMode.PINNED_L3_RELAY) {
                    ColgramSessionHygiene.recordEgressMode(
                            ColgramSessionHygiene.EgressMode.LOCAL_DIRECT_OR_WSS, "tg-syn-recovered");
                }
            }
            return false;
        }

        boolean ruSyn;
        if (ruStarted) {
            try {
                ruDone.await(synTimeoutMs + 200L, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            ruSyn = ruResult.get();
        } else {
            ruSyn = !ruTargets.isEmpty() && probeAnyTcpSyn(ruTargets, 443, synTimeoutMs);
        }

        if (isOverlayVpnActive()) {
            resetL3WhitelistCache();
            return false;
        }
        if (currentNetworkEpoch() != entryEpoch) {
            return strictL3WhitelistDetected;
        }
        // Guard against 4G/4.5G cold RRC wake-up false positives: if direct Layer-1 or WSS
        // already succeeded on this exact network epoch, never flip into L3 fallback mode.
        if (isDirectAlreadyWorkingOnEpoch(entryEpoch)) {
            strictL3WhitelistDetected = false;
            strictL3ZeroRelaysSinceMs = 0L;
            l3WhitelistCheckedAt = safeElapsedRealtime();
            return false;
        }

        boolean detected = evaluateStrictL3Whitelist(ruSyn, false);
        strictL3WhitelistDetected = detected;
        l3WhitelistCheckedAt = safeElapsedRealtime();
        if (detected) {
            if (strictL3ZeroRelaysSinceMs == 0L) {
                strictL3ZeroRelaysSinceMs = l3WhitelistCheckedAt;
            }
            strictL3LastDirectProbeAtMs = l3WhitelistCheckedAt;
            safeLogW("STRICT_L3_WHITELIST_DETECTED: RU literal SYN ok, Telegram WSS+DC edges (443/5222/80) dropped at L3");
            if (isInternalL3RelayRescueAllowed()) {
                try {
                    if (ColgramProxyManager.getReachableRelays().isEmpty()) {
                        ColgramProxyManager.triggerImmediateL3RelayRefresh();
                    } else {
                        strictL3ZeroRelaysSinceMs = 0L;
                    }
                } catch (Throwable ignored) {}
            }
        } else {
            strictL3ZeroRelaysSinceMs = 0L;
        }
        return detected;
    }

    static void triggerL3WhitelistProbeAsync() {
        if (isNetPulseV2() && !hasActiveCallOrSystemDpiListener()) return;
        if (isOverlayVpnActive()) return;
        if (ColgramProxyManager.isNetworkOffline()) return;
        android.content.Context ctx = appContext;
        if (ctx != null && ColgramPowerGuard.isDeviceIdle(ctx)) return;
        if (isDirectAlreadyWorkingOnEpoch(currentNetworkEpoch())) return;
        long now = safeElapsedRealtime();
        long cacheWindow = strictL3WhitelistDetected ? L3_WHITELIST_DETECTED_CACHE_MS : L3_WHITELIST_CACHE_MS;
        if (l3WhitelistCheckedAt > 0L && now - l3WhitelistCheckedAt < cacheWindow) return;
        if (!l3ProbeInFlight.compareAndSet(false, true)) return;
        if (!executeL3Probe(() -> {
            try {
                probeStrictL3WhitelistStatus();
            } catch (Throwable ignored) {
            } finally {
                l3ProbeInFlight.set(false);
            }
        })) {
            l3ProbeInFlight.set(false);
        }
    }

    private static boolean probeAnyTcpSyn(final java.util.List<String> hosts, final int port, final int timeoutMs) {
        if (hosts == null || hosts.isEmpty()) return false;
        final java.util.concurrent.atomic.AtomicBoolean anyOk = new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicInteger remaining = new java.util.concurrent.atomic.AtomicInteger(hosts.size());
        final java.util.List<Socket> inFlight =
                java.util.Collections.synchronizedList(new java.util.ArrayList<>(hosts.size()));
        final android.net.VpnService sysVpn = activeSystemDpiVpn;
        for (final String host : hosts) {
            if (!executeL3Probe(() -> {
                Socket sock = null;
                try {
                    if (done.get() || anyOk.get()) return;
                    InetAddress addr = null;
                    if (ColgramDohResolver.isIpLiteral(host)) {
                        addr = InetAddress.getByName(host);
                    } else if (sysVpn != null) {
                        InetAddress[] resolved = ColgramDohResolver.resolveProtectedAll(
                                host, sysVpn::protect, sysVpn::protect, hasGlobalIpv6Safe());
                        if (resolved != null && resolved.length > 0) addr = resolved[0];
                    } else {
                        InetAddress[] resolved = ColgramDohResolver.resolveOrSystem(host);
                        if (resolved != null && resolved.length > 0) addr = resolved[0];
                        boolean strictEncryptedOnly = ColgramConfig.isDohEnabled()
                                && (ColgramConfig.isStrictProxySecurityEnabled() || ColgramConfig.isMaxAnonymityEnabled());
                        if (addr == null && !strictEncryptedOnly) addr = InetAddress.getByName(host);
                    }
                    if (addr == null || done.get() || anyOk.get()) return;
                    sock = new Socket(java.net.Proxy.NO_PROXY);
                    inFlight.add(sock);
                    if (done.get() || anyOk.get()) return;
                    if (sysVpn != null && !sysVpn.protect(sock)) return;
                    connectTracked(sock, new InetSocketAddress(addr, port), timeoutMs);
                    if (anyOk.compareAndSet(false, true)) {
                        done.set(true);
                        latch.countDown();
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (sock != null) {
                        inFlight.remove(sock);
                        closeQuietly(sock);
                    }
                    if (remaining.decrementAndGet() == 0) {
                        done.set(true);
                        latch.countDown();
                    }
                }
            })) {
                if (remaining.decrementAndGet() == 0) {
                    done.set(true);
                    latch.countDown();
                }
            }
        }
        try {
            latch.await(timeoutMs + 200L, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        done.set(true);
        synchronized (inFlight) {
            for (Socket s : inFlight) {
                closeQuietly(s);
            }
            inFlight.clear();
        }
        return anyOk.get();
    }

    static long safeElapsedRealtime() {
        try {
            return SystemClock.elapsedRealtime();
        } catch (Throwable ignored) {
            return System.currentTimeMillis();
        }
    }

    private static int dcBucketFor(String host) {
        return dcBucketForSignedDc(ColgramTelegramDcAddresses.signedDcIdFor(host));
    }

    static int dcBucketForSignedDc(int signedDc) {
        int norm = ColgramTelegramWsBridge.Obfuscated2FrameSplitter.normalizeDcId(signedDc);
        if (norm < 1 || norm > 5) return 0;
        return ColgramTelegramWsBridge.Obfuscated2FrameSplitter.isMediaDcId(signedDc) ? (norm + 5) : norm;
    }

    private static int genericBucketForSignedDc(int signedDc) {
        int norm = ColgramTelegramWsBridge.Obfuscated2FrameSplitter.normalizeDcId(signedDc);
        return (norm >= 1 && norm <= 5) ? norm : 0;
    }

    private static void resetDcTrackers() {
        for (int i = 0; i < MAX_DC_BUCKETS; i++) {
            dcRawReplied.set(i, 0);
            dcRawFailed.set(i, 0);
            dcWsPreferred.set(i, 0);
        }
    }

    private static volatile long listenerGeneration;
    private static volatile boolean stoppedExplicitly;

    static boolean wasExplicitlyStopped() {
        return stoppedExplicitly;
    }

    public static synchronized void start() {
        if (isNetPulseV2()) {
            stoppedExplicitly = false;
            org.colgram.core.net.MasqueH2Engine.setCustomEdgeEndpoint(ColgramConfig.getCustomMasqueEdge());
            org.colgram.core.net.MasqueH2Engine.start(appContext);
            return;
        }
        if (isRunning || startScheduled) return;
        stoppedExplicitly = false;
        startScheduled = true;
        final long generation = ++listenerGeneration;
        deferredStart = new Thread(() -> {
            setThreadPriorityQuiet(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            try {
                Thread.sleep(START_DELAY_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
            synchronized (ColgramDpiBypass.class) {
                if (generation != listenerGeneration || !startScheduled) return;
                startScheduled = false;
                deferredStart = null;
                startNow();
            }
        }, "colgram-dpi-deferred");
        deferredStart.setDaemon(true);
        deferredStart.start();
    }

    /** An explicit request promotes a pending delayed start instead of waiting eight seconds. */
    public static synchronized void startImmediately() {
        if (isNetPulseV2()) {
            stoppedExplicitly = false;
            org.colgram.core.net.MasqueH2Engine.setCustomEdgeEndpoint(ColgramConfig.getCustomMasqueEdge());
            org.colgram.core.net.MasqueH2Engine.start(appContext);
            return;
        }
        stoppedExplicitly = false;
        if (isRunning && isBound()) return;
        if (deferredStart != null) deferredStart.interrupt();
        deferredStart = null;
        startScheduled = false;
        startNow();
    }

    /** Bind and publish under the same lock as stop(); only accept runs asynchronously. */
    private static synchronized void startNow() {
        stoppedExplicitly = false;
        if (isRunning && bound && serverSocket != null && !serverSocket.isClosed()) return;
        final long generation = ++listenerGeneration;
        ServerSocket candidate = null;
        try {
            // Pin ONE permanent fixed loopback port (127.0.0.1:9876) with SO_REUSEADDR and brief
            // retries so transient TIME_WAIT never causes ephemeral port rotation or tgnet resets.
            java.net.BindException lastBindError = null;
            for (int attempt = 0; attempt < 4; attempt++) {
                candidate = new ServerSocket();
                candidate.setReuseAddress(true);
                try {
                    candidate.bind(new InetSocketAddress("127.0.0.1", LOCAL_PORT));
                    lastBindError = null;
                    break;
                } catch (java.net.BindException occupied) {
                    lastBindError = occupied;
                    closeQuietly(candidate);
                    candidate = null;
                    if (attempt < 3) {
                        try { Thread.sleep(80L); } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
            }
            if (candidate == null) {
                safeLogW("Fixed port " + LOCAL_PORT + " held externally ("
                        + (lastBindError != null ? lastBindError.getMessage() : "busy")
                        + "); falling back to ephemeral loopback once");
                candidate = new ServerSocket();
                candidate.setReuseAddress(true);
                candidate.bind(new InetSocketAddress("127.0.0.1", 0));
            }
            final ServerSocket listener = candidate;
            serverSocket = listener;
            activePort = listener.getLocalPort();
            upstreamState = UPSTREAM_WAIT;
            resetCarriageCounters();
            isRunning = true;
            final Thread acceptThread = new Thread(() -> acceptClients(listener, generation),
                    "colgram-dpi-accept-" + generation);
            acceptThread.setDaemon(true);
            acceptThread.setUncaughtExceptionHandler((th, ex) -> safeLogE("DPI accept thread uncaught", ex));
            acceptThread.start();
            bound = true;
            synchronized (READY_LOCK) {
                READY_LOCK.notifyAll();
            }
            final int startedPort = activePort;
            executeDialRace(() -> {
                boolean nativeOk = false;
                try { nativeOk = ColgramNativeDesync.isAvailable(); } catch (Throwable ignored) {}
                try { ColgramNativeDesync.runSelfTest(); } catch (Throwable ignored) {}
                try { ColgramTelegramWsBridge.warmUp(); } catch (Throwable ignored) {}
                safeLogD("ColgramDpiBypass async warmup complete on 127.0.0.1:" + startedPort
                        + " nativeDesync=" + nativeOk);
            });
            safeLogD("ColgramDpiBypass started on 127.0.0.1:" + activePort);
        } catch (Throwable failure) {
            closeQuietly(candidate);
            serverSocket = null;
            activePort = LOCAL_PORT;
            bound = false;
            isRunning = false;
            synchronized (READY_LOCK) {
                READY_LOCK.notifyAll();
            }
            safeLogE("ColgramDpiBypass bind failed", failure);
        }
    }

    private static boolean ownsListener(ServerSocket listener, long generation) {
        return generation == listenerGeneration && serverSocket == listener && isRunning;
    }

    private static void acceptClients(ServerSocket listener, long generation) {
        try {
            while (ownsListener(listener, generation)) {
                try {
                    if (!HANDSHAKE_SLOTS.tryAcquire(500, java.util.concurrent.TimeUnit.MILLISECONDS)) continue;
                    boolean submitted = false;
                    Socket client = null;
                    try {
                        client = listener.accept();
                        if (!ownsListener(listener, generation)) break;
                        final Socket accepted = client;
                        submitted = executeHandshake(() -> {
                            try { handleClient(accepted, null, generation); }
                            finally { HANDSHAKE_SLOTS.release(); }
                        });
                    } finally {
                        if (!submitted) { closeQuietly(client); HANDSHAKE_SLOTS.release(); }
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception failure) {
                    if (!ownsListener(listener, generation) || listener.isClosed()) {
                        break;
                    }
                    safeLogW("DPI accept transient error (retrying in 50ms): " + failure);
                    try {
                        Thread.sleep(50L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        } finally {
            closeQuietly(listener);
            synchronized (ColgramDpiBypass.class) {
                if (serverSocket == listener && listenerGeneration == generation) {
                    serverSocket = null;
                    bound = false;
                    isRunning = false;
                    activePort = LOCAL_PORT;
                    synchronized (READY_LOCK) {
                        READY_LOCK.notifyAll();
                    }
                }
            }
        }
    }

    public static synchronized void stop() {
        stopInternal(true);
    }

    private static synchronized void stopInternal(boolean explicit) {
        if (isNetPulseV2()) {
            ++listenerGeneration;
            stoppedExplicitly = explicit;
            startScheduled = false;
            org.colgram.core.net.MasqueH2Engine.stop();
            return;
        }
        ++listenerGeneration;
        stoppedExplicitly = explicit;
        isRunning = false;
        bound = false;
        synchronized (READY_LOCK) {
            READY_LOCK.notifyAll();
        }
        notifyL3RelayReady();
        startScheduled = false;
        if (deferredStart != null) deferredStart.interrupt();
        deferredStart = null;
        closeQuietly(serverSocket);
        serverSocket = null;
        activePort = LOCAL_PORT;
        upstreamState = UPSTREAM_WAIT;
        closeAllActiveSessions();
        clearConnectionFailureBackoff(false, false);
        safeLogD("ColgramDpiBypass stopped");
    }

    /** The port the listener is actually on, which is LOCAL_PORT unless that was busy. */
    public static int activePort() {
        if (isNetPulseV2()) {
            return org.colgram.core.net.MasqueH2Engine.activePort();
        }
        return activePort;
    }

    public static String upstreamStatus() {
        if (isNetPulseV2()) {
            return org.colgram.core.net.MasqueH2Engine.unifiedUserStatus();
        }
        return upstreamStatusForBound(bound);
    }

    static String upstreamStatusForBound(boolean listenerBound) {
        if (!listenerBound) return "локальный транспорт не запущен";
        if (isL3RelayCascadeActive()) {
            String label = activeL3RelayLabel;
            return (label != null && !label.isEmpty())
                    ? "Авто-обход (L3-мост " + label + ") · подключён"
                    : "Авто-обход (L3-мост) · подключён";
        }
        if (strictL3WhitelistDetected) {
            if (!isInternalL3RelayRescueAllowed()) {
                return "Вышка блокирует Telegram (TCP SYN) · включите WARP или VPN";
            }
            if (isL3SearchExhausted()) {
                return "Вышка блокирует Telegram (TCP SYN) · мосты недоступны · включите WARP или VPN";
            }
            return "TCP SYN блокируется вышкой · ищу L3-мост…";
        }
        if (bytesFromTarget() > 0 && ColgramTelegramWsBridge.hasWorkedOnCurrentNetwork()) {
            return "WSS-мост активен · трафик идёт";
        }
        switch (upstreamState) {
            case UPSTREAM_DIAL: return "подключение к серверу Telegram";
            case UPSTREAM_NO_SOCKET:
                return cellularNetwork
                        ? "TCP SYN блокируется вышкой · жёсткий IP-фильтр"
                        : "TCP до Telegram не открылся";
            case UPSTREAM_SOCKET: return "TCP открыт · ждём ответ Telegram";
            case UPSTREAM_SILENT: return "TCP открыт · Telegram не ответил";
            case UPSTREAM_REPLY: return "трафик получен · проверяем протокол Telegram";
            default: return "локальный транспорт запущен · ждём запрос Telegram";
        }
    }

    /**
     * Find a loopback port nothing is holding.
     *
     * <p>It binds port 0 and reads back what the kernel gave it, which is the only way to know a port is
     * free - a scan would race every other process on the device, and the preferred port being busy is
     * exactly the situation where another process may take any port a scan picks.
     *
     * @return a bound port, or -1 when even that fails
     */
    private static int findFreePort() {
        ServerSocket probe = null;
        try {
            probe = new ServerSocket();
            probe.setReuseAddress(true);
            probe.bind(new InetSocketAddress("127.0.0.1", 0));
            return probe.getLocalPort();
        } catch (Exception e) {
            Log.e(TAG, "cannot find a free loopback port", e);
            return -1;
        } finally {
            closeQuietly(probe);
        }
    }

    /**
     * Rebind the listener if it is down, safely.
     *
     * Called from the proxy health check. A ServerSocket cannot be rebound while the old
     * one still holds the port, so the dead instance is torn down first — otherwise the
     * new bind fails with EADDRINUSE and recovery silently never happens.
     *
     * @return true if the listener is accepting once this returns
     */
    public static synchronized boolean restartIfDead() {
        if (isNetPulseV2()) {
            if (org.colgram.core.net.MasqueH2Engine.isBound()) {
                return true;
            }
            stoppedExplicitly = false;
            org.colgram.core.net.MasqueH2Engine.setCustomEdgeEndpoint(ColgramConfig.getCustomMasqueEdge());
            org.colgram.core.net.MasqueH2Engine.start(appContext);
            return org.colgram.core.net.MasqueH2Engine.isBound();
        }
        if (isBound() && serverSocket != null && !serverSocket.isClosed()) {
            return true;
        }
        safeLogW("restarting the local DPI listener (isRunning=" + isRunning + ", bound=" + bound + ")");
        stopInternal(false);
        startNow();
        return isBound();
    }

    /**
     * Wait for the listener, without holding the class monitor.
     *
     * {@link #restartIfDead()} used to call awaitReady() while still synchronized, which
     * blocked every other DPI entry point for up to 5s. The monitor is only needed to
     * mutate the socket state, not to wait for it, so the wait is split out here.
     */
    public static boolean restartIfDeadAndWait(long timeoutMs) {
        if (!restartIfDead()) return false;
        return awaitReady(timeoutMs);
    }

    public static boolean isRunning() {
        if (isNetPulseV2()) {
            return org.colgram.core.net.MasqueH2Engine.isRunning();
        }
        return isRunning;
    }

    /** True once the listener is bound and its underlying ServerSocket is open and accepting. */
    public static boolean isBound() {
        if (isNetPulseV2()) {
            return org.colgram.core.net.MasqueH2Engine.isBound();
        }
        if (!bound) return false;
        ServerSocket ss = serverSocket;
        return ss == null || !ss.isClosed();
    }

    /**
     * Block until the listener is accepting, or the timeout elapses.
     *
     * Needed because this listener is now the FIRST entry in the proxy pool: Telegram must
     * not be pointed at 127.0.0.1:9876 before something is listening there. start() binds
     * on a deferred thread (START_DELAY_MS), so without waiting, the app would apply a
     * proxy pointing at a closed port, Telegram would report a proxy error, and the
     * rotator would move OFF the one option that needs no third party - the opposite of
     * what the ordering is for.
     *
     * @return true if the listener is accepting
     */
    public static boolean awaitReady(long timeoutMs) {
        if (isNetPulseV2()) {
            return org.colgram.core.net.MasqueH2Engine.isBound();
        }
        if (bound && serverSocket != null && !serverSocket.isClosed()) {
            return true;
        }
        if (timeoutMs <= 0L) {
            return bound && serverSocket != null && !serverSocket.isClosed();
        }
        long deadline = safeElapsedRealtime() + timeoutMs;
        synchronized (READY_LOCK) {
            while (!(bound && serverSocket != null && !serverSocket.isClosed())) {
                long remaining = deadline - safeElapsedRealtime();
                if (remaining <= 0L) {
                    break;
                }
                try {
                    READY_LOCK.wait(remaining);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            if (bound && serverSocket != null && !serverSocket.isClosed()) {
                return true;
            }
        }
        safeLogW("DPI listener not ready after " + timeoutMs + "ms");
        return false;
    }

    /** Active whole-device local DPI VpnService (non-null ONLY while our own local DPI TUN is up). */
    private static volatile android.net.VpnService activeSystemDpiVpn;
    private static volatile CallListener activeSystemDpiListener;
    private static final java.util.concurrent.atomic.AtomicInteger activeCallListenerCount =
            new java.util.concurrent.atomic.AtomicInteger(0);

    private static boolean hasActiveCallOrSystemDpiListener() {
        return hasActiveSystemDpiListener() || activeCallListenerCount.get() > 0;
    }

    public static android.net.VpnService activeSystemDpiVpn() {
        return activeSystemDpiVpn;
    }

    public static void setActiveSystemDpiVpn(android.net.VpnService vpn) {
        activeSystemDpiVpn = vpn;
        lastTunCheckAt = 0L;
    }

    public static boolean hasActiveSystemDpiListener() {
        CallListener l = activeSystemDpiListener;
        return l != null && !l.closed && l.listener != null && !l.listener.isClosed();
    }

    public static void closeActiveSystemDpiListener() {
        CallListener l = activeSystemDpiListener;
        activeSystemDpiListener = null;
        if (l != null) {
            try { l.close(); } catch (Throwable ignored) {}
        }
    }

    public static void invalidateOverlayVpnCache() {
        lastTunCheckAt = 0L;
    }

    public static void flushSystemDpiDnsCache() {
        CallListener listener = activeSystemDpiListener;
        if (listener != null && listener.localDns != null) {
            listener.localDns.onNetworkChanged();
        } else {
            ColgramDohResolver.onNetworkChanged();
        }
    }

    public static void updateSystemDpiIpv6(boolean hasIpv6) {
        CallListener listener = activeSystemDpiListener;
        if (listener != null) {
            listener.setDualStack(hasIpv6);
        }
    }

    public static String currentSystemDpiConfig(boolean enableIpv6) {
        CallListener listener = activeSystemDpiListener;
        if (listener == null || listener.closed || !listener.systemWide) {
            return null;
        }
        listener.setDualStack(enableIpv6);
        return listener.config();
    }

    /** Separate, authenticated listener: does not change the app-wide bypass preference. */
    static final class CallListener implements java.io.Closeable {
        private final ServerSocket listener;
        private final ColgramLocalDnsProxy localDns;
        private final java.util.Set<Socket> sockets = java.util.Collections.newSetFromMap(
                new java.util.concurrent.ConcurrentHashMap<Socket, Boolean>());
        private final java.util.concurrent.Semaphore clients;
        private final int clientCap;
        private final boolean systemWide;
        private volatile boolean dualStack;
        private final String username;
        private final String password;
        private volatile android.net.VpnService vpn;
        private volatile boolean closed;

        static final int NON_SYSTEM_WIDE_CLIENT_CAP = 64;

        CallListener() throws java.io.IOException {
            this(false, NON_SYSTEM_WIDE_CLIENT_CAP, 32);
        }

        CallListener(boolean systemWide) throws java.io.IOException {
            this(systemWide, systemWide ? SYSTEM_WIDE_CLIENT_CAP : NON_SYSTEM_WIDE_CLIENT_CAP, systemWide ? 256 : 32);
        }

        CallListener(int clientCap, int acceptBacklog) throws java.io.IOException {
            this(false, clientCap, acceptBacklog);
        }

        private CallListener(boolean systemWide, int clientCap, int acceptBacklog) throws java.io.IOException {
            this.systemWide = systemWide;
            this.clientCap = Math.max(64, Math.min(SYSTEM_WIDE_CLIENT_CAP, clientCap));
            int backlog = Math.max(32, Math.min(256, acceptBacklog));
            this.dualStack = systemWide && ColgramDohResolver.hasGlobalRoutableIpv6();
            this.clients = new java.util.concurrent.Semaphore(this.clientCap);
            java.security.SecureRandom random = new java.security.SecureRandom();
            byte[] secret = new byte[24];
            random.nextBytes(secret);
            username = systemWide ? "colgram-sysdpi" : "colgram-call";
            String encodedPass;
            try {
                encodedPass = android.util.Base64.encodeToString(secret, android.util.Base64.NO_WRAP);
            } catch (RuntimeException androidStub) {
                encodedPass = java.util.Base64.getEncoder().encodeToString(secret);
            }
            password = encodedPass;
            java.util.Arrays.fill(secret, (byte) 0);
            listener = new ServerSocket();
            listener.setReuseAddress(true);
            listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), backlog);
            ColgramLocalDnsProxy dns = null;
            if (systemWide) {
                try {
                    dns = new ColgramLocalDnsProxy(!dualStack);
                } catch (Throwable t) {
                    Log.w(TAG, "local DNS proxy bind failed; using sing-box DoH fallback", t);
                }
            }
            this.localDns = dns;
            safeLogI("CallListener ready systemWide=" + systemWide + " dualStackIpv6=" + dualStack
                    + " localDnsPort=" + (dns != null ? dns.port() : 0));
            activeCallListenerCount.incrementAndGet();
            Thread acceptThread = new Thread(this::accept, "colgram-call-accept");
            acceptThread.setDaemon(true);
            acceptThread.start();
        }

        String config() {
            if (systemWide) {
                // Keep telegram-bridge on CallListener's stable authenticated port; handleClient
                // dynamically forwards Telegram targets to MasqueH2Engine when healthy and falls
                // back per-connection to V1 WSS/desync on V2->V1 fallback or port changes.
                return ColgramProfileBuilder.forSystemDpiSocks("127.0.0.1", listener.getLocalPort(),
                        username, password, localDns != null ? localDns.port() : 0, dualStack, 0);
            }
            return ColgramProfileBuilder.forCallSocks("127.0.0.1", listener.getLocalPort(),
                    username, password);
        }

        void attach(android.net.VpnService service) {
            if (closed) throw new IllegalStateException("Local call listener has closed");
            vpn = service;
            if (systemWide) {
                activeSystemDpiVpn = service;
                activeSystemDpiListener = this;
                lastTunCheckAt = 0L;
                // CG68: Ensure V1 supporting subsystems receive cellular state, DC map, and saved hints
                // even when Colgram's own traffic runs on NetPulse V2.
                ColgramTelegramWsBridge.setCellularNetwork(cellularNetwork);
                ColgramDohResolver.setCellularNetwork(cellularNetwork);
                if (appContext != null) {
                    try { ColgramTelegramDcAddresses.init(appContext); } catch (Throwable ignored) {}
                    loadPersistedHintsIfNeeded(appContext);
                }
            }
            if (localDns != null) localDns.attach(service);
            ColgramNativeDesync.runSelfTest();
        }

        private void accept() {
            setThreadPriorityQuiet(android.os.Process.THREAD_PRIORITY_DEFAULT);
            try {
                while (!closed && !listener.isClosed()) {
                    Socket client = null;
                    try {
                        client = listener.accept();
                        if (closed) {
                            closeQuietly(client);
                            break;
                        }
                        if (!clients.tryAcquire()) {
                            if (systemWide) {
                                reapStaleSystemWideSessions();
                            } else {
                                reapStaleSessions(45_000L, 0L);
                            }
                            if (!clients.tryAcquire()) {
                                closeQuietly(client);
                                continue;
                            }
                        }
                        if (!track(client)) {
                            clients.release();
                            continue;
                        }
                        final Socket accepted = client;
                        if (!executeHandshake(() -> handleClient(accepted, this, -1L), systemWide)) {
                            sockets.remove(accepted);
                            closeQuietly(accepted);
                            clients.release();
                        }
                    } catch (Throwable acceptErr) {
                        closeQuietly(client);
                        if (closed || listener.isClosed()) {
                            break;
                        }
                        safeLogW("CallListener accept transient error (reaping & retrying in 100ms): " + acceptErr);
                        if (systemWide) {
                            reapStaleSystemWideSessions();
                        }
                        try {
                            Thread.sleep(100L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
            } finally {
                boolean unexpectedExit = systemWide && !closed;
                android.net.VpnService ownerVpn = vpn;
                close();
                if (unexpectedExit && ownerVpn != null) {
                    notifySystemDpiVpnListenerDied(ownerVpn);
                }
            }
        }

        private static void notifySystemDpiVpnListenerDied(android.net.VpnService ownerVpn) {
            try {
                Class.forName("org.colgram.singbox.ColgramVpnService")
                        .getMethod("notifySystemDpiListenerClosed", android.net.VpnService.class)
                        .invoke(null, ownerVpn);
            } catch (Throwable ignored) {}
        }

        boolean track(Socket socket) {
            sockets.add(socket);
            if (!closed) return true;
            sockets.remove(socket);
            closeQuietly(socket);
            return false;
        }

        void done(Socket client, Socket upstream) {
            if (sockets.remove(client)) clients.release();
            if (upstream != null) sockets.remove(upstream);
        }

        void untrackUpstream(Socket upstream) {
            if (upstream != null) sockets.remove(upstream);
        }

        boolean authenticate(InputStream in, OutputStream out) throws java.io.IOException {
            int version = ColgramSocks5Codec.readByte(in);
            byte[] user = ColgramSocks5Codec.readFully(in, ColgramSocks5Codec.readByte(in));
            byte[] pass = ColgramSocks5Codec.readFully(in, ColgramSocks5Codec.readByte(in));
            boolean valid = version == 1
                    && java.security.MessageDigest.isEqual(user, username.getBytes(StandardCharsets.UTF_8))
                    && java.security.MessageDigest.isEqual(pass, password.getBytes(StandardCharsets.UTF_8));
            java.util.Arrays.fill(pass, (byte) 0);
            out.write(new byte[]{1, (byte) (valid ? 0 : 1)});
            out.flush();
            return valid;
        }

        int clientCapForTest() {
            return clientCap;
        }

        boolean isDualStackActive() {
            return systemWide && dualStack;
        }

        void setDualStack(boolean hasIpv6) {
            boolean next = systemWide && hasIpv6;
            this.dualStack = next;
            if (localDns != null) {
                localDns.setIpv4Only(!next);
            }
        }

        Socket connect(String host, int port) {
            String effectiveHost = ColgramDohResolver.isIpLiteral(host) ? lookupIpToSniHint(host) : null;
            String key = baseDomainKey(effectiveHost != null ? effectiveHost : host);
            boolean noMssClamp = isStreamingOrVoiceDomain(key);
            boolean confirmed = isHostStrategyConfirmed(key, cellularNetwork);
            int initStrat = pickStrategyForHost(key);
            // NEVER force tiny SYN(MSS=88) or WCLAMP=2048 on initial connect for unconfirmed hosts
            // or streaming/voice domains: Russian 4G LTE PGWs drop MSS=88 SYNs and streams need full MSS!
            int mss = (confirmed && !noMssClamp) ? mssClampForStrategy(initStrat) : 0;
            int wclamp = (confirmed && !noMssClamp) ? windowClampForStrategy(initStrat) : 0;
            return connect(host, port, mss, wclamp);
        }

        Socket connect(String host, int port, int mssClamp) {
            return connect(host, port, mssClamp, 0);
        }

        Socket connect(String host, int port, int mssClamp, int windowClamp) {
            android.net.VpnService owner = vpn;
            if (owner == null || closed || port <= 0) return null;
            String effectiveHost = ColgramDohResolver.isIpLiteral(host) ? lookupIpToSniHint(host) : null;
            String policyHost = effectiveHost != null ? effectiveHost : host;
            int budgetMs = systemWide
                    ? ((strictL3WhitelistDetected && !isDomesticDirectHost(policyHost)
                            && isEligibleForL3RelayCascade(host, port))
                            ? 1500
                            : (cellularNetwork ? 3500 : 2500))
                    : telegramDialBudgetMs();
            if (ColgramDohResolver.isIpLiteral(host)) {
                return connectDirectIp(host, port, mssClamp, windowClamp, budgetMs);
            }
            boolean curDualStack = isDualStackActive();
            InetAddress[] resolved = ColgramDohResolver.resolveProtectedAll(
                    host, owner::protect, owner::protect, curDualStack);
            if (resolved != null && resolved.length > 0) {
                String ipv4 = null;
                String ipv6 = null;
                for (InetAddress a : resolved) {
                    if (a == null || a.getAddress() == null) continue;
                    if (a.getAddress().length == 4 && ipv4 == null) ipv4 = a.getHostAddress();
                    else if (a.getAddress().length == 16 && ipv6 == null) ipv6 = a.getHostAddress();
                }
                if (curDualStack && ipv4 != null && ipv6 != null) {
                    // Happy Eyeballs IPv4 + IPv6 race already tries both families within budgetMs;
                    // do not add redundant sequential full-budget IPv4/IPv6 retries after it fails.
                    return raceDualStackConnect(ipv4, ipv6, port, mssClamp, windowClamp, budgetMs);
                }
                String primaryIp = ipv4 != null ? ipv4 : ipv6;
                if (primaryIp != null) {
                    return connectDirectIp(primaryIp, port, mssClamp, windowClamp, budgetMs);
                }
                return null;
            }
            if (ColgramConfig.isDohEnabled()
                    && (ColgramConfig.isStrictProxySecurityEnabled() || ColgramConfig.isMaxAnonymityEnabled())) {
                return null;
            }
            if (activeSystemDpiVpn != null || owner != null) {
                return null;
            }
            try {
                InetAddress sys = InetAddress.getByName(host);
                if (sys != null) {
                    Socket direct = connectDirectIp(sys.getHostAddress(), port, mssClamp, windowClamp, budgetMs);
                    if (direct != null) return direct;
                }
            } catch (Throwable ignored) {}
            // Fallback direct hostname connect when resolver returned null and strict encrypted DNS is off
            Socket socket = new Socket();
            if (!track(socket)) return null;
            try {
                tuneSocketBuffers(socket);
                if (!owner.protect(socket)) throw new java.io.IOException("Socket protection failed");
                connectTracked(socket, new InetSocketAddress(host, port), budgetMs);
                return socket;
            } catch (Exception failure) {
                sockets.remove(socket);
                closeQuietly(socket);
            }
            return null;
        }

        private Socket raceDualStackConnect(final String ipv4, final String ipv6, final int port,
                                            final int mssClamp, final int windowClamp, final int budgetMs) {
            final java.util.concurrent.atomic.AtomicReference<Socket> winner =
                    new java.util.concurrent.atomic.AtomicReference<>();
            final java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean(false);
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            final java.util.concurrent.atomic.AtomicInteger left = new java.util.concurrent.atomic.AtomicInteger(2);
            final String[] ips = {ipv4, ipv6};
            final long[] delays = {0L, 120L};
            for (int i = 0; i < 2; i++) {
                final String ip = ips[i];
                final long delay = delays[i];
                if (!executeDialRace(() -> {
                    Socket s = null;
                    try {
                        if (delay > 0L) Thread.sleep(delay);
                        if (done.get() || closed) return;
                        s = connectDirectIp(ip, port, mssClamp, windowClamp, budgetMs);
                        if (s != null && winner.compareAndSet(null, s)) {
                            done.set(true);
                            latch.countDown();
                            s = null;
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (s != null) {
                            untrackUpstream(s);
                            closeQuietly(s);
                        }
                        if (left.decrementAndGet() == 0) {
                            done.set(true);
                            latch.countDown();
                        }
                    }
                })) {
                    if (left.decrementAndGet() == 0) {
                        done.set(true);
                        latch.countDown();
                    }
                }
            }
            try {
                latch.await(budgetMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            done.set(true);
            return winner.get();
        }

        Socket connectDirectIp(String ipLiteral, int port, int mssClamp) {
            return connectDirectIp(ipLiteral, port, mssClamp, 0);
        }

        Socket connectDirectIp(String ipLiteral, int port, int mssClamp, int windowClamp) {
            int budgetMs = systemWide ? (cellularNetwork ? 2500 : 1800) : telegramDialBudgetMs();
            return connectDirectIp(ipLiteral, port, mssClamp, windowClamp, budgetMs);
        }

        Socket connectDirectIp(String ipLiteral, int port, int mssClamp, int windowClamp, int budgetMs) {
            android.net.VpnService owner = vpn;
            if (owner == null || closed || ipLiteral == null || ipLiteral.isEmpty() || port <= 0) return null;
            int effectiveMss = mssClamp;
            if (systemWide && effectiveMss == 0 && isMeteredOrCellularForTuning()) {
                effectiveMss = (ipLiteral.indexOf(':') >= 0) ? 1220 : 1340;
            }
            long netHandle = systemWide ? currentPhysicalNetworkHandle() : 0L;
            if (ColgramNativeDesync.isAvailable()) {
                try {
                    ColgramNativeDesync.NativeSocket nativeSock;
                    try {
                        nativeSock = ColgramNativeDesync.connect(
                                ipLiteral, port, budgetMs, effectiveMss, windowClamp, owner::protect, netHandle);
                    } catch (ColgramNativeDesync.NetworkBindException bindErr) {
                        nativeSock = ColgramNativeDesync.connect(
                                ipLiteral, port, budgetMs, effectiveMss, windowClamp, owner::protect, 0L);
                    }
                    applyAdaptiveCellularKeepalive(nativeSock, systemWide);
                    if (!track(nativeSock)) return null;
                    return nativeSock;
                } catch (ColgramNativeDesync.ProtectRejectedException protectErr) {
                    if (systemWide && !closed) {
                        try {
                            ColgramNativeDesync.NativeSocket softSock = ColgramNativeDesync.connect(
                                    ipLiteral, port, budgetMs, effectiveMss, windowClamp, null, 0L);
                            applyAdaptiveCellularKeepalive(softSock, true);
                            if (!track(softSock)) return null;
                            return softSock;
                        } catch (UnsatisfiedLinkError | NoClassDefFoundError linkErr) {
                            // Fall through cleanly to Java socket when native lib cannot be invoked
                        } catch (Throwable ignoredSoft) {
                            return null;
                        }
                    } else {
                        return null;
                    }
                } catch (UnsatisfiedLinkError | NoClassDefFoundError linkErr) {
                    // Fall through cleanly to Java socket when native lib cannot be invoked
                } catch (Throwable ignored) {
                    // Normal TCP timeout / ConnectException / SocketTimeoutException / IOException:
                    // never retry unprotected native or Java socket (eliminates 3x sequential timeout).
                    return null;
                }
            }
            Socket socket = new Socket();
            if (!track(socket)) return null;
            try {
                tuneSocketBuffers(socket);
                if (!owner.protect(socket)) {
                    if (systemWide) {
                        safeLogW("system-wide protect(socket) returned false for " + ipLiteral
                                + ":" + port + "; continuing via self-excluded package route");
                    } else {
                        throw new java.io.IOException("Socket protection failed");
                    }
                }
                connectTracked(socket, new InetSocketAddress(ipLiteral, port), budgetMs);
                return socket;
            } catch (Exception failure) {
                sockets.remove(socket);
                closeQuietly(socket);
                return null;
            }
        }

        @Override public synchronized void close() {
            if (closed) return;
            closed = true;
            activeCallListenerCount.updateAndGet(c -> Math.max(0, c - 1));
            android.net.VpnService prevVpn = vpn;
            vpn = null;
            if (systemWide) {
                if (activeSystemDpiVpn == prevVpn) {
                    activeSystemDpiVpn = null;
                    lastTunCheckAt = 0L;
                }
                if (activeSystemDpiListener == this) {
                    activeSystemDpiListener = null;
                }
            }
            closeQuietly(localDns);
            closeQuietly(listener);
            if (systemWide) {
                closeAllSystemWideSessions();
            }
            for (Socket socket : sockets) closeQuietly(socket);
            sockets.clear();
        }
    }

    private static void handleClient(Socket client, CallListener call, long generation) {
        if (call == null && isNetPulseV2()) {
            closeQuietly(client);
            return;
        }
        Socket targetSocket = null;
        ColgramTelegramWsBridge.WsSession wsSession = null;
        boolean handedOff = false;
        boolean sysNonTgSlotHeld = false;
        String sysPerHostSlotKey = null;
        boolean catalogSlotHeld = false;
        boolean bulkMediaSlotHeld = false;
        boolean nonMainHandshakeSlotHeld = false;
        try {
            // A connection accepted a moment before stop() is still handed to this worker, and serving
            // it would keep a stopped bypass doing work. The socket is closed rather than left to time
            // out, so what the caller sees after a stop is a refused connection and not a fifteen-second
            // wait.
            if (call == null ? !isCurrentListener(generation) : call.closed || call.vpn == null) {
                closeQuietly(client);
                return;
            }
            client.setTcpNoDelay(true);
            client.setSoTimeout(call != null ? 4_000 : CLIENT_SOCKS_GREETING_TIMEOUT_MS);
            InputStream in = client.getInputStream();
            OutputStream out = client.getOutputStream();

            // 1. SOCKS5 greeting
            byte[] greetHdr = ColgramSocks5Codec.readFully(in, 2);
            int ver = greetHdr[0] & 0xFF;
            if (ver != 5) {
                closeQuietly(client);
                return;
            }
            int nmethods = greetHdr[1] & 0xFF;
            if (nmethods <= 0) {
                closeQuietly(client);
                return;
            }
            byte[] methods = ColgramSocks5Codec.readFully(in, nmethods);
            final boolean proxyHop;
            int authMethod;
            boolean supportsAuthMethod = false;
            if (call != null) {
                authMethod = 2;
                proxyHop = false;
                for (byte method : methods) {
                    if ((method & 0xFF) == authMethod) {
                        supportsAuthMethod = true;
                        break;
                    }
                }
            } else {
                boolean hasProxyHopMethod = false;
                boolean hasNoAuthMethod = false;
                for (byte method : methods) {
                    int m = method & 0xFF;
                    if (m == (PROXY_HOP_BYPASS_METHOD & 0xFF)) {
                        hasProxyHopMethod = true;
                    } else if (m == 0) {
                        hasNoAuthMethod = true;
                    }
                }
                proxyHop = hasProxyHopMethod;
                authMethod = hasProxyHopMethod ? (PROXY_HOP_BYPASS_METHOD & 0xFF) : 0;
                supportsAuthMethod = hasProxyHopMethod || hasNoAuthMethod;
            }
            if (!supportsAuthMethod) {
                out.write(new byte[]{0x05, (byte) 0xFF});
                out.flush();
                closeQuietly(client);
                return;
            }

            // Reply: NO AUTH REQUIRED or private proxy-hop mode method
            out.write(new byte[]{0x05, (byte) authMethod});
            out.flush();
            if (call != null && !call.authenticate(in, out)) return;

            // 2. SOCKS5 request
            byte[] reqHdr = ColgramSocks5Codec.readFully(in, 4);
            int reqVer = reqHdr[0] & 0xFF;
            int cmd = reqHdr[1] & 0xFF;
            int rsv = reqHdr[2] & 0xFF;
            int atyp = reqHdr[3] & 0xFF;
            // The command is logged because "incomplete SOCKS5 request" names neither it nor the
            // client, and the two possible causes -- a front that answers a command it was never asked,
            // and a client that closes mid-handshake -- are indistinguishable without it.
            if (cmd != 1) Log.d(TAG, "socks command 0x" + Integer.toHexString(cmd) + " atyp=" + atyp);

            if (reqVer != 5 || rsv != 0) {
                closeQuietly(client);
                return;
            }
            // CONNECT (0x01) and UDP ASSOCIATE (0x03) are both accepted.
            //
            // Only CONNECT was. Telegram never uses CONNECT for MTProto -- it associates, then
            // sends datagrams -- so every connection that reached this front was answered with
            // command-not-supported and closed, and the log showed only
            //
            //     SOCKS5 handshake/tunnel failed: incomplete SOCKS5 request
            //
            // which names neither the command nor the relay and reads as a dead server rather than a
            // front that answered a question it was never asked.
            if (cmd != 1 && cmd != 3) {
                out.write(new byte[]{0x05, 0x07, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
                out.flush();
                closeQuietly(client);
                return;
            }

            String destHost;
            int destPort;
            if (atyp == 1) { // IPv4 + port
                byte[] addrPort = ColgramSocks5Codec.readFully(in, 6);
                destHost = (addrPort[0] & 0xFF) + "." + (addrPort[1] & 0xFF) + "." + (addrPort[2] & 0xFF) + "." + (addrPort[3] & 0xFF);
                destPort = ((addrPort[4] & 0xFF) << 8) | (addrPort[5] & 0xFF);
            } else if (atyp == 3) { // Domain + port
                int len = ColgramSocks5Codec.readByte(in);
                if (len <= 0) {
                    closeQuietly(client);
                    return;
                }
                byte[] addrPort = ColgramSocks5Codec.readFully(in, len + 2);
                destHost = new String(addrPort, 0, len, StandardCharsets.UTF_8);
                destPort = ((addrPort[len] & 0xFF) << 8) | (addrPort[len + 1] & 0xFF);
            } else if (atyp == 4) { // IPv6 + port
                byte[] addrPort = ColgramSocks5Codec.readFully(in, 18);
                byte[] ip6 = java.util.Arrays.copyOf(addrPort, 16);
                destHost = InetAddress.getByAddress(ip6).getHostAddress();
                destPort = ((addrPort[16] & 0xFF) << 8) | (addrPort[17] & 0xFF);
            } else {
                closeQuietly(client);
                return;
            }

            if (cmd == 1 && isBlockedLoopbackTarget(destHost, destPort)) {
                out.write(new byte[]{0x05, 0x02, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
                out.flush();
                closeQuietly(client);
                return;
            }

            // An associate is answered with a UDP port, not with a TCP session.
            //
            // Telegram associates, then sends MTProto datagrams to whatever port this reply names.
            // Answering with the address of a TCP socket that was opened for a different purpose, or
            // with the all-zero bound address, means the datagrams have nowhere to go and the flow
            // dies after a handshake that looked successful. So the association is answered here,
            // from a socket that actually receives them.
            if (cmd == 3) {
                if (call != null) {
                    final Socket udpClient = client;
                    final InputStream udpIn = in;
                    final OutputStream udpOut = out;
                    final CallListener udpCall = call;
                    if (!executeWorker(() -> {
                        try {
                            ColgramCallUdpRelay.serve(udpCall.vpn, udpClient, udpIn, udpOut);
                        } catch (Throwable ignored) {
                        } finally {
                            closeQuietly(udpClient);
                            udpCall.done(udpClient, null);
                        }
                    }, udpCall.systemWide)) {
                        closeQuietly(client);
                        call.done(client, null);
                    } else {
                        handedOff = true;
                    }
                    return;
                }
                final java.net.DatagramSocket udp = new java.net.DatagramSocket(0,
                        InetAddress.getByName("127.0.0.1"));
                // The zero address means "accept from wherever this control connection came from",
                // which is exactly right: the client is on loopback.
                out.write(new byte[]{0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0,
                        (byte) (udp.getLocalPort() >>> 8), (byte) udp.getLocalPort()});
                out.flush();
                // Offload the lifetime of UDP ASSOCIATE onto workerPool so HANDSHAKE_SLOTS is
                // released immediately after bind & SOCKS5 reply.
                if (!executeWorker(() -> pumpAssociated(udp, client, generation))) {
                    udp.close();
                    closeQuietly(client);
                } else {
                    handedOff = true;
                }
                return;
            }

            // 3. Connect to destination with multi-port fallback & TCP desync
            //
            // When call != null (CallListener inside ColgramVpnService), every outbound socket is
            // explicitly protected via VpnService.protect() onto the raw carrier/ISP network, so
            // overlayActive MUST be false — otherwise whole-device local DPI bypass skips all desync!
            boolean overlayActive = (call == null) && isOverlayVpnActive();
            int signedDc = ColgramTelegramDcAddresses.signedDcIdFor(destHost);
            boolean isMedia = signedDc < 0;
            int normSignedDc = Math.abs(signedDc);
            boolean isDc135 = (normSignedDc == 1 || normSignedDc == 3 || normSignedDc == 5);
            int dcBucket = dcBucketForSignedDc(signedDc);
            int genericBucket = genericBucketForSignedDc(signedDc);
            boolean wsPreferredTransport = isWsPreferredForCurrentTransport();
            boolean inheritedGenericWs = dcRawReplied.get(dcBucket) == 0
                    && ((isMedia && genericBucket > 0 && dcWsPreferred.get(genericBucket) != 0)
                            || wsPreferredTransport
                            || isWsPreferredAnyBucket());
            boolean wsEdgeHost = "149.154.167.220".equals(destHost) || isTelegramWebFrontendIp(destHost);
            boolean wsCapableDest = !proxyHop && !overlayActive
                    && isWsCapableForSession(call != null, call != null && call.systemWide, wsEdgeHost)
                    && ColgramTelegramWsBridge.supports(destHost, destPort)
                    && !isNonWssEndpoint(destHost, destPort);
            boolean wsWorked = ColgramTelegramWsBridge.hasWorkedOnCurrentNetwork();
            int rawFailed = dcRawFailed.get(dcBucket);
            int rawReplied = dcRawReplied.get(dcBucket);
            boolean skipDcBackoffSleep = shouldSkipDcBackoffSleep(
                    wsCapableDest, isDc135, wsWorked || wsPreferredTransport,
                    dcWsPreferred.get(dcBucket) != 0, inheritedGenericWs,
                    rawFailed, rawReplied, cellularNetwork);
            // Fast-path ALL DCs 1..5 and media buckets -1..-5 straight onto WSS whenever WSS is
            // proven/preferred on the active transport or raw failed >= 1 time without reply.
            // Pass (call != null && !call.systemWide) so Official Telegram over system-wide VPN
            // fast-paths straight to WSS just like Colgram itself.
            boolean skipRawForWs = !proxyHop && shouldSkipRawForWsFast(
                    call != null && !call.systemWide, wsCapableDest, isDc135,
                    dcWsPreferred.get(dcBucket) != 0, wsPreferredTransport, inheritedGenericWs,
                    overlayActive, wsWorked, rawFailed, rawReplied, cellularNetwork);
            boolean viaL3Relay = false;
            boolean wsViaL3Relay = false;
            boolean triedL3Race = false;
            // Self-excluded Colgram sockets (call == null) bypass colgram0 natively by UID;
            // only CallListener sockets (call != null) require explicit VpnService.protect().
            android.net.VpnService activeProtVpn = (call != null) ? call.vpn : null;
            ColgramDohResolver.SocketProtector l3Protector = activeProtVpn != null ? activeProtVpn::protect : null;
            boolean isTelegramTarget = !proxyHop && ((normSignedDc > 0) || isTelegramDcIp(destHost));
            boolean sysWideCall = (call != null && call.systemWide);
            boolean unifiedTelegram = !proxyHop && isTelegramTarget && (call == null || sysWideCall);
            final long clientDeadlineMs = safeElapsedRealtime() + handleClientDialBudgetMs(cellularNetwork);
            // CG50 P0-3: Enforce NON_MAIN_HANDSHAKE_CAP (24) on Media-DC / HTTPS / proxyHop so 8
            // HANDSHAKE_SLOTS remain strictly reserved for Main-DC / Push reconnects!
            boolean isPriorityMainDcOrPush = !proxyHop && isTelegramTarget && !isMedia;
            if (call == null && !isPriorityMainDcOrPush) {
                long hsWaitMs = (unifiedTelegram && isMedia)
                        ? Math.min(1_200L, remainingDialBudgetMs(clientDeadlineMs, safeElapsedRealtime()))
                        : 500L;
                if (hsWaitMs <= 0L
                        || !NON_MAIN_HANDSHAKE_SLOTS.tryAcquire(hsWaitMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    out.write(new byte[]{0x05, 0x04, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
                    out.flush();
                    closeQuietly(client);
                    return;
                }
                nonMainHandshakeSlotHeld = true;
            }
            // Zero-spin offline fast fail: never launch probe/dial storms when OS reports zero network.
            if (ColgramProxyManager.isNetworkOffline() && !isLoopbackHost(destHost)) {
                out.write(new byte[]{0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
                out.flush();
                closeQuietly(client);
                return;
            }
            // CG81 + CG86: For system-wide telegram-bridge traffic OR AnyDesk / L3-cached targets,
            // opportunistically relay via healthy MasqueH2Engine over loopback; on V2->V1 fallback,
            // port change, or dial failure fall through seamlessly to V1 WSS/desync.
            boolean proactiveMasque = sysWideCall && isProactiveMasqueTarget(destHost, destPort);
            if (sysWideCall && (isTelegramTarget || isTelegramBridgeDomain(destHost) || proactiveMasque)
                    && isLocalMasqueReadyForSystemWide(call)) {
                int dialBudget = (int) Math.min(1_500L, remainingDialBudgetMs(clientDeadlineMs, safeElapsedRealtime()));
                if (dialBudget > 0 && canAcceptSystemWideWorkerPair()) {
                    Socket mSock = tryDialLocalMasqueForSystemWide(call, destHost, destPort, dialBudget);
                    if (mSock != null) {
                        if (call.track(mSock)) {
                            targetSocket = mSock;
                            out.write(new byte[]{0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
                            out.flush();
                            client.setSoTimeout(0);
                            mSock.setSoTimeout(0);
                            if (pipeLocalMasqueAsync(client, mSock, call, isTelegramTarget,
                                    isTelegramTarget && !isMedia, null)) {
                                handedOff = true;
                            }
                            return;
                        }
                        closeQuietly(mSock);
                    }
                }
            }
            // CG39 RC1: Fast-reject tripped silent non-WSS endpoints (e.g. 194.221.250.50:443 after
            // 3 consecutive 0-byte closes within 15s) for 120s with 500ms pacing, ZERO MASQUE dial,
            // and ZERO L3_RELAY_CASCADE_OK spam so tgnet leaves dead DNS-TXT temp DC IPs immediately!
            if (!proxyHop && isSilentNonWssEndpointTripped(destHost, destPort)) {
                sleep(SILENT_NON_WSS_REJECT_PACE_MS);
                out.write(new byte[]{0x05, 0x04, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
                out.flush();
                closeQuietly(client);
                return;
            }
            // CG36 + CG40: On non-L3 / open networks (rawFailed == 0 && !wsPreferred && !wsWorked),
            // race fast Raw MTProto TCP (~128ms) alongside WSS instead of blindly forcing 507-1274ms WSS;
            // once TSPU drops raw or WSS is preferred/proven, keep 0ms hot-pool WSS primary fast-path!
            boolean preferWssPrimary = !proxyHop && shouldPreferWssPrimaryFastPath(
                    call != null, sysWideCall, wsCapableDest, overlayActive,
                    strictL3WhitelistDetected, rawReplied, rawFailed,
                    wsPreferredTransport || dcWsPreferred.get(dcBucket) != 0 || wsWorked);
            if (preferWssPrimary) {
                skipRawForWs = true;
            }
            // CG38 RC6 + CG39 RC3 + CG40: On ambiguous media-candidate IPs (e.g. 149.154.167.92)
            // peek 64B Obfuscated2 ONLY when WSS is actually selected (never when LocalMasqueH2Bridge
            // tunnels direct raw MTProto straight to 149.154.167.92:443!).
            boolean strictL3AmbiguousEligible = false;
            if (unifiedTelegram && wsCapableDest && !overlayActive && strictL3WhitelistDetected
                    && ColgramTelegramDcAddresses.isAmbiguousMediaCandidateHost(destHost)) {
                boolean allowL3Peek = ColgramSessionHygiene.shouldAllowL3RelayFallback(
                        isTelegramTarget,
                        true,
                        ColgramConfig.isAutoProxyEnabled(),
                        isInternalL3RelayRescueAllowed(),
                        ColgramSessionHygiene.getActiveEgressMode());
                if (allowL3Peek) {
                    try {
                        java.util.List<ColgramProxyChain.Relay> peekRelays = ColgramProxyManager.getReachableRelays();
                        strictL3AmbiguousEligible = peekRelays != null && !peekRelays.isEmpty()
                                && shouldPreferWssOverL3Relay(wsCapableDest, peekRelays);
                    } catch (Throwable ignored) {}
                }
            }
            if (unifiedTelegram && wsCapableDest && !overlayActive
                    && ((!strictL3WhitelistDetected && (preferWssPrimary || skipRawForWs))
                            || strictL3AmbiguousEligible)
                    && ColgramTelegramDcAddresses.isAmbiguousMediaCandidateHost(destHost)) {
                final long peekStartEpoch = currentNetworkEpoch();
                final boolean peekViaL3 = strictL3AmbiguousEligible;
                final int predictedSignedDc = ColgramTelegramDcAddresses.signedDcIdFor(destHost);
                final boolean predictedMedia = predictedSignedDc < 0;
                final int predictedNormDc = Math.abs(predictedSignedDc);
                final boolean peekUseProtVpn = (call == null) || sysWideCall;
                final ColgramDohResolver.SocketProtector peekProt = activeProtVpn != null ? activeProtVpn::protect : null;
                final ColgramNativeDesync.FdProtector peekFdProt = activeProtVpn != null ? activeProtVpn::protect : null;
                final boolean predictedHot = !peekViaL3 && predictedNormDc > 0
                        && ColgramTelegramWsBridge.hasPrewarmed(
                                predictedNormDc, predictedMedia, sysWideCall, peekUseProtVpn);
                java.util.concurrent.CompletableFuture<ColgramTelegramWsBridge.WsSession> parallelWsFuture = null;
                if (!peekViaL3 && !predictedHot && predictedSignedDc != 0) {
                    final java.util.concurrent.CompletableFuture<ColgramTelegramWsBridge.WsSession> f =
                            new java.util.concurrent.CompletableFuture<>();
                    final java.util.concurrent.atomic.AtomicBoolean cancelFlag =
                            new java.util.concurrent.atomic.AtomicBoolean(false);
                    registerSpeculativeCancelFlag(f, cancelFlag);
                    if (executeDialRace(() -> {
                        ColgramTelegramWsBridge.WsSession dialed = null;
                        try {
                            dialed = ColgramTelegramWsBridge.dialSignedDc(
                                    predictedSignedDc, peekProt, peekFdProt, peekUseProtVpn, cancelFlag, clientDeadlineMs);
                        } catch (Throwable ignored) {}
                        if (!f.complete(dialed)) {
                            closeQuietly(dialed);
                        }
                    })) {
                        parallelWsFuture = f;
                    } else {
                        SPECULATIVE_CANCEL_BY_FUTURE.remove(f);
                    }
                }
                out.write(new byte[]{0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
                out.flush();
                client.setSoTimeout(0);
                byte[] peek = ColgramInitialPacketReader.readInitialPacket(
                        client, 64, 4096, AMBIGUOUS_HOST_PEEK_TIMEOUT_MS, 200);
                if (peek.length == 0 && cellularNetwork) {
                    byte[] delayed = ColgramInitialPacketReader.readInitialPacket(
                            client, 64, 4096,
                            Math.max(1, AMBIGUOUS_HOST_FIRST_BYTE_TIMEOUT_MS - AMBIGUOUS_HOST_PEEK_TIMEOUT_MS),
                            120);
                    if (delayed != null && delayed.length > 0) {
                        peek = delayed;
                    }
                }
                if (peek.length < 64 && !looksLikeTlsPrefixOrClientHello(peek)) {
                    ColgramTelegramWsBridge.WsSession slowWs = null;
                    if (!peekViaL3 && predictedNormDc > 0
                            && ColgramTelegramWsBridge.hasPrewarmed(
                                    predictedNormDc, predictedMedia, sysWideCall, peekUseProtVpn)) {
                        discardSpeculativeWsFuture(parallelWsFuture);
                        parallelWsFuture = null;
                        slowWs = ColgramTelegramWsBridge.dialSignedDc(
                                predictedSignedDc, peekProt, peekFdProt, peekUseProtVpn, null, clientDeadlineMs);
                    } else if (parallelWsFuture != null && !peekViaL3) {
                        long waitRem = Math.min(ColgramTelegramWsBridge.maxDialWallMs(),
                                remainingDialBudgetMs(clientDeadlineMs, safeElapsedRealtime()));
                        boolean parallelTimedOut = false;
                        if (waitRem > 0L) {
                            try {
                                slowWs = parallelWsFuture.get(waitRem, java.util.concurrent.TimeUnit.MILLISECONDS);
                            } catch (java.util.concurrent.TimeoutException te) {
                                parallelTimedOut = true;
                                discardSpeculativeWsFuture(parallelWsFuture);
                                parallelWsFuture = null;
                            } catch (Throwable ignored) {
                                discardSpeculativeWsFuture(parallelWsFuture);
                                parallelWsFuture = null;
                            }
                        } else {
                            discardSpeculativeWsFuture(parallelWsFuture);
                            parallelWsFuture = null;
                        }
                        if (slowWs == null || slowWs.isClosed()) {
                            closeQuietly(slowWs);
                            slowWs = null;
                            discardSpeculativeWsFuture(parallelWsFuture);
                            parallelWsFuture = null;
                            // CG50 P0-3: Fast-fail skips retry on same predictedSignedDc; on TimeoutException
                            // allow ONE fresh WSS retry if >= 1.5s budget remains before raw TCP fallback.
                            if (parallelTimedOut && predictedSignedDc != 0
                                    && remainingDialBudgetMs(clientDeadlineMs, safeElapsedRealtime()) >= 1_500L) {
                                slowWs = ColgramTelegramWsBridge.dialFreshForDc(
                                        predictedSignedDc, peekProt, peekFdProt, peekUseProtVpn, clientDeadlineMs);
                            } else if (predictedSignedDc == 0 && hasRemainingDialBudget(clientDeadlineMs)) {
                                slowWs = ColgramTelegramWsBridge.dialProtected(
                                        destHost, destPort, peekProt, peekFdProt, isMedia, peekUseProtVpn, clientDeadlineMs);
                            }
                        } else {
                            parallelWsFuture = null;
                        }
                    } else {
                        discardSpeculativeWsFuture(parallelWsFuture);
                        parallelWsFuture = null;
                        if (hasRemainingDialBudget(clientDeadlineMs)) {
                            if (peekViaL3) {
                                slowWs = dialWssViaL3RelayCascade(destHost, destPort, isMedia, peekProt, clientDeadlineMs);
                            } else if (predictedSignedDc != 0) {
                                slowWs = ColgramTelegramWsBridge.dialSignedDc(
                                        predictedSignedDc, peekProt, peekFdProt, peekUseProtVpn, null, clientDeadlineMs);
                            } else {
                                slowWs = ColgramTelegramWsBridge.dialProtected(
                                        destHost, destPort, peekProt, peekFdProt, isMedia, peekUseProtVpn, clientDeadlineMs);
                            }
                        }
                    }
                    if (slowWs != null) {
                        boolean forcePatch = ((call == null || call.systemWide) && !wsEdgeHost && predictedSignedDc != 0);
                        slowWs.forcePatchDc = forcePatch;
                        slowWs.requestedDestHost = destHost;
                        slowWs.requestedDestPort = destPort;
                        slowWs.requestedProxyHop = false;
                        slowWs.requestedStartEpoch = peekStartEpoch;
                        if (!peekViaL3 && peekStartEpoch == currentNetworkEpoch()) {
                            int wsBucket = dcBucketForSignedDc(slowWs.rawDcId != 0 ? slowWs.rawDcId : slowWs.dcId);
                            if (wsBucket == 0) wsBucket = dcBucket;
                            dcWsPreferred.set(wsBucket, 1);
                            dcBackoffUntil.set(wsBucket, 0L);
                        }
                        if (call == null) {
                            publishUpstream(generation, UPSTREAM_SOCKET);
                            relayedConnections.incrementAndGet();
                        }
                        pipeOverWebSocketWithPrefetch(client, slowWs, call, generation, peekViaL3, peek);
                        handedOff = true;
                        return;
                    }
                }
                if (peek.length >= 64 && !looksLikeTlsPrefixOrClientHello(peek)) {
                    int clientRawDc = ColgramTelegramWsBridge.extractRawDcFromObfuscated2(peek, peek.length);
                    int effectiveSignedDc = ColgramTelegramDcAddresses.isKnownUnambiguousMediaIp(destHost)
                            ? predictedSignedDc
                            : ColgramTelegramDcAddresses.resolveEffectiveSignedDc(destHost, clientRawDc);
                    boolean effectiveMedia = effectiveSignedDc < 0;
                    int effectiveNormDc = Math.abs(effectiveSignedDc);
                    boolean canHotEffective = !peekViaL3 && effectiveNormDc > 0
                            && ColgramTelegramWsBridge.hasPrewarmed(
                                    effectiveNormDc, effectiveMedia, sysWideCall, peekUseProtVpn);
                    ColgramTelegramWsBridge.WsSession peekWs = null;
                    boolean parallelFailedSameDc = false;
                    boolean parallelTimedOutSameDc = false;
                    if (!peekViaL3 && !canHotEffective && parallelWsFuture != null
                            && effectiveSignedDc == predictedSignedDc) {
                        long waitRem = Math.min(ColgramTelegramWsBridge.maxDialWallMs(),
                                remainingDialBudgetMs(clientDeadlineMs, safeElapsedRealtime()));
                        if (waitRem > 0L) {
                            try {
                                peekWs = parallelWsFuture.get(waitRem, java.util.concurrent.TimeUnit.MILLISECONDS);
                            } catch (java.util.concurrent.TimeoutException te) {
                                parallelTimedOutSameDc = true;
                                discardSpeculativeWsFuture(parallelWsFuture);
                                parallelWsFuture = null;
                            } catch (Throwable ignored) {
                                discardSpeculativeWsFuture(parallelWsFuture);
                                parallelWsFuture = null;
                            }
                        } else {
                            discardSpeculativeWsFuture(parallelWsFuture);
                            parallelWsFuture = null;
                        }
                        if (peekWs == null || peekWs.isClosed()) {
                            closeQuietly(peekWs);
                            peekWs = null;
                            discardSpeculativeWsFuture(parallelWsFuture);
                            parallelWsFuture = null;
                            parallelFailedSameDc = !parallelTimedOutSameDc;
                        } else {
                            parallelWsFuture = null;
                        }
                    } else if (parallelWsFuture != null) {
                        discardSpeculativeWsFuture(parallelWsFuture);
                        parallelWsFuture = null;
                    }
                    // CG50 P0-3: Skip re-calling dialSignedDc when parallelWsFuture fast-failed on the same
                    // effectiveSignedDc; allow ONE fresh WSS retry on TimeoutException with >= 1.5s remaining.
                    boolean allowTimeoutRetry = parallelTimedOutSameDc
                            && remainingDialBudgetMs(clientDeadlineMs, safeElapsedRealtime()) >= 1_500L;
                    if (peekWs == null && (!parallelFailedSameDc || allowTimeoutRetry)
                            && (allowTimeoutRetry || (!parallelTimedOutSameDc && hasRemainingDialBudget(clientDeadlineMs)))) {
                        if (effectiveMedia && !canHotEffective && !peekViaL3) {
                            long slotWaitMs = Math.min(BULK_MEDIA_DIAL_WAIT_MS,
                                    remainingDialBudgetMs(clientDeadlineMs, safeElapsedRealtime()));
                            bulkMediaSlotHeld = slotWaitMs > 0L
                                    && BULK_MEDIA_DIAL_SLOTS.tryAcquire(
                                            slotWaitMs, java.util.concurrent.TimeUnit.MILLISECONDS);
                            if (!isSessionListenerAlive(call, generation) || client.isClosed()) {
                                discardSpeculativeWsFuture(parallelWsFuture);
                                parallelWsFuture = null;
                                if (bulkMediaSlotHeld) {
                                    BULK_MEDIA_DIAL_SLOTS.release();
                                    bulkMediaSlotHeld = false;
                                }
                                closeQuietly(client);
                                return;
                            }
                        }
                        try {
                            if (allowTimeoutRetry) {
                                peekWs = ColgramTelegramWsBridge.dialFreshForDc(
                                        effectiveSignedDc, peekProt, peekFdProt, peekUseProtVpn, clientDeadlineMs);
                            } else if (hasRemainingDialBudget(clientDeadlineMs)) {
                                peekWs = peekViaL3
                                        ? dialWssViaL3RelayCascade(destHost, destPort, effectiveMedia, peekProt, clientDeadlineMs)
                                        : ColgramTelegramWsBridge.dialSignedDc(
                                                effectiveSignedDc, peekProt, peekFdProt, peekUseProtVpn, null, clientDeadlineMs);
                            }
                        } finally {
                            if (bulkMediaSlotHeld) {
                                BULK_MEDIA_DIAL_SLOTS.release();
                                bulkMediaSlotHeld = false;
                            }
                        }
                    }
                    if (peekWs != null) {
                        boolean forcePatch = ((call == null || call.systemWide) && !wsEdgeHost && effectiveSignedDc != 0);
                        peekWs.forcePatchDc = forcePatch;
                        peekWs.requestedDestHost = destHost;
                        peekWs.requestedDestPort = destPort;
                        peekWs.requestedProxyHop = false;
                        peekWs.requestedStartEpoch = peekStartEpoch;
                        byte[] initForWs = java.util.Arrays.copyOf(peek, peek.length);
                        ColgramTelegramWsBridge.Obfuscated2FrameSplitter splitter =
                                ColgramTelegramWsBridge.Obfuscated2FrameSplitter.create(
                                        initForWs, initForWs.length, effectiveSignedDc, forcePatch);
                        if (splitter != null) {
                            boolean sent = false;
                            try {
                                splitter.feedInitAndTailToSession(initForWs, initForWs.length, peekWs);
                                sent = true;
                            } catch (Throwable writeErr) {
                                boolean wasPrewarm = peekWs.fromPrewarm;
                                closeQuietly(peekWs);
                                peekWs = null;
                                if (!peekViaL3 && wasPrewarm && isSessionListenerAlive(call, generation)
                                        && !client.isClosed() && hasRemainingDialBudget(clientDeadlineMs)) {
                                    ColgramTelegramWsBridge.evictPrewarmedBucket(effectiveSignedDc);
                                    peekWs = ColgramTelegramWsBridge.dialFreshForDc(
                                            effectiveSignedDc, peekProt, peekFdProt, peekUseProtVpn, clientDeadlineMs);
                                    if (peekWs != null) {
                                        peekWs.forcePatchDc = forcePatch;
                                        byte[] retryInit = java.util.Arrays.copyOf(peek, peek.length);
                                        splitter = ColgramTelegramWsBridge.Obfuscated2FrameSplitter.create(
                                                retryInit, retryInit.length, effectiveSignedDc, forcePatch);
                                        if (splitter != null) {
                                            try {
                                                splitter.feedInitAndTailToSession(retryInit, retryInit.length, peekWs);
                                                sent = true;
                                            } catch (Throwable ignored2) {
                                                closeQuietly(peekWs);
                                                peekWs = null;
                                            }
                                        }
                                    }
                                }
                            }
                            if (sent && peekWs != null && splitter != null) {
                                if (!peekViaL3 && peekStartEpoch == currentNetworkEpoch()) {
                                    int wsBucket = dcBucketForSignedDc(splitter.rawDcId());
                                    if (wsBucket == 0) wsBucket = dcBucket;
                                    dcWsPreferred.set(wsBucket, 1);
                                    dcBackoffUntil.set(wsBucket, 0L);
                                }
                                if (call == null) {
                                    publishUpstream(generation, UPSTREAM_SOCKET);
                                    relayedConnections.incrementAndGet();
                                }
                                pipeOverWebSocketAfterInit(client, peekWs, splitter, call, generation, peekViaL3);
                                handedOff = true;
                                return;
                            }
                            closeQuietly(peekWs);
                            abortClientSocketFast(client);
                            return;
                        }
                        closeQuietly(peekWs);
                    } else if (!peekViaL3) {
                        triggerL3WhitelistProbeAsync();
                    }
                }
                discardSpeculativeWsFuture(parallelWsFuture);
                if (bulkMediaSlotHeld) {
                    BULK_MEDIA_DIAL_SLOTS.release();
                    bulkMediaSlotHeld = false;
                }
                final byte[] fallbackPeek = peek;
                if (executeWorker(() -> fallbackNonWssAfterBadHeader(
                        client, call, generation, destHost, destPort, peekStartEpoch, fallbackPeek), sysWideCall)) {
                    handedOff = true;
                } else {
                    abortClientSocketFast(client);
                    if (call != null) call.done(client, null);
                }
                return;
            }
            ColgramTelegramWsBridge.WsSession hotPrewarmMediaHit = null;
            if (unifiedTelegram && isMedia) {
                boolean canTakeHotMedia = wsCapableDest && !overlayActive && !strictL3WhitelistDetected
                        && normSignedDc > 0 && (skipRawForWs || rawReplied == 0)
                        && ColgramTelegramWsBridge.hasPrewarmed(
                                normSignedDc, true, sysWideCall, (call == null) || sysWideCall);
                if (canTakeHotMedia) {
                    hotPrewarmMediaHit = ColgramTelegramWsBridge.takePrewarmed(
                            normSignedDc, true, sysWideCall, (call == null) || sysWideCall);
                }
                if (hotPrewarmMediaHit == null) {
                    long mediaWaitMs = Math.min(BULK_MEDIA_DIAL_WAIT_MS,
                            remainingDialBudgetMs(clientDeadlineMs, safeElapsedRealtime()));
                    if (mediaWaitMs > 0L
                            && BULK_MEDIA_DIAL_SLOTS.tryAcquire(mediaWaitMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                        bulkMediaSlotHeld = true;
                    } else if (!isSessionListenerAlive(call, generation) || client.isClosed()) {
                        closeQuietly(client);
                        return;
                    }
                }
            }
            if (sysWideCall && !isTelegramTarget) {
                if (call != null && call.clients.availablePermits() < SYSTEM_WIDE_TELEGRAM_RESERVED_CLIENTS) {
                    out.write(new byte[]{0x05, 0x04, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
                    out.flush();
                    closeQuietly(client);
                    return;
                }
                String hostDialKey = normalizePerHostDialKey(destHost);
                if (!tryAcquireSystemWideHostDialSlot(hostDialKey)) {
                    out.write(new byte[]{0x05, 0x04, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
                    out.flush();
                    closeQuietly(client);
                    return;
                }
                sysPerHostSlotKey = hostDialKey;
                if (!SYSTEM_WIDE_NON_TG_HANDSHAKE_SLOTS.tryAcquire(400L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    out.write(new byte[]{0x05, 0x04, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
                    out.flush();
                    closeQuietly(client);
                    return;
                }
                sysNonTgSlotHeld = true;
            }
            // Only proxy-catalog probes (proxyHop) belong in the bounded catalog pool; never
            // starve first-party HTTPS hosts (api.github.com, github.com, browser) behind scans.
            boolean isCatalogProbeSession = (call == null) && proxyHop;
            if (isCatalogProbeSession) {
                if (!acquireCatalogBypassSlot(!catalogBypassManualMode, 1_500L)) {
                    out.write(new byte[]{0x05, 0x04, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
                    out.flush();
                    closeQuietly(client);
                    return;
                }
                catalogSlotHeld = true;
            }
            boolean directWorkedNow = isDirectAlreadyWorkingOnEpoch(currentNetworkEpoch());
            boolean allowTelegramL3 = ColgramSessionHygiene.shouldAllowL3RelayFallback(
                    isTelegramTarget,
                    strictL3WhitelistDetected,
                    ColgramConfig.isAutoProxyEnabled(),
                    isInternalL3RelayRescueAllowed(),
                    ColgramSessionHygiene.getActiveEgressMode())
                    && shouldAttemptL3RelayCascadeInDial(
                            strictL3WhitelistDetected,
                            ColgramConfig.isAutoProxyEnabled(),
                            directWorkedNow,
                            hasLiveEstablishedDirectMainDcSession(),
                            proxyHop);
            // NEVER route non-Telegram system-wide apps through scraped free L3 relays, and NEVER
            // silently degrade working direct local bypass onto slow public third-party relays.
            boolean l3Eligible = isL3RelayEligibleForRequest(
                    overlayActive, sysWideCall, isTelegramTarget, proxyHop, destHost, destPort, allowTelegramL3)
                    && (!isTelegramTarget || allowTelegramL3);
            boolean hasUsableRelaysNow = false;
            if (l3Eligible) {
                try {
                    java.util.List<ColgramProxyChain.Relay> rel = ColgramProxyManager.getReachableRelays();
                    hasUsableRelaysNow = rel != null && !rel.isEmpty();
                } catch (Throwable ignored) {}
            }
            // CG38 RC4: When strict-L3 carrier SYN blackholing is confirmed and 0 relays are
            // ready, trigger/await relay/MASQUE readiness (up to 2500ms, re-armable after 4s) and
            // suppress the 26-socket WSS + 18-socket raw SYN storm on every tgnet connect!
            boolean strictL3ActiveWithRelays = !proxyHop && strictL3WhitelistDetected && hasUsableRelaysNow;
            long strictL3AwaitSpentMs = 0L;
            if (!proxyHop && strictL3WhitelistDetected && !hasUsableRelaysNow && l3Eligible
                    && (wsCapableDest || isTelegramTarget)) {
                handleStrictL3ZeroRelaysProgress();
                long awaitStartMs = safeElapsedRealtime();
                if (isSessionListenerAlive(call, generation) && awaitL3RelayReady(L3_ZERO_RELAY_AWAIT_MS)) {
                    strictL3AwaitSpentMs = Math.max(0L, safeElapsedRealtime() - awaitStartMs);
                    try {
                        java.util.List<ColgramProxyChain.Relay> rel = ColgramProxyManager.getReachableRelays();
                        hasUsableRelaysNow = rel != null && !rel.isEmpty();
                        strictL3ActiveWithRelays = strictL3WhitelistDetected && hasUsableRelaysNow;
                    } catch (Throwable ignored) {}
                } else {
                    strictL3AwaitSpentMs = Math.max(0L, safeElapsedRealtime() - awaitStartMs);
                }
                if (call == null && isOverlayVpnActive()) {
                    overlayActive = true;
                    resetL3WhitelistCache();
                    strictL3ActiveWithRelays = false;
                }
            }
            boolean strictL3ShortCircuited = shouldSuppressDirectSynStormForStrictL3ZeroRelays(
                    strictL3WhitelistDetected, hasUsableRelaysNow,
                    wsCapableDest || isTelegramTarget, overlayActive, proxyHop);
            wsSession = hotPrewarmMediaHit;
            if (wsSession == null && strictL3ShortCircuited) {
                strictL3StormSuppressedForTest.incrementAndGet();
                ColgramTelegramWsBridge.WsSession recoveredWs =
                        tryRateLimitedStrictL3DirectRecoveryProbe(destHost, wsCapableDest, isMedia, l3Protector);
                if (recoveredWs != null) {
                    wsSession = recoveredWs;
                    strictL3ShortCircuited = false;
                } else if (!strictL3WhitelistDetected) {
                    strictL3ShortCircuited = false;
                }
            }

            final long startEpoch = currentNetworkEpoch();
            if (wsSession != null) {
                int wsBucket = dcBucketForSignedDc(wsSession.rawDcId != 0 ? wsSession.rawDcId : wsSession.dcId);
                if (wsBucket == 0) wsBucket = dcBucket;
                dcWsPreferred.set(wsBucket, 1);
                dcBackoffUntil.set(wsBucket, 0L);
                if (wsBucket != dcBucket) dcBackoffUntil.set(dcBucket, 0L);
            }

            // When strict L3-whitelist blocking is already detected AND reachable L3 relays exist,
            // keep all Telegram DCs on the single pinned L3 exit IP (no per-socket direct-vs-L3 race
            // inside the 60s hysteresis window or while sessions are active); otherwise race Layer 2
            // alongside the 900ms direct recovery probe.
            if (wsSession == null && !proxyHop && strictL3ActiveWithRelays && l3Eligible
                    && hasRemainingDialBudget(clientDeadlineMs)) {
                triedL3Race = true;
                boolean allowRace = !isTelegramTarget || ColgramSessionHygiene.shouldRaceDirectAgainstL3Relay(
                        ColgramSessionHygiene.getActiveEgressMode(),
                        ColgramSessionHygiene.getEgressEnteredAtMs(),
                        System.currentTimeMillis(),
                        ACTIVE_SESSIONS.size());
                if (!allowRace) {
                    boolean triedWss = false;
                    if (shouldPreferWssOverL3Relay(wsCapableDest, null) && hasRemainingDialBudget(clientDeadlineMs)) {
                        triedWss = true;
                        wsSession = dialWssViaL3RelayCascade(destHost, destPort, isMedia, l3Protector, clientDeadlineMs);
                        if (wsSession != null) wsViaL3Relay = true;
                    }
                    if (wsSession == null && hasRemainingDialBudget(clientDeadlineMs)) {
                        int remL3 = boundedDialTimeoutMs(clientDeadlineMs, l3RelayTimeoutMs());
                        Socket l3Sock = remL3 > 0
                                ? connectViaL3RelayCascade(destHost, destPort, remL3, l3Protector, false, clientDeadlineMs)
                                : null;
                        if (l3Sock != null) {
                            if (call == null || call.track(l3Sock)) {
                                targetSocket = l3Sock;
                                viaL3Relay = true;
                            } else {
                                closeQuietly(l3Sock);
                            }
                        }
                    }
                    if (shouldFallbackToWssOverL3(wsCapableDest, triedWss, targetSocket != null || wsSession != null)
                            && hasRemainingDialBudget(clientDeadlineMs)) {
                        triedWss = true;
                        wsSession = dialWssViaL3RelayCascade(destHost, destPort, isMedia, l3Protector, clientDeadlineMs);
                        if (wsSession != null) wsViaL3Relay = true;
                    }
                    if (targetSocket == null && wsSession == null
                            && hasRemainingDialBudget(clientDeadlineMs)
                            && ColgramSessionHygiene.shouldProbeDirectRecoveryAfterL3Failure(
                                    ColgramSessionHygiene.getActiveEgressMode(), true)) {
                        L3RaceResult recovered = raceLayer2WithFastDirectProbe(destHost, destPort,
                                wsCapableDest, isMedia, l3Protector, true, clientDeadlineMs);
                        if (recovered.wsSession != null) {
                            wsSession = recovered.wsSession;
                            wsViaL3Relay = false;
                        } else if (recovered.socket != null) {
                            if (call == null || call.track(recovered.socket)) {
                                targetSocket = recovered.socket;
                                viaL3Relay = false;
                            } else {
                                closeQuietly(recovered.socket);
                            }
                        } else if (recovered.directRecovered) {
                            strictL3ActiveWithRelays = strictL3WhitelistDetected && hasUsableRelaysNow;
                        } else {
                            handleStrictL3ZeroRelaysProgress();
                        }
                    }
                } else {
                    L3RaceResult raced = raceLayer2WithFastDirectProbe(destHost, destPort,
                            wsCapableDest, isMedia, l3Protector, false, clientDeadlineMs);
                    if (raced.wsSession != null) {
                        wsSession = raced.wsSession;
                        wsViaL3Relay = raced.viaL3Relay;
                    } else if (raced.socket != null) {
                        if (call == null || call.track(raced.socket)) {
                            targetSocket = raced.socket;
                            viaL3Relay = raced.viaL3Relay;
                        } else {
                            closeQuietly(raced.socket);
                        }
                    }
                }
            }

            boolean coldWsAlreadyTried = false;
            if (targetSocket == null && wsSession == null && !strictL3ShortCircuited
                    && (!triedL3Race || !strictL3ActiveWithRelays)
                    && hasRemainingDialBudget(clientDeadlineMs)) {
                if (call != null && !unifiedTelegram) {
                    targetSocket = call.connect(destHost, destPort);
                    if (targetSocket == null && sysWideCall && !isDomesticDirectHost(destHost)
                            && isLocalMasqueReadyForSystemWide(call) && canAcceptSystemWideWorkerPair()) {
                        int mBudget = (int) Math.min(2_500L,
                                Math.max(1_000L, remainingDialBudgetMs(clientDeadlineMs, safeElapsedRealtime())));
                        Socket mSock = tryDialLocalMasqueForSystemWide(call, destHost, destPort, mBudget);
                        if (mSock != null) {
                            recordMasqueL3Failover(destHost);
                            if (call.track(mSock)) {
                                targetSocket = mSock;
                                out.write(new byte[]{0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
                                out.flush();
                                client.setSoTimeout(0);
                                mSock.setSoTimeout(0);
                                if (pipeLocalMasqueAsync(client, mSock, call, false, false, null)) {
                                    handedOff = true;
                                }
                                return;
                            }
                            closeQuietly(mSock);
                        }
                    }
                } else {
                    boolean wantProtPrewarm = sysWideCall;
                    boolean selfExcluded = (call == null);
                    boolean hasPrewarm = wsCapableDest && !overlayActive && !strictL3ActiveWithRelays
                            && normSignedDc > 0
                            && (skipRawForWs || dcRawReplied.get(dcBucket) == 0)
                            && ColgramTelegramWsBridge.hasPrewarmed(
                                    normSignedDc, isMedia, wantProtPrewarm, selfExcluded || sysWideCall);
                    if (hasPrewarm) {
                        android.net.VpnService dialVpn = (call != null) ? call.vpn : null;
                        coldWsAlreadyTried = true;
                        wsSession = (dialVpn != null)
                                ? ColgramTelegramWsBridge.dialProtected(
                                        destHost, destPort, dialVpn::protect, dialVpn::protect, isMedia,
                                        selfExcluded || sysWideCall, clientDeadlineMs)
                                : ColgramTelegramWsBridge.dial(destHost, destPort, isMedia, clientDeadlineMs);
                        if (wsSession != null && startEpoch == currentNetworkEpoch()) {
                            int wsBucket = dcBucketForSignedDc(wsSession.rawDcId != 0 ? wsSession.rawDcId : wsSession.dcId);
                            if (wsBucket == 0) wsBucket = dcBucket;
                            dcWsPreferred.set(wsBucket, 1);
                            dcBackoffUntil.set(wsBucket, 0L);
                            if (wsBucket != dcBucket) dcBackoffUntil.set(dcBucket, 0L);
                        }
                    }
                    if (wsSession == null && !skipRawForWs && hasRemainingDialBudget(clientDeadlineMs)) {
                        boolean coldRawWsRace = !coldWsAlreadyTried && wsCapableDest
                                && !overlayActive && !strictL3ActiveWithRelays
                                && dcRawReplied.get(dcBucket) == 0;
                        if (coldRawWsRace) {
                            coldWsAlreadyTried = true;
                            long wsHeadStartMs = (rawFailed < 3) ? 150L : (cellularNetwork ? 0L : 25L);
                            if (rawReplied == 0) {
                                wsHeadStartMs = 0L;
                            }
                            ColdRaceResult raced = raceColdRawAndWs(
                                    destHost, destPort, generation, dcBucket, isMedia,
                                    skipDcBackoffSleep, wsHeadStartMs, call, clientDeadlineMs);
                            targetSocket = raced.socket;
                            wsSession = raced.wsSession;
                            if (wsSession != null && startEpoch == currentNetworkEpoch()) {
                                int wsBucket = dcBucketForSignedDc(wsSession.rawDcId != 0 ? wsSession.rawDcId : wsSession.dcId);
                                if (wsBucket == 0) wsBucket = dcBucket;
                                dcWsPreferred.set(wsBucket, 1);
                                dcBackoffUntil.set(wsBucket, 0L);
                                if (wsBucket != dcBucket) dcBackoffUntil.set(dcBucket, 0L);
                            }
                        } else if (proxyHop) {
                            if (!isSessionListenerAlive(call, generation)) return;
                            targetSocket = establishConnection(destHost, destPort, call);
                        } else {
                            if (!skipDcBackoffSleep) {
                                long waitMs = dcBackoffUntil.get(dcBucket) - safeElapsedRealtime();
                                if (waitMs > 0) sleep(Math.min(waitMs, MAX_BACKOFF_SLEEP_MS));
                            }
                            if (!isSessionListenerAlive(call, generation)) return;
                            if (hasRemainingDialBudget(clientDeadlineMs)) {
                                targetSocket = connectWithBackoff(destHost, destPort, generation, false, call);
                            }
                        }
                    }
                }
            }
            if ((call == null || unifiedTelegram) && !proxyHop && !coldWsAlreadyTried && !strictL3ShortCircuited
                    && !overlayActive
                    && targetSocket == null && wsSession == null && wsCapableDest
                    && !(triedL3Race && strictL3ActiveWithRelays && !activeL3RelayLabel.isEmpty())
                    && hasRemainingDialBudget(clientDeadlineMs)) {
                android.net.VpnService dialVpn = (call != null) ? call.vpn : null;
                wsSession = (dialVpn != null)
                        ? ColgramTelegramWsBridge.dialProtected(
                                destHost, destPort, dialVpn::protect, dialVpn::protect, isMedia,
                                call == null || sysWideCall, clientDeadlineMs)
                        : ColgramTelegramWsBridge.dial(destHost, destPort, isMedia, clientDeadlineMs);
                if (wsSession != null && startEpoch == currentNetworkEpoch()) {
                    int wsBucket = dcBucketForSignedDc(wsSession.rawDcId != 0 ? wsSession.rawDcId : wsSession.dcId);
                    if (wsBucket == 0) wsBucket = dcBucket;
                    dcWsPreferred.set(wsBucket, 1);
                    dcBackoffUntil.set(wsBucket, 0L);
                    if (wsBucket != dcBucket) dcBackoffUntil.set(dcBucket, 0L);
                }
            }
            if ((call == null || unifiedTelegram) && !proxyHop && skipRawForWs && !strictL3ShortCircuited
                    && wsSession == null && targetSocket == null && !strictL3ActiveWithRelays
                    && isSessionListenerAlive(call, generation)
                    && hasRemainingDialBudget(clientDeadlineMs)) {
                if (!skipDcBackoffSleep) {
                    long waitMs = dcBackoffUntil.get(dcBucket) - safeElapsedRealtime();
                    if (waitMs > 0) sleep(Math.min(waitMs, MAX_BACKOFF_SLEEP_MS));
                }
                if (!isSessionListenerAlive(call, generation)) return;
                if (hasRemainingDialBudget(clientDeadlineMs)) {
                    targetSocket = connectWithBackoff(destHost, destPort, generation, false, call);
                }
            }
            if (call != null && call.systemWide && !unifiedTelegram && targetSocket == null && wsCapableDest && call.vpn != null) {
                // Carrier dropped raw TCP SYN to a Telegram edge/CDN IP while whole-device DPI is ON.
                // Reply SOCKS5 OK, peek firstPayload: only upgrade to protected WSS if it's real
                // non-TLS MTProto Obfuscated2 (>= 64B), never TLS/HTTPS!
                out.write(new byte[]{0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
                out.flush();
                client.setSoTimeout(0);
                byte[] peek = ColgramInitialPacketReader.readInitialPacket(client, 512, 1024, 150, 150);
                if (peek.length >= 64 && !ColgramTlsMimic.looksLikeClientHello(peek) && !strictL3ActiveWithRelays
                        && hasRemainingDialBudget(clientDeadlineMs)) {
                    final android.net.VpnService owner = call.vpn;
                    int rawDc = ColgramTelegramWsBridge.extractRawDcFromObfuscated2(peek, peek.length);
                    boolean validRawDc = ColgramTelegramWsBridge.Obfuscated2FrameSplitter.normalizeDcId(rawDc) > 0;
                    boolean mediaDc = isMedia || (validRawDc && ColgramTelegramWsBridge.isMediaDcId(rawDc));
                    wsSession = ColgramTelegramWsBridge.dialProtected(
                            destHost, destPort, owner::protect, owner::protect, mediaDc, true, clientDeadlineMs);
                    if (wsSession != null) {
                        int hdrDc = validRawDc ? rawDc
                                : (wsSession.rawDcId != 0 ? wsSession.rawDcId : (mediaDc ? -wsSession.dcId : wsSession.dcId));
                        ColgramTelegramWsBridge.Obfuscated2FrameSplitter splitter =
                                ColgramTelegramWsBridge.Obfuscated2FrameSplitter.create(peek, peek.length, hdrDc);
                        if (splitter != null) {
                            splitter.feedInitAndTailToSession(peek, peek.length, wsSession);
                            pipeOverWebSocketAfterInit(client, wsSession, splitter, call, generation);
                            handedOff = true;
                            return;
                        }
                        markNonWssEndpoint(destHost, destPort);
                        closeQuietly(wsSession);
                        wsSession = null;
                    }
                }
                closeQuietly(client);
                return;
            }
            // Layer 1 direct TCP + WSS both failed to TCP-connect -> ONLY escalate to Layer-2 L3
            // relays when strict L3 carrier SYN-blocking is actually confirmed and direct Layer-1
            // has NOT succeeded on this network epoch (never degrade working local direct bypass
            // onto slow third-party relays on a single transient cellular hiccup).
            if (targetSocket == null && wsSession == null && l3Eligible && !triedL3Race
                    && hasRemainingDialBudget(clientDeadlineMs)
                    && (!strictL3ShortCircuited || ColgramProxyManager.hasReachableRelays())
                    && shouldAttemptL3RelayCascadeInDial(
                            strictL3WhitelistDetected,
                            ColgramConfig.isAutoProxyEnabled(),
                            isDirectAlreadyWorkingOnEpoch(startEpoch),
                            hasLiveEstablishedDirectMainDcSession(),
                            proxyHop)) {
                if (!proxyHop && (call == null || unifiedTelegram) && strictL3WhitelistDetected
                        && !isDirectAlreadyWorkingOnEpoch(startEpoch)
                        && !ColgramProxyManager.hasReachableRelays() && isSessionListenerAlive(call, generation)) {
                    ColgramProxyManager.triggerImmediateL3RelayRefresh();
                    long awaitBudget = Math.min(L3_ZERO_RELAY_AWAIT_MS,
                            remainingDialBudgetMs(clientDeadlineMs, safeElapsedRealtime()));
                    if (awaitBudget > 0L) {
                        awaitL3RelayReady(awaitBudget);
                    }
                }
                boolean triedWss = false;
                if (!proxyHop && (call == null || unifiedTelegram) && shouldPreferWssOverL3Relay(wsCapableDest, null)
                        && hasRemainingDialBudget(clientDeadlineMs)) {
                    triedWss = true;
                    wsSession = dialWssViaL3RelayCascade(destHost, destPort, isMedia, l3Protector, clientDeadlineMs);
                    if (wsSession != null) wsViaL3Relay = true;
                }
                if (targetSocket == null && wsSession == null && hasRemainingDialBudget(clientDeadlineMs)) {
                    int remL3 = boundedDialTimeoutMs(clientDeadlineMs, l3RelayTimeoutMs());
                    Socket l3Sock = remL3 > 0
                            ? connectViaL3RelayCascade(destHost, destPort, remL3, l3Protector, proxyHop, clientDeadlineMs)
                            : null;
                    if (l3Sock != null) {
                        if (call == null || call.track(l3Sock)) {
                            targetSocket = l3Sock;
                            viaL3Relay = true;
                        } else {
                            closeQuietly(l3Sock);
                        }
                    }
                }
                if (!proxyHop && (call == null || unifiedTelegram)
                        && shouldFallbackToWssOverL3(wsCapableDest, triedWss, targetSocket != null || wsSession != null)
                        && hasRemainingDialBudget(clientDeadlineMs)) {
                    triedWss = true;
                    wsSession = dialWssViaL3RelayCascade(destHost, destPort, isMedia, l3Protector, clientDeadlineMs);
                    if (wsSession != null) wsViaL3Relay = true;
                }
            }
            if (call == null && targetSocket == null && wsSession == null && ColgramConfig.isAutoProxyEnabled()
                    && (!isTelegramTarget || allowTelegramL3)
                    && ColgramProxyManager.hasReachableRelays()
                    && hasRemainingDialBudget(clientDeadlineMs)) {
                // The listener is a local gateway, not a dead end. Direct dial and remap
                // alternatives both refused: hand the connection to a reachable relay front.
                // The relay is a stranger's machine, but it is the ONLY way a destination whose
                // SYN the carrier drops can be reached at all - and it is bounded to Telegram
                // destinations so ordinary traffic never routes through it.
                if (isMtProtoHost(destHost) || ColgramTelegramDcAddresses.isKnownAddress(destHost)) {
                    int chainPort = ColgramProxyManager.openRelayRouteFor(destHost, destPort);
                    int chainTimeout = boundedDialTimeoutMs(clientDeadlineMs, 3000);
                    if (chainPort > 0 && chainTimeout > 0) {
                        try {
                            Socket chained = new Socket();
                            tuneSocketBuffers(chained);
                            connectTracked(chained, new InetSocketAddress("127.0.0.1", chainPort), chainTimeout);
                            targetSocket = chained;
                            Log.i(TAG, "direct dial refused; routed " + destHost + ":" + destPort
                                    + " through relay front 127.0.0.1:" + chainPort);
                        } catch (Throwable t) {
                            Log.d(TAG, "relay front dial failed for " + destHost);
                        }
                    }
                }
            }
            if (call == null && !isCurrentListener(generation)) {
                closeQuietly(wsSession);
                return;
            }
            if (wsSession != null) {
                if (call == null) publishUpstream(generation, UPSTREAM_SOCKET);
                out.write(new byte[]{0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
                out.flush();
                client.setSoTimeout(0);
                if (call == null) relayedConnections.incrementAndGet();
                wsSession.forcePatchDc = ((call == null || call.systemWide) && !wsEdgeHost && signedDc != 0);
                wsSession.requestedDestHost = destHost;
                wsSession.requestedDestPort = destPort;
                wsSession.requestedProxyHop = proxyHop;
                wsSession.requestedStartEpoch = startEpoch;
                pipeOverWebSocket(client, wsSession, call, generation, wsViaL3Relay);
                handedOff = true;
                return;
            }
            if (targetSocket == null) {
                if (call == null && !proxyHop) {
                    if (wsCapableDest && !strictL3ShortCircuited) triggerL3WhitelistProbeAsync();
                    if (strictL3WhitelistDetected && (wsCapableDest || isTelegramTarget)) {
                        handleStrictL3ZeroRelaysProgress();
                    }
                    // Pace dead-endpoint rejects under L3 whitelists or thermal/background pressure so
                    // background tgnet probes don't spin radio/CPU while working WSS/L3 relays stay fast.
                    long paceMs = REJECT_RETRY_DELAY_MS;
                    boolean eco = !ColgramUiBridge.isForegroundOrLaunching()
                            || ColgramPowerGuard.isThermalThrottled(appContext);
                    if (strictL3ShortCircuited) {
                        long targetPaceMs = eco ? L3_ZERO_RELAY_PACE_BG_MS : L3_ZERO_RELAY_PACE_FG_MS;
                        paceMs = Math.max(0L, targetPaceMs - strictL3AwaitSpentMs);
                    } else if (strictL3WhitelistDetected && wsCapableDest) {
                        paceMs = Math.max(REJECT_RETRY_DELAY_MS, eco ? 600L : 250L);
                    }
                    if (!strictL3ShortCircuited && isNonWssEndpoint(destHost, destPort)) {
                        paceMs = Math.max(paceMs, eco ? 1_500L : 750L);
                    }
                    if (!strictL3ShortCircuited && isL3SearchExhausted()) {
                        paceMs = Math.max(paceMs, eco ? L3_ZERO_RELAY_PACE_BG_MS : L3_ZERO_RELAY_PACE_FG_MS);
                    }
                    if (strictL3ShortCircuited) {
                        sleepInterruptibleByL3Ready(paceMs);
                    } else {
                        sleep(paceMs);
                    }
                }
                // Per-retry noise from tgnet hammering the listener; a Log.w here floods
                // logcat a hundred lines a second on a network where the DCs refuse TCP.
                safeLogD("Failed to connect to target: " + destHost + ":" + destPort);
                out.write(new byte[]{0x05, 0x04, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
                out.flush();
                closeQuietly(client);
                return;
            }

            if (call != null && call.systemWide && !canAcceptSystemWideWorkerPair()) {
                safeLogW("system-wide worker pool saturated; rejecting SOCKS5 before 05 00 OK for "
                        + destHost + ":" + destPort);
                out.write(new byte[]{0x05, 0x04, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
                out.flush();
                call.untrackUpstream(targetSocket);
                closeQuietly(targetSocket);
                targetSocket = null;
                closeQuietly(client);
                return;
            }

            // SOCKS5 success reply
            out.write(new byte[]{0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
            out.flush();

            client.setSoTimeout(0);
            targetSocket.setSoTimeout(0);

            // 4. Pipe traffic: transparent end-to-end stream for Layer-2 L3 relay, or adaptive desync for Layer 1
            if (call == null) relayedConnections.incrementAndGet();
            if (viaL3Relay) {
                boolean tgRelayTarget = !proxyHop && (call == null || call.systemWide) && isTelegramDcIp(destHost);
                pipeViaL3Relay(client, targetSocket, call, generation, null, 0,
                        tgRelayTarget,
                        tgRelayTarget && !isMedia,
                        destHost, destPort);
            } else {
                if (catalogSlotHeld) {
                    PENDING_CATALOG_SLOT.set(Boolean.TRUE);
                }
                try {
                    pipeWithAdvancedDesync(client, targetSocket, call, generation,
                            !proxyHop && (call == null || call.systemWide) && ColgramTelegramDcAddresses.isKnownAddress(destHost),
                            destHost, destPort, isMedia, startEpoch, proxyHop);
                    if (catalogSlotHeld && PENDING_CATALOG_SLOT.get() == null) {
                        catalogSlotHeld = false;
                    }
                } finally {
                    PENDING_CATALOG_SLOT.remove();
                }
            }
            handedOff = true;

        } catch (Throwable e) {
            // A liveness probe sends a greeting and closes without a request, so the EOF
                // that follows is that probe and not a failed connection. Naming it a handshake failure
                // put a permanent red herring in the log for a check that is expected to behave this
                // way; the real outcomes are logged where they happen, per address.
                if (e instanceof java.io.EOFException) {
                    safeLogD("socks probe closed before a request; expected for a liveness check");
                } else {
                    safeLogD("SOCKS5 session failed: " + e.getMessage());
                }
        } finally {
            if (nonMainHandshakeSlotHeld) {
                NON_MAIN_HANDSHAKE_SLOTS.release();
            }
            if (bulkMediaSlotHeld) {
                BULK_MEDIA_DIAL_SLOTS.release();
            }
            if (sysNonTgSlotHeld) {
                SYSTEM_WIDE_NON_TG_HANDSHAKE_SLOTS.release();
            }
            if (sysPerHostSlotKey != null) {
                releaseSystemWideHostDialSlot(sysPerHostSlotKey);
            }
            if (catalogSlotHeld) {
                releaseCatalogBypassSlot();
            }
            if (!handedOff) {
                closeQuietly(wsSession);
                closeQuietly(client);
                closeQuietly(targetSocket);
                if (call != null) call.done(client, targetSocket);
            }
        }
    }

    private static final java.util.concurrent.ScheduledExecutorService SPEC_CLEANUP_SCHEDULER =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "colgram-spec-ws-cleanup");
                t.setDaemon(true);
                return t;
            });

    private static final java.util.Map<Socket, java.util.concurrent.CompletableFuture<ColgramTelegramWsBridge.WsSession>> speculativeWsByRawSocket =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    private static final java.util.Map<java.util.concurrent.CompletableFuture<?>, java.util.concurrent.atomic.AtomicBoolean> SPECULATIVE_CANCEL_BY_FUTURE =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    static void registerSpeculativeCancelFlag(
            java.util.concurrent.CompletableFuture<?> fut,
            java.util.concurrent.atomic.AtomicBoolean cancelled) {
        if (fut != null && cancelled != null) {
            SPECULATIVE_CANCEL_BY_FUTURE.put(fut, cancelled);
        }
    }

    static boolean looksLikeTlsPrefixOrClientHello(byte[] data) {
        if (data == null || data.length == 0) return false;
        if (ColgramTlsMimic.looksLikeClientHello(data)) return true;
        return (data[0] & 0xFF) == 0x16 && (data.length == 1 || (data[1] & 0xFF) == 0x03);
    }

    private static void discardSpeculativeWsFuture(
            java.util.concurrent.CompletableFuture<ColgramTelegramWsBridge.WsSession> fut) {
        if (fut == null) return;
        java.util.concurrent.atomic.AtomicBoolean cancelFlag = SPECULATIVE_CANCEL_BY_FUTURE.remove(fut);
        if (cancelFlag != null) {
            cancelFlag.set(true);
        }
        fut.whenComplete((sess, err) -> {
            if (sess != null) closeQuietly(sess);
        });
        fut.cancel(true);
    }

    private static final class ColdRaceResult {
        final Socket socket;
        final ColgramTelegramWsBridge.WsSession wsSession;

        ColdRaceResult(Socket socket, ColgramTelegramWsBridge.WsSession wsSession) {
            this.socket = socket;
            this.wsSession = wsSession;
        }
    }

    /**
     * Races Layer-1 direct TCP desync against official Telegram WSS edges on a cold DC bucket.
     * Never lets a bare TCP SYN-ACK cancel an in-flight WSS handshake before a real MTProto reply
     * arrives: if raw TCP connects while raw MTProto is still unverified, the WSS handshake keeps
     * completing in {@code speculativeWsByRawSocket} for zero-wait handoff if raw stays silent.
     */
    private static ColdRaceResult raceColdRawAndWs(final String destHost, final int destPort,
                                                   final long generation, final int dcBucket,
                                                   final boolean isMedia, final boolean skipBackoff,
                                                   final long wsHeadStartMs, final CallListener call) {
        return raceColdRawAndWs(destHost, destPort, generation, dcBucket, isMedia, skipBackoff, wsHeadStartMs, call, 0L);
    }

    private static ColdRaceResult raceColdRawAndWs(final String destHost, final int destPort,
                                                   final long generation, final int dcBucket,
                                                   final boolean isMedia, final boolean skipBackoff,
                                                   final long wsHeadStartMs, final CallListener call,
                                                   final long wallDeadlineMs) {
        final Object gate = new Object();
        final boolean[] decided = new boolean[1];
        final boolean[] rawOnlyUnverified = new boolean[1];
        final Socket[] rawWinner = new Socket[1];
        final ColgramTelegramWsBridge.WsSession[] wsWinner = new ColgramTelegramWsBridge.WsSession[1];
        final java.util.concurrent.CompletableFuture<ColgramTelegramWsBridge.WsSession> specWsFuture =
                new java.util.concurrent.CompletableFuture<>();
        final java.util.concurrent.atomic.AtomicBoolean specWsClaimed =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicBoolean wsFinished =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicInteger remaining = new java.util.concurrent.atomic.AtomicInteger(2);
        final boolean rawPreviouslyReplied = dcRawReplied.get(dcBucket) > 0;
        if (cellularNetwork && ColgramTelegramDcAddresses.isKnownAddress(destHost)) {
            triggerL3WhitelistProbeAsync();
        }

        boolean rawSubmitted = executeDialRace(() -> {
            Socket candidate = null;
            try {
                if (!skipBackoff) {
                    long waitMs = dcBackoffUntil.get(dcBucket) - safeElapsedRealtime();
                    if (waitMs > 0) sleep(Math.min(waitMs, MAX_BACKOFF_SLEEP_MS));
                }
                if (!isSessionListenerAlive(call, generation)) return;
                synchronized (gate) {
                    if (decided[0]) return;
                }
                candidate = connectWithBackoff(destHost, destPort, generation, true, call);
                if (candidate != null && !rawPreviouslyReplied) {
                    long graceMs = dcRawFailed.get(dcBucket) == 0 ? 60L : 150L;
                    long wsGraceDeadline = System.nanoTime()
                            + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(graceMs);
                    synchronized (gate) {
                        while (!decided[0] && !wsFinished.get() && isSessionListenerAlive(call, generation)) {
                            long waitMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                                    wsGraceDeadline - System.nanoTime());
                            if (waitMs <= 0L) break;
                            try {
                                gate.wait(waitMs);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                    }
                }
                synchronized (gate) {
                    if (!decided[0] && candidate != null && isSessionListenerAlive(call, generation)) {
                        decided[0] = true;
                        rawOnlyUnverified[0] = !rawPreviouslyReplied;
                        rawWinner[0] = candidate;
                        if (rawOnlyUnverified[0]) {
                            speculativeWsByRawSocket.put(candidate, specWsFuture);
                        }
                        candidate = null;
                        gate.notifyAll();
                        latch.countDown();
                    }
                }
            } finally {
                if (candidate != null) {
                    if (call != null) call.untrackUpstream(candidate);
                    closeQuietly(candidate);
                }
                if (remaining.decrementAndGet() == 0) {
                    latch.countDown();
                }
            }
        });
        if (!rawSubmitted && remaining.decrementAndGet() == 0) {
            latch.countDown();
        }

        boolean wsSubmitted = executeDialRace(() -> {
            ColgramTelegramWsBridge.WsSession candidateWs = null;
            try {
                if (wsHeadStartMs > 0L) {
                    synchronized (gate) {
                        if (!decided[0]) {
                            try {
                                gate.wait(wsHeadStartMs);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                specWsFuture.complete(null);
                                return;
                            }
                        }
                        if (decided[0] && !rawOnlyUnverified[0]) {
                            specWsFuture.complete(null);
                            return;
                        }
                    }
                }
                if (!isSessionListenerAlive(call, generation) || specWsFuture.isCancelled()) {
                    specWsFuture.complete(null);
                    return;
                }
                synchronized (gate) {
                    if (decided[0] && !rawOnlyUnverified[0]) {
                        specWsFuture.complete(null);
                        return;
                    }
                }
                android.net.VpnService dialVpn = (call != null && call.vpn != null) ? call.vpn : null;
                candidateWs = (dialVpn != null)
                        ? ColgramTelegramWsBridge.dialProtected(
                                destHost, destPort, dialVpn::protect, dialVpn::protect, isMedia,
                                call == null || (call != null && call.systemWide), wallDeadlineMs)
                        : ColgramTelegramWsBridge.dial(destHost, destPort, isMedia, wallDeadlineMs);
                synchronized (gate) {
                    if (!decided[0] && candidateWs != null && isSessionListenerAlive(call, generation)) {
                        decided[0] = true;
                        wsWinner[0] = candidateWs;
                        candidateWs = null;
                        specWsClaimed.set(true);
                        specWsFuture.complete(null);
                        gate.notifyAll();
                        latch.countDown();
                        return;
                    }
                }
                if (candidateWs != null && rawOnlyUnverified[0] && !specWsFuture.isCancelled()
                        && isSessionListenerAlive(call, generation)
                        && specWsFuture.complete(candidateWs)) {
                    final ColgramTelegramWsBridge.WsSession specOwned = candidateWs;
                    candidateWs = null;
                    try {
                        SPEC_CLEANUP_SCHEDULER.schedule(() -> {
                            Socket rawRef = rawWinner[0];
                            if (rawRef != null && speculativeWsByRawSocket.remove(rawRef) == specWsFuture) {
                                closeQuietly(specOwned);
                            }
                        }, 6_000L, java.util.concurrent.TimeUnit.MILLISECONDS);
                    } catch (Throwable rejected) {
                        Socket rawRef = rawWinner[0];
                        if (rawRef != null) {
                            speculativeWsByRawSocket.remove(rawRef, specWsFuture);
                        }
                        closeQuietly(specOwned);
                    }
                } else {
                    specWsFuture.complete(null);
                }
            } finally {
                closeQuietly(candidateWs);
                if (!specWsFuture.isDone()) {
                    specWsFuture.complete(null);
                }
                wsFinished.set(true);
                synchronized (gate) {
                    gate.notifyAll();
                }
                if (remaining.decrementAndGet() == 0) {
                    latch.countDown();
                }
            }
        });
        if (!wsSubmitted) {
            specWsFuture.complete(null);
            wsFinished.set(true);
            synchronized (gate) {
                gate.notifyAll();
            }
            if (remaining.decrementAndGet() == 0) {
                latch.countDown();
            }
        }

        if (!rawSubmitted && !wsSubmitted) {
            if (!skipBackoff) {
                long waitMs = dcBackoffUntil.get(dcBucket) - safeElapsedRealtime();
                if (waitMs > 0) sleep(Math.min(waitMs, MAX_BACKOFF_SLEEP_MS));
            }
            if (!isSessionListenerAlive(call, generation)) return new ColdRaceResult(null, null);
            return new ColdRaceResult(connectWithBackoff(destHost, destPort, generation, false, call), null);
        }

        long raceBudgetMs = cellularNetwork ? 4_000L : 3_200L;
        if (wallDeadlineMs > 0L) {
            raceBudgetMs = Math.min(raceBudgetMs, remainingDialBudgetMs(wallDeadlineMs, safeElapsedRealtime()));
        }
        if (raceBudgetMs <= 0L) {
            synchronized (gate) {
                decided[0] = true;
                gate.notifyAll();
                return new ColdRaceResult(rawWinner[0], wsWinner[0]);
            }
        }
        try {
            if (cellularNetwork) {
                long raceStartMs = safeElapsedRealtime();
                long firstPhaseMs = Math.min(raceBudgetMs, 1_100L);
                if (!latch.await(firstPhaseMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    while (true) {
                        long elapsed = Math.max(0L, safeElapsedRealtime() - raceStartMs);
                        boolean abortForStrictL3;
                        synchronized (gate) {
                            abortForStrictL3 = !decided[0] && strictL3WhitelistDetected;
                        }
                        if (abortForStrictL3) {
                            boolean relaysReady = false;
                            try {
                                relaysReady = !ColgramProxyManager.getReachableRelays().isEmpty();
                            } catch (Throwable ignored) {}
                            if (relaysReady || elapsed >= 1_350L) {
                                break;
                            }
                        }
                        long rem = raceBudgetMs - elapsed;
                        if (rem <= 0L) break;
                        if (latch.await(Math.min(250L, rem), java.util.concurrent.TimeUnit.MILLISECONDS)) {
                            break;
                        }
                    }
                }
            } else {
                latch.await(raceBudgetMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        ColdRaceResult res;
        synchronized (gate) {
            decided[0] = true;
            gate.notifyAll();
            res = new ColdRaceResult(rawWinner[0], wsWinner[0]);
        }
        if (res.socket == null && res.wsSession == null
                && ColgramTelegramDcAddresses.isKnownAddress(destHost)) {
            publishUpstream(generation, UPSTREAM_NO_SOCKET);
            if (cellularNetwork) {
                triggerL3WhitelistProbeAsync();
            }
        }
        return res;
    }

    private static ColdRaceResult raceColdRawAndWs(final String destHost, final int destPort,
                                                   final long generation, final int dcBucket,
                                                   final boolean isMedia, final boolean skipBackoff,
                                                   final long wsHeadStartMs) {
        return raceColdRawAndWs(destHost, destPort, generation, dcBucket, isMedia, skipBackoff, wsHeadStartMs, null);
    }

    static volatile boolean skipListenerCheckForTest = false;

    private static boolean isCurrentListener(long generation) {
        return (bound && generation == listenerGeneration) || skipListenerCheckForTest;
    }

    private static boolean isSessionListenerAlive(CallListener call, long generation) {
        return call != null ? (!call.closed && call.vpn != null) : isCurrentListener(generation);
    }

    private static synchronized void publishUpstream(long generation, int state) {
        if (isCurrentListener(generation)) upstreamState = state;
    }

    static final long[] BG_DIAL_BACKOFF_STEPS_MS = {2_000L, 5_000L, 10_000L, 15_000L};
    private static final java.util.Map<String, Integer> bgDialFailStreak =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<String, Long> bgDialNextAllowedAt =
            new java.util.concurrent.ConcurrentHashMap<>();

    static boolean isBlockedLoopbackTarget(String host, int port) {
        if (host == null || host.isEmpty()) return true;
        String h = host.trim().toLowerCase(java.util.Locale.US);
        if (h.equals("localhost") || h.equals("127.0.0.1") || h.startsWith("127.")
                || h.equals("::1") || h.equals("0:0:0:0:0:0:0:1")
                || h.equals("0.0.0.0") || h.equals("::") || h.equals("0:0:0:0:0:0:0:0")) {
            return true;
        }
        if (port == activePort || port == LOCAL_PORT || ColgramLocalTcpFront.isActiveFrontPort(port)) {
            if (isLoopbackOrPrivateTarget(h)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSilentEndpointActive(String endpoint) {
        Long until = silentEndpoints.get(endpoint);
        if (until == null) return false;
        if (safeElapsedRealtime() >= until) {
            silentEndpoints.remove(endpoint, until);
            return false;
        }
        return true;
    }

    private static final long NON_WSS_ENDPOINT_TTL_MS = 5 * 60_000L;
    private static final int MAX_NON_WSS_ENDPOINTS = 256;
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> nonWssEndpoints =
            new java.util.concurrent.ConcurrentHashMap<>();

    // CG39 RC1: Circuit-breaker for non-WSS endpoints that accept TCP and immediately RST / 0-byte close
    // (e.g. 194.221.250.50:443 Google DNS TXT temp DC IP). After 3 consecutive 0-byte closes within 15s,
    // fast-reject with SOCKS5 0x04 (500ms pace, zero MASQUE dial, zero L3_RELAY_CASCADE_OK spam) for 120s!
    static final int SILENT_NON_WSS_FAIL_THRESHOLD = 3;
    static final long SILENT_NON_WSS_WINDOW_MS = 15_000L;
    static final long SILENT_NON_WSS_TRIP_TTL_MS = 120_000L;
    static final long SILENT_NON_WSS_REJECT_PACE_MS = 500L;
    private static final class SilentNonWssState {
        long windowStartMs;
        int strikes;
        long trippedUntilMs;
    }
    private static final java.util.concurrent.ConcurrentHashMap<String, SilentNonWssState> silentNonWssEndpoints =
            new java.util.concurrent.ConcurrentHashMap<>();

    static boolean isNonWssEndpoint(String host, int port) {
        if (host == null || host.isEmpty() || port <= 0) return false;
        String key = host.toLowerCase(java.util.Locale.US) + ":" + port;
        Long until = nonWssEndpoints.get(key);
        if (until == null) return false;
        if (safeElapsedRealtime() >= until) {
            nonWssEndpoints.remove(key, until);
            return false;
        }
        return true;
    }

    static void markNonWssEndpoint(String host, int port) {
        if (host == null || host.isEmpty() || port <= 0) return;
        String key = host.toLowerCase(java.util.Locale.US) + ":" + port;
        if (nonWssEndpoints.size() >= MAX_NON_WSS_ENDPOINTS) {
            long now = safeElapsedRealtime();
            nonWssEndpoints.entrySet().removeIf(e -> e.getValue() == null || now >= e.getValue());
            if (nonWssEndpoints.size() >= MAX_NON_WSS_ENDPOINTS) {
                nonWssEndpoints.clear();
            }
        }
        nonWssEndpoints.put(key, safeElapsedRealtime() + NON_WSS_ENDPOINT_TTL_MS);
    }

    static boolean recordSilentNonWssEndpointFailure(String host, int port) {
        return recordSilentNonWssEndpointFailureAt(host, port, safeElapsedRealtime());
    }

    static boolean recordSilentNonWssEndpointFailureAt(String host, int port, long nowMs) {
        if (host == null || host.isEmpty() || port <= 0 || isCoreProductionMtprotoDcIp(host)) return false;
        String key = host.toLowerCase(java.util.Locale.US) + ":" + port;
        if (silentNonWssEndpoints.size() >= MAX_NON_WSS_ENDPOINTS) {
            silentNonWssEndpoints.entrySet().removeIf(e -> {
                SilentNonWssState st = e.getValue();
                if (st == null) return true;
                synchronized (st) {
                    return st.trippedUntilMs <= nowMs
                            && (st.windowStartMs == 0L || (nowMs - st.windowStartMs) > SILENT_NON_WSS_WINDOW_MS);
                }
            });
            if (silentNonWssEndpoints.size() >= MAX_NON_WSS_ENDPOINTS) {
                silentNonWssEndpoints.clear();
            }
        }
        SilentNonWssState st = silentNonWssEndpoints.computeIfAbsent(key, k -> new SilentNonWssState());
        boolean newlyTripped = false;
        boolean tripped;
        synchronized (st) {
            if (st.trippedUntilMs > nowMs) {
                return true;
            }
            if (st.windowStartMs == 0L || nowMs < st.windowStartMs
                    || (nowMs - st.windowStartMs) > SILENT_NON_WSS_WINDOW_MS) {
                st.windowStartMs = nowMs;
                st.strikes = 1;
            } else {
                st.strikes++;
            }
            if (st.strikes >= SILENT_NON_WSS_FAIL_THRESHOLD) {
                st.trippedUntilMs = nowMs + SILENT_NON_WSS_TRIP_TTL_MS;
                st.strikes = 0;
                st.windowStartMs = 0L;
                newlyTripped = true;
            }
            tripped = st.trippedUntilMs > nowMs;
        }
        if (newlyTripped) {
            safeLogW("SILENT_NON_WSS_CIRCUIT_OPEN endpoint=" + key + " ttlMs=" + SILENT_NON_WSS_TRIP_TTL_MS);
        }
        return tripped;
    }

    static boolean isSilentNonWssEndpointTripped(String host, int port) {
        return isSilentNonWssEndpointTrippedAt(host, port, safeElapsedRealtime());
    }

    static boolean isSilentNonWssEndpointTrippedAt(String host, int port, long nowMs) {
        if (host == null || host.isEmpty() || port <= 0 || isCoreProductionMtprotoDcIp(host)) return false;
        String key = host.toLowerCase(java.util.Locale.US) + ":" + port;
        SilentNonWssState st = silentNonWssEndpoints.get(key);
        if (st == null) return false;
        synchronized (st) {
            if (st.trippedUntilMs > nowMs) return true;
            if (st.trippedUntilMs > 0L) {
                st.trippedUntilMs = 0L;
                st.strikes = 0;
                st.windowStartMs = 0L;
            }
            return false;
        }
    }

    static void clearSilentNonWssEndpoint(String host, int port) {
        if (host == null || host.isEmpty() || port <= 0) return;
        silentNonWssEndpoints.remove(host.toLowerCase(java.util.Locale.US) + ":" + port);
    }

    static void clearNonWssEndpointsForTest() {
        nonWssEndpoints.clear();
        silentNonWssEndpoints.clear();
        resetLoopbackBridgeFailStreak();
    }

    private static final ThreadLocal<CallListener> CURRENT_DIAL_CALL = new ThreadLocal<>();

    private static Socket connectWithBackoff(String host, int port, long generation,
                                             boolean deferFailureUpstream, CallListener call) {
        rawBackoffDialCallsForTest.incrementAndGet();
        if (port < 1 || port > 65535) return null;
        String endpoint = host.toLowerCase(java.util.Locale.US) + ":" + port;
        if (!isOverlayVpnActive() && isSilentEndpointActive(endpoint)
                && ColgramTelegramWsBridge.supports(host, port)
                && !isNonWssEndpoint(host, port)) {
            return null;
        }
        boolean v2CallDial = call != null && !call.systemWide && isNetPulseV2();
        if (v2CallDial) {
            long v2BlockedUntil = v2CallNextAllowedAt.getOrDefault(endpoint, 0L);
            if (safeElapsedRealtime() < v2BlockedUntil) {
                return null;
            }
        }
        boolean inBackground = !(call != null && call.systemWide) && !ColgramUiBridge.isForegroundOrLaunching();
        if (inBackground) {
            long blockedUntil = bgDialNextAllowedAt.getOrDefault(endpoint, 0L);
            if (safeElapsedRealtime() < blockedUntil) {
                return null;
            }
        } else if (!bgDialNextAllowedAt.isEmpty()) {
            bgDialFailStreak.remove(endpoint);
            bgDialNextAllowedAt.remove(endpoint);
        }
        long now = SystemClock.elapsedRealtime();
        ColgramConnectFailureBackoff.Decision decision = connectFailures.acquire(endpoint, now);
        if (!decision.granted()) {
            // Concurrency and cooldown are different failures and used to look identical here, so
            // tgnet's ordinary retry burst charged itself a failure per retry and grew the cooldown
            // on an endpoint that had only failed once - or on one that had never been reached.
            Log.d(TAG, decision.coalesced()
                    ? "coalesced duplicate dial for " + endpoint
                    : "skipping direct TCP dial during endpoint cooldown: " + endpoint);
            return null;
        }
        long ticket = decision.ticket();
        final long startEpoch = currentNetworkEpoch();
        InetSocketAddress primary = resolveBypassEndpoint(host, port);
        if (primary == null) {
            connectFailures.release(endpoint, ticket);
            return null;
        }
        boolean telegram = ColgramTelegramDcAddresses.isKnownAddress(host);
        boolean reserveForTelegram = (call == null) || telegram;
        boolean nonTgAcquired = false;
        try {
            if (!reserveForTelegram) {
                if (!NON_TG_DIAL_GROUPS.tryAcquire(250, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    connectFailures.release(endpoint, ticket);
                    return null;
                }
                nonTgAcquired = true;
            }
            if (!DIAL_GROUPS.tryAcquire(250, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                if (nonTgAcquired) NON_TG_DIAL_GROUPS.release();
                connectFailures.release(endpoint, ticket);
                return null;
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if (nonTgAcquired) NON_TG_DIAL_GROUPS.release();
            connectFailures.release(endpoint, ticket);
            return null;
        }
        Socket socket;
        if (telegram && call == null) publishUpstream(generation, UPSTREAM_DIAL);
        CallListener prevCall = CURRENT_DIAL_CALL.get();
        if (call != null) CURRENT_DIAL_CALL.set(call);
        try {
            socket = establishConnection(host, port, primary);
        } finally {
            if (call != null) {
                if (prevCall != null) CURRENT_DIAL_CALL.set(prevCall);
                else CURRENT_DIAL_CALL.remove();
            }
            DIAL_GROUPS.release();
            if (nonTgAcquired) NON_TG_DIAL_GROUPS.release();
        }
        if (socket != null && call != null && !call.track(socket)) {
            closeQuietly(socket);
            socket = null;
        }
        if (startEpoch != currentNetworkEpoch()) {
            if (call != null) call.untrackUpstream(socket);
            closeQuietly(socket);
            connectFailures.release(endpoint, ticket);
            return null;
        }
        if (telegram && call == null) {
            if (socket != null) {
                publishUpstream(generation, UPSTREAM_SOCKET);
            } else if (!deferFailureUpstream) {
                publishUpstream(generation, UPSTREAM_NO_SOCKET);
                if (cellularNetwork) {
                    triggerL3WhitelistProbeAsync();
                }
            }
        }
        if (socket == null) {
            if (telegram) dcRawFailed.incrementAndGet(dcBucketFor(host));
            if (inBackground) {
                if (bgDialFailStreak.size() >= MAX_TRACKED_MAP_ENTRIES) {
                    bgDialFailStreak.clear();
                    bgDialNextAllowedAt.clear();
                }
                int streak = bgDialFailStreak.merge(endpoint, 1, Integer::sum);
                long step = BG_DIAL_BACKOFF_STEPS_MS[Math.min(streak - 1, BG_DIAL_BACKOFF_STEPS_MS.length - 1)];
                bgDialNextAllowedAt.put(endpoint, safeElapsedRealtime() + step);
            }
            long finishNow = SystemClock.elapsedRealtime();
            long delay = connectFailures.finish(endpoint, ticket, false, finishNow);
            if (v2CallDial) {
                long v2Now = safeElapsedRealtime();
                synchronized (v2CallFailStreak) {
                    Long prevUntil = v2CallNextAllowedAt.get(endpoint);
                    // Bump at most once per cooldown window so concurrent dials don't jump straight to 60s.
                    if (prevUntil == null || v2Now >= prevUntil) {
                        if (v2CallFailStreak.size() >= MAX_TRACKED_MAP_ENTRIES) {
                            v2CallFailStreak.clear();
                            v2CallNextAllowedAt.clear();
                        }
                        int streak = v2CallFailStreak.merge(endpoint, 1, Integer::sum);
                        long step = V2_CALL_DEAD_DC_BACKOFF_MS[Math.min(streak - 1, V2_CALL_DEAD_DC_BACKOFF_MS.length - 1)];
                        v2CallNextAllowedAt.put(endpoint, v2Now + step);
                        delay = Math.max(delay, step);
                    }
                }
            }
            if (delay > 0L) {
                if (dialFailLastLogAt.size() >= MAX_TRACKED_MAP_ENTRIES) {
                    dialFailLastLogAt.clear();
                }
                Long prevLogAt = dialFailLastLogAt.get(endpoint);
                if (prevLogAt == null || finishNow < prevLogAt || (finishNow - prevLogAt) >= DIAL_FAIL_LOG_INTERVAL_MS) {
                    dialFailLastLogAt.put(endpoint, finishNow);
                    Log.i(TAG, "direct TCP dial failed for " + endpoint + "; retry in " + delay + "ms");
                }
            }
        } else {
            bgDialFailStreak.remove(endpoint);
            bgDialNextAllowedAt.remove(endpoint);
            dialFailLastLogAt.remove(endpoint);
            synchronized (v2CallFailStreak) {
                v2CallFailStreak.remove(endpoint);
                v2CallNextAllowedAt.remove(endpoint);
            }
            connectFailures.finish(endpoint, ticket, true, SystemClock.elapsedRealtime());
        }
        return socket;
    }

    private static Socket connectWithBackoff(String host, int port, long generation) {
        return connectWithBackoff(host, port, generation, false, null);
    }

    private static Socket connectWithBackoff(String host, int port, long generation,
                                             boolean deferFailureUpstream) {
        return connectWithBackoff(host, port, generation, deferFailureUpstream, null);
    }

    /**
     * CG43 Long-Uptime Degradation Hygiene: scrubs expired penalty/backoff/endpoint maps,
     * decays sticky strategy/raw-MTProto failure counters that slowly demote fast routes
     * over hours of uptime, cleans dead orphan sessions, and periodically probes direct
     * Layer-1 WSS re-promotion when stuck in strict-L3 mode (non-destructive, zero flap).
     */
    public static int performPeriodicUptimeHygiene() {
        if (isNetPulseV2() && !hasActiveCallOrSystemDpiListener()) return 0;
        return performPeriodicUptimeHygieneAt(safeElapsedRealtime(), true);
    }

    static int performPeriodicUptimeHygieneAt(long nowMs, boolean allowDirectRepromoteProbe) {
        int cleaned = 0;
        for (ActiveSession s : ACTIVE_SESSIONS) {
            if (s != null && (s.client == null || s.client.isClosed())) {
                if (s.closeNow() || ACTIVE_SESSIONS.remove(s)) {
                    cleaned++;
                }
            }
        }
        for (java.util.Map.Entry<String, Long> e : silentEndpoints.entrySet()) {
            Long until = e.getValue();
            if (until == null || nowMs >= until) {
                if (silentEndpoints.remove(e.getKey(), until)) {
                    silentEndpointCounts.remove(e.getKey());
                    cleaned++;
                }
            }
        }
        for (String key : silentEndpointCounts.keySet()) {
            if (!silentEndpoints.containsKey(key)) {
                if (silentEndpointCounts.remove(key) != null) cleaned++;
            }
        }
        for (java.util.Map.Entry<String, Long> e : l3RelayPenaltyUntil.entrySet()) {
            Long until = e.getValue();
            if (until == null || nowMs >= until) {
                if (l3RelayPenaltyUntil.remove(e.getKey(), until)) cleaned++;
            }
        }
        for (java.util.Map.Entry<String, Long> e : l3RelayFailWindowStartMs.entrySet()) {
            Long started = e.getValue();
            if (started == null || nowMs < started || (nowMs - started) >= L3_RELAY_FAIL_WINDOW_TTL_MS) {
                if (l3RelayFailWindowStartMs.remove(e.getKey(), started)) cleaned++;
            }
        }
        for (java.util.Map.Entry<String, Long> e : nonWssEndpoints.entrySet()) {
            Long until = e.getValue();
            if (until == null || nowMs >= until) {
                if (nonWssEndpoints.remove(e.getKey(), until)) cleaned++;
            }
        }
        for (java.util.Map.Entry<String, SilentNonWssState> e : silentNonWssEndpoints.entrySet()) {
            SilentNonWssState st = e.getValue();
            boolean expired = (st == null);
            if (st != null) {
                synchronized (st) {
                    expired = st.trippedUntilMs <= nowMs
                            && (st.windowStartMs == 0L || nowMs < st.windowStartMs
                                    || (nowMs - st.windowStartMs) > SILENT_NON_WSS_WINDOW_MS);
                }
            }
            if (expired && silentNonWssEndpoints.remove(e.getKey(), st)) {
                cleaned++;
            }
        }
        for (java.util.Map.Entry<String, SniHintEntry> e : ipToSniHint.entrySet()) {
            SniHintEntry hint = e.getValue();
            if (hint == null || nowMs >= hint.expiresAtMs) {
                if (ipToSniHint.remove(e.getKey(), hint)) cleaned++;
            }
        }
        for (java.util.Map.Entry<String, Long> e : bgDialNextAllowedAt.entrySet()) {
            Long until = e.getValue();
            if (until == null || nowMs >= until) {
                if (bgDialNextAllowedAt.remove(e.getKey(), until)) {
                    bgDialFailStreak.remove(e.getKey());
                    cleaned++;
                }
            }
        }
        for (java.util.Map.Entry<String, HostStrategyState> e : hostStrategies.entrySet()) {
            HostStrategyState st = e.getValue();
            if (st == null || (!st.confirmed && st.updatedAtMs > 0L && nowMs >= st.updatedAtMs
                    && (nowMs - st.updatedAtMs) > HOST_STRATEGY_STALE_UNCONFIRMED_TTL_MS)) {
                if (hostStrategies.remove(e.getKey(), st)) cleaned++;
            }
        }
        long lastSilentRaw = lastL3RawMtprotoSilentAtMs;
        if (l3RawMtprotoSilentStreak.get() > 0
                && (lastSilentRaw <= 0L || nowMs < lastSilentRaw
                        || (nowMs - lastSilentRaw) >= L3_RAW_SILENT_STREAK_DECAY_MS)) {
            l3RawMtprotoSilentStreak.set(0);
            lastL3RawMtprotoSilentAtMs = 0L;
            cleaned++;
        }
        synchronized (ColgramDpiBypass.class) {
            for (int i = 0; i < strategyFails.length; i++) {
                if (strategyFails[i] > 0) {
                    strategyFails[i] = strategyFails[i] / 2;
                    cleaned++;
                }
            }
        }
        if (allowDirectRepromoteProbe && shouldScheduleStrictL3DirectRepromoteAt(nowMs)) {
            scheduleStrictL3DirectRepromoteProbeAsync(nowMs);
        }
        return cleaned;
    }

    static boolean shouldScheduleStrictL3DirectRepromoteAt(long nowMs) {
        if (!strictL3WhitelistDetected || isOverlayVpnActive() || stoppedExplicitly) return false;
        long last = Math.max(lastStrictL3RepromoteProbeAtMs, strictL3LastDirectProbeAtMs);
        return last <= 0L || nowMs < last || (nowMs - last) >= STRICT_L3_DIRECT_REPROMOTE_INTERVAL_MS;
    }

    private static void scheduleStrictL3DirectRepromoteProbeAsync(long nowMs) {
        if (!ColgramUiBridge.isForegroundOrLaunching()) return;
        if (ColgramProxyManager.isNetworkOffline()) return;
        if (!strictL3RepromoteInFlight.compareAndSet(false, true)) return;
        lastStrictL3RepromoteProbeAtMs = nowMs;
        if (!executeL3Probe(() -> {
            try {
                if (strictL3WhitelistDetected && !isOverlayVpnActive() && !stoppedExplicitly) {
                    probeDirectWssEdgeSync();
                }
            } catch (Throwable ignored) {
            } finally {
                strictL3RepromoteInFlight.set(false);
            }
        })) {
            strictL3RepromoteInFlight.set(false);
        }
    }

    static void setLastL3RawMtprotoSilentAtForTest(long ts) {
        lastL3RawMtprotoSilentAtMs = ts;
    }

    static void setLastStrictL3RepromoteProbeAtForTest(long ts) {
        lastStrictL3RepromoteProbeAtMs = ts;
    }

    static int l3RelayFailWindowCountForTest() {
        return l3RelayFailWindowStartMs.size();
    }

    static void putL3RelayFailWindowForTest(String key, long startedMs) {
        l3RelayFailWindowStartMs.put(key, startedMs);
    }

    /** Clears per-DC backoff/cooldowns without resetting working WS preferences, DNS cache, or L3 relay penalties. */
    public static void clearTransientCooldowns() {
        if (isNetPulseV2() && !hasActiveCallOrSystemDpiListener()) return;
        connectFailures.clear();
        bgDialFailStreak.clear();
        bgDialNextAllowedAt.clear();
        dialFailLastLogAt.clear();
        desyncOkFastLastLogAt.clear();
        synchronized (v2CallFailStreak) {
            v2CallFailStreak.clear();
            v2CallNextAllowedAt.clear();
        }
        for (int i = 0; i < MAX_DC_BUCKETS; i++) {
            dcBackoffUntil.set(i, 0L);
        }
        ColgramTelegramWsBridge.clearCooldowns();
    }

    /** Drop stale dial failures as soon as Android reports a network or tunnel transition. */
    public static void clearConnectionFailureBackoff() {
        clearConnectionFailureBackoff(true, true);
    }

    public static void clearConnectionFailureBackoff(boolean wipePersistedHints, boolean runWsWarmup) {
        if (isNetPulseV2() && !hasActiveCallOrSystemDpiListener()) return;
        networkEpoch.incrementAndGet();
        connectFailures.clear();
        bgDialFailStreak.clear();
        bgDialNextAllowedAt.clear();
        dialFailLastLogAt.clear();
        desyncOkFastLastLogAt.clear();
        synchronized (v2CallFailStreak) {
            v2CallFailStreak.clear();
            v2CallNextAllowedAt.clear();
        }
        silentEndpoints.clear();
        silentEndpointCounts.clear();
        resetDcTrackers();
        for (int i = 0; i < MAX_DC_BUCKETS; i++) {
            dcBackoffUntil.set(i, 0L);
        }
        l3RelayPenaltyUntil.clear();
        l3RelayFailWindowStartMs.clear();
        silentNonWssEndpoints.clear();
        resetLoopbackBridgeFailStreak();
        l3RawMtprotoSilentStreak.set(0);
        lastL3RawMtprotoSilentAtMs = 0L;
        lastStrictL3RepromoteProbeAtMs = 0L;
        lastTunCheckAt = 0L;
        lastDirectLayer1SuccessEpoch = -1L;
        resetL3WhitelistCache();
        synchronized (ColgramDpiBypass.class) {
            java.util.Arrays.fill(strategyFails, 0);
            java.util.Arrays.fill(strategyCycleStepsByBucket, 0);
            if (wipePersistedHints) {
                cellularPreferredStrategy = defaultStrategyForNetwork(true);
                wifiPreferredStrategy = STRATEGY_SPLIT_1;
                currentStrategy = defaultStrategyForNetwork(cellularNetwork);
                strategyFound = false;
            }
        }
        if (wipePersistedHints) {
            clearPersistedHints();
            hostStrategies.clear();
            ColgramTelegramWsBridge.resetNetworkState(runWsWarmup);
        } else {
            ColgramTelegramWsBridge.drainPrewarmedPool();
            ColgramTelegramWsBridge.clearCooldowns();
            if (runWsWarmup) {
                ColgramTelegramWsBridge.warmUp();
            }
        }
    }

    static final int KEEPALIVE_MODE_ACTIVE = 1;
    static final int KEEPALIVE_MODE_ECO = 2;
    static final int KEEPALIVE_MODE_DOZE = 3;
    private static volatile boolean screenInteractiveForKeepalive = true;

    static void setScreenInteractiveForKeepalive(boolean interactive) {
        screenInteractiveForKeepalive = interactive;
    }

    static boolean isScreenInteractiveForKeepalive() {
        android.content.Context ctx = appContext;
        return screenInteractiveForKeepalive && (ctx == null || ColgramPowerGuard.isScreenInteractive(ctx));
    }

    public static boolean isActiveCellularKeepaliveMode() {
        return cellularKeepaliveMode(false) == KEEPALIVE_MODE_ACTIVE;
    }

    static int cellularKeepaliveMode(boolean systemWide) {
        android.content.Context ctx = appContext;
        boolean fgOrSysWide = systemWide || ColgramUiBridge.isAppInForeground();
        boolean interactive = isScreenInteractiveForKeepalive();
        boolean throttled = ctx != null && ColgramPowerGuard.shouldThrottle(ctx);
        boolean doze = ctx != null && ColgramPowerGuard.isDeviceIdle(ctx);
        boolean alwaysBgOrMainDc = ColgramConfig.isAlwaysBackgroundEnabled() || hasLiveMainDcSession();
        return computeCellularKeepaliveMode(interactive, fgOrSysWide, throttled, doze, alwaysBgOrMainDc);
    }

    static int computeCellularKeepaliveMode(boolean screenInteractive, boolean foregroundOrSystemWide,
                                            boolean shouldThrottle, boolean deviceIdle) {
        if (deviceIdle) return KEEPALIVE_MODE_DOZE;
        if (screenInteractive && foregroundOrSystemWide && !shouldThrottle) {
            return KEEPALIVE_MODE_ACTIVE;
        }
        return KEEPALIVE_MODE_ECO;
    }

    static int computeCellularKeepaliveMode(boolean screenInteractive, boolean foregroundOrSystemWide,
                                            boolean shouldThrottle, boolean deviceIdle,
                                            boolean alwaysBgOrMainDcActive) {
        if (deviceIdle && !screenInteractive) {
            return KEEPALIVE_MODE_DOZE;
        }
        if (screenInteractive && foregroundOrSystemWide && !shouldThrottle) {
            return KEEPALIVE_MODE_ACTIVE;
        }
        return KEEPALIVE_MODE_ECO;
    }

    static final int ACTIVE_KEEPALIVE_IDLE_SEC = 28;
    static final int ACTIVE_KEEPALIVE_INTVL_SEC = 10;
    static final int ACTIVE_KEEPALIVE_CNT = 3;
    static final int ACTIVE_KEEPALIVE_USER_TIMEOUT_MS = 45_000;
    static final int ECO_KEEPALIVE_IDLE_SEC = 90;
    static final int ECO_KEEPALIVE_INTVL_SEC = 15;
    static final int ECO_KEEPALIVE_CNT = 3;
    static final int ECO_KEEPALIVE_USER_TIMEOUT_MS = 45_000;
    static final int DOZE_KEEPALIVE_IDLE_SEC = 150;
    static final int DOZE_KEEPALIVE_INTVL_SEC = 20;
    static final int DOZE_KEEPALIVE_CNT = 3;
    static final int DOZE_KEEPALIVE_USER_TIMEOUT_MS = 45_000;
    static final int MAIN_DC_MAX_KEEPALIVE_IDLE_SEC = 90;
    static final int MAIN_DC_DOZE_MAX_KEEPALIVE_IDLE_SEC = 150;
    static final int WIFI_KEEPALIVE_IDLE_SEC = 60;
    static final int WIFI_KEEPALIVE_INTVL_SEC = 10;
    static final int WIFI_KEEPALIVE_CNT = 4;
    static final int WIFI_KEEPALIVE_USER_TIMEOUT_MS = 45_000;
    static final int WIFI_ECO_KEEPALIVE_IDLE_SEC = 90;
    static final int WIFI_ECO_KEEPALIVE_INTVL_SEC = 15;
    static final int WIFI_ECO_KEEPALIVE_CNT = 3;
    static final int WIFI_DOZE_KEEPALIVE_IDLE_SEC = 150;
    static final int WIFI_DOZE_KEEPALIVE_INTVL_SEC = 20;
    static final int WIFI_DOZE_KEEPALIVE_CNT = 3;

    static int[] activeKeepaliveParamsForTest() {
        return new int[]{
                ACTIVE_KEEPALIVE_IDLE_SEC,
                ACTIVE_KEEPALIVE_INTVL_SEC,
                ACTIVE_KEEPALIVE_CNT,
                ACTIVE_KEEPALIVE_USER_TIMEOUT_MS
        };
    }

    static int[] keepaliveParamsForMode(boolean cellular, int mode) {
        if (!cellular) {
            if (mode == KEEPALIVE_MODE_DOZE) {
                return new int[]{WIFI_DOZE_KEEPALIVE_IDLE_SEC, WIFI_DOZE_KEEPALIVE_INTVL_SEC, WIFI_DOZE_KEEPALIVE_CNT, WIFI_KEEPALIVE_USER_TIMEOUT_MS};
            }
            if (mode == KEEPALIVE_MODE_ECO) {
                return new int[]{WIFI_ECO_KEEPALIVE_IDLE_SEC, WIFI_ECO_KEEPALIVE_INTVL_SEC, WIFI_ECO_KEEPALIVE_CNT, WIFI_KEEPALIVE_USER_TIMEOUT_MS};
            }
            return new int[]{WIFI_KEEPALIVE_IDLE_SEC, WIFI_KEEPALIVE_INTVL_SEC, WIFI_KEEPALIVE_CNT, WIFI_KEEPALIVE_USER_TIMEOUT_MS};
        }
        if (mode == KEEPALIVE_MODE_ACTIVE) {
            return new int[]{ACTIVE_KEEPALIVE_IDLE_SEC, ACTIVE_KEEPALIVE_INTVL_SEC, ACTIVE_KEEPALIVE_CNT, ACTIVE_KEEPALIVE_USER_TIMEOUT_MS};
        }
        if (mode == KEEPALIVE_MODE_DOZE) {
            return new int[]{DOZE_KEEPALIVE_IDLE_SEC, DOZE_KEEPALIVE_INTVL_SEC, DOZE_KEEPALIVE_CNT, DOZE_KEEPALIVE_USER_TIMEOUT_MS};
        }
        return new int[]{ECO_KEEPALIVE_IDLE_SEC, ECO_KEEPALIVE_INTVL_SEC, ECO_KEEPALIVE_CNT, ECO_KEEPALIVE_USER_TIMEOUT_MS};
    }

    static int[] keepaliveParamsForMode(boolean cellular, int mode, boolean mainDc) {
        int[] p = keepaliveParamsForMode(cellular, mode);
        int mainDcCap = (mode == KEEPALIVE_MODE_DOZE)
                ? MAIN_DC_DOZE_MAX_KEEPALIVE_IDLE_SEC
                : MAIN_DC_MAX_KEEPALIVE_IDLE_SEC;
        if (mainDc && p[0] > mainDcCap) {
            return new int[]{mainDcCap, p[1], p[2], p[3]};
        }
        return p;
    }

    static void applyAdaptiveCellularKeepalive(ColgramNativeDesync.NativeSocket ns, boolean systemWide) {
        applyAdaptiveCellularKeepalive(ns, systemWide, !systemWide);
    }

    static void applyAdaptiveCellularKeepalive(ColgramNativeDesync.NativeSocket ns, boolean systemWide, boolean mainDc) {
        if (ns == null) return;
        int mode = cellularKeepaliveMode(systemWide);
        int[] p = keepaliveParamsForMode(cellularNetwork, mode, mainDc);
        ns.setKeepalive(p[0], p[1], p[2], p[3]);
    }

    static void applyAdaptiveKeepaliveToSocket(Socket sock, boolean systemWide) {
        applyAdaptiveKeepaliveToSocket(sock, systemWide, !systemWide);
    }

    static void applyAdaptiveKeepaliveToSocket(Socket sock, boolean systemWide, boolean mainDc) {
        if (sock == null || sock.isClosed()) return;
        int mode = cellularKeepaliveMode(systemWide);
        int[] p = keepaliveParamsForMode(cellularNetwork, mode, mainDc);
        ColgramNativeDesync.applySocketKeepalive(sock, p[0], p[1], p[2], p[3]);
    }

    public static int retuneLiveSocketsKeepalive(boolean activeInteractive, boolean appForeground) {
        if (isNetPulseV2() && !hasActiveCallOrSystemDpiListener()) return 0;
        screenInteractiveForKeepalive = activeInteractive;
        android.content.Context ctx = appContext;
        boolean doze = ctx != null && ColgramPowerGuard.isDeviceIdle(ctx);
        boolean throttled = ctx != null && ColgramPowerGuard.shouldThrottle(ctx);
        boolean alwaysBg = ColgramConfig.isAlwaysBackgroundEnabled();
        int tgMode = computeCellularKeepaliveMode(
                activeInteractive, appForeground, throttled, doze, alwaysBg || hasLiveMainDcSession());
        int mainDcMode = computeCellularKeepaliveMode(activeInteractive, appForeground, throttled, doze, true);
        int sysMode = computeCellularKeepaliveMode(activeInteractive, true, throttled, doze, true);
        int retuned = 0;
        for (ActiveSession s : ACTIVE_SESSIONS) {
            if (s != null && retuneSessionKeepalive(s, s.mainDc ? mainDcMode : tgMode)) {
                retuned++;
            }
        }
        for (ActiveSession s : SYSTEM_WIDE_SESSIONS) {
            if (s != null && retuneSessionKeepalive(s, sysMode)) {
                retuned++;
            }
        }
        return retuned;
    }

    private static boolean retuneSessionKeepalive(ActiveSession s, int mode) {
        Socket sock = extractUpstreamSocket(s.upstream);
        if (sock == null || sock.isClosed()) return false;
        int effectiveMode = mode;
        try {
            int[] p = keepaliveParamsForMode(cellularNetwork, effectiveMode, s.mainDc);
            return ColgramNativeDesync.applySocketKeepalive(sock, p[0], p[1], p[2], p[3]);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Cross-transport network handoff (e.g. Wi-Fi <-> Cellular): immediately tears down stale
     * sockets, bumps epochs once via closeAllActiveSessions(), flushes DNS/UDP/L3 state, restores
     * persisted strategy + WSS hints BEFORE warmUp(), and warms up on both Wi-Fi and cellular
     * when foreground & not strict-L3.
     */
    public static void onTransportSwitch(boolean toCellular) {
        if (isNetPulseV2() && !hasActiveCallOrSystemDpiListener()) {
            cellularNetwork = toCellular;
            return;
        }
        loadPersistedHintsIfNeeded(resolveAppContext());
        connectFailures.clear();
        bgDialFailStreak.clear();
        bgDialNextAllowedAt.clear();
        dialFailLastLogAt.clear();
        desyncOkFastLastLogAt.clear();
        synchronized (v2CallFailStreak) {
            v2CallFailStreak.clear();
            v2CallNextAllowedAt.clear();
        }
        silentEndpoints.clear();
        silentEndpointCounts.clear();
        resetDcTrackers();
        for (int i = 0; i < MAX_DC_BUCKETS; i++) {
            dcBackoffUntil.set(i, 0L);
        }
        l3RelayPenaltyUntil.clear();
        l3RelayFailWindowStartMs.clear();
        silentNonWssEndpoints.clear();
        resetLoopbackBridgeFailStreak();
        l3RawMtprotoSilentStreak.set(0);
        lastL3RawMtprotoSilentAtMs = 0L;
        lastStrictL3RepromoteProbeAtMs = 0L;
        lastTunCheckAt = 0L;
        hostStrategies.clear();
        clearSniHostStrategies();
        lastDirectLayer1SuccessEpoch = -1L;
        resetL3WhitelistCache();
        clearPinnedTelegramL3Relay();
        if (isNetPulseV2()) {
            networkEpoch.incrementAndGet();
            ColgramTelegramWsBridge.drainPrewarmedPool();
            for (ActiveSession s : ACTIVE_SESSIONS) {
                if (s != null) {
                    s.closeNow();
                }
            }
            for (Socket dial : new java.util.ArrayList<>(ACTIVE_DIAL_SOCKETS)) {
                if (dial != null && ACTIVE_DIAL_SOCKETS.remove(dial)) {
                    closeQuietly(dial);
                }
            }
        } else {
            closeAllActiveSessions();
        }
        closeAllSystemWideSessions();
        flushSystemDpiDnsCache();
        ColgramCallUdpRelay.onNetworkChanged();
        setCellularNetwork(toCellular);
        synchronized (ColgramDpiBypass.class) {
            java.util.Arrays.fill(strategyFails, 0);
            java.util.Arrays.fill(strategyCycleStepsByBucket, 0);
            currentStrategy = toCellular ? cellularPreferredStrategy : wifiPreferredStrategy;
            strategyFound = false;
        }
        ColgramTelegramWsBridge.resetNetworkState(false);
        // CG35 Sticky per-network winner restore: when returning to a known network fingerprint
        // (Wi-Fi/LTE/VPN), restore its verified desync strategy & WSS frag mode immediately so
        // reconnects succeed in 1 RTT without cold-start probe storms.
        ColgramNetworkWinnerCache.Winner stickyWin = ColgramNetworkWinnerCache.getActiveWinner();
        if (stickyWin != null) {
            if (stickyWin.desyncStrategy >= 0 && stickyWin.desyncStrategy < STRATEGY_COUNT) {
                synchronized (ColgramDpiBypass.class) {
                    currentStrategy = stickyWin.desyncStrategy;
                    if (toCellular) cellularPreferredStrategy = stickyWin.desyncStrategy;
                    else wifiPreferredStrategy = stickyWin.desyncStrategy;
                }
            }
            if (stickyWin.hasWssWin()) {
                ColgramTelegramWsBridge.restoreBypassHint(
                        toCellular, stickyWin.wsFragMode, Math.max(0, stickyWin.wsSniIdx));
            }
        }
        int savedFrag = toCellular ? cellularWssFragHint : wifiWssFragHint;
        if (savedFrag >= 0 && (stickyWin == null || !stickyWin.hasWssWin())) {
            int savedSni = toCellular ? cellularWssSniHint : wifiWssSniHint;
            ColgramTelegramWsBridge.restoreBypassHint(toCellular, savedFrag, savedSni);
        }
        if (!isNetPulseV2() && !strictL3WhitelistDetected && !isOverlayVpnActive()) {
            if (ColgramUiBridge.isForegroundOrLaunching()) {
                ColgramTelegramWsBridge.warmUp();
            } else if (ColgramConfig.isAlwaysBackgroundEnabled()) {
                ColgramTelegramWsBridge.warmMainDcForBackground();
            }
        }
    }

    static boolean isOverlayVpnActive(boolean warpConnected, boolean ownSystemDpiActive,
                                      boolean activeNetworkHasTransportVpn) {
        if (warpConnected) return true;
        if (ownSystemDpiActive) return false;
        return activeNetworkHasTransportVpn;
    }

    static boolean isWsCapableForSession(boolean isCallTunnel, boolean systemWide, boolean wsEdgeHost) {
        return !isCallTunnel || (systemWide && !wsEdgeHost);
    }

    static boolean shouldSkipDcBackoffSleep(boolean wsCapableDest, boolean isDc135, boolean wsWorked,
                                            boolean wsPreferred, boolean inheritedGenericWs,
                                            int rawFailed, int rawReplied, boolean cellularNetwork) {
        return wsCapableDest && (
                (!isDc135 && wsWorked)
                        || wsPreferred
                        || inheritedGenericWs
                        || (rawFailed > 0 && rawReplied == 0 && (wsWorked || cellularNetwork)));
    }

    static boolean shouldSkipRawForWs(boolean isCallTunnel, boolean wsCapableDest, boolean isDc135,
                                      boolean wsPreferred, boolean inheritedGenericWs,
                                      boolean overlayActive, boolean wsWorked,
                                      int rawFailed, int rawReplied, boolean cellularNetwork) {
        if (overlayActive) return false;
        int minRawFailures = cellularNetwork ? 3 : 1;
        return !isCallTunnel && wsCapableDest && (
                wsPreferred
                        || inheritedGenericWs
                        || (!isDc135 && wsWorked && rawReplied == 0)
                        || (rawReplied == 0 && rawFailed >= minRawFailures && (wsWorked || cellularNetwork)));
    }

    static boolean shouldSkipRawForWsFast(boolean isCallTunnel, boolean wsCapableDest, boolean isDc135,
                                          boolean wsPreferred, boolean wsPreferredOnTransport,
                                          boolean inheritedGenericWs, boolean overlayActive, boolean wsWorked,
                                          int rawFailed, int rawReplied, boolean cellularNetwork) {
        if (overlayActive) return false;
        return !isCallTunnel && wsCapableDest && (
                wsPreferred
                        || inheritedGenericWs
                        || ((wsPreferredOnTransport || wsWorked) && rawReplied == 0)
                        || (rawReplied == 0 && rawFailed >= 1));
    }

    /**
     * CG36: Instant 0-wait spoofed-SNI TLS 1.3 WSS primary fast-path predicate (6-arg legacy form).
     */
    static boolean shouldPreferWssPrimaryFastPath(boolean isCallTunnel, boolean systemWide,
                                                  boolean wsCapableDest, boolean overlayActive,
                                                  boolean strictL3WithRelays, int rawReplied) {
        return (!isCallTunnel || systemWide)
                && wsCapableDest
                && !overlayActive
                && !strictL3WithRelays
                && rawReplied == 0;
    }

    /**
     * CG40: On non-L3 / open networks ({@code rawFailed == 0 && !wsPreferredOrWorked}), return
     * {@code false} so {@code handleClient} races fast Raw MTProto TCP (~128ms) alongside WSS
     * instead of blindly forcing 507-1274ms WSS whenever {@code rawReplied == 0}.
     */
    static boolean shouldPreferWssPrimaryFastPath(boolean isCallTunnel, boolean systemWide,
                                                  boolean wsCapableDest, boolean overlayActive,
                                                  boolean strictL3WithRelays, int rawReplied,
                                                  int rawFailed, boolean wsPreferredOrWorked) {
        if (!shouldPreferWssPrimaryFastPath(
                isCallTunnel, systemWide, wsCapableDest, overlayActive, strictL3WithRelays, rawReplied)) {
            return false;
        }
        return rawFailed > 0 || wsPreferredOrWorked;
    }

    private static volatile boolean subscriptionVpnActive = false;

    public static void setSubscriptionVpnActive(boolean active) {
        subscriptionVpnActive = active;
        invalidateOverlayVpnCache();
    }

    public static boolean isSubscriptionVpnActive() {
        return subscriptionVpnActive;
    }

    public static boolean isOverlayVpnActive() {
        // Bypass DPI/WSS handling ONLY when WARP, Subscription VPN, or an EXTERNAL Android VPN is
        // active on the default network (NetworkCapabilities.TRANSPORT_VPN), excluding our own
        // whole-device local DPI VPN across starting/running/stopping states.
        if (subscriptionVpnActive || ColgramWarpTunnel.isConnected()) return true;
        long now = safeElapsedRealtime();
        long prevCheck = lastTunCheckAt;
        if (prevCheck > 0L && now >= prevCheck && (now - prevCheck) < 1000L) return cachedTunUp;
        android.content.Context ctx = resolveAppContext();
        long stampedNow = now > 0L ? now : 1L;
        boolean hasTransportVpn = false;
        if (ctx != null) {
            try {
                android.net.ConnectivityManager cm =
                        (android.net.ConnectivityManager) ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    android.net.Network activeNet = cm.getActiveNetwork();
                    android.net.NetworkCapabilities caps = activeNet != null
                            ? cm.getNetworkCapabilities(activeNet) : null;
                    if (caps != null && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                        int ownerClass = 0;
                        if (android.os.Build.VERSION.SDK_INT >= 30) {
                            try {
                                int ownerUid = caps.getOwnerUid();
                                if (ownerUid > 0) {
                                    ownerClass = ownerUid == android.os.Process.myUid() ? 1 : -1;
                                }
                            } catch (Throwable ignored) {}
                        }
                        if (ownerClass > 0) {
                            hasTransportVpn = subscriptionVpnActive || ColgramWarpTunnel.isUp();
                        } else if (ownerClass < 0) {
                            hasTransportVpn = true;
                        } else {
                            // ownerUid <= 0 (redacted on API 30+ or unavailable on API < 30):
                            // treat as external unless Colgram's own live non-revoked VPN/service is active.
                            String sysSt = ColgramCallSocksTunnel.systemDpiStatus(ctx);
                            boolean ownLive = !subscriptionVpnActive && (activeSystemDpiVpn != null
                                    || "starting".equals(sysSt)
                                    || "running".equals(sysSt)
                                    || "stopping".equals(sysSt));
                            hasTransportVpn = !ownLive;
                        }
                    }
                }
            } catch (Throwable ignored) {
                hasTransportVpn = false;
            }
        }
        boolean up = isOverlayVpnActive(false, false, hasTransportVpn);
        cachedTunUp = up;
        lastTunCheckAt = stampedNow;
        return up;
    }

    /**
     * Immediately primes the short-lived external-VPN cache on NetworkCallback transitions so
     * turning a third-party VPN OFF never lingers in {@code overlayActive=true} for up to 1s
     * while Android tears down the TUN interface (and turning one ON passes traffic straight
     * through immediately).
     */
    public static void primeOverlayVpnHint(boolean active) {
        cachedTunUp = active;
        long now = safeElapsedRealtime();
        lastTunCheckAt = now > 0L ? now : 1L;
    }

    private static InetSocketAddress resolveBypassEndpoint(String host, int port) {
        if (ColgramDohResolver.isIpLiteral(host)) {
            return new InetSocketAddress(host, port);
        }
        android.net.VpnService sysVpn = activeSystemDpiVpn;
        if (sysVpn != null || ColgramConfig.isDohEnabled()) {
            InetAddress resolved = null;
            if (sysVpn != null) {
                InetAddress[] all = ColgramDohResolver.resolveProtectedAll(
                        host, sysVpn::protect, sysVpn::protect, hasGlobalIpv6Safe());
                if (all != null && all.length > 0) {
                    resolved = all[0];
                }
            } else {
                resolved = ColgramDohResolver.resolveOrNull(host);
            }
            if (resolved != null) {
                return new InetSocketAddress(resolved, port);
            }
            boolean selfExcluded = CURRENT_DIAL_CALL.get() == null;
            if (ColgramConfig.isStrictProxySecurityEnabled()
                    || ColgramConfig.isMaxAnonymityEnabled()
                    || (sysVpn != null && !selfExcluded)) {
                return null;
            }
        }
        return new InetSocketAddress(host, port);
    }

    /**
     * Connects to the destination using native ByeDPI sockets. For official Telegram DC IPs,
     * races same-DC IPv4+IPv6 aliases across official Telegram MTProto ports (443, 5222, 80) when
     * port 443 is blocked/throttled — 100% official Telegram servers, zero third-party proxy.
     */
    private static Socket establishConnection(String host, int port) {
        return establishConnection(host, port, (CallListener) null);
    }

    private static Socket establishConnection(String host, int port, CallListener call) {
        if (port < 1 || port > 65535) return null;
        InetSocketAddress primary = resolveBypassEndpoint(host, port);
        if (primary == null) return null;
        CallListener prevCall = CURRENT_DIAL_CALL.get();
        if (call != null) CURRENT_DIAL_CALL.set(call);
        try {
            Socket sock = establishConnection(host, port, primary);
            if (sock != null && call != null && !call.track(sock)) {
                closeQuietly(sock);
                return null;
            }
            return sock;
        } finally {
            if (call != null) {
                if (prevCall != null) CURRENT_DIAL_CALL.set(prevCall);
                else CURRENT_DIAL_CALL.remove();
            }
        }
    }

    private static Socket establishConnection(String host, int port, InetSocketAddress primary) {
        if (port < 1 || port > 65535 || primary == null) return null;
        if (primary.getAddress() != null && isBlockedLoopbackTarget(primary.getAddress().getHostAddress(), port)) {
            return null;
        }
        String key = baseDomainKey(host);
        boolean noMssClamp = isStreamingOrVoiceDomain(key);
        boolean confirmed = isHostStrategyConfirmed(key, cellularNetwork);
        int initStrat = pickStrategyForHost(key);
        CallListener dialCall = CURRENT_DIAL_CALL.get();
        android.net.VpnService sysVpn = (dialCall != null && dialCall.vpn != null) ? dialCall.vpn : activeSystemDpiVpn;
        ColgramDohResolver.SocketProtector sockProt = sysVpn != null ? sysVpn::protect : null;
        ColgramNativeDesync.FdProtector fdProt = sysVpn != null ? sysVpn::protect : null;
        boolean isProtected = (fdProt != null || sockProt != null);
        boolean overlayPassthrough = !isProtected && isOverlayVpnActive();
        // Always use standard RFC TCP SYN (mss=0, wclamp=0) on unconfirmed, streaming/voice hosts, or overlay VPN.
        int mss = (!overlayPassthrough && confirmed && !noMssClamp) ? mssClampForStrategy(initStrat) : 0;
        int wclamp = (!overlayPassthrough && confirmed && !noMssClamp) ? windowClampForStrategy(initStrat) : 0;
        boolean allowIpv6 = ColgramDohResolver.hasRoutableIpv6ForCurrentSocket(isProtected)
                || (ColgramConfig.isIpv6BypassEnabled() && (isProtected || !overlayPassthrough));
        boolean isTelegramDc = ColgramTelegramDcAddresses.isKnownAddress(host);
        String[] aliases = ColgramTelegramDcAddresses.candidatesFor(host);

        boolean softProtectFallback = shouldUseSoftProtectFallback(dialCall);
        java.util.List<InetSocketAddress> alts = new java.util.ArrayList<>();
        if (!allowIpv6 && host.indexOf(':') >= 0) {
            for (String alias : aliases) {
                if (alias != null && alias.indexOf(':') < 0) {
                    alts.add(new InetSocketAddress(alias, port));
                }
            }
            if (!alts.isEmpty()) {
                InetSocketAddress v4Primary = alts.remove(0);
                if (isTelegramDc && port == 443) {
                    addTelegramAltPorts(alts, aliases, false);
                }
                if (overlayPassthrough) {
                    return ColgramSocketConnectRace.connectPreferred(
                            v4Primary, alts.toArray(new InetSocketAddress[0]), telegramDialBudgetMs());
                }
                Socket sockV4 = ColgramSocketConnectRace.connectPreferredNative(
                        v4Primary, alts.toArray(new InetSocketAddress[0]), telegramDialBudgetMs(),
                        mss, wclamp, sockProt, fdProt, softProtectFallback);
                if (sockV4 instanceof ColgramNativeDesync.NativeSocket) {
                    applyAdaptiveCellularKeepalive((ColgramNativeDesync.NativeSocket) sockV4, sysVpn != null);
                }
                return sockV4;
            }
        }

        for (String alias : aliases) {
            if (alias == null || alias.isEmpty()) continue;
            if (!allowIpv6 && alias.indexOf(':') >= 0) continue;
            alts.add(new InetSocketAddress(alias, port));
        }
        if (isTelegramDc && port == 443) {
            addTelegramAltPorts(alts, aliases, allowIpv6);
        }
        if (overlayPassthrough) {
            return ColgramSocketConnectRace.connectPreferred(
                    primary, alts.toArray(new InetSocketAddress[0]), telegramDialBudgetMs());
        }
        Socket sock = ColgramSocketConnectRace.connectPreferredNative(
                primary, alts.toArray(new InetSocketAddress[0]), telegramDialBudgetMs(),
                mss, wclamp, sockProt, fdProt, softProtectFallback);
        if (sock instanceof ColgramNativeDesync.NativeSocket) {
            applyAdaptiveCellularKeepalive((ColgramNativeDesync.NativeSocket) sock, sysVpn != null);
        }
        return sock;
    }

    private static void addTelegramAltPorts(java.util.List<InetSocketAddress> out,
                                            String[] aliases, boolean allowIpv6) {
        // Official Telegram DCs accept identical MTProto Obfuscated2 on ports 5222 and 80.
        int addedV4 = 0;
        int addedV6 = 0;
        for (String alias : aliases) {
            if (alias == null || alias.isEmpty()) continue;
            boolean isV6 = alias.indexOf(':') >= 0;
            if (isV6) {
                if (!allowIpv6 || addedV6 >= 1) continue;
                out.add(new InetSocketAddress(alias, 5222));
                out.add(new InetSocketAddress(alias, 80));
                addedV6++;
            } else {
                if (addedV4 >= 2) continue;
                out.add(new InetSocketAddress(alias, 5222));
                out.add(new InetSocketAddress(alias, 80));
                addedV4++;
            }
        }
    }

    private static Socket connectDirectIp(String ipLiteral, int port, int mssClamp) {
        return connectDirectIp(ipLiteral, port, mssClamp, 0);
    }

    private static Socket connectDirectIp(String ipLiteral, int port, int mssClamp, int windowClamp) {
        if (ipLiteral == null || ipLiteral.isEmpty() || port <= 0) return null;
        int timeoutMs = cellularNetwork ? 4500 : 3000;
        android.net.VpnService sysVpn = activeSystemDpiVpn;
        if (ColgramNativeDesync.isAvailable()) {
            try {
                ColgramNativeDesync.FdProtector fdProt = sysVpn != null ? sysVpn::protect : null;
                ColgramNativeDesync.NativeSocket ns = ColgramNativeDesync.connect(
                        ipLiteral, port, timeoutMs, mssClamp, windowClamp, fdProt);
                applyAdaptiveCellularKeepalive(ns, false);
                return ns;
            } catch (ColgramNativeDesync.ProtectRejectedException protectErr) {
                if (sysVpn != null) {
                    safeLogW("connectDirectIp protected native failed on self-excluded app; retrying unprotected native");
                    try {
                        ColgramNativeDesync.NativeSocket ns = ColgramNativeDesync.connect(
                                ipLiteral, port, timeoutMs, mssClamp, windowClamp, null);
                        applyAdaptiveCellularKeepalive(ns, false);
                        return ns;
                    } catch (UnsatisfiedLinkError | NoClassDefFoundError linkErr) {
                        // Fall through cleanly to Java socket when native lib cannot be invoked
                    } catch (Throwable ignored) {
                        return null;
                    }
                } else {
                    return null;
                }
            } catch (UnsatisfiedLinkError | NoClassDefFoundError linkErr) {
                // Fall through cleanly to Java socket when native lib cannot be invoked
            } catch (Throwable ignored) {
                // Normal TCP timeout / ConnectException / SocketTimeoutException / IOException:
                // never retry unprotected native or Java socket (eliminates 3x sequential timeout).
                return null;
            }
        }
        Socket s = new Socket(java.net.Proxy.NO_PROXY);
        try {
            tuneSocketBuffers(s);
            if (sysVpn != null && !sysVpn.protect(s)) {
                safeLogW("connectDirectIp protect(Socket) returned false on self-excluded app; continuing unprotected");
            }
            connectTracked(s, new InetSocketAddress(ipLiteral, port), timeoutMs);
            return s;
        } catch (Throwable ignored) {
            closeQuietly(s);
            return null;
        }
    }

    /**
     * Whether a host is one of Telegram's own MTProto endpoints, where the multi-port
     * optional user-approved relay fallback is permitted.
     */
    private static boolean isMtProtoHost(String host) {
        if (host == null) return false;
        String h = host.toLowerCase(java.util.Locale.US);
        return h.endsWith(".telegram.org")
                || h.endsWith(".t.me")
                || h.contains("telegram.dog")
                || h.startsWith("149.154.")
                || h.startsWith("91.108.")
                || ColgramTelegramDcAddresses.isKnownAddress(h);
    }

    // ==================================================================================
    // Layer-2 Automatic L3-Relay Cascade (encrypted targets only; never plaintext port 80)
    // ==================================================================================

    static boolean isTelegramDcIp(String host) {
        return host != null && !host.isEmpty() && ColgramTelegramDcAddresses.isKnownAddress(host);
    }

    /** True for Telegram HTTPS web/link domains (distinct from spoofed FakeTLS SNIs on DC IPs). */
    static boolean isTelegramWebDomain(String host) {
        if (host == null || host.isEmpty()) return false;
        String h = host.trim().toLowerCase(java.util.Locale.US);
        while (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        return "telegram.org".equals(h) || h.endsWith(".telegram.org")
                || "t.me".equals(h) || h.endsWith(".t.me")
                || "telegra.ph".equals(h) || h.endsWith(".telegra.ph")
                || "telesco.pe".equals(h) || h.endsWith(".telesco.pe")
                || "tdesktop.com".equals(h) || h.endsWith(".tdesktop.com")
                || "cdn-telegram.org".equals(h) || h.endsWith(".cdn-telegram.org")
                || "telegram.dog".equals(h) || h.endsWith(".telegram.dog")
                || "tx.me".equals(h) || h.endsWith(".tx.me");
    }

    /** Known Telegram HTTPS web frontend IPs (e.g. t.me / telegram.org) that serve TLS/HTTPS rather than raw MTProto. */
    static boolean isTelegramWebFrontendIp(String host) {
        return "149.154.167.99".equals(host);
    }

    /**
     * True when a Telegram DC TCP connection opens with a TLS ClientHello whose SNI is NOT a
     * Telegram web domain (MTProto FakeTLS {@code ee} secret / Google DNS TXT fallback from stock
     * Telegram). FakeTLS verifies an HMAC over exact ClientHello bytes, so it MUST use byte-preserving
     * kernel TCP desync rather than TLS-record splitting.
     */
    static boolean isTelegramFakeTlsHandshake(boolean telegramTarget, boolean looksTls, String sniHost) {
        return telegramTarget && looksTls && !isTelegramWebDomain(sniHost);
    }

    /**
     * Both Colgram's own listener ({@code call == null}) and the whole-device system-dpi listener
     * ({@code call.systemWide == true}) run inside Colgram's self-excluded UID (disallowed from
     * {@code colgram0}), so Android returning {@code protect()==false} must fall back cleanly instead
     * of hard-failing stock Telegram. App-scoped call tunnels remain fail-closed.
     */
    static boolean shouldUseSoftProtectFallback(CallListener call) {
        return call == null || call.systemWide;
    }

    static boolean isCoreProductionMtprotoDcIp(String host) {
        if (host == null || host.isEmpty()) return false;
        return "149.154.175.50".equals(host) || "149.154.175.53".equals(host) || "149.154.175.54".equals(host)
                || "149.154.167.51".equals(host) || "149.154.167.50".equals(host) || "149.154.167.41".equals(host)
                || "149.154.167.222".equals(host) || "149.154.167.151".equals(host)
                || "149.154.175.100".equals(host) || "149.154.174.100".equals(host) || "149.154.175.118".equals(host)
                || "149.154.167.91".equals(host) || "149.154.167.92".equals(host) || "149.154.167.43".equals(host)
                || "91.108.56.130".equals(host) || "91.108.56.131".equals(host) || "91.108.56.100".equals(host)
                || "149.154.171.5".equals(host) || "95.161.76.100".equals(host);
    }

    private static boolean isLoopbackOrPrivateTarget(String host) {
        if (host == null || host.isEmpty()) return true;
        String h = host.trim().toLowerCase(java.util.Locale.US);
        if (h.startsWith("[") && h.endsWith("]") && h.length() > 2) {
            h = h.substring(1, h.length() - 1);
        }
        if ("localhost".equals(h) || "::1".equals(h) || "::".equals(h) || "0.0.0.0".equals(h)) {
            return true;
        }
        if (h.startsWith("127.") || h.startsWith("10.") || h.startsWith("192.168.")
                || h.startsWith("169.254.") || h.startsWith("0.")
                || h.startsWith("fc") || h.startsWith("fd") || h.startsWith("fe80:")) {
            return true;
        }
        if (h.startsWith("172.")) {
            int dot = h.indexOf('.', 4);
            if (dot > 4) {
                try {
                    int second = Integer.parseInt(h.substring(4, dot));
                    if (second >= 16 && second <= 31) return true;
                } catch (NumberFormatException ignored) {}
            }
        }
        return false;
    }

    /**
     * Strict encryption security guard for automatic Layer-2 L3-relay cascade:
     * ONLY allows encrypted targets (Telegram DC MTProto IPs or TLS/encrypted ports 443/8443/5222)
     * and NEVER allows plaintext port 80 or loopback/private LAN targets.
     */
    static boolean isEligibleForL3RelayCascade(String targetHost, int targetPort) {
        if (!isProxyHopOrCommonEligible(targetHost, targetPort)) return false;
        String trimmed = targetHost.trim();
        if (ColgramSessionHygiene.isBotApiHost(trimmed)) return false;
        if (targetPort == 80) return false;
        return isTelegramDcIp(trimmed) || targetPort == 443 || targetPort == 8443 || targetPort == 5222;
    }

    /**
     * CG37 strict local-first direct bypass gate: prevents silent degradation from our 100% direct
     * on-device bypass (.220 TLS 1.3 spoofed-SNI WSS + local polymorphic DPI split) onto slow
     * third-party SOCKS5/HTTP/MTProxy relays unless strict L3 carrier SYN blackholing is genuinely
     * confirmed AND direct Layer-1 has NOT worked on this network epoch.
     */
    static boolean shouldAttemptL3RelayCascadeInDial(boolean strictL3Detected,
                                                     boolean autoProxyOptIn,
                                                     boolean directLayer1WorkedOnEpoch,
                                                     boolean hasLiveDirectMainDc,
                                                     boolean proxyHop) {
        if (proxyHop) {
            return autoProxyOptIn || strictL3Detected;
        }
        if (!strictL3Detected) {
            return false;
        }
        if (directLayer1WorkedOnEpoch || hasLiveDirectMainDc) {
            return false;
        }
        return autoProxyOptIn || isInternalL3RelayRescueAllowed();
    }

    static boolean isL3RelayEligibleForRequest(boolean overlayActive, boolean systemWide,
                                               boolean isTelegramTarget, boolean proxyHop,
                                               String targetHost, int targetPort,
                                               boolean allowTelegramL3) {
        if (overlayActive) return false;
        if (systemWide && !isTelegramTarget) return false;
        return isEligibleForL3RelayCascade(targetHost, targetPort, proxyHop)
                && (proxyHop || !isTelegramTarget || allowTelegramL3);
    }

    static boolean isEligibleForL3RelayCascade(String targetHost, int targetPort, boolean isProxyHop) {
        if (!isProxyHop) return isEligibleForL3RelayCascade(targetHost, targetPort);
        if (!isProxyHopOrCommonEligible(targetHost, targetPort)) return false;
        String trimmed = targetHost.trim();
        if (ColgramSessionHygiene.isBotApiHost(trimmed)) return false;
        return true;
    }

    private static boolean isProxyHopOrCommonEligible(String targetHost, int targetPort) {
        if (targetHost == null) return false;
        String trimmed = targetHost.trim();
        if (trimmed.isEmpty() || targetPort <= 0 || targetPort > 65535) return false;
        return !isBlockedLoopbackTarget(trimmed, targetPort) && !isLoopbackOrPrivateTarget(trimmed);
    }

    static Socket connectViaL3RelayCascade(String targetHost, int targetPort, int timeoutMs,
                                           ColgramDohResolver.SocketProtector protector) {
        return connectViaL3RelayCascade(targetHost, targetPort, timeoutMs, protector, false);
    }

    static Socket connectViaL3RelayCascade(String targetHost, int targetPort, int timeoutMs,
                                           ColgramDohResolver.SocketProtector protector,
                                           boolean isProxyHop) {
        return connectViaL3RelayCascade(targetHost, targetPort, timeoutMs, protector, isProxyHop, 0L);
    }

    static Socket connectViaL3RelayCascade(String targetHost, int targetPort, int timeoutMs,
                                           ColgramDohResolver.SocketProtector protector,
                                           boolean isProxyHop,
                                           long wallDeadlineMs) {
        java.util.List<ColgramProxyChain.Relay> relays;
        try {
            relays = ColgramProxyManager.getReachableRelays();
        } catch (Throwable ignored) {
            return null;
        }
        return connectViaL3RelayCascade(targetHost, targetPort, timeoutMs, protector, relays, isProxyHop, wallDeadlineMs);
    }

    private static java.util.List<ColgramProxyChain.Relay> selectL3RelayTopCandidates(
            java.util.List<ColgramProxyChain.Relay> relays) {
        return selectL3RelayTopCandidatesExcluding(relays, null);
    }

    private static java.util.List<ColgramProxyChain.Relay> selectL3RelayTopCandidatesExcluding(
            java.util.List<ColgramProxyChain.Relay> relays, String excludedKey) {
        return selectL3RelayTopCandidatesExcluding(relays, excludedKey, false);
    }

    static java.util.List<ColgramProxyChain.Relay> selectL3RelayTopCandidatesExcluding(
            java.util.List<ColgramProxyChain.Relay> relays, String excludedKey, boolean mainDcTarget) {
        if (relays == null || relays.isEmpty()) return java.util.Collections.emptyList();
        boolean quarantineTier2ForMainDc = mainDcTarget
                && (ColgramWarpMasqueTunnel.isLocalSocksBridgeStarting()
                        || ColgramWarpMasqueTunnel.isLocalSocksBridgeHealthy()
                        || ColgramWarpMasqueTunnel.isLocalSocksBridgeOpenAndUnwedged());
        java.util.List<ColgramProxyChain.Relay> fresh = new java.util.ArrayList<>(relays.size());
        java.util.List<ColgramProxyChain.Relay> penalized = new java.util.ArrayList<>();
        for (ColgramProxyChain.Relay r : relays) {
            if (r == null || r.dead || r.host == null || r.host.isEmpty() || r.port <= 0) continue;
            if (excludedKey != null && excludedKey.equals(normalizeRelayKey(r.host, r.port))) continue;
            if (quarantineTier2ForMainDc && !isLocalMasqueBridgeRelay(r)
                    && ColgramProxyManager.isTier2PublicSocksRelayHostPort(r.host, r.port)) {
                continue;
            }
            ColgramProxyChain.applyStabilityStats(r);
            if (isL3RelayPenalized(r.host, r.port)) {
                penalized.add(r);
            } else {
                fresh.add(r);
            }
        }
        java.util.List<ColgramProxyChain.Relay> pool = !fresh.isEmpty() ? fresh : penalized;
        if (pool.isEmpty()) return java.util.Collections.emptyList();
        pool.sort(ColgramProxyChain::compareRelaysByStability);
        int count = Math.min(L3_RELAY_MAX_CANDIDATES, pool.size());
        return new java.util.ArrayList<>(pool.subList(0, count));
    }

    private static ColgramDohResolver.SocketProtector resolveRelayProtector(
            ColgramDohResolver.SocketProtector protector) {
        if (protector != null) return protector;
        android.net.VpnService sysVpn = activeSystemDpiVpn;
        return sysVpn != null ? sysVpn::protect : null;
    }

    private static ColgramProxyChain.Relay findPinnedRelayIn(java.util.List<ColgramProxyChain.Relay> relays) {
        if (relays == null || relays.isEmpty()) return null;
        // CG40: Lock-free instant winner lookup for our active local MASQUE H2 bridge so Main-DC
        // and Media-DC dials NEVER wait on L3_PIN_MONITOR!
        for (ColgramProxyChain.Relay r : relays) {
            if (isLocalMasqueBridgeRelay(r) && !isL3RelayPenalized(r.host, r.port)) {
                pinnedTelegramL3Relay = r;
                return r;
            }
        }
        ColgramProxyChain.Relay pinned = pinnedTelegramL3Relay;
        if (pinned == null) return null;
        if (pinned.dead || isL3RelayPenalized(pinned.host, pinned.port)) {
            pinnedTelegramL3Relay = null;
            return null;
        }
        String pinnedKey = normalizeRelayKey(pinned.host, pinned.port);
        for (ColgramProxyChain.Relay r : relays) {
            if (r != null && !r.dead && pinnedKey.equals(normalizeRelayKey(r.host, r.port))) {
                return r;
            }
        }
        return null;
    }

    static Socket connectViaL3RelayCascade(String targetHost, int targetPort, int timeoutMs,
                                           ColgramDohResolver.SocketProtector protector,
                                           java.util.List<ColgramProxyChain.Relay> relays) {
        return connectViaL3RelayCascade(targetHost, targetPort, timeoutMs, protector, relays, false, 0L);
    }

    static Socket connectViaL3RelayCascade(String targetHost, int targetPort, int timeoutMs,
                                           ColgramDohResolver.SocketProtector protector,
                                           java.util.List<ColgramProxyChain.Relay> relays,
                                           boolean isProxyHop) {
        return connectViaL3RelayCascade(targetHost, targetPort, timeoutMs, protector, relays, isProxyHop, 0L);
    }

    static Socket connectViaL3RelayCascade(String targetHost, int targetPort, int timeoutMs,
                                           ColgramDohResolver.SocketProtector protector,
                                           java.util.List<ColgramProxyChain.Relay> relays,
                                           boolean isProxyHop,
                                           long wallDeadlineMs) {
        if (!isEligibleForL3RelayCascade(targetHost, targetPort, isProxyHop)) return null;
        final long effectiveDeadlineMs = wallDeadlineMs > 0L
                ? wallDeadlineMs
                : (safeElapsedRealtime() + handleClientDialBudgetMs(cellularNetwork));
        long initRem = remainingDialBudgetMs(effectiveDeadlineMs, safeElapsedRealtime());
        if (initRem < 250L) return null;
        final boolean deferNonWssSuccess = !isProxyHop && isNonWssEndpoint(targetHost, targetPort);
        final boolean telegramTarget = !isProxyHop && isTelegramDcIp(targetHost);
        final boolean mainDcRecycleTarget = !isProxyHop && isMainDcRecycleTarget(targetHost, false);
        final ColgramDohResolver.SocketProtector finalProtector = resolveRelayProtector(protector);
        final int maxPerRelay = l3RelayTimeoutMs();
        final int perRelayTimeout = (int) Math.min(initRem,
                Math.min(timeoutMs > 0 ? timeoutMs : maxPerRelay, maxPerRelay));
        if (perRelayTimeout < 250) return null;

        // CG40: Separate Main-DC vs Media-DC pin discovery monitors + 600ms cap + lock-free MASQUE
        // lookup so Main-DC (+2/+4) NEVER waits 2.8s behind Media-DC (-2/-4)!
        final boolean mediaDcTarget = telegramTarget
                && ColgramTelegramDcAddresses.signedDcIdFor(targetHost) < 0
                && !ColgramTelegramDcAddresses.isAmbiguousMediaCandidateHost(targetHost);
        final java.util.concurrent.atomic.AtomicBoolean pinInFlight =
                mediaDcTarget ? l3MediaPinDiscoveryInFlight : l3PinDiscoveryInFlight;
        final Object pinMonitor = mediaDcTarget ? L3_MEDIA_PIN_MONITOR : L3_PIN_MONITOR;
        boolean claimedPinDiscovery = false;
        String failedPinnedKey = null;
        try {
            if (telegramTarget) {
                ColgramProxyChain.Relay pinned = findPinnedRelayIn(relays);
                long pinWaitCapMs = l3PinWaitCapMs(!mediaDcTarget, hasActiveLocalMasqueBridgeRelay(relays));
                if (pinned == null && pinWaitCapMs > 0L && relays != null && relays.size() > 1) {
                    if (pinInFlight.compareAndSet(false, true)) {
                        claimedPinDiscovery = true;
                    } else {
                        long nowPin = safeElapsedRealtime();
                        long remPin = remainingDialBudgetMs(effectiveDeadlineMs, nowPin);
                        long waitDeadline = nowPin + Math.min(Math.min(pinWaitCapMs, perRelayTimeout), remPin);
                        synchronized (pinMonitor) {
                            while (pinInFlight.get() && findPinnedRelayIn(relays) == null) {
                                long rem = waitDeadline - safeElapsedRealtime();
                                if (rem <= 0L) break;
                                try {
                                    pinMonitor.wait(Math.min(rem, 100L));
                                } catch (InterruptedException ie) {
                                    Thread.currentThread().interrupt();
                                    break;
                                }
                            }
                        }
                        pinned = findPinnedRelayIn(relays);
                        if (pinned == null && pinInFlight.compareAndSet(false, true)) {
                            claimedPinDiscovery = true;
                        }
                    }
                }
                if (pinned != null) {
                    int pinnedBudget = boundedDialTimeoutMs(effectiveDeadlineMs, perRelayTimeout);
                    if (pinnedBudget <= 0) return null;
                    Socket pinnedSock = dialThroughSingleRelay(pinned, targetHost, targetPort, pinnedBudget, finalProtector);
                    if (pinnedSock != null) {
                        l3RelayLabelsBySocket.put(pinnedSock, pinned.host + ":" + pinned.port);
                        if (deferNonWssSuccess) {
                            l3DeferredSuccessRelayBySocket.put(pinnedSock, pinned);
                        } else {
                            recordL3RelaySuccess(pinned, targetHost, targetPort);
                        }
                        return pinnedSock;
                    }
                    failedPinnedKey = normalizeRelayKey(pinned.host, pinned.port);
                    markRelayFailed(pinned.host, pinned.port, mainDcRecycleTarget);
                }
            }

            if (!hasRemainingDialBudget(effectiveDeadlineMs)) return null;
            java.util.List<ColgramProxyChain.Relay> top =
                    selectL3RelayTopCandidatesExcluding(relays, failedPinnedKey, telegramTarget && !mediaDcTarget);
            if (top.isEmpty()) return null;

            if (isProxyHop) {
                for (ColgramProxyChain.Relay relay : top) {
                    int stepTimeout = boundedDialTimeoutMs(effectiveDeadlineMs, perRelayTimeout);
                    if (stepTimeout <= 0) break;
                    Socket s = dialThroughSingleRelay(relay, targetHost, targetPort, stepTimeout, finalProtector);
                    if (s != null) {
                        l3RelayLabelsBySocket.put(s, relay.host + ":" + relay.port);
                        recordL3RelaySuccess(relay, targetHost, targetPort);
                        return s;
                    }
                    markRelayFailed(relay.host, relay.port, false);
                }
                return null;
            }

            if (top.size() == 1) {
                int onlyTimeout = boundedDialTimeoutMs(effectiveDeadlineMs, perRelayTimeout);
                if (onlyTimeout <= 0) return null;
                ColgramProxyChain.Relay only = top.get(0);
                Socket s = dialThroughSingleRelay(only, targetHost, targetPort, onlyTimeout, finalProtector);
                if (s != null) {
                    l3RelayLabelsBySocket.put(s, only.host + ":" + only.port);
                    if (telegramTarget) pinnedTelegramL3Relay = only;
                    if (deferNonWssSuccess) {
                        l3DeferredSuccessRelayBySocket.put(s, only);
                    } else {
                        recordL3RelaySuccess(only, targetHost, targetPort);
                    }
                } else {
                    markRelayFailed(only.host, only.port, mainDcRecycleTarget);
                }
                return s;
            }

            final Object winnerLock = new Object();
            final Socket[] winnerSock = new Socket[1];
            final ColgramProxyChain.Relay[] winnerRelay = new ColgramProxyChain.Relay[1];
            final boolean[] finished = new boolean[1];
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            final java.util.concurrent.atomic.AtomicInteger remaining = new java.util.concurrent.atomic.AtomicInteger(top.size());
            final long[] delaysMs = {0L, 60L, 120L, 180L};

            for (int i = 0; i < top.size(); i++) {
                final ColgramProxyChain.Relay relay = top.get(i);
                final long delay = i < delaysMs.length ? delaysMs[i] : 240L;
                if (!executeDialRace(() -> {
                    Socket sock = null;
                    boolean selected = false;
                    try {
                        if (delay > 0L) Thread.sleep(delay);
                        synchronized (winnerLock) {
                            if (finished[0] || winnerSock[0] != null) return;
                        }
                        int laneTimeout = boundedDialTimeoutMs(effectiveDeadlineMs, perRelayTimeout);
                        if (laneTimeout <= 0) return;
                        sock = dialThroughSingleRelay(relay, targetHost, targetPort, laneTimeout, finalProtector);
                        if (sock != null) {
                            synchronized (winnerLock) {
                                if (!finished[0] && winnerSock[0] == null) {
                                    winnerSock[0] = sock;
                                    winnerRelay[0] = relay;
                                    selected = true;
                                    finished[0] = true;
                                    latch.countDown();
                                }
                            }
                        } else {
                            markRelayFailed(relay.host, relay.port, mainDcRecycleTarget);
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (!selected && sock != null) closeQuietly(sock);
                        if (remaining.decrementAndGet() == 0) {
                            synchronized (winnerLock) {
                                finished[0] = true;
                            }
                            latch.countDown();
                        }
                    }
                })) {
                    if (remaining.decrementAndGet() == 0) {
                        synchronized (winnerLock) { finished[0] = true; }
                        latch.countDown();
                    }
                }
            }

            long remRaceMs = remainingDialBudgetMs(effectiveDeadlineMs, safeElapsedRealtime());
            long raceBudgetMs = Math.min(remRaceMs,
                    Math.max(perRelayTimeout + 400L,
                            timeoutMs > 0 ? timeoutMs : (L3_RELAY_CONNECT_TIMEOUT_MS + 400L)));
            if (raceBudgetMs > 0L) {
                try {
                    latch.await(raceBudgetMs, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            Socket result;
            ColgramProxyChain.Relay chosen;
            synchronized (winnerLock) {
                finished[0] = true;
                result = winnerSock[0];
                chosen = winnerRelay[0];
            }
            if (result != null && chosen != null) {
                l3RelayLabelsBySocket.put(result, chosen.host + ":" + chosen.port);
                if (telegramTarget) pinnedTelegramL3Relay = chosen;
                if (deferNonWssSuccess) {
                    l3DeferredSuccessRelayBySocket.put(result, chosen);
                } else {
                    recordL3RelaySuccess(chosen, targetHost, targetPort);
                }
            }
            return result;
        } finally {
            if (claimedPinDiscovery) {
                pinInFlight.set(false);
                synchronized (pinMonitor) {
                    pinMonitor.notifyAll();
                }
            }
        }
    }

    private static void recordL3RelaySuccess(ColgramProxyChain.Relay relay, String targetHost, int targetPort) {
        lastL3RelaySuccessAt = safeElapsedRealtime();
        strictL3ZeroRelaysSinceMs = 0L;
        activeL3RelayLabel = relay.host + ":" + relay.port;
        l3RelayFailWindowStartMs.remove(normalizeRelayKey(relay.host, relay.port));
        if (cellularNetwork) {
            persistCellularStrictL3Hint(true);
        }
        ColgramProxyChain.recordRelaySuccess(relay.host, relay.port);
        if (isTelegramDcIp(targetHost)) {
            ColgramSessionHygiene.recordEgressMode(
                    ColgramSessionHygiene.EgressMode.PINNED_L3_RELAY, activeL3RelayLabel);
        }
        if (isLoopbackHost(relay.host)) {
            resetLoopbackBridgeFailStreak();
        } else {
            ColgramProxyManager.rememberProvenL3Relay(relay);
        }
        notifyUiBypassStatusChangedDebounced();
        safeLogI("L3_RELAY_CASCADE_OK relay=" + activeL3RelayLabel
                + " mode=" + (relay.socks ? "socks5" : "http-connect")
                + " target=" + targetHost + ":" + targetPort);
    }

    private static void recordWssL3RelaySuccess(ColgramProxyChain.Relay relay, String wssHost,
                                                int signedDc, boolean pinnedHit) {
        String label = relay.host + ":" + relay.port;
        lastL3RelaySuccessAt = safeElapsedRealtime();
        strictL3ZeroRelaysSinceMs = 0L;
        activeL3RelayLabel = label;
        l3RelayFailWindowStartMs.remove(normalizeRelayKey(relay.host, relay.port));
        if (cellularNetwork) {
            persistCellularStrictL3Hint(true);
        }
        ColgramProxyChain.recordRelaySuccess(relay.host, relay.port);
        if (isLoopbackHost(relay.host)) {
            resetLoopbackBridgeFailStreak();
        } else {
            ColgramProxyManager.rememberProvenL3Relay(relay);
        }
        ColgramSessionHygiene.recordEgressMode(
                ColgramSessionHygiene.EgressMode.PINNED_L3_RELAY, "wss-relay:" + label);
        notifyUiBypassStatusChangedDebounced();
        safeLogI("L3_WSS_RELAY_OK relay=" + label + " host=" + wssHost + " dc=" + signedDc
                + (pinnedHit ? " (pinned)" : ""));
    }

    private static Socket dialThroughSingleRelay(ColgramProxyChain.Relay relay, String targetHost,
                                                 int targetPort, int perRelayTimeoutMs,
                                                 ColgramDohResolver.SocketProtector protector) {
        if (ColgramTelegramWsBridge.MASQUE_DIRECT_PRECONNECT_ENABLED
                && relay != null && relay.socks && isLocalMasqueBridgeRelay(relay)) {
            Socket preconnected = ColgramTelegramWsBridge.takeMasqueDirectMtprotoPrewarmed(
                    targetHost, targetPort, relay.port);
            if (preconnected != null) {
                l3PreconnectedPoolSockets.put(preconnected, Boolean.TRUE);
                tuneSocketBuffers(preconnected);
                return preconnected;
            }
        }
        Socket sock = null;
        try {
            android.net.VpnService sysVpn = activeSystemDpiVpn;
            InetAddress relayAddr = null;
            if (ColgramDohResolver.isIpLiteral(relay.host)) {
                relayAddr = InetAddress.getByName(relay.host);
            } else if (sysVpn != null) {
                relayAddr = ColgramDohResolver.resolveProtected(relay.host, sysVpn::protect, sysVpn::protect);
            } else {
                try {
                    InetAddress[] resolved = ColgramDohResolver.resolveOrSystem(relay.host);
                    if (resolved != null && resolved.length > 0) relayAddr = resolved[0];
                } catch (Throwable ignored) {}
                if (relayAddr == null) relayAddr = InetAddress.getByName(relay.host);
            }
            if (relayAddr == null) return null;
            if (!isLoopbackHost(relay.host) && ColgramNativeDesync.isAvailable() && (protector == null || sysVpn != null)) {
                try {
                    ColgramNativeDesync.FdProtector fdProt = sysVpn != null ? sysVpn::protect : null;
                    ColgramNativeDesync.NativeSocket ns = ColgramNativeDesync.connect(
                            relayAddr.getHostAddress(), relay.port, perRelayTimeoutMs, 0, -1, fdProt);
                    applyAdaptiveCellularKeepalive(ns, false);
                    sock = ns;
                } catch (Throwable ignored) {
                    closeQuietly(sock);
                    sock = null;
                }
            }
            if (sock == null) {
                sock = new Socket(java.net.Proxy.NO_PROXY);
                tuneSocketBuffers(sock);
                if (protector != null && !protector.protect(sock)) {
                    closeQuietly(sock);
                    return null;
                }
                trackDialSocket(sock);
                try {
                    sock.connect(new InetSocketAddress(relayAddr, relay.port), perRelayTimeoutMs);
                } finally {
                    untrackDialSocket(sock);
                }
            } else {
                tuneSocketBuffers(sock);
            }
            trackDialSocket(sock);
            try {
                sock.setSoTimeout(perRelayTimeoutMs);
                boolean ok = relay.socks
                        ? performSocks5Connect(sock.getOutputStream(), sock.getInputStream(),
                                targetHost, targetPort, relay.username, relay.password)
                        : performHttpConnect(sock.getOutputStream(), sock.getInputStream(),
                                targetHost, targetPort, relay.username, relay.password);
                if (!ok) {
                    closeQuietly(sock);
                    return null;
                }
            } finally {
                untrackDialSocket(sock);
            }
            sock.setSoTimeout(0);
            return sock;
        } catch (Throwable ignored) {
            closeQuietly(sock);
            return null;
        }
    }

    private static int l3RelayTimeoutMs() {
        return cellularNetwork ? L3_CELLULAR_RELAY_CONNECT_TIMEOUT_MS : L3_RELAY_CONNECT_TIMEOUT_MS;
    }

    /**
     * Clean RFC 1928 SOCKS5 CONNECT handshake (IPv4 / IPv6 / domain, no-auth or RFC 1929 user/pass)
     * with 2-byte TCP segmentation across the target address bytes via {@link ColgramSocks5Codec}
     * so carrier TSPU DPI (e.g. MegaFon/Yota LTE) never drops {@code 05 01 00 01 <149.154.*>}.
     */
    private static boolean performSocks5Connect(OutputStream out, InputStream in,
                                                String targetHost, int targetPort,
                                                String username, String password) throws java.io.IOException {
        return ColgramSocks5Codec.requestConnectHost(out, in, targetHost, targetPort, username, password);
    }

    /** Clean HTTP/1.1 CONNECT tunnel handshake segmented across the target host/IP for TSPU evasion. */
    private static boolean performHttpConnect(OutputStream out, InputStream in,
                                              String targetHost, int targetPort,
                                              String username, String password) throws java.io.IOException {
        if (targetHost == null || targetHost.isEmpty() || targetPort < 1 || targetPort > 65535) return false;
        ColgramSocks5Codec.writeHttpConnectSegmented(out, targetHost, targetPort, username, password);

        byte[] buf = new byte[512];
        int[] posLen = new int[2];
        String status = readHttpLineBounded(in, buf, posLen);
        if (status == null) return false;
        int sp = status.indexOf(' ');
        if (sp < 0 || sp + 4 > status.length()) return false;
        if (status.charAt(sp + 1) != '2') return false;
        for (int i = 0; i < 100; i++) {
            String line = readHttpLineBounded(in, buf, posLen);
            if (line == null) return false;
            if (line.isEmpty()) return true;
        }
        return false;
    }

    private static String readHttpLineBounded(InputStream in, byte[] buf, int[] posLen) throws java.io.IOException {
        StringBuilder sb = new StringBuilder(64);
        while (true) {
            if (posLen[0] >= posLen[1]) {
                int n = in.read(buf, 0, buf.length);
                if (n == -1) return null;
                posLen[0] = 0;
                posLen[1] = n;
            }
            int end = posLen[1];
            for (int i = posLen[0]; i < end; i++) {
                int c = buf[i] & 0xff;
                if (c == '\n') {
                    posLen[0] = i + 1;
                    int len = sb.length();
                    if (len > 0 && sb.charAt(len - 1) == '\r') sb.setLength(len - 1);
                    return sb.toString();
                }
                if (sb.length() < 4096) sb.append((char) c);
            }
            posLen[0] = end;
        }
    }

    /**
     * Layer-2 WSS-over-segmented-SOCKS5/HTTP-CONNECT cascade for Telegram DCs: opens a segmented
     * {@code ATYP=0x03 kws<dc>.web.telegram.org:443} tunnel through the fastest reachable L3 relay
     * and upgrades TLS 1.3 + {@code /apiws} with spoofed RU-whitelist SNI + fragmented ClientHello
     * (evading MegaFon/Yota TSPU in-tunnel SNI DPI while preserving CA + Telegram SAN verification).
     */
    private static String firstIpv4EdgeForDc(int dcId) {
        int norm = ColgramTelegramWsBridge.Obfuscated2FrameSplitter.normalizeDcId(dcId);
        if (norm == 2 || norm == 4) return "149.154.167.220";
        String[] ips = ColgramTelegramWsBridge.getVerifiedWssEdgeIpsForDc(norm);
        if (ips != null) {
            for (String ip : ips) {
                if (ip != null && ip.indexOf(':') < 0) return ip;
            }
        }
        return null;
    }

    static boolean isLocalMasqueBridgeRelay(ColgramProxyChain.Relay relay) {
        if (relay == null || relay.dead || !isLoopbackHost(relay.host) || relay.port <= 0) {
            return false;
        }
        int masquePort = ColgramWarpMasqueTunnel.activeLocalSocksPort();
        if (masquePort > 0) {
            return relay.port == masquePort;
        }
        return ColgramWarpMasqueTunnel.isLocalSocksBridgeActive();
    }

    static boolean hasActiveLocalMasqueBridgeRelay(java.util.List<ColgramProxyChain.Relay> relays) {
        int masquePort = ColgramWarpMasqueTunnel.activeLocalSocksPort();
        boolean bridgeHealthy = ColgramWarpMasqueTunnel.isLocalSocksBridgeHealthy()
                || ColgramWarpMasqueTunnel.isLocalSocksBridgeOpenAndUnwedged();
        boolean bridgeActive = bridgeHealthy && (masquePort > 0 || ColgramWarpMasqueTunnel.isLocalSocksBridgeActive());
        if (relays != null && !relays.isEmpty()) {
            boolean sawAnyLive = false;
            for (ColgramProxyChain.Relay r : relays) {
                if (r == null || r.dead || r.host == null || r.port <= 0) continue;
                sawAnyLive = true;
                if (isLocalMasqueBridgeRelay(r) && bridgeHealthy) {
                    return true;
                }
            }
            if (sawAnyLive) return false;
        }
        return bridgeActive;
    }

    static boolean hasLocalLoopbackRelay(java.util.List<ColgramProxyChain.Relay> relays) {
        if (ColgramWarpMasqueTunnel.isLocalSocksBridgeActive()) return true;
        if (relays != null) {
            for (ColgramProxyChain.Relay r : relays) {
                if (r != null && !r.dead && isLoopbackHost(r.host) && r.port > 0) return true;
            }
        }
        return false;
    }

    static boolean shouldPreferWssOverL3Relay(boolean wsCapableDest,
                                              java.util.List<ColgramProxyChain.Relay> relays) {
        if (!wsCapableDest) return false;
        // CG40: LocalMasqueH2Bridge (127.0.0.1:<masquePort>) is ALREADY TLS 1.3 encrypted end-to-end
        // to Cloudflare. Tunnel raw MTProto TCP (149.154.167.51/.91/.92:443) directly through MASQUE
        // instead of double-wrapping TLS 1.3 + HTTP 101 WS + Obfuscated2 via 149.154.167.220!
        if (hasActiveLocalMasqueBridgeRelay(relays)) {
            return false;
        }
        return l3RawMtprotoSilentStreak.get() > 0;
    }

    private static ColgramTelegramWsBridge.WsSession dialSingleWssOverRelay(
            ColgramProxyChain.Relay relay, int signedDcId, String wssHost,
            int perRelayTimeout, ColgramDohResolver.SocketProtector finalProtector,
            long wallDeadlineMs) {
        String label = relay.host + ":" + relay.port;
        boolean isActiveMasqueLoopback = isLoopbackHost(relay.host)
                && relay.port > 0
                && relay.port == ColgramWarpMasqueTunnel.activeLocalSocksPort();
        if (isActiveMasqueLoopback) {
            // CG39 RC4: 0ms checkout from L3_HOT_POOL (TTL 35s) + async replenish!
            ColgramTelegramWsBridge.WsSession hot =
                    ColgramTelegramWsBridge.takeL3HotPrewarmed(signedDcId, relay.port);
            if (hot != null) {
                return hot;
            }
        }
        int baseCap = isLoopbackHost(relay.host)
                ? Math.min(Math.max(2500, perRelayTimeout), 4000)
                : Math.min(Math.max(800, perRelayTimeout), 2400);
        int cappedTimeout = boundedDialTimeoutMs(wallDeadlineMs, baseCap);
        if (cappedTimeout <= 0) return null;
        long startMs = safeElapsedRealtime();
        Socket hostSock = dialThroughSingleRelay(relay, wssHost, 443, cappedTimeout, finalProtector);
        if (hostSock != null) {
            int hsTimeout = boundedDialTimeoutMs(wallDeadlineMs, isLoopbackHost(relay.host) ? 4500 : 3000);
            if (hsTimeout <= 0) {
                closeQuietly(hostSock);
                return null;
            }
            ColgramTelegramWsBridge.WsSession sess =
                    ColgramTelegramWsBridge.dialViaRelaySocket(hostSock, signedDcId, wssHost, label, hsTimeout);
            if (sess != null) {
                if (isActiveMasqueLoopback) {
                    ColgramTelegramWsBridge.replenishL3HotPoolAsync(signedDcId, relay.port);
                }
                return sess;
            }
        }
        String fallbackIp = firstIpv4EdgeForDc(signedDcId);
        long nowAfterHost = safeElapsedRealtime();
        long elapsedMs = nowAfterHost - startMs;
        int ipTimeout = boundedDialTimeoutMs(wallDeadlineMs, baseCap);
        if (fallbackIp != null && !fallbackIp.equals(wssHost) && elapsedMs < 2600L && ipTimeout >= 500) {
            Socket ipSock = dialThroughSingleRelay(relay, fallbackIp, 443, ipTimeout, finalProtector);
            if (ipSock != null) {
                int ipHsTimeout = boundedDialTimeoutMs(wallDeadlineMs, isLoopbackHost(relay.host) ? 4500 : 3000);
                if (ipHsTimeout <= 0) {
                    closeQuietly(ipSock);
                    return null;
                }
                ColgramTelegramWsBridge.WsSession sess =
                        ColgramTelegramWsBridge.dialViaRelaySocket(ipSock, signedDcId, wssHost, label, ipHsTimeout);
                if (sess != null) {
                    if (isActiveMasqueLoopback) {
                        ColgramTelegramWsBridge.replenishL3HotPoolAsync(signedDcId, relay.port);
                    }
                    return sess;
                }
            }
        }
        return null;
    }

    static ColgramTelegramWsBridge.WsSession dialWssViaL3RelayCascade(
            String destHost, int destPort, ColgramDohResolver.SocketProtector protector) {
        return dialWssViaL3RelayCascade(destHost, destPort,
                ColgramTelegramDcAddresses.signedDcIdFor(destHost) < 0, protector, 0L);
    }

    static ColgramTelegramWsBridge.WsSession dialWssViaL3RelayCascade(
            String destHost, int destPort, boolean preferMediaEdge,
            ColgramDohResolver.SocketProtector protector) {
        return dialWssViaL3RelayCascade(destHost, destPort, preferMediaEdge, protector, 0L);
    }

    static ColgramTelegramWsBridge.WsSession dialWssViaL3RelayCascade(
            String destHost, int destPort, boolean preferMediaEdge,
            ColgramDohResolver.SocketProtector protector,
            long wallDeadlineMs) {
        java.util.List<ColgramProxyChain.Relay> relays;
        try {
            relays = ColgramProxyManager.getReachableRelays();
        } catch (Throwable ignored) {
            return null;
        }
        return dialWssViaL3RelayCascade(destHost, destPort, preferMediaEdge, protector, relays, wallDeadlineMs);
    }

    static ColgramTelegramWsBridge.WsSession dialWssViaL3RelayCascade(
            String destHost, int destPort, ColgramDohResolver.SocketProtector protector,
            java.util.List<ColgramProxyChain.Relay> relays) {
        return dialWssViaL3RelayCascade(destHost, destPort,
                ColgramTelegramDcAddresses.signedDcIdFor(destHost) < 0, protector, relays, 0L);
    }

    static ColgramTelegramWsBridge.WsSession dialWssViaL3RelayCascade(
            String destHost, int destPort, boolean preferMediaEdge,
            ColgramDohResolver.SocketProtector protector,
            java.util.List<ColgramProxyChain.Relay> relays) {
        return dialWssViaL3RelayCascade(destHost, destPort, preferMediaEdge, protector, relays, 0L);
    }

    static ColgramTelegramWsBridge.WsSession dialWssViaL3RelayCascade(
            String destHost, int destPort, boolean preferMediaEdge,
            ColgramDohResolver.SocketProtector protector,
            java.util.List<ColgramProxyChain.Relay> relays,
            long wallDeadlineMs) {
        if (!isEligibleForL3RelayCascade(destHost, destPort)) return null;
        final long effectiveDeadlineMs = wallDeadlineMs > 0L
                ? wallDeadlineMs
                : (safeElapsedRealtime() + handleClientDialBudgetMs(cellularNetwork));
        if (!hasRemainingDialBudget(effectiveDeadlineMs)) return null;
        final int baseSigned = ColgramTelegramDcAddresses.signedDcIdFor(destHost);
        final int normDc = ColgramTelegramWsBridge.Obfuscated2FrameSplitter.normalizeDcId(baseSigned);
        if (normDc < 1 || normDc > 5) return null;
        final boolean media = ColgramTelegramDcAddresses.isAmbiguousMediaCandidateHost(destHost)
                ? preferMediaEdge
                : (preferMediaEdge || baseSigned < 0);
        final int signedDc = media ? -normDc : normDc;
        final String wssHost = ColgramTelegramWsBridge.primaryWssHostForSignedDc(signedDc);
        final ColgramDohResolver.SocketProtector finalProtector = resolveRelayProtector(protector);
        final int perRelayTimeout = l3RelayTimeoutMs();

        final java.util.concurrent.atomic.AtomicBoolean pinInFlight =
                media ? l3MediaPinDiscoveryInFlight : l3PinDiscoveryInFlight;
        final Object pinMonitor = media ? L3_MEDIA_PIN_MONITOR : L3_PIN_MONITOR;
        boolean claimedPinDiscovery = false;
        String failedPinnedKey = null;
        try {
            ColgramProxyChain.Relay pinned = findPinnedRelayIn(relays);
            long pinWaitCapMs = l3PinWaitCapMs(!media, hasActiveLocalMasqueBridgeRelay(relays));
            if (pinned == null && pinWaitCapMs > 0L && relays != null && relays.size() > 1) {
                if (pinInFlight.compareAndSet(false, true)) {
                    claimedPinDiscovery = true;
                } else {
                    long nowPin = safeElapsedRealtime();
                    long remPin = remainingDialBudgetMs(effectiveDeadlineMs, nowPin);
                    long waitDeadline = nowPin + Math.min(Math.min(pinWaitCapMs, perRelayTimeout), remPin);
                    synchronized (pinMonitor) {
                        while (pinInFlight.get() && findPinnedRelayIn(relays) == null) {
                            long rem = waitDeadline - safeElapsedRealtime();
                            if (rem <= 0L) break;
                            try {
                                pinMonitor.wait(Math.min(rem, 100L));
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                    }
                    pinned = findPinnedRelayIn(relays);
                    if (pinned == null && pinInFlight.compareAndSet(false, true)) {
                        claimedPinDiscovery = true;
                    }
                }
            }
            if (pinned != null) {
                if (!hasRemainingDialBudget(effectiveDeadlineMs)) return null;
                ColgramTelegramWsBridge.WsSession pinnedSess =
                        dialSingleWssOverRelay(pinned, signedDc, wssHost, perRelayTimeout, finalProtector, effectiveDeadlineMs);
                if (pinnedSess != null) {
                    recordWssL3RelaySuccess(pinned, wssHost, signedDc, true);
                    return pinnedSess;
                }
                failedPinnedKey = normalizeRelayKey(pinned.host, pinned.port);
                markRelayFailed(pinned.host, pinned.port, signedDc == 2 || signedDc == 4);
            }

            if (!hasRemainingDialBudget(effectiveDeadlineMs)) return null;
            java.util.List<ColgramProxyChain.Relay> top =
                    selectL3RelayTopCandidatesExcluding(relays, failedPinnedKey, !media);
            if (top.isEmpty()) return null;

            if (top.size() == 1) {
                ColgramProxyChain.Relay only = top.get(0);
                ColgramTelegramWsBridge.WsSession sess =
                        dialSingleWssOverRelay(only, signedDc, wssHost, perRelayTimeout, finalProtector, effectiveDeadlineMs);
                if (sess != null) {
                    pinnedTelegramL3Relay = only;
                    recordWssL3RelaySuccess(only, wssHost, signedDc, false);
                } else {
                    markRelayFailed(only.host, only.port, signedDc == 2 || signedDc == 4);
                }
                return sess;
            }

            final Object winnerLock = new Object();
            final ColgramTelegramWsBridge.WsSession[] winner = new ColgramTelegramWsBridge.WsSession[1];
            final ColgramProxyChain.Relay[] winnerRelay = new ColgramProxyChain.Relay[1];
            final boolean[] finished = new boolean[1];
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            final java.util.concurrent.atomic.AtomicInteger remaining = new java.util.concurrent.atomic.AtomicInteger(top.size());
            final long[] delaysMs = {0L, 90L, 180L, 270L, 360L, 450L};

            for (int i = 0; i < top.size(); i++) {
                final ColgramProxyChain.Relay relay = top.get(i);
                final long delay = i < delaysMs.length ? delaysMs[i] : 450L;
                if (!executeDialRace(() -> {
                    ColgramTelegramWsBridge.WsSession sess = null;
                    boolean selected = false;
                    try {
                        if (delay > 0L) Thread.sleep(delay);
                        synchronized (winnerLock) {
                            if (finished[0] || winner[0] != null) return;
                        }
                        if (!hasRemainingDialBudget(effectiveDeadlineMs)) return;
                        sess = dialSingleWssOverRelay(relay, signedDc, wssHost, perRelayTimeout, finalProtector, effectiveDeadlineMs);
                        if (sess == null) {
                            markRelayFailed(relay.host, relay.port, signedDc == 2 || signedDc == 4);
                            return;
                        }
                        synchronized (winnerLock) {
                            if (!finished[0] && winner[0] == null) {
                                winner[0] = sess;
                                winnerRelay[0] = relay;
                                selected = true;
                                finished[0] = true;
                                latch.countDown();
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (!selected && sess != null) closeQuietly(sess);
                        if (remaining.decrementAndGet() == 0) {
                            synchronized (winnerLock) {
                                finished[0] = true;
                            }
                            latch.countDown();
                        }
                    }
                })) {
                    if (remaining.decrementAndGet() == 0) {
                        synchronized (winnerLock) { finished[0] = true; }
                        latch.countDown();
                    }
                }
            }

            long remRaceMs = remainingDialBudgetMs(effectiveDeadlineMs, safeElapsedRealtime());
            long raceWaitMs = Math.min(remRaceMs, Math.max(perRelayTimeout + 2500L, 5200L));
            if (raceWaitMs > 0L) {
                try {
                    latch.await(raceWaitMs, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            ColgramTelegramWsBridge.WsSession chosenSess;
            ColgramProxyChain.Relay chosenRelay;
            synchronized (winnerLock) {
                finished[0] = true;
                chosenSess = winner[0];
                chosenRelay = winnerRelay[0];
            }
            if (chosenSess != null && chosenRelay != null) {
                pinnedTelegramL3Relay = chosenRelay;
                recordWssL3RelaySuccess(chosenRelay, wssHost, signedDc, false);
            }
            return chosenSess;
        } finally {
            if (claimedPinDiscovery) {
                pinInFlight.set(false);
                synchronized (pinMonitor) {
                    pinMonitor.notifyAll();
                }
            }
        }
    }

    /**
     * Writes the very first client-&gt;target payload over a plaintext L3 SOCKS5/HTTP-CONNECT relay.
     * If the payload is a TLS ClientHello ({@code 0x16 0x03 ...}), splits it into 2 RFC-valid TLS
     * records across SNI + 2-byte TCP segments (defeating carrier TSPU SNI DPI inside plaintext
     * SOCKS5 tunnels, e.g. MegaFon/Yota LTE). Non-TLS encrypted traffic (MTProto obfuscated2) is
     * forwarded verbatim.
     */
    static void writeFirstPayloadForL3Relay(OutputStream out, byte[] buf, int len) throws java.io.IOException {
        writeFirstPayloadForL3Relay(out, buf, len, false, false);
    }

    /**
     * Writes the very first client-&gt;target payload over an L3 relay.
     *
     * <p>CG39 RC1: NEVER splits TLS records when routing over an encrypted loopback relay
     * ({@code 127.0.0.1} / {@code LocalMasqueH2Bridge}) OR when {@link #isTelegramFakeTlsHandshake}
     * is true (which verifies an HMAC over exact ClientHello bytes!). Plaintext external L3 relays
     * keep the 2-record SNI split to evade carrier TSPU DPI.
     */
    static void writeFirstPayloadForL3Relay(OutputStream out, byte[] buf, int len,
                                            boolean encryptedLoopbackRelay,
                                            boolean telegramTarget) throws java.io.IOException {
        if (buf == null || len <= 0) return;
        byte[] slice = (len == buf.length) ? buf : java.util.Arrays.copyOf(buf, len);
        boolean looksTls = ColgramTlsMimic.looksLikeClientHello(slice);
        if (encryptedLoopbackRelay) {
            out.write(slice, 0, slice.length);
            out.flush();
            return;
        }
        if (looksTls) {
            String sniHost = ColgramTlsMimic.extractSniHostname(slice, slice.length);
            if (isTelegramFakeTlsHandshake(telegramTarget, true, sniHost)) {
                out.write(slice, 0, slice.length);
                out.flush();
                return;
            }
            byte[][] recs = ColgramTlsMimic.splitTlsRecordAtSni(slice, 2);
            if (recs != null && recs.length >= 2) {
                byte[] r0 = recs[0];
                int headCut = Math.min(r0.length, 6);
                for (int pos = 0; pos < headCut; pos += 2) {
                    out.write(r0, pos, Math.min(2, headCut - pos));
                    out.flush();
                }
                if (headCut < r0.length) {
                    out.write(r0, headCut, r0.length - headCut);
                    out.flush();
                }
                for (int r = 1; r < recs.length; r++) {
                    out.write(recs[r]);
                    out.flush();
                }
                return;
            }
            int[] sni = ColgramTlsMimic.findTlsSniSpan(slice, slice.length);
            if (sni != null) {
                int segStart = Math.max(0, sni[0] - 2);
                int segEnd = Math.min(slice.length, sni[1]);
                if (segStart > 0) {
                    out.write(slice, 0, segStart);
                    out.flush();
                }
                for (int pos = segStart; pos < segEnd; pos += 2) {
                    out.write(slice, pos, Math.min(2, segEnd - pos));
                    out.flush();
                }
                if (segEnd < slice.length) {
                    out.write(slice, segEnd, slice.length - segEnd);
                    out.flush();
                }
                return;
            }
        }
        out.write(slice, 0, slice.length);
        out.flush();
    }

    private static final class L3RaceResult {
        final Socket socket;
        final ColgramTelegramWsBridge.WsSession wsSession;
        final boolean viaL3Relay;
        final boolean directRecovered;

        L3RaceResult(Socket socket, ColgramTelegramWsBridge.WsSession wsSession,
                     boolean viaL3Relay, boolean directRecovered) {
            this.socket = socket;
            this.wsSession = wsSession;
            this.viaL3Relay = viaL3Relay;
            this.directRecovered = directRecovered;
        }
    }

    private static void handleStrictL3ZeroRelaysProgress() {
        if (!strictL3WhitelistDetected) {
            strictL3ZeroRelaysSinceMs = 0L;
            return;
        }
        try {
            java.util.List<ColgramProxyChain.Relay> relays = ColgramProxyManager.getReachableRelays();
            if (relays != null && !relays.isEmpty()) {
                strictL3ZeroRelaysSinceMs = 0L;
                return;
            }
        } catch (Throwable ignored) {}
        long nowMs = safeElapsedRealtime();
        long since = strictL3ZeroRelaysSinceMs;
        if (since <= 0L) {
            strictL3ZeroRelaysSinceMs = nowMs;
            since = nowMs;
        }
        if (isInternalL3RelayRescueAllowed()) {
            try {
                ColgramProxyManager.triggerImmediateL3RelayRefresh();
            } catch (Throwable ignored) {}
        }
        if (nowMs - since >= L3_ZERO_RELAY_WARP_TRIGGER_MS) {
            try {
                ColgramProxyManager.triggerEmergencyWarpProbeIfAvailable();
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Races Layer-2 L3-relay cascade immediately against a fast 900ms direct TCP SYN recovery
     * probe (to {@code destHost:destPort} and primary verified WSS edge) when strict L3-whitelist
     * blocking is active. On L3-blocked towers, Layer 2 connects in &lt;2s; the instant direct SYN
     * starts succeeding again (e.g. returning to Wi-Fi), clears {@code strictL3WhitelistDetected}
     * and snaps right back to 100% pure local Layer-1 bypass.
     */
    private static L3RaceResult raceLayer2WithFastDirectProbe(final String destHost, final int destPort,
                                                              final boolean wsCapableDest,
                                                              final boolean isMedia,
                                                              final ColgramDohResolver.SocketProtector protector,
                                                              final boolean directOnly) {
        return raceLayer2WithFastDirectProbe(destHost, destPort, wsCapableDest, isMedia, protector, directOnly, 0L);
    }

    private static L3RaceResult raceLayer2WithFastDirectProbe(final String destHost, final int destPort,
                                                              final boolean wsCapableDest,
                                                              final boolean isMedia,
                                                              final ColgramDohResolver.SocketProtector protector,
                                                              final boolean directOnly,
                                                              final long wallDeadlineMs) {
        final long effectiveDeadlineMs = wallDeadlineMs > 0L
                ? wallDeadlineMs
                : (safeElapsedRealtime() + handleClientDialBudgetMs(cellularNetwork));
        if (!hasRemainingDialBudget(effectiveDeadlineMs)) {
            return new L3RaceResult(null, null, false, false);
        }
        java.util.List<ColgramProxyChain.Relay> relays = java.util.Collections.emptyList();
        if (!directOnly) {
            try {
                relays = ColgramProxyManager.getReachableRelays();
                if (relays.isEmpty()) {
                    handleStrictL3ZeroRelaysProgress();
                } else {
                    strictL3ZeroRelaysSinceMs = 0L;
                }
            } catch (Throwable ignored) {}
        }

        final java.util.List<ColgramProxyChain.Relay> relaySnapshot = relays;
        final Object gate = new Object();
        final L3RaceResult[] winner = new L3RaceResult[1];
        final boolean[] finished = new boolean[1];
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final int laneCount = (directOnly || relaySnapshot.isEmpty()) ? 1 : 2;
        final java.util.concurrent.atomic.AtomicInteger remaining = new java.util.concurrent.atomic.AtomicInteger(laneCount);

        // Lane A: fast 900ms direct SYN recovery probe
        if (!executeDialRace(() -> {
            Socket directSock = null;
            boolean handedToWinner = false;
            try {
                // Probe primary verified WSS edge (fast path for Telegram recovery) or direct target
                String edgeIp = null;
                if (wsCapableDest) {
                    int dc = ColgramTelegramDcAddresses.dcIdFor(destHost);
                    String[] verified = ColgramTelegramWsBridge.getVerifiedWssEdgeIpsForDc(dc > 0 ? dc : 2);
                    if (verified != null && verified.length > 0) {
                        boolean v6Ok = hasGlobalIpv6Safe();
                        for (String ip : verified) {
                            if (ip != null && !ip.isEmpty() && (v6Ok || ip.indexOf(':') < 0)) {
                                edgeIp = ip;
                                break;
                            }
                        }
                    }
                }
                if (edgeIp != null) {
                    Socket probe = new Socket(java.net.Proxy.NO_PROXY);
                    boolean probeHandedOff = false;
                    try {
                        probe.setTcpNoDelay(true);
                        tuneSocketBuffers(probe);
                        if (protector == null || protector.protect(probe)) {
                            connectTracked(probe, new InetSocketAddress(edgeIp, 443), L3_DIRECT_RECOVERY_PROBE_MS);
                            applyAdaptiveKeepaliveToSocket(probe, false, !isMedia);
                            if (wsCapableDest) {
                                ColgramTelegramWsBridge.WsSession wsSess =
                                        ColgramTelegramWsBridge.dialWithConnectedSocket(probe, destHost, isMedia);
                                if (wsSess != null) {
                                    probeHandedOff = true;
                                    safeLogI("L3_RECOVERY_WS_OK: direct WSS edge probe (" + edgeIp + ":443)");
                                    synchronized (gate) {
                                        if (!finished[0] && winner[0] == null) {
                                            winner[0] = new L3RaceResult(null, wsSess, false, true);
                                            finished[0] = true;
                                            latch.countDown();
                                        } else {
                                            closeQuietly(wsSess);
                                        }
                                    }
                                    return;
                                }
                                // dialWithConnectedSocket closes probe on failure, mark handed off
                                probeHandedOff = true;
                            } else {
                                safeLogI("L3_RECOVERY_SYN_OK: direct edge SYN reachable (" + edgeIp + ":443)");
                                synchronized (gate) {
                                    if (!finished[0] && winner[0] == null) {
                                        winner[0] = new L3RaceResult(null, null, false, true);
                                        finished[0] = true;
                                        latch.countDown();
                                    }
                                }
                                return;
                            }
                        }
                    } finally {
                        if (!probeHandedOff) closeQuietly(probe);
                    }
                } else {
                    InetAddress addr = ColgramDohResolver.isIpLiteral(destHost)
                            ? InetAddress.getByName(destHost)
                            : ColgramDohResolver.resolveOrNull(destHost);
                    if (addr != null) {
                        Socket s = new Socket(java.net.Proxy.NO_PROXY);
                        s.setTcpNoDelay(true);
                        tuneSocketBuffers(s);
                        if (protector == null || protector.protect(s)) {
                            connectTracked(s, new InetSocketAddress(addr, destPort), L3_DIRECT_RECOVERY_PROBE_MS);
                            directSock = s;
                            synchronized (gate) {
                                if (!finished[0] && winner[0] == null) {
                                    winner[0] = new L3RaceResult(directSock, null, false, true);
                                    handedToWinner = true;
                                    finished[0] = true;
                                    latch.countDown();
                                }
                            }
                        } else {
                            closeQuietly(s);
                        }
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (!handedToWinner && directSock != null) closeQuietly(directSock);
                if (remaining.decrementAndGet() == 0) {
                    synchronized (gate) { finished[0] = true; }
                    latch.countDown();
                }
            }
        })) {
            if (remaining.decrementAndGet() == 0) {
                synchronized (gate) { finished[0] = true; }
                latch.countDown();
            }
        }

        // Lane B: immediate Layer-2 L3-relay cascade (segmented SOCKS5/HTTP CONNECT + WSS-over-SOCKS5 failover)
        if (!directOnly && !relaySnapshot.isEmpty()) {
            if (!executeDialRace(() -> {
                Socket relaySock = null;
                ColgramTelegramWsBridge.WsSession relayWs = null;
                boolean handedToWinner = false;
                try {
                    boolean preferWssOverRelay = shouldPreferWssOverL3Relay(wsCapableDest, relaySnapshot);
                    boolean triedWss = false;
                    if (preferWssOverRelay && hasRemainingDialBudget(effectiveDeadlineMs)) {
                        triedWss = true;
                        relayWs = dialWssViaL3RelayCascade(destHost, destPort, isMedia, protector, relaySnapshot, effectiveDeadlineMs);
                    }
                    if (relayWs == null && hasRemainingDialBudget(effectiveDeadlineMs)) {
                        int remL3 = boundedDialTimeoutMs(effectiveDeadlineMs, l3RelayTimeoutMs());
                        relaySock = remL3 > 0
                                ? connectViaL3RelayCascade(destHost, destPort, remL3, protector, relaySnapshot, false, effectiveDeadlineMs)
                                : null;
                    }
                    if (shouldFallbackToWssOverL3(wsCapableDest, triedWss, relayWs != null || relaySock != null)
                            && hasRemainingDialBudget(effectiveDeadlineMs)) {
                        triedWss = true;
                        relayWs = dialWssViaL3RelayCascade(destHost, destPort, isMedia, protector, relaySnapshot, effectiveDeadlineMs);
                    }
                    if (relayWs != null || relaySock != null) {
                        synchronized (gate) {
                            if (!finished[0] && winner[0] == null) {
                                winner[0] = new L3RaceResult(relaySock, relayWs, true, false);
                                handedToWinner = true;
                                finished[0] = true;
                                latch.countDown();
                            }
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (!handedToWinner) {
                        if (relaySock != null) closeQuietly(relaySock);
                        if (relayWs != null) closeQuietly(relayWs);
                    }
                    if (remaining.decrementAndGet() == 0) {
                        synchronized (gate) { finished[0] = true; }
                        latch.countDown();
                    }
                }
            })) {
                if (remaining.decrementAndGet() == 0) {
                    synchronized (gate) { finished[0] = true; }
                    latch.countDown();
                }
            }
        }

        long l3BudgetMs = hasLocalLoopbackRelay(relaySnapshot)
                ? Math.max(l3RelayTimeoutMs() + 900L, 4_500L)
                : (l3RelayTimeoutMs() + 900L);
        long waitBudgetMs = Math.min(
                remainingDialBudgetMs(effectiveDeadlineMs, safeElapsedRealtime()),
                directOnly ? (L3_DIRECT_RECOVERY_PROBE_MS + 1800L) : l3BudgetMs);
        if (waitBudgetMs > 0L) {
            try {
                latch.await(waitBudgetMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (gate) {
            finished[0] = true;
            return winner[0] != null ? winner[0] : new L3RaceResult(null, null, false, false);
        }
    }

    private static L3RaceResult raceLayer2WithFastDirectProbe(final String destHost, final int destPort,
                                                              final boolean wsCapableDest,
                                                              final boolean isMedia,
                                                              final ColgramDohResolver.SocketProtector protector) {
        return raceLayer2WithFastDirectProbe(destHost, destPort, wsCapableDest, isMedia, protector, false);
    }

    private static boolean isTelegramBridgeDomain(String host) {
        if (host == null || host.isEmpty()) return false;
        if (org.colgram.core.net.MasqueUdpSession.isTelegramDomain(host)) return true;
        String clean = host.trim().toLowerCase(java.util.Locale.US);
        if (clean.endsWith(".")) {
            clean = clean.substring(0, clean.length() - 1);
        }
        if (clean.isEmpty()) return false;
        for (String suffix : ColgramProfileBuilder.telegramDomainSuffixes()) {
            if (clean.equals(suffix) || clean.endsWith("." + suffix)) {
                return true;
            }
        }
        return false;
    }

    private static Socket dialLocalMasqueSocks5(int masquePort, String destHost, int destPort, int timeoutMs) {
        if (masquePort <= 0 || masquePort > 65_535 || destHost == null || destHost.isEmpty()
                || destPort <= 0 || destPort > 65_535 || timeoutMs <= 0) {
            return null;
        }
        Socket s = null;
        try {
            byte[] req;
            if (ColgramDohResolver.isIpLiteral(destHost)) {
                byte[] addr = InetAddress.getByName(destHost).getAddress();
                if (addr.length == 4) {
                    req = new byte[10];
                    req[0] = 0x05; req[1] = 0x01; req[2] = 0x00; req[3] = 0x01;
                    System.arraycopy(addr, 0, req, 4, 4);
                    req[8] = (byte) ((destPort >>> 8) & 0xFF);
                    req[9] = (byte) (destPort & 0xFF);
                } else if (addr.length == 16) {
                    req = new byte[22];
                    req[0] = 0x05; req[1] = 0x01; req[2] = 0x00; req[3] = 0x04;
                    System.arraycopy(addr, 0, req, 4, 16);
                    req[20] = (byte) ((destPort >>> 8) & 0xFF);
                    req[21] = (byte) (destPort & 0xFF);
                } else {
                    return null;
                }
            } else {
                byte[] hostBytes = destHost.getBytes(StandardCharsets.US_ASCII);
                if (hostBytes.length == 0 || hostBytes.length > 255) return null;
                req = new byte[7 + hostBytes.length];
                req[0] = 0x05; req[1] = 0x01; req[2] = 0x00; req[3] = 0x03;
                req[4] = (byte) hostBytes.length;
                System.arraycopy(hostBytes, 0, req, 5, hostBytes.length);
                req[5 + hostBytes.length] = (byte) ((destPort >>> 8) & 0xFF);
                req[6 + hostBytes.length] = (byte) (destPort & 0xFF);
            }
            s = new Socket();
            s.setTcpNoDelay(true);
            tuneSocketBuffers(s);
            s.connect(new InetSocketAddress("127.0.0.1", masquePort), timeoutMs);
            s.setSoTimeout(Math.max(1_500, timeoutMs));
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            out.write(new byte[]{0x05, 0x01, 0x00});
            out.flush();
            byte[] greet = ColgramSocks5Codec.readFully(in, 2);
            if ((greet[0] & 0xFF) != 5 || (greet[1] & 0xFF) != 0) {
                closeQuietly(s);
                return null;
            }
            out.write(req);
            out.flush();
            byte[] rep = ColgramSocks5Codec.readFully(in, 4);
            if ((rep[0] & 0xFF) != 5 || (rep[1] & 0xFF) != 0) {
                closeQuietly(s);
                return null;
            }
            int atyp = rep[3] & 0xFF;
            if (atyp == 1) {
                ColgramSocks5Codec.readFully(in, 6);
            } else if (atyp == 4) {
                ColgramSocks5Codec.readFully(in, 18);
            } else if (atyp == 3) {
                int len = ColgramSocks5Codec.readByte(in);
                ColgramSocks5Codec.readFully(in, len + 2);
            } else {
                closeQuietly(s);
                return null;
            }
            return s;
        } catch (Throwable ignored) {
            closeQuietly(s);
            return null;
        }
    }

    private static boolean isLocalMasqueReadyForSystemWide(CallListener call) {
        if (call == null || !call.systemWide || !isNetPulseV2()) return false;
        try {
            if (!org.colgram.core.net.MasqueH2Engine.isBound()
                    || !org.colgram.core.net.MasqueH2Engine.isConnected()) {
                return false;
            }
            int masquePort = org.colgram.core.net.MasqueH2Engine.activePort();
            int ownPort = (call.listener != null) ? call.listener.getLocalPort() : 0;
            return masquePort > 0 && masquePort <= 65_535 && masquePort != ownPort;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Socket tryDialLocalMasqueForSystemWide(CallListener call, String destHost,
                                                          int destPort, int timeoutMs) {
        if (!isLocalMasqueReadyForSystemWide(call) || timeoutMs <= 0) return null;
        int masquePort = org.colgram.core.net.MasqueH2Engine.activePort();
        return dialLocalMasqueSocks5(masquePort, destHost, destPort, timeoutMs);
    }

    private static boolean tryFailoverSystemWideToMasque(final Socket client, final CallListener call,
                                                         final String destHost, final int destPort,
                                                         final byte[] initialPayload, final int timeoutMs) {
        if (client == null || client.isClosed() || call == null || !call.systemWide
                || isDomesticDirectHost(destHost) || !isLocalMasqueReadyForSystemWide(call)
                || !canAcceptSystemWideWorkerPair()) {
            return false;
        }
        Socket mSock = tryDialLocalMasqueForSystemWide(call, destHost, destPort, timeoutMs);
        if (mSock == null) return false;
        recordMasqueL3Failover(destHost, destHost);
        if (!call.track(mSock)) {
            closeQuietly(mSock);
            return false;
        }
        try {
            mSock.setSoTimeout(0);
        } catch (Throwable ignored) {}
        boolean started = pipeLocalMasqueAsync(client, mSock, call, false, false, initialPayload);
        if (!started) {
            call.untrackUpstream(mSock);
            closeQuietly(mSock);
        }
        return started;
    }

    private static boolean pipeLocalMasqueAsync(final Socket client, final Socket masqueSock,
                                                final CallListener call, final boolean telegramTarget,
                                                final boolean mainDc, final byte[] initialPayload) {
        return executeWorker(() -> pipeLocalMasque(client, masqueSock, call, telegramTarget, mainDc, initialPayload),
                true);
    }

    private static void pipeLocalMasque(final Socket client, final Socket masqueSock,
                                        final CallListener call, final boolean telegramTarget,
                                        final boolean mainDc) {
        pipeLocalMasque(client, masqueSock, call, telegramTarget, mainDc, null);
    }

    private static void pipeLocalMasque(final Socket client, final Socket masqueSock,
                                        final CallListener call, final boolean telegramTarget,
                                        final boolean mainDc, final byte[] initialPayload) {
        final ActiveSession tracked = registerActiveSession(client, masqueSock, telegramTarget, mainDc, true);
        final java.util.concurrent.CountDownLatch rxDone = new java.util.concurrent.CountDownLatch(1);
        try {
            if (initialPayload != null && initialPayload.length > 0) {
                OutputStream moutInit = masqueSock.getOutputStream();
                moutInit.write(initialPayload, 0, initialPayload.length);
                moutInit.flush();
                tracked.onClientTx(safeElapsedRealtime(), initialPayload.length);
            }
        } catch (Throwable initErr) {
            unregisterActiveSession(tracked);
            closeQuietly(masqueSock);
            closeQuietly(client);
            if (call != null) call.done(client, masqueSock);
            return;
        }
        if (!executeWorker(() -> {
            byte[] rxBuf = borrowRelayBuffer();
            try {
                InputStream min = masqueSock.getInputStream();
                OutputStream cout = client.getOutputStream();
                int n;
                while ((n = min.read(rxBuf)) != -1) {
                    tracked.onUpstreamRx(safeElapsedRealtime());
                    cout.write(rxBuf, 0, n);
                    flushIfDrained(min, cout);
                }
            } catch (Throwable ignored) {
            } finally {
                recycleRelayBuffer(rxBuf);
                try { client.shutdownOutput(); } catch (Throwable ignored) {}
                rxDone.countDown();
            }
        }, true)) {
            unregisterActiveSession(tracked);
            closeQuietly(masqueSock);
            closeQuietly(client);
            if (call != null) call.done(client, masqueSock);
            return;
        }
        byte[] txBuf = borrowRelayBuffer();
        try {
            InputStream cin = client.getInputStream();
            OutputStream mout = masqueSock.getOutputStream();
            int n;
            while ((n = cin.read(txBuf)) != -1) {
                tracked.onClientTx(safeElapsedRealtime(), n);
                mout.write(txBuf, 0, n);
                flushIfDrained(cin, mout);
            }
        } catch (Throwable ignored) {
        } finally {
            recycleRelayBuffer(txBuf);
            try { masqueSock.shutdownOutput(); } catch (Throwable ignored) {}
        }
        try {
            rxDone.await(3_000L, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } finally {
            unregisterActiveSession(tracked);
            closeQuietly(masqueSock);
            closeQuietly(client);
            if (call != null) call.done(client, masqueSock);
        }
    }

    /**
     * Bidirectional stream pipe over a Layer-2 L3 relay socket. Fragments any initial TLS
     * ClientHello across SNI (defeating carrier TSPU SNI DPI inside plaintext SOCKS5 tunnels)
     * while forwarding MTProto obfuscated2 verbatim, never falsely clears
     * {@code strictL3WhitelistDetected}, and refreshes {@code lastL3RelaySuccessAt} on live bytes.
     */
    private static void pipeViaL3Relay(final Socket client, final Socket relayDest,
                                       final CallListener call, final long generation,
                                       final byte[] initialPayload, final int initialLen,
                                       final boolean telegramTarget) {
        pipeViaL3Relay(client, relayDest, call, generation, initialPayload, initialLen, telegramTarget, false, null, 0);
    }

    private static void pipeViaL3Relay(final Socket client, final Socket relayDest,
                                       final CallListener call, final long generation,
                                       final byte[] initialPayload, final int initialLen,
                                       final boolean telegramTarget, final boolean mainDc) {
        pipeViaL3Relay(client, relayDest, call, generation, initialPayload, initialLen, telegramTarget, mainDc, null, 0);
    }

    private static void pipeViaL3Relay(final Socket client, final Socket relayDest,
                                       final CallListener call, final long generation,
                                       final byte[] initialPayload, final int initialLen,
                                       final boolean telegramTarget, final boolean mainDc,
                                       final String targetHost, final int targetPort) {
        final long startEpoch = currentNetworkEpoch();
        final boolean isSysWide = (call != null && call.systemWide);
        tuneSocketBuffers(client);
        tuneSocketBuffers(relayDest);
        try { client.setSoTimeout(0); } catch (Throwable ignored) {}
        try { relayDest.setSoTimeout(0); } catch (Throwable ignored) {}
        final String relayLabel = l3RelayLabelsBySocket.remove(relayDest);
        final ColgramProxyChain.Relay deferredSuccessRelay = l3DeferredSuccessRelayBySocket.remove(relayDest);
        final String relayHost;
        final int relayPort;
        if (relayLabel != null && !relayLabel.isEmpty()) {
            int colon = relayLabel.lastIndexOf(':');
            if (colon > 0 && colon + 1 < relayLabel.length()) {
                relayHost = relayLabel.substring(0, colon);
                int parsedPort = 0;
                try { parsedPort = Integer.parseInt(relayLabel.substring(colon + 1)); } catch (NumberFormatException ignored) {}
                relayPort = parsedPort;
            } else {
                relayHost = null;
                relayPort = 0;
            }
        } else {
            relayHost = null;
            relayPort = 0;
        }
        final boolean encryptedLoopbackRelay = (relayHost != null && isLoopbackHost(relayHost));
        final boolean fromPreconnectPool = Boolean.TRUE.equals(l3PreconnectedPoolSockets.remove(relayDest));
        final boolean nonWssTarget = (targetHost != null && targetPort > 0 && isNonWssEndpoint(targetHost, targetPort));
        final java.util.concurrent.atomic.AtomicBoolean firstReplySeen =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicBoolean clientClosedFirst =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicBoolean clientSentPayload =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.CountDownLatch clientPayloadLatch =
                new java.util.concurrent.CountDownLatch(1);
        final ActiveSession tracked = registerActiveSession(client, relayDest, telegramTarget, mainDc, isSysWide);
        tracked.viaL3Relay = true;
        if (relayHost != null && relayPort > 0) {
            ColgramProxyChain.recordRelayStreamDelta(relayHost, relayPort, 1);
        }

        if (!executeWorker(() -> {
            try {
                OutputStream dout = relayDest.getOutputStream();
                boolean inspectedObf2Header = false;
                if (initialPayload != null && initialLen > 0) {
                    if (telegramTarget && initialLen >= 64) {
                        int rawDc = ColgramTelegramWsBridge.extractRawDcFromObfuscated2(initialPayload, initialLen);
                        tracked.updateMainDcFromObfuscated2RawDc(rawDc);
                        inspectedObf2Header = true;
                    }
                    tracked.onClientTx(safeElapsedRealtime(), initialLen);
                    tracked.writingUpstream = true;
                    try {
                        writeFirstPayloadForL3Relay(dout, initialPayload, initialLen, encryptedLoopbackRelay, telegramTarget);
                    } finally {
                        tracked.writingUpstream = false;
                        tracked.onClientTx(safeElapsedRealtime(), 0);
                    }
                    clientSentPayload.set(true);
                    clientPayloadLatch.countDown();
                    if (call == null && isCurrentListener(generation)) toTargetBytes.addAndGet(initialLen);
                } else if (!telegramTarget) {
                    byte[] first = ColgramInitialPacketReader.readInitialPacket(client, 2048, 8192, 60, 180);
                    if (first.length > 0) {
                        tracked.onClientTx(safeElapsedRealtime(), first.length);
                        tracked.writingUpstream = true;
                        try {
                            writeFirstPayloadForL3Relay(dout, first, first.length, encryptedLoopbackRelay, false);
                        } finally {
                            tracked.writingUpstream = false;
                            tracked.onClientTx(safeElapsedRealtime(), 0);
                        }
                        clientSentPayload.set(true);
                        clientPayloadLatch.countDown();
                        if (call == null && isCurrentListener(generation)) toTargetBytes.addAndGet(first.length);
                    }
                } else {
                    // For Telegram non-WSS targets (e.g. FakeTLS temp DC), inspect the initial chunk
                    // so FakeTLS / encrypted loopback streams are always forwarded byte-verbatim.
                    byte[] first = ColgramInitialPacketReader.readInitialPacket(client, 64, 4096, 60, 180);
                    if (first.length > 0) {
                        if (first.length >= 64) {
                            int rawDc = ColgramTelegramWsBridge.extractRawDcFromObfuscated2(first, first.length);
                            tracked.updateMainDcFromObfuscated2RawDc(rawDc);
                            inspectedObf2Header = true;
                        }
                        tracked.onClientTx(safeElapsedRealtime(), first.length);
                        tracked.writingUpstream = true;
                        try {
                            writeFirstPayloadForL3Relay(dout, first, first.length, encryptedLoopbackRelay, true);
                        } finally {
                            tracked.writingUpstream = false;
                            tracked.onClientTx(safeElapsedRealtime(), 0);
                        }
                        clientSentPayload.set(true);
                        clientPayloadLatch.countDown();
                        if (call == null && isCurrentListener(generation)) toTargetBytes.addAndGet(first.length);
                    }
                }
                InputStream cin = client.getInputStream();
                byte[] buf = borrowRelayBuffer();
                byte[] hdrAccum = (telegramTarget && !inspectedObf2Header) ? new byte[64] : null;
                int hdrAccumLen = 0;
                try {
                    int n;
                    while ((n = cin.read(buf)) != -1) {
                        if (hdrAccum != null && !inspectedObf2Header) {
                            int copy = Math.min(64 - hdrAccumLen, n);
                            System.arraycopy(buf, 0, hdrAccum, hdrAccumLen, copy);
                            hdrAccumLen += copy;
                            if (hdrAccumLen >= 64) {
                                int rawDc = ColgramTelegramWsBridge.extractRawDcFromObfuscated2(hdrAccum, 64);
                                tracked.updateMainDcFromObfuscated2RawDc(rawDc);
                                inspectedObf2Header = true;
                            }
                        }
                        tracked.onClientTx(safeElapsedRealtime(), n);
                        tracked.writingUpstream = true;
                        try {
                            dout.write(buf, 0, n);
                            flushIfDrained(cin, dout);
                        } finally {
                            tracked.writingUpstream = false;
                            tracked.onClientTx(safeElapsedRealtime(), 0);
                        }
                        if (clientSentPayload.compareAndSet(false, true)) {
                            clientPayloadLatch.countDown();
                        }
                        if (call == null && isCurrentListener(generation)) toTargetBytes.addAndGet(n);
                    }
                    clientClosedFirst.set(true);
                } finally {
                    recycleRelayBuffer(buf);
                }
            } catch (Throwable ignored) {
                if (!firstReplySeen.get()) {
                    clientClosedFirst.set(true);
                }
            } finally {
                clientPayloadLatch.countDown();
                try { relayDest.shutdownOutput(); } catch (Throwable ignored) {}
            }
        }, isSysWide)) {
            if (relayHost != null && relayPort > 0) {
                ColgramProxyChain.recordRelayStreamDelta(relayHost, relayPort, -1);
            }
            unregisterActiveSession(tracked);
            closeQuietly(relayDest);
            abortClientSocketFast(client);
            if (call != null) call.done(client, relayDest);
            return;
        }

        if (!executeWorker(() -> {
            byte[] buf = null;
            try {
                if (telegramTarget && !clientSentPayload.get()) {
                    try {
                        clientPayloadLatch.await(3_000L, java.util.concurrent.TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
                InputStream din = relayDest.getInputStream();
                OutputStream cout = client.getOutputStream();
                buf = borrowRelayBuffer();
                int n;
                if (telegramTarget) {
                    int firstReadTimeoutMs = l3RelayFirstReadTimeoutMs(encryptedLoopbackRelay);
                    // Wait cleanly after client init before timing out silent MTProto L3 relays.
                    n = ColgramFirstResponseReader.readFirst(relayDest, buf, firstReadTimeoutMs);
                } else {
                    n = din.read(buf);
                }
                if (n > 0) {
                    firstReplySeen.set(true);
                    if (targetHost != null && targetPort > 0) {
                        clearSilentNonWssEndpoint(targetHost, targetPort);
                    }
                    if (encryptedLoopbackRelay) {
                        resetLoopbackBridgeFailStreak();
                    }
                    if (deferredSuccessRelay != null && targetHost != null && targetPort > 0) {
                        recordL3RelaySuccess(deferredSuccessRelay, targetHost, targetPort);
                    }
                    if (telegramTarget) {
                        l3RawMtprotoSilentStreak.set(0);
                        lastL3RawMtprotoSilentAtMs = 0L;
                    }
                    if (relayHost != null && relayPort > 0) {
                        ColgramProxyChain.recordRelaySuccess(relayHost, relayPort);
                        l3RelayFailWindowStartMs.remove(normalizeRelayKey(relayHost, relayPort));
                    }
                    long rxNow = safeElapsedRealtime();
                    tracked.onUpstreamRx(rxNow);
                    lastL3RelaySuccessAt = rxNow;
                    if (call == null) publishUpstream(generation, UPSTREAM_REPLY);
                    if (call == null && isCurrentListener(generation)) {
                        addFromTargetBytes(n);
                        if (tracked.mainDc) recordMainDcRx(n, rxNow);
                    }
                    cout.write(buf, 0, n);
                    cout.flush();
                    while ((n = din.read(buf)) != -1) {
                        long chunkNow = safeElapsedRealtime();
                        tracked.onUpstreamRx(chunkNow);
                        lastL3RelaySuccessAt = chunkNow;
                        if (call == null && isCurrentListener(generation)) {
                            addFromTargetBytes(n);
                            if (tracked.mainDc) recordMainDcRx(n, chunkNow);
                        }
                        cout.write(buf, 0, n);
                        flushIfDrained(din, cout);
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                recycleRelayBuffer(buf);
                if (relayHost != null && relayPort > 0) {
                    ColgramProxyChain.recordRelayStreamDelta(relayHost, relayPort, -1);
                }
                onMainDcUpstreamClosedUnexpectedly(tracked, clientClosedFirst.get());
                unregisterActiveSession(tracked);
                if (!firstReplySeen.get() && !clientClosedFirst.get()
                        && startEpoch == currentNetworkEpoch()) {
                    if (nonWssTarget) {
                        recordSilentNonWssEndpointFailure(targetHost, targetPort);
                    } else if (telegramTarget && !fromPreconnectPool) {
                        l3RawMtprotoSilentStreak.incrementAndGet();
                        lastL3RawMtprotoSilentAtMs = safeElapsedRealtime();
                        boolean mainDcRecycleTarget = tracked.mainDc && isMainDcRecycleTarget(targetHost, false);
                        penalizeL3Relay(relayLabel, mainDcRecycleTarget);
                    }
                }
                closeQuietly(relayDest);
                boolean rstClient = (!firstReplySeen.get() && !clientClosedFirst.get())
                        || (telegramTarget && !clientClosedFirst.get()
                                && (tracked.mainDc || tracked.firstUnansweredTxAtMs > 0L));
                if (rstClient) {
                    abortClientSocketFast(client);
                } else {
                    closeQuietly(client);
                }
                if (call != null) call.done(client, relayDest);
                if (call == null && isCurrentListener(generation)) completedRelays.incrementAndGet();
            }
        }, isSysWide)) {
            if (relayHost != null && relayPort > 0) {
                ColgramProxyChain.recordRelayStreamDelta(relayHost, relayPort, -1);
            }
            unregisterActiveSession(tracked);
            closeQuietly(relayDest);
            abortClientSocketFast(client);
            if (call != null) call.done(client, relayDest);
        }
    }

    // ==================================================================================
    // Desync strategies
    // ==================================================================================
    //
    // Colgram used to hardcode exactly ONE strategy: split the first packet at a fixed
    // offset with fixed 3 ms sleeps. Two problems with that:
    //
    //   * A fixed offset is the easiest possible thing for a DPI to learn. Real bypass
    //     tools randomise it.
    //   * Which technique gets through depends on the operator's TSPU. One strategy that
    //     works on one ISP does nothing on another's - so a single hardcoded strategy
    //     means "works for some people, silently does nothing for everyone else".
    //
    // So: several strategies, rotated per connection, with automatic probing. A connection
    // that carries real traffic back from the target counts as a success and the current
    // strategy is kept; one that closes without the target ever answering counts as a
    // failure and after a couple of those we move to the next strategy. That is the same
    // core idea as ByeDPI's strategy search, which is what makes those tools work without
    // per-ISP hand-tuning.

    private static final int STRATEGY_COUNT = 17;
    /** Fail a TCP-open-but-silent endpoint promptly; leave headroom inside tgnet's 8s timeout. */
    private static final int FIRST_REPLY_TIMEOUT_MS = 750;
    private static final int TELEGRAM_DIAL_BUDGET_MS = 1100;
    private static final int CELLULAR_FIRST_REPLY_TIMEOUT_MS = 1800;
    private static final int CELLULAR_TELEGRAM_DIAL_BUDGET_MS = 2400;
    static final int PROXY_HOP_FIRST_REPLY_TIMEOUT_MS = 3500;
    static final byte PROXY_HOP_BYPASS_METHOD = (byte) 0x81;
    private static volatile boolean cellularNetwork = false;

    public static void setCellularNetwork(boolean cellular) {
        if (isNetPulseV2() && !hasActiveCallOrSystemDpiListener()) {
            cellularNetwork = cellular;
            return;
        }
        boolean changed = (cellularNetwork != cellular);
        cellularNetwork = cellular;
        ColgramTelegramWsBridge.setCellularNetwork(cellular);
        ColgramDohResolver.setCellularNetwork(cellular);
        if (changed) {
            ColgramDohResolver.clearConnectionPool();
            synchronized (ColgramDpiBypass.class) {
                currentStrategy = cellular ? cellularPreferredStrategy : wifiPreferredStrategy;
                java.util.Arrays.fill(strategyCycleStepsByBucket, 0);
            }
            int savedFrag = cellular ? cellularWssFragHint : wifiWssFragHint;
            if (savedFrag >= 0) {
                int savedSni = cellular ? cellularWssSniHint : wifiWssSniHint;
                ColgramTelegramWsBridge.restoreBypassHint(cellular, savedFrag, savedSni);
            }
        }
    }

    public static boolean isCellularNetwork() {
        return cellularNetwork;
    }

    private static int firstReplyTimeoutMs() {
        return cellularNetwork ? CELLULAR_FIRST_REPLY_TIMEOUT_MS : FIRST_REPLY_TIMEOUT_MS;
    }

    static int firstReplyTimeoutMs(boolean isProxyHop) {
        int base = firstReplyTimeoutMs();
        return isProxyHop ? Math.max(PROXY_HOP_FIRST_REPLY_TIMEOUT_MS, base) : base;
    }

    private static int telegramDialBudgetMs() {
        return cellularNetwork ? CELLULAR_TELEGRAM_DIAL_BUDGET_MS : TELEGRAM_DIAL_BUDGET_MS;
    }

    static final int STRATEGY_SPLIT_1                    = 0;  // Fast 1B + SNI mid TCP split (Wi-Fi default, 0ms RTO)
    static final int STRATEGY_NATIVE_DISORDER_TLSREC     = 1;  // Exact ByeDPI -d1 -r1+s
    static final int STRATEGY_NATIVE_FAKE_TTL5_TLSREC    = 2;  // Native sendfile fake RU SNI (max.ru) TTL=5 + 2-rec
    static final int STRATEGY_NATIVE_OOB_DISORDER_TLSREC = 3;  // Fallback mobile -o1 -d1 -r1+s (byte-1 OOB + TTL=1)
    static final int STRATEGY_NATIVE_FAKE_TTL3_TLSREC    = 4;  // Native sendfile fake (vk.com) TTL=3 + 2-rec
    static final int STRATEGY_NATIVE_FAKE_TTL8_TLSREC    = 5;  // Native sendfile fake (gosuslugi.ru) TTL=8 + 2-rec
    static final int STRATEGY_NATIVE_MSS_CLAMP_TLSREC    = 6;  // Dedicated fallback: TCP_MAXSEG=88 + windowClamp=2048 + 2-rec TLS SNI split
    static final int STRATEGY_NATIVE_DISORDER_SNI        = 7;  // Native byte-preserving IP_TTL=1 disorder at SNI mid (-d1+s)
    static final int STRATEGY_TLS_2REC_SNI               = 8;  // Pure RFC-valid 2-record TLS SNI split (carrier-safe)
    static final int STRATEGY_TLS_3REC_SNI               = 9;  // Pure RFC-valid 3-record TLS SNI split (carrier-safe)
    static final int STRATEGY_NATIVE_FAKE_TTL10_DISORDER = 10; // Fallback: fake (yandex.ru) TTL=10 + mid IP_TTL=1 disorder
    static final int STRATEGY_NATIVE_MSS64_OOB1_TLSREC   = 11; // Dedicated fallback: TCP_MAXSEG=88 (clamped >=88) + OOB + -r1+s + wclamp
    static final int STRATEGY_NATIVE_OOB1_ONLY_TLSREC    = 12; // Demoted parallel lane: -o1 -r1+s (never sole cellular default!)
    static final int STRATEGY_NATIVE_MULTI_SPLIT_TLSREC  = 13; // Carrier-safe cellular default: MODE_MULTI_SPLIT_SNI (0 OOB, 0 TTL=1, 0 MSS, 0 wclamp)
    static final int STRATEGY_NATIVE_COMPACT_4_RECORD    = 14; // Carrier-safe MODE_COMPACT_4_RECORD (4-send SNI split, 0 OOB, 0 TTL=1)
    static final int STRATEGY_NATIVE_HDR2_SNI2_BULK      = 15; // Carrier-safe MODE_HDR2_SNI2_BULK (2B TLS hdr + SNI+2 + bulk tail, 0 OOB, 0 TTL=1)
    static final int STRATEGY_PLAIN_TLS                  = 16; // Unmodified plain TLS fallback (MODE_PLAIN, 0 TLS record split, 0 OOB, 0 TTL=1)

    private static final int[] WIFI_LADDER = {
            // Wave 1: disorder + multi-split + 1B split (prevents pure-split home ISP 16KB stalls)
            STRATEGY_NATIVE_DISORDER_TLSREC,
            STRATEGY_NATIVE_MULTI_SPLIT_TLSREC,
            STRATEGY_SPLIT_1,
            // Wave 2: multi-hop fake TTL=8 (gosuslugi.ru), OOB1, 2-rec TLS SNI
            STRATEGY_NATIVE_FAKE_TTL8_TLSREC,
            STRATEGY_NATIVE_OOB1_ONLY_TLSREC,
            STRATEGY_TLS_2REC_SNI,
            // Wave 3: fake TTL=5 (max.ru), OOB+disorder, fake TTL=3 (vk.com)
            STRATEGY_NATIVE_FAKE_TTL5_TLSREC,
            STRATEGY_NATIVE_OOB_DISORDER_TLSREC,
            STRATEGY_NATIVE_FAKE_TTL3_TLSREC,
            // Wave 4: compact 4-rec, hdr2+sni2, MSS=88 fallback
            STRATEGY_NATIVE_COMPACT_4_RECORD,
            STRATEGY_NATIVE_HDR2_SNI2_BULK,
            STRATEGY_NATIVE_MSS_CLAMP_TLSREC,
            // Wave 5: remaining fallbacks + plain TLS last
            STRATEGY_NATIVE_FAKE_TTL10_DISORDER,
            STRATEGY_TLS_3REC_SNI,
            STRATEGY_NATIVE_DISORDER_SNI,
            STRATEGY_NATIVE_MSS64_OOB1_TLSREC,
            STRATEGY_PLAIN_TLS
    };

    private static final int[] CELLULAR_LADDER = {
            // Wave 1: TSPU-defeating multi-split + short fake TTL=3 + disorder
            STRATEGY_NATIVE_MULTI_SPLIT_TLSREC,
            STRATEGY_NATIVE_FAKE_TTL3_TLSREC,
            STRATEGY_NATIVE_DISORDER_TLSREC,
            // Wave 2: 2-rec TLS SNI, multi-hop fake TTL=8 (gosuslugi.ru), compact 4-rec
            STRATEGY_TLS_2REC_SNI,
            STRATEGY_NATIVE_FAKE_TTL8_TLSREC,
            STRATEGY_NATIVE_COMPACT_4_RECORD,
            // Wave 3: hdr2+sni2, fake TTL=5, demoted OOB1 (kept out of Wave 1)
            STRATEGY_NATIVE_HDR2_SNI2_BULK,
            STRATEGY_NATIVE_FAKE_TTL5_TLSREC,
            STRATEGY_NATIVE_OOB1_ONLY_TLSREC,
            // Wave 4: OOB+disorder, fake TTL=10 + disorder (yandex.ru), MSS=88+wclamp fallback
            STRATEGY_NATIVE_OOB_DISORDER_TLSREC,
            STRATEGY_NATIVE_FAKE_TTL10_DISORDER,
            STRATEGY_NATIVE_MSS_CLAMP_TLSREC,
            // Wave 5: remaining fallbacks + plain TLS last
            STRATEGY_TLS_3REC_SNI,
            STRATEGY_SPLIT_1,
            STRATEGY_NATIVE_DISORDER_SNI,
            STRATEGY_NATIVE_MSS64_OOB1_TLSREC,
            STRATEGY_PLAIN_TLS
    };

    private static final int[] YOUTUBE_STREAMING_LADDER = {
            // Wave 1: multi-split + GGC-safe FAKE_TTL3 (3-5 hop ISP caches) + staggered disorder
            // (CG86 cellular/hotspot ordering; OOB1 and FAKE_TTL5 kept out of Wave 1 on metered/hotspots)
            STRATEGY_NATIVE_MULTI_SPLIT_TLSREC,
            STRATEGY_NATIVE_FAKE_TTL3_TLSREC,
            STRATEGY_NATIVE_DISORDER_TLSREC,
            // Wave 2: FAKE_TTL5, OOB1, OOB+disorder
            STRATEGY_NATIVE_FAKE_TTL5_TLSREC,
            STRATEGY_NATIVE_OOB1_ONLY_TLSREC,
            STRATEGY_NATIVE_OOB_DISORDER_TLSREC,
            // Wave 3: FAKE_TTL8 after TTL3/TTL5, 2-rec, compact 4-rec
            STRATEGY_NATIVE_FAKE_TTL8_TLSREC,
            STRATEGY_TLS_2REC_SNI,
            STRATEGY_NATIVE_COMPACT_4_RECORD,
            // Wave 4+: remaining (MSS=88 auto-excluded by skipMssClamp)
            STRATEGY_NATIVE_HDR2_SNI2_BULK,
            STRATEGY_SPLIT_1,
            STRATEGY_NATIVE_FAKE_TTL10_DISORDER,
            STRATEGY_TLS_3REC_SNI,
            STRATEGY_NATIVE_DISORDER_SNI,
            STRATEGY_PLAIN_TLS
    };

    private static final int[] YOUTUBE_STREAMING_WIFI_LADDER = {
            // Wave 1: home Wi-Fi TSPU-defeating disorder + short fake TTL=3/TTL=5 (beats 16KB video throttle)
            STRATEGY_NATIVE_DISORDER_TLSREC,
            STRATEGY_NATIVE_FAKE_TTL3_TLSREC,
            STRATEGY_NATIVE_FAKE_TTL5_TLSREC,
            // Wave 2: OOB+disorder, multi-hop fake TTL=8, OOB1
            STRATEGY_NATIVE_OOB_DISORDER_TLSREC,
            STRATEGY_NATIVE_FAKE_TTL8_TLSREC,
            STRATEGY_NATIVE_OOB1_ONLY_TLSREC,
            // Wave 3: multi-split, 2-rec, compact 4-rec
            STRATEGY_NATIVE_MULTI_SPLIT_TLSREC,
            STRATEGY_TLS_2REC_SNI,
            STRATEGY_NATIVE_COMPACT_4_RECORD,
            // Wave 4+: remaining (MSS=88 auto-excluded by skipMssClamp)
            STRATEGY_NATIVE_HDR2_SNI2_BULK,
            STRATEGY_SPLIT_1,
            STRATEGY_NATIVE_FAKE_TTL10_DISORDER,
            STRATEGY_TLS_3REC_SNI,
            STRATEGY_NATIVE_DISORDER_SNI,
            STRATEGY_PLAIN_TLS
    };

    private static final int[] VIDEO_ESCALATION_STRATEGIES = {
            STRATEGY_NATIVE_DISORDER_TLSREC,
            STRATEGY_NATIVE_OOB1_ONLY_TLSREC,
            STRATEGY_NATIVE_FAKE_TTL5_TLSREC,
            STRATEGY_NATIVE_OOB_DISORDER_TLSREC,
            STRATEGY_NATIVE_FAKE_TTL3_TLSREC
    };

    private static final int[] JAVA_ONLY_LADDER = {
            STRATEGY_SPLIT_1,
            STRATEGY_NATIVE_MULTI_SPLIT_TLSREC,
            STRATEGY_TLS_2REC_SNI,
            STRATEGY_PLAIN_TLS,
            STRATEGY_TLS_3REC_SNI,
            STRATEGY_NATIVE_COMPACT_4_RECORD,
            STRATEGY_NATIVE_HDR2_SNI2_BULK,
            STRATEGY_NATIVE_DISORDER_TLSREC,
            STRATEGY_NATIVE_OOB1_ONLY_TLSREC,
            STRATEGY_NATIVE_OOB_DISORDER_TLSREC
    };

    private static volatile int wifiPreferredStrategy = STRATEGY_SPLIT_1;
    private static volatile int cellularPreferredStrategy = STRATEGY_NATIVE_MULTI_SPLIT_TLSREC;

    private static int defaultStrategyForNetwork(boolean cellular) {
        if (cellular && ColgramNativeDesync.isAvailable()) {
            return STRATEGY_NATIVE_MULTI_SPLIT_TLSREC;
        }
        return STRATEGY_SPLIT_1;
    }

    static int[] activeLadderFor(boolean cellular, boolean nativeAvail) {
        if (!nativeAvail) return JAVA_ONLY_LADDER;
        return cellular ? CELLULAR_LADDER : WIFI_LADDER;
    }

    static int mssClampForStrategy(int strategy) {
        // Linux TCP_MIN_MSS is 88; 64 always fails setsockopt(TCP_MAXSEG) with EINVAL.
        if (strategy == STRATEGY_NATIVE_MSS_CLAMP_TLSREC
                || strategy == STRATEGY_NATIVE_MSS64_OOB1_TLSREC) {
            return 88;
        }
        return 0;
    }

    static int windowClampForStrategy(int strategy) {
        // Pre-SYN TCP_WINDOW_CLAMP forces tiny/zero Window Scale permanently for the TCP session.
        // Keep it strictly on dedicated fallback lanes (MSS-clamped), never on primary chat/media lanes!
        switch (strategy) {
            case STRATEGY_NATIVE_MSS_CLAMP_TLSREC:
            case STRATEGY_NATIVE_MSS64_OOB1_TLSREC:
                return 2048;
            default:
                return 0;
        }
    }

    private static int initialMssForHost(String host) {
        int strat = pickStrategyForHost(baseDomainKey(host));
        return mssClampForStrategy(strat);
    }

    static boolean isHostStrategyConfirmed(String hostKey, boolean cellular) {
        if (hostKey == null || hostKey.isEmpty()) return false;
        HostStrategyState state = hostStrategies.get(scopedHostKey(hostKey, cellular));
        return state != null && state.confirmed;
    }

    private static String scopedHostKey(String hostKey, boolean cellular) {
        if (hostKey == null || hostKey.isEmpty()) return "";
        return (cellular ? "C:" : "W:") + hostKey;
    }

    private static final class HostStrategyState {
        volatile int strategy;
        volatile int consecutiveFails = 0;
        volatile boolean confirmed = false;
        volatile long updatedAtMs;

        HostStrategyState(int initial) {
            this.strategy = initial;
            this.updatedAtMs = safeElapsedRealtime();
        }
    }

    private static final int MAX_HOST_STRATEGIES = 512;
    static final int MAX_SNI_HOST_STRATEGIES = 512;
    static final long SNI_HOST_STRATEGY_TTL_MS = 30L * 60_000L;
    private static final java.util.Map<String, HostStrategyState> hostStrategies =
            new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * Bounded LRU cache (512 entries, 30m TTL) keyed by full SNI hostname so multi-tenant CDN
     * subdomains (googleapis.com, cloudfront.net, fastly.net, etc.) learn their own strategy
     * without polluting shared base domains in {@code hostStrategies} or flooding 3-way waves.
     */
    private static final Object SNI_STRATEGY_LOCK = new Object();
    private static final java.util.LinkedHashMap<String, HostStrategyState> sniHostStrategies =
            new java.util.LinkedHashMap<String, HostStrategyState>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, HostStrategyState> eldest) {
                    return size() > MAX_SNI_HOST_STRATEGIES;
                }
            };

    private static boolean isCacheableMultiTenantSni(String sni) {
        if (sni == null || sni.isEmpty()) return false;
        String h = normalizeDomainArg(sni);
        if (h.isEmpty() || ColgramDohResolver.isIpLiteral(h)) return false;
        if (!ColgramPolymorphicStealth.isMultiTenantSharedDomain(h)) return false;
        int firstDot = h.indexOf('.');
        int lastDot = h.lastIndexOf('.');
        // Require a tenant subdomain (at least 3 labels, e.g. storage.googleapis.com), never bare suffix.
        return firstDot > 0 && lastDot > firstDot;
    }

    static void clearSniHostStrategies() {
        synchronized (SNI_STRATEGY_LOCK) {
            sniHostStrategies.clear();
        }
    }

    static int sniHostStrategyCountForTest() {
        synchronized (SNI_STRATEGY_LOCK) {
            return sniHostStrategies.size();
        }
    }

    static HostStrategyState lookupSniStrategyState(String sniHost, boolean cellular, long nowMs) {
        if (!isCacheableMultiTenantSni(sniHost)) return null;
        String key = scopedHostKey(normalizeDomainArg(sniHost), cellular);
        synchronized (SNI_STRATEGY_LOCK) {
            HostStrategyState st = sniHostStrategies.get(key);
            if (st == null) return null;
            if (st.updatedAtMs > 0L && nowMs >= st.updatedAtMs
                    && (nowMs - st.updatedAtMs) > SNI_HOST_STRATEGY_TTL_MS) {
                sniHostStrategies.remove(key);
                return null;
            }
            return st;
        }
    }

    static boolean isSniStrategyConfirmed(String sniHost, boolean cellular) {
        HostStrategyState st = lookupSniStrategyState(sniHost, cellular, safeElapsedRealtime());
        return st != null && st.confirmed;
    }

    static boolean isSniStrategyConfirmedAt(String sniHost, boolean cellular, long nowMs) {
        HostStrategyState st = lookupSniStrategyState(sniHost, cellular, nowMs);
        return st != null && st.confirmed;
    }

    static void reportSniStrategyResult(String sniHost, int strategy, boolean carried, long expectedEpoch) {
        reportSniStrategyResultAt(sniHost, strategy, carried, expectedEpoch, safeElapsedRealtime());
    }

    static void reportSniStrategyResultAt(String sniHost, int strategy, boolean carried,
                                          long expectedEpoch, long nowMs) {
        if (expectedEpoch >= 0L && expectedEpoch != networkEpoch.get()) {
            return;
        }
        if (!isCacheableMultiTenantSni(sniHost)) {
            return;
        }
        boolean cell = cellularNetwork;
        String normSni = normalizeDomainArg(sniHost);
        if (carried && mssClampForStrategy(strategy) > 0 && isStreamingOrVoiceDomain(normSni)) {
            return;
        }
        String key = scopedHostKey(normSni, cell);
        synchronized (SNI_STRATEGY_LOCK) {
            HostStrategyState state = sniHostStrategies.get(key);
            if (state == null) {
                if (!carried) return;
                state = new HostStrategyState(strategy);
                state.updatedAtMs = nowMs;
                state.confirmed = true;
                sniHostStrategies.put(key, state);
                return;
            }
            if (carried) {
                state.strategy = strategy;
                state.consecutiveFails = 0;
                state.confirmed = true;
                state.updatedAtMs = nowMs;
            } else if (state.strategy == strategy) {
                state.consecutiveFails++;
                int limit = state.confirmed ? (cell ? 3 : 2) : 1;
                if (state.consecutiveFails >= limit) {
                    int[] ladder = ColgramNativeDesync.isAvailable()
                            ? (isYoutubeStreamingDomain(normSni)
                                    ? (cell ? YOUTUBE_STREAMING_LADDER : YOUTUBE_STREAMING_WIFI_LADDER)
                                    : (cell ? CELLULAR_LADDER : WIFI_LADDER))
                            : JAVA_ONLY_LADDER;
                    state.strategy = nextInLadder(ladder, strategy);
                    state.consecutiveFails = 0;
                    state.confirmed = false;
                    state.updatedAtMs = nowMs;
                }
            }
        }
    }

    static String baseDomainKey(String sniOrHost) {
        if (sniOrHost == null || sniOrHost.isEmpty()) return "";
        String h = sniOrHost.trim().toLowerCase(java.util.Locale.US);
        if (ColgramDohResolver.isIpLiteral(h)) return h;
        int lastDot = h.lastIndexOf('.');
        if (lastDot <= 0) return h;
        int prevDot = h.lastIndexOf('.', lastDot - 1);
        return prevDot > 0 ? h.substring(prevDot + 1) : h;
    }

    private static final String[] NO_MSS_CLAMP_DOMAINS = {
            "googlevideo.com", "youtube.com", "youtubei.googleapis.com", "play.googleapis.com",
            "ytimg.com", "ggpht.com", "youtu.be",
            "discord.com", "discordapp.com", "discord.media", "discordapp.net",
            "twitch.tv", "ttvnw.net", "instagram.com", "cdninstagram.com", "fbcdn.net"
    };

    private static final String[] VIDEO_STREAM_STALL_DOMAINS = {
            "googlevideo.com"
    };

    private static final String[] YOUTUBE_STREAMING_DOMAINS = {
            "googlevideo.com", "youtube.com", "youtubei.googleapis.com", "youtu.be"
    };

    private static final String[] DOMESTIC_DIRECT_DOMAINS = {
            "vk.com", "userapi.com", "vk.me",
            "ya.ru", "yandex.net", "yastatic.net",
            "mail.ru", "gosuslugi.ru", "sberbank.ru",
            "ozon.ru", "wildberries.ru", "avito.ru",
            "tbank.ru", "alfabank.ru", "rutube.ru",
            "kinopoisk.ru", "dzen.ru", "2gis.ru", "dns-shop.ru"
    };

    private static String normalizeDomainArg(String host) {
        if (host == null) return "";
        String h = host.trim().toLowerCase(java.util.Locale.US);
        while (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        return h;
    }

    private static boolean matchesDomainList(String normalizedHost, String[] domains) {
        if (normalizedHost.isEmpty()) return false;
        for (String d : domains) {
            if (normalizedHost.equals(d) || normalizedHost.endsWith("." + d)) {
                return true;
            }
        }
        return false;
    }

    static boolean isStreamingOrVoiceDomain(String hostKey) {
        return matchesDomainList(normalizeDomainArg(hostKey), NO_MSS_CLAMP_DOMAINS);
    }

    static boolean isVideoStreamStallDomain(String hostKey) {
        return matchesDomainList(normalizeDomainArg(hostKey), VIDEO_STREAM_STALL_DOMAINS);
    }

    static boolean isYoutubeStreamingDomain(String hostKey) {
        String h = normalizeDomainArg(hostKey);
        return matchesDomainList(h, VIDEO_STREAM_STALL_DOMAINS)
                || matchesDomainList(h, YOUTUBE_STREAMING_DOMAINS);
    }

    static boolean isWeakThrottleSusceptibleStrategy(int strategy) {
        return strategy == STRATEGY_PLAIN_TLS
                || strategy == STRATEGY_SPLIT_1
                || strategy == STRATEGY_NATIVE_MULTI_SPLIT_TLSREC;
    }

    static int escalateFromWeakVideoStrategy(int currentStrategy, boolean nativeAvail) {
        if (!nativeAvail) {
            return currentStrategy == STRATEGY_NATIVE_DISORDER_TLSREC
                    ? STRATEGY_NATIVE_OOB1_ONLY_TLSREC
                    : STRATEGY_NATIVE_DISORDER_TLSREC;
        }
        for (int i = 0; i < VIDEO_ESCALATION_STRATEGIES.length; i++) {
            if (VIDEO_ESCALATION_STRATEGIES[i] == currentStrategy) {
                return VIDEO_ESCALATION_STRATEGIES[(i + 1) % VIDEO_ESCALATION_STRATEGIES.length];
            }
        }
        return VIDEO_ESCALATION_STRATEGIES[0];
    }

    static void demoteAndEscalateVideoStrategy(String hostKey, String sniHost,
                                                int weakStrategy, long expectedEpoch) {
        if (expectedEpoch >= 0L && expectedEpoch != networkEpoch.get()) {
            return;
        }
        boolean cell = cellularNetwork;
        int next = escalateFromWeakVideoStrategy(weakStrategy, ColgramNativeDesync.isAvailable());
        long now = safeElapsedRealtime();
        if (hostKey != null && !hostKey.isEmpty()
                && !ColgramPolymorphicStealth.isMultiTenantSharedDomain(hostKey)) {
            String scoped = scopedHostKey(hostKey, cell);
            HostStrategyState state = hostStrategies.computeIfAbsent(scoped, k -> new HostStrategyState(next));
            synchronized (state) {
                state.strategy = next;
                state.consecutiveFails = 0;
                state.confirmed = false;
                state.updatedAtMs = now;
            }
        }
        if (isCacheableMultiTenantSni(sniHost)) {
            String sniKey = scopedHostKey(normalizeDomainArg(sniHost), cell);
            synchronized (SNI_STRATEGY_LOCK) {
                HostStrategyState state = sniHostStrategies.get(sniKey);
                if (state == null) {
                    state = new HostStrategyState(next);
                    state.confirmed = false;
                    state.updatedAtMs = now;
                    sniHostStrategies.put(sniKey, state);
                } else {
                    state.strategy = next;
                    state.consecutiveFails = 0;
                    state.confirmed = false;
                    state.updatedAtMs = now;
                }
            }
        }
    }

    static boolean isDomesticDirectHost(String host) {
        String h = normalizeDomainArg(host);
        if (h.isEmpty() || ColgramDohResolver.isIpLiteral(h)) return false;
        if (h.endsWith(".ru") || h.endsWith(".xn--p1ai") || h.endsWith(".su")) {
            return true;
        }
        return matchesDomainList(h, DOMESTIC_DIRECT_DOMAINS);
    }

    /**
     * Builds an ordered, deduplicated strategy plan (up to {@code maxAttempts}) for in-session
     * transparent replay: starts with the host's pinned strategy for this network type, then the
     * network-wide confirmed winner, then the cellular or Wi-Fi ladder.
     */
    static int[] buildReplayPlan(String hostKey, boolean cellular, boolean nativeAvail, int maxAttempts) {
        return buildReplayPlanForSni(hostKey, null, cellular, nativeAvail, maxAttempts);
    }

    static int[] buildReplayPlanForSni(String hostKey, String sniHost, boolean cellular,
                                       boolean nativeAvail, int maxAttempts) {
        int cap = Math.max(1, Math.min(maxAttempts, STRATEGY_COUNT));
        int[] out = new int[cap];
        int count = 0;
        boolean skipMssClamp = isStreamingOrVoiceDomain(hostKey)
                || (sniHost != null && isStreamingOrVoiceDomain(sniHost));
        boolean isYtStream = isYoutubeStreamingDomain(hostKey)
                || (sniHost != null && isYoutubeStreamingDomain(sniHost));
        int[] ladder = !nativeAvail ? JAVA_ONLY_LADDER
                : (isYtStream
                        ? (cellular ? YOUTUBE_STREAMING_LADDER : YOUTUBE_STREAMING_WIFI_LADDER)
                        : (cellular ? CELLULAR_LADDER : WIFI_LADDER));

        HostStrategyState sniState = lookupSniStrategyState(sniHost, cellular, safeElapsedRealtime());
        if (sniState != null
                && isStrategyAllowed(sniState.strategy, nativeAvail)
                && (!skipMssClamp || mssClampForStrategy(sniState.strategy) == 0)) {
            out[count++] = sniState.strategy;
        }

        HostStrategyState hostState = (hostKey != null && !hostKey.isEmpty())
                ? hostStrategies.get(scopedHostKey(hostKey, cellular))
                : null;
        if (count < cap && hostState != null
                && isStrategyAllowed(hostState.strategy, nativeAvail)
                && (!skipMssClamp || mssClampForStrategy(hostState.strategy) == 0)
                && !containsInt(out, count, hostState.strategy)) {
            out[count++] = hostState.strategy;
        }

        int netPref = cellular ? cellularPreferredStrategy : wifiPreferredStrategy;
        if (count < cap
                && !(isYtStream && sniState == null && hostState == null)
                && isStrategyAllowed(netPref, nativeAvail)
                && (!skipMssClamp || mssClampForStrategy(netPref) == 0)
                && !containsInt(out, count, netPref)) {
            out[count++] = netPref;
        }

        for (int candidate : ladder) {
            if (count >= cap) break;
            if ((!skipMssClamp || mssClampForStrategy(candidate) == 0)
                    && !containsInt(out, count, candidate)) {
                out[count++] = candidate;
            }
        }
        return count == cap ? out : java.util.Arrays.copyOf(out, count);
    }

    private static boolean isStrategyAllowed(int strat, boolean nativeAvail) {
        if (strat < 0 || strat >= STRATEGY_COUNT) return false;
        if (nativeAvail) return true;
        return strat == STRATEGY_SPLIT_1 || strat == STRATEGY_NATIVE_MULTI_SPLIT_TLSREC
                || strat == STRATEGY_PLAIN_TLS
                || strat == STRATEGY_NATIVE_COMPACT_4_RECORD
                || strat == STRATEGY_NATIVE_HDR2_SNI2_BULK
                || strat == STRATEGY_TLS_2REC_SNI || strat == STRATEGY_TLS_3REC_SNI
                || strat == STRATEGY_NATIVE_DISORDER_TLSREC
                || strat == STRATEGY_NATIVE_OOB1_ONLY_TLSREC
                || strat == STRATEGY_NATIVE_OOB_DISORDER_TLSREC;
    }

    private static boolean containsInt(int[] arr, int len, int val) {
        for (int i = 0; i < len; i++) {
            if (arr[i] == val) return true;
        }
        return false;
    }

    private static int pickStrategyForHost(String hostKey) {
        boolean cell = cellularNetwork;
        if (hostKey != null && !hostKey.isEmpty()
                && !ColgramPolymorphicStealth.isMultiTenantSharedDomain(hostKey)) {
            HostStrategyState state = hostStrategies.get(scopedHostKey(hostKey, cell));
            if (state != null) return state.strategy;
        }
        return cell && ColgramNativeDesync.isAvailable() ? cellularPreferredStrategy : pickStrategy();
    }

    static void reportHostStrategyResult(String hostKey, int strategy, boolean carried) {
        reportHostStrategyResult(hostKey, strategy, carried, false, -1L);
    }

    static void reportHostStrategyResult(String hostKey, int strategy, boolean carried, boolean promoteGlobal) {
        reportHostStrategyResult(hostKey, strategy, carried, promoteGlobal, -1L);
    }

    static void reportHostStrategyResult(String hostKey, int strategy, boolean carried,
                                         boolean promoteGlobal, long expectedEpoch) {
        if (expectedEpoch >= 0L && expectedEpoch != networkEpoch.get()) {
            return;
        }
        boolean cell = cellularNetwork;
        if (carried && mssClampForStrategy(strategy) == 0
                && strategy != STRATEGY_PLAIN_TLS
                && (promoteGlobal || (cell && strategy != STRATEGY_SPLIT_1))) {
            persistDesyncStrategyHint(cell, strategy);
            ColgramNetworkWinnerCache.recordDesyncWin(resolveAppContext(), strategy);
        }
        if (hostKey == null || hostKey.isEmpty()
                || ColgramPolymorphicStealth.isMultiTenantSharedDomain(hostKey)) {
            return;
        }
        if (carried && mssClampForStrategy(strategy) > 0 && isStreamingOrVoiceDomain(hostKey)) {
            return;
        }
        String scoped = scopedHostKey(hostKey, cell);
        HostStrategyState state = hostStrategies.get(scoped);
        if (state == null) {
            if (hostStrategies.size() >= MAX_HOST_STRATEGIES) {
                long now = safeElapsedRealtime();
                hostStrategies.entrySet().removeIf(e -> {
                    HostStrategyState st = e.getValue();
                    return st == null || (!st.confirmed && st.updatedAtMs > 0L
                            && (now - st.updatedAtMs) > HOST_STRATEGY_STALE_UNCONFIRMED_TTL_MS);
                });
                if (hostStrategies.size() >= MAX_HOST_STRATEGIES) {
                    hostStrategies.entrySet().removeIf(e -> e.getValue() == null || !e.getValue().confirmed);
                }
                if (hostStrategies.size() >= MAX_HOST_STRATEGIES) {
                    int drop = hostStrategies.size() / 2;
                    java.util.Iterator<java.util.Map.Entry<String, HostStrategyState>> it =
                            hostStrategies.entrySet().iterator();
                    while (drop > 0 && it.hasNext()) {
                        it.next();
                        it.remove();
                        drop--;
                    }
                }
            }
            state = hostStrategies.computeIfAbsent(scoped, k -> new HostStrategyState(strategy));
        }
        synchronized (state) {
            state.updatedAtMs = safeElapsedRealtime();
            if (carried) {
                state.strategy = strategy;
                state.consecutiveFails = 0;
                state.confirmed = true;
            } else if (state.strategy == strategy) {
                state.consecutiveFails++;
                int limit = state.confirmed ? (cell ? 3 : 2) : 1;
                if (state.consecutiveFails >= limit) {
                    int[] ladder = ColgramNativeDesync.isAvailable()
                            ? (isYoutubeStreamingDomain(hostKey)
                                    ? (cell ? YOUTUBE_STREAMING_LADDER : YOUTUBE_STREAMING_WIFI_LADDER)
                                    : (cell ? CELLULAR_LADDER : WIFI_LADDER))
                            : JAVA_ONLY_LADDER;
                    int next = nextInLadder(ladder, strategy);
                    state.strategy = next;
                    state.consecutiveFails = 0;
                    state.confirmed = false;
                    safeLogI("host=" + scoped + " strategy " + strategy + " failed -> next=" + next);
                }
            }
        }
    }

    private static int nextInLadder(int[] ladder, int current) {
        for (int i = 0; i < ladder.length; i++) {
            if (ladder[i] == current) return ladder[(i + 1) % ladder.length];
        }
        return ladder[0];
    }

    private static boolean isDesyncReplyTimeoutPort(int port) {
        return port == 443 || port == 80 || port == 853 || port == 8443
                || port == 2053 || port == 2083 || port == 2087 || port == 2096;
    }

    private static volatile int currentStrategy = STRATEGY_SPLIT_1;
    private static final int[] strategyFails = new int[STRATEGY_COUNT];
    private static final int[] strategyCycleStepsByBucket = new int[MAX_DC_BUCKETS];
    /** Consecutive dead connections before we try the next strategy. */
    private static final int FAILS_BEFORE_SWITCH = 1;
    /** Set once any strategy has carried real traffic back from the target. */
    private static volatile boolean strategyFound = false;

    /**
     * When a FULL cycle of strategies produced nothing, throttle new attempts.
     *
     * Without this the prober loops forever: Telegram retries, each retry opens a fresh
     * outbound connection, and if every strategy fails we keep cycling. That is a
     * connection storm against hosts that are not going to answer - and through an
     * emulator's NAT it starves the host machine's networking. Backing off lets Telegram's
     * own retry cadence take over instead of us amplifying it.
     */
    private static final java.util.concurrent.atomic.AtomicLongArray dcBackoffUntil =
            new java.util.concurrent.atomic.AtomicLongArray(MAX_DC_BUCKETS);
    private static final long STRATEGY_BACKOFF_MS = 3000L;
    private static final long MAX_BACKOFF_SLEEP_MS = 300L;

    /**
     * Whether any desync strategy has actually worked yet.
     *
     * ColgramProxyManager uses this to hold off rotating away from the local listener while
     * the strategy search is still running. Without it, the two features fight: onProxyError
     * fires on the first failed connection and the rotator abandons the listener before its
     * prober has tried anything.
     */
    public static boolean hasWorkingStrategy() {
        return strategyFound;
    }

    // ==================================================================================
    // Carriage counters
    // ==================================================================================

    private static final java.util.concurrent.atomic.AtomicLong toTargetBytes =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong fromTargetBytes =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicBoolean uiActiveNotifiedForRun =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static volatile long lastUiStatusPushMs = 0L;
    private static volatile Runnable uiStatusNotifyHookForTest = null;

    static void setUiStatusNotifyHookForTest(Runnable hook) {
        uiStatusNotifyHookForTest = hook;
    }

    private static void dispatchUiStatusPush() {
        Runnable hook = uiStatusNotifyHookForTest;
        if (hook != null) {
            try { hook.run(); } catch (Throwable ignored) {}
            return;
        }
        try {
            ColgramProxyManager.notifyProxySettingsChanged();
        } catch (Throwable ignored) {}
    }

    static void notifyUiBypassStatusChangedOnce() {
        if (uiActiveNotifiedForRun.compareAndSet(false, true)) {
            lastUiStatusPushMs = safeElapsedRealtime();
            dispatchUiStatusPush();
        }
    }

    static void notifyUiBypassStatusChangedDebounced() {
        long now = safeElapsedRealtime();
        long prev = lastUiStatusPushMs;
        if (uiActiveNotifiedForRun.compareAndSet(false, true) || prev == 0L || (now - prev) >= 1_200L) {
            lastUiStatusPushMs = now;
            dispatchUiStatusPush();
        }
    }

    static void addFromTargetBytes(long delta) {
        if (delta <= 0L) return;
        long prev = fromTargetBytes.getAndAdd(delta);
        if (prev == 0L) {
            notifyUiBypassStatusChangedOnce();
        }
    }
    private static final java.util.concurrent.atomic.AtomicLong mainDcFromTargetBytes =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong relayedConnections =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong completedRelays =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * What this listener has actually carried, rather than what it looks like from the outside.
     *
     * <p>Every earlier check of the bypass asked whether the port accepts a connection, which a
     * bound socket answers whether or not anything is ever relayed. That is the gap behind
     * "the bypass is on and Telegram still does not connect": the switch reads true, the socket
     * accepts, and no byte has ever crossed it. These counters are what close the gap, and they are
     * counted per direction so a front that only ever writes upstream cannot pass for one that
     * carries a conversation.
     */
    public static long bytesToTarget() {
        if (isNetPulseV2()) {
            return org.colgram.core.net.MasqueH2Engine.bytesToTarget();
        }
        return toTargetBytes.get();
    }

    public static long bytesFromTarget() {
        if (isNetPulseV2()) {
            return org.colgram.core.net.MasqueH2Engine.bytesFromTarget();
        }
        return fromTargetBytes.get();
    }

    public static long mainDcBytesFromTarget() {
        if (isNetPulseV2()) {
            return org.colgram.core.net.MasqueH2Engine.bytesFromTarget();
        }
        return mainDcFromTargetBytes.get();
    }

    public static boolean hasRecentRxWithin(long windowMs) {
        if (isNetPulseV2()) {
            return windowMs > 0L
                    && org.colgram.core.net.MasqueH2Engine.hasRecentFlowRxWithin(windowMs);
        }
        long last = lastRxTimestampMs.get();
        return last > 0L && windowMs > 0L && (safeElapsedRealtime() - last) <= windowMs;
    }

    public static void setMainDcHealthCallback(Runnable callback) {
        mainDcHealthCallback = callback;
    }

    static Runnable getMainDcHealthCallbackForTest() {
        return mainDcHealthCallback;
    }

    public static boolean hasRecentMainDcRxWithin(long windowMs) {
        if (isNetPulseV2()) {
            return windowMs > 0L
                    && org.colgram.core.net.MasqueH2Engine.hasRecentMainDcFlowRxWithin(windowMs);
        }
        return hasRecentMainDcRxWithinAt(safeElapsedRealtime(), windowMs);
    }

    static boolean hasRecentMainDcRxWithinAt(long nowMs, long windowMs) {
        long last = lastMainDcRxTimestampMs.get();
        return last > 0L && windowMs > 0L && nowMs >= last && (nowMs - last) <= windowMs;
    }

    public static boolean hasRecentMainDcOrPushRxWithin(long windowMs) {
        if (isNetPulseV2()) {
            return windowMs > 0L
                    && org.colgram.core.net.MasqueH2Engine.hasRecentMainDcFlowRxWithin(windowMs);
        }
        return hasRecentMainDcOrPushRxWithinAt(safeElapsedRealtime(), windowMs);
    }

    public static boolean hasRecentMainDcAppRxWithin(long windowMs) {
        return hasRecentMainDcOrPushRxWithinAt(safeElapsedRealtime(), windowMs);
    }

    public static boolean hasRecentMainDcControlRxWithin(long windowMs) {
        long last = lastMainDcControlRxTimestampMs.get();
        long nowMs = safeElapsedRealtime();
        return last > 0L && windowMs > 0L && nowMs >= last && (nowMs - last) <= windowMs;
    }

    static boolean hasRecentMainDcOrPushRxWithinAt(long nowMs, long windowMs) {
        if (windowMs <= 0L) return false;
        long last = Math.max(lastMainDcRxTimestampMs.get(), lastMainDcOrPushRxTimestampMs.get());
        return last > 0L && nowMs >= last && (nowMs - last) <= windowMs;
    }

    static void recordMainDcRxForTest(long nowMs) {
        lastMainDcRxTimestampMs.set(Math.max(0L, nowMs));
    }

    static void recordMainDcOrPushRxForTest(long nowMs) {
        lastMainDcOrPushRxTimestampMs.set(Math.max(0L, nowMs));
    }

    static void resetMainDcHealthCallbackStateForTest() {
        lastMainDcProactiveHealthCallbackAtMs.set(0L);
        mainDcProactiveCallbackStreak.set(0);
        lastMainDcImmediateHealthCallbackAtMs.set(0L);
        lastMainDcControlRxTimestampMs.set(0L);
    }

    private static void recordMainDcRx(long bytes, long nowMs) {
        if (bytes > 0L) {
            mainDcFromTargetBytes.addAndGet(bytes);
        }
        if (nowMs > 0L) {
            lastMainDcRxTimestampMs.set(nowMs);
            lastMainDcOrPushRxTimestampMs.set(nowMs);
        }
    }

    /** Connections the front opened an upstream socket for. */
    public static long relayedConnections() {
        if (isNetPulseV2()) {
            return org.colgram.core.net.MasqueH2Engine.relayedConnections();
        }
        return relayedConnections.get();
    }

    /** Relays that finished, whether the target answered or closed first. */
    public static long completedRelays() {
        return completedRelays.get();
    }

    /** Zero every counter, so a test can measure one run without restarting the listener. */
    public static void resetCarriageCounters() {
        toTargetBytes.set(0);
        fromTargetBytes.set(0);
        uiActiveNotifiedForRun.set(false);
        mainDcFromTargetBytes.set(0);
        relayedConnections.set(0);
        completedRelays.set(0);
        lastRxTimestampMs.set(0L);
        lastMainDcRxTimestampMs.set(0L);
        lastMainDcOrPushRxTimestampMs.set(0L);
        lastMainDcProactiveHealthCallbackAtMs.set(0L);
        mainDcProactiveCallbackStreak.set(0);
    }

    public static void resetRawFailureState() {
        resetDcTrackers();
        silentEndpoints.clear();
        silentEndpointCounts.clear();
        clearConnectionFailureBackoff();
    }

    private static synchronized int pickStrategy() {
        return currentStrategy;
    }

    /**
     * Record how a connection went and advance the strategy if this one keeps dying.
     *
     * `carried` is whether the TARGET ever sent us bytes. That is the honest signal: a
     * desync that the DPI rejects never gets a reply from the destination, so bytes
     * from the target is what separates "connected" from "screamed into the void".
     */
    private static synchronized void reportStrategyResult(int strategy, boolean carried, int dcBucket) {
        reportStrategyResult(strategy, carried, dcBucket, -1L);
    }

    private static synchronized void reportStrategyResult(int strategy, boolean carried,
                                                          int dcBucket, long expectedEpoch) {
        reportStrategyResultInternal(strategy, carried, dcBucket,
                activeLadderFor(cellularNetwork, ColgramNativeDesync.isAvailable()), expectedEpoch);
    }

    static synchronized void reportStrategyResultWithLadderForTest(int strategy, boolean carried,
                                                                   int dcBucket, int[] ladder) {
        reportStrategyResultInternal(strategy, carried, dcBucket, ladder, -1L);
    }

    static synchronized void reportStrategyResultForEpochForTest(int strategy, boolean carried,
                                                                 int dcBucket, int[] ladder, long expectedEpoch) {
        reportStrategyResultInternal(strategy, carried, dcBucket, ladder, expectedEpoch);
    }

    static synchronized int strategyFailCountForTest(int strategy) {
        return (strategy >= 0 && strategy < STRATEGY_COUNT) ? strategyFails[strategy] : -1;
    }

    static int hostStrategyCountForTest() {
        return hostStrategies.size();
    }

    static int l3RawMtprotoSilentStreakForTest() {
        return l3RawMtprotoSilentStreak.get();
    }

    static void setL3RawMtprotoSilentStreakForTest(int streak) {
        l3RawMtprotoSilentStreak.set(Math.max(0, streak));
    }

    static synchronized void resetStrategyStateForTest(boolean cellular, int initialStrategy) {
        cellularNetwork = cellular;
        java.util.Arrays.fill(strategyFails, 0);
        java.util.Arrays.fill(strategyCycleStepsByBucket, 0);
        strategyFound = false;
        if (cellular) cellularPreferredStrategy = initialStrategy;
        else wifiPreferredStrategy = initialStrategy;
        currentStrategy = initialStrategy;
        for (int i = 0; i < MAX_DC_BUCKETS; i++) {
            dcBackoffUntil.set(i, 0L);
        }
        hostStrategies.clear();
        clearSniHostStrategies();
    }

    static int cellularPreferredStrategyForTest() {
        return cellularPreferredStrategy;
    }

    static long dcBackoffUntilForTest(int dcBucket) {
        int bucket = (dcBucket >= 0 && dcBucket < MAX_DC_BUCKETS) ? dcBucket : 0;
        return dcBackoffUntil.get(bucket);
    }

    static long currentNetworkEpochForTest() {
        return currentNetworkEpoch();
    }

    static boolean isEndpointSilentForTest(String host, int port) {
        if (host == null) return false;
        return isSilentEndpointActive(host.toLowerCase(java.util.Locale.US) + ":" + port);
    }

    static void clearSilentEndpointsForTest() {
        silentEndpoints.clear();
        silentEndpointCounts.clear();
    }

    private static void safeLogD(String msg) {
        try {
            Log.d(TAG, msg);
        } catch (LinkageError | RuntimeException ignored) {}
    }

    private static void safeLogI(String msg) {
        try {
            Log.i(TAG, msg);
        } catch (LinkageError | RuntimeException ignored) {}
    }

    private static void safeLogW(String msg) {
        try {
            Log.w(TAG, msg);
        } catch (LinkageError | RuntimeException ignored) {}
    }

    private static void safeLogE(String msg, Throwable err) {
        try {
            Log.e(TAG, msg, err);
        } catch (LinkageError | RuntimeException ignored) {}
    }

    private static synchronized void reportStrategyResultInternal(int strategy, boolean carried,
                                                                  int dcBucket, int[] ladder,
                                                                  long expectedEpoch) {
        if (expectedEpoch >= 0L && expectedEpoch != networkEpoch.get()) return;
        if (strategy < 0 || strategy >= STRATEGY_COUNT || ladder == null || ladder.length == 0) return;
        int bucket = (dcBucket >= 0 && dcBucket < MAX_DC_BUCKETS) ? dcBucket : 0;
        if (carried) {
            strategyFails[strategy] = 0;
            strategyCycleStepsByBucket[bucket] = 0;
            strategyFound = true;
            if (bucket > 0) onDirectLayer1Success();
            dcBackoffUntil.set(bucket, 0L);
            persistDesyncStrategyHint(cellularNetwork, strategy);
            ColgramNetworkWinnerCache.recordDesyncWin(resolveAppContext(), strategy);
            if (currentStrategy != strategy) {
                currentStrategy = strategy;
                safeLogI("Desync strategy " + strategy + " works; pinning to it");
            }
            return;
        }
        strategyFails[strategy]++;
        int activePreferred = cellularNetwork ? cellularPreferredStrategy : wifiPreferredStrategy;
        int switchThreshold = (cellularNetwork && strategyFound) ? 3 : FAILS_BEFORE_SWITCH;
        if (strategyFails[strategy] >= switchThreshold
                && (currentStrategy == strategy || activePreferred == strategy)) {
            int next = nextInLadder(ladder, strategy);
            ColgramNetworkWinnerCache.demoteActiveDesyncStrategy(strategy);
            currentStrategy = next;
            if (cellularNetwork) cellularPreferredStrategy = next;
            else wifiPreferredStrategy = next;
            strategyFails[strategy] = 0;
            strategyCycleStepsByBucket[bucket]++;
            if (strategyCycleStepsByBucket[bucket] >= ladder.length) {
                strategyCycleStepsByBucket[bucket] = 0;
                // Full ladder cycle exhausted, nothing worked for this DC. Back off only this DC bucket
                // on a monotonic clock so a blocked DC (e.g. DC5) never stalls healthy DC2/DC4 traffic.
                dcBackoffUntil.set(bucket, safeElapsedRealtime() + STRATEGY_BACKOFF_MS);
                safeLogW("Full desync ladder (" + ladder.length + " strategies) exhausted for dcBucket="
                        + bucket + "; backing off " + STRATEGY_BACKOFF_MS + "ms");
            } else {
                safeLogI("Desync strategy " + strategy + " is not getting through; trying " + next
                        + " (dcBucket=" + bucket + " " + strategyCycleStepsByBucket[bucket] + "/" + ladder.length + ")");
            }
        }
    }

    /**
     * Parses a TLS 1.2/1.3 ClientHello (RFC 5246/8446) to find the exact byte span [start, end)
     * of the SNI hostname string (extension 0x0000). Works with BoringSSL/Chrome/Android GREASE
     * and post-quantum X25519MLKEM768 keyshares. Returns null if not a TLS ClientHello with SNI.
     */
    static int[] findTlsSniSpan(byte[] buf, int len) {
        return ColgramTlsMimic.findTlsSniSpan(buf, len);
    }

    /** Finds a safe split offset inside an HTTP/1.x Host: header line, or -1 if not HTTP. */
    private static int findHttpHostSplit(byte[] buf, int len) {
        if (buf == null || len < 16) return -1;
        // Quick check for GET / POST / HEAD / PUT / CONNECT / OPTIONS
        byte b0 = buf[0];
        if (b0 != 'G' && b0 != 'P' && b0 != 'H' && b0 != 'C' && b0 != 'O' && b0 != 'D') return -1;
        for (int i = 0; i < len - 8; i++) {
            if (buf[i] == '\n'
                    && (buf[i + 1] == 'H' || buf[i + 1] == 'h')
                    && (buf[i + 2] == 'o' || buf[i + 2] == 'O')
                    && (buf[i + 3] == 's' || buf[i + 3] == 'S')
                    && (buf[i + 4] == 't' || buf[i + 4] == 'T')
                    && buf[i + 5] == ':') {
                return Math.min(len - 1, i + 8);
            }
        }
        return -1;
    }

    /**
     * Writes a TLS ClientHello record split into TWO RFC-valid 0x16 TLS records right across
     * splitIdx (inside the SNI hostname), preserving any trailing pipelined bytes after the record.
     * Optional {@code splitFirstHeaderByte} also splits the very first byte of Record 1 on TCP.
     */
    static boolean writeTlsRecordSplitAt(OutputStream out, byte[] buf, int len, int splitIdx,
                                         boolean splitFirstHeaderByte) throws Exception {
        if (len < 12 || splitIdx <= 6) return false;
        int recLen = ((buf[3] & 0xFF) << 8) | (buf[4] & 0xFF);
        int recEnd = recLen + 5;
        if (recLen < 40 || recEnd > len || splitIdx >= recEnd - 1) return false;
        int firstPayload = splitIdx - 5;
        int secondPayload = recEnd - splitIdx;
        if (firstPayload <= 0 || secondPayload <= 0) return false;

        byte[] hdr1 = new byte[]{buf[0], buf[1], buf[2], (byte) ((firstPayload >>> 8) & 0xFF), (byte) (firstPayload & 0xFF)};
        byte[] hdr2 = new byte[]{buf[0], buf[1], buf[2], (byte) ((secondPayload >>> 8) & 0xFF), (byte) (secondPayload & 0xFF)};

        if (splitFirstHeaderByte) {
            out.write(hdr1, 0, 1);
            out.flush();
            out.write(hdr1, 1, 4);
        } else {
            out.write(hdr1);
        }
        out.write(buf, 5, firstPayload);
        out.flush();
        out.write(hdr2);
        out.write(buf, splitIdx, secondPayload);
        if (recEnd < len) {
            out.write(buf, recEnd, len - recEnd);
        }
        out.flush();
        return true;
    }

    /**
     * Writes a TLS ClientHello record split into THREE RFC-valid 0x16 TLS records across
     * {@code cut1} and {@code cut2} (both inside the SNI hostname).
     */
    static boolean writeTlsRecordSplit3(OutputStream out, byte[] buf, int len, int cut1, int cut2)
            throws Exception {
        if (len < 16 || cut1 <= 6 || cut2 <= cut1) return false;
        int recLen = ((buf[3] & 0xFF) << 8) | (buf[4] & 0xFF);
        int recEnd = recLen + 5;
        if (recLen < 40 || recEnd > len || cut2 >= recEnd - 1) return false;
        int p1 = cut1 - 5;
        int p2 = cut2 - cut1;
        int p3 = recEnd - cut2;
        if (p1 <= 0 || p2 <= 0 || p3 <= 0) return false;

        byte[] h1 = new byte[]{buf[0], buf[1], buf[2], (byte) ((p1 >>> 8) & 0xFF), (byte) (p1 & 0xFF)};
        byte[] h2 = new byte[]{buf[0], buf[1], buf[2], (byte) ((p2 >>> 8) & 0xFF), (byte) (p2 & 0xFF)};
        byte[] h3 = new byte[]{buf[0], buf[1], buf[2], (byte) ((p3 >>> 8) & 0xFF), (byte) (p3 & 0xFF)};

        out.write(h1);
        out.write(buf, 5, p1);
        out.flush();
        out.write(h2);
        out.write(buf, cut1, p2);
        out.flush();
        out.write(h3);
        out.write(buf, cut2, p3);
        if (recEnd < len) {
            out.write(buf, recEnd, len - recEnd);
        }
        out.flush();
        return true;
    }

    /**
     * Send the first client->target packet using the given desync strategy.
     *
     * When {@code dest} is a native ByeDPI socket ({@link ColgramNativeDesync.NativeSocket}),
     * strategies 1..7 and 9/13 invoke real Linux kernel desync inside libcolgramdesync.so:
     *   - IP_TTL=1 / IPV6_UNICAST_HOPS=1 out-of-order TCP disorder (`--disorder`)
     *   - sendfile()+mmap() low-TTL fake whitelisted RU ClientHello decoy (`--fake --ttl 3/5/8`)
     *   - TCP MSG_OOB + disorder + 2-record TLS SNI split (`-o1 -d1 -r1+s`)
     *   - TCP_MAXSEG=88 kernel MSS clamping + TLS record split
     *   - Multi-record SNI split + hybrid 7-segment SNI fragmentation (`MODE_HYBRID_MULTI_RECORD`)
     * When running on desktop JVM or without native library, falls back cleanly to RFC-valid
     * 2/3-record TLS SNI splits and TCP SNI segmentation with 0ms inter-segment stall.
     */
    private static final java.util.concurrent.atomic.AtomicInteger proxyHopModeSeq =
            new java.util.concurrent.atomic.AtomicInteger(0);

    static int selectProxyHopNativeMode(boolean isTls, boolean cellular, int seq) {
        if (!isTls || !cellular) {
            return ColgramNativeDesync.MODE_MULTI_SPLIT_SNI;
        }
        int slot = Math.floorMod(seq, 3);
        if (slot == 1) return ColgramNativeDesync.MODE_DISORDER;
        if (slot == 2) return ColgramNativeDesync.MODE_FAKE_TTL;
        return ColgramNativeDesync.MODE_MULTI_SPLIT_SNI;
    }

    /**
     * TCP-only byte-preserving segmentation for third-party proxy hops (SOCKS5, HTTP CONNECT, MTProto
     * FakeTLS). Never alters TLS records (no 2-record split) and never spawns duplicate ClientHello waves.
     */
    static void sendProxyHopDesynced(Socket dest, OutputStream out, byte[] buf, int len) throws Exception {
        if (buf == null || len <= 0) return;
        if (len == 1) {
            out.write(buf, 0, 1);
            out.flush();
            return;
        }
        boolean isTls = len > 5 && buf[0] == 0x16 && buf[1] == 0x03;
        int[] sni = isTls ? findTlsSniSpan(buf, len) : null;
        int split = -1;
        if (sni != null) {
            split = ColgramTlsMimic.findSldMidpoint(buf, sni[0], sni[1]);
        } else if (!isTls) {
            split = findHttpHostSplit(buf, len);
        }
        if (split <= 1 || split >= len) {
            split = Math.min(Math.max(2, len / 2), 16);
        }
        if (dest instanceof ColgramNativeDesync.NativeSocket && len > 2) {
            int mode = selectProxyHopNativeMode(isTls, cellularNetwork, proxyHopModeSeq.getAndIncrement());
            try {
                ((ColgramNativeDesync.NativeSocket) dest).sendProxyHopDesync(
                        buf, 0, len, split, mode, 3, cellularNetwork);
                return;
            } catch (Throwable ignored) {
                // Fall back cleanly to byte-preserving 3-chunk Java write.
            }
        }
        out.write(buf, 0, 1);
        out.flush();
        if (split > 1 && split < len) {
            out.write(buf, 1, split - 1);
            out.flush();
            out.write(buf, split, len - split);
            out.flush();
        } else {
            out.write(buf, 1, len - 1);
            out.flush();
        }
    }

    static int[] buildProxyHopFallbackModes(boolean isTls, boolean cellular) {
        if (isTls) {
            int first = selectProxyHopNativeMode(true, cellular, proxyHopModeSeq.getAndIncrement());
            if (first == ColgramNativeDesync.MODE_DISORDER) {
                return new int[]{
                        ColgramNativeDesync.MODE_DISORDER,
                        ColgramNativeDesync.MODE_MULTI_SPLIT_SNI,
                        ColgramNativeDesync.MODE_FAKE_TTL
                };
            }
            if (first == ColgramNativeDesync.MODE_FAKE_TTL) {
                return new int[]{
                        ColgramNativeDesync.MODE_FAKE_TTL,
                        ColgramNativeDesync.MODE_MULTI_SPLIT_SNI,
                        ColgramNativeDesync.MODE_DISORDER
                };
            }
            return new int[]{
                    ColgramNativeDesync.MODE_MULTI_SPLIT_SNI,
                    ColgramNativeDesync.MODE_DISORDER,
                    ColgramNativeDesync.MODE_FAKE_TTL
            };
        }
        return new int[]{
                ColgramNativeDesync.MODE_MULTI_SPLIT_SNI,
                ColgramNativeDesync.MODE_DISORDER
        };
    }

    static void sendProxyHopDesyncedWithMode(Socket dest, OutputStream out, byte[] buf, int len,
                                             int nativeMode) throws Exception {
        if (buf == null || len <= 0) return;
        if (len == 1) {
            out.write(buf, 0, 1);
            out.flush();
            return;
        }
        boolean isTls = len > 5 && buf[0] == 0x16 && buf[1] == 0x03;
        int[] sni = isTls ? findTlsSniSpan(buf, len) : null;
        int split = -1;
        if (sni != null) {
            split = ColgramTlsMimic.findSldMidpoint(buf, sni[0], sni[1]);
        } else if (!isTls) {
            split = findHttpHostSplit(buf, len);
        }
        if (split <= 1 || split >= len) {
            split = Math.min(Math.max(2, len / 2), 16);
        }
        if (dest instanceof ColgramNativeDesync.NativeSocket && len > 2) {
            try {
                ((ColgramNativeDesync.NativeSocket) dest).sendProxyHopDesync(
                        buf, 0, len, split, nativeMode, 3, cellularNetwork);
                return;
            } catch (Throwable ignored) {
                // Fall back cleanly to byte-preserving 3-chunk Java write.
            }
        }
        out.write(buf, 0, 1);
        out.flush();
        if (split > 1 && split < len) {
            out.write(buf, 1, split - 1);
            out.flush();
            out.write(buf, split, len - split);
            out.flush();
        } else {
            out.write(buf, 1, len - 1);
            out.flush();
        }
    }

    /** Maximum RFC 8446 record wire length emitted by PQ + PSK Seg-2 splitter (fits mobile 1280B TUN MTU and <1459B Ethernet MSS). */
    static final int PQ_PSK_MAX_RECORD_WIRE_BYTES = 1280;
    /** NetPulse PC parity: Seg-2 PSK / ML-KEM ClientHello split window up to 1459 B. */
    static final int PQ_PSK_SEG2_LIMIT_BYTES = 1459;

    /**
     * True for Post-Quantum ML-KEM ({@code X25519MLKEM768} / {@code X25519Kyber768}) OR large
     * TLS 1.3 PSK ({@code pre_shared_key} ext {@code 0x0029}) ClientHellos spanning Segment 2
     * (up to and past the 1459 B Ethernet MSS-1 boundary).
     */
    static boolean isPostQuantumOrPskClientHello(byte[] buf, int len) {
        if (buf == null || len < 64) return false;
        if (ColgramTlsMimic.isPostQuantumClientHello(buf, len)) return true;
        if (!ColgramTlsMimic.looksLikeClientHello(buf)) return false;
        int recEnd = ColgramTlsMimic.expectedClientHelloLength(buf, len);
        if (recEnd < 900 || len < recEnd) return false;
        // Scan for TLS 1.3 pre_shared_key extension (0x0029) or oversized Seg-2 ClientHello
        int limit = Math.min(len, recEnd);
        for (int i = 44; i + 3 < limit; i++) {
            if ((buf[i] & 0xFF) == 0x00 && (buf[i + 1] & 0xFF) == 0x29) {
                int extLen = ((buf[i + 2] & 0xFF) << 8) | (buf[i + 3] & 0xFF);
                if (extLen > 0 && i + 4 + extLen <= limit) {
                    return true;
                }
            }
        }
        return recEnd >= 1100;
    }

    /**
     * NetPulse PC-parity Post-Quantum {@code X25519MLKEM768} + PSK Seg-2 TLS 1.3 record splitter:
     * handles Segment-2 SNI offsets up to and beyond 1459 B AND oversized PSK tails while keeping
     * EVERY emitted RFC 8446 record strictly {@code <= 1280 B} (below TUN MTU and 1459 B Seg-2
     * ceiling) and splitting the SNI hostname cleanly at the SLD midpoint.
     */
    static byte[][] splitPostQuantumAndPskTlsRecords(byte[] buf, int len) {
        if (buf == null || len < 64) return null;
        int recEnd = ColgramTlsMimic.expectedClientHelloLength(buf, len);
        if (recEnd < 0 || len < recEnd) return null;
        int[] sni = ColgramTlsMimic.findTlsSniSpan(buf, recEnd);
        if (sni == null) return null;
        int sldMid = ColgramTlsMimic.findSldMidpoint(buf, sni[0], sni[1]);
        if (sldMid <= 6 || sldMid >= recEnd - 1) return null;
        int trailingLen = len - recEnd;

        java.util.ArrayList<Integer> cutList = new java.util.ArrayList<>(8);
        if (sldMid > 900) {
            // SNI sits in Segment 2 (after ML-KEM keyshare / extensions, e.g. offset 1200..1459+):
            // cut Segment 1 early (~72B) and step in <= 900B MTU-safe slices up to sldMid.
            cutList.add(Math.min(72, sldMid - 2));
            int cursor = 900;
            while (cursor < sldMid - 16) {
                cutList.add(cursor);
                cursor += 900;
            }
            cutList.add(sldMid);
        } else {
            int sniEarly = Math.min(sni[0] + 2, sldMid - 1);
            if (sniEarly > 6 && sniEarly < sldMid) {
                cutList.add(sniEarly);
            }
            cutList.add(sldMid);
        }
        // Slice any remaining ML-KEM / PSK tail past sldMid so NO record exceeds 1280 B wire length
        // (payload max 1275 B; use 900 B steps for comfortable headroom below TUN MTU & 1459 B MSS).
        int tailCursor = sldMid + 900;
        while (tailCursor < recEnd - 16) {
            cutList.add(tailCursor);
            tailCursor += 900;
        }

        int[] cuts = new int[cutList.size()];
        int valid = 0;
        int prev = 5;
        for (int i = 0; i < cutList.size(); i++) {
            int c = cutList.get(i);
            if (c > prev && c < recEnd - 1) {
                cuts[valid++] = c;
                prev = c;
            }
        }
        if (valid == 0) {
            return ColgramTlsMimic.splitPostQuantumTlsRecords(buf, len);
        }
        byte[][] out = new byte[valid + 1][];
        int pos = 5;
        for (int i = 0; i < valid; i++) {
            int c = cuts[i];
            int segLen = c - pos;
            byte[] r = new byte[5 + segLen];
            r[0] = buf[0];
            r[1] = buf[1];
            r[2] = buf[2];
            r[3] = (byte) ((segLen >>> 8) & 0xFF);
            r[4] = (byte) (segLen & 0xFF);
            System.arraycopy(buf, pos, r, 5, segLen);
            out[i] = r;
            pos = c;
        }
        int lastLen = recEnd - pos;
        byte[] last = new byte[5 + lastLen + trailingLen];
        last[0] = buf[0];
        last[1] = buf[1];
        last[2] = buf[2];
        last[3] = (byte) ((lastLen >>> 8) & 0xFF);
        last[4] = (byte) (lastLen & 0xFF);
        System.arraycopy(buf, pos, last, 5, lastLen);
        if (trailingLen > 0) {
            System.arraycopy(buf, recEnd, last, 5 + lastLen, trailingLen);
        }
        out[valid] = last;
        return out;
    }

    /**
     * NetPulse-parity Post-Quantum ML-KEM (X25519MLKEM768) + PSK TLS 1.3 Segment-1+2 splitter:
     * breaks oversized ClientHellos into RFC 8446 records below TUN MTU / 1459 B Seg-2 ceiling AND
     * splits SNI even when placed after the 1184B ML-KEM keyshare or inside a large PSK extension.
     */
    static boolean writePostQuantumTlsSplit(OutputStream out, byte[] buf, int len) throws java.io.IOException {
        if (out == null || buf == null || len <= 5) return false;
        if (!isPostQuantumOrPskClientHello(buf, len)) return false;
        byte[][] pqRecs = splitPostQuantumAndPskTlsRecords(buf, len);
        if (pqRecs == null || pqRecs.length < 2) {
            pqRecs = ColgramTlsMimic.splitPostQuantumTlsRecords(buf, len);
        }
        if (pqRecs == null || pqRecs.length < 2) return false;
        for (int i = 0; i < pqRecs.length; i++) {
            out.write(pqRecs[i]);
            out.flush();
        }
        return true;
    }

    static void sendDesynced(Socket dest, OutputStream out, byte[] buf, int len, int strategy)
            throws Exception {
        boolean isPqTls = (strategy != STRATEGY_PLAIN_TLS)
                && isPostQuantumOrPskClientHello(buf, len);
        // For Post-Quantum ML-KEM TLS 1.3 ClientHellos (>1100B, e.g. Chrome/YouTube/Discord on
        // Android 14+) using carrier-safe record/split strategies, use NetPulse-parity Segment-1+2
        // RFC 8446 record splitting so every record stays below 1280B TUN MTU and SNI splits cleanly.
        // CG68: Only short-circuit pure 2/3-record TLS splits (or non-native sockets) into plain Java split;
        // let native kernel desync (SPLIT_1, MULTI_SPLIT, COMPACT_4, HDR2_SNI2) apply real L4 desync on PQ ClientHellos!
        if (isPqTls && (strategy == STRATEGY_TLS_2REC_SNI
                || strategy == STRATEGY_TLS_3REC_SNI
                || !(dest instanceof ColgramNativeDesync.NativeSocket))) {
            if (writePostQuantumTlsSplit(out, buf, len)) {
                return;
            }
        }
        if (dest instanceof ColgramNativeDesync.NativeSocket && len > 2) {
            ColgramNativeDesync.NativeSocket ns = (ColgramNativeDesync.NativeSocket) dest;
            boolean cell = cellularNetwork;
            switch (strategy) {
                case STRATEGY_SPLIT_1:
                    // Native ByeDPI -s1 -r1+s: 1-byte kernel TCP split + 2-rec SNI split (normal SYN, zero OOB)
                    ns.sendDesynced(buf, 0, len, ColgramNativeDesync.MODE_SPLIT_BYTE1, 0, true, false, cell, 0);
                    return;
                case STRATEGY_NATIVE_DISORDER_TLSREC:
                    // Exact ByeDPI -d1 -r1+s (IP_TTL=1 on byte 0 + SNI+1 2-record split)
                    ns.sendDesynced(buf, 0, len, ColgramNativeDesync.MODE_DISORDER_BYTE1, 1, true, true, cell, 0);
                    return;
                case STRATEGY_NATIVE_FAKE_TTL5_TLSREC:
                    // LTE-safe sendfile fake max.ru TTL=5 + 2-record SNI split
                    ns.sendDesynced(buf, 0, len, ColgramNativeDesync.MODE_FAKE_TTL, 5, true, false, cell, 0);
                    return;
                case STRATEGY_NATIVE_OOB_DISORDER_TLSREC:
                    // Exact #1 RU mobile ByeDPI -o1 -d1 -r1+s (byte-1 MSG_OOB + IP_TTL=1 + SNI+1 2-record split)
                    ns.sendDesynced(buf, 0, len, ColgramNativeDesync.MODE_OOB_BYTE1_DISORDER, 1, true, true, cell, 1);
                    return;
                case STRATEGY_NATIVE_FAKE_TTL3_TLSREC:
                    // LTE-safe sendfile fake vk.com TTL=3 + 2-record SNI split
                    ns.sendDesynced(buf, 0, len, ColgramNativeDesync.MODE_FAKE_TTL, 3, true, false, cell, 1);
                    return;
                case STRATEGY_NATIVE_FAKE_TTL8_TLSREC:
                    // LTE-safe sendfile fake gosuslugi.ru (TTL=8 for multi-hop TSPU) + 2-record SNI split
                    ns.sendDesynced(buf, 0, len, ColgramNativeDesync.MODE_FAKE_TTL, 8, true, false, cell, 3);
                    return;
                case STRATEGY_NATIVE_MSS_CLAMP_TLSREC:
                    // TCP_MAXSEG=88 + 2-record SNI split
                    ns.sendDesynced(buf, 0, len, ColgramNativeDesync.MODE_MSS_SPLIT, 0, true, false, cell, 0);
                    return;
                case STRATEGY_NATIVE_DISORDER_SNI:
                    // Byte-preserving IP_TTL=1 disorder at SNI midpoint
                    ns.sendDesynced(buf, 0, len, ColgramNativeDesync.MODE_DISORDER, 1, false, false, cell, 0);
                    return;
                case STRATEGY_TLS_3REC_SNI:
                    // Hybrid 3-record TLS + 7-segment SNI fragmentation (zero OOB, zero TTL=1)
                    ns.sendDesynced(buf, 0, len, ColgramNativeDesync.MODE_HYBRID_MULTI_RECORD, 0, true, true, cell, 0);
                    return;
                case STRATEGY_NATIVE_FAKE_TTL10_DISORDER:
                    // Fallback: fake yandex.ru (TTL=10 for deep carrier TSPU) + middle-slice IP_TTL=1 disorder
                    ns.sendDesynced(buf, 0, len, ColgramNativeDesync.MODE_FAKE_TTL_DISORDER, 10, true, false, cell, 2);
                    return;
                case STRATEGY_NATIVE_MSS64_OOB1_TLSREC:
                    // TCP_MAXSEG=88 (clamped >=88) + byte-1 MSG_OOB + SNI+1 2-record split
                    ns.sendDesynced(buf, 0, len, ColgramNativeDesync.MODE_MSS_OOB_BYTE1, 0, true, true, cell, 4);
                    return;
                case STRATEGY_NATIVE_OOB1_ONLY_TLSREC:
                    // Demoted parallel lane: ByeDPI -o1 -r1+s (byte-1 MSG_OOB + SNI+1 2-record split, normal SYN)
                    ns.sendDesynced(buf, 0, len, ColgramNativeDesync.MODE_OOB_BYTE1_ONLY, 0, true, true, cell, 0);
                    return;
                case STRATEGY_NATIVE_MULTI_SPLIT_TLSREC:
                    // Carrier-safe cellular default: multi-split across SNI + 2-rec TLS split (zero OOB, zero TTL=1, normal SYN)
                    ns.sendDesynced(buf, 0, len, ColgramNativeDesync.MODE_MULTI_SPLIT_SNI, 0, true, true, cell, 0);
                    return;
                case STRATEGY_NATIVE_COMPACT_4_RECORD:
                    // Carrier-safe compact 4-send SNI record split (zero OOB, zero TTL=1, normal SYN)
                    ns.sendDesynced(buf, 0, len, ColgramNativeDesync.MODE_COMPACT_4_RECORD, 0, true, true, cell, 0);
                    return;
                case STRATEGY_NATIVE_HDR2_SNI2_BULK:
                    // Carrier-safe 2-byte TLS header + SNI prefix + SNI+2 + bulk tail (zero OOB, zero TTL=1)
                    ns.sendDesynced(buf, 0, len, ColgramNativeDesync.MODE_HDR2_SNI2_BULK, 0, true, true, cell, 0);
                    return;
                case STRATEGY_PLAIN_TLS:
                    // Unmodified plain TLS fallback (zero TLS record split, zero OOB, zero TTL=1)
                    ns.sendDesynced(buf, 0, len, ColgramNativeDesync.MODE_PLAIN, 0, false, false, cell, 0);
                    return;
                default:
                    break;
            }
        }

        if (strategy == STRATEGY_PLAIN_TLS) {
            out.write(buf, 0, len);
            out.flush();
            return;
        }

        boolean isTls = len > 5 && buf[0] == 0x16 && buf[1] == 0x03;
        int[] sni = isTls ? findTlsSniSpan(buf, len) : null;
        int httpSplit = (!isTls) ? findHttpHostSplit(buf, len) : -1;
        java.util.Random rnd = new java.util.Random();

        if (sni != null) {
            int sniStart = sni[0];
            int sniEnd = sni[1];
            int sniMid = ColgramTlsMimic.findSldMidpoint(buf, sniStart, sniEnd);
            switch (strategy) {
                case STRATEGY_SPLIT_1: {
                    // 1-byte TCP split + SNI middle split (100% byte-preserving; instant on Wi-Fi)
                    out.write(buf, 0, 1);
                    out.flush();
                    out.write(buf, 1, sniMid - 1);
                    out.flush();
                    out.write(buf, sniMid, len - sniMid);
                    out.flush();
                    return;
                }
                case STRATEGY_NATIVE_MULTI_SPLIT_TLSREC: {
                    // Carrier-safe 1B + 2-record TLS SNI split (zero MSG_OOB, zero TTL=1)
                    if (writeTlsRecordSplitAt(out, buf, len, sniMid, true)) return;
                    int cut1 = Math.min(sniStart + 2, sniMid - 1);
                    out.write(buf, 0, 1);
                    out.flush();
                    if (cut1 > 1) {
                        out.write(buf, 1, cut1 - 1);
                        out.flush();
                        out.write(buf, cut1, sniMid - cut1);
                    } else {
                        out.write(buf, 1, sniMid - 1);
                    }
                    out.flush();
                    out.write(buf, sniMid, len - sniMid);
                    out.flush();
                    return;
                }
                case STRATEGY_NATIVE_DISORDER_TLSREC:
                case STRATEGY_TLS_2REC_SNI:
                case STRATEGY_NATIVE_MSS_CLAMP_TLSREC: {
                    // RFC-valid 2-record TLS fragmentation directly across SNI midpoint
                    if (writeTlsRecordSplitAt(out, buf, len, sniMid, false)) return;
                    out.write(buf, 0, sniMid);
                    out.flush();
                    out.write(buf, sniMid, len - sniMid);
                    out.flush();
                    return;
                }
                case STRATEGY_NATIVE_FAKE_TTL5_TLSREC:
                case STRATEGY_NATIVE_FAKE_TTL3_TLSREC:
                case STRATEGY_NATIVE_FAKE_TTL10_DISORDER: {
                    // 1-byte TCP split of Record 1 + RFC-valid 2-record TLS split across SNI
                    if (writeTlsRecordSplitAt(out, buf, len, sniMid, true)) return;
                    out.write(buf, 0, 1);
                    out.flush();
                    out.write(buf, 1, sniMid - 1);
                    out.flush();
                    out.write(buf, sniMid, len - sniMid);
                    out.flush();
                    return;
                }
                case STRATEGY_TLS_3REC_SNI:
                case STRATEGY_NATIVE_FAKE_TTL8_TLSREC:
                case STRATEGY_NATIVE_COMPACT_4_RECORD: {
                    // RFC-valid 3-record TLS fragmentation across SNI+2 and SNI midpoint
                    int cut1 = Math.min(sniStart + 2, sniMid - 1);
                    if (writeTlsRecordSplit3(out, buf, len, cut1, sniMid)) return;
                    if (writeTlsRecordSplitAt(out, buf, len, sniMid, false)) return;
                    out.write(buf, 0, sniMid);
                    out.flush();
                    out.write(buf, sniMid, len - sniMid);
                    out.flush();
                    return;
                }
                case STRATEGY_NATIVE_HDR2_SNI2_BULK: {
                    // 2-byte TLS header + SNI+2 + bulk tail fallback (zero OOB, zero TTL=1)
                    int hdrSplit = Math.min(2, sniMid - 1);
                    int sniCut = Math.min(sniStart + 2, sniMid);
                    out.write(buf, 0, hdrSplit);
                    out.flush();
                    if (sniCut > hdrSplit) {
                        out.write(buf, hdrSplit, sniCut - hdrSplit);
                        out.flush();
                        out.write(buf, sniCut, len - sniCut);
                    } else {
                        out.write(buf, hdrSplit, len - hdrSplit);
                    }
                    out.flush();
                    return;
                }
                case STRATEGY_NATIVE_DISORDER_SNI: {
                    // 4-segment byte-preserving TCP SNI shatter
                    int cut1 = Math.min(sniStart + 1, sniMid - 1);
                    out.write(buf, 0, 1);
                    out.flush();
                    if (cut1 > 1) {
                        out.write(buf, 1, cut1 - 1);
                        out.flush();
                        out.write(buf, cut1, sniMid - cut1);
                    } else {
                        out.write(buf, 1, sniMid - 1);
                    }
                    out.flush();
                    out.write(buf, sniMid, len - sniMid);
                    out.flush();
                    return;
                }
                case STRATEGY_NATIVE_OOB_DISORDER_TLSREC:
                case STRATEGY_NATIVE_OOB1_ONLY_TLSREC:
                case STRATEGY_NATIVE_MSS64_OOB1_TLSREC:
                default: {
                    // Java MSG_OOB (sendUrgentData) inside SNI + SNI split fallback
                    int oobAt = Math.min(sniStart + 1, sniMid);
                    out.write(buf, 0, oobAt);
                    out.flush();
                    if (dest != null) {
                        try {
                            dest.sendUrgentData('a');
                        } catch (Throwable ignored) {}
                    }
                    out.write(buf, oobAt, len - oobAt);
                    out.flush();
                    return;
                }
            }
        }

        if (httpSplit > 1 && httpSplit < len) {
            byte[] mangled = ColgramTlsMimic.mangleHttpHostHeaderPolymorphic(buf, len);
            int splitCut = ColgramPolymorphicStealth.jitterSplitOffset(httpSplit, 1, len - 1);
            out.write(mangled, 0, splitCut);
            out.flush();
            out.write(mangled, splitCut, len - splitCut);
            out.flush();
            return;
        }

        switch (strategy) {
            case STRATEGY_NATIVE_MULTI_SPLIT_TLSREC:
            case STRATEGY_NATIVE_COMPACT_4_RECORD:
            case STRATEGY_NATIVE_HDR2_SNI2_BULK: {
                int cut2 = Math.min(len - 1, Math.max(2, 16));
                out.write(buf, 0, 1);
                out.flush();
                if (cut2 > 1 && cut2 < len) {
                    out.write(buf, 1, cut2 - 1);
                    out.flush();
                    out.write(buf, cut2, len - cut2);
                } else {
                    out.write(buf, 1, len - 1);
                }
                out.flush();
                break;
            }
            case STRATEGY_NATIVE_DISORDER_TLSREC:
            case STRATEGY_TLS_2REC_SNI: {
                int cut = 1 + rnd.nextInt(Math.max(1, Math.min(len - 1, 64)));
                out.write(buf, 0, cut);
                out.flush();
                out.write(buf, cut, len - cut);
                out.flush();
                break;
            }
            case STRATEGY_NATIVE_FAKE_TTL5_TLSREC:
            case STRATEGY_NATIVE_FAKE_TTL3_TLSREC: {
                int a = 1 + rnd.nextInt(Math.max(1, Math.min(len - 2, 32)));
                int b = a + 1 + rnd.nextInt(Math.max(1, len - a - 1));
                out.write(buf, 0, a);
                out.flush();
                out.write(buf, a, b - a);
                out.flush();
                out.write(buf, b, len - b);
                out.flush();
                break;
            }
            case STRATEGY_NATIVE_OOB_DISORDER_TLSREC:
            case STRATEGY_NATIVE_OOB1_ONLY_TLSREC:
            case STRATEGY_TLS_3REC_SNI: {
                if (isTls && len > 5) {
                    out.write(buf, 0, 5);
                    out.flush();
                    int mid = 5 + Math.min(20, len - 5);
                    out.write(buf, 5, mid - 5);
                    out.flush();
                    out.write(buf, mid, len - mid);
                    out.flush();
                } else {
                    out.write(buf, 0, 1);
                    out.flush();
                    out.write(buf, 1, len - 1);
                    out.flush();
                }
                break;
            }
            case STRATEGY_NATIVE_DISORDER_SNI: {
                out.write(buf, 0, 1);
                out.flush();
                if (len > 1) {
                    out.write(buf, 1, 1);
                    out.flush();
                }
                if (len > 2) {
                    out.write(buf, 2, len - 2);
                    out.flush();
                }
                break;
            }
            case STRATEGY_NATIVE_FAKE_TTL8_TLSREC:
            case STRATEGY_NATIVE_MSS_CLAMP_TLSREC: {
                int cut = 1 + rnd.nextInt(Math.max(1, Math.min(len - 1, 16)));
                out.write(buf, 0, cut);
                out.flush();
                out.write(buf, cut, len - cut);
                out.flush();
                break;
            }
            case STRATEGY_SPLIT_1:
            default: {
                out.write(buf, 0, 1);
                out.flush();
                out.write(buf, 1, len - 1);
                out.flush();
                break;
            }
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Pipe client <-> target, desyncing the first packet of the client->target direction.
     *
     * Only the first packet is desynced. Everything after the handshake is ordinary
     * stream traffic that a DPI has already stopped caring about, and mangling it would
     * cost throughput for no benefit.
     *
     * TLS records are fragmented without modifying a single byte. Rewriting a real ClientHello
     * here invalidates the client's TLS transcript; rewriting FakeTLS also invalidates its HMAC.
     */
    private static void pipeOverWebSocketAfterInit(final Socket client,
                                                   final ColgramTelegramWsBridge.WsSession session,
                                                   final ColgramTelegramWsBridge.Obfuscated2FrameSplitter splitter,
                                                   final CallListener call, final long generation) {
        pipeOverWebSocketAfterInit(client, session, splitter, call, generation, false);
    }

    private static void pipeOverWebSocketAfterInit(final Socket client,
                                                   final ColgramTelegramWsBridge.WsSession session,
                                                   final ColgramTelegramWsBridge.Obfuscated2FrameSplitter splitter,
                                                   final CallListener call, final long generation,
                                                   final boolean viaL3Relay) {
        tuneSocketBuffers(client);
        final java.util.concurrent.atomic.AtomicLong fromTarget =
                new java.util.concurrent.atomic.AtomicLong(0);
        final boolean mainDc = classifyMainDcFromObfuscated2(
                splitter != null ? splitter.rawDcId() : 0,
                !ColgramTelegramWsBridge.Obfuscated2FrameSplitter.isMediaDcId(
                        session.rawDcId != 0 ? session.rawDcId : session.dcId));
        final boolean isSysWide = (call != null && call.systemWide);
        final java.util.concurrent.atomic.AtomicBoolean clientClosedFirst =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final ActiveSession tracked = registerActiveSession(client, session, true, mainDc, isSysWide);
        tracked.viaL3Relay = viaL3Relay;
        tracked.onClientTx(safeElapsedRealtime(), 0);
        if (!executeWorker(() -> {
            byte[] buffer = null;
            try {
                InputStream cin = client.getInputStream();
                buffer = borrowHighSpeedRelayBuffer();
                int len;
                while (true) {
                    try {
                        len = cin.read(buffer);
                    } catch (java.io.IOException readErr) {
                        clientClosedFirst.set(true);
                        throw readErr;
                    }
                    if (len == -1) {
                        clientClosedFirst.set(true);
                        break;
                    }
                    tracked.onClientTx(safeElapsedRealtime(), len);
                    tracked.writingUpstream = true;
                    try {
                        splitter.feedToSession(buffer, 0, len, session);
                    } finally {
                        tracked.writingUpstream = false;
                    }
                    tracked.onClientTx(safeElapsedRealtime(), 0);
                    if (call == null && isCurrentListener(generation)) toTargetBytes.addAndGet(len);
                }
            } catch (Throwable ignored) {
                if (!clientClosedFirst.get() && client.isClosed()) {
                    clientClosedFirst.set(true);
                }
            } finally {
                recycleHighSpeedRelayBuffer(buffer);
                unregisterActiveSession(tracked);
                closeQuietly(client);
                closeQuietly(session);
            }
        }, isSysWide)) {
            unregisterActiveSession(tracked);
            closeQuietly(client);
            closeQuietly(session);
            if (call != null) call.done(client, null);
            return;
        }
        if (!executeWorker(() -> {
            try {
                OutputStream cout = client.getOutputStream();
                ColgramTelegramWsBridge.pumpUpstreamFrames(session, cout, count -> {
                    long rxNow = safeElapsedRealtime();
                    tracked.onUpstreamRx(rxNow);
                    if (call == null && isCurrentListener(generation)) {
                        addFromTargetBytes(count);
                        if (tracked.mainDc) recordMainDcRx(count, rxNow);
                    }
                    boolean first = fromTarget.getAndAdd(count) == 0L;
                    if (first) {
                        if (viaL3Relay) {
                            lastL3RelaySuccessAt = rxNow;
                            if (call == null) publishUpstream(generation, UPSTREAM_REPLY);
                            safeLogI("L3_WSS_REPLY_OK dc=" + session.dcId + " rawDc=" + session.rawDcId
                                    + " relay=" + session.edgeIp
                                    + " host=" + session.sniHost + " bytes=" + count + " (peek)");
                        } else {
                            if (session.requestedStartEpoch == 0L || session.requestedStartEpoch == currentNetworkEpoch()) {
                                onDirectLayer1Success();
                                ColgramTelegramWsBridge.onDirectMtprotoRxConfirmed(session);
                            }
                            int bucket = dcBucketForSignedDc(session.rawDcId != 0 ? session.rawDcId : session.dcId);
                            dcWsPreferred.set(bucket, 1);
                            dcBackoffUntil.set(bucket, 0L);
                            Log.i(TAG, "WS_REPLY_OK dc=" + session.dcId + " rawDc=" + session.rawDcId
                                    + " edge=" + session.edgeIp
                                    + " sni=" + session.sniHost + " bytes=" + count + " (sysdpi-peek)");
                        }
                    }
                }, () -> tracked.onUpstreamControlRx(safeElapsedRealtime()));
            } catch (Throwable ignored) {
            } finally {
                onMainDcUpstreamClosedUnexpectedly(tracked, clientClosedFirst.get());
                unregisterActiveSession(tracked);
                abortClientSocketFast(client);
                closeQuietly(session);
                if (call != null) call.done(client, null);
            }
        }, isSysWide)) {
            unregisterActiveSession(tracked);
            closeQuietly(client);
            closeQuietly(session);
            if (call != null) call.done(client, null);
        }
    }

    private static void pipeOverWebSocket(final Socket client, final ColgramTelegramWsBridge.WsSession session,
                                          final CallListener call, final long generation) {
        pipeOverWebSocket(client, session, call, generation, false);
    }

    private static ColgramTelegramWsBridge.WsSession tryRedialFreshPrewarmSession(
            Socket client, CallListener call, long generation, int targetDc, boolean forcePatchDc,
            ColgramDohResolver.SocketProtector protector,
            ColgramNativeDesync.FdProtector fdProtector,
            Object sendLock,
            java.util.concurrent.atomic.AtomicBoolean extraClientBytesSent,
            byte[] initCopy, int initCopyLen,
            java.util.concurrent.atomic.AtomicReference<ColgramTelegramWsBridge.WsSession> activeSessionRef,
            java.util.concurrent.atomic.AtomicReference<ColgramTelegramWsBridge.Obfuscated2FrameSplitter> splitterRef) {
        if (initCopy == null || initCopyLen < 64 || extraClientBytesSent.get()
                || !isSessionListenerAlive(call, generation) || client.isClosed()) {
            return null;
        }
        // CG50 P2: Dial strictly OUTSIDE sendLock with a bounded monotonic deadline so C2S never stalls 8-14s.
        long redialDeadlineMs = safeElapsedRealtime() + Math.min(4_500L, handleClientDialBudgetMs(cellularNetwork));
        ColgramTelegramWsBridge.WsSession fresh =
                ColgramTelegramWsBridge.dialFreshForDc(
                        targetDc, protector, fdProtector, shouldUseSoftProtectFallback(call), redialDeadlineMs);
        if (fresh == null) return null;
        fresh.forcePatchDc = forcePatchDc;
        synchronized (sendLock) {
            if (extraClientBytesSent.get() || !isSessionListenerAlive(call, generation) || client.isClosed()) {
                closeQuietly(fresh);
                return null;
            }
            byte[] replayInit = java.util.Arrays.copyOf(initCopy, initCopyLen);
            ColgramTelegramWsBridge.Obfuscated2FrameSplitter freshSplitter =
                    ColgramTelegramWsBridge.Obfuscated2FrameSplitter.create(
                            replayInit, initCopyLen, targetDc, forcePatchDc);
            if (freshSplitter == null) {
                closeQuietly(fresh);
                return null;
            }
            try {
                freshSplitter.feedInitAndTailToSession(replayInit, initCopyLen, fresh);
                splitterRef.set(freshSplitter);
                activeSessionRef.set(fresh);
                return fresh;
            } catch (Throwable t) {
                closeQuietly(fresh);
                return null;
            }
        }
    }

    private static void waitWhileFailoverOrInitPending(Object failoverMonitor,
                                                       boolean[] failoverInProgress,
                                                       boolean[] initPhasePending,
                                                       boolean waitForInit,
                                                       long maxWaitMs) {
        long deadlineMs = safeElapsedRealtime() + Math.max(0L, maxWaitMs);
        synchronized (failoverMonitor) {
            while (failoverInProgress[0] || (waitForInit && initPhasePending[0])) {
                long rem = deadlineMs - safeElapsedRealtime();
                if (rem <= 0L) break;
                try {
                    failoverMonitor.wait(rem);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    static boolean probeClientClosedQuick(Socket client, InputStream cin) {
        return client == null || client.isClosed() || !client.isConnected() || client.isInputShutdown();
    }

    private static void pipeOverWebSocket(final Socket client, final ColgramTelegramWsBridge.WsSession session,
                                          final CallListener call, final long generation,
                                          final boolean viaL3Relay) {
        pipeOverWebSocketWithPrefetch(client, session, call, generation, viaL3Relay, null);
    }

    private static void pipeOverWebSocketWithPrefetch(final Socket client, final ColgramTelegramWsBridge.WsSession session,
                                                      final CallListener call, final long generation,
                                                      final boolean viaL3Relay, final byte[] prefetchedInit) {
        tuneSocketBuffers(client);
        final int strategy = pickStrategy();
        final java.util.concurrent.atomic.AtomicLong fromTarget =
                new java.util.concurrent.atomic.AtomicLong(0);
        final java.util.concurrent.atomic.AtomicBoolean clientSentInit =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicBoolean clientClosedFirst =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicBoolean extraClientBytesSent =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicBoolean prewarmRetried =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicReference<ColgramTelegramWsBridge.WsSession> activeSessionRef =
                new java.util.concurrent.atomic.AtomicReference<>(session);
        final java.util.concurrent.atomic.AtomicReference<ColgramTelegramWsBridge.Obfuscated2FrameSplitter> splitterRef =
                new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<byte[]> initCopyRef =
                new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicInteger initCopyLenRef =
                new java.util.concurrent.atomic.AtomicInteger(0);
        final Object sendLock = new Object();
        final Object failoverMonitor = new Object();
        final boolean[] failoverInProgress = new boolean[]{false};
        final boolean[] initPhasePending = new boolean[]{true};
        final java.util.concurrent.CountDownLatch s2cDoneLatch = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicBoolean handedOffFallback =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final android.net.VpnService retryVpn = (call != null) ? call.vpn : null;
        final ColgramDohResolver.SocketProtector retryProt = retryVpn != null ? retryVpn::protect : null;
        final ColgramNativeDesync.FdProtector retryFdProt = retryVpn != null ? retryVpn::protect : null;
        final boolean initialMainDc = !ColgramTelegramWsBridge.Obfuscated2FrameSplitter.isMediaDcId(
                session.rawDcId != 0 ? session.rawDcId : session.dcId);
        final boolean isSysWide = (call != null && call.systemWide);
        final ActiveSession tracked = registerActiveSession(client, session, true, initialMainDc, isSysWide);
        tracked.viaL3Relay = viaL3Relay;
        final String wsRelayHost;
        final int wsRelayPort;
        if (viaL3Relay && session.edgeIp != null && !session.edgeIp.isEmpty()) {
            int colon = session.edgeIp.lastIndexOf(':');
            if (colon > 0 && colon + 1 < session.edgeIp.length()) {
                wsRelayHost = session.edgeIp.substring(0, colon);
                int parsed = 0;
                try { parsed = Integer.parseInt(session.edgeIp.substring(colon + 1)); } catch (NumberFormatException ignored) {}
                wsRelayPort = parsed;
            } else {
                wsRelayHost = null;
                wsRelayPort = 0;
            }
        } else {
            wsRelayHost = null;
            wsRelayPort = 0;
        }
        if (wsRelayHost != null && wsRelayPort > 0) {
            ColgramProxyChain.recordRelayStreamDelta(wsRelayHost, wsRelayPort, 1);
        }

        if (!executeWorker(() -> {
            boolean cleanC2sEof = false;
            try {
                // CG50 P2: 60s pre-init timeout so Doze/resume pause never drops quiet client sockets.
                client.setSoTimeout(60_000);
                InputStream cin = client.getInputStream();
                byte[] initBuf = new byte[4096];
                int initLen = 0;
                if (prefetchedInit != null && prefetchedInit.length > 0) {
                    int copyLen = Math.min(prefetchedInit.length, initBuf.length);
                    System.arraycopy(prefetchedInit, 0, initBuf, 0, copyLen);
                    initLen = copyLen;
                }
                while (initLen < 64) {
                    int n;
                    try {
                        n = cin.read(initBuf, initLen, initBuf.length - initLen);
                    } catch (java.io.IOException clientInitErr) {
                        clientClosedFirst.set(true);
                        throw clientInitErr;
                    }
                    if (n < 0) break;
                    initLen += n;
                }
                client.setSoTimeout(0);
                if (initLen < 64) {
                    clientClosedFirst.set(true);
                }
                if (initLen > 0) {
                    initCopyRef.set(java.util.Arrays.copyOf(initBuf, initLen));
                    initCopyLenRef.set(initLen);
                }
                ColgramTelegramWsBridge.Obfuscated2FrameSplitter splitter =
                        ColgramTelegramWsBridge.Obfuscated2FrameSplitter.create(
                                initBuf, initLen,
                                session.rawDcId != 0 ? session.rawDcId : session.dcId,
                                session.forcePatchDc);
                if (splitter == null) {
                    clientClosedFirst.set(true);
                    final String fallbackHost = session.requestedDestHost;
                    final int fallbackPort = session.requestedDestPort;
                    final boolean fallbackProxyHop = session.requestedProxyHop;
                    final long fallbackEpoch = session.requestedStartEpoch != 0L
                            ? session.requestedStartEpoch : currentNetworkEpoch();
                    safeLogW("WS_C2S_BAD_HDR dc=" + session.dcId + " initLen=" + initLen
                            + (fallbackHost != null ? " host=" + fallbackHost + ":" + fallbackPort : ""));
                    if (initLen >= 64 && fallbackHost != null && !fallbackHost.isEmpty()
                            && fallbackPort > 0 && !fallbackProxyHop
                            && isSessionListenerAlive(call, generation)) {
                        if (!isCoreProductionMtprotoDcIp(fallbackHost)) {
                            markNonWssEndpoint(fallbackHost, fallbackPort);
                        }
                        boolean claimedClient;
                        synchronized (handedOffFallback) {
                            claimedClient = !client.isClosed() && !handedOffFallback.get();
                            if (claimedClient) {
                                handedOffFallback.set(true);
                            }
                        }
                        if (claimedClient) {
                            unregisterActiveSession(tracked);
                            closeQuietly(activeSessionRef.get());
                            byte[] prefetched = extractLateInitialDesyncPayload(
                                    client, cin, initBuf, initLen, fallbackPort, false);
                            if (prefetched == null || prefetched.length < initLen) {
                                prefetched = java.util.Arrays.copyOf(initBuf, initLen);
                            }
                            fallbackNonWssAfterBadHeader(
                                    client, call, generation, fallbackHost, fallbackPort,
                                    fallbackEpoch, prefetched);
                        }
                    }
                    return;
                }
                tracked.updateMainDcFromObfuscated2RawDc(splitter.rawDcId());
                int actualRawDc = splitter.rawDcId();
                int dialedSessionDc = session.rawDcId != 0 ? session.rawDcId : session.dcId;
                // CG38 RC6 + CG39 RC3: Honor WS_EDGE_SIGN_REROUTE on BOTH direct Layer-1 AND viaL3Relay
                // so ambiguous media-candidate IPs (e.g. 149.154.167.92) carrying Main-DC +4 always
                // route to kws4.web.telegram.org (and -4 to kws4-1.web.telegram.org)!
                if (session.requestedDestHost != null
                        && ColgramTelegramDcAddresses.isAmbiguousMediaCandidateHost(session.requestedDestHost)
                        && ColgramTelegramWsBridge.Obfuscated2FrameSplitter.normalizeDcId(actualRawDc) > 0
                        && ColgramTelegramWsBridge.Obfuscated2FrameSplitter.isMediaDcId(actualRawDc)
                                != ColgramTelegramWsBridge.Obfuscated2FrameSplitter.isMediaDcId(dialedSessionDc)) {
                    boolean actualIsMedia = ColgramTelegramWsBridge.Obfuscated2FrameSplitter.isMediaDcId(actualRawDc);
                    ColgramTelegramWsBridge.WsSession rerouted = viaL3Relay
                            ? dialWssViaL3RelayCascade(
                                    session.requestedDestHost,
                                    session.requestedDestPort > 0 ? session.requestedDestPort : 443,
                                    actualIsMedia,
                                    retryProt)
                            : ColgramTelegramWsBridge.dialSignedDc(
                                    actualRawDc, retryProt, retryFdProt, shouldUseSoftProtectFallback(call));
                    if (rerouted != null) {
                        rerouted.forcePatchDc = session.forcePatchDc;
                        rerouted.requestedDestHost = session.requestedDestHost;
                        rerouted.requestedDestPort = session.requestedDestPort;
                        rerouted.requestedProxyHop = session.requestedProxyHop;
                        rerouted.requestedStartEpoch = session.requestedStartEpoch;
                        synchronized (failoverMonitor) {
                            activeSessionRef.set(rerouted);
                            tracked.setUpstream(rerouted);
                            failoverMonitor.notifyAll();
                        }
                        closeQuietly(session);
                        safeLogI("WS_EDGE_SIGN_REROUTE dest=" + session.requestedDestHost
                                + " dialed=" + dialedSessionDc + " actual=" + actualRawDc
                                + " sni=" + rerouted.sniHost + (viaL3Relay ? " via=l3" : ""));
                    }
                }
                safeLogD("WS_C2S_INIT dc=" + session.dcId + " actualRawDc=" + actualRawDc
                        + " mainDc=" + tracked.mainDc + " initLen=" + initLen);
                Throwable pendingInitErr = null;
                synchronized (sendLock) {
                    splitterRef.set(splitter);
                    try {
                        tracked.onClientTx(safeElapsedRealtime(), initLen);
                        tracked.writingUpstream = true;
                        try {
                            splitter.feedInitAndTailToSession(initBuf, initLen, activeSessionRef.get());
                        } finally {
                            tracked.writingUpstream = false;
                        }
                        tracked.onClientTx(safeElapsedRealtime(), 0);
                        clientSentInit.set(true);
                    } catch (Throwable initErr) {
                        pendingInitErr = initErr;
                    }
                }
                try {
                    if (pendingInitErr != null) {
                        if (client.isClosed()) {
                            clientClosedFirst.set(true);
                            throw pendingInitErr;
                        }
                        ColgramTelegramWsBridge.WsSession failedSess = activeSessionRef.get();
                        ColgramTelegramWsBridge.Obfuscated2FrameSplitter curSplit = splitterRef.get();
                        int targetDc = (curSplit != null
                                && ColgramTelegramWsBridge.Obfuscated2FrameSplitter.normalizeDcId(curSplit.rawDcId()) > 0)
                                ? curSplit.rawDcId()
                                : (failedSess != null
                                        ? (failedSess.rawDcId != 0 ? failedSess.rawDcId : failedSess.dcId)
                                        : session.dcId);
                        boolean canRetry = !viaL3Relay && fromTarget.get() == 0L
                                && !extraClientBytesSent.get() && failedSess != null;
                        boolean claimed = false;
                        if (canRetry) {
                            synchronized (failoverMonitor) {
                                if (!prewarmRetried.getAndSet(true)) {
                                    failoverInProgress[0] = true;
                                    claimed = true;
                                }
                            }
                        }
                        if (claimed) {
                            ColgramTelegramWsBridge.WsSession fresh = null;
                            try {
                                if (failedSess.fromPrewarm) {
                                    ColgramTelegramWsBridge.evictPrewarmedBucket(targetDc);
                                } else {
                                    ColgramTelegramWsBridge.deprioritizeEndpoint(failedSess);
                                }
                                tracked.onClientTx(safeElapsedRealtime(), initLen);
                                tracked.writingUpstream = true;
                                try {
                                    fresh = tryRedialFreshPrewarmSession(
                                            client, call, generation, targetDc, failedSess.forcePatchDc,
                                            retryProt, retryFdProt, sendLock, extraClientBytesSent,
                                            initBuf, initLen, activeSessionRef, splitterRef);
                                } finally {
                                    tracked.writingUpstream = false;
                                }
                                if (fresh != null) {
                                    tracked.setUpstream(fresh);
                                    tracked.onClientTx(safeElapsedRealtime(), 0);
                                    clientSentInit.set(true);
                                }
                            } finally {
                                synchronized (failoverMonitor) {
                                    failoverInProgress[0] = false;
                                    initPhasePending[0] = false;
                                    failoverMonitor.notifyAll();
                                }
                                closeQuietly(failedSess);
                            }
                            if (fresh == null) throw pendingInitErr;
                        } else {
                            throw pendingInitErr;
                        }
                    }
                } finally {
                    synchronized (failoverMonitor) {
                        initPhasePending[0] = false;
                        failoverMonitor.notifyAll();
                    }
                }
                if (call == null && isCurrentListener(generation)) toTargetBytes.addAndGet(initLen);

                byte[] buffer = borrowHighSpeedRelayBuffer();
                try {
                    int len;
                    while (true) {
                        try {
                            len = cin.read(buffer);
                        } catch (java.io.IOException clientReadErr) {
                            clientClosedFirst.set(true);
                            throw clientReadErr;
                        }
                        if (len == -1) {
                            clientClosedFirst.set(true);
                            cleanC2sEof = true;
                            safeLogD("WS_C2S_EOF dc=" + session.dcId);
                            break;
                        }
                        tracked.onClientTx(safeElapsedRealtime(), len);
                        tracked.writingUpstream = true;
                        try {
                            synchronized (sendLock) {
                                extraClientBytesSent.set(true);
                                splitter = splitterRef.get();
                                if (splitter == null) break;
                                splitter.feedToSession(buffer, 0, len, activeSessionRef.get());
                            }
                        } catch (Throwable writeErr) {
                            if (probeClientClosedQuick(client, cin)) {
                                clientClosedFirst.set(true);
                            }
                            throw writeErr;
                        } finally {
                            tracked.writingUpstream = false;
                        }
                        tracked.onClientTx(safeElapsedRealtime(), 0);
                        if (call == null && isCurrentListener(generation)) toTargetBytes.addAndGet(len);
                    }
                } finally {
                    recycleHighSpeedRelayBuffer(buffer);
                }
            } catch (Throwable err) {
                if (!clientClosedFirst.get() && client.isClosed()) {
                    clientClosedFirst.set(true);
                }
                ColgramTelegramWsBridge.WsSession cur = activeSessionRef.get();
                if (!clientClosedFirst.get() && !clientSentInit.get()
                        && cur != null && cur.fromPrewarm) {
                    int evictDc = cur.rawDcId != 0 ? cur.rawDcId : cur.dcId;
                    if (viaL3Relay) {
                        ColgramTelegramWsBridge.evictL3HotBucket(evictDc);
                    } else {
                        ColgramTelegramWsBridge.evictPrewarmedBucket(evictDc);
                    }
                }
                safeLogD("WS_C2S_END dc=" + session.dcId + " clientClosed=" + clientClosedFirst.get()
                        + " err=" + err.getClass().getSimpleName() + ": " + err.getMessage());
            } finally {
                synchronized (failoverMonitor) {
                    initPhasePending[0] = false;
                    failoverInProgress[0] = false;
                    failoverMonitor.notifyAll();
                }
                if (cleanC2sEof && !client.isClosed()) {
                    try {
                        s2cDoneLatch.await(1_500L, java.util.concurrent.TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
                unregisterActiveSession(tracked);
                boolean shouldCloseClient;
                synchronized (handedOffFallback) {
                    shouldCloseClient = !handedOffFallback.get();
                }
                if (shouldCloseClient) {
                    if (!clientClosedFirst.get()) {
                        // Upstream WSS died first: send instant TCP RST to tgnet (<1ms) so tgnet
                        // immediately retries TL_messages_getHistory / media over a fresh hot WSS socket
                        // instead of hanging on a half-closed loopback connection ("Здесь ничего нет").
                        abortClientSocketFast(client);
                    } else {
                        closeQuietly(client);
                    }
                }
                closeQuietly(activeSessionRef.get());
            }
        }, isSysWide)) {
            if (wsRelayHost != null && wsRelayPort > 0) {
                ColgramProxyChain.recordRelayStreamDelta(wsRelayHost, wsRelayPort, -1);
            }
            unregisterActiveSession(tracked);
            closeQuietly(client);
            closeQuietly(session);
            if (call != null) call.done(client, null);
            return;
        }

        if (!executeWorker(() -> {
            ColgramTelegramWsBridge.WsSession curSession = session;
            try {
                OutputStream cout = client.getOutputStream();
                while (true) {
                    final ColgramTelegramWsBridge.WsSession stepSession = curSession;
                    try {
                        long totalS2C = ColgramTelegramWsBridge.pumpUpstreamFrames(stepSession, cout, count -> {
                            long rxNow = safeElapsedRealtime();
                            tracked.onUpstreamRx(rxNow);
                            boolean first = fromTarget.getAndAdd(count) == 0L;
                            if (viaL3Relay) {
                                lastL3RelaySuccessAt = rxNow;
                                if (first) {
                                    if (wsRelayHost != null && wsRelayPort > 0) {
                                        ColgramProxyChain.recordRelaySuccess(wsRelayHost, wsRelayPort);
                                        l3RelayFailWindowStartMs.remove(normalizeRelayKey(wsRelayHost, wsRelayPort));
                                    }
                                    if (call == null) publishUpstream(generation, UPSTREAM_REPLY);
                                    safeLogI("L3_WSS_REPLY_OK dc=" + stepSession.dcId + " relay=" + stepSession.edgeIp
                                            + " host=" + stepSession.sniHost + " bytes=" + count);
                                }
                            } else if (first) {
                                if (stepSession.requestedStartEpoch == 0L
                                        || stepSession.requestedStartEpoch == currentNetworkEpoch()) {
                                    onDirectLayer1Success();
                                    ColgramTelegramWsBridge.onDirectMtprotoRxConfirmed(stepSession);
                                }
                                if (call == null) publishUpstream(generation, UPSTREAM_REPLY);
                                int bucket = dcBucketForSignedDc(stepSession.rawDcId != 0 ? stepSession.rawDcId : stepSession.dcId);
                                dcWsPreferred.set(bucket, 1);
                                dcBackoffUntil.set(bucket, 0L);
                                persistWssTransportPreferred(cellularNetwork, true);
                                reportStrategyResult(strategy, true, bucket);
                                safeLogI("WS_REPLY_OK dc=" + stepSession.dcId + " rawDc=" + stepSession.rawDcId
                                        + " edge=" + stepSession.edgeIp
                                        + " sni=" + stepSession.sniHost + " bytes=" + count
                                        + (call != null ? " (sysdpi)" : ""));
                            }
                            if (call == null && isCurrentListener(generation)) {
                                addFromTargetBytes(count);
                                if (tracked.mainDc) recordMainDcRx(count, rxNow);
                            }
                        }, () -> tracked.onUpstreamControlRx(safeElapsedRealtime()));
                        waitWhileFailoverOrInitPending(failoverMonitor, failoverInProgress, initPhasePending,
                                totalS2C == 0L && !clientClosedFirst.get(), 6000L);
                        ColgramTelegramWsBridge.WsSession swapped = activeSessionRef.get();
                        if (swapped != null && swapped != stepSession && !swapped.isClosed()) {
                            curSession = swapped;
                            continue;
                        }
                        if (!viaL3Relay && totalS2C == 0L && clientSentInit.get() && !clientClosedFirst.get()) {
                            if ((call == null && !isCurrentListener(generation)) || client.isClosed()) {
                                safeLogD("WS_S2C_EOF_CLIENT_ABORT dc=" + stepSession.dcId);
                                break;
                            }
                            ColgramTelegramWsBridge.Obfuscated2FrameSplitter curSplit = splitterRef.get();
                            int targetDc = (curSplit != null
                                    && ColgramTelegramWsBridge.Obfuscated2FrameSplitter.normalizeDcId(curSplit.rawDcId()) > 0)
                                    ? curSplit.rawDcId()
                                    : (stepSession.rawDcId != 0 ? stepSession.rawDcId : stepSession.dcId);
                            if (stepSession.fromPrewarm) {
                                ColgramTelegramWsBridge.evictPrewarmedBucket(targetDc);
                            } else {
                                ColgramTelegramWsBridge.deprioritizeEndpoint(stepSession);
                            }
                            if (!extraClientBytesSent.get()) {
                                boolean claimed = false;
                                synchronized (failoverMonitor) {
                                    if (!prewarmRetried.getAndSet(true)) {
                                        failoverInProgress[0] = true;
                                        claimed = true;
                                    }
                                }
                                if (claimed) {
                                    ColgramTelegramWsBridge.WsSession fresh = null;
                                    try {
                                        tracked.onClientTx(safeElapsedRealtime(), initCopyLenRef.get());
                                        tracked.writingUpstream = true;
                                        try {
                                            fresh = tryRedialFreshPrewarmSession(
                                                    client, call, generation, targetDc, stepSession.forcePatchDc,
                                                    retryProt, retryFdProt, sendLock, extraClientBytesSent,
                                                    initCopyRef.get(), initCopyLenRef.get(),
                                                    activeSessionRef, splitterRef);
                                        } finally {
                                            tracked.writingUpstream = false;
                                        }
                                    } finally {
                                        synchronized (failoverMonitor) {
                                            failoverInProgress[0] = false;
                                            failoverMonitor.notifyAll();
                                        }
                                        closeQuietly(stepSession);
                                    }
                                    if (fresh != null) {
                                        tracked.setUpstream(fresh);
                                        tracked.onClientTx(safeElapsedRealtime(), 0);
                                        curSession = fresh;
                                        continue;
                                    }
                                }
                            }
                        }
                        safeLogD("WS_S2C_EOF dc=" + stepSession.dcId + " total=" + totalS2C);
                        break;
                    } catch (Throwable err) {
                        waitWhileFailoverOrInitPending(failoverMonitor, failoverInProgress, initPhasePending,
                                fromTarget.get() == 0L && !clientClosedFirst.get(), 6000L);
                        ColgramTelegramWsBridge.WsSession swapped = activeSessionRef.get();
                        if (swapped != null && swapped != stepSession && !swapped.isClosed()) {
                            curSession = swapped;
                            continue;
                        }
                        if (!viaL3Relay && fromTarget.get() == 0L && clientSentInit.get()
                                && !clientClosedFirst.get() && !extraClientBytesSent.get()
                                && (call != null || isCurrentListener(generation)) && !client.isClosed()) {
                            ColgramTelegramWsBridge.Obfuscated2FrameSplitter curSplit = splitterRef.get();
                            int targetDc = (curSplit != null
                                    && ColgramTelegramWsBridge.Obfuscated2FrameSplitter.normalizeDcId(curSplit.rawDcId()) > 0)
                                    ? curSplit.rawDcId()
                                    : (stepSession.rawDcId != 0 ? stepSession.rawDcId : stepSession.dcId);
                            if (stepSession.fromPrewarm) {
                                ColgramTelegramWsBridge.evictPrewarmedBucket(targetDc);
                            } else {
                                ColgramTelegramWsBridge.deprioritizeEndpoint(stepSession);
                            }
                            boolean claimed = false;
                            synchronized (failoverMonitor) {
                                if (!prewarmRetried.getAndSet(true)) {
                                    failoverInProgress[0] = true;
                                    claimed = true;
                                }
                            }
                            if (claimed) {
                                ColgramTelegramWsBridge.WsSession fresh = null;
                                try {
                                    tracked.onClientTx(safeElapsedRealtime(), initCopyLenRef.get());
                                    tracked.writingUpstream = true;
                                    try {
                                        fresh = tryRedialFreshPrewarmSession(
                                                client, call, generation, targetDc, stepSession.forcePatchDc,
                                                retryProt, retryFdProt, sendLock, extraClientBytesSent,
                                                initCopyRef.get(), initCopyLenRef.get(),
                                                activeSessionRef, splitterRef);
                                    } finally {
                                        tracked.writingUpstream = false;
                                    }
                                } finally {
                                    synchronized (failoverMonitor) {
                                        failoverInProgress[0] = false;
                                        failoverMonitor.notifyAll();
                                    }
                                    closeQuietly(stepSession);
                                }
                                if (fresh != null) {
                                    tracked.setUpstream(fresh);
                                    tracked.onClientTx(safeElapsedRealtime(), 0);
                                    curSession = fresh;
                                    continue;
                                }
                            }
                        }
                        throw err;
                    }
                }
            } catch (Throwable err) {
                safeLogD("WS_S2C_END dc=" + curSession.dcId + " err=" + err.getClass().getSimpleName() + ": " + err.getMessage());
            } finally {
                s2cDoneLatch.countDown();
                if (wsRelayHost != null && wsRelayPort > 0) {
                    ColgramProxyChain.recordRelayStreamDelta(wsRelayHost, wsRelayPort, -1);
                }
                boolean shouldCloseClient;
                synchronized (handedOffFallback) {
                    shouldCloseClient = !handedOffFallback.get();
                }
                if (shouldCloseClient) {
                    onMainDcUpstreamClosedUnexpectedly(tracked, clientClosedFirst.get());
                }
                unregisterActiveSession(tracked);
                if (shouldCloseClient) {
                    if (!clientClosedFirst.get()) {
                        // Upstream WSS died first: send instant TCP RST to tgnet (<1ms) so tgnet
                        // immediately retries TL_messages_getHistory / media over a fresh hot WSS socket
                        // instead of hanging on a half-closed loopback connection ("Здесь ничего нет").
                        abortClientSocketFast(client);
                    } else {
                        closeQuietly(client);
                    }
                }
                closeQuietly(activeSessionRef.get());
                closeQuietly(curSession);
                if (shouldCloseClient && call != null) call.done(client, null);
                if (call == null && isCurrentListener(generation)) completedRelays.incrementAndGet();
                int bucket = dcBucketForSignedDc(curSession.rawDcId != 0 ? curSession.rawDcId : curSession.dcId);
                if (!viaL3Relay && call == null && isCurrentListener(generation) && fromTarget.get() > 0) {
                    reportStrategyResult(strategy, true, bucket);
                }
            }
        }, isSysWide)) {
            if (wsRelayHost != null && wsRelayPort > 0) {
                ColgramProxyChain.recordRelayStreamDelta(wsRelayHost, wsRelayPort, -1);
            }
            unregisterActiveSession(tracked);
            boolean shouldCloseClient;
            synchronized (handedOffFallback) {
                shouldCloseClient = !handedOffFallback.get();
            }
            if (shouldCloseClient) {
                closeQuietly(client);
            }
            closeQuietly(activeSessionRef.get());
            if (shouldCloseClient && call != null) call.done(client, null);
        }
    }

    /**
     * Recovers an encrypted non-Obfuscated2 / secreted-DC / TLS stream (for example Google DNS TXT
     * FakeTLS temp DC options such as 194.221.250.50:443) after WSS framing rejects the header.
     * Ownership of {@code client} and any {@code call.done} callback transfers exclusively here.
     */
    private static void fallbackNonWssAfterBadHeader(final Socket client,
                                                     final CallListener call,
                                                     final long generation,
                                                     final String destHost,
                                                     final int destPort,
                                                     final long startEpoch,
                                                     final byte[] firstPayload) {
        if (!isSessionListenerAlive(call, generation) || client.isClosed()) {
            closeQuietly(client);
            if (call != null) call.done(client, null);
            return;
        }
        if (isSilentNonWssEndpointTripped(destHost, destPort)) {
            sleep(SILENT_NON_WSS_REJECT_PACE_MS);
            closeQuietly(client);
            if (call != null) call.done(client, null);
            return;
        }
        final boolean overlayActive = (call == null) && isOverlayVpnActive();
        final int signedDc = ColgramTelegramDcAddresses.signedDcIdFor(destHost);
        final boolean isMedia = signedDc < 0;
        final boolean telegram = (signedDc != 0) || isTelegramDcIp(destHost);
        final boolean sysWideCall = (call != null && call.systemWide);
        final boolean unifiedTelegram = telegram && (call == null || sysWideCall);
        final android.net.VpnService activeProtVpn = (call != null) ? call.vpn : activeSystemDpiVpn;
        final ColgramDohResolver.SocketProtector l3Protector =
                activeProtVpn != null ? activeProtVpn::protect : null;
        final boolean allowTelegramL3 = ColgramSessionHygiene.shouldAllowL3RelayFallback(
                telegram, strictL3WhitelistDetected, ColgramConfig.isAutoProxyEnabled(),
                isInternalL3RelayRescueAllowed(), ColgramSessionHygiene.getActiveEgressMode())
                && shouldAttemptL3RelayCascadeInDial(
                        strictL3WhitelistDetected,
                        ColgramConfig.isAutoProxyEnabled(),
                        isDirectAlreadyWorkingOnEpoch(startEpoch),
                        hasLiveEstablishedMainDcSession(),
                        false);
        final boolean l3Eligible = isL3RelayEligibleForRequest(
                overlayActive, sysWideCall, telegram, false, destHost, destPort, allowTelegramL3)
                && (!telegram || allowTelegramL3);

        boolean fallbackHasRelays = false;
        if (l3Eligible) {
            try {
                fallbackHasRelays = ColgramProxyManager.hasReachableRelays();
            } catch (Throwable ignored) {}
        }
        boolean suppressFallbackRawStorm = shouldSuppressDirectSynStormForStrictL3ZeroRelays(
                strictL3WhitelistDetected, fallbackHasRelays, telegram, overlayActive, false);
        Socket targetSocket = suppressFallbackRawStorm
                ? null
                : ((call != null && !sysWideCall)
                        ? call.connect(destHost, destPort)
                        : connectWithBackoff(destHost, destPort, generation, false, call));
        if (targetSocket == null && l3Eligible) {
            Socket l3Sock = connectViaL3RelayCascade(
                    destHost, destPort, l3RelayTimeoutMs(), l3Protector, false);
            if (l3Sock != null) {
                if (call == null || call.track(l3Sock)) {
                    boolean tgRelayTarget = unifiedTelegram && isTelegramDcIp(destHost);
                    pipeViaL3Relay(client, l3Sock, call, generation,
                            firstPayload, firstPayload.length,
                            tgRelayTarget, tgRelayTarget && !isMedia,
                            destHost, destPort);
                    return;
                }
                closeQuietly(l3Sock);
            }
        }
        if (targetSocket == null) {
            closeQuietly(client);
            if (call != null) call.done(client, null);
            return;
        }
        if (sysWideCall && !canAcceptSystemWideWorkerPair()) {
            closeQuietly(targetSocket);
            closeQuietly(client);
            call.done(client, null);
            return;
        }
        try {
            targetSocket.setSoTimeout(0);
        } catch (Throwable ignored) {}
        dispatchPrefetchedPayloadSession(client, targetSocket, call, generation,
                unifiedTelegram || (call == null && telegram),
                destHost, destPort, overlayActive, isMedia, startEpoch, false, firstPayload);
    }

    private static void dispatchPrefetchedPayloadSession(final Socket client, final Socket dest,
                                                         final CallListener call, final long generation,
                                                         final boolean telegram, final String destHost,
                                                         final int destPort, final boolean overlayActive,
                                                         final boolean isMedia, final long startEpoch,
                                                         final boolean proxyHop, final byte[] firstPayload) {
        boolean looksTls = ColgramTlsMimic.looksLikeClientHello(firstPayload);
        boolean looksHttp = !looksTls && findHttpHostSplit(firstPayload, firstPayload.length) > 0;
        String sniHost = looksTls ? ColgramTlsMimic.extractSniHostname(firstPayload, firstPayload.length) : null;
        if (sniHost != null && !sniHost.isEmpty() && ColgramDohResolver.isIpLiteral(destHost)) {
            recordIpToSniHint(destHost, sniHost);
        }
        String hostKey = (sniHost != null && !sniHost.isEmpty()) ? baseDomainKey(sniHost) : baseDomainKey(destHost);
        if (call != null && call.systemWide
                && isDomesticDirectHost(sniHost != null ? sniHost : destHost)) {
            pipeDomesticDirectSession(client, dest, call, generation, firstPayload);
            return;
        }
        if (!proxyHop && !overlayActive && firstPayload.length > 1
                && isTelegramFakeTlsHandshake(telegram, looksTls, sniHost)) {
            runReplayableProxyHopSession(client, dest, call, generation, destHost, destPort,
                    firstPayload, true, startEpoch);
            return;
        }
        if (!proxyHop && !overlayActive && firstPayload.length > 1 && (looksTls || looksHttp)) {
            runReplayableTlsOrHttpSession(client, dest, call, generation, destHost, destPort,
                    firstPayload, looksTls, sniHost, hostKey, startEpoch);
            return;
        }
        if (proxyHop && !overlayActive && firstPayload.length > 1) {
            runReplayableProxyHopSession(client, dest, call, generation, destHost, destPort,
                    firstPayload, looksTls, startEpoch);
            return;
        }
        pipeStandardOrWsSession(client, dest, call, generation, telegram, destHost, destPort,
                overlayActive, firstPayload, looksTls, hostKey, isMedia, startEpoch, proxyHop);
    }

    interface ReplayDialer {
        Socket dial(int mssClamp);
    }

    interface ParallelReplayDialer {
        Socket dial(int mssClamp, int windowClamp);
    }

    static final class ReplayOutcome {
        final Socket winningUpstream;
        final int winningStrategy;
        final int attempts;
        final byte[] firstReply;
        final int firstReplyLen;

        ReplayOutcome(Socket winningUpstream, int winningStrategy, int attempts,
                      byte[] firstReply, int firstReplyLen) {
            this.winningUpstream = winningUpstream;
            this.winningStrategy = winningStrategy;
            this.attempts = attempts;
            this.firstReply = firstReply;
            this.firstReplyLen = firstReplyLen;
        }
    }

    /**
     * Staggered 3-Way Parallel Wave Racing for ByeDPI strategy search:
     *
     *   - When {@code hostConfirmed == true}: fast-paths ONLY {@code plan[0]} on a single socket
     *     (zero wasted connections for known-good domains). If that pinned strategy fails, drops
     *     straight into staggered parallel waves across {@code plan[1..end]}.
     *   - Cold / hostile mobile networks: launches up to 3 orthogonal kernel strategies per wave
     *     with {@code 0ms / 100ms / 220ms} stagger. Fast Wi-Fi answers before Lane 1 even dials;
     *     hostile 4G/LTE TSPU blackholes get hit by 9 distinct kernel strategies across 3 waves
     *     in ~7 seconds, winning as soon as ANY lane receives a valid ServerHello/HTTP reply.
     *   - Immediately unclamps {@code TCP_WINDOW_CLAMP} on the winning {@link ColgramNativeDesync.NativeSocket}
     *     so post-handshake video/media streaming runs at full 4G/Wi-Fi speed.
     */
    static int replayWaveWidth(boolean cellular, android.content.Context ctx) {
        boolean throttled = ctx != null && ColgramPowerGuard.shouldThrottle(ctx);
        boolean sysWideScreenOn = hasActiveSystemDpiListener()
                && (ctx == null || ColgramPowerGuard.isScreenInteractive(ctx));
        boolean bgCellular = cellular && ctx != null && !ColgramUiBridge.isForegroundOrLaunching() && !sysWideScreenOn;
        return (throttled || bgCellular) ? 2 : 3;
    }

    static ReplayOutcome executeParallelReplayPlan(Socket initialDest, int initialMss, int initialWclamp,
                                                   byte[] firstPayload, boolean looksTls,
                                                   int[] plan, ParallelReplayDialer dialer,
                                                   CallListener call, int waveTimeoutMs,
                                                   long totalBudgetMs, boolean hostConfirmed) {
        return executeParallelReplayPlan(initialDest, initialMss, initialWclamp, firstPayload,
                looksTls, plan, dialer, call, waveTimeoutMs, totalBudgetMs, hostConfirmed, false);
    }

    static ReplayOutcome executeParallelReplayPlan(Socket initialDest, int initialMss, int initialWclamp,
                                                   byte[] firstPayload, boolean looksTls,
                                                   int[] plan, ParallelReplayDialer dialer,
                                                   CallListener call, int waveTimeoutMs,
                                                   long totalBudgetMs, boolean hostConfirmed,
                                                   boolean videoFastStagger) {
        if (plan == null || plan.length == 0) {
            if (initialDest != null) {
                if (call != null) call.untrackUpstream(initialDest);
                closeQuietly(initialDest);
            }
            return new ReplayOutcome(null, STRATEGY_SPLIT_1, 0, null, 0);
        }

        final long deadline = System.currentTimeMillis() + totalBudgetMs;
        Socket reusableInitial = initialDest;
        int startIdx = 0;
        final java.util.concurrent.atomic.AtomicInteger totalAttempts =
                new java.util.concurrent.atomic.AtomicInteger(0);

        // 1. Confirmed host fast-path: single socket, zero parallel fan-out when pinned strategy still works
        if (hostConfirmed) {
            int pinnedStrat = plan[0];
            int wantMss = mssClampForStrategy(pinnedStrat);
            int wantWc = windowClampForStrategy(pinnedStrat);
            Socket candidate = null;
            if (reusableInitial != null && initialMss == wantMss && initialWclamp == wantWc) {
                candidate = reusableInitial;
                reusableInitial = null;
            } else {
                if (reusableInitial != null) {
                    if (call != null) call.untrackUpstream(reusableInitial);
                    closeQuietly(reusableInitial);
                    reusableInitial = null;
                }
                if (dialer != null) candidate = dialer.dial(wantMss, wantWc);
            }
            startIdx = 1;
            if (candidate != null) {
                totalAttempts.incrementAndGet();
                byte[] firstBuf = borrowFirstReplyBuffer();
                try {
                    sendDesynced(candidate, candidate.getOutputStream(), firstPayload, firstPayload.length, pinnedStrat);
                    long left = Math.max(500L, deadline - System.currentTimeMillis());
                    int readMs = (int) Math.min(left, waveTimeoutMs);
                    int n = (candidate instanceof ColgramNativeDesync.NativeSocket)
                            ? ((ColgramNativeDesync.NativeSocket) candidate).readWithTimeout(firstBuf, 0, firstBuf.length, readMs)
                            : ColgramFirstResponseReader.readFirst(candidate, firstBuf, readMs);
                    boolean rejected = (n <= 0)
                            || (looksTls && ColgramTlsMimic.looksLikeFatalTlsAlert(firstBuf, n))
                            || (!looksTls && ColgramTlsMimic.looksLikeIspBlockRedirect(firstBuf, n));
                    if (!rejected) {
                        if (candidate instanceof ColgramNativeDesync.NativeSocket) {
                            ((ColgramNativeDesync.NativeSocket) candidate).unclampWindow();
                        }
                        byte[] replyCopy = java.util.Arrays.copyOf(firstBuf, n);
                        return new ReplayOutcome(candidate, pinnedStrat, 1, replyCopy, n);
                    }
                } catch (Throwable ignored) {
                } finally {
                    recycleFirstReplyBuffer(firstBuf);
                }
                if (call != null) call.untrackUpstream(candidate);
                closeQuietly(candidate);
            }
        }

        // 2. Staggered parallel waves across remaining strategies.
        // For system-wide traffic without a confirmed host/SNI winner, give plan[0] a 350ms
        // single-socket head-start on Wave 1 (waking lanes 1..2 immediately if lane 0 fails early)
        // so normal CDN/API hosts never open 3 parallel TCP sockets unnecessarily.
        final boolean sysWideHeadStart = (call != null && call.systemWide && !hostConfirmed);
        final int waveWidth = replayWaveWidth(cellularNetwork, appContext);
        final long[] defaultStaggerMs = {0L, 50L, 120L};
        final long[] videoWave1StaggerMs = {0L, 25L, 50L};
        final long[] sysWideWave1StaggerMs = {0L, 120L, 240L};
        for (int waveStart = startIdx; waveStart < plan.length; waveStart += waveWidth) {
            long now = System.currentTimeMillis();
            if (now + 700L >= deadline) break;
            final int waveSize = Math.min(waveWidth, plan.length - waveStart);
            final long waveBudget = Math.min(waveTimeoutMs, Math.max(700L, deadline - now));
            final long[] staggerMs = (sysWideHeadStart && waveStart == startIdx)
                    ? (videoFastStagger ? videoWave1StaggerMs : sysWideWave1StaggerMs)
                    : defaultStaggerMs;
            final Object waveWakeLock = new Object();
            final java.util.concurrent.atomic.AtomicBoolean lane0FailedEarly =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            final java.util.concurrent.atomic.AtomicReference<ReplayOutcome> winner =
                    new java.util.concurrent.atomic.AtomicReference<>();
            final java.util.concurrent.atomic.AtomicBoolean waveDone =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            final java.util.concurrent.atomic.AtomicInteger pending =
                    new java.util.concurrent.atomic.AtomicInteger(waveSize);
            final java.util.List<Socket> activeSockets =
                    java.util.Collections.synchronizedList(new java.util.ArrayList<Socket>(waveSize));

            // Hand off reusableInitial to lane 0 of the first wave ONLY if its socket opts match
            Socket lane0Initial = null;
            if (reusableInitial != null) {
                int s0 = plan[waveStart];
                if (initialMss == mssClampForStrategy(s0) && initialWclamp == windowClampForStrategy(s0)) {
                    lane0Initial = reusableInitial;
                    reusableInitial = null;
                } else {
                    if (call != null) call.untrackUpstream(reusableInitial);
                    closeQuietly(reusableInitial);
                    reusableInitial = null;
                }
            }

            for (int lane = 0; lane < waveSize; lane++) {
                final int laneIdx = lane;
                final int strat = plan[waveStart + lane];
                final long delay = staggerMs[lane];
                final Socket preConnected = (lane == 0) ? lane0Initial : null;
                if (!executeDialRace(() -> {
                    Socket sock = preConnected;
                    boolean won = false;
                    try {
                        if (delay > 0L) {
                            synchronized (waveWakeLock) {
                                if (!waveDone.get() && !lane0FailedEarly.get()) {
                                    waveWakeLock.wait(delay);
                                }
                            }
                        }
                        if (waveDone.get()) return;
                        if (sock == null && dialer != null) {
                            sock = dialer.dial(mssClampForStrategy(strat), windowClampForStrategy(strat));
                        }
                        if (sock == null || waveDone.get()) return;
                        activeSockets.add(sock);
                        int attemptNum = totalAttempts.incrementAndGet();
                        byte[] buf = borrowFirstReplyBuffer();
                        try {
                            sendDesynced(sock, sock.getOutputStream(), firstPayload, firstPayload.length, strat);
                            if (waveDone.get()) return;
                            long left = Math.max(400L, deadline - System.currentTimeMillis());
                            int readMs = (int) Math.min(left, waveBudget);
                            int n = (sock instanceof ColgramNativeDesync.NativeSocket)
                                    ? ((ColgramNativeDesync.NativeSocket) sock).readWithTimeout(buf, 0, buf.length, readMs)
                                    : ColgramFirstResponseReader.readFirst(sock, buf, readMs);
                            boolean rejected = (n <= 0)
                                    || (looksTls && ColgramTlsMimic.looksLikeFatalTlsAlert(buf, n))
                                    || (!looksTls && ColgramTlsMimic.looksLikeIspBlockRedirect(buf, n));
                            if (!rejected && !waveDone.get()) {
                                ReplayOutcome res = new ReplayOutcome(sock, strat, attemptNum,
                                        java.util.Arrays.copyOf(buf, n), n);
                                if (winner.compareAndSet(null, res)) {
                                    won = true;
                                    waveDone.set(true);
                                    synchronized (waveWakeLock) {
                                        waveWakeLock.notifyAll();
                                    }
                                    if (sock instanceof ColgramNativeDesync.NativeSocket) {
                                        ((ColgramNativeDesync.NativeSocket) sock).unclampWindow();
                                    }
                                    latch.countDown();
                                }
                            }
                        } finally {
                            recycleFirstReplyBuffer(buf);
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (!won && laneIdx == 0) {
                            lane0FailedEarly.set(true);
                            synchronized (waveWakeLock) {
                                waveWakeLock.notifyAll();
                            }
                        }
                        if (!won && sock != null) {
                            activeSockets.remove(sock);
                            if (call != null) call.untrackUpstream(sock);
                            closeQuietly(sock);
                        }
                        if (pending.decrementAndGet() == 0) {
                            waveDone.set(true);
                            synchronized (waveWakeLock) {
                                waveWakeLock.notifyAll();
                            }
                            latch.countDown();
                        }
                    }
                })) {
                    if (preConnected != null) {
                        if (call != null) call.untrackUpstream(preConnected);
                        closeQuietly(preConnected);
                    }
                    if (pending.decrementAndGet() == 0) {
                        waveDone.set(true);
                        synchronized (waveWakeLock) {
                            waveWakeLock.notifyAll();
                        }
                        latch.countDown();
                    }
                }
            }

            try {
                latch.await(waveBudget + 150L, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            waveDone.set(true);
            synchronized (waveWakeLock) {
                waveWakeLock.notifyAll();
            }

            ReplayOutcome win = winner.get();
            Socket winSock = win != null ? win.winningUpstream : null;
            synchronized (activeSockets) {
                for (Socket s : activeSockets) {
                    if (s != null && s != winSock) {
                        if (call != null) call.untrackUpstream(s);
                        closeQuietly(s);
                    }
                }
                activeSockets.clear();
            }
            if (win != null) {
                if (reusableInitial != null) {
                    if (call != null) call.untrackUpstream(reusableInitial);
                    closeQuietly(reusableInitial);
                }
                return win;
            }
        }

        if (reusableInitial != null) {
            if (call != null) call.untrackUpstream(reusableInitial);
            closeQuietly(reusableInitial);
        }
        return new ReplayOutcome(null, plan[0], totalAttempts.get(), null, 0);
    }

    /**
     * In-session transparent ByeDPI strategy replay: tries each strategy in {@code plan} against
     * fresh upstream sockets using the exact buffered {@code firstPayload} (ClientHello / HTTP
     * request) while keeping the client app's socket open, failing over automatically on TCP RST,
     * EOF, silent timeout, fatal TLS alert, or Russian ISP block-page HTTP redirect.
     */
    static ReplayOutcome executeReplayPlan(Socket initialDest, boolean initialHasMss,
                                           byte[] firstPayload, boolean looksTls,
                                           int[] plan, ReplayDialer dialer,
                                           CallListener call, int retryReadTimeoutMs,
                                           int finalReadTimeoutMs, long totalBudgetMs) {
        final long deadline = System.currentTimeMillis() + totalBudgetMs;
        Socket candidate = initialDest;
        byte[] firstBuf = borrowFirstReplyBuffer();
        int attempts = 0;

        try {
        for (int i = 0; i < plan.length; i++) {
            int strat = plan[i];
            int wantMss = mssClampForStrategy(strat);
            boolean last = (i == plan.length - 1);

            if (i > 0) {
                if (System.currentTimeMillis() + 900L >= deadline) break;
                candidate = dialer != null ? dialer.dial(wantMss) : null;
                if (candidate == null) continue;
            } else if (wantMss > 0 && !initialHasMss && dialer != null) {
                Socket clamped = dialer.dial(wantMss);
                if (clamped != null) {
                    if (call != null) call.untrackUpstream(candidate);
                    closeQuietly(candidate);
                    candidate = clamped;
                }
            }
            if (candidate == null) continue;
            attempts++;

            try {
                sendDesynced(candidate, candidate.getOutputStream(), firstPayload, firstPayload.length, strat);
                long leftMs = Math.max(500L, deadline - System.currentTimeMillis());
                int readTimeout = (int) Math.min(leftMs, last ? finalReadTimeoutMs : retryReadTimeoutMs);
                int n;
                if (candidate instanceof ColgramNativeDesync.NativeSocket) {
                    n = ((ColgramNativeDesync.NativeSocket) candidate).readWithTimeout(firstBuf, 0, firstBuf.length, readTimeout);
                } else {
                    n = ColgramFirstResponseReader.readFirst(candidate, firstBuf, readTimeout);
                }
                boolean rejected = (n <= 0)
                        || (looksTls && ColgramTlsMimic.looksLikeFatalTlsAlert(firstBuf, n))
                        || (!looksTls && ColgramTlsMimic.looksLikeIspBlockRedirect(firstBuf, n));
                if (!rejected) {
                    if (candidate instanceof ColgramNativeDesync.NativeSocket) {
                        ((ColgramNativeDesync.NativeSocket) candidate).unclampWindow();
                    }
                    return new ReplayOutcome(candidate, strat, attempts,
                            java.util.Arrays.copyOf(firstBuf, n), n);
                }
            } catch (Throwable ignored) {
                // RST / timeout / EOF -> immediately replay on fresh upstream with next strategy
            }

            if (call != null) call.untrackUpstream(candidate);
            closeQuietly(candidate);
            candidate = null;
        }
        if (candidate != null) {
            if (call != null) call.untrackUpstream(candidate);
            closeQuietly(candidate);
        }
        return new ReplayOutcome(null, plan.length > 0 ? plan[0] : STRATEGY_SPLIT_1, attempts, null, 0);
        } finally {
            recycleFirstReplyBuffer(firstBuf);
        }
    }

    private static void pipeWithAdvancedDesync(final Socket client, final Socket dest, final CallListener call,
                                               final long generation, final boolean telegram,
                                               final String destHost, final int destPort,
                                               final boolean isMedia, final long startEpoch) {
        pipeWithAdvancedDesync(client, dest, call, generation, telegram, destHost, destPort, isMedia, startEpoch, false);
    }

    static boolean isClientSpeaksFirstPort(int destPort) {
        return destPort == 443 || destPort == 80 || destPort == 853 || destPort == 8443
                || destPort == 8080 || destPort == 6568 || destPort == 7070;
    }

    static int initialPacketWaitMs(int destPort) {
        return isClientSpeaksFirstPort(destPort) ? 1500 : 80;
    }

    static int initialPacketWaitMs(int destPort, boolean proxyHop) {
        return proxyHop ? 1500 : initialPacketWaitMs(destPort);
    }

    private static byte[] extractLateInitialDesyncPayload(Socket client, InputStream cin,
                                                          byte[] firstBuf, int firstLen, int destPort) {
        return extractLateInitialDesyncPayload(client, cin, firstBuf, firstLen, destPort, false);
    }

    static byte[] extractLateInitialDesyncPayload(Socket client, InputStream cin,
                                                  byte[] firstBuf, int firstLen, int destPort,
                                                  boolean proxyHop) {
        if (firstBuf == null || firstLen <= 1) return null;
        boolean startsTls = (firstBuf[0] & 0xFF) == 0x16 && firstBuf[1] == 0x03;
        boolean looksHttp = !startsTls && findHttpHostSplit(firstBuf, firstLen) > 0;
        if (!proxyHop && !startsTls && !looksHttp && !isClientSpeaksFirstPort(destPort)) {
            return null;
        }
        if (!startsTls) {
            return java.util.Arrays.copyOf(firstBuf, firstLen);
        }
        int expected = firstLen >= 11
                ? ColgramTlsMimic.expectedClientHelloLength(firstBuf, firstLen)
                : (firstLen >= 5 ? 5 + (((firstBuf[3] & 0xFF) << 8) | (firstBuf[4] & 0xFF)) : -1);
        if (expected <= firstLen || expected > 8192) {
            return java.util.Arrays.copyOf(firstBuf, firstLen);
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(expected);
        out.write(firstBuf, 0, firstLen);
        int prevTimeout = 0;
        boolean timeoutChanged = false;
        try {
            prevTimeout = client.getSoTimeout();
            long deadlineNanos = System.nanoTime() + 220_000_000L;
            byte[] tmp = new byte[Math.min(2048, expected - firstLen)];
            while (out.size() < expected) {
                long remNs = deadlineNanos - System.nanoTime();
                if (remNs <= 0L) break;
                int remMs = (int) Math.max(1L, Math.min(220L, (remNs + 999_999L) / 1_000_000L));
                client.setSoTimeout(remMs);
                timeoutChanged = true;
                int n = cin.read(tmp, 0, Math.min(tmp.length, expected - out.size()));
                if (n <= 0) break;
                out.write(tmp, 0, n);
            }
        } catch (Throwable ignored) {
            // Forward bytes received within the coalescing window.
        } finally {
            if (timeoutChanged) {
                try { client.setSoTimeout(prevTimeout); } catch (Throwable ignored) {}
            }
        }
        return out.toByteArray();
    }

    private static void pipeWithAdvancedDesync(final Socket client, final Socket dest, final CallListener call,
                                               final long generation, final boolean telegram,
                                               final String destHost, final int destPort,
                                               final boolean isMedia, final long startEpoch,
                                               final boolean proxyHop) {
        // CRITICAL: when call != null, CallListener explicitly called VpnService.protect(dest),
        // bypassing our own TUN straight onto the raw carrier/ISP network where TSPU sits.
        // overlayActive MUST be false whenever call != null, otherwise whole-device local DPI
        // bypass skips ALL TLS SNI / HTTP desync!
        final boolean overlayActive = (call == null) && isOverlayVpnActive();
        final boolean isSysWide = (call != null && call.systemWide);
        final boolean useCatalogPool = (call == null) && (proxyHop || Boolean.TRUE.equals(PENDING_CATALOG_SLOT.get()));
        final boolean ownsCatalogPermit = Boolean.TRUE.equals(PENDING_CATALOG_SLOT.get());
        if (ownsCatalogPermit) {
            PENDING_CATALOG_SLOT.remove();
        }

        Runnable task = () -> {
            try {
                if (overlayActive) {
                    pipeStandardOrWsSession(client, dest, call, generation, telegram, destHost, destPort,
                            true, new byte[0], false, baseDomainKey(destHost), isMedia, startEpoch, proxyHop);
                    return;
                }
                byte[] firstPayload;
                try {
                    // Read full TLS ClientHello (including ~1800-2100B Chrome/YouTube/Discord Post-Quantum X25519MLKEM768!)
                    // Pass nonTlsShortIdleMs=150 so short non-TLS payloads (HTTP/2 preface, WebSocket/gRPC/binary)
                    // never stall 1500ms waiting for extra bytes.
                    int initWaitMs = proxyHop ? 1500 : initialPacketWaitMs(destPort);
                    firstPayload = ColgramInitialPacketReader.readInitialPacket(
                            client, 2048, 8192, initWaitMs, 220, 150);
                } catch (Throwable err) {
                    closeQuietly(dest);
                    closeQuietly(client);
                    if (call != null) call.done(client, dest);
                    return;
                }
                boolean looksTls = ColgramTlsMimic.looksLikeClientHello(firstPayload);
                boolean looksHttp = !looksTls && findHttpHostSplit(firstPayload, firstPayload.length) > 0;
                String sniHost = looksTls ? ColgramTlsMimic.extractSniHostname(firstPayload, firstPayload.length) : null;
                if (sniHost != null && !sniHost.isEmpty() && ColgramDohResolver.isIpLiteral(destHost)) {
                    recordIpToSniHint(destHost, sniHost);
                }
                String hostKey = (sniHost != null && !sniHost.isEmpty()) ? baseDomainKey(sniHost) : baseDomainKey(destHost);

                if (call != null && call.systemWide
                        && isDomesticDirectHost(sniHost != null ? sniHost : destHost)) {
                    pipeDomesticDirectSession(client, dest, call, generation, firstPayload);
                    return;
                }

                if (!proxyHop && !overlayActive && firstPayload.length > 1
                        && isTelegramFakeTlsHandshake(telegram, looksTls, sniHost)) {
                    runReplayableProxyHopSession(client, dest, call, generation, destHost, destPort,
                            firstPayload, true, startEpoch);
                    return;
                }
                if (!proxyHop && !overlayActive && firstPayload.length > 1 && (looksTls || looksHttp)) {
                    runReplayableTlsOrHttpSession(client, dest, call, generation, destHost, destPort,
                            firstPayload, looksTls, sniHost, hostKey, startEpoch);
                    return;
                }
                if (proxyHop && !overlayActive && firstPayload.length > 1) {
                    runReplayableProxyHopSession(client, dest, call, generation, destHost, destPort,
                            firstPayload, looksTls, startEpoch);
                    return;
                }
                pipeStandardOrWsSession(client, dest, call, generation, telegram, destHost, destPort,
                        overlayActive, firstPayload, looksTls, hostKey, isMedia, startEpoch, proxyHop);
            } finally {
                if (ownsCatalogPermit) {
                    releaseCatalogBypassSlot();
                }
            }
        };
        boolean dispatched = useCatalogPool ? executeCatalogBypass(task) : executeWorker(task, isSysWide);
        if (!dispatched) {
            if (ownsCatalogPermit) {
                releaseCatalogBypassSlot();
            }
            closeQuietly(dest);
            closeQuietly(client);
            if (call != null) call.done(client, dest);
        }
    }

    private static final int POST_HALF_CLOSE_TIMEOUT_MS = 15_000;
    static final int SYSTEM_WIDE_POST_HALF_CLOSE_TIMEOUT_MS = 4_000;

    static int postHalfCloseTimeoutMs(boolean systemWide) {
        return systemWide ? SYSTEM_WIDE_POST_HALF_CLOSE_TIMEOUT_MS : POST_HALF_CLOSE_TIMEOUT_MS;
    }

    private static void awaitHalfCloseDrain(Socket upstream,
                                            java.util.concurrent.atomic.AtomicBoolean t2cDone,
                                            java.util.concurrent.CountDownLatch t2cLatch,
                                            java.util.concurrent.atomic.AtomicLong lastRxAt,
                                            boolean systemWide) {
        final int baseDrainTimeoutMs = postHalfCloseTimeoutMs(systemWide);
        final int drainTimeoutMs = (systemWide && isHighRttSlowLink())
                ? Math.max(baseDrainTimeoutMs, 12_000)
                : baseDrainTimeoutMs;
        try { upstream.setSoTimeout(drainTimeoutMs); } catch (Throwable ignored) {}
        try { upstream.shutdownOutput(); } catch (Throwable ignored) {}
        long waitAnchor = Math.max(safeElapsedRealtime(), lastRxAt.get());
        while (!t2cDone.get()) {
            long activity = Math.max(waitAnchor, lastRxAt.get());
            long remaining = drainTimeoutMs - (safeElapsedRealtime() - activity);
            if (remaining <= 0L) {
                closeQuietly(upstream);
                break;
            }
            try {
                if (t2cLatch.await(remaining, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    break;
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                closeQuietly(upstream);
                break;
            }
        }
    }

    private static void relayBidirectional(final Socket client, final Socket upstream,
                                           final CallListener call, final long generation) {
        relayBidirectional(client, upstream, call, generation, false);
    }

    private static void relayBidirectional(final Socket client, final Socket upstream,
                                           final CallListener call, final long generation,
                                           final boolean mainDc) {
        relayBidirectional(client, upstream, call, generation, mainDc,
                null, null, -1, false, 0L, 0, false);
    }

    private static void relayBidirectional(final Socket client, final Socket upstream,
                                           final CallListener call, final long generation,
                                           final boolean mainDc,
                                           final String deferHostKey, final String deferSni,
                                           final int deferStrategy, final boolean deferFallback,
                                           final long deferStartEpoch, final int initialRxLen,
                                           final boolean deferStreamingConfirm) {
        relayBidirectional(client, upstream, call, generation, mainDc,
                deferHostKey, deferSni, deferStrategy, deferFallback,
                deferStartEpoch, initialRxLen, deferStreamingConfirm, null);
    }

    private static void relayBidirectional(final Socket client, final Socket upstream,
                                           final CallListener call, final long generation,
                                           final boolean mainDc,
                                           final String deferHostKey, final String deferSni,
                                           final int deferStrategy, final boolean deferFallback,
                                           final long deferStartEpoch, final int initialRxLen,
                                           final boolean deferStreamingConfirm,
                                           final String deferResolvedIp) {
        final java.util.concurrent.atomic.AtomicBoolean t2cDone =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.CountDownLatch t2cLatch =
                new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicLong lastRxAt =
                new java.util.concurrent.atomic.AtomicLong(safeElapsedRealtime());
        final java.util.concurrent.atomic.AtomicLong lastTxAtMs =
                new java.util.concurrent.atomic.AtomicLong(0L);
        final java.util.concurrent.atomic.AtomicLong activeDownloadStartMs =
                new java.util.concurrent.atomic.AtomicLong(0L);
        final java.util.concurrent.atomic.AtomicLong activeDownloadBytes =
                new java.util.concurrent.atomic.AtomicLong(0L);
        final java.util.concurrent.atomic.AtomicBoolean clientBackpressure =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicLong totalUpstreamRx =
                new java.util.concurrent.atomic.AtomicLong(Math.max(0, initialRxLen));
        final java.util.concurrent.atomic.AtomicBoolean strategyConfirmed =
                new java.util.concurrent.atomic.AtomicBoolean(!deferStreamingConfirm);
        final java.util.concurrent.atomic.AtomicBoolean strategyDemoted =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final boolean isSysWide = (call != null && call.systemWide);
        final java.util.concurrent.atomic.AtomicBoolean clientClosedFirst =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final ActiveSession tracked = registerActiveSession(client, upstream, mainDc, mainDc, isSysWide);
        final boolean meteredHotspot = isMeteredOrCellularForTuning();
        final int STREAMING_CONFIRM_RX_BYTES = 32_768;
        final int THROTTLE_CONFIRM_RX_BYTES = 262_144;
        final int STREAMING_STALL_TIMEOUT_MS = meteredHotspot ? 6_500 : 5_500;
        final int THROTTLE_MIN_BYTES = 128 * 1024;
        final long THROTTLE_MIN_WINDOW_MS = 4_000L;
        final long THROTTLE_MAX_BYTES_PER_SEC = 32L * 1024L;
        final long CLIENT_BACKPRESSURE_WRITE_MS = 250L;
        final boolean deferIsVideo = deferStreamingConfirm
                && (isVideoStreamStallDomain(deferHostKey) || isVideoStreamStallDomain(deferSni));
        final String effectiveDeferHost = (deferSni != null && !deferSni.isEmpty()) ? deferSni : deferHostKey;
        final boolean sysWideStallGuard = isSysWide && deferStrategy >= 0
                && !isDomesticDirectHost(effectiveDeferHost)
                && initialRxLen < STREAMING_CONFIRM_RX_BYTES;
        final int confirmTargetBytes = deferIsVideo ? THROTTLE_CONFIRM_RX_BYTES : STREAMING_CONFIRM_RX_BYTES;
        final boolean armInitialWatchdog = (deferIsVideo && initialRxLen < THROTTLE_CONFIRM_RX_BYTES && deferStrategy >= 0)
                || sysWideStallGuard;
        if (armInitialWatchdog) {
            try { upstream.setSoTimeout(STREAMING_STALL_TIMEOUT_MS); } catch (Throwable ignored) {}
        }

        if (!executeWorker(() -> {
            boolean cleanEof = false;
            byte[] buf = null;
            try {
                InputStream cin = client.getInputStream();
                OutputStream dout = upstream.getOutputStream();
                buf = borrowRelayBuffer();
                int n;
                while (true) {
                    try {
                        n = cin.read(buf);
                    } catch (java.io.IOException readErr) {
                        clientClosedFirst.set(true);
                        throw readErr;
                    }
                    if (n == -1) {
                        clientClosedFirst.set(true);
                        break;
                    }
                    dout.write(buf, 0, n);
                    flushIfDrained(cin, dout);
                    long txNow = safeElapsedRealtime();
                    lastTxAtMs.set(txNow);
                    activeDownloadStartMs.set(0L);
                    activeDownloadBytes.set(0L);
                    clientBackpressure.set(false);
                    tracked.onClientTx(txNow, n);
                    if (call == null && isCurrentListener(generation)) toTargetBytes.addAndGet(n);
                }
                cleanEof = true;
            } catch (Throwable err) {
                if (!clientClosedFirst.get() && client.isClosed()) {
                    clientClosedFirst.set(true);
                }
                closeQuietly(upstream);
                closeQuietly(client);
            } finally {
                recycleRelayBuffer(buf);
                if (cleanEof) {
                    awaitHalfCloseDrain(upstream, t2cDone, t2cLatch, lastRxAt, isSysWide);
                } else {
                    closeQuietly(upstream);
                    closeQuietly(client);
                }
            }
        }, isSysWide)) {
            unregisterActiveSession(tracked);
            t2cDone.set(true);
            t2cLatch.countDown();
            closeQuietly(upstream);
            closeQuietly(client);
            if (call != null) call.done(client, upstream);
            return;
        }

        byte[] buf = null;
        boolean watchdogActive = armInitialWatchdog;
        try {
            InputStream din = upstream.getInputStream();
            OutputStream cout = client.getOutputStream();
            buf = borrowHighSpeedRelayBuffer();
            int n;
            while (true) {
                try {
                    n = din.read(buf);
                } catch (java.net.SocketTimeoutException ste) {
                    long rxSoFar = totalUpstreamRx.get();
                    if (watchdogActive && !clientClosedFirst.get() && !strategyConfirmed.get()) {
                        long now = safeElapsedRealtime();
                        long txAt = lastTxAtMs.get();
                        long rxAt = lastRxAt.get();
                        boolean unansweredReq = (txAt > rxAt) && ((now - txAt) >= STREAMING_STALL_TIMEOUT_MS);
                        boolean kernelStalled = ColgramNativeDesync.isSocketTcpStalled(upstream);
                        if (unansweredReq || kernelStalled) {
                            if (rxSoFar > 0L && rxSoFar < STREAMING_CONFIRM_RX_BYTES) {
                                if (strategyDemoted.compareAndSet(false, true)) {
                                    reportHostStrategyResult(deferHostKey, deferStrategy, false, false, deferStartEpoch);
                                    reportSniStrategyResult(deferSni, deferStrategy, false, deferStartEpoch);
                                    if (deferResolvedIp != null) {
                                        ColgramLocalDnsProxy.recordPopStallFeedback(deferResolvedIp);
                                    }
                                    safeLogW("DESYNC_STREAM_STALL host=" + deferHostKey + " strat=" + deferStrategy
                                            + " rxBytes=" + rxSoFar + " unanswered=" + unansweredReq
                                            + " kernelStalled=" + kernelStalled + " -> RST & demote");
                                }
                                try { upstream.setSoLinger(true, 0); } catch (Throwable ignored) {}
                                closeQuietly(upstream);
                                closeQuietly(client);
                                break;
                            }
                        } else {
                            // Idle HTTP/2 keep-alive / preloaded Shorts socket (lastRxAt >= lastTxAtMs):
                            // reset active-download window cleanly and keep socket alive without RST or demotion.
                            activeDownloadStartMs.set(0L);
                            activeDownloadBytes.set(0L);
                            clientBackpressure.set(false);
                            continue;
                        }
                    }
                    throw ste;
                }
                if (n == -1) break;
                long rxNow = safeElapsedRealtime();
                lastRxAt.set(rxNow);
                tracked.onUpstreamRx(rxNow);
                long rxTotal = totalUpstreamRx.addAndGet(n);
                if (watchdogActive && deferIsVideo && lastTxAtMs.get() > 0L) {
                    long dlStart = activeDownloadStartMs.get();
                    if (dlStart == 0L) {
                        activeDownloadStartMs.compareAndSet(0L, rxNow);
                        dlStart = activeDownloadStartMs.get();
                    }
                    long dlBytes = activeDownloadBytes.addAndGet(n);
                    long dlElapsedMs = rxNow - dlStart;
                    if (!clientBackpressure.get()
                            && !meteredHotspot
                            && isWeakThrottleSusceptibleStrategy(deferStrategy)
                            && !isHighRttSlowLink()
                            && dlBytes >= THROTTLE_MIN_BYTES
                            && dlElapsedMs >= THROTTLE_MIN_WINDOW_MS
                            && dlBytes * 1000L < THROTTLE_MAX_BYTES_PER_SEC * dlElapsedMs) {
                        if (strategyDemoted.compareAndSet(false, true)) {
                            demoteAndEscalateVideoStrategy(deferHostKey, deferSni, deferStrategy, deferStartEpoch);
                            if (deferResolvedIp != null) {
                                ColgramLocalDnsProxy.recordPopStallFeedback(deferResolvedIp);
                            }
                            safeLogW("DESYNC_STREAM_THROTTLED host=" + deferHostKey + " strat=" + deferStrategy
                                    + " bytes=" + dlBytes + " elapsedMs=" + dlElapsedMs + " -> demote & escalate");
                        }
                        try { upstream.setSoLinger(true, 0); } catch (Throwable ignored) {}
                        closeQuietly(upstream);
                        closeQuietly(client);
                        break;
                    }
                }
                if (watchdogActive && !strategyDemoted.get() && rxTotal >= confirmTargetBytes) {
                    watchdogActive = false;
                    try { upstream.setSoTimeout(0); } catch (Throwable ignored) {}
                    if (deferIsVideo && strategyConfirmed.compareAndSet(false, true)) {
                        reportHostStrategyResult(deferHostKey, deferStrategy, true, deferFallback, deferStartEpoch);
                        reportSniStrategyResult(deferSni, deferStrategy, true, deferStartEpoch);
                    }
                }
                if (watchdogActive) {
                    long writeStart = safeElapsedRealtime();
                    cout.write(buf, 0, n);
                    flushIfDrained(din, cout);
                    if ((safeElapsedRealtime() - writeStart) >= CLIENT_BACKPRESSURE_WRITE_MS) {
                        clientBackpressure.set(true);
                        activeDownloadStartMs.set(0L);
                        activeDownloadBytes.set(0L);
                    }
                } else {
                    cout.write(buf, 0, n);
                    flushIfDrained(din, cout);
                }
                if (call == null && isCurrentListener(generation)) {
                    addFromTargetBytes(n);
                    if (mainDc) recordMainDcRx(n, rxNow);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            recycleHighSpeedRelayBuffer(buf);
            onMainDcUpstreamClosedUnexpectedly(tracked, clientClosedFirst.get());
            unregisterActiveSession(tracked);
            t2cDone.set(true);
            t2cLatch.countDown();
            closeQuietly(upstream);
            closeQuietly(client);
            if (call != null) call.done(client, upstream);
            if (call == null && isCurrentListener(generation)) completedRelays.incrementAndGet();
        }
    }

    private static void pipeDomesticDirectSession(final Socket client, final Socket dest,
                                                  final CallListener call, final long generation,
                                                  final byte[] firstPayload) {
        tuneSocketBuffers(client);
        tuneSocketBuffers(dest);
        try {
            if (firstPayload != null && firstPayload.length > 0) {
                OutputStream dout = dest.getOutputStream();
                dout.write(firstPayload, 0, firstPayload.length);
                dout.flush();
                if (call == null && isCurrentListener(generation)) {
                    toTargetBytes.addAndGet(firstPayload.length);
                }
            }
        } catch (Throwable err) {
            closeQuietly(dest);
            closeQuietly(client);
            if (call != null) call.done(client, dest);
            if (call == null && isCurrentListener(generation)) completedRelays.incrementAndGet();
            return;
        }
        relayBidirectional(client, dest, call, generation);
    }

    private static void runReplayableTlsOrHttpSession(final Socket client, final Socket initialDest,
                                                      final CallListener call, final long generation,
                                                      final String destHost, final int destPort,
                                                      final byte[] firstPayload, final boolean looksTls,
                                                      final String sniHost, final String hostKey,
                                                      final long startEpoch) {
        final String resolvedIp = (initialDest instanceof ColgramNativeDesync.NativeSocket)
                ? ((ColgramNativeDesync.NativeSocket) initialDest).getRemoteIp()
                : (initialDest.getInetAddress() != null ? initialDest.getInetAddress().getHostAddress() : destHost);
        final boolean cellular = cellularNetwork;
        final boolean nativeAvail = ColgramNativeDesync.isAvailable();
        final int maxAttempts = cellular ? 12 : 10;
        final String effectiveSni = (sniHost != null && !sniHost.isEmpty()) ? sniHost : destHost;
        final int[] plan = buildReplayPlanForSni(hostKey, effectiveSni, cellular, nativeAvail, maxAttempts);
        final String destKey = baseDomainKey(destHost);
        final boolean noMssClamp = isStreamingOrVoiceDomain(hostKey)
                || isStreamingOrVoiceDomain(destKey)
                || isStreamingOrVoiceDomain(effectiveSni);
        final boolean isVideoStallHost = isVideoStreamStallDomain(hostKey)
                || isVideoStreamStallDomain(effectiveSni)
                || isVideoStreamStallDomain(destKey);
        final boolean destConfirmed = isHostStrategyConfirmed(destKey, cellular)
                || isSniStrategyConfirmed(effectiveSni, cellular);
        final int initStrat = pickStrategyForHost(destKey);
        final int initMss = (initialDest instanceof ColgramNativeDesync.NativeSocket)
                ? ((ColgramNativeDesync.NativeSocket) initialDest).getMssClamp()
                : ((destConfirmed && !noMssClamp) ? mssClampForStrategy(initStrat) : 0);
        final int initWc = (initialDest instanceof ColgramNativeDesync.NativeSocket)
                ? ((ColgramNativeDesync.NativeSocket) initialDest).getWindowClamp()
                : ((destConfirmed && !noMssClamp) ? windowClampForStrategy(initStrat) : 0);
        final boolean hostConfirmed = isHostStrategyConfirmed(hostKey, cellular)
                || isSniStrategyConfirmed(effectiveSni, cellular);
        final ParallelReplayDialer dialer = (mssClamp, wclamp) -> (call != null)
                ? call.connectDirectIp(resolvedIp, destPort, mssClamp, wclamp)
                : connectDirectIp(resolvedIp, destPort, mssClamp, wclamp);

        int waveTimeout = cellular ? 2200 : 1500;
        long totalBudget = cellular ? 9500L : 6500L;

        // Coalesce unconfirmed strategy probing per baseDomainKey to stop Shorts 3-way race storms.
        boolean effectiveConfirmed = hostConfirmed;
        int[] effectivePlan = plan;
        String probeFlightKey = null;
        java.util.concurrent.CompletableFuture<Integer> probeLeaderFuture = null;
        if (!hostConfirmed && hostKey != null && !hostKey.isEmpty()) {
            probeFlightKey = scopedHostKey(hostKey, cellular);
            java.util.concurrent.CompletableFuture<Integer> createdProbe =
                    new java.util.concurrent.CompletableFuture<>();
            java.util.concurrent.CompletableFuture<Integer> existingProbe =
                    unconfirmedProbeInFlight.putIfAbsent(probeFlightKey, createdProbe);
            if (existingProbe != null) {
                try {
                    Integer learned = existingProbe.get(waveTimeout, java.util.concurrent.TimeUnit.MILLISECONDS);
                    if (learned != null && isStrategyAllowed(learned, nativeAvail)
                            && (!noMssClamp || mssClampForStrategy(learned) == 0)) {
                        int[] promoted = new int[plan.length + (containsInt(plan, plan.length, learned) ? 0 : 1)];
                        promoted[0] = learned;
                        int idx = 1;
                        for (int s : plan) {
                            if (s != learned && idx < promoted.length) promoted[idx++] = s;
                        }
                        effectivePlan = promoted;
                        effectiveConfirmed = true;
                    }
                } catch (Throwable ignored) {}
                probeFlightKey = null;
            } else {
                probeLeaderFuture = createdProbe;
            }
        }

        ReplayOutcome outcome;
        final boolean isYtStreamFast = isYoutubeStreamingDomain(hostKey)
                || isYoutubeStreamingDomain(effectiveSni)
                || isYoutubeStreamingDomain(destKey);
        try {
            outcome = executeParallelReplayPlan(initialDest, initMss, initWc,
                    firstPayload, looksTls, effectivePlan, dialer, call, waveTimeout, totalBudget,
                    effectiveConfirmed, isYtStreamFast);
            if (probeLeaderFuture != null) {
                probeLeaderFuture.complete(outcome.winningUpstream != null ? outcome.winningStrategy : null);
            }
        } catch (Throwable t) {
            if (probeLeaderFuture != null) probeLeaderFuture.complete(null);
            throw t;
        } finally {
            if (probeFlightKey != null && probeLeaderFuture != null) {
                unconfirmedProbeInFlight.remove(probeFlightKey, probeLeaderFuture);
            }
        }

        if (outcome.winningUpstream == null) {
            for (int i = 0; i < Math.min(outcome.attempts, effectivePlan.length); i++) {
                reportHostStrategyResult(hostKey, effectivePlan[i], false, false, startEpoch);
                reportSniStrategyResult(effectiveSni, effectivePlan[i], false, startEpoch);
            }
            if (call != null && call.systemWide && looksTls && !isDomesticDirectHost(effectiveSni)) {
                String masqueHost = (sniHost != null && !sniHost.isEmpty()) ? sniHost : destHost;
                if (tryFailoverSystemWideToMasque(client, call, masqueHost, destPort, firstPayload, 2_500)) {
                    recordMasqueL3Failover(destHost, masqueHost);
                    return;
                }
            }
            if ((call == null || !call.systemWide) && looksTls
                    && isInternalL3RelayRescueAllowed()
                    && isEligibleForL3RelayCascade(destHost, destPort)) {
                android.net.VpnService protVpn = (call != null) ? call.vpn : activeSystemDpiVpn;
                ColgramDohResolver.SocketProtector l3Prot = protVpn != null ? protVpn::protect : null;
                String cascadeTarget = (sniHost != null && !sniHost.isEmpty()) ? sniHost : destHost;
                Socket l3Sock = connectViaL3RelayCascade(cascadeTarget, destPort, l3RelayTimeoutMs(), l3Prot);
                if (l3Sock != null) {
                    if (call == null || call.track(l3Sock)) {
                        pipeViaL3Relay(client, l3Sock, call, generation, firstPayload, firstPayload.length, false);
                        return;
                    }
                    closeQuietly(l3Sock);
                }
            }
            ColgramLocalDnsProxy.recordPopStallFeedback(resolvedIp);
            Log.w(TAG, "DESYNC_ALL_FAILED host=" + hostKey + " sni=" + sniHost
                    + " ip=" + resolvedIp + " attempts=" + outcome.attempts
                    + " net=" + (cellular ? "4G" : "WiFi") + " native=" + nativeAvail);
            closeQuietly(client);
            if (call != null) call.done(client, null);
            if (call == null && isCurrentListener(generation)) completedRelays.incrementAndGet();
            return;
        }

        final Socket winner = outcome.winningUpstream;
        if (isTelegramDcIp(destHost) && startEpoch == currentNetworkEpoch()) {
            onDirectLayer1Success();
        }
        final boolean deferStreamConfirm = isVideoStallHost && outcome.firstReplyLen < 32_768;
        if (!deferStreamConfirm) {
            reportHostStrategyResult(hostKey, outcome.winningStrategy, true, outcome.attempts > 1, startEpoch);
            reportSniStrategyResult(effectiveSni, outcome.winningStrategy, true, startEpoch);
        }
        if (call == null && isCurrentListener(generation)) {
            toTargetBytes.addAndGet(firstPayload.length);
            addFromTargetBytes(outcome.firstReplyLen);
            reportStrategyResult(outcome.winningStrategy, true, dcBucketFor(destHost), startEpoch);
        }
        if (outcome.attempts > 1 || (call != null && call.systemWide
                && shouldLogDesyncOkFast(hostKey, safeElapsedRealtime()))) {
            Log.i(TAG, "DESYNC_OK host=" + hostKey + " strat=" + outcome.winningStrategy
                    + " attempt=" + outcome.attempts + " net=" + (cellular ? "4G" : "WiFi")
                    + " native=" + (winner instanceof ColgramNativeDesync.NativeSocket));
        }

        tuneSocketBuffers(client);
        tuneSocketBuffers(winner);
        try {
            OutputStream cout = client.getOutputStream();
            cout.write(outcome.firstReply, 0, outcome.firstReplyLen);
            cout.flush();
        } catch (Throwable writeErr) {
            closeQuietly(winner);
            closeQuietly(client);
            if (call != null) call.done(client, winner);
            if (call == null && isCurrentListener(generation)) completedRelays.incrementAndGet();
            return;
        }

        // Bidirectional full-speed relay on the winning upstream socket
        int replaySignedDc = ColgramTelegramDcAddresses.signedDcIdFor(destHost);
        boolean replayMainDc = (call == null || !call.systemWide)
                && (replaySignedDc > 0 || (replaySignedDc == 0 && isTelegramDcIp(destHost)));
        relayBidirectional(client, winner, call, generation, replayMainDc,
                hostKey, effectiveSni, outcome.winningStrategy, outcome.attempts > 1,
                startEpoch, outcome.firstReplyLen, deferStreamConfirm, resolvedIp);
    }

    static boolean isSocks5Greeting(byte[] buf, int len) {
        if (buf == null || len < 3 || len > 257) return false;
        if (buf[0] != 5) return false;
        int nmethods = buf[1] & 0xFF;
        return nmethods > 0 && len == 2 + nmethods;
    }

    static boolean isSocks5ConnectPacket(byte[] buf, int len) {
        if (buf == null || len < 8 || len > 262) return false;
        if (buf[0] != 5 || buf[1] != 1 || buf[2] != 0) return false;
        int atyp = buf[3] & 0xFF;
        if (atyp == 1) return len == 10;
        if (atyp == 4) return len == 22;
        if (atyp == 3) {
            int hostLen = buf[4] & 0xFF;
            return hostLen > 0 && len == 7 + hostLen;
        }
        return false;
    }

    static void sendSocks5ConnectDesynced(Socket dest, OutputStream out, byte[] buf, int len,
                                          int nativeMode) throws Exception {
        if (buf == null || len <= 0) return;
        try { dest.setTcpNoDelay(true); } catch (Throwable ignored) {}
        if (dest instanceof ColgramNativeDesync.NativeSocket && len > 2) {
            sendProxyHopDesyncedWithMode(dest, out, buf, len, nativeMode);
            return;
        }
        // CG64 [TOP-6]: Single 2-part split (1B + rest) without 2-byte Thread.sleep(4L) busy loop.
        if (len > 1) {
            out.write(buf, 0, 1);
            out.flush();
            out.write(buf, 1, len - 1);
            out.flush();
        } else {
            out.write(buf, 0, len);
            out.flush();
        }
    }

    private static int readProxyHopStage(Socket sock, byte[] buf, int timeoutMs) throws java.io.IOException {
        if (sock instanceof ColgramNativeDesync.NativeSocket) {
            return ((ColgramNativeDesync.NativeSocket) sock).readWithTimeout(buf, 0, buf.length, timeoutMs);
        }
        return ColgramFirstResponseReader.readFirst(sock, buf, timeoutMs);
    }

    private static void relaySocks5MultiStageDesync(Socket client, Socket winner,
                                                    byte[] firstPayload, byte[] replyBuf, int firstReplyLen,
                                                    int winningMode, CallListener call, long generation,
                                                    boolean cellular) {
        if (!isSocks5Greeting(firstPayload, firstPayload.length) || firstReplyLen < 2 || replyBuf[0] != 5) {
            return;
        }
        int selectedMethod = replyBuf[1] & 0xFF;
        if (selectedMethod != 0 && selectedMethod != 2) {
            return;
        }
        try {
            OutputStream cout = client.getOutputStream();
            OutputStream wout = winner.getOutputStream();
            int stageWaitMs = cellular ? 2_800 : 2_200;
            if (selectedMethod == 2) {
                // RFC 1929 username/password subnegotiation
                byte[] authPkt = ColgramInitialPacketReader.readInitialPacket(client, 513, 1024, stageWaitMs, 120);
                if (authPkt == null || authPkt.length < 3 || authPkt[0] != 1) {
                    if (authPkt != null && authPkt.length > 0) {
                        wout.write(authPkt);
                        wout.flush();
                    }
                    return;
                }
                wout.write(authPkt);
                wout.flush();
                if (call == null && isCurrentListener(generation)) toTargetBytes.addAndGet(authPkt.length);
                int authRepLen = readProxyHopStage(winner, replyBuf, stageWaitMs);
                if (authRepLen <= 0) return;
                cout.write(replyBuf, 0, authRepLen);
                cout.flush();
                if (call == null && isCurrentListener(generation)) addFromTargetBytes(authRepLen);
                if (authRepLen < 2 || replyBuf[0] != 1 || replyBuf[1] != 0) {
                    return;
                }
            }
            // Stage 2: intercept & desync SOCKS5 CONNECT packet (e.g. 05 01 00 01 95 9a ... or ATYP=3 host)
            byte[] connectPkt = ColgramInitialPacketReader.readInitialPacket(client, 262, 1024, stageWaitMs, 120);
            if (connectPkt == null || connectPkt.length == 0) return;
            if (isSocks5ConnectPacket(connectPkt, connectPkt.length)) {
                sendSocks5ConnectDesynced(winner, wout, connectPkt, connectPkt.length, winningMode);
            } else {
                sendProxyHopDesyncedWithMode(winner, wout, connectPkt, connectPkt.length, winningMode);
            }
            if (call == null && isCurrentListener(generation)) toTargetBytes.addAndGet(connectPkt.length);
            int connRepLen = readProxyHopStage(winner, replyBuf, cellular ? 3_500 : 2_800);
            if (connRepLen <= 0) return;
            cout.write(replyBuf, 0, connRepLen);
            cout.flush();
            if (call == null && isCurrentListener(generation)) addFromTargetBytes(connRepLen);
            if (connRepLen < 2 || replyBuf[0] != 5 || replyBuf[1] != 0) {
                return;
            }
            // Stage 3: intercept & desync first post-CONNECT payload (TLS/FakeTLS ClientHello or MTProto)
            byte[] postPkt = ColgramInitialPacketReader.readInitialPacket(
                    client, 2048, 8192, cellular ? 1_200 : 900, 150, 60);
            if (postPkt != null && postPkt.length > 0) {
                sendProxyHopDesyncedWithMode(winner, wout, postPkt, postPkt.length, winningMode);
                if (call == null && isCurrentListener(generation)) toTargetBytes.addAndGet(postPkt.length);
            }
        } catch (Throwable ignored) {
            // Fall through gracefully into relayBidirectional / normal EOF handling.
        }
    }

    /**
     * Bounded serial in-session fallback for third-party proxy hops (MTProto FakeTLS / SOCKS5 /
     * HTTP CONNECT): preserves every client payload byte identically (no TLS record splitting and
     * no parallel duplicate ClientHello waves) while trying up to 3 byte-preserving kernel modes
     * when the ISP drops or resets the first attempt with zero reply bytes.
     * For SOCKS5 hops, also continues desyncing SOCKS5 CONNECT and the first post-CONNECT payload
     * before entering transparent {@code relayBidirectional}.
     */
    private static void runReplayableProxyHopSession(final Socket client, final Socket initialDest,
                                                     final CallListener call, final long generation,
                                                     final String destHost, final int destPort,
                                                     final byte[] firstPayload, final boolean looksTls,
                                                     final long startEpoch) {
        final String resolvedIp = (initialDest instanceof ColgramNativeDesync.NativeSocket)
                ? ((ColgramNativeDesync.NativeSocket) initialDest).getRemoteIp()
                : (initialDest.getInetAddress() != null ? initialDest.getInetAddress().getHostAddress() : destHost);
        final boolean cellular = cellularNetwork;
        final int[] modes = buildProxyHopFallbackModes(looksTls, cellular);
        final int maxAttempts = ColgramNativeDesync.isAvailable() ? modes.length : 1;
        final long deadlineNs = System.nanoTime()
                + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(cellular ? 5_200L : 4_200L);
        final int perAttemptReadMs = cellular ? 1_600 : 1_300;
        byte[] replyBuf = borrowRelayBuffer();
        Socket winner = null;
        int firstReplyLen = 0;
        int winningMode = modes[0];
        Socket current = initialDest;
        try {
            for (int i = 0; i < maxAttempts; i++) {
                if (client.isClosed() || startEpoch != currentNetworkEpoch()) {
                    if (call != null && current != null) call.untrackUpstream(current);
                    closeQuietly(current);
                    current = null;
                    break;
                }
                if (i > 0) {
                    long remMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
                    if (remMs < 600L) break;
                    current = (call != null)
                            ? call.connectDirectIp(resolvedIp, destPort, 0, 0)
                            : connectDirectIp(resolvedIp, destPort, 0, 0);
                    if (current == null) continue;
                }
                try {
                    OutputStream dout = current.getOutputStream();
                    sendProxyHopDesyncedWithMode(current, dout, firstPayload, firstPayload.length, modes[i]);
                    long remMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
                    int readTimeout = (int) Math.max(400L, Math.min(perAttemptReadMs, remMs));
                    int n = (current instanceof ColgramNativeDesync.NativeSocket)
                            ? ((ColgramNativeDesync.NativeSocket) current).readWithTimeout(
                                    replyBuf, 0, replyBuf.length, readTimeout)
                            : ColgramFirstResponseReader.readFirst(current, replyBuf, readTimeout);
                    if (n > 0) {
                        winner = current;
                        current = null;
                        firstReplyLen = n;
                        winningMode = modes[i];
                        break;
                    }
                } catch (Throwable ignored) {
                }
                if (call != null && current != null) call.untrackUpstream(current);
                closeQuietly(current);
                current = null;
            }
            if (winner == null) {
                if ((call == null || !call.systemWide) && !client.isClosed()
                        && isInternalL3RelayRescueAllowed()
                        && isEligibleForL3RelayCascade(destHost, destPort, true)) {
                    android.net.VpnService protVpn = (call != null) ? call.vpn : activeSystemDpiVpn;
                    ColgramDohResolver.SocketProtector l3Prot = protVpn != null ? protVpn::protect : null;
                    Socket l3Sock = connectViaL3RelayCascade(destHost, destPort, l3RelayTimeoutMs(), l3Prot, true);
                    if (l3Sock != null) {
                        if (call == null || call.track(l3Sock)) {
                            recycleRelayBuffer(replyBuf);
                            replyBuf = null;
                            pipeViaL3Relay(client, l3Sock, call, generation, firstPayload, firstPayload.length, false);
                            return;
                        }
                        closeQuietly(l3Sock);
                    }
                }
                closeQuietly(client);
                if (call != null) call.done(client, null);
                if (call == null && isCurrentListener(generation)) completedRelays.incrementAndGet();
                return;
            }
            if (winner instanceof ColgramNativeDesync.NativeSocket) {
                ((ColgramNativeDesync.NativeSocket) winner).unclampWindow();
            }
            if (call == null && isCurrentListener(generation)) {
                toTargetBytes.addAndGet(firstPayload.length);
                addFromTargetBytes(firstReplyLen);
            }
            tuneSocketBuffers(client);
            tuneSocketBuffers(winner);
            OutputStream cout = client.getOutputStream();
            cout.write(replyBuf, 0, firstReplyLen);
            cout.flush();
            if (isSocks5Greeting(firstPayload, firstPayload.length)) {
                relaySocks5MultiStageDesync(client, winner, firstPayload, replyBuf, firstReplyLen,
                        winningMode, call, generation, cellular);
            }
        } catch (Throwable writeErr) {
            closeQuietly(winner);
            closeQuietly(current);
            closeQuietly(client);
            if (call != null) call.done(client, winner);
            if (call == null && isCurrentListener(generation)) completedRelays.incrementAndGet();
            return;
        } finally {
            if (current != null) closeQuietly(current);
            recycleRelayBuffer(replyBuf);
        }
        relayBidirectional(client, winner, call, generation, false);
    }

    private static void pipeStandardOrWsSession(final Socket client, final Socket dest, final CallListener call,
                                                final long generation, final boolean telegram,
                                                final String destHost, final int destPort,
                                                final boolean overlayActive, final byte[] firstPayload,
                                                final boolean looksTls, final String hostKey,
                                                final boolean isMedia, final long startEpoch) {
        pipeStandardOrWsSession(client, dest, call, generation, telegram, destHost, destPort,
                overlayActive, firstPayload, looksTls, hostKey, isMedia, startEpoch, false);
    }

    private static void pipeStandardOrWsSession(final Socket client, final Socket dest, final CallListener call,
                                                final long generation, final boolean telegram,
                                                final String destHost, final int destPort,
                                                final boolean overlayActive, final byte[] firstPayload,
                                                final boolean looksTls, final String hostKey,
                                                final boolean isMedia, final long startEpoch,
                                                final boolean proxyHop) {
        tuneSocketBuffers(client);
        tuneSocketBuffers(dest);
        final boolean wsCapable = !proxyHop && !overlayActive
                && isWsCapableForSession(call != null, call != null && call.systemWide, "149.154.167.220".equals(destHost))
                && telegram && ColgramTelegramWsBridge.supports(destHost, destPort)
                && !isNonWssEndpoint(destHost, destPort);
        final long wsAwaitMs = ColgramTelegramWsBridge.maxDialWallMs() + 800L;
        final java.util.concurrent.atomic.AtomicLong fromTarget =
                new java.util.concurrent.atomic.AtomicLong(0);
        final Object handoffLock = new Object();
        final java.util.concurrent.atomic.AtomicBoolean firstReplySeen =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicBoolean wsHandoffStarted =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicBoolean clientSideClosed =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.CountDownLatch wsDialDone =
                new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicReference<ColgramTelegramWsBridge.WsSession> wsSessionRef =
                new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<Socket> rawWinnerSocketRef =
                new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<Socket> l3RelaySocketRef =
                new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<ColgramTelegramWsBridge.Obfuscated2FrameSplitter> wsSplitterRef =
                new java.util.concurrent.atomic.AtomicReference<>();
        // Never replay an already-sent Telegram MTProto auth_key handshake onto a third-party L3
        // relay exit IP in the same session: if the direct carrier packet arrives late, Telegram sees
        // the identical auth_key from two IPs simultaneously and revokes the session (AUTH_KEY_DUPLICATED).
        // Direct raw -> direct official WSS (/apiws) stays enabled because both share the device's IP.
        final boolean l3HandoffCapable = !overlayActive
                && isInternalL3RelayRescueAllowed()
                && (proxyHop
                        ? isEligibleForL3RelayCascade(destHost, destPort, true)
                        : (!telegram && isEligibleForL3RelayCascade(destHost, destPort)));
        int initRawDc = (telegram && !looksTls && firstPayload != null && firstPayload.length >= 64)
                ? ColgramTelegramWsBridge.extractRawDcFromObfuscated2(firstPayload, firstPayload.length)
                : 0;
        final boolean mainDc = telegram && classifyMainDcFromObfuscated2(initRawDc, !isMedia);
        final boolean isSysWide = (call != null && call.systemWide);
        final boolean allowL3Handoff = l3HandoffCapable && !isSysWide;
        final boolean allowMasqueFailover = isSysWide && !proxyHop && !telegram
                && !isDomesticDirectHost(destHost) && isLocalMasqueReadyForSystemWide(call);
        final int chosenStrategyVal = pickStrategyForHost(hostKey);
        final java.util.concurrent.atomic.AtomicReference<ActiveSession> trackedRef =
                new java.util.concurrent.atomic.AtomicReference<>(
                        registerActiveSession(client, dest, telegram, mainDc, isSysWide));
        final java.util.concurrent.atomic.AtomicBoolean t2cDone =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.CountDownLatch t2cLatch =
                new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicLong lastRxAt =
                new java.util.concurrent.atomic.AtomicLong(safeElapsedRealtime());
        final boolean rawMtprotoReplayCapable = !proxyHop && !overlayActive && telegram && !looksTls;
        final java.io.ByteArrayOutputStream wsReplayBuf =
                (wsCapable || allowL3Handoff || allowMasqueFailover || rawMtprotoReplayCapable)
                        ? new java.io.ByteArrayOutputStream(512) : null;
        final boolean[] replayActive = new boolean[]{((wsCapable || rawMtprotoReplayCapable) && !looksTls)
                || ((allowL3Handoff || allowMasqueFailover) && firstPayload.length > 0)};
        if (replayActive[0] && firstPayload.length > 0) {
            wsReplayBuf.write(firstPayload, 0, firstPayload.length);
        }

        // Client -> Target
        if (!executeWorker(() -> {
            boolean clientClosed = false;
            boolean cleanClientEof = false;
            boolean c2sAttachedHandoff = false;
            InputStream cin = null;
            try {
                cin = client.getInputStream();
                OutputStream dout = dest.getOutputStream();
                try {
                    if (overlayActive && firstPayload.length > 0) {
                        dout.write(firstPayload, 0, firstPayload.length);
                        dout.flush();
                        ActiveSession t = trackedRef.get();
                        if (t != null) t.onClientTx(safeElapsedRealtime(), firstPayload.length);
                        if (call == null && isCurrentListener(generation)) toTargetBytes.addAndGet(firstPayload.length);
                    } else if (proxyHop && firstPayload.length > 1) {
                        sendProxyHopDesynced(dest, dout, firstPayload, firstPayload.length);
                        ActiveSession t = trackedRef.get();
                        if (t != null) t.onClientTx(safeElapsedRealtime(), firstPayload.length);
                        if (call == null && isCurrentListener(generation)) toTargetBytes.addAndGet(firstPayload.length);
                    } else if (firstPayload.length > 1) {
                        if (!looksTls && !telegram && !proxyHop
                                && findHttpHostSplit(firstPayload, firstPayload.length) <= 0) {
                            dout.write(firstPayload, 0, firstPayload.length);
                            dout.flush();
                        } else {
                            sendDesynced(dest, dout, firstPayload, firstPayload.length, chosenStrategyVal);
                        }
                        ActiveSession t = trackedRef.get();
                        if (t != null) t.onClientTx(safeElapsedRealtime(), firstPayload.length);
                        if (call == null && isCurrentListener(generation)) toTargetBytes.addAndGet(firstPayload.length);
                    } else if (firstPayload.length == 1) {
                        dout.write(firstPayload, 0, 1);
                        dout.flush();
                        ActiveSession t = trackedRef.get();
                        if (t != null) t.onClientTx(safeElapsedRealtime(), 1);
                        if (call == null && isCurrentListener(generation)) toTargetBytes.incrementAndGet();
                    }
                } catch (java.io.IOException writeErr) {
                    if ((!wsCapable && !allowL3Handoff && !allowMasqueFailover && !rawMtprotoReplayCapable) || firstReplySeen.get()) throw writeErr;
                    try {
                        wsDialDone.await(wsAwaitMs + L3_RELAY_CONNECT_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    if (wsSessionRef.get() == null && rawWinnerSocketRef.get() == null && l3RelaySocketRef.get() == null) throw writeErr;
                    c2sAttachedHandoff = true;
                }

                byte[] buffer = borrowRelayBuffer();
                boolean pendingLateInitial = (firstPayload == null || firstPayload.length == 0);
                try {
                    int len;
                    while (true) {
                    try {
                        len = cin.read(buffer);
                    } catch (java.io.IOException clientReadErr) {
                        clientClosed = true;
                        clientSideClosed.set(true);
                        throw clientReadErr;
                    }
                    if (len == -1) {
                        clientClosed = true;
                        cleanClientEof = true;
                        clientSideClosed.set(true);
                        break;
                    }
                    final boolean isLateInitialChunk = pendingLateInitial;
                    if (pendingLateInitial) {
                        pendingLateInitial = false;
                    }
                    ActiveSession lateTracked = trackedRef.get();
                    if (isLateInitialChunk && telegram && !looksTls && len >= 64 && lateTracked != null) {
                        int lateRawDc = ColgramTelegramWsBridge.extractRawDcFromObfuscated2(buffer, len);
                        lateTracked.updateMainDcFromObfuscated2RawDc(lateRawDc);
                    }
                    boolean appendedToReplay = false;
                    ColgramTelegramWsBridge.WsSession activeWs;
                    Socket activeRaw;
                    Socket activeL3;
                    synchronized (handoffLock) {
                        activeWs = wsSessionRef.get();
                        activeRaw = rawWinnerSocketRef.get();
                        activeL3 = l3RelaySocketRef.get();
                        if (activeWs == null && activeRaw == null && activeL3 == null && !wsHandoffStarted.get() && replayActive[0]) {
                            if (wsReplayBuf.size() + len <= 65536) {
                                wsReplayBuf.write(buffer, 0, len);
                                appendedToReplay = true;
                            } else {
                                replayActive[0] = false;
                                wsReplayBuf.reset();
                            }
                        }
                    }
                    if (activeWs == null && activeRaw == null && activeL3 == null && wsHandoffStarted.get()) {
                        try {
                            wsDialDone.await(wsAwaitMs + L3_RELAY_CONNECT_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                        activeWs = wsSessionRef.get();
                        activeRaw = rawWinnerSocketRef.get();
                        activeL3 = l3RelaySocketRef.get();
                        if (activeWs == null && activeRaw == null && activeL3 == null) break;
                    }
                    if (activeWs != null) {
                        c2sAttachedHandoff = true;
                        if (!appendedToReplay) {
                            ActiveSession t = trackedRef.get();
                            if (t != null) {
                                t.onClientTx(safeElapsedRealtime(), len);
                                t.writingUpstream = true;
                            }
                            try {
                                ColgramTelegramWsBridge.Obfuscated2FrameSplitter splitter = wsSplitterRef.get();
                                if (splitter != null) {
                                    splitter.feedToSession(buffer, 0, len, activeWs);
                                } else {
                                    activeWs.sendBinary(buffer, 0, len);
                                }
                            } finally {
                                if (t != null) t.writingUpstream = false;
                            }
                            if (t != null) t.onClientTx(safeElapsedRealtime(), 0);
                            if (isCurrentListener(generation)) toTargetBytes.addAndGet(len);
                        }
                    } else if (activeRaw != null) {
                        c2sAttachedHandoff = true;
                        if (!appendedToReplay) {
                            OutputStream rawOut = activeRaw.getOutputStream();
                            rawOut.write(buffer, 0, len);
                            flushIfDrained(cin, rawOut);
                            ActiveSession t = trackedRef.get();
                            if (t != null) t.onClientTx(safeElapsedRealtime(), len);
                            if (call == null && isCurrentListener(generation)) toTargetBytes.addAndGet(len);
                        }
                    } else if (activeL3 != null) {
                        c2sAttachedHandoff = true;
                        if (!appendedToReplay) {
                            OutputStream l3Out = activeL3.getOutputStream();
                            l3Out.write(buffer, 0, len);
                            flushIfDrained(cin, l3Out);
                            ActiveSession t = trackedRef.get();
                            if (t != null) t.onClientTx(safeElapsedRealtime(), len);
                            if (call == null && isCurrentListener(generation)) toTargetBytes.addAndGet(len);
                        }
                    } else {
                        byte[] lateInitPayload = (isLateInitialChunk && !overlayActive && len > 1)
                                ? extractLateInitialDesyncPayload(client, cin, buffer, len, destPort, proxyHop)
                                : null;
                        int txLen = lateInitPayload != null ? lateInitPayload.length : len;
                        if (lateInitPayload != null && (allowL3Handoff || allowMasqueFailover) && wsReplayBuf != null) {
                            synchronized (handoffLock) {
                                if (wsSessionRef.get() == null && rawWinnerSocketRef.get() == null
                                        && l3RelaySocketRef.get() == null && !wsHandoffStarted.get()
                                        && wsReplayBuf.size() + lateInitPayload.length <= 65536) {
                                    wsReplayBuf.write(lateInitPayload, 0, lateInitPayload.length);
                                    replayActive[0] = true;
                                    appendedToReplay = true;
                                }
                            }
                        }
                        try {
                            if (lateInitPayload != null && lateInitPayload.length > 1) {
                                if (proxyHop) {
                                    sendProxyHopDesynced(dest, dout, lateInitPayload, lateInitPayload.length);
                                } else {
                                    boolean lateTls = ColgramTlsMimic.looksLikeClientHello(lateInitPayload);
                                    String lateSni = lateTls
                                            ? ColgramTlsMimic.extractSniHostname(lateInitPayload, lateInitPayload.length)
                                            : null;
                                    int lateStrat = (lateSni != null && !lateSni.isEmpty())
                                            ? pickStrategyForHost(baseDomainKey(lateSni))
                                            : chosenStrategyVal;
                                    sendDesynced(dest, dout, lateInitPayload, lateInitPayload.length, lateStrat);
                                }
                            } else {
                                dout.write(buffer, 0, len);
                                flushIfDrained(cin, dout);
                            }
                            ActiveSession t = trackedRef.get();
                            if (t != null) t.onClientTx(safeElapsedRealtime(), txLen);
                            if (isCurrentListener(generation)) toTargetBytes.addAndGet(txLen);
                        } catch (Exception desyncOrWriteErr) {
                            if (!(desyncOrWriteErr instanceof java.io.IOException)) {
                                throw new java.io.IOException(desyncOrWriteErr);
                            }
                            java.io.IOException writeErr = (java.io.IOException) desyncOrWriteErr;
                            if ((!wsCapable && !allowL3Handoff && !allowMasqueFailover && !rawMtprotoReplayCapable) || firstReplySeen.get()) throw writeErr;
                            try {
                                wsDialDone.await(wsAwaitMs + L3_RELAY_CONNECT_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                            }
                            activeWs = wsSessionRef.get();
                            activeRaw = rawWinnerSocketRef.get();
                            activeL3 = l3RelaySocketRef.get();
                            if (activeWs == null && activeRaw == null && activeL3 == null) throw writeErr;
                            c2sAttachedHandoff = true;
                            if (!appendedToReplay) {
                                byte[] forwardBuf = lateInitPayload != null ? lateInitPayload : buffer;
                                int forwardLen = lateInitPayload != null ? lateInitPayload.length : len;
                                if (activeWs != null) {
                                    ActiveSession t = trackedRef.get();
                                    if (t != null) {
                                        t.onClientTx(safeElapsedRealtime(), forwardLen);
                                        t.writingUpstream = true;
                                    }
                                    try {
                                        ColgramTelegramWsBridge.Obfuscated2FrameSplitter splitter = wsSplitterRef.get();
                                        if (splitter != null) {
                                            splitter.feedToSession(forwardBuf, 0, forwardLen, activeWs);
                                        } else {
                                            activeWs.sendBinary(forwardBuf, 0, forwardLen);
                                        }
                                    } finally {
                                        if (t != null) t.writingUpstream = false;
                                    }
                                    if (t != null) t.onClientTx(safeElapsedRealtime(), 0);
                                    if (isCurrentListener(generation)) toTargetBytes.addAndGet(forwardLen);
                                } else {
                                    Socket targetHandoff = activeRaw != null ? activeRaw : activeL3;
                                    OutputStream l3Out = targetHandoff.getOutputStream();
                                    l3Out.write(forwardBuf, 0, forwardLen);
                                    l3Out.flush();
                                    if (call == null && isCurrentListener(generation)) toTargetBytes.addAndGet(forwardLen);
                                }
                            }
                        }
                    }
                }
                } finally {
                    recycleRelayBuffer(buffer);
                }
            } catch (Throwable c2sErr) {
                if (clientSideClosed.get() || probeClientClosedQuick(client, cin)) {
                    clientSideClosed.set(true);
                    clientClosed = true;
                }
            } finally {
                if (clientClosed) {
                    clientSideClosed.set(true);
                }
                // Guard wsSessionRef / rawWinnerSocketRef / l3RelaySocketRef ownership: NEVER let a C2S timeout or
                // raw-dest write error close an active T2C-owned handoff session or client socket!
                boolean closeClientAndHandoff;
                ColgramTelegramWsBridge.WsSession ownedWs = null;
                Socket ownedRaw = null;
                Socket ownedL3 = null;
                synchronized (handoffLock) {
                    if (clientClosed || (!wsCapable && !allowL3Handoff && !allowMasqueFailover && !rawMtprotoReplayCapable) || firstReplySeen.get()) {
                        closeClientAndHandoff = true;
                        ownedWs = wsSessionRef.get();
                        ownedRaw = rawWinnerSocketRef.get();
                        ownedL3 = l3RelaySocketRef.get();
                    } else if (c2sAttachedHandoff
                            && (wsSessionRef.get() != null || rawWinnerSocketRef.get() != null || l3RelaySocketRef.get() != null)) {
                        closeClientAndHandoff = true;
                        ownedWs = wsSessionRef.get();
                        ownedRaw = rawWinnerSocketRef.get();
                        ownedL3 = l3RelaySocketRef.get();
                    } else {
                        closeClientAndHandoff = false;
                    }
                }
                if (cleanClientEof && firstReplySeen.get() && ownedWs == null && ownedRaw == null && ownedL3 == null) {
                    awaitHalfCloseDrain(dest, t2cDone, t2cLatch, lastRxAt, isSysWide);
                    closeQuietly(client);
                    closeQuietly(dest);
                } else {
                    if (closeClientAndHandoff) {
                        closeQuietly(client);
                        closeQuietly(ownedWs);
                        closeQuietly(ownedRaw);
                        closeQuietly(ownedL3);
                    }
                    closeQuietly(dest);
                }
            }
        }, isSysWide)) {
            unregisterActiveSession(trackedRef.getAndSet(null));
            closeQuietly(dest);
            closeQuietly(client);
            if (call != null) call.done(client, dest);
            return;
        }

        // Target -> Client (direct with parallel WSS || 3-lane raw ByeDPI race -> Layer-2 L3-relay failover)
        final java.util.concurrent.CompletableFuture<ColgramTelegramWsBridge.WsSession> specWsFuture =
                speculativeWsByRawSocket.remove(dest);
        final boolean coldUnverifiedRaw = telegram && !proxyHop && !overlayActive && wsCapable
                && dcRawReplied.get(dcBucketFor(destHost)) == 0;
        ColgramTelegramWsBridge.WsSession ws = null;
        Socket rawWinnerSock = null;
        Socket l3RelaySock = null;
        byte[] buffer = null;
        try {
            InputStream din = dest.getInputStream();
            OutputStream cout = client.getOutputStream();
            buffer = borrowRelayBuffer();
            final int replyTimeout;
            long observedRttMs = 0L;
            try {
                observedRttMs = Math.max(
                        org.colgram.core.net.MasqueH2Engine.getObservedPingRttMs(),
                        Math.max(0L, ColgramTelegramWsBridge.getEffectiveLiveRttMs()));
            } catch (Throwable ignored) {}
            int coldRawMs = computeColdUnverifiedRawTimeoutMs(observedRttMs);
            if (call != null) {
                if (call.systemWide && telegram) {
                    replyTimeout = coldUnverifiedRaw ? coldRawMs : firstReplyTimeoutMs();
                } else if (allowMasqueFailover && !looksTls && isClientSpeaksFirstPort(destPort)) {
                    replyTimeout = 2_500;
                } else {
                    replyTimeout = 0; // Never kill SSH / games / VoIP signaling / server-speaks-first TCP
                }
            } else if (overlayActive) {
                replyTimeout = 0;
            } else {
                replyTimeout = coldUnverifiedRaw ? coldRawMs : firstReplyTimeoutMs(proxyHop);
            }
            int len = replyTimeout > 0
                    ? (dest instanceof ColgramNativeDesync.NativeSocket
                            ? ((ColgramNativeDesync.NativeSocket) dest).readWithTimeout(buffer, 0, buffer.length, replyTimeout)
                            : ColgramFirstResponseReader.readFirst(dest, buffer, replyTimeout))
                    : din.read(buffer);
            if (len > 0) {
                discardSpeculativeWsFuture(specWsFuture);
                if (dest instanceof ColgramNativeDesync.NativeSocket) {
                    ((ColgramNativeDesync.NativeSocket) dest).unclampWindow();
                }
                long firstRxNow = safeElapsedRealtime();
                lastRxAt.set(firstRxNow);
                ActiveSession tFirst = trackedRef.get();
                if (tFirst != null) tFirst.onUpstreamRx(firstRxNow);
                firstReplySeen.set(true);
                if (telegram) onDirectLayer1Success();
                synchronized (handoffLock) {
                    replayActive[0] = false;
                    if (wsReplayBuf != null) wsReplayBuf.reset();
                }
                if (telegram) {
                    if (call == null) publishUpstream(generation, UPSTREAM_REPLY);
                    if (!overlayActive) {
                        int dcBucket = dcBucketFor(destHost);
                        dcRawReplied.set(dcBucket, 1);
                        dcRawFailed.set(dcBucket, 0);
                        persistWssTransportPreferred(cellularNetwork, false);
                    }
                }
                fromTarget.addAndGet(len);
                if (call == null && isCurrentListener(generation)) {
                    addFromTargetBytes(len);
                    if (mainDc) recordMainDcRx(len, safeElapsedRealtime());
                }
                cout.write(buffer, 0, len);
                cout.flush();
                while ((len = din.read(buffer)) != -1) {
                    long loopNow = safeElapsedRealtime();
                    lastRxAt.set(loopNow);
                    ActiveSession tLoop = trackedRef.get();
                    if (tLoop != null) tLoop.onUpstreamRx(loopNow);
                    fromTarget.addAndGet(len);
                    if (call == null && isCurrentListener(generation)) {
                        addFromTargetBytes(len);
                        if (mainDc) recordMainDcRx(len, loopNow);
                    }
                    cout.write(buffer, 0, len);
                    flushIfDrained(din, cout);
                }
                onMainDcUpstreamClosedUnexpectedly(trackedRef.get(), clientSideClosed.get());
            } else if (!clientSideClosed.get() && !client.isClosed()) {
                if (telegram && call == null) publishUpstream(generation, UPSTREAM_SILENT);
                safeLogW("upstream stayed silent (EOF) on " + dest.getRemoteSocketAddress());
                recordSilentEndpoint(dest, telegram, overlayActive, wsCapable, startEpoch);
            }
        } catch (SocketTimeoutException silent) {
            if (!clientSideClosed.get() && !client.isClosed()) {
                if (telegram && call == null) publishUpstream(generation, UPSTREAM_SILENT);
                safeLogW("upstream stayed silent on " + dest.getRemoteSocketAddress()
                        + " host=" + hostKey + " strat=" + chosenStrategyVal);
                recordSilentEndpoint(dest, telegram, overlayActive, wsCapable, startEpoch);
            }
        } catch (Throwable failed) {
            if (firstReplySeen.get()) {
                onMainDcUpstreamClosedUnexpectedly(trackedRef.get(), clientSideClosed.get());
            }
            if (fromTarget.get() == 0L && !clientSideClosed.get() && !client.isClosed()) {
                if (telegram && call == null) publishUpstream(generation, UPSTREAM_SILENT);
                recordSilentEndpoint(dest, telegram, overlayActive, wsCapable, startEpoch);
            }
        } finally {
            t2cDone.set(true);
            t2cLatch.countDown();
            closeQuietly(dest);
            boolean l3Carried = false;
            boolean rawReplayWon = false;
            int winningRawStrategy = -1;
            if ((wsCapable || allowL3Handoff || allowMasqueFailover || rawMtprotoReplayCapable)
                    && fromTarget.get() == 0L && !firstReplySeen.get() && !clientSideClosed.get()) {
                byte[] replayBytes = null;
                synchronized (handoffLock) {
                    if (!firstReplySeen.get() && !clientSideClosed.get() && replayActive[0]
                            && wsReplayBuf != null && wsReplayBuf.size() > 0) {
                        wsHandoffStarted.set(true);
                        replayBytes = wsReplayBuf.toByteArray();
                        replayActive[0] = false;
                        wsReplayBuf.reset();
                    }
                }
                final boolean canDialWsHandoff = wsCapable && replayBytes != null && replayBytes.length >= 64 && !looksTls;
                final boolean canReplayRawMulti = rawMtprotoReplayCapable && replayBytes != null && replayBytes.length >= 64
                        && !clientSideClosed.get() && startEpoch == currentNetworkEpoch();
                ReplayOutcome rawOutcome = null;
                if (canDialWsHandoff && specWsFuture != null && specWsFuture.isDone()) {
                    try {
                        ColgramTelegramWsBridge.WsSession readySpec = specWsFuture.getNow(null);
                        if (readySpec != null && !readySpec.isClosed()) {
                            ws = readySpec;
                        }
                    } catch (Throwable ignored) {}
                }
                if (ws == null && canDialWsHandoff && canReplayRawMulti) {
                    final byte[] finalReplayBytes = replayBytes;
                    final java.util.concurrent.atomic.AtomicReference<ColgramTelegramWsBridge.WsSession> racedWsRef =
                            new java.util.concurrent.atomic.AtomicReference<>();
                    final java.util.concurrent.atomic.AtomicReference<ReplayOutcome> racedRawRef =
                            new java.util.concurrent.atomic.AtomicReference<>();
                    final java.util.concurrent.atomic.AtomicBoolean raceDecided =
                            new java.util.concurrent.atomic.AtomicBoolean(false);
                    final java.util.concurrent.CountDownLatch raceLatch =
                            new java.util.concurrent.CountDownLatch(1);
                    final java.util.concurrent.atomic.AtomicInteger raceLeft =
                            new java.util.concurrent.atomic.AtomicInteger(2);
                    int rawDcHint = ColgramTelegramWsBridge.extractRawDcFromObfuscated2(
                            finalReplayBytes, finalReplayBytes.length);
                    final int effectiveSignedDcHint =
                            ColgramTelegramDcAddresses.resolveEffectiveSignedDc(destHost, rawDcHint);
                    final boolean mediaDcHint = resolveReplayMediaDcHint(destHost, finalReplayBytes, isMedia);

                    if (!executeDialRace(() -> {
                        ColgramTelegramWsBridge.WsSession candidateWs = null;
                        try {
                            if (specWsFuture != null) {
                                try {
                                    candidateWs = specWsFuture.get(
                                            ColgramTelegramWsBridge.maxDialWallMs(),
                                            java.util.concurrent.TimeUnit.MILLISECONDS);
                                } catch (Throwable ignored) {}
                            }
                            if ((candidateWs == null || candidateWs.isClosed())
                                    && !raceDecided.get() && !clientSideClosed.get()) {
                                closeQuietly(candidateWs);
                                candidateWs = null;
                                if (call != null && call.systemWide && call.vpn != null) {
                                    final android.net.VpnService owner = call.vpn;
                                    candidateWs = (effectiveSignedDcHint != 0)
                                            ? ColgramTelegramWsBridge.dialSignedDc(
                                                    effectiveSignedDcHint, owner::protect, owner::protect, true)
                                            : ColgramTelegramWsBridge.dialProtected(
                                                    destHost, destPort, owner::protect, owner::protect, mediaDcHint, true);
                                } else if (call == null) {
                                    android.net.VpnService sysVpn = activeSystemDpiVpn;
                                    if (effectiveSignedDcHint != 0) {
                                        candidateWs = ColgramTelegramWsBridge.dialSignedDc(
                                                effectiveSignedDcHint,
                                                sysVpn != null ? sysVpn::protect : null,
                                                sysVpn != null ? sysVpn::protect : null,
                                                true);
                                    } else {
                                        candidateWs = (sysVpn != null)
                                                ? ColgramTelegramWsBridge.dialProtected(
                                                        destHost, destPort, sysVpn::protect, sysVpn::protect, mediaDcHint, true)
                                                : ColgramTelegramWsBridge.dial(destHost, destPort, mediaDcHint);
                                    }
                                }
                            }
                            if (candidateWs != null && !candidateWs.isClosed() && !clientSideClosed.get()
                                    && raceDecided.compareAndSet(false, true)) {
                                racedWsRef.set(candidateWs);
                                candidateWs = null;
                                raceLatch.countDown();
                            }
                        } finally {
                            closeQuietly(candidateWs);
                            if (raceLeft.decrementAndGet() == 0) raceLatch.countDown();
                        }
                    })) {
                        if (raceLeft.decrementAndGet() == 0) raceLatch.countDown();
                    }

                    if (!executeDialRace(() -> {
                        ReplayOutcome candRaw = null;
                        try {
                            candRaw = replayRawMtprotoMultiLane(
                                    destHost, destPort, finalReplayBytes, chosenStrategyVal, call, startEpoch);
                            if (candRaw != null && candRaw.winningUpstream != null && candRaw.firstReplyLen > 0
                                    && !clientSideClosed.get() && raceDecided.compareAndSet(false, true)) {
                                racedRawRef.set(candRaw);
                                candRaw = null;
                                raceLatch.countDown();
                            }
                        } finally {
                            if (candRaw != null && candRaw.winningUpstream != null) {
                                closeQuietly(candRaw.winningUpstream);
                            }
                            if (raceLeft.decrementAndGet() == 0) raceLatch.countDown();
                        }
                    })) {
                        if (raceLeft.decrementAndGet() == 0) raceLatch.countDown();
                    }

                    try {
                        raceLatch.await(Math.max(ColgramTelegramWsBridge.maxDialWallMs() + 400L, 3_400L),
                                java.util.concurrent.TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    raceDecided.set(true);
                    ws = racedWsRef.get();
                    rawOutcome = racedRawRef.get();
                    if (ws != null && rawOutcome != null) {
                        closeQuietly(rawOutcome.winningUpstream);
                        rawOutcome = null;
                    }
                } else if (ws == null && canReplayRawMulti) {
                    discardSpeculativeWsFuture(specWsFuture);
                    try {
                        rawOutcome = replayRawMtprotoMultiLane(
                                destHost, destPort, replayBytes, chosenStrategyVal, call, startEpoch);
                    } catch (Throwable ignored) {}
                } else if (ws == null) {
                    discardSpeculativeWsFuture(specWsFuture);
                }

                if (ws == null && rawOutcome != null && rawOutcome.winningUpstream != null
                        && rawOutcome.firstReplyLen > 0 && !clientSideClosed.get()) {
                    try {
                        rawWinnerSock = rawOutcome.winningUpstream;
                        if (rawWinnerSock instanceof ColgramNativeDesync.NativeSocket) {
                            boolean sysVpnActive = (call != null && call.vpn != null) || activeSystemDpiVpn != null;
                            applyAdaptiveCellularKeepalive((ColgramNativeDesync.NativeSocket) rawWinnerSock, sysVpnActive);
                        }
                        if (call == null || call.track(rawWinnerSock)) {
                            int dcBucket = dcBucketFor(destHost);
                            dcRawReplied.set(dcBucket, 1);
                            dcRawFailed.set(dcBucket, 0);
                            persistWssTransportPreferred(cellularNetwork, false);
                            onDirectLayer1Success();
                            reportStrategyResult(rawOutcome.winningStrategy, true, dcBucket, startEpoch);
                            boolean rawPub;
                            synchronized (handoffLock) {
                                rawPub = !clientSideClosed.get();
                                if (rawPub) rawWinnerSocketRef.set(rawWinnerSock);
                            }
                            wsDialDone.countDown();
                            if (rawPub) {
                                rawReplayWon = true;
                                winningRawStrategy = rawOutcome.winningStrategy;
                                firstReplySeen.set(true);
                                if (call == null) publishUpstream(generation, UPSTREAM_REPLY);
                                ActiveSession rawTracked = registerActiveSession(
                                        client, rawWinnerSock, telegram, mainDc, isSysWide);
                                long firstNow = safeElapsedRealtime();
                                rawTracked.onClientTx(firstNow, replayBytes.length);
                                rawTracked.onUpstreamRx(firstNow);
                                unregisterActiveSession(trackedRef.getAndSet(rawTracked));
                                OutputStream cout = client.getOutputStream();
                                fromTarget.addAndGet(rawOutcome.firstReplyLen);
                                if (call == null && isCurrentListener(generation)) {
                                    toTargetBytes.addAndGet(replayBytes.length);
                                    addFromTargetBytes(rawOutcome.firstReplyLen);
                                    if (mainDc) recordMainDcRx(rawOutcome.firstReplyLen, firstNow);
                                }
                                cout.write(rawOutcome.firstReply, 0, rawOutcome.firstReplyLen);
                                cout.flush();
                                InputStream rawIn = rawWinnerSock.getInputStream();
                                if (buffer == null) buffer = borrowRelayBuffer();
                                int n;
                                while ((n = rawIn.read(buffer)) != -1) {
                                    long rxNow = safeElapsedRealtime();
                                    rawTracked.onUpstreamRx(rxNow);
                                    fromTarget.addAndGet(n);
                                    if (call == null && isCurrentListener(generation)) {
                                        addFromTargetBytes(n);
                                        if (mainDc) recordMainDcRx(n, rxNow);
                                    }
                                    cout.write(buffer, 0, n);
                                    flushIfDrained(rawIn, cout);
                                }
                                onMainDcUpstreamClosedUnexpectedly(rawTracked, clientSideClosed.get());
                            }
                        } else {
                            closeQuietly(rawWinnerSock);
                            rawWinnerSock = null;
                        }
                    } catch (Throwable ignored) {
                        if (rawReplayWon) {
                            onMainDcUpstreamClosedUnexpectedly(trackedRef.get(), clientSideClosed.get());
                        }
                    }
                }
                boolean wsPublished = false;
                if (!rawReplayWon && canDialWsHandoff) {
                    try {
                        int targetSignedDc = ColgramTelegramDcAddresses.signedDcIdFor(destHost);
                        boolean forcePatch = ((call == null || call.systemWide)
                                && !"149.154.167.220".equals(destHost) && targetSignedDc != 0);
                        int rawDc = ColgramTelegramWsBridge.extractRawDcFromObfuscated2(
                                replayBytes, replayBytes.length);
                        int effectiveSignedDc = ColgramTelegramDcAddresses.resolveEffectiveSignedDc(destHost, rawDc);
                        boolean sameDcValidRaw = ColgramTelegramWsBridge.Obfuscated2FrameSplitter.normalizeDcId(rawDc) > 0
                                && (targetSignedDc == 0
                                        || ColgramTelegramWsBridge.Obfuscated2FrameSplitter.normalizeDcId(rawDc)
                                                == ColgramTelegramWsBridge.Obfuscated2FrameSplitter.normalizeDcId(targetSignedDc));
                        boolean validRawDc = (!forcePatch || sameDcValidRaw)
                                && ColgramTelegramWsBridge.Obfuscated2FrameSplitter.normalizeDcId(rawDc) > 0;
                        boolean mediaDc = (effectiveSignedDc != 0)
                                ? (effectiveSignedDc < 0)
                                : (sameDcValidRaw
                                        ? ColgramTelegramWsBridge.isMediaDcId(rawDc)
                                        : (isMedia || (validRawDc && ColgramTelegramWsBridge.isMediaDcId(rawDc))));
                        if (ws == null) {
                            if (call != null && call.systemWide && call.vpn != null) {
                                final android.net.VpnService owner = call.vpn;
                                ws = (effectiveSignedDc != 0)
                                        ? ColgramTelegramWsBridge.dialSignedDc(
                                                effectiveSignedDc, owner::protect, owner::protect, true)
                                        : ColgramTelegramWsBridge.dialProtected(
                                                destHost, destPort, owner::protect, owner::protect, mediaDc, true);
                            } else if (call == null) {
                                android.net.VpnService sysVpn = activeSystemDpiVpn;
                                if (effectiveSignedDc != 0) {
                                    ws = ColgramTelegramWsBridge.dialSignedDc(
                                            effectiveSignedDc,
                                            sysVpn != null ? sysVpn::protect : null,
                                            sysVpn != null ? sysVpn::protect : null,
                                            true);
                                } else {
                                    ws = (sysVpn != null)
                                            ? ColgramTelegramWsBridge.dialProtected(
                                                    destHost, destPort, sysVpn::protect, sysVpn::protect, mediaDc, true)
                                            : ColgramTelegramWsBridge.dial(destHost, destPort, mediaDc);
                                }
                            }
                        }
                        if (ws != null) ws.forcePatchDc = forcePatch;
                        int hdrDc = ws == null ? 0
                                : resolveHandoffHeaderDc(forcePatch, validRawDc, rawDc, ws.rawDcId, ws.dcId, mediaDc);
                        ColgramTelegramWsBridge.Obfuscated2FrameSplitter splitter =
                                ws == null ? null : ColgramTelegramWsBridge.Obfuscated2FrameSplitter.create(
                                        replayBytes, replayBytes.length, hdrDc, forcePatch);
                        if (ws != null && splitter != null && !clientSideClosed.get()) {
                            if (startEpoch == currentNetworkEpoch()) {
                                int wsBucket = dcBucketForSignedDc(splitter.rawDcId() != 0 ? splitter.rawDcId() : ws.dcId);
                                if (wsBucket == 0) wsBucket = dcBucketFor(destHost);
                                dcWsPreferred.set(wsBucket, 1);
                                dcBackoffUntil.set(wsBucket, 0L);
                            }
                            wsSplitterRef.set(splitter);
                            ActiveSession t = trackedRef.get();
                            if (t != null) {
                                t.updateMainDcFromObfuscated2RawDc(splitter.rawDcId());
                                t.onClientTx(safeElapsedRealtime(), replayBytes.length);
                                t.writingUpstream = true;
                            }
                            try {
                                splitter.feedInitAndTailToSession(replayBytes, replayBytes.length, ws);
                            } finally {
                                if (t != null) t.writingUpstream = false;
                            }
                            if (t != null) t.onClientTx(safeElapsedRealtime(), 0);
                            if (call == null && isCurrentListener(generation)) toTargetBytes.addAndGet(replayBytes.length);
                            synchronized (handoffLock) {
                                wsPublished = !clientSideClosed.get();
                                if (wsPublished) wsSessionRef.set(ws);
                            }
                            wsDialDone.countDown();
                            if (wsPublished) {
                                final boolean wsMainDc = telegram
                                        && classifyMainDcFromObfuscated2(splitter.rawDcId(), !mediaDc);
                                ActiveSession wsTracked = registerActiveSession(client, ws, telegram, wsMainDc, isSysWide);
                                wsTracked.onClientTx(safeElapsedRealtime(), 0);
                                unregisterActiveSession(trackedRef.getAndSet(wsTracked));
                                OutputStream cout = client.getOutputStream();
                                final ColgramTelegramWsBridge.WsSession activeSession = ws;
                                ColgramTelegramWsBridge.pumpUpstreamFrames(ws, cout, count -> {
                                    long wsRxNow = safeElapsedRealtime();
                                    wsTracked.onUpstreamRx(wsRxNow);
                                    boolean first = fromTarget.getAndAdd(count) == 0L;
                                    if (first && telegram) {
                                        onDirectLayer1Success();
                                        ColgramTelegramWsBridge.onDirectMtprotoRxConfirmed(activeSession);
                                        persistWssTransportPreferred(cellularNetwork, true);
                                        if (call == null) publishUpstream(generation, UPSTREAM_REPLY);
                                        Log.i(TAG, "WS_HANDOFF_OK dc=" + activeSession.dcId
                                                + " edge=" + activeSession.edgeIp
                                                + " sni=" + activeSession.sniHost + " bytes=" + count);
                                    }
                                    if (call == null && isCurrentListener(generation)) {
                                        addFromTargetBytes(count);
                                        if (wsMainDc) recordMainDcRx(count, wsRxNow);
                                    }
                                }, () -> wsTracked.onUpstreamControlRx(safeElapsedRealtime()));
                                onMainDcUpstreamClosedUnexpectedly(wsTracked, clientSideClosed.get());
                            }
                        }
                    } catch (Throwable ignored) {
                        if (wsPublished) {
                            onMainDcUpstreamClosedUnexpectedly(trackedRef.get(), clientSideClosed.get());
                        }
                    }
                }
                // Fail over silent non-TG system-wide sockets into local encrypted MasqueH2Engine
                // (never third-party public L3 relays!).
                if (!rawReplayWon && !wsPublished && allowMasqueFailover && replayBytes != null
                        && !clientSideClosed.get()) {
                    if (tryFailoverSystemWideToMasque(client, call, destHost, destPort, replayBytes, 2_500)) {
                        discardSpeculativeWsFuture(specWsFuture);
                        recycleRelayBuffer(buffer);
                        unregisterActiveSession(trackedRef.getAndSet(null));
                        wsDialDone.countDown();
                        if (call != null) call.untrackUpstream(dest);
                        return;
                    }
                }
                // Layer 1 direct + WSS both failed -> automatic in-session Layer-2 L3-relay cascade (never non-Telegram system-wide)!
                if (!rawReplayWon && !wsPublished && allowL3Handoff && replayBytes != null && !clientSideClosed.get()) {
                    try {
                        android.net.VpnService protVpn = (call != null) ? call.vpn : activeSystemDpiVpn;
                        ColgramDohResolver.SocketProtector l3Prot = protVpn != null ? protVpn::protect : null;
                        l3RelaySock = connectViaL3RelayCascade(destHost, destPort, l3RelayTimeoutMs(), l3Prot, proxyHop);
                        if (l3RelaySock != null && (call == null || call.track(l3RelaySock)) && !clientSideClosed.get()) {
                            String l3Label = l3RelayLabelsBySocket.remove(l3RelaySock);
                            l3DeferredSuccessRelayBySocket.remove(l3RelaySock);
                            boolean l3FromPreconnectPool = Boolean.TRUE.equals(
                                    l3PreconnectedPoolSockets.remove(l3RelaySock));
                            boolean l3IsLoopback = l3Label != null
                                    && (l3Label.startsWith("127.0.0.1:")
                                            || l3Label.startsWith("[::1]:")
                                            || l3Label.startsWith("localhost:"));
                            tuneSocketBuffers(l3RelaySock);
                            OutputStream l3Out = l3RelaySock.getOutputStream();
                            writeFirstPayloadForL3Relay(l3Out, replayBytes, replayBytes.length, l3IsLoopback, telegram);
                            if (call == null && isCurrentListener(generation)) toTargetBytes.addAndGet(replayBytes.length);
                            boolean l3Published;
                            synchronized (handoffLock) {
                                l3Published = !clientSideClosed.get();
                                if (l3Published) l3RelaySocketRef.set(l3RelaySock);
                            }
                            wsDialDone.countDown();
                            if (l3Published) {
                                ActiveSession l3Tracked = registerActiveSession(client, l3RelaySock, telegram, mainDc, isSysWide);
                                l3Tracked.viaL3Relay = true;
                                l3Tracked.onClientTx(safeElapsedRealtime(), 0);
                                unregisterActiveSession(trackedRef.getAndSet(l3Tracked));
                                InputStream l3In = l3RelaySock.getInputStream();
                                OutputStream cout = client.getOutputStream();
                                if (buffer == null) buffer = borrowRelayBuffer();
                                int n;
                                while ((n = l3In.read(buffer)) != -1) {
                                    long l3Now = safeElapsedRealtime();
                                    l3Tracked.onUpstreamRx(l3Now);
                                    boolean first = fromTarget.getAndAdd(n) == 0L;
                                    l3Carried = true;
                                    lastL3RelaySuccessAt = l3Now;
                                    if (first && call == null) {
                                        publishUpstream(generation, UPSTREAM_REPLY);
                                    }
                                    if (call == null && isCurrentListener(generation)) {
                                        addFromTargetBytes(n);
                                        if (mainDc) recordMainDcRx(n, l3Now);
                                    }
                                    cout.write(buffer, 0, n);
                                    flushIfDrained(l3In, cout);
                                }
                                if (l3Carried) {
                                    onMainDcUpstreamClosedUnexpectedly(l3Tracked, clientSideClosed.get());
                                }
                                if (!l3Carried && !l3FromPreconnectPool) {
                                    boolean mainDcRecycleTarget = mainDc && isMainDcRecycleTarget(destHost, isMedia);
                                    penalizeL3Relay(l3Label, mainDcRecycleTarget);
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                        if (l3Carried) {
                            onMainDcUpstreamClosedUnexpectedly(trackedRef.get(), clientSideClosed.get());
                        }
                    }
                }
            }
            discardSpeculativeWsFuture(specWsFuture);
            recycleRelayBuffer(buffer);
            unregisterActiveSession(trackedRef.getAndSet(null));
            wsDialDone.countDown();
            closeQuietly(ws);
            closeQuietly(rawWinnerSock);
            closeQuietly(l3RelaySock);
            closeQuietly(client);
            if (call != null) {
                call.done(client, dest);
                if (rawWinnerSock != null) call.untrackUpstream(rawWinnerSock);
                if (l3RelaySock != null) call.untrackUpstream(l3RelaySock);
            }
            if (call == null && isCurrentListener(generation)) completedRelays.incrementAndGet();
            boolean rawCarried = firstReplySeen.get();
            boolean carried = fromTarget.get() > 0L;
            boolean clientAborted = clientSideClosed.get() || client.isClosed();
            if (!proxyHop && isSessionListenerAlive(call, generation) && startEpoch == currentNetworkEpoch()) {
                int bucket = dcBucketFor(destHost);
                if (!overlayActive && !l3Carried && (rawCarried || !clientAborted) && call == null) {
                    if (rawReplayWon && winningRawStrategy >= 0) {
                        reportHostStrategyResult(hostKey, chosenStrategyVal, false, false, startEpoch);
                        reportStrategyResult(chosenStrategyVal, false, bucket, startEpoch);
                        reportHostStrategyResult(hostKey, winningRawStrategy, true, false, startEpoch);
                    } else {
                        reportHostStrategyResult(hostKey, chosenStrategyVal, rawCarried, false, startEpoch);
                        reportStrategyResult(chosenStrategyVal, rawCarried, bucket, startEpoch);
                    }
                }
                if (carried && !rawCarried && !l3Carried) {
                    // WSS handoff succeeded even though raw MTProto stayed silent
                    strategyFound = true;
                    dcBackoffUntil.set(bucket, 0L);
                } else if (!carried && telegram && !clientAborted && call == null) {
                    triggerL3WhitelistProbeAsync();
                }
            }
        }
    }

    static final int MAX_RAW_MTPROTO_REPLAY_LANES = 2;
    static final int MAX_RAW_MTPROTO_REPLAY_TARGETS = 3;

    static int resolveHandoffHeaderDc(boolean forcePatch, boolean validRawDc, int rawDc,
                                      int wsRawDcId, int wsDcId, boolean mediaDc) {
        int wsFallback = wsRawDcId != 0 ? wsRawDcId : (mediaDc ? -wsDcId : wsDcId);
        if (forcePatch) {
            return wsFallback;
        }
        return validRawDc ? rawDc : wsFallback;
    }

    static int[] selectRawMtprotoReplayLanes(int failedStrategy, long startEpoch) {
        final int[] ttlCycle = {
                STRATEGY_NATIVE_DISORDER_TLSREC,
                STRATEGY_NATIVE_FAKE_TTL5_TLSREC,
                STRATEGY_NATIVE_FAKE_TTL3_TLSREC,
                STRATEGY_NATIVE_FAKE_TTL8_TLSREC
        };
        int ttlLane = ttlCycle[(int) (Math.abs(startEpoch) % ttlCycle.length)];
        if (ttlLane == failedStrategy) {
            ttlLane = STRATEGY_NATIVE_FAKE_TTL5_TLSREC;
            if (ttlLane == failedStrategy) ttlLane = STRATEGY_NATIVE_FAKE_TTL8_TLSREC;
        }
        int lane0 = (failedStrategy == STRATEGY_SPLIT_1) ? ttlLane : STRATEGY_SPLIT_1;
        int lane1 = (failedStrategy == STRATEGY_NATIVE_OOB1_ONLY_TLSREC)
                ? ((lane0 == ttlLane) ? STRATEGY_NATIVE_OOB_DISORDER_TLSREC : ttlLane)
                : STRATEGY_NATIVE_OOB1_ONLY_TLSREC;
        return new int[]{lane0, lane1};
    }

    static java.util.List<InetSocketAddress> selectRawMtprotoReplayTargets(
            String destHost, int destPort, String[] rawAliases, boolean allowIpv6) {
        final int[] ports = (destPort == 5222)
                ? new int[]{5222, 443, 80}
                : ((destPort == 80) ? new int[]{80, 443, 5222} : new int[]{443, 5222, 80});
        final java.util.List<String> validAliases = new java.util.ArrayList<>();
        if (rawAliases != null) {
            for (String alias : rawAliases) {
                if (alias == null || alias.isEmpty()) continue;
                if (!ColgramDohResolver.isIpLiteral(alias)) continue;
                if (!allowIpv6 && alias.indexOf(':') >= 0) continue;
                if (!validAliases.contains(alias)) validAliases.add(alias);
            }
        }
        if (validAliases.isEmpty() && ColgramDohResolver.isIpLiteral(destHost)
                && (allowIpv6 || destHost.indexOf(':') < 0)) {
            validAliases.add(destHost);
        }
        final java.util.List<InetSocketAddress> targets = new java.util.ArrayList<>(MAX_RAW_MTPROTO_REPLAY_TARGETS);
        // Interleave ports across aliases, strictly bounded to MAX_RAW_MTPROTO_REPLAY_TARGETS (3)
        // so raw multi-lane replay stays at <= 2 lanes x 3 targets (6 sockets max, never 36).
        for (int pIdx = 0; pIdx < ports.length && targets.size() < MAX_RAW_MTPROTO_REPLAY_TARGETS; pIdx++) {
            int p = ports[pIdx];
            for (int a = 0; a < validAliases.size() && targets.size() < MAX_RAW_MTPROTO_REPLAY_TARGETS; a++) {
                String alias = validAliases.get((a + pIdx) % validAliases.size());
                InetSocketAddress cand = new InetSocketAddress(alias, p);
                if (!targets.contains(cand)) {
                    targets.add(cand);
                }
            }
        }
        if (targets.isEmpty() && ColgramDohResolver.isIpLiteral(destHost)) {
            targets.add(new InetSocketAddress(destHost, destPort));
        }
        return targets;
    }

    /**
     * Bounded 2-lane ByeDPI replay for raw MTProto Obfuscated2: races at most 2 distinct kernel
     * desync modes across at most 3 same-DC alias/port targets (max 6 sockets total).
     */
    private static ReplayOutcome replayRawMtprotoMultiLane(final String destHost, final int destPort,
                                                           final byte[] replayBytes, final int failedStrategy,
                                                           final CallListener call, final long startEpoch) {
        if (replayBytes == null || replayBytes.length < 64) return null;
        final int[] lanes = selectRawMtprotoReplayLanes(failedStrategy, startEpoch);

        final android.net.VpnService sysVpn = (call != null && call.vpn != null) ? call.vpn : activeSystemDpiVpn;
        final ColgramDohResolver.SocketProtector sockProt = sysVpn != null ? sysVpn::protect : null;
        final ColgramNativeDesync.FdProtector fdProt = sysVpn != null ? sysVpn::protect : null;
        final boolean isProtected = (sockProt != null || fdProt != null);
        final boolean allowIpv6 = ColgramDohResolver.hasRoutableIpv6ForCurrentSocket(isProtected)
                || ColgramConfig.isIpv6BypassEnabled();
        String[] rawAliases = ColgramTelegramDcAddresses.candidatesFor(destHost);
        final java.util.List<InetSocketAddress> targets =
                selectRawMtprotoReplayTargets(destHost, destPort, rawAliases, allowIpv6);
        if (targets.isEmpty()) return null;

        final int dialBudget = Math.min(telegramDialBudgetMs(), 3_000);
        final int laneReadMs = isHighRttSlowLink()
                ? Math.max(firstReplyTimeoutMs(), 3_000)
                : Math.min(firstReplyTimeoutMs(), 1_400);
        final java.util.concurrent.atomic.AtomicReference<ReplayOutcome> winner =
                new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicInteger remaining = new java.util.concurrent.atomic.AtomicInteger(lanes.length);

        for (int i = 0; i < lanes.length; i++) {
            final int strat = lanes[i];
            final int laneIdx = i;
            if (!executeDialRace(() -> {
                Socket sock = null;
                boolean won = false;
                try {
                    if (done.get() || startEpoch != currentNetworkEpoch()) return;
                    InetSocketAddress primary = targets.get(laneIdx % targets.size());
                    java.util.List<InetSocketAddress> alts = new java.util.ArrayList<>(targets.size());
                    for (int k = 1; k < targets.size(); k++) {
                        alts.add(targets.get((laneIdx + k) % targets.size()));
                    }
                    sock = ColgramSocketConnectRace.connectPreferredNative(
                            primary, alts.toArray(new InetSocketAddress[0]),
                            dialBudget, 0, 0, sockProt, fdProt, shouldUseSoftProtectFallback(call));
                    if (sock == null || done.get() || startEpoch != currentNetworkEpoch()) return;
                    if (sock instanceof ColgramNativeDesync.NativeSocket) {
                        applyAdaptiveCellularKeepalive((ColgramNativeDesync.NativeSocket) sock, sysVpn != null);
                    }
                    tuneSocketBuffers(sock);
                    sendDesynced(sock, sock.getOutputStream(), replayBytes, replayBytes.length, strat);
                    if (done.get()) return;
                    byte[] respBuf = borrowFirstReplyBuffer();
                    try {
                        int n = (sock instanceof ColgramNativeDesync.NativeSocket)
                                ? ((ColgramNativeDesync.NativeSocket) sock).readWithTimeout(respBuf, 0, respBuf.length, laneReadMs)
                                : ColgramFirstResponseReader.readFirst(sock, respBuf, laneReadMs);
                        if (n > 0 && !done.get()) {
                            ReplayOutcome out = new ReplayOutcome(sock, strat, laneIdx + 1,
                                    java.util.Arrays.copyOf(respBuf, n), n);
                            if (winner.compareAndSet(null, out)) {
                                won = true;
                                done.set(true);
                                latch.countDown();
                            }
                        }
                    } finally {
                        recycleFirstReplyBuffer(respBuf);
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (!won && sock != null) {
                        closeQuietly(sock);
                    }
                    if (remaining.decrementAndGet() == 0) {
                        done.set(true);
                        latch.countDown();
                    }
                }
            })) {
                if (remaining.decrementAndGet() == 0) {
                    done.set(true);
                    latch.countDown();
                }
            }
        }
        try {
            latch.await(Math.min((long) dialBudget + laneReadMs + 250L, 3200L), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        done.set(true);
        return winner.get();
    }

    private static void recordSilentEndpoint(Socket dest, boolean telegram, boolean overlayActive,
                                             boolean wsCapable, long expectedEpoch) {
        if (expectedEpoch >= 0L && expectedEpoch != networkEpoch.get()) return;
        if (dest == null || dest.getInetAddress() == null) return;
        String host = dest.getInetAddress().getHostAddress();
        int port = dest.getPort();
        ColgramDcRemap.reportSilentAddress(host, port);
        if (telegram && !overlayActive) {
            dcRawFailed.incrementAndGet(dcBucketFor(host));
            String key = host.toLowerCase(java.util.Locale.US) + ":" + port;
            if (silentEndpointCounts.size() >= MAX_TRACKED_MAP_ENTRIES) {
                silentEndpointCounts.clear();
            }
            if (silentEndpoints.size() >= MAX_TRACKED_MAP_ENTRIES) {
                silentEndpoints.clear();
            }
            int count = silentEndpointCounts.merge(key, 1, Integer::sum);
            if (count >= 2 || (wsCapable && ColgramTelegramWsBridge.hasWorkedOnCurrentNetwork())) {
                silentEndpoints.put(key, safeElapsedRealtime() + SILENT_ENDPOINT_TTL_MS);
            }
        }
    }

    private static final java.util.concurrent.Semaphore ASSOCIATE_DATAGRAM_SLOTS =
            new java.util.concurrent.Semaphore(16);

    private static void pumpAssociated(final java.net.DatagramSocket udp, final Socket client, long generation) {
        final java.util.Map<InetSocketAddress, java.net.DatagramSocket> upstreams =
                new java.util.concurrent.ConcurrentHashMap<>();
        final java.util.concurrent.atomic.AtomicReference<InetSocketAddress> clientUdpRef =
                new java.util.concurrent.atomic.AtomicReference<>();
        final byte[] packetBuf = borrowUdpBuffer();
        Thread controlWatcher = new Thread(() -> {
            byte[] discard = new byte[128];
            try {
                InputStream in = client.getInputStream();
                while (in.read(discard) >= 0) {
                    if (!isCurrentListener(generation)) break;
                }
            } catch (Throwable ignored) {
            } finally {
                closeQuietly(udp);
                closeQuietly(client);
            }
        }, "colgram-socks-udp-ctrl");
        controlWatcher.setDaemon(true);
        try {
            udp.setSoTimeout(180_000);
            controlWatcher.start();
            java.net.DatagramPacket packet = new java.net.DatagramPacket(packetBuf, packetBuf.length);
            while (isCurrentListener(generation) && !udp.isClosed() && !client.isClosed()) {
                packet.setLength(packetBuf.length);
                udp.receive(packet);
                int pktLen = packet.getLength();
                if (pktLen < 10) continue;
                byte[] data = packet.getData();
                if ((data[2] & 0xff) != 0) continue; // RFC 1928: drop fragmented UDP datagrams
                int atyp = data[3] & 0xff;
                int hostAt;
                int hostLen;
                if (atyp == 1) {
                    hostAt = 4;
                    hostLen = 4;
                } else if (atyp == 4) {
                    hostAt = 4;
                    hostLen = 16;
                } else if (atyp == 3) {
                    hostAt = 5;
                    hostLen = data[4] & 0xff;
                } else {
                    continue;
                }
                int portAt = hostAt + hostLen;
                if (portAt + 2 > pktLen) continue;
                byte[] raw = new byte[hostLen];
                System.arraycopy(data, hostAt, raw, 0, hostLen);
                InetAddress targetAddr = null;
                if (atyp == 3) {
                    String host = new String(raw, StandardCharsets.UTF_8);
                    android.net.VpnService protVpn = activeSystemDpiVpn;
                    targetAddr = protVpn != null
                            ? ColgramDohResolver.resolveProtected(host, protVpn::protect)
                            : ColgramDohResolver.resolveOrNull(host);
                    if (targetAddr == null
                            && !(ColgramConfig.isDohEnabled()
                                    && (ColgramConfig.isStrictProxySecurityEnabled()
                                            || ColgramConfig.isMaxAnonymityEnabled()))) {
                        try { targetAddr = InetAddress.getByName(host); } catch (Throwable ignored) {}
                    }
                } else {
                    targetAddr = InetAddress.getByAddress(raw);
                }
                if (targetAddr == null || targetAddr.isAnyLocalAddress()
                        || targetAddr.isLoopbackAddress() || targetAddr.isMulticastAddress()) {
                    continue;
                }
                int port = ((data[portAt] & 0xFF) << 8) | (data[portAt + 1] & 0xFF);
                if (port <= 0) continue;
                int payloadAt = portAt + 2;
                int payloadLen = pktLen - payloadAt;
                if (payloadLen <= 0) continue;

                InetAddress clientAddr = packet.getAddress();
                int clientUdpPort = packet.getPort();
                if (clientAddr == null || clientUdpPort <= 0) continue;
                clientUdpRef.set(new InetSocketAddress(clientAddr, clientUdpPort));

                // NetPulse zero-lag QUIC/HTTP3 rejection (<0.2ms): immediately reply with RFC 9000
                // Version Negotiation (0x00000000) so browsers/apps fall back to TCP TLS 1.3 instantly,
                // while NEVER rejecting Telegram DC / VoIP or STUN UDP packets.
                if (port == 443
                        && !ColgramQuicRejector.isTelegramDcAddress(targetAddr.getAddress())
                        && !ColgramQuicRejector.isStunPacket(data, payloadAt, payloadLen)
                        && ColgramQuicRejector.isQuicLongHeader(data, payloadAt, payloadLen)) {
                    byte[] vn = ColgramQuicRejector.buildQuicVersionNegotiationPayload(data, payloadAt, payloadLen);
                    if (vn != null) {
                        byte[] srcIp = targetAddr.getAddress();
                        int hdrLen = 6 + srcIp.length;
                        byte[] replyFrame = new byte[hdrLen + vn.length];
                        replyFrame[3] = (byte) (srcIp.length == 4 ? 1 : 4);
                        System.arraycopy(srcIp, 0, replyFrame, 4, srcIp.length);
                        replyFrame[hdrLen - 2] = (byte) ((port >>> 8) & 0xff);
                        replyFrame[hdrLen - 1] = (byte) (port & 0xff);
                        System.arraycopy(vn, 0, replyFrame, hdrLen, vn.length);
                        try {
                            udp.send(new java.net.DatagramPacket(replyFrame, replyFrame.length, clientAddr, clientUdpPort));
                        } catch (Throwable ignored) {}
                        continue;
                    }
                }

                InetSocketAddress target = new InetSocketAddress(targetAddr, port);
                java.net.DatagramSocket upstream = upstreams.get(target);
                if (upstream == null) {
                    if (upstreams.size() >= 64) continue;
                    java.net.DatagramSocket created = new java.net.DatagramSocket(null);
                    try {
                        android.net.VpnService sysVpn = activeSystemDpiVpn;
                        if (sysVpn != null && !sysVpn.protect(created)) {
                            closeQuietly(created);
                            continue;
                        }
                        created.connect(target);
                        created.setSoTimeout(120_000);
                    } catch (Throwable failed) {
                        closeQuietly(created);
                        continue;
                    }
                    java.net.DatagramSocket existing = upstreams.putIfAbsent(target, created);
                    if (existing != null) {
                        closeQuietly(created);
                        upstream = existing;
                    } else {
                        upstream = created;
                        final java.net.DatagramSocket peerSock = created;
                        final InetSocketAddress peerAddr = target;
                        if (!executeWorker(() -> {
                            byte[] chunk = borrowUdpBuffer();
                            byte[] hdr = borrowUdpBuffer();
                            try {
                                byte[] srcIp = peerAddr.getAddress().getAddress();
                                int hdrLen = 6 + srcIp.length;
                                hdr[0] = 0;
                                hdr[1] = 0;
                                hdr[2] = 0;
                                hdr[3] = (byte) (srcIp.length == 4 ? 1 : 4);
                                System.arraycopy(srcIp, 0, hdr, 4, srcIp.length);
                                hdr[hdrLen - 2] = (byte) ((peerAddr.getPort() >>> 8) & 0xff);
                                hdr[hdrLen - 1] = (byte) (peerAddr.getPort() & 0xff);
                                java.net.DatagramPacket rxPkt = new java.net.DatagramPacket(chunk, chunk.length);
                                java.net.DatagramPacket txPkt = new java.net.DatagramPacket(hdr, hdrLen);
                                while (isCurrentListener(generation) && !udp.isClosed() && !peerSock.isClosed()) {
                                    rxPkt.setLength(chunk.length);
                                    peerSock.receive(rxPkt);
                                    int n = rxPkt.getLength();
                                    if (n <= 0 || hdrLen + n > hdr.length) continue;
                                    InetSocketAddress replyTo = clientUdpRef.get();
                                    if (replyTo == null) continue;
                                    System.arraycopy(chunk, 0, hdr, hdrLen, n);
                                    txPkt.setData(hdr, 0, hdrLen + n);
                                    txPkt.setAddress(replyTo.getAddress());
                                    txPkt.setPort(replyTo.getPort());
                                    udp.send(txPkt);
                                }
                            } catch (Throwable ignored) {
                            } finally {
                                recycleUdpBuffer(chunk);
                                recycleUdpBuffer(hdr);
                                closeQuietly(peerSock);
                                upstreams.remove(peerAddr, peerSock);
                            }
                        })) {
                            upstreams.remove(target, created);
                            closeQuietly(created);
                            continue;
                        }
                    }
                }
                if (upstream != null && !upstream.isClosed()) {
                    upstream.send(new java.net.DatagramPacket(data, payloadAt, payloadLen));
                }
            }
        } catch (Throwable ignored) {
        } finally {
            for (java.net.DatagramSocket s : upstreams.values()) {
                closeQuietly(s);
            }
            upstreams.clear();
            recycleUdpBuffer(packetBuf);
            closeQuietly(udp);
            closeQuietly(client);
        }
    }

    static final int TCP_IO_BUFFER_BYTES = 262_144;
    static final int HIGH_SPEED_TCP_IO_BUFFER_BYTES = 524_288;

    private static void tuneSocketBuffers(Socket s) {
        if (s == null) return;
        try { s.setTcpNoDelay(true); } catch (Throwable ignored) {}
        try { s.setKeepAlive(true); } catch (Throwable ignored) {}
        try { s.setReceiveBufferSize(HIGH_SPEED_TCP_IO_BUFFER_BYTES); } catch (Throwable ignored) {}
        try { s.setSendBufferSize(HIGH_SPEED_TCP_IO_BUFFER_BYTES); } catch (Throwable ignored) {}
    }

    /**
     * Immediately sends TCP RST (SO_LINGER=0) to the local client (tgnet / app) when an upstream
     * WSS or TCP socket dies unexpectedly so tgnet wakes up in <1ms and re-sends requests over
     * a hot pooled WSS socket instead of silently hanging until timeout.
     */
    static void abortClientSocketFast(Socket client) {
        if (client == null) return;
        try {
            if (!client.isClosed()) {
                client.setSoLinger(true, 0);
            }
        } catch (Throwable ignored) {}
        closeQuietly(client);
    }

    private static boolean isLoopbackHost(String host) {
        if (host == null || host.isEmpty()) return false;
        return "127.0.0.1".equals(host) || "::1".equals(host) || "localhost".equalsIgnoreCase(host);
    }

    private static void flushIfDrained(InputStream in, OutputStream out) throws java.io.IOException {
        if (!(out instanceof java.io.BufferedOutputStream)) {
            return;
        }
        out.flush();
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try { c.close(); } catch (Exception ignored) {}
        }
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    /** The listener half, used when a bind fails and the half-built socket has to go back. */
    private static void closeQuietly(ServerSocket s) {
        if (s != null) {
            try { s.close(); } catch (Exception ignored) {}
        }
    }
}
