package org.colgram.core;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Direct MTProto-over-WebSocket TLS bridge (`wss://.../apiws`) inside Colgram's local gateway.
 *
 * When a carrier drops raw TCP SYN or MTProto traffic to Telegram's DC endpoints, Telegram's own
 * official WebSocket gateways (`/apiws`) accept standard obfuscated2 streams inside TLS WebSocket
 * binary frames once the 64-byte obfuscated2 header carries the target DC id in bytes `[60..61]`.
 * Connecting directly to Telegram's official edge verifies Telegram's TLS certificate and uses zero
 * third-party proxies.
 */
public final class ColgramTelegramWsBridge {

    private static final String TAG = "ColgramWsBridge";
    private static final String DEFAULT_EDGE_IP = "149.154.167.220";
    private static final String[] SHARED_EDGE_HOSTS_DC2 = {
            "kws2.web.telegram.org",
            "kws2-1.web.telegram.org",
            "zws2.web.telegram.org",
            "venus.web.telegram.org"
    };
    private static final String[] SHARED_EDGE_HOSTS_DC4 = {
            "kws4.web.telegram.org",
            "vesta.web.telegram.org",
            "kws4-1.web.telegram.org",
            "zws4.web.telegram.org"
    };
    private static final String[] ALL_EDGE_HOSTS = {
            "kws2.web.telegram.org",
            "kws2-1.web.telegram.org",
            "zws2.web.telegram.org",
            "venus.web.telegram.org",
            "vesta.web.telegram.org",
            "kws4.web.telegram.org",
            "kws4-1.web.telegram.org",
            "zws4.web.telegram.org",
            "kws1.web.telegram.org",
            "kws1-1.web.telegram.org",
            "zws1.web.telegram.org",
            "pluto.web.telegram.org",
            "kws3.web.telegram.org",
            "kws3-1.web.telegram.org",
            "zws3.web.telegram.org",
            "aurora.web.telegram.org",
            "kws5.web.telegram.org",
            "kws5-1.web.telegram.org",
            "zws5.web.telegram.org",
            "flora.web.telegram.org"
    };
    private static final String[] CELLULAR_PRIMARY_EDGE_HOSTS = {
            "kws2.web.telegram.org",
            "kws4.web.telegram.org",
            "kws1.web.telegram.org",
            "kws3.web.telegram.org",
            "kws5.web.telegram.org"
    };

    static String[] edgeHostsForDnsRefresh(boolean cellular) {
        return cellular ? CELLULAR_PRIMARY_EDGE_HOSTS.clone() : ALL_EDGE_HOSTS.clone();
    }

    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final String[] WHITELIST_SPOOF_SNIS = ColgramPolymorphicStealth.WHITELIST_BENIGN_SNIS;
    private static final String[] VERIFIED_WSS_IPS_DC1_DC3 = {
            "149.154.174.100",
            "149.154.174.200",
            "149.154.175.209",
            "2001:b28:f23d:8005:7:0:109:337",
            "2001:b28:f23d:8005:7:0:109:338"
    };
    private static final String[] VERIFIED_WSS_IPS_DC2_DC4 = {
            "149.154.167.220",
            "2001:67c:4e8:f004::9"
    };
    private static final String[] VERIFIED_WSS_IPS_DC5 = {
            "149.154.170.100",
            "149.154.170.200",
            "149.154.170.96",
            "2001:b28:f23f:9::852:437",
            "2001:b28:f23f:9::852:438"
    };
    private static final String[] VERIFIED_WSS_IPS_ALL_PRIMARY = {
            "149.154.167.220",
            "149.154.174.100",
            "149.154.170.100",
            "2001:67c:4e8:f004::9",
            "2001:b28:f23d:8005:7:0:109:337",
            "2001:b28:f23f:9::852:437"
    };

    /** True when {@code ip} is a verified IPv4 Main-DC WSS fallback edge (shared .220 / .100 / .200 / .209 / .96). */
    public static boolean isVerifiedMainDcWssFallbackEdgeIp(String ip) {
        if (ip == null || ip.isEmpty() || ip.indexOf(':') >= 0) return false;
        String trimmed = ip.trim();
        for (String edge : VERIFIED_WSS_IPS_DC2_DC4) {
            if (edge.indexOf(':') < 0 && edge.equals(trimmed)) return true;
        }
        for (String edge : VERIFIED_WSS_IPS_DC1_DC3) {
            if (edge.indexOf(':') < 0 && edge.equals(trimmed)) return true;
        }
        for (String edge : VERIFIED_WSS_IPS_DC5) {
            if (edge.indexOf(':') < 0 && edge.equals(trimmed)) return true;
        }
        return false;
    }
    private static final int CONNECT_ATTEMPT_TIMEOUT_MS = 2_200;
    private static final int CONNECT_RACE_BUDGET_MS = 2_600;
    private static final int HANDSHAKE_READ_TIMEOUT_MS = 3_500;
    private static final long MAX_DIAL_WALL_MS = 6_500L;
    private static final int CELLULAR_CONNECT_ATTEMPT_TIMEOUT_MS = 3_400;
    private static final int CELLULAR_CONNECT_RACE_BUDGET_MS = 3_800;
    private static final int CELLULAR_HANDSHAKE_READ_TIMEOUT_MS = 5_500;
    private static final long CELLULAR_MAX_DIAL_WALL_MS = 9_000L;
    private static final java.util.concurrent.ThreadPoolExecutor PONG_EXECUTOR =
            new java.util.concurrent.ThreadPoolExecutor(
                    2, 4, 30L, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(16),
                    r -> {
                        Thread t = new Thread(r, "colgram-ws-pong");
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy());
    static {
        PONG_EXECUTOR.allowCoreThreadTimeOut(true);
    }
    private static volatile boolean cellularNetwork = false;

    public static void setCellularNetwork(boolean cellular) {
        if (cellularNetwork != cellular) {
            cellularNetwork = cellular;
            preferredFragMode = cellular ? cellularPreferredFragMode : wifiPreferredFragMode;
            spoofSniCursor.set(cellular ? cellularSniCursor : wifiSniCursor);
            lastCellularPrewarmRefreshAtMs = 0L;
            PREWARMED_POOL.clearAll();
            HOT_MAIN_POOL.clearAll();
            HOT_MEDIA_POOL.clearAll();
            L3_HOT_POOL.clearAll();
        }
    }

    public static boolean isCellularNetwork() {
        return cellularNetwork;
    }

    private static int connectAttemptTimeoutMs() {
        return cellularNetwork ? CELLULAR_CONNECT_ATTEMPT_TIMEOUT_MS : CONNECT_ATTEMPT_TIMEOUT_MS;
    }

    private static int connectRaceBudgetMs() {
        return cellularNetwork ? CELLULAR_CONNECT_RACE_BUDGET_MS : CONNECT_RACE_BUDGET_MS;
    }

    private static int handshakeReadTimeoutMs() {
        return cellularNetwork ? CELLULAR_HANDSHAKE_READ_TIMEOUT_MS : HANDSHAKE_READ_TIMEOUT_MS;
    }

    public static long maxDialWallMs() {
        return cellularNetwork ? CELLULAR_MAX_DIAL_WALL_MS : MAX_DIAL_WALL_MS;
    }

    /** Returns live-verified official Telegram WSS edge IPs (IPv4 + IPv6) for DC 1..5. */
    public static String[] getVerifiedWssEdgeIpsForDc(int dc) {
        switch (dc) {
            case 1:
            case 3:
                return VERIFIED_WSS_IPS_DC1_DC3.clone();
            case 2:
            case 4:
                return VERIFIED_WSS_IPS_DC2_DC4.clone();
            case 5:
                return VERIFIED_WSS_IPS_DC5.clone();
            default:
                return VERIFIED_WSS_IPS_ALL_PRIMARY.clone();
        }
    }
    private static final long DNS_CACHE_TTL_MS = 300_000L;
    private static final long DNS_RETRY_BACKOFF_MS = 15_000L;
    private static final long CELLULAR_DNS_RETRY_MIN_BACKOFF_MS = 60_000L;
    private static final long CELLULAR_FG_DNS_RETRY_MIN_BACKOFF_MS = 15_000L;
    private static final long CELLULAR_DNS_RETRY_MAX_BACKOFF_MS = 300_000L;
    private static final long FAILURE_COOLDOWN_MS = 1800L;
    private static final long BURST_FAILURE_WINDOW_MS = 800L;
    static final long DEPRIORITIZE_TTL_MS = 10_000L;
    static final long DEFAULT_EDGE_DEPRIORITIZE_TTL_MS = 8_000L;
    static final int NON_DEFAULT_EDGE_DEPRIORITIZE_STRIKES = 2;
    private static final long ENDPOINT_FAIL_WINDOW_MS = 30_000L;
    static final int MAX_PACKET_BYTES = 16 * 1024 * 1024;

    private static ExecutorService createWsDaemonPool(int maxThreads, final String prefix,
                                                      final String errLabel, final int androidPriority) {
        return new java.util.concurrent.ThreadPoolExecutor(
                0, maxThreads, 90L, TimeUnit.SECONDS,
                new java.util.concurrent.SynchronousQueue<>(),
                r -> {
                    Thread t = new Thread(() -> {
                        ColgramDpiBypass.setThreadPriorityQuiet(androidPriority);
                        r.run();
                    }, prefix);
                    t.setDaemon(true);
                    t.setUncaughtExceptionHandler((th, ex) -> Log.w(TAG, errLabel + ex));
                    return t;
                });
    }

    private static ExecutorService createWsBoundedDaemonPool(int maxThreads, int queueCapacity,
                                                             final String prefix, final String errLabel,
                                                             final int androidPriority) {
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(
                maxThreads, maxThreads, 90L, TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>(queueCapacity),
                r -> {
                    Thread t = new Thread(() -> {
                        ColgramDpiBypass.setThreadPriorityQuiet(androidPriority);
                        r.run();
                    }, prefix);
                    t.setDaemon(true);
                    t.setUncaughtExceptionHandler((th, ex) -> Log.w(TAG, errLabel + ex));
                    return t;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static final int MAX_RACE_POOL_THREADS = 24;
    private static final int RACE_POOL_QUEUE_CAPACITY = 64;
    private static final int MAX_TCP_RACE_POOL_THREADS = 36;
    private static final int TCP_RACE_POOL_QUEUE_CAPACITY = 64;
    private static final int MAX_PREWARM_POOL_THREADS = 4;
    private static final int MAX_PREWARM_MEDIA_POOL_THREADS = 6;
    private static final int PREWARM_MEDIA_POOL_QUEUE_CAPACITY = 32;
    private static final int MAX_L3_PREWARM_POOL_THREADS = 6;
    private static final int L3_PREWARM_POOL_QUEUE_CAPACITY = 16;
    static volatile boolean debugLoggingEnabled = false;

    private static void logDebug(String msg) {
        if (debugLoggingEnabled) {
            try {
                Log.d(TAG, msg);
            } catch (Throwable ignored) {}
        }
    }

    private static long poolNowMs() {
        return ColgramDpiBypass.safeElapsedRealtime();
    }
    private static final ExecutorService RACE_POOL = createWsBoundedDaemonPool(
            MAX_RACE_POOL_THREADS, RACE_POOL_QUEUE_CAPACITY,
            "colgram-ws-dial", "ws dial err: ", android.os.Process.THREAD_PRIORITY_LESS_FAVORABLE);
    private static final ExecutorService TCP_RACE_POOL = createWsBoundedDaemonPool(
            MAX_TCP_RACE_POOL_THREADS, TCP_RACE_POOL_QUEUE_CAPACITY,
            "colgram-ws-tcp", "ws tcp err: ", android.os.Process.THREAD_PRIORITY_LESS_FAVORABLE);
    private static final ExecutorService DNS_REFRESH_POOL = createDnsRefreshPool();

    static int racePoolMaxThreadsForTest() {
        return MAX_RACE_POOL_THREADS;
    }

    static int tcpRacePoolMaxThreadsForTest() {
        return MAX_TCP_RACE_POOL_THREADS;
    }

    static int prewarmPoolMaxThreadsForTest() {
        return MAX_PREWARM_POOL_THREADS;
    }

    static int prewarmMediaPoolMaxThreadsForTest() {
        return MAX_PREWARM_MEDIA_POOL_THREADS;
    }

    static int l3PrewarmPoolMaxThreadsForTest() {
        return MAX_L3_PREWARM_POOL_THREADS;
    }

    static int racePoolQueueCapacityForTest() {
        return RACE_POOL_QUEUE_CAPACITY;
    }

    static int tcpRacePoolQueueCapacityForTest() {
        return TCP_RACE_POOL_QUEUE_CAPACITY;
    }

    static int prewarmMediaPoolQueueCapacityForTest() {
        return PREWARM_MEDIA_POOL_QUEUE_CAPACITY;
    }

    static int l3PrewarmPoolQueueCapacityForTest() {
        return L3_PREWARM_POOL_QUEUE_CAPACITY;
    }

    static long dnsFailureBackoffMs(boolean cellular, int failStreak) {
        int s = Math.max(1, failStreak);
        if (cellular) {
            long baseBackoff = isForegroundActiveForPrewarm()
                    ? CELLULAR_FG_DNS_RETRY_MIN_BACKOFF_MS
                    : CELLULAR_DNS_RETRY_MIN_BACKOFF_MS;
            return Math.min(CELLULAR_DNS_RETRY_MAX_BACKOFF_MS,
                    baseBackoff << Math.min(3, s - 1));
        }
        return DNS_RETRY_BACKOFF_MS;
    }

    private static ExecutorService createDnsRefreshPool() {
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(
                4, 4, 30L, TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>(64),
                r -> {
                    Thread t = new Thread(() -> {
                        ColgramDpiBypass.setThreadPriorityQuiet(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                        r.run();
                    }, "colgram-ws-dns");
                    t.setDaemon(true);
                    t.setUncaughtExceptionHandler((th, ex) -> Log.w(TAG, "ws dns err: " + ex));
                    return t;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    static final class EdgeEndpoint {
        final String ip;
        final String sniHost;

        EdgeEndpoint(String ip, String sniHost) {
            this.ip = ip;
            this.sniHost = sniHost;
        }

        String key() {
            return ip + "|" + sniHost;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof EdgeEndpoint)) return false;
            EdgeEndpoint other = (EdgeEndpoint) o;
            return ip.equals(other.ip) && sniHost.equals(other.sniHost);
        }

        @Override
        public int hashCode() {
            return 31 * ip.hashCode() + sniHost.hashCode();
        }

        @Override
        public String toString() {
            return sniHost + "@" + ip;
        }
    }

    private static final EdgeEndpoint DEFAULT_ENDPOINT =
            new EdgeEndpoint(DEFAULT_EDGE_IP, "kws2.web.telegram.org");

    private static final int FRAG_NONE = 0;
    private static final int FRAG_TCP_SNI = 1;
    static final int FRAG_TLS_RECORD_SNI = 2;
    private static final int FRAG_NATIVE_DISORDER_TLSREC = 3;
    private static final int FRAG_NATIVE_FAKE_TTL5_TLSREC = 4;
    private static final int FRAG_NATIVE_OOB_DISORDER_TLSREC = 5;
    private static final int FRAG_NATIVE_FAKE_TTL3_TLSREC = 6;
    private static final int FRAG_NATIVE_MSS_CLAMP_TLSREC = 7;
    private static final int FRAG_NATIVE_FAKE_TTL8_TLSREC = 8;
    private static final int FRAG_NATIVE_MSS64_OOB1_TLSREC = 9;
    private static final int FRAG_NATIVE_OOB1_ONLY_TLSREC = 10;
    static final int FRAG_SPOOF_SNI_PLAIN = 11;
    static final int FRAG_SPOOF_SNI_TLSREC = 12;
    static final int FRAG_NO_SNI_TLSREC = 13;
    static final int FRAG_NATIVE_MULTI_SPLIT_TLSREC = 14;
    static final int FRAG_SPOOF_SNI_ALT = 15;
    private static final int FRAG_TCP_2BYTE_SNI = 16;
    private static final int FRAG_NATIVE_COMPACT_4_RECORD = 17;
    private static final int FRAG_NATIVE_HDR2_SNI2_BULK = 18;

    private static boolean isNativeFragMode(int mode) {
        return (mode >= FRAG_NATIVE_DISORDER_TLSREC && mode <= FRAG_NATIVE_OOB1_ONLY_TLSREC)
                || mode == FRAG_NATIVE_MULTI_SPLIT_TLSREC
                || mode == FRAG_NATIVE_COMPACT_4_RECORD
                || mode == FRAG_NATIVE_HDR2_SNI2_BULK;
    }

    private static boolean isSpoofSniFragMode(int mode) {
        return mode == FRAG_SPOOF_SNI_PLAIN
                || mode == FRAG_SPOOF_SNI_TLSREC
                || mode == FRAG_SPOOF_SNI_ALT;
    }

    private static int defaultFragModeForNetwork(boolean cellular) {
        // CG36: Prefer spoofed RU-whitelist SNI TLS 1.3 record split on 149.154.167.220 first
        // (proven instant on RU TSPU without waiting on blocked real SNI); cold race still tries
        // real-SNI TLS record split in parallel.
        return FRAG_SPOOF_SNI_TLSREC;
    }

    private static final int DC_BUCKET_COUNT = 12; // 0=other, 1..5=generic DC1..5, 6..10=media DC1..5
    private static final int DIAL_SLOTS_PER_BUCKET = 12;
    static final int DIAL_SLOTS_PER_MEDIA_BUCKET = 24;
    static final int WS_SOCKET_BUFFER_BYTES = 524_288;
    static final int WS_STREAM_BUFFER_BYTES = 65_536;
    private static final long DIAL_SLOT_ACQUIRE_WAIT_MS = 2200L;
    private static final SecureRandom SHARED_MASK_SEEDER = new SecureRandom();
    static final int PREWARM_MAX_PER_BUCKET = 1;
    static final int PREWARM_MEDIA_MAX_PER_BUCKET = 2;
    static final int PREWARM_WIFI_ACTIVE_CAP = 2;
    static final long PREWARM_TTL_MS = 75_000L;
    static final long PREWARM_REFRESH_MS = 60_000L;
    private static final long CELLULAR_PREWARM_TTL_MS = 90_000L;
    private static final long CELLULAR_PREWARM_REFRESH_MS = 120_000L;
    private static final long CELLULAR_PREWARM_ACTIVITY_WINDOW_MS = 15_000L;
    static final long WIFI_IDLE_PAUSE_WINDOW_MS = 30_000L;
    /** CG64.4: Stop periodic 24s HOT_POOL / L3_HOT_POOL prewarm refreshes when idle (>10s no user RX). */
    static final long HOT_POOL_ACTIVE_RX_WINDOW_MS = 10_000L;
    /** CG36/CG50/CG64: Dedicated hot WSS pools with pre-57s /apiws hygiene (active 35s/24s, idle 54s/45s). */
    static final long HOT_POOL_TTL_MS = 35_000L;
    static final long HOT_POOL_REFRESH_MS = 24_000L;
    static final long HOT_POOL_IDLE_TTL_MS = 54_000L;
    static final long HOT_POOL_IDLE_REFRESH_MS = 45_000L;
    static final long HOT_POOL_CELLULAR_TTL_MS = 35_000L;
    static final long HOT_POOL_CELLULAR_REFRESH_MS = 24_000L;
    static final int CELLULAR_HOT_POOL_MAX_TOTAL = 7;
    static final int HOT_MAIN_WIFI_CAP = 2;
    static final int HOT_MEDIA_WIFI_CAP = 2;
    static final int HOT_MAIN_CELLULAR_CAP = 1;
    static final int HOT_MEDIA_CELLULAR_CAP = 2;
    static final long SECONDARY_PREWARM_STEP_MS = 300L;
    static final long BRIEF_BG_WARM_WINDOW_MS = 180_000L;
    private static volatile int primaryMainDcId = 2;
    private static volatile int lastActiveMediaNormDc = 2;
    private static volatile long lastBackgroundPauseAtMs = 0L;
    private static volatile boolean prewarmVerified = false;
    private static final AtomicBoolean secondaryPrewarmScheduled = new AtomicBoolean(false);
    private static final java.util.concurrent.ScheduledThreadPoolExecutor SECONDARY_PREWARM_SCHEDULER =
            createSecondaryPrewarmScheduler();

    private static java.util.concurrent.ScheduledThreadPoolExecutor createSecondaryPrewarmScheduler() {
        java.util.concurrent.ScheduledThreadPoolExecutor exec =
                new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
                    Thread t = new Thread(r, "colgram-ws-sec-prewarm");
                    t.setDaemon(true);
                    t.setUncaughtExceptionHandler((th, ex) ->
                            Log.w(TAG, "ws secondary prewarm err: " + ex));
                    return t;
                });
        exec.setKeepAliveTime(10L, TimeUnit.SECONDS);
        exec.allowCoreThreadTimeOut(true);
        exec.setRemoveOnCancelPolicy(true);
        return exec;
    }
    static final int[] HOT_MAIN_TARGET_DCS = {2, 4, 1, 3, 5};
    static final int[] HOT_MEDIA_TARGET_DCS = {-2, -4, -5, -1, -3};
    static final int[] HOT_CELLULAR_MEDIA_TARGET_DCS = {-2, -4};
    private static volatile boolean clientPingEnabledForTest = false;
    private static volatile long lastCellularPrewarmRefreshAtMs = 0L;
    private static final long DC135_DEAD_COOLDOWN_MS = 0L;
    private static final long DC135_MAX_BACKOFF_MS = 0L;
    private static final int DC135_WIFI_CONNECT_TIMEOUT_MS = 700;
    private static final int DC135_CELLULAR_CONNECT_TIMEOUT_MS = 1000;
    private static final byte[] EMPTY_BYTES = new byte[0];
    static final int[] PREWARM_TARGET_DCS = {1, 2, 3, 4, 5, -2, -4, -5};
    static final int[] CELLULAR_PREWARM_TARGET_DCS = {1, 2, 3, 4, 5, -2, -4};
    private static final ExecutorService PREWARM_POOL = createWsDaemonPool(
            MAX_PREWARM_POOL_THREADS, "colgram-ws-prewarm", "ws prewarm err: ", android.os.Process.THREAD_PRIORITY_BACKGROUND);
    private static final ExecutorService PREWARM_MAIN_POOL = createWsDaemonPool(
            8, "colgram-ws-hot-main", "ws hot main err: ", android.os.Process.THREAD_PRIORITY_DEFAULT);
    private static final ExecutorService PREWARM_MEDIA_POOL = createWsBoundedDaemonPool(
            MAX_PREWARM_MEDIA_POOL_THREADS, PREWARM_MEDIA_POOL_QUEUE_CAPACITY,
            "colgram-ws-hot-media", "ws hot media err: ", android.os.Process.THREAD_PRIORITY_DEFAULT + 1);

    static int[] activePrewarmTargetDcs(boolean cellular) {
        return cellular ? CELLULAR_PREWARM_TARGET_DCS : PREWARM_TARGET_DCS;
    }

    private static final PrewarmedWsPool PREWARMED_POOL = new PrewarmedWsPool();
    private static final PrewarmedWsPool HOT_MAIN_POOL = new PrewarmedWsPool(true, false);
    private static final PrewarmedWsPool HOT_MEDIA_POOL = new PrewarmedWsPool(true, true);
    /**
     * CG39 RC4: Lightweight L3/MASQUE hot WSS prewarm pool (max 1 kws2, 1 kws4, 1 active media
     * kws2-1/kws4-1; 35s TTL so every pooled socket refreshes well BEFORE Telegram /apiws's 57s
     * idle cutoff!). Completely isolated from direct Layer-1 HOT_MAIN_POOL / HOT_MEDIA_POOL.
     */
    static final long L3_HOT_POOL_TTL_MS = 35_000L;
    static final long L3_HOT_POOL_REFRESH_MS = 24_000L;
    static final int[] L3_HOT_DEFAULT_TARGETS = {2, 4, 1, 3, 5, -2, -4};
    private static final ExecutorService L3_PREWARM_POOL = createWsBoundedDaemonPool(
            MAX_L3_PREWARM_POOL_THREADS, L3_PREWARM_POOL_QUEUE_CAPACITY,
            "colgram-ws-l3-hot", "ws l3 hot err: ", android.os.Process.THREAD_PRIORITY_BACKGROUND);
    private static final L3HotWsPool L3_HOT_POOL = new L3HotWsPool();
    private static volatile int lastActiveL3MediaSignedDc = -2;
    private static volatile java.util.function.BiFunction<Integer, Integer, WsSession> l3HotDialerForTest = null;
    private static volatile boolean prewarmEnabled = true;

    public static boolean isClientPingDisabledOnLiveApiws() {
        return !clientPingEnabledForTest;
    }

    static void setClientPingEnabledForTest(boolean enabled) {
        clientPingEnabledForTest = enabled;
    }

    static boolean isMediaPoolIsolatedFromMain() {
        return HOT_MAIN_POOL != HOT_MEDIA_POOL && PREWARM_MAIN_POOL != PREWARM_MEDIA_POOL;
    }

    static int primaryMainDcId() {
        return primaryMainDcId;
    }

    static void setPrimaryMainDcIdForTest(int dcId) {
        int norm = Obfuscated2FrameSplitter.normalizeDcId(dcId);
        if (norm >= 1 && norm <= 5) {
            primaryMainDcId = norm;
        }
    }

    static int hotMediaCellularCap(android.content.Context ctx) {
        if (ColgramTrafficSaver.isStrictDataSaverActive(ctx)
                || (ctx != null && ColgramPowerGuard.isThermalThrottled(ctx))) {
            return 0;
        }
        return ColgramTrafficSaver.isSmartOrUltraSaverActive(ctx) ? 1 : HOT_MEDIA_CELLULAR_CAP;
    }

    static int hotPoolCapFor(int normDc, boolean media, boolean cellular) {
        android.content.Context ctx = ColgramDpiBypass.resolveAppContext();
        if (ctx != null && ColgramPowerGuard.isThermalThrottled(ctx)) {
            return 0;
        }
        if (ColgramTrafficSaver.isStrictDataSaverActive(ctx)) {
            return (!media && normDc == primaryMainDcId && isForegroundActiveForPrewarm()) ? 1 : 0;
        }
        boolean smartOrUltra = ColgramTrafficSaver.isSmartOrUltraSaverActive(ctx);
        boolean throttled = ctx != null && ColgramPowerGuard.shouldThrottle(ctx);
        boolean wifiIdle = !cellular && !ColgramDpiBypass.hasRecentRxWithin(CELLULAR_PREWARM_ACTIVITY_WINDOW_MS);
        if (media) {
            if (cellular) {
                if (throttled) {
                    return normDc == lastActiveMediaNormDc ? 1 : 0;
                }
                if (smartOrUltra) {
                    return normDc == lastActiveMediaNormDc ? 1 : 0;
                }
                if (normDc == 2 || normDc == 4) {
                    return HOT_MEDIA_CELLULAR_CAP;
                }
                return isSecondaryBucketTouched(normDc, true) ? 1 : 0;
            }
            if (wifiIdle) {
                return normDc == lastActiveMediaNormDc ? 1 : 0;
            }
            if (normDc == 2 || normDc == 4) {
                return throttled ? 1 : HOT_MEDIA_WIFI_CAP;
            }
            return throttled ? 0 : (isSecondaryBucketTouched(normDc, true) ? 1 : 0);
        }
        if (cellular) {
            if (throttled || smartOrUltra) {
                return normDc == primaryMainDcId ? HOT_MAIN_CELLULAR_CAP : 0;
            }
            return (normDc == 2 || normDc == 4 || isSecondaryBucketTouched(normDc, false))
                    ? HOT_MAIN_CELLULAR_CAP : 0;
        }
        if (wifiIdle) {
            return normDc == primaryMainDcId ? 1 : 0;
        }
        if (normDc == 2 || normDc == 4) {
            return throttled ? 1 : (normDc == primaryMainDcId ? HOT_MAIN_WIFI_CAP : 1);
        }
        if (throttled) {
            return normDc == primaryMainDcId ? 1 : 0;
        }
        return isSecondaryBucketTouched(normDc, false) ? 1 : 0;
    }

    private static final java.util.concurrent.atomic.AtomicReferenceArray<EdgeEndpoint> lastWorkingByDc =
            new java.util.concurrent.atomic.AtomicReferenceArray<>(DC_BUCKET_COUNT);
    private static volatile int wifiPreferredFragMode = defaultFragModeForNetwork(false);
    private static volatile int cellularPreferredFragMode = defaultFragModeForNetwork(true);
    private static volatile boolean cellularFragHintRestored = false;
    private static volatile int preferredFragMode = defaultFragModeForNetwork(false);
    private static volatile int wifiSniCursor = 0;
    private static volatile int cellularSniCursor = 0;
    private static volatile boolean workedOnNetwork = false;
    private static volatile long resolvedAt = 0L;
    private static volatile long nextDnsRefreshAllowedAt = 0L;
    private static final AtomicInteger dnsRefreshFailStreak = new AtomicInteger(0);
    private static final AtomicBoolean refreshInFlight = new AtomicBoolean(false);
    private static final AtomicInteger spoofSniCursor = new AtomicInteger(0);
    private static final Map<String, List<String>> perHostIps = new ConcurrentHashMap<>();
    private static final Set<String> singleHostRefreshInFlight =
            Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final Map<String, Long> singleHostRefreshLastAtMs = new ConcurrentHashMap<>();
    private static final Map<String, Long> deprioritizedUntil = new ConcurrentHashMap<>();
    private static final Map<String, Integer> endpointFailStrikes = new ConcurrentHashMap<>();
    private static final Map<String, Long> endpointFailWindowStartMs = new ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicIntegerArray consecutiveFailuresByDc =
            new java.util.concurrent.atomic.AtomicIntegerArray(DC_BUCKET_COUNT);
    private static final java.util.concurrent.atomic.AtomicLongArray cooldownUntilByDc =
            new java.util.concurrent.atomic.AtomicLongArray(DC_BUCKET_COUNT);
    private static final AtomicLongArray dc135DeadUntil = new AtomicLongArray(DC_BUCKET_COUNT);
    private static final java.util.concurrent.atomic.AtomicIntegerArray dc135DeadStreak =
            new java.util.concurrent.atomic.AtomicIntegerArray(DC_BUCKET_COUNT);
    private static final java.util.concurrent.atomic.AtomicIntegerArray touchedSecondaryBuckets =
            new java.util.concurrent.atomic.AtomicIntegerArray(DC_BUCKET_COUNT);
    private static final AtomicInteger consecutiveTransportFailures = new AtomicInteger(0);
    private static final AtomicLongArray lastBurstFailAtByDc = new AtomicLongArray(DC_BUCKET_COUNT);

    static void markSecondaryDcTouched(int normDc, boolean media) {
        if (normDc == 1 || normDc == 3 || normDc == 5) {
            int b = bucketFor(normDc, media);
            if (b > 0) touchedSecondaryBuckets.set(b, 1);
        }
    }

    static boolean isSecondaryBucketTouched(int normDc, boolean media) {
        int b = bucketFor(normDc, media);
        return b > 0 && touchedSecondaryBuckets.get(b) != 0;
    }

    static int prewarmMaxForBucket(int bucket) {
        if (bucket <= 0 || bucket >= DC_BUCKET_COUNT) return 0;
        boolean media = bucket >= 6 && bucket <= 10;
        int normDc = media ? (bucket - 5) : bucket;
        return effectivePrewarmCapFor(normDc, media);
    }

    static int prewarmMaxFor(int normDc, boolean media) {
        if (normDc == 2 || normDc == 4) {
            return media ? PREWARM_MEDIA_MAX_PER_BUCKET : PREWARM_MAX_PER_BUCKET;
        }
        if (normDc == 5 && media) {
            return PREWARM_MEDIA_MAX_PER_BUCKET;
        }
        if (normDc == 1 || normDc == 3 || normDc == 5) {
            if (!media) return 1;
            return isSecondaryBucketTouched(normDc, true) ? 1 : 0;
        }
        return 0;
    }

    private static volatile Boolean foregroundOverrideForTest = null;

    static void setForegroundOverrideForTest(Boolean fg) {
        foregroundOverrideForTest = fg;
    }

    private static boolean isForegroundActiveForPrewarm() {
        Boolean ov = foregroundOverrideForTest;
        if (ov != null) return ov;
        if (ColgramUiBridge.isForegroundOrLaunching()) return true;
        android.content.Context ctx = ColgramDpiBypass.resolveAppContext();
        return ColgramDpiBypass.hasActiveSystemDpiListener()
                && (ctx == null || ColgramPowerGuard.isScreenInteractive(ctx));
    }

    private static boolean isScreenInteractiveSafe(android.content.Context ctx) {
        return ctx == null || ColgramPowerGuard.isScreenInteractive(ctx);
    }

    static int effectivePrewarmCapFor(int normDc, boolean media) {
        android.content.Context ctx = ColgramDpiBypass.resolveAppContext();
        if (ctx != null && ColgramPowerGuard.isThermalThrottled(ctx)) {
            return 0;
        }
        if (ColgramTrafficSaver.isStrictDataSaverActive(ctx)) {
            return (!media && normDc == primaryMainDcId && isForegroundActiveForPrewarm()) ? 1 : 0;
        }
        boolean throttled = ctx != null && ColgramPowerGuard.shouldThrottle(ctx);
        boolean smartOrUltra = ColgramTrafficSaver.isSmartOrUltraSaverActive(ctx);
        if (cellularNetwork) {
            if (!media) {
                if (throttled || smartOrUltra) {
                    return normDc == primaryMainDcId ? PREWARM_MAX_PER_BUCKET : 0;
                }
                return (normDc == 2 || normDc == 4 || isSecondaryBucketTouched(normDc, false))
                        ? PREWARM_MAX_PER_BUCKET : 0;
            }
            if (throttled) {
                return 0;
            }
            if (smartOrUltra) {
                return normDc == lastActiveMediaNormDc ? PREWARM_MAX_PER_BUCKET : 0;
            }
            return (normDc == 2 || normDc == 4 || isSecondaryBucketTouched(normDc, true))
                    ? PREWARM_MAX_PER_BUCKET : 0;
        }
        if (normDc == 2 || normDc == 4) {
            if (throttled) return 1;
            return PREWARM_WIFI_ACTIVE_CAP;
        }
        if (normDc == 5 && media) {
            if (throttled) return 1;
            return PREWARM_WIFI_ACTIVE_CAP;
        }
        if (!media && (normDc == 1 || normDc == 3 || normDc == 5)) {
            return throttled ? 0 : 1;
        }
        return prewarmMaxFor(normDc, media);
    }
    private static final AtomicLongArray lastSuccessAtByDc = new AtomicLongArray(DC_BUCKET_COUNT);
    private static final Semaphore[] dialSlotsByDc = createDcSemaphores();
    private static final AtomicInteger lastHandshakeRttMs = new AtomicInteger(-1);
    private static final java.util.concurrent.atomic.AtomicLong lastHandshakeRttUpdatedAtMs = new java.util.concurrent.atomic.AtomicLong(0L);
    private static final AtomicInteger lastWsPingRttMs = new AtomicInteger(-1);
    private static final java.util.concurrent.atomic.AtomicLong lastWsPingRttUpdatedAtMs = new java.util.concurrent.atomic.AtomicLong(0L);
    private static final long LIVE_RTT_FRESHNESS_MS = 60_000L;
    private static final ConcurrentHashMap<Integer, Long> stickerPrewarmLastAtMs = new ConcurrentHashMap<>();
    private static final long STICKER_PREWARM_DEBOUNCE_MS = 10_000L;
    private static volatile String lastWorkingEdgeLabel = "";

    public static int getLastHandshakeRttMs() {
        return lastHandshakeRttMs.get();
    }

    /**
     * Returns an effective 1-RTT live latency estimate in ms (0 when unknown, stale,
     * or when NetPulse V2 / overlay VPN is active instead of WSS).
     */
    public static long getEffectiveLiveRttMs() {
        boolean bypassed = false;
        try {
            bypassed = ColgramDpiBypass.isNetPulseV2Active() || ColgramDpiBypass.isOverlayVpnActive();
        } catch (Throwable ignored) {}
        return getEffectiveLiveRttAtMs(poolNowMs(), bypassed);
    }

    static long getEffectiveLiveRttAtMs(long now, boolean bypassed) {
        if (bypassed) {
            return 0L;
        }
        int pingRtt = lastWsPingRttMs.get();
        long pingAt = lastWsPingRttUpdatedAtMs.get();
        if (pingRtt > 0 && pingAt > 0L && now >= pingAt && (now - pingAt) <= LIVE_RTT_FRESHNESS_MS) {
            return pingRtt;
        }
        int hsRtt = lastHandshakeRttMs.get();
        long hsAt = lastHandshakeRttUpdatedAtMs.get();
        if (hsRtt > 0 && hsAt > 0L && now >= hsAt && (now - hsAt) <= LIVE_RTT_FRESHNESS_MS) {
            // Full TCP + TLS 1.3 + HTTP 101 upgrade spans ~2.5-3 RTTs + TLS CPU.
            return Math.max(1L, hsRtt / 3L);
        }
        return 0L;
    }

    static void recordHandshakeRttForTest(int rttMs, long updatedAtMs) {
        lastHandshakeRttMs.set(rttMs);
        lastHandshakeRttUpdatedAtMs.set(updatedAtMs);
    }

    static void resetRttTelemetry() {
        lastHandshakeRttMs.set(-1);
        lastHandshakeRttUpdatedAtMs.set(0L);
        lastWsPingRttMs.set(-1);
        lastWsPingRttUpdatedAtMs.set(0L);
    }

    public static void onNetworkChanged() {
        resetRttTelemetry();
        stickerPrewarmLastAtMs.clear();
    }

    /**
     * On-demand burst warm for sticker/emoji pack opens without raising background hot-pool caps.
     */
    public static void prewarmMediaDcForStickerPack(int dcId) {
        int norm = Obfuscated2FrameSplitter.normalizeDcId(dcId);
        if (norm < 1 || norm > 5) return;
        try {
            if (ColgramDpiBypass.isNetPulseV2Active() || ColgramDpiBypass.isOverlayVpnActive()) {
                return;
            }
            if (!ColgramDpiBypass.isBound() || ColgramTrafficSaver.isStrictDataSaverActive()) {
                return;
            }
            if (!isForegroundActiveForPrewarm()
                    || !isScreenInteractiveSafe(ColgramDpiBypass.resolveAppContext())) {
                return;
            }
            long now = poolNowMs();
            Long prev = stickerPrewarmLastAtMs.get(norm);
            if (prev != null && now >= prev && (now - prev) < STICKER_PREWARM_DEBOUNCE_MS) {
                return;
            }
            stickerPrewarmLastAtMs.put(norm, now);
            lastActiveMediaNormDc = norm;
            int deficit = Math.max(0, 2 - HOT_MEDIA_POOL.size(bucketFor(norm, true)));
            if (deficit > 0) {
                replenishHotPoolAsync(norm, true, deficit);
            }
        } catch (Throwable ignored) {}
    }

    public static int getPrewarmedTotalCount() {
        return HOT_MAIN_POOL.totalSize() + HOT_MEDIA_POOL.totalSize()
                + PREWARMED_POOL.totalSize() + L3_HOT_POOL.totalSize();
    }

    public static String getLiveTelemetrySummary() {
        int rtt = lastHandshakeRttMs.get();
        int pooled = getPrewarmedTotalCount();
        String edge = lastWorkingEdgeLabel;
        String net = cellularNetwork ? "Cell" : "WiFi";
        if (edge != null && !edge.isEmpty() && rtt >= 0) {
            return net + " WSS " + edge + " • " + rtt + "ms • pool=" + pooled;
        }
        if (workedOnNetwork) {
            return net + " WSS active • pool=" + pooled;
        }
        return net + " WSS idle • pool=" + pooled;
    }

    private static Semaphore[] createDcSemaphores() {
        Semaphore[] s = new Semaphore[DC_BUCKET_COUNT];
        for (int i = 0; i < s.length; i++) {
            boolean mediaBucket = i >= 6 && i <= 10;
            s[i] = new Semaphore(mediaBucket ? DIAL_SLOTS_PER_MEDIA_BUCKET : DIAL_SLOTS_PER_BUCKET, true);
        }
        return s;
    }

    static int bucketFor(int dcId, boolean media) {
        int norm = Obfuscated2FrameSplitter.normalizeDcId(dcId);
        if (norm < 1 || norm > 5) return 0;
        return media ? (norm + 5) : norm;
    }

    private static int dcBucket(int dcId) {
        return bucketFor(dcId, Obfuscated2FrameSplitter.isMediaDcId(dcId));
    }

    private ColgramTelegramWsBridge() {}

    public static final class WsSession implements Closeable {
        public final int dcId;
        public final int rawDcId;
        public final String edgeIp;
        public final String sniHost;
        public final Socket socket;
        public final Socket rawSocket;
        public final InputStream in;
        public final OutputStream out;
        private final java.util.concurrent.locks.ReentrantLock writeLock = new java.util.concurrent.locks.ReentrantLock();
        private long prngState;
        private byte[] writeScratch = new byte[4096];
        private final AtomicBoolean closed = new AtomicBoolean(false);
        volatile boolean fromPrewarm = false;
        volatile boolean forcePatchDc = false;
        volatile boolean mainDc;
        final long createdAtMs;
        volatile long lastTxAtMs;
        volatile long lastRxAtMs;
        public volatile String requestedDestHost;
        public volatile int requestedDestPort;
        public volatile boolean requestedProxyHop;
        public volatile long requestedStartEpoch;

        WsSession(int dcId, String edgeIp, String sniHost, Socket socket,
                  InputStream in, OutputStream out) {
            this(dcId, dcId, edgeIp, sniHost, socket, null, in, out);
        }

        WsSession(int dcId, int rawDcId, String edgeIp, String sniHost, Socket socket,
                  InputStream in, OutputStream out) {
            this(dcId, rawDcId, edgeIp, sniHost, socket, null, in, out);
        }

        WsSession(int dcId, int rawDcId, String edgeIp, String sniHost, Socket socket,
                  Socket rawSocket, InputStream in, OutputStream out) {
            this.dcId = dcId;
            this.rawDcId = rawDcId;
            this.edgeIp = edgeIp;
            this.sniHost = sniHost;
            this.socket = socket;
            this.rawSocket = rawSocket;
            this.in = in;
            this.out = out;
            int effDc = rawDcId != 0 ? rawDcId : dcId;
            this.mainDc = !Obfuscated2FrameSplitter.isMediaDcId(effDc);
            long nowMs = ColgramDpiBypass.safeElapsedRealtime();
            this.createdAtMs = nowMs;
            this.lastTxAtMs = nowMs;
            this.lastRxAtMs = 0L;
            long seed;
            synchronized (SHARED_MASK_SEEDER) {
                seed = SHARED_MASK_SEEDER.nextLong();
            }
            this.prngState = seed != 0L ? seed : (System.nanoTime() ^ 0x9e3779b97f4a7c15L);
        }

        void recordUpstreamActivityAt(long nowMs) {
            if (nowMs > 0L) {
                this.lastRxAtMs = nowMs;
            }
        }

        public void sendBinary(byte[] buf, int off, int len) throws IOException {
            sendBinaryInternal(buf, off, len, true);
        }

        void sendBinaryUnflushed(byte[] buf, int off, int len) throws IOException {
            sendBinaryInternal(buf, off, len, false);
        }

        void flushOut() throws IOException {
            writeLock.lock();
            try {
                if (!closed.get()) {
                    out.flush();
                    this.lastTxAtMs = ColgramDpiBypass.safeElapsedRealtime();
                }
            } finally {
                writeLock.unlock();
            }
        }

        private void sendBinaryInternal(byte[] buf, int off, int len, boolean flush) throws IOException {
            if (len <= 0) return;
            if (len > MAX_PACKET_BYTES) {
                throw new IOException("WebSocket packet exceeds MAX_PACKET_BYTES: " + len);
            }
            writeLock.lock();
            try {
                writeFrameLocked(0x82, buf, off, len, flush);
                this.lastTxAtMs = ColgramDpiBypass.safeElapsedRealtime();
            } finally {
                writeLock.unlock();
            }
        }

        /**
         * Client-initiated RFC 6455 0x89 Ping is DISABLED on live Telegram /apiws sessions:
         * Telegram's /apiws nginx gateway (149.154.167.220) immediately closes the WebSocket
         * with FIN/EOF (0 B) on any client-originated 0x89 Ping frame. Rely strictly on OS
         * SO_KEEPALIVE, server 0x9 Ping -> 0x8A Pong, kernel TCP_INFO checks, and pool rotation.
         */
        public void sendPing() throws IOException {
            if (!clientPingEnabledForTest) {
                return;
            }
            writeFrame(0x89, EMPTY_BYTES, 0, 0);
        }

        public void sendPong(byte[] payload, int len) throws IOException {
            byte[] safe = payload == null ? EMPTY_BYTES : payload;
            int clamped = Math.max(0, Math.min(len, Math.min(safe.length, 125)));
            writeFrame(0x8A, safe, 0, clamped);
        }

        private static void dispatchPongAsync(WsSession session, byte[] ctrl, int ctrlLen) {
            if (session == null) return;
            if (session.writeLock.tryLock()) {
                try {
                    byte[] safe = ctrl == null ? EMPTY_BYTES : ctrl;
                    int clamped = Math.max(0, Math.min(ctrlLen, Math.min(safe.length, 125)));
                    session.writeFrameLocked(0x8A, safe, 0, clamped, true);
                } catch (Throwable ignored) {
                } finally {
                    session.writeLock.unlock();
                }
                return;
            }
            PONG_EXECUTOR.execute(() -> {
                boolean locked = false;
                try {
                    locked = session.writeLock.tryLock(150L, java.util.concurrent.TimeUnit.MILLISECONDS);
                    if (!locked) {
                        return;
                    }
                    byte[] safe = ctrl == null ? EMPTY_BYTES : ctrl;
                    int clamped = Math.max(0, Math.min(ctrlLen, Math.min(safe.length, 125)));
                    session.writeFrameLocked(0x8A, safe, 0, clamped, true);
                } catch (IOException ioErr) {
                    session.close();
                } catch (Throwable ignored) {
                } finally {
                    if (locked) {
                        session.writeLock.unlock();
                    }
                }
            });
        }

        public void sendClose() {
            try {
                writeFrame(0x88, EMPTY_BYTES, 0, 0);
            } catch (Throwable ignored) {
            }
        }

        private void writeFrame(int firstByte, byte[] data, int off, int len) throws IOException {
            writeLock.lock();
            try {
                writeFrameLocked(firstByte, data, off, len, true);
            } finally {
                writeLock.unlock();
            }
        }

        private int nextMaskInt() {
            long x = prngState;
            x ^= x >>> 12;
            x ^= x << 25;
            x ^= x >>> 27;
            prngState = x;
            return (int) ((x * 0x2545F4914F6CDD1DL) >>> 32);
        }

        private static final int LARGE_SCRATCH_BYTES = 131_072;
        private static final int LARGE_SCRATCH_POOL_MAX = 12;
        private static final java.util.concurrent.ConcurrentLinkedQueue<byte[]> WS_LARGE_SCRATCH_POOL =
                new java.util.concurrent.ConcurrentLinkedQueue<>();
        private static final AtomicInteger WS_LARGE_SCRATCH_POOL_SIZE = new AtomicInteger(0);

        private static byte[] borrowLargeScratch() {
            byte[] b = WS_LARGE_SCRATCH_POOL.poll();
            if (b != null) {
                WS_LARGE_SCRATCH_POOL_SIZE.decrementAndGet();
                return b;
            }
            return new byte[LARGE_SCRATCH_BYTES];
        }

        private static void recycleLargeScratch(byte[] b) {
            if (b == null || b.length != LARGE_SCRATCH_BYTES) return;
            if (WS_LARGE_SCRATCH_POOL_SIZE.incrementAndGet() <= LARGE_SCRATCH_POOL_MAX) {
                WS_LARGE_SCRATCH_POOL.offer(b);
            } else {
                WS_LARGE_SCRATCH_POOL_SIZE.decrementAndGet();
            }
        }

        private void writeFrameLocked(int firstByte, byte[] data, int off, int len, boolean flush) throws IOException {
            if (closed.get()) throw new IOException("WebSocket closed");
            int maskWord = nextMaskInt();
            byte m0 = (byte) (maskWord >>> 24);
            byte m1 = (byte) (maskWord >>> 16);
            byte m2 = (byte) (maskWord >>> 8);
            byte m3 = (byte) maskWord;
            int headerLen;
            if (len < 126) {
                headerLen = 2 + 4;
            } else if (len <= 65535) {
                headerLen = 4 + 4;
            } else {
                headerLen = 10 + 4;
            }
            int needed = headerLen + len;
            byte[] pooledLarge = null;
            byte[] frame;
            if (needed > LARGE_SCRATCH_BYTES) {
                // Stream-mask large (>128 KB) payloads in pooled 128 KB chunks so 64-bit extended
                // frames never pin multi-MB arrays in WsSession.writeScratch.
                pooledLarge = borrowLargeScratch();
                try {
                    pooledLarge[0] = (byte) firstByte;
                    int p = 1;
                    pooledLarge[p++] = (byte) (0x80 | 127);
                    long l = len;
                    for (int shift = 56; shift >= 0; shift -= 8) {
                        pooledLarge[p++] = (byte) ((l >>> shift) & 0xff);
                    }
                    pooledLarge[p] = m0;
                    pooledLarge[p + 1] = m1;
                    pooledLarge[p + 2] = m2;
                    pooledLarge[p + 3] = m3;
                    p += 4;
                    out.write(pooledLarge, 0, p);
                    int sent = 0;
                    while (sent < len) {
                        int chunk = Math.min(len - sent, LARGE_SCRATCH_BYTES);
                        int i = 0;
                        int baseMask = sent & 3;
                        if (baseMask == 0) {
                            int limit4 = chunk - 3;
                            while (i < limit4) {
                                pooledLarge[i] = (byte) (data[off + sent + i] ^ m0);
                                pooledLarge[i + 1] = (byte) (data[off + sent + i + 1] ^ m1);
                                pooledLarge[i + 2] = (byte) (data[off + sent + i + 2] ^ m2);
                                pooledLarge[i + 3] = (byte) (data[off + sent + i + 3] ^ m3);
                                i += 4;
                            }
                        }
                        while (i < chunk) {
                            int r = (sent + i) & 3;
                            byte m = r == 0 ? m0 : (r == 1 ? m1 : (r == 2 ? m2 : m3));
                            pooledLarge[i] = (byte) (data[off + sent + i] ^ m);
                            i++;
                        }
                        out.write(pooledLarge, 0, chunk);
                        sent += chunk;
                    }
                    if (flush) out.flush();
                    if (firstByte != 0x88) {
                        this.lastTxAtMs = ColgramDpiBypass.safeElapsedRealtime();
                    }
                    if (writeScratch.length > 8192) {
                        writeScratch = new byte[8192];
                    }
                } finally {
                    recycleLargeScratch(pooledLarge);
                }
                return;
            }
            if (needed > 8192) {
                pooledLarge = borrowLargeScratch();
                frame = pooledLarge;
            } else {
                if (writeScratch.length < needed) {
                    writeScratch = new byte[Math.max(needed, writeScratch.length * 2)];
                }
                frame = writeScratch;
            }
            try {
                frame[0] = (byte) firstByte;
                int p = 1;
                if (len < 126) {
                    frame[p++] = (byte) (0x80 | len);
                } else if (len <= 65535) {
                    frame[p++] = (byte) (0x80 | 126);
                    frame[p++] = (byte) ((len >>> 8) & 0xff);
                    frame[p++] = (byte) (len & 0xff);
                } else {
                    frame[p++] = (byte) (0x80 | 127);
                    long l = len;
                    for (int shift = 56; shift >= 0; shift -= 8) {
                        frame[p++] = (byte) ((l >>> shift) & 0xff);
                    }
                }
                frame[p] = m0;
                frame[p + 1] = m1;
                frame[p + 2] = m2;
                frame[p + 3] = m3;
                p += 4;
                int i = 0;
                int limit4 = len - 3;
                while (i < limit4) {
                    frame[p + i] = (byte) (data[off + i] ^ m0);
                    frame[p + i + 1] = (byte) (data[off + i + 1] ^ m1);
                    frame[p + i + 2] = (byte) (data[off + i + 2] ^ m2);
                    frame[p + i + 3] = (byte) (data[off + i + 3] ^ m3);
                    i += 4;
                }
                while (i < len) {
                    int r = i & 3;
                    byte m = r == 0 ? m0 : (r == 1 ? m1 : (r == 2 ? m2 : m3));
                    frame[p + i] = (byte) (data[off + i] ^ m);
                    i++;
                }
                out.write(frame, 0, needed);
                if (flush) out.flush();
                if (firstByte != 0x88) {
                    this.lastTxAtMs = ColgramDpiBypass.safeElapsedRealtime();
                }
                if (writeScratch.length > 8192 && needed <= 8192) {
                    writeScratch = new byte[8192];
                }
            } finally {
                if (pooledLarge != null) {
                    recycleLargeScratch(pooledLarge);
                }
            }
        }

        public boolean isClosed() {
            return closed.get();
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) return;
            if (rawSocket != null && rawSocket != socket) {
                try {
                    rawSocket.close();
                } catch (Throwable ignored) {
                }
            }
            try {
                if (socket != null) socket.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static final class PrewarmedEntry {
        final WsSession session;
        final long createdAtMs;
        final long generation;
        final boolean protectedSocket;
        final int bucket;

        PrewarmedEntry(WsSession session, long createdAtMs, long generation,
                       boolean protectedSocket, int bucket) {
            this.session = session;
            this.createdAtMs = createdAtMs;
            this.generation = generation;
            this.protectedSocket = protectedSocket;
            this.bucket = bucket;
        }
    }

    /**
     * Bounded, thread-safe Zero-RTT pool of already-upgraded (101 Switching Protocols) Telegram
     * /apiws sessions awaiting the 64-byte obfuscated2 init frame.
     */
    private static final class PrewarmedWsPool {
        private final boolean hotFastRotation;
        private final boolean mediaOnly;
        @SuppressWarnings("unchecked")
        private final java.util.concurrent.ConcurrentLinkedDeque<PrewarmedEntry>[] buckets =
                new java.util.concurrent.ConcurrentLinkedDeque[DC_BUCKET_COUNT];
        private final java.util.concurrent.atomic.AtomicLong generation =
                new java.util.concurrent.atomic.AtomicLong(1L);
        private final java.util.concurrent.atomic.AtomicIntegerArray inFlight =
                new java.util.concurrent.atomic.AtomicIntegerArray(DC_BUCKET_COUNT);

        PrewarmedWsPool() {
            this(false, false);
        }

        PrewarmedWsPool(boolean hotFastRotation, boolean mediaOnly) {
            this.hotFastRotation = hotFastRotation;
            this.mediaOnly = mediaOnly;
            for (int i = 0; i < buckets.length; i++) {
                buckets[i] = new java.util.concurrent.ConcurrentLinkedDeque<>();
            }
        }

        private int storageCapForBucket(int bucket) {
            if (hotFastRotation && !cellularNetwork) {
                if (bucket <= 0 || bucket >= DC_BUCKET_COUNT) return 0;
                boolean media = bucket >= 6 && bucket <= 10;
                if (media != mediaOnly) return 0;
                int normDc = media ? (bucket - 5) : bucket;
                android.content.Context ctx = ColgramDpiBypass.resolveAppContext();
                if (ColgramTrafficSaver.isStrictDataSaverActive(ctx)
                        || (ctx != null && ColgramPowerGuard.isThermalThrottled(ctx))) {
                    return 0;
                }
                boolean throttled = ctx != null && ColgramPowerGuard.shouldThrottle(ctx);
                if (throttled) {
                    return capForBucket(bucket);
                }
                if (media) {
                    return (normDc == 2 || normDc == 4) ? HOT_MEDIA_WIFI_CAP : 1;
                }
                return normDc == primaryMainDcId ? HOT_MAIN_WIFI_CAP : 1;
            }
            return capForBucket(bucket);
        }

        private int capForBucket(int bucket) {
            if (bucket <= 0 || bucket >= DC_BUCKET_COUNT) return 0;
            boolean media = bucket >= 6 && bucket <= 10;
            int normDc = media ? (bucket - 5) : bucket;
            if (hotFastRotation) {
                if (media != mediaOnly) return 0;
                return hotPoolCapFor(normDc, media, cellularNetwork);
            }
            return prewarmMaxForBucket(bucket);
        }

        private long ttlMsForCurrentNetwork() {
            if (hotFastRotation) {
                if (cellularNetwork) return HOT_POOL_CELLULAR_TTL_MS;
                return ColgramDpiBypass.hasRecentRxWithin(CELLULAR_PREWARM_ACTIVITY_WINDOW_MS)
                        ? HOT_POOL_TTL_MS : HOT_POOL_IDLE_TTL_MS;
            }
            return cellularNetwork ? CELLULAR_PREWARM_TTL_MS : PREWARM_TTL_MS;
        }

        private long refreshMsForCurrentNetwork() {
            if (hotFastRotation) {
                if (cellularNetwork) return HOT_POOL_CELLULAR_REFRESH_MS;
                return ColgramDpiBypass.hasRecentRxWithin(CELLULAR_PREWARM_ACTIVITY_WINDOW_MS)
                        ? HOT_POOL_REFRESH_MS : HOT_POOL_IDLE_REFRESH_MS;
            }
            return cellularNetwork ? CELLULAR_PREWARM_REFRESH_MS : PREWARM_REFRESH_MS;
        }

        long currentGeneration() {
            return generation.get();
        }

        boolean isPrewarmUsable(PrewarmedEntry entry, long nowMs) {
            if (entry == null || entry.session == null) return false;
            if (entry.generation != generation.get()) return false;
            long ttlMs = ttlMsForCurrentNetwork();
            if (nowMs < entry.createdAtMs || (nowMs - entry.createdAtMs) > ttlMs) {
                return false;
            }
            return ColgramTelegramWsBridge.isPrewarmUsable(entry.session);
        }

        boolean needsForegroundRefresh(int normDc, boolean media, boolean wantProtected, long nowMs) {
            int bucket = bucketFor(normDc, media);
            int cap = capForBucket(bucket);
            if (cap <= 0 || inFlight.get(bucket) > 0) return false;
            java.util.concurrent.ConcurrentLinkedDeque<PrewarmedEntry> q = buckets[bucket];
            pruneExpired(q, nowMs);
            PrewarmedEntry newest = null;
            int usableCount = 0;
            for (PrewarmedEntry entry : q) {
                if (entry.protectedSocket == wantProtected && isPrewarmUsable(entry, nowMs)) {
                    usableCount++;
                    if (newest == null || entry.createdAtMs > newest.createdAtMs) {
                        newest = entry;
                    }
                }
            }
            if (newest == null || usableCount < cap) return true;
            long refreshMs = refreshMsForCurrentNetwork();
            if ((nowMs - newest.createdAtMs) >= refreshMs) {
                if (q.size() >= cap) {
                    PrewarmedEntry evicted = q.pollLast();
                    if (evicted != null) evicted.session.close();
                }
                return true;
            }
            return false;
        }

        WsSession take(int normDc, boolean media, boolean wantProtected, long nowMs) {
            return take(normDc, media, wantProtected, false, nowMs);
        }

        WsSession take(int normDc, boolean media, boolean wantProtected,
                       boolean allowUnprotectedFallback, long nowMs) {
            int bucket = bucketFor(normDc, media);
            java.util.concurrent.ConcurrentLinkedDeque<PrewarmedEntry> q = buckets[bucket];
            if (!allowUnprotectedFallback) {
                PrewarmedEntry entry;
                while ((entry = q.pollFirst()) != null) {
                    if (!isPrewarmUsable(entry, nowMs) || entry.protectedSocket != wantProtected) {
                        entry.session.close();
                        continue;
                    }
                    pruneTail(q, nowMs);
                    return entry.session;
                }
                return null;
            }
            for (PrewarmedEntry entry : q) {
                if (!isPrewarmUsable(entry, nowMs)) {
                    if (q.remove(entry)) entry.session.close();
                    continue;
                }
                if (entry.protectedSocket == wantProtected && q.remove(entry)) {
                    pruneTail(q, nowMs);
                    return entry.session;
                }
            }
            for (PrewarmedEntry entry : q) {
                if (!isPrewarmUsable(entry, nowMs)) {
                    if (q.remove(entry)) entry.session.close();
                    continue;
                }
                if (!entry.protectedSocket && q.remove(entry)) {
                    pruneTail(q, nowMs);
                    return entry.session;
                }
            }
            return null;
        }

        boolean hasUsable(int normDc, boolean media, boolean wantProtected, long nowMs) {
            return hasUsable(normDc, media, wantProtected, false, nowMs);
        }

        boolean hasUsable(int normDc, boolean media, boolean wantProtected,
                          boolean allowUnprotectedFallback, long nowMs) {
            int bucket = bucketFor(normDc, media);
            java.util.concurrent.ConcurrentLinkedDeque<PrewarmedEntry> q = buckets[bucket];
            for (PrewarmedEntry entry : q) {
                boolean usable = isPrewarmUsable(entry, nowMs);
                if (usable && (entry.protectedSocket == wantProtected
                        || (allowUnprotectedFallback && !entry.protectedSocket))) {
                    return true;
                }
                if (!usable && q.remove(entry)) {
                    entry.session.close();
                }
            }
            return false;
        }

        boolean offer(PrewarmedEntry entry, long nowMs) {
            if (entry == null || entry.session == null || !isPrewarmUsable(entry, nowMs)) {
                if (entry != null && entry.session != null) entry.session.close();
                return false;
            }
            java.util.concurrent.ConcurrentLinkedDeque<PrewarmedEntry> q = buckets[entry.bucket];
            pruneExpired(q, nowMs);
            synchronized (q) {
                if (entry.generation != generation.get() || q.size() >= storageCapForBucket(entry.bucket)) {
                    entry.session.close();
                    return false;
                }
                q.offerFirst(entry);
                return true;
            }
        }

        int evictExpired(long nowMs) {
            int evicted = 0;
            for (java.util.concurrent.ConcurrentLinkedDeque<PrewarmedEntry> q : buckets) {
                evicted += pruneExpired(q, nowMs);
            }
            return evicted;
        }

        int clearBucket(int bucket) {
            if (bucket < 0 || bucket >= buckets.length) return 0;
            int closed = 0;
            PrewarmedEntry entry;
            while ((entry = buckets[bucket].pollFirst()) != null) {
                entry.session.close();
                closed++;
            }
            return closed;
        }

        int clearAll() {
            generation.incrementAndGet();
            int closed = 0;
            for (java.util.concurrent.ConcurrentLinkedDeque<PrewarmedEntry> q : buckets) {
                PrewarmedEntry entry;
                while ((entry = q.pollFirst()) != null) {
                    entry.session.close();
                    closed++;
                }
            }
            return closed;
        }

        int trimToSinglePrimaryMainDc(int primaryDc, long nowMs) {
            int keepDc = (primaryDc >= 1 && primaryDc <= 5) ? primaryDc : 2;
            int keepBucket = bucketFor(keepDc, false);
            int closed = 0;
            for (int b = 0; b < buckets.length; b++) {
                java.util.concurrent.ConcurrentLinkedDeque<PrewarmedEntry> q = buckets[b];
                if (b != keepBucket) {
                    PrewarmedEntry entry;
                    while ((entry = q.pollFirst()) != null) {
                        entry.session.close();
                        closed++;
                    }
                    continue;
                }
                boolean keptOne = false;
                for (PrewarmedEntry entry : q) {
                    if (!keptOne && isPrewarmUsable(entry, nowMs)) {
                        keptOne = true;
                    } else if (q.remove(entry)) {
                        entry.session.close();
                        closed++;
                    }
                }
            }
            return closed;
        }

        int size(int bucket) {
            return buckets[bucket].size();
        }

        int totalSize() {
            int sum = 0;
            for (java.util.concurrent.ConcurrentLinkedDeque<PrewarmedEntry> q : buckets) {
                sum += q.size();
            }
            return sum;
        }

        private void pruneTail(java.util.concurrent.ConcurrentLinkedDeque<PrewarmedEntry> q, long nowMs) {
            PrewarmedEntry tail;
            while ((tail = q.peekLast()) != null && !isPrewarmUsable(tail, nowMs)) {
                if (q.remove(tail)) {
                    tail.session.close();
                } else {
                    break;
                }
            }
        }

        private int pruneExpired(java.util.concurrent.ConcurrentLinkedDeque<PrewarmedEntry> q, long nowMs) {
            int removed = 0;
            for (PrewarmedEntry entry : q) {
                if (!isPrewarmUsable(entry, nowMs) && q.remove(entry)) {
                    entry.session.close();
                    removed++;
                }
            }
            return removed;
        }
    }

    private static final class L3HotEntry {
        final WsSession session;
        final long createdAtMs;
        final long generation;
        final int relayPort;
        final int signedDc;
        final int bucket;

        L3HotEntry(WsSession session, long createdAtMs, long generation,
                   int relayPort, int signedDc, int bucket) {
            this.session = session;
            this.createdAtMs = createdAtMs;
            this.generation = generation;
            this.relayPort = relayPort;
            this.signedDc = signedDc;
            this.bucket = bucket;
        }
    }

    /**
     * Bounded, thread-safe 0ms hot WSS pool backed exclusively by {@code LocalMasqueH2Bridge}
     * ({@code 127.0.0.1:<masquePort>}). Holds at most 1 socket for {@code kws2}, 1 for
     * {@code kws4}, and 1 active media socket ({@code kws2-1} or {@code kws4-1}), with strict
     * 35s TTL so idle sessions are always recycled BEFORE Telegram {@code /apiws}'s 57s cutoff.
     */
    private static final class L3HotWsPool {
        @SuppressWarnings("unchecked")
        private final java.util.concurrent.ConcurrentLinkedDeque<L3HotEntry>[] buckets =
                new java.util.concurrent.ConcurrentLinkedDeque[DC_BUCKET_COUNT];
        private final java.util.concurrent.atomic.AtomicLong generation =
                new java.util.concurrent.atomic.AtomicLong(1L);
        private final java.util.concurrent.atomic.AtomicIntegerArray inFlight =
                new java.util.concurrent.atomic.AtomicIntegerArray(DC_BUCKET_COUNT);

        L3HotWsPool() {
            for (int i = 0; i < buckets.length; i++) {
                buckets[i] = new java.util.concurrent.ConcurrentLinkedDeque<>();
            }
        }

        static int capForSignedDc(int signedDc) {
            if ((signedDc >= 1 && signedDc <= 5) || signedDc == -2 || signedDc == -4) return 1;
            return 0;
        }

        long currentGeneration() {
            return generation.get();
        }

        boolean isUsable(L3HotEntry entry, int expectedRelayPort, long nowMs) {
            if (entry == null || entry.session == null) return false;
            if (entry.generation != generation.get()) return false;
            if (expectedRelayPort <= 0 || entry.relayPort != expectedRelayPort) return false;
            if (nowMs < entry.createdAtMs || (nowMs - entry.createdAtMs) > L3_HOT_POOL_TTL_MS) {
                return false;
            }
            return ColgramTelegramWsBridge.isPrewarmUsable(entry.session);
        }

        boolean offer(L3HotEntry entry, long nowMs) {
            if (entry == null || entry.session == null
                    || capForSignedDc(entry.signedDc) <= 0
                    || !isUsable(entry, entry.relayPort, nowMs)) {
                if (entry != null && entry.session != null) entry.session.close();
                return false;
            }
            // Enforce max 1 total active media socket across kws2-1 / kws4-1
            if (entry.signedDc == -2 || entry.signedDc == -4) {
                int otherMediaBucket = dcBucket(entry.signedDc == -2 ? -4 : -2);
                clearBucket(otherMediaBucket);
            }
            java.util.concurrent.ConcurrentLinkedDeque<L3HotEntry> q = buckets[entry.bucket];
            pruneExpired(q, entry.relayPort, nowMs);
            synchronized (q) {
                if (entry.generation != generation.get()) {
                    entry.session.close();
                    return false;
                }
                while (q.size() >= 1) {
                    L3HotEntry old = q.pollLast();
                    if (old != null) old.session.close();
                }
                q.offerFirst(entry);
                return true;
            }
        }

        WsSession take(int signedDc, int expectedRelayPort, long nowMs) {
            if (capForSignedDc(signedDc) <= 0 || expectedRelayPort <= 0) return null;
            int bucket = dcBucket(signedDc);
            java.util.concurrent.ConcurrentLinkedDeque<L3HotEntry> q = buckets[bucket];
            for (L3HotEntry entry : q) {
                if (entry == null || entry.session == null
                        || entry.generation != generation.get()
                        || nowMs < entry.createdAtMs
                        || (nowMs - entry.createdAtMs) > L3_HOT_POOL_TTL_MS
                        || !ColgramTelegramWsBridge.isPrewarmUsable(entry.session)) {
                    if (q.remove(entry) && entry != null && entry.session != null) {
                        entry.session.close();
                    }
                    continue;
                }
                if (entry.relayPort == expectedRelayPort && q.remove(entry)) {
                    return entry.session;
                }
            }
            return null;
        }

        boolean needsRefresh(int signedDc, int expectedRelayPort, long nowMs) {
            if (capForSignedDc(signedDc) <= 0 || expectedRelayPort <= 0) return false;
            int bucket = dcBucket(signedDc);
            if (inFlight.get(bucket) > 0) return false;
            java.util.concurrent.ConcurrentLinkedDeque<L3HotEntry> q = buckets[bucket];
            pruneExpired(q, expectedRelayPort, nowMs);
            L3HotEntry newest = null;
            for (L3HotEntry entry : q) {
                if (isUsable(entry, expectedRelayPort, nowMs)) {
                    if (newest == null || entry.createdAtMs > newest.createdAtMs) {
                        newest = entry;
                    }
                }
            }
            if (newest == null) return true;
            if ((nowMs - newest.createdAtMs) >= L3_HOT_POOL_REFRESH_MS) {
                L3HotEntry evicted = q.pollLast();
                if (evicted != null) evicted.session.close();
                return true;
            }
            return false;
        }

        int evictExpired(int expectedRelayPort, long nowMs) {
            int removed = 0;
            for (java.util.concurrent.ConcurrentLinkedDeque<L3HotEntry> q : buckets) {
                removed += pruneExpired(q, expectedRelayPort, nowMs);
            }
            return removed;
        }

        int clearBucket(int bucket) {
            if (bucket < 0 || bucket >= buckets.length) return 0;
            int closed = 0;
            L3HotEntry entry;
            while ((entry = buckets[bucket].pollFirst()) != null) {
                entry.session.close();
                closed++;
            }
            return closed;
        }

        int clearAll() {
            generation.incrementAndGet();
            int closed = 0;
            for (java.util.concurrent.ConcurrentLinkedDeque<L3HotEntry> q : buckets) {
                L3HotEntry entry;
                while ((entry = q.pollFirst()) != null) {
                    entry.session.close();
                    closed++;
                }
            }
            return closed;
        }

        int trimToSinglePrimaryMainDc(int primaryDc, int expectedRelayPort, long nowMs) {
            int keepDc = (primaryDc >= 1 && primaryDc <= 5) ? primaryDc : 2;
            int keepBucket = dcBucket(keepDc);
            int closed = 0;
            for (int b = 0; b < buckets.length; b++) {
                java.util.concurrent.ConcurrentLinkedDeque<L3HotEntry> q = buckets[b];
                if (b != keepBucket) {
                    L3HotEntry entry;
                    while ((entry = q.pollFirst()) != null) {
                        entry.session.close();
                        closed++;
                    }
                    continue;
                }
                boolean keptOne = false;
                for (L3HotEntry entry : q) {
                    int portToCheck = expectedRelayPort > 0 ? expectedRelayPort : entry.relayPort;
                    if (!keptOne && isUsable(entry, portToCheck, nowMs)) {
                        keptOne = true;
                    } else if (q.remove(entry)) {
                        entry.session.close();
                        closed++;
                    }
                }
            }
            return closed;
        }

        int size(int bucket) {
            return (bucket >= 0 && bucket < buckets.length) ? buckets[bucket].size() : 0;
        }

        int totalSize() {
            int sum = 0;
            for (java.util.concurrent.ConcurrentLinkedDeque<L3HotEntry> q : buckets) {
                sum += q.size();
            }
            return sum;
        }

        private int pruneExpired(java.util.concurrent.ConcurrentLinkedDeque<L3HotEntry> q,
                                 int expectedRelayPort, long nowMs) {
            int removed = 0;
            for (L3HotEntry entry : q) {
                if (!isUsable(entry, expectedRelayPort, nowMs) && q.remove(entry)) {
                    entry.session.close();
                    removed++;
                }
            }
            return removed;
        }
    }

    static volatile java.util.function.Predicate<Socket> rawPrewarmHealthProbeForTest;

    static void setRawPrewarmHealthProbeForTest(java.util.function.Predicate<Socket> probe) {
        rawPrewarmHealthProbeForTest = probe;
    }

    static boolean isPrewarmUsable(WsSession session) {
        if (session == null || session.isClosed()) return false;
        Socket s = session.socket;
        if (s != null) {
            if (s.isClosed() || s.isInputShutdown() || s.isOutputShutdown()) return false;
            if (!s.isConnected()) return false;
        }
        // Inspect the underlying raw TCP socket (session.rawSocket), NOT the outer SSLSocket wrapper,
        // so NativeSocket.isIdleClean() and isTcpStalled() actually detect edge-closed/FIN'd sockets!
        Socket raw = session.rawSocket != null ? session.rawSocket : s;
        if (raw != null) {
            if (raw.isClosed() || raw.isInputShutdown() || raw.isOutputShutdown()) return false;
            if (!raw.isConnected()) return false;
            java.util.function.Predicate<Socket> probe = rawPrewarmHealthProbeForTest;
            if (probe != null) {
                try {
                    if (!probe.test(raw)) return false;
                } catch (Throwable ignored) {
                    return false;
                }
            } else if (raw instanceof ColgramNativeDesync.NativeSocket) {
                ColgramNativeDesync.NativeSocket ns = (ColgramNativeDesync.NativeSocket) raw;
                if (!ns.isIdleClean() || ns.isTcpStalled()) {
                    return false;
                }
            } else if (ColgramNativeDesync.isSocketTcpStalled(raw)) {
                return false;
            }
        }
        if (session.in != null) {
            try {
                if (session.in.available() > 0) return false;
            } catch (IOException e) {
                return false;
            }
        }
        return true;
    }

    public static boolean supports(String host, int port) {
        if (port != 443 && port != 80 && port != 5222) return false;
        return ColgramTelegramDcAddresses.signedDcIdFor(host) != 0;
    }

    public static boolean hasWorkedOnCurrentNetwork() {
        return workedOnNetwork;
    }

    /**
     * CG50 P1-1: Called ONLY after the first upstream MTProto RX byte arrives on a direct Layer-1
     * WSS session, so handshake-only or dead prewarm sockets never prematurely set workedOnNetwork
     * or clear DC cooldowns / L3 state.
     */
    public static void onDirectMtprotoRxConfirmed(WsSession session) {
        workedOnNetwork = true;
        prewarmVerified = true;
        consecutiveTransportFailures.set(0);
        if (session != null) {
            int bucket = dcBucket(session.rawDcId != 0 ? session.rawDcId : session.dcId);
            long now = poolNowMs();
            lastSuccessAtByDc.set(bucket, now);
            consecutiveFailuresByDc.set(bucket, 0);
            cooldownUntilByDc.set(bucket, 0L);
            if (session.edgeIp != null && session.sniHost != null) {
                EdgeEndpoint ep = new EdgeEndpoint(session.edgeIp, session.sniHost);
                lastWorkingEdgeLabel = ep.toString();
                lastWorkingByDc.set(bucket, ep);
                String key = ep.key();
                deprioritizedUntil.remove(key);
                endpointFailStrikes.remove(key);
                endpointFailWindowStartMs.remove(key);
            }
        }
    }

    private static boolean isLocalMasqueBridgeUsable() {
        return ColgramWarpMasqueTunnel.isLocalSocksBridgeHealthy()
                || ColgramWarpMasqueTunnel.isLocalSocksBridgeOpenAndUnwedged();
    }

    public static void resetNetworkState() {
        resetNetworkState(true);
    }

    public static void resetNetworkState(boolean runWarmup) {
        PREWARMED_POOL.clearAll();
        HOT_MAIN_POOL.clearAll();
        HOT_MEDIA_POOL.clearAll();
        L3_HOT_POOL.clearAll();
        drainMasqueDirectPool();
        l3HotDialerForTest = null;
        masqueDirectDialerForTest = null;
        lastCellularPrewarmRefreshAtMs = 0L;
        resetRttTelemetry();
        stickerPrewarmLastAtMs.clear();
        primaryMainDcId = 2;
        for (int i = 0; i < lastWorkingByDc.length(); i++) {
            lastWorkingByDc.set(i, null);
            lastSuccessAtByDc.set(i, 0L);
            touchedSecondaryBuckets.set(i, 0);
        }
        wifiPreferredFragMode = defaultFragModeForNetwork(false);
        cellularPreferredFragMode = defaultFragModeForNetwork(true);
        cellularFragHintRestored = false;
        preferredFragMode = defaultFragModeForNetwork(cellularNetwork);
        workedOnNetwork = false;
        prewarmVerified = false;
        secondaryPrewarmScheduled.set(false);
        resolvedAt = 0L;
        nextDnsRefreshAllowedAt = 0L;
        dnsRefreshFailStreak.set(0);
        wifiSniCursor = 0;
        cellularSniCursor = 0;
        spoofSniCursor.set(0);
        perHostIps.clear();
        singleHostRefreshInFlight.clear();
        singleHostRefreshLastAtMs.clear();
        clearCooldowns();
        if (runWarmup) {
            warmUp();
        }
    }

    /** Clears per-DC transient cooldowns and temporary endpoint deprioritizations without wiping DNS cache. */
    public static void clearCooldowns() {
        deprioritizedUntil.clear();
        endpointFailStrikes.clear();
        endpointFailWindowStartMs.clear();
        for (int i = 0; i < consecutiveFailuresByDc.length(); i++) {
            consecutiveFailuresByDc.set(i, 0);
            cooldownUntilByDc.set(i, 0L);
            dc135DeadUntil.set(i, 0L);
            dc135DeadStreak.set(i, 0);
            lastBurstFailAtByDc.set(i, 0L);
        }
        consecutiveTransportFailures.set(0);
    }

    private static final int MAX_DEPRIORITIZED_ENDPOINTS = 128;

    private static void markEndpointDeprioritized(String key, long untilMs, long nowMs) {
        if (key == null || key.isEmpty()) return;
        if (deprioritizedUntil.size() >= MAX_DEPRIORITIZED_ENDPOINTS) {
            deprioritizedUntil.entrySet().removeIf(e -> e.getValue() == null || e.getValue() <= nowMs);
            if (deprioritizedUntil.size() >= MAX_DEPRIORITIZED_ENDPOINTS) {
                deprioritizedUntil.clear();
            }
        }
        deprioritizedUntil.put(key, untilMs);
    }

    /**
     * CG50 P1-1: Require {@link #NON_DEFAULT_EDGE_DEPRIORITIZE_STRIKES} (2) consecutive failures
     * before deprioritizing non-.220 edges, and cap TTL at {@link #DEPRIORITIZE_TTL_MS} (10s)
     * on a monotonic clock ({@link ColgramDpiBypass#safeElapsedRealtime()}).
     */
    static boolean recordEndpointFailureAndMaybeDeprioritize(String ip, String sniHost, long nowMs) {
        if (ip == null || ip.isEmpty() || sniHost == null || sniHost.isEmpty()) return false;
        String key = new EdgeEndpoint(ip, sniHost).key();
        if (DEFAULT_EDGE_IP.equals(ip)) {
            markEndpointDeprioritized(key, nowMs + DEFAULT_EDGE_DEPRIORITIZE_TTL_MS, nowMs);
            return true;
        }
        if (endpointFailStrikes.size() >= MAX_DEPRIORITIZED_ENDPOINTS) {
            endpointFailStrikes.clear();
            endpointFailWindowStartMs.clear();
        }
        Long winStart = endpointFailWindowStartMs.get(key);
        int strikes;
        if (winStart == null || nowMs < winStart || (nowMs - winStart) > ENDPOINT_FAIL_WINDOW_MS) {
            endpointFailWindowStartMs.put(key, nowMs);
            strikes = 1;
        } else {
            strikes = endpointFailStrikes.getOrDefault(key, 0) + 1;
        }
        endpointFailStrikes.put(key, strikes);
        if (strikes < NON_DEFAULT_EDGE_DEPRIORITIZE_STRIKES) {
            return false;
        }
        endpointFailStrikes.remove(key);
        endpointFailWindowStartMs.remove(key);
        markEndpointDeprioritized(key, nowMs + DEPRIORITIZE_TTL_MS, nowMs);
        return true;
    }

    static int endpointFailStrikesForTest(String ip, String sniHost) {
        if (ip == null || sniHost == null) return 0;
        return endpointFailStrikes.getOrDefault(new EdgeEndpoint(ip, sniHost).key(), 0);
    }

    /**
     * CG43 Long-Uptime Degradation Hygiene: evicts expired pooled sockets &amp; endpoint penalties and
     * decays stale failure streaks whose cooldown already elapsed so sporadic LTE glitches hours
     * apart never permanently throttle or demote direct WSS connections.
     */
    public static int performPeriodicUptimeHygiene() {
        long now = poolNowMs();
        return performPeriodicUptimeHygieneAt(now, now);
    }

    static int performPeriodicUptimeHygieneAt(long monoNowMs) {
        return performPeriodicUptimeHygieneAt(poolNowMs(), monoNowMs);
    }

    static int performPeriodicUptimeHygieneAt(long poolNow, long monoNowMs) {
        int cleaned = 0;
        cleaned += PREWARMED_POOL.evictExpired(poolNow);
        cleaned += HOT_MAIN_POOL.evictExpired(poolNow);
        cleaned += HOT_MEDIA_POOL.evictExpired(poolNow);
        int masquePort = ColgramWarpMasqueTunnel.activeLocalSocksPort();
        cleaned += L3_HOT_POOL.evictExpired(masquePort, poolNow);
        evictExpiredMasqueDirect(masquePort, poolNow);
        for (Map.Entry<String, Long> e : deprioritizedUntil.entrySet()) {
            Long until = e.getValue();
            if (until == null || until <= monoNowMs) {
                if (deprioritizedUntil.remove(e.getKey(), until)) cleaned++;
            }
        }
        for (Map.Entry<String, Long> e : endpointFailWindowStartMs.entrySet()) {
            Long started = e.getValue();
            if (started == null || monoNowMs < started || (monoNowMs - started) > ENDPOINT_FAIL_WINDOW_MS) {
                if (endpointFailWindowStartMs.remove(e.getKey(), started)) {
                    endpointFailStrikes.remove(e.getKey());
                    cleaned++;
                }
            }
        }
        for (int i = 0; i < DC_BUCKET_COUNT; i++) {
            long cdUntil = cooldownUntilByDc.get(i);
            if (cdUntil <= monoNowMs && consecutiveFailuresByDc.get(i) > 0) {
                consecutiveFailuresByDc.set(i, 0);
                if (cdUntil > 0L) cooldownUntilByDc.set(i, 0L);
                cleaned++;
            }
            long deadUntil = dc135DeadUntil.get(i);
            if (deadUntil <= monoNowMs && dc135DeadStreak.get(i) > 0) {
                dc135DeadStreak.set(i, 0);
                if (deadUntil > 0L) dc135DeadUntil.set(i, 0L);
                cleaned++;
            }
        }
        if (workedOnNetwork && consecutiveTransportFailures.get() > 0) {
            consecutiveTransportFailures.set(0);
            cleaned++;
        }
        return cleaned;
    }

    static int deprioritizedCountForTest() {
        return deprioritizedUntil.size();
    }

    static void setDeprioritizedForTest(String key, long untilMs) {
        if (key != null && !key.isEmpty()) deprioritizedUntil.put(key, untilMs);
    }

    static void setDc135DeadStreakForTest(int normDc, boolean media, int streak, long deadUntilMs) {
        int b = bucketFor(normDc, media);
        if (b > 0) {
            dc135DeadStreak.set(b, Math.max(0, streak));
            dc135DeadUntil.set(b, Math.max(0L, deadUntilMs));
        }
    }

    static int dc135DeadStreakForTest(int normDc, boolean media) {
        int b = bucketFor(normDc, media);
        return b > 0 ? dc135DeadStreak.get(b) : 0;
    }

    public static void deprioritizeEndpoint(WsSession session) {
        if (session == null || session.edgeIp == null || session.sniHost == null) return;
        EdgeEndpoint ep = new EdgeEndpoint(session.edgeIp, session.sniHost);
        long now = poolNowMs();
        boolean deprioritized = recordEndpointFailureAndMaybeDeprioritize(ep.ip, ep.sniHost, now);
        if (deprioritized) {
            int bucket = dcBucket(session.rawDcId != 0 ? session.rawDcId : session.dcId);
            if (ep.equals(lastWorkingByDc.get(bucket))) {
                lastWorkingByDc.compareAndSet(bucket, ep, null);
            }
        }
    }

    /**
     * Pre-resolve Telegram WebSocket edge hosts via DoH and pre-warm Zero-RTT /apiws sessions
     * for DC2/DC4 generic & media edges off-thread.
     */
    public static void warmUp() {
        if (!isForegroundActiveForPrewarm()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now >= nextDnsRefreshAllowedAt && (now - resolvedAt >= DNS_CACHE_TTL_MS || perHostIps.isEmpty())) {
            if (refreshInFlight.compareAndSet(false, true)) {
                try {
                    DNS_REFRESH_POOL.execute(ColgramTelegramWsBridge::refreshResolvedIps);
                } catch (Throwable rejected) {
                    refreshInFlight.set(false);
                }
            }
        }
        prewarmDefaultBucketsAsync();
    }

    /**
     * CG50 P1-2: On background pause, clear media/secondary pools while keeping strictly 1 warm
     * primary Main-DC socket (and 1 L3_HOT_POOL primary Main-DC socket when alwaysBackground is ON
     * and neither strict data saver nor thermal hot is active) so BG reconnects stay 0ms-warm.
     */
    public static void onBackgroundPause() {
        long now = poolNowMs();
        lastBackgroundPauseAtMs = now;
        secondaryPrewarmScheduled.set(false);
        PREWARMED_POOL.clearAll();
        HOT_MEDIA_POOL.clearAll();
        drainMasqueDirectPool();
        android.content.Context ctx = ColgramDpiBypass.resolveAppContext();
        boolean strictDataSaver = ColgramTrafficSaver.isStrictDataSaverActive(ctx);
        boolean thermalHot = ctx != null && ColgramPowerGuard.isThermalThrottled(ctx);
        boolean deviceIdle = ctx != null && ColgramPowerGuard.isDeviceIdle(ctx);
        boolean screenInteractive = isScreenInteractiveSafe(ctx);
        boolean keepAlwaysBgSlot = screenInteractive && ColgramConfig.isAlwaysBackgroundEnabled()
                && !strictDataSaver && !thermalHot;
        if (keepAlwaysBgSlot) {
            HOT_MAIN_POOL.trimToSinglePrimaryMainDc(primaryMainDcId, now);
            L3_HOT_POOL.trimToSinglePrimaryMainDc(
                    primaryMainDcId, ColgramWarpMasqueTunnel.activeLocalSocksPort(), now);
        } else {
            L3_HOT_POOL.clearAll();
            if (!screenInteractive || strictDataSaver || thermalHot || deviceIdle) {
                HOT_MAIN_POOL.clearAll();
            } else {
                HOT_MAIN_POOL.trimToSinglePrimaryMainDc(primaryMainDcId, now);
            }
        }
    }

    /**
     * Non-destructive 1-slot Main-DC prewarm for sub-threshold silent-write protection and wakeups:
     * keeps strictly 1 active primary Main-DC socket warm without dialing speculative Media-DCs.
     */
    public static void warmMainDc() {
        warmMainDcInternal(false);
    }

    /** Fast single-shot sticky-winner Main-DC prewarm triggered on ACTION_SCREEN_ON / wake. */
    public static void warmMainDcOnScreenOn() {
        warmMainDcInternal(true);
    }

    /** CG50 P1-2 / CG64.4: Single-slot Main-DC prewarm on background transport switch only while screen is on. */
    public static void warmMainDcForBackground() {
        android.content.Context ctx = ColgramDpiBypass.resolveAppContext();
        if (ctx != null && (ColgramPowerGuard.isDeviceIdle(ctx)
                || !ColgramPowerGuard.isScreenInteractive(ctx))) {
            return;
        }
        warmMainDcInternal(true);
    }

    private static void warmMainDcInternal(boolean allowScreenOnWake) {
        if (!prewarmEnabled || (!allowScreenOnWake && !isForegroundActiveForPrewarm())) return;
        if (ColgramProxyManager.isNetworkOffline()) return;
        if (ColgramDpiBypass.wasExplicitlyStopped() || ColgramDpiBypass.isOverlayVpnActive()) return;
        android.content.Context ctx = ColgramDpiBypass.resolveAppContext();
        if (ColgramTrafficSaver.isStrictDataSaverActive(ctx)
                || (ctx != null && ColgramPowerGuard.isThermalThrottled(ctx))) {
            return;
        }
        int dc = primaryMainDcId;
        if (dc < 1 || dc > 5) dc = 2;
        if (ColgramDpiBypass.isStrictL3WhitelistDetected()) {
            int masquePort = ColgramWarpMasqueTunnel.activeLocalSocksPort();
            if (masquePort > 0 && isLocalMasqueBridgeUsable()) {
                replenishL3HotPoolAsync(dc, masquePort);
            }
            return;
        }
        replenishHotPoolAsync(dc, false, 1, allowScreenOnWake);
    }

    /** Restores foreground prewarm pool & DoH cache on resume for zero-RTT first chat/avatar loads. */
    public static void onForegroundResume() {
        warmUp();
    }

    /**
     * Lightweight foreground-only pool maintenance called from the existing watchdog tick.
     * Evicts expired entries and refreshes aging prewarmed buckets without cellular media waste.
     */
    public static void maintainForegroundPrewarmIfNeeded(android.content.Context ctx) {
        if (!prewarmEnabled || !isForegroundActiveForPrewarm()) return;
        if (ColgramProxyManager.isNetworkOffline()) return;
        if (ColgramDpiBypass.wasExplicitlyStopped()
                || ColgramDpiBypass.isOverlayVpnActive()) {
            return;
        }
        if (ColgramDpiBypass.isStrictL3WhitelistDetected()) {
            maintainL3HotPrewarmIfNeeded(ctx);
            return;
        }
        long now = poolNowMs();
        PREWARMED_POOL.evictExpired(now);
        HOT_MAIN_POOL.evictExpired(now);
        HOT_MEDIA_POOL.evictExpired(now);
        if (ctx != null && (!ColgramPowerGuard.isScreenInteractive(ctx)
                || ColgramPowerGuard.isThermalThrottled(ctx)
                || ColgramPowerGuard.shouldThrottle(ctx))) {
            return;
        }
        if (ColgramTrafficSaver.isStrictDataSaverActive(ctx)) return;
        if (!workedOnNetwork && !prewarmVerified && !ColgramDpiBypass.isWsPreferredAnyBucket()) {
            return;
        }
        // CG64.4: Stop periodic 24s HOT_POOL_REFRESH_MS prewarm churn when idle (>10s no user RX)
        // on both Wi-Fi and cellular; rely on lazy on-demand dial when traffic resumes.
        if (!ColgramDpiBypass.hasRecentRxWithin(HOT_POOL_ACTIVE_RX_WINDOW_MS)) {
            return;
        }
        if (cellularNetwork) {
            if (lastCellularPrewarmRefreshAtMs > 0L && now >= lastCellularPrewarmRefreshAtMs
                    && (now - lastCellularPrewarmRefreshAtMs) < HOT_POOL_CELLULAR_REFRESH_MS) return;
        }
        boolean smartOrUltra = ColgramTrafficSaver.isSmartOrUltraSaverActive(ctx);
        boolean wifiIdle = false;
        // Self-excluded UID pools always store wantProtected=false so System-Wide VPN never invalidates them!
        boolean refreshed = false;
        int cellularBudgetUsed = cellularNetwork ? currentHotPoolTotalCount() : 0;
        int[] mainTargets = wifiIdle ? new int[]{primaryMainDcId} : HOT_MAIN_TARGET_DCS;
        for (int dc : mainTargets) {
            if (cellularNetwork && cellularBudgetUsed >= CELLULAR_HOT_POOL_MAX_TOTAL) break;
            int normDc = dc;
            boolean media = false;
            if (HOT_MAIN_POOL.needsForegroundRefresh(normDc, media, false, now)) {
                replenishPrewarmedAsync(normDc, media, 1);
                refreshed = true;
                if (cellularNetwork) cellularBudgetUsed++;
            }
        }
        int[] mediaTargets = cellularNetwork
                ? HOT_CELLULAR_MEDIA_TARGET_DCS
                : (wifiIdle ? new int[]{-lastActiveMediaNormDc} : HOT_MEDIA_TARGET_DCS);
        for (int signedDc : mediaTargets) {
            if (cellularNetwork && cellularBudgetUsed >= CELLULAR_HOT_POOL_MAX_TOTAL) break;
            int normDc = Math.abs(signedDc);
            boolean media = true;
            if (HOT_MEDIA_POOL.needsForegroundRefresh(normDc, media, false, now)) {
                replenishPrewarmedAsync(normDc, media, 1);
                refreshed = true;
                if (cellularNetwork) cellularBudgetUsed++;
            }
        }
        if (cellularNetwork && !smartOrUltra && cellularBudgetUsed < CELLULAR_HOT_POOL_MAX_TOTAL) {
            for (int secDc : new int[]{1, 3, 5}) {
                if (cellularBudgetUsed >= CELLULAR_HOT_POOL_MAX_TOTAL) break;
                if (isSecondaryBucketTouched(secDc, true)
                        && HOT_MEDIA_POOL.needsForegroundRefresh(secDc, true, false, now)) {
                    replenishPrewarmedAsync(secDc, true, 1);
                    refreshed = true;
                    cellularBudgetUsed++;
                }
            }
        }
        if (refreshed && cellularNetwork) {
            lastCellularPrewarmRefreshAtMs = now;
        }
    }

    public static boolean hasPrewarmed(int dcId, boolean media) {
        int norm = Obfuscated2FrameSplitter.normalizeDcId(dcId);
        if (norm < 1 || norm > 5) return false;
        long now = poolNowMs();
        PrewarmedWsPool hot = media ? HOT_MEDIA_POOL : HOT_MAIN_POOL;
        if (hot.hasUsable(norm, media, false, true, now)) return true;
        boolean wantProtected = ColgramDpiBypass.activeSystemDpiVpn() != null;
        return PREWARMED_POOL.hasUsable(norm, media, wantProtected, true, now);
    }

    static boolean hasPrewarmed(int dcId, boolean media, boolean wantProtected) {
        return hasPrewarmed(dcId, media, wantProtected, false);
    }

    static boolean hasPrewarmed(int dcId, boolean media, boolean wantProtected,
                                boolean allowUnprotectedFallback) {
        int norm = Obfuscated2FrameSplitter.normalizeDcId(dcId);
        if (norm < 1 || norm > 5) return false;
        long now = poolNowMs();
        PrewarmedWsPool hot = media ? HOT_MEDIA_POOL : HOT_MAIN_POOL;
        if (hot.hasUsable(norm, media, wantProtected, allowUnprotectedFallback, now)) {
            return true;
        }
        return PREWARMED_POOL.hasUsable(norm, media, wantProtected, allowUnprotectedFallback, now);
    }

    public static WsSession takePrewarmed(int normDc, boolean media) {
        return takePrewarmed(normDc, media, false, true);
    }

    static WsSession takePrewarmed(int normDc, boolean media, boolean wantProtected) {
        WsSession hit = takePrewarmed(normDc, media, wantProtected, false);
        if (hit != null) {
            hit.fromPrewarm = true;
        }
        return hit;
    }

    static WsSession takePrewarmed(int normDc, boolean media, boolean wantProtected,
                                   boolean allowUnprotectedFallback) {
        int norm = Obfuscated2FrameSplitter.normalizeDcId(normDc);
        if (norm < 1 || norm > 5) return null;
        if (!media) {
            primaryMainDcId = norm;
        } else {
            lastActiveMediaNormDc = norm;
        }
        long now = poolNowMs();
        PrewarmedWsPool hot = media ? HOT_MEDIA_POOL : HOT_MAIN_POOL;
        WsSession hit = hot.take(norm, media, wantProtected, allowUnprotectedFallback, now);
        if (hit == null) {
            hit = PREWARMED_POOL.take(norm, media, wantProtected, allowUnprotectedFallback, now);
        }
        if (hit != null) {
            hit.fromPrewarm = true;
            Socket raw = hit.rawSocket != null ? hit.rawSocket : hit.socket;
            if (raw instanceof ColgramNativeDesync.NativeSocket) {
                applyAdaptiveWsKeepalive((ColgramNativeDesync.NativeSocket) raw, !media);
            } else if (raw != null && !(raw instanceof SSLSocket)) {
                applyAdaptiveWsKeepaliveToSocket(raw, !media);
            }
            if (isForegroundActiveForPrewarm()
                    && isScreenInteractiveSafe(ColgramDpiBypass.resolveAppContext())
                    && hotPoolCapFor(norm, media, cellularNetwork) > 0) {
                replenishHotPoolAsync(norm, media, 1);
            }
        }
        return hit;
    }

    public static int drainPrewarmedPool() {
        return HOT_MAIN_POOL.clearAll() + HOT_MEDIA_POOL.clearAll()
                + PREWARMED_POOL.clearAll() + L3_HOT_POOL.clearAll()
                + drainMasqueDirectPool();
    }

    public static void evictPrewarmedBucket(int dcId) {
        int b = dcBucket(dcId);
        HOT_MAIN_POOL.clearBucket(b);
        HOT_MEDIA_POOL.clearBucket(b);
        PREWARMED_POOL.clearBucket(b);
        L3_HOT_POOL.clearBucket(b);
    }

    /** Pops a live, non-expired (&lt;= 35s TTL) L3/MASQUE hot WSS socket in 0ms and replenishes asynchronously. */
    public static WsSession takeL3HotPrewarmed(int signedDcId, int masquePort) {
        return takeL3HotPrewarmedAt(signedDcId, masquePort, poolNowMs(), true);
    }

    static WsSession takeL3HotPrewarmedAt(int signedDcId, int masquePort, long nowMs, boolean triggerReplenish) {
        int norm = Obfuscated2FrameSplitter.normalizeDcId(signedDcId);
        if (norm < 1 || norm > 5 || masquePort <= 0) return null;
        int wireDc = Obfuscated2FrameSplitter.isMediaDcId(signedDcId) ? -norm : norm;
        if (wireDc > 0) {
            primaryMainDcId = norm;
        } else if (wireDc == -2 || wireDc == -4) {
            lastActiveL3MediaSignedDc = wireDc;
        }
        WsSession hit = L3_HOT_POOL.take(wireDc, masquePort, nowMs);
        if (hit != null) {
            hit.fromPrewarm = true;
            if (triggerReplenish) {
                replenishL3HotPoolAsync(wireDc, masquePort);
            }
        }
        return hit;
    }

    static boolean shouldPrewarmL3WssOverRelay(int relayPort, boolean isLocalMasqueBridge) {
        if (relayPort <= 0) return false;
        return !isLocalMasqueBridge;
    }

    /** Asynchronously dials &amp; caches 1 hot WSS socket over an L3 relay (skipped for LocalMasqueH2Bridge direct MTProto). */
    public static void replenishL3HotPoolAsync(int signedDcId, int masquePort) {
        int norm = Obfuscated2FrameSplitter.normalizeDcId(signedDcId);
        if (norm < 1 || norm > 5 || masquePort <= 0) return;
        final int wireDc = Obfuscated2FrameSplitter.isMediaDcId(signedDcId) ? -norm : norm;
        if (L3HotWsPool.capForSignedDc(wireDc) <= 0) return;
        if (!prewarmEnabled || ColgramProxyManager.isNetworkOffline()) return;
        if (ColgramDpiBypass.wasExplicitlyStopped() || ColgramDpiBypass.isOverlayVpnActive()) return;
        if (l3HotDialerForTest == null) {
            boolean isActiveMasque = ColgramWarpMasqueTunnel.isLocalSocksBridgeActive()
                    && ColgramWarpMasqueTunnel.activeLocalSocksPort() == masquePort;
            if (isActiveMasque && !shouldPrewarmL3WssOverRelay(masquePort,
                    !ColgramDpiBypass.shouldPreferWssOverL3Relay(true, null))) {
                return;
            }
            if (!ColgramDpiBypass.isStrictL3WhitelistDetected()
                    || !ColgramWarpMasqueTunnel.isLocalSocksBridgeActive()
                    || !isLocalMasqueBridgeUsable()
                    || ColgramWarpMasqueTunnel.activeLocalSocksPort() != masquePort) {
                return;
            }
            android.content.Context ctx = ColgramDpiBypass.resolveAppContext();
            if (ColgramTrafficSaver.isStrictDataSaverActive(ctx)
                    || (ctx != null && (!ColgramPowerGuard.isScreenInteractive(ctx)
                            || ColgramPowerGuard.isThermalThrottled(ctx)))
                    || !isForegroundActiveForPrewarm()) {
                return;
            }
            boolean smartOrUltra = ColgramTrafficSaver.isSmartOrUltraSaverActive(ctx);
            if (cellularNetwork && smartOrUltra) {
                if (wireDc < 0 || norm != primaryMainDcId) {
                    return;
                }
            }
        }
        final int bucket = dcBucket(wireDc);
        final long now = poolNowMs();
        if (!L3_HOT_POOL.needsRefresh(wireDc, masquePort, now)) return;
        if (!L3_HOT_POOL.inFlight.compareAndSet(bucket, 0, 1)) return;
        final long gen = L3_HOT_POOL.currentGeneration();
        try {
            L3_PREWARM_POOL.execute(() -> {
                WsSession sess = null;
                try {
                    if (gen != L3_HOT_POOL.currentGeneration()
                            || ColgramDpiBypass.wasExplicitlyStopped()
                            || ColgramProxyManager.isNetworkOffline()) {
                        return;
                    }
                    java.util.function.BiFunction<Integer, Integer, WsSession> testDialer = l3HotDialerForTest;
                    if (testDialer != null) {
                        sess = testDialer.apply(wireDc, masquePort);
                    } else {
                        if (!ColgramDpiBypass.isStrictL3WhitelistDetected()
                                || ColgramWarpMasqueTunnel.activeLocalSocksPort() != masquePort
                                || !isLocalMasqueBridgeUsable()) {
                            return;
                        }
                        sess = dialSingleL3HotOverMasque(wireDc, masquePort);
                    }
                    if (sess != null) {
                        long createdAt = poolNowMs();
                        if (gen == L3_HOT_POOL.currentGeneration()
                                && !ColgramDpiBypass.wasExplicitlyStopped()
                                && L3_HOT_POOL.offer(
                                        new L3HotEntry(sess, createdAt, gen, masquePort, wireDc, bucket),
                                        createdAt)) {
                            sess = null;
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (sess != null) sess.close();
                    L3_HOT_POOL.inFlight.set(bucket, 0);
                }
            });
        } catch (Throwable rejected) {
            L3_HOT_POOL.inFlight.set(bucket, 0);
        }
    }

    /** Proactively prewarms L3 WSS buckets ONLY for non-MASQUE relays; redirects LocalMasqueH2Bridge to direct MTProto pre-connect. */
    public static void prewarmL3HotBucketsAsync(int masquePort) {
        if (masquePort <= 0) return;
        if (l3HotDialerForTest == null
                && !ColgramDpiBypass.shouldPreferWssOverL3Relay(true, null)) {
            drainMasqueDirectPool();
            return;
        }
        android.content.Context ctx = ColgramDpiBypass.resolveAppContext();
        if (cellularNetwork && ColgramTrafficSaver.isStrictDataSaverActive(ctx)) {
            return;
        }
        for (int dc : HOT_MAIN_TARGET_DCS) {
            replenishL3HotPoolAsync(dc, masquePort);
        }
        int mediaTarget = (lastActiveL3MediaSignedDc == -4) ? -4 : -2;
        replenishL3HotPoolAsync(mediaTarget, masquePort);
        if (!cellularNetwork || !ColgramTrafficSaver.isSmartOrUltraSaverActive(ctx)) {
            replenishL3HotPoolAsync(mediaTarget == -4 ? -2 : -4, masquePort);
        }
    }

    /** Foreground watchdog maintenance for L3 relay pools: direct-MTProto pre-connect over MASQUE, WSS L3_HOT_POOL only when needed. */
    public static void maintainL3HotPrewarmIfNeeded(android.content.Context ctx) {
        if (!prewarmEnabled || !isForegroundActiveForPrewarm()) return;
        if (ColgramProxyManager.isNetworkOffline()) return;
        if (ColgramDpiBypass.wasExplicitlyStopped()
                || ColgramDpiBypass.isOverlayVpnActive()
                || !ColgramDpiBypass.isStrictL3WhitelistDetected()) {
            L3_HOT_POOL.clearAll();
            drainMasqueDirectPool();
            return;
        }
        int masquePort = ColgramWarpMasqueTunnel.activeLocalSocksPort();
        long now = poolNowMs();
        L3_HOT_POOL.evictExpired(masquePort, now);
        evictExpiredMasqueDirect(masquePort, now);
        if (masquePort <= 0 || !isLocalMasqueBridgeUsable()) return;
        if (ctx != null && (!ColgramPowerGuard.isScreenInteractive(ctx)
                || ColgramPowerGuard.isThermalThrottled(ctx)
                || ColgramPowerGuard.shouldThrottle(ctx))) {
            return;
        }
        if (ColgramTrafficSaver.isStrictDataSaverActive(ctx)) return;
        // CG64.4: Stop periodic 24s L3_HOT_POOL_REFRESH_MS prewarm churn when idle (>10s no user RX).
        if (!ColgramDpiBypass.hasRecentRxWithin(HOT_POOL_ACTIVE_RX_WINDOW_MS)) {
            return;
        }
        if (l3HotDialerForTest == null && !ColgramDpiBypass.shouldPreferWssOverL3Relay(true, null)) {
            L3_HOT_POOL.clearAll();
            drainMasqueDirectPool();
            return;
        }
        prewarmL3HotBucketsAsync(masquePort);
    }

    // ----------------------------------------------------------------------------------
    // CG41 P0-2C: Raw unauthenticated MTProto TCP pre-connect over LocalMasqueH2Bridge is
    // DISABLED because Telegram FINs idle unauth raw TCP sockets (~10-15s), and available()==0
    // cannot detect remote FIN — handing out stale sockets caused silent EOF -> penalizeL3Relay
    // -> recycleCarrier death spirals. Fresh raw SYN over an already-open H2 carrier takes ~60-120ms.
    // ----------------------------------------------------------------------------------
    static final boolean MASQUE_DIRECT_PRECONNECT_ENABLED = false;
    static final long MASQUE_DIRECT_PRECONNECT_TTL_MS = 0L;
    static final long MASQUE_DIRECT_PRECONNECT_REFRESH_MS = 0L;
    static final int MASQUE_DIRECT_POOL_MAX_ENTRIES = 0;
    static final String[] MASQUE_DIRECT_PRECONNECT_TARGETS = {
            "149.154.167.51", "149.154.167.91"
    };

    private static final class MasqueDirectEntry {
        final Socket socket;
        final long createdAtMs;
        final long generation;
        final int masquePort;
        final String key;

        MasqueDirectEntry(Socket socket, long createdAtMs, long generation, int masquePort, String key) {
            this.socket = socket;
            this.createdAtMs = createdAtMs;
            this.generation = generation;
            this.masquePort = masquePort;
            this.key = key;
        }
    }

    private static final ConcurrentHashMap<String, MasqueDirectEntry> MASQUE_DIRECT_POOL =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Boolean> MASQUE_DIRECT_IN_FLIGHT =
            new ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicLong masqueDirectGeneration =
            new java.util.concurrent.atomic.AtomicLong(1L);
    private static volatile java.util.function.BiFunction<String, Integer, Socket> masqueDirectDialerForTest = null;

    static boolean isMasqueDirectSocketHealthy(Socket sock) {
        if (sock == null || sock.isClosed() || !sock.isConnected()
                || sock.isInputShutdown() || sock.isOutputShutdown()) {
            return false;
        }
        try {
            return sock.getInputStream().available() == 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String masqueDirectKey(String host, int port) {
        return host + ":" + port;
    }

    private static void closeSocketQuietly(Socket sock) {
        if (sock != null) {
            try { sock.close(); } catch (Throwable ignored) {}
        }
    }

    public static int drainMasqueDirectPool() {
        masqueDirectGeneration.incrementAndGet();
        int closed = 0;
        for (String key : MASQUE_DIRECT_POOL.keySet()) {
            MasqueDirectEntry e = MASQUE_DIRECT_POOL.remove(key);
            if (e != null) {
                closeSocketQuietly(e.socket);
                closed++;
            }
        }
        MASQUE_DIRECT_IN_FLIGHT.clear();
        return closed;
    }

    private static void evictExpiredMasqueDirect(int activeMasquePort, long nowMs) {
        for (Map.Entry<String, MasqueDirectEntry> it : MASQUE_DIRECT_POOL.entrySet()) {
            MasqueDirectEntry e = it.getValue();
            if (e == null || e.masquePort != activeMasquePort
                    || nowMs < e.createdAtMs
                    || (nowMs - e.createdAtMs) > MASQUE_DIRECT_PRECONNECT_TTL_MS
                    || !isMasqueDirectSocketHealthy(e.socket)) {
                if (MASQUE_DIRECT_POOL.remove(it.getKey(), e) && e != null) {
                    closeSocketQuietly(e.socket);
                }
            }
        }
    }

    /** Pops a live pre-connected direct-MTProto TCP socket through LocalMasqueH2Bridge in 0ms. */
    public static Socket takeMasqueDirectMtprotoPrewarmed(String targetHost, int targetPort, int masquePort) {
        return takeMasqueDirectMtprotoPrewarmedAt(
                targetHost, targetPort, masquePort, poolNowMs(), true);
    }

    static Socket takeMasqueDirectMtprotoPrewarmedAt(String targetHost, int targetPort, int masquePort,
                                                     long nowMs, boolean triggerReplenish) {
        if (!MASQUE_DIRECT_PRECONNECT_ENABLED) {
            if (targetHost != null && !targetHost.isEmpty() && targetPort > 0) {
                MasqueDirectEntry stale = MASQUE_DIRECT_POOL.remove(masqueDirectKey(targetHost, targetPort));
                if (stale != null) closeSocketQuietly(stale.socket);
            }
            return null;
        }
        if (targetHost == null || targetHost.isEmpty() || targetPort <= 0 || masquePort <= 0) return null;
        String key = masqueDirectKey(targetHost, targetPort);
        MasqueDirectEntry entry = MASQUE_DIRECT_POOL.remove(key);
        if (entry == null) return null;
        boolean valid = entry.masquePort == masquePort
                && entry.generation == masqueDirectGeneration.get()
                && nowMs >= entry.createdAtMs
                && (nowMs - entry.createdAtMs) <= MASQUE_DIRECT_PRECONNECT_TTL_MS
                && isMasqueDirectSocketHealthy(entry.socket);
        if (!valid) {
            closeSocketQuietly(entry.socket);
            return null;
        }
        if (triggerReplenish) {
            replenishMasqueDirectMtprotoAsync(targetHost, targetPort, masquePort);
        }
        return entry.socket;
    }

    public static void prewarmMasqueDirectMtprotoAsync(int masquePort) {
        if (!MASQUE_DIRECT_PRECONNECT_ENABLED || masquePort <= 0) {
            drainMasqueDirectPool();
            return;
        }
        for (String ip : MASQUE_DIRECT_PRECONNECT_TARGETS) {
            replenishMasqueDirectMtprotoAsync(ip, 443, masquePort);
        }
    }

    public static void replenishMasqueDirectMtprotoAsync(String targetHost, int targetPort, int masquePort) {
        if (!MASQUE_DIRECT_PRECONNECT_ENABLED) return;
        if (targetHost == null || targetHost.isEmpty() || targetPort <= 0 || masquePort <= 0) return;
        if (!prewarmEnabled || ColgramProxyManager.isNetworkOffline()) return;
        if (ColgramDpiBypass.wasExplicitlyStopped() || ColgramDpiBypass.isOverlayVpnActive()) return;
        if (masqueDirectDialerForTest == null) {
            if (!ColgramDpiBypass.isStrictL3WhitelistDetected()
                    || !ColgramWarpMasqueTunnel.isLocalSocksBridgeActive()
                    || !isLocalMasqueBridgeUsable()
                    || ColgramWarpMasqueTunnel.activeLocalSocksPort() != masquePort) {
                return;
            }
            android.content.Context ctx = ColgramDpiBypass.resolveAppContext();
            if (ColgramTrafficSaver.isStrictDataSaverActive(ctx)
                    || (ctx != null && (!ColgramPowerGuard.isScreenInteractive(ctx)
                            || ColgramPowerGuard.isThermalThrottled(ctx)))
                    || !isForegroundActiveForPrewarm()) {
                return;
            }
        }
        final String key = masqueDirectKey(targetHost, targetPort);
        final long now = poolNowMs();
        MasqueDirectEntry existing = MASQUE_DIRECT_POOL.get(key);
        if (existing != null && existing.masquePort == masquePort
                && now >= existing.createdAtMs
                && (now - existing.createdAtMs) < MASQUE_DIRECT_PRECONNECT_REFRESH_MS
                && isMasqueDirectSocketHealthy(existing.socket)) {
            return;
        }
        if (MASQUE_DIRECT_POOL.size() >= MASQUE_DIRECT_POOL_MAX_ENTRIES && existing == null) {
            return;
        }
        if (MASQUE_DIRECT_IN_FLIGHT.putIfAbsent(key, Boolean.TRUE) != null) return;
        final long gen = masqueDirectGeneration.get();
        try {
            L3_PREWARM_POOL.execute(() -> {
                Socket sock = null;
                try {
                    if (gen != masqueDirectGeneration.get()
                            || ColgramDpiBypass.wasExplicitlyStopped()
                            || ColgramProxyManager.isNetworkOffline()) {
                        return;
                    }
                    java.util.function.BiFunction<String, Integer, Socket> testDialer = masqueDirectDialerForTest;
                    if (testDialer != null) {
                        sock = testDialer.apply(key, masquePort);
                    } else {
                        if (!ColgramDpiBypass.isStrictL3WhitelistDetected()
                                || ColgramWarpMasqueTunnel.activeLocalSocksPort() != masquePort
                                || !isLocalMasqueBridgeUsable()) {
                            return;
                        }
                        sock = dialSingleDirectMtprotoOverMasque(targetHost, targetPort, masquePort);
                    }
                    if (sock != null && isMasqueDirectSocketHealthy(sock)
                            && gen == masqueDirectGeneration.get()
                            && !ColgramDpiBypass.wasExplicitlyStopped()) {
                        MasqueDirectEntry prev = MASQUE_DIRECT_POOL.put(
                                key, new MasqueDirectEntry(sock, poolNowMs(), gen, masquePort, key));
                        if (prev != null) closeSocketQuietly(prev.socket);
                        sock = null;
                    }
                } catch (Throwable ignored) {
                } finally {
                    closeSocketQuietly(sock);
                    MASQUE_DIRECT_IN_FLIGHT.remove(key);
                }
            });
        } catch (Throwable rejected) {
            MASQUE_DIRECT_IN_FLIGHT.remove(key);
        }
    }

    private static Socket dialSingleDirectMtprotoOverMasque(String targetHost, int targetPort, int masquePort) {
        Socket sock = null;
        try {
            sock = new Socket(java.net.Proxy.NO_PROXY);
            sock.setTcpNoDelay(true);
            sock.connect(new InetSocketAddress("127.0.0.1", masquePort), 1_500);
            sock.setSoTimeout(3_000);
            if (!ColgramSocks5Codec.requestConnectHost(
                    sock.getOutputStream(), sock.getInputStream(), targetHost, targetPort, null, null)) {
                closeSocketQuietly(sock);
                return null;
            }
            sock.setSoTimeout(0);
            Socket ready = sock;
            sock = null;
            return ready;
        } catch (Throwable ignored) {
            return null;
        } finally {
            closeSocketQuietly(sock);
        }
    }

    static boolean offerMasqueDirectForTest(String targetHost, int targetPort, int masquePort,
                                            Socket sock, long createdAtMs) {
        if (targetHost == null || targetHost.isEmpty() || targetPort <= 0 || masquePort <= 0 || sock == null) {
            return false;
        }
        String key = masqueDirectKey(targetHost, targetPort);
        long gen = masqueDirectGeneration.get();
        MasqueDirectEntry prev = MASQUE_DIRECT_POOL.put(
                key, new MasqueDirectEntry(sock, createdAtMs, gen, masquePort, key));
        if (prev != null) closeSocketQuietly(prev.socket);
        return true;
    }

    static void setMasqueDirectDialerForTest(java.util.function.BiFunction<String, Integer, Socket> dialer) {
        masqueDirectDialerForTest = dialer;
    }

    static int masqueDirectPoolSizeForTest() {
        return MASQUE_DIRECT_POOL.size();
    }

    public static int drainL3HotPool() {
        return L3_HOT_POOL.clearAll();
    }

    public static void evictL3HotBucket(int signedDcId) {
        L3_HOT_POOL.clearBucket(dcBucket(signedDcId));
    }

    static boolean offerL3HotForTest(int signedDcId, int masquePort, WsSession session, long createdAtMs) {
        int norm = Obfuscated2FrameSplitter.normalizeDcId(signedDcId);
        if (norm < 1 || norm > 5) return false;
        int wireDc = Obfuscated2FrameSplitter.isMediaDcId(signedDcId) ? -norm : norm;
        int bucket = dcBucket(wireDc);
        long gen = L3_HOT_POOL.currentGeneration();
        return L3_HOT_POOL.offer(new L3HotEntry(session, createdAtMs, gen, masquePort, wireDc, bucket), createdAtMs);
    }

    static void setL3HotDialerForTest(java.util.function.BiFunction<Integer, Integer, WsSession> dialer) {
        l3HotDialerForTest = dialer;
    }

    static int l3HotPoolSizeForTest() {
        return L3_HOT_POOL.totalSize();
    }

    private static WsSession dialSingleL3HotOverMasque(int wireDc, int masquePort) {
        String wssHost = primaryWssHostForSignedDc(wireDc);
        String label = "127.0.0.1:" + masquePort;
        Socket sock = null;
        try {
            sock = new Socket(java.net.Proxy.NO_PROXY);
            sock.setTcpNoDelay(true);
            sock.connect(new InetSocketAddress("127.0.0.1", masquePort), 1_500);
            sock.setSoTimeout(3_500);
            if (!ColgramSocks5Codec.requestConnectHost(
                    sock.getOutputStream(), sock.getInputStream(), wssHost, 443, null, null)) {
                try { sock.close(); } catch (Throwable ignored) {}
                return null;
            }
            WsSession sess = dialViaRelaySocket(sock, wireDc, wssHost, label);
            if (sess != null) {
                sock = null;
                return sess;
            }
        } catch (Throwable ignored) {
        } finally {
            if (sock != null) {
                try { sock.close(); } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    static volatile java.util.function.IntFunction<WsSession> hotPrewarmMainDialerForTest = null;

    static void setHotPrewarmMainDialerForTest(java.util.function.IntFunction<WsSession> dialer) {
        hotPrewarmMainDialerForTest = dialer;
    }

    /**
     * Parallel race-prewarm for Main-DCs (DC2 + DC4) BEFORE kicking tgnet on network switch,
     * foreground resume, or manual reconnect so tgnet immediately checks out a 0ms pre-upgraded
     * TLS 1.3 WSS socket instead of triggering a cold dial storm.
     *
     * @param maxWaitMs bounded blocking wait (clamped to [40..600] ms); returns early as soon as
     *                  both DC2 and DC4 have hot sockets ready (or primary DC2 is ready plus a
     *                  short grace for DC4).
     * @return number of target Main-DCs (0..2) ready in {@code HOT_MAIN_POOL} upon return.
     */
    public static int racePrewarmMainDcsBlocking(long maxWaitMs) {
        if (!prewarmEnabled || ColgramProxyManager.isNetworkOffline()) return 0;
        if (ColgramDpiBypass.wasExplicitlyStopped()
                || ColgramDpiBypass.isOverlayVpnActive()
                || ColgramDpiBypass.isStrictL3WhitelistDetected()) {
            return 0;
        }
        final long startMs = poolNowMs();
        final long clampedWaitMs = Math.max(40L, Math.min(maxWaitMs, 600L));
        HOT_MAIN_POOL.evictExpired(startMs);
        int alreadyReady = 0;
        boolean needDc2 = !HOT_MAIN_POOL.hasUsable(2, false, false, true, startMs);
        boolean needDc4 = !HOT_MAIN_POOL.hasUsable(4, false, false, true, startMs);
        if (!needDc2) alreadyReady++;
        if (!needDc4) alreadyReady++;
        if (alreadyReady == 2) {
            if (hotPrewarmMainDialerForTest == null) {
                scheduleSecondaryPrewarmStaggered();
            }
            return alreadyReady;
        }

        final long gen = HOT_MAIN_POOL.currentGeneration();
        final int[] missing = (needDc2 && needDc4)
                ? new int[]{2, 4}
                : (needDc2 ? new int[]{2} : new int[]{4});
        final CountDownLatch allDone = new CountDownLatch(missing.length);
        final CountDownLatch dc2Ready = new CountDownLatch(needDc2 ? 1 : 0);
        final java.util.function.IntFunction<WsSession> testDialer = hotPrewarmMainDialerForTest;

        for (final int normDc : missing) {
            final int bucket = bucketFor(normDc, false);
            if (testDialer == null && poolNowMs() < cooldownUntilByDc.get(bucket)) {
                allDone.countDown();
                if (normDc == 2) dc2Ready.countDown();
                continue;
            }
            final Runnable raceTask = () -> {
                WsSession session = null;
                try {
                    if (gen != HOT_MAIN_POOL.currentGeneration()
                            || ColgramDpiBypass.wasExplicitlyStopped()
                            || ColgramDpiBypass.isOverlayVpnActive()
                            || ColgramDpiBypass.isStrictL3WhitelistDetected()) {
                        return;
                    }
                    if (testDialer != null) {
                        session = testDialer.apply(normDc);
                    } else if (dialSlotsByDc[bucket].tryAcquire()) {
                        try {
                            long deadlineMs = poolNowMs() + Math.min(1800L, maxDialWallMs());
                            session = dialFreshInternal(normDc, false, null, null, deadlineMs, true, true);
                        } finally {
                            dialSlotsByDc[bucket].release();
                        }
                    }
                    if (session != null) {
                        if (gen == HOT_MAIN_POOL.currentGeneration()
                                && !ColgramDpiBypass.wasExplicitlyStopped()
                                && HOT_MAIN_POOL.offer(
                                        new PrewarmedEntry(session, poolNowMs(), gen, false, bucket),
                                        poolNowMs())) {
                            session = null;
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (session != null) session.close();
                    if (normDc == 2) dc2Ready.countDown();
                    allDone.countDown();
                }
            };
            try {
                PREWARM_MAIN_POOL.execute(raceTask);
            } catch (Throwable rejected) {
                try {
                    RACE_POOL.execute(raceTask);
                } catch (Throwable fallbackRejected) {
                    if (normDc == 2) dc2Ready.countDown();
                    allDone.countDown();
                }
            }
        }
        // Stagger secondary/media prewarms (250-500ms step) instead of blasting them at 0ms.
        if (testDialer == null) {
            scheduleSecondaryPrewarmStaggered();
        }
        try {
            if (!allDone.await(clampedWaitMs, TimeUnit.MILLISECONDS)) {
                // If DC2 already landed during wait, we do not wait longer; otherwise return immediately.
                dc2Ready.await(0L, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        long endMs = poolNowMs();
        int ready = 0;
        if (HOT_MAIN_POOL.hasUsable(2, false, false, true, endMs)) ready++;
        if (HOT_MAIN_POOL.hasUsable(4, false, false, true, endMs)) ready++;
        return ready;
    }

    private static int currentHotPoolTotalCount() {
        int total = 0;
        for (int dc = 1; dc <= 5; dc++) {
            int mainBucket = bucketFor(dc, false);
            int mediaBucket = bucketFor(dc, true);
            total += HOT_MAIN_POOL.size(mainBucket) + HOT_MAIN_POOL.inFlight.get(mainBucket);
            total += HOT_MEDIA_POOL.size(mediaBucket) + HOT_MEDIA_POOL.inFlight.get(mediaBucket);
        }
        return total;
    }

    static boolean isPrewarmVerifiedForTest() {
        return prewarmVerified;
    }

    static int[] coldPrewarmTargetOrder(int primaryDc) {
        int norm = Obfuscated2FrameSplitter.normalizeDcId(primaryDc);
        if (norm < 1 || norm > 5) norm = 2;
        return new int[]{norm, -norm};
    }

    static int[] secondaryPrewarmOrder(boolean cellular) {
        return cellular ? new int[]{4, 1, 3, 5, -4} : new int[]{4, 1, 3, 5, -4, -5, -1, -3};
    }

    private static void scheduleSecondaryPrewarmStaggered() {
        android.content.Context ctx = ColgramDpiBypass.resolveAppContext();
        if (!prewarmEnabled || !isForegroundActiveForPrewarm() || !isScreenInteractiveSafe(ctx)) return;
        if (!secondaryPrewarmScheduled.compareAndSet(false, true)) return;
        int primaryDc = primaryMainDcId;
        if (primaryDc < 1 || primaryDc > 5) primaryDc = 2;
        final long startGen = HOT_MAIN_POOL.currentGeneration();
        int step = 0;
        for (int signedDc : secondaryPrewarmOrder(cellularNetwork)) {
            final boolean media = signedDc < 0;
            final int normDc = Math.abs(signedDc);
            if (normDc == primaryDc && !media) continue;
            final int cap = hotPoolCapFor(normDc, media, cellularNetwork);
            if (cap <= 0) continue;
            if (cellularNetwork && currentHotPoolTotalCount() >= CELLULAR_HOT_POOL_MAX_TOTAL) break;
            final long delayMs = (++step) * SECONDARY_PREWARM_STEP_MS;
            try {
                SECONDARY_PREWARM_SCHEDULER.schedule(() -> {
                    if (!prewarmEnabled || !isForegroundActiveForPrewarm()
                            || !isScreenInteractiveSafe(ColgramDpiBypass.resolveAppContext())) return;
                    if (startGen != HOT_MAIN_POOL.currentGeneration()) return;
                    if (ColgramDpiBypass.wasExplicitlyStopped()
                            || ColgramDpiBypass.isOverlayVpnActive()
                            || ColgramDpiBypass.isStrictL3WhitelistDetected()) {
                        return;
                    }
                    if (cellularNetwork && currentHotPoolTotalCount() >= CELLULAR_HOT_POOL_MAX_TOTAL) return;
                    replenishHotPoolAsync(normDc, media, 1);
                }, delayMs, TimeUnit.MILLISECONDS);
            } catch (Throwable rejected) {
                break;
            }
        }
    }

    private static void prewarmDefaultBucketsAsync() {
        if (!prewarmEnabled || !isForegroundActiveForPrewarm()) return;
        android.content.Context ctx = ColgramDpiBypass.resolveAppContext();
        if (ColgramTrafficSaver.isStrictDataSaverActive(ctx)
                || (ctx != null && ColgramPowerGuard.isThermalThrottled(ctx))) {
            return;
        }
        // Cold start / network switch: warm strictly primary DC2 Main + DC2 Media (-2) FIRST using
        // single-mode winner cache fast path. Secondary DCs stagger only after DC2 verifies.
        if (!prewarmVerified && !workedOnNetwork) {
            for (int signedDc : coldPrewarmTargetOrder(primaryMainDcId)) {
                boolean media = signedDc < 0;
                int normDc = Math.abs(signedDc);
                if (hotPoolCapFor(normDc, media, cellularNetwork) > 0) {
                    replenishHotPoolAsync(normDc, media, 1);
                }
            }
            return;
        }
        scheduleSecondaryPrewarmStaggered();
    }

    private static void replenishHotPoolAsync(final int normDc, final boolean media, final int maxToSpawn) {
        replenishHotPoolAsync(normDc, media, maxToSpawn, false);
    }

    private static void replenishHotPoolAsync(final int normDc, final boolean media, final int maxToSpawn,
                                              final boolean allowScreenOnWake) {
        if (!prewarmEnabled || (!allowScreenOnWake && (!isForegroundActiveForPrewarm()
                || !isScreenInteractiveSafe(ColgramDpiBypass.resolveAppContext())))
                || normDc < 1 || normDc > 5) return;
        if (ColgramDpiBypass.wasExplicitlyStopped()
                || ColgramDpiBypass.isOverlayVpnActive()
                || ColgramDpiBypass.isStrictL3WhitelistDetected()) {
            return;
        }
        if (cellularNetwork && !(normDc == primaryMainDcId && !media)
                && currentHotPoolTotalCount() >= CELLULAR_HOT_POOL_MAX_TOTAL) {
            return;
        }
        final int bucket = bucketFor(normDc, media);
        if (poolNowMs() < cooldownUntilByDc.get(bucket)) return;
        final PrewarmedWsPool targetPool = media ? HOT_MEDIA_POOL : HOT_MAIN_POOL;
        final ExecutorService targetExec = media ? PREWARM_MEDIA_POOL : PREWARM_MAIN_POOL;
        final boolean wantProtected = false;
        final long now = poolNowMs();
        targetPool.evictExpired(now);
        final int capForBucket = hotPoolCapFor(normDc, media, cellularNetwork);
        int current = targetPool.size(bucket);
        int pending = targetPool.inFlight.get(bucket);
        int freeSlots = capForBucket - (current + pending);
        int deficit = Math.min(Math.max(1, maxToSpawn), freeSlots);
        if (deficit <= 0) return;
        if (cellularNetwork) {
            int budgetLeft = CELLULAR_HOT_POOL_MAX_TOTAL - currentHotPoolTotalCount();
            if (budgetLeft <= 0) return;
            deficit = Math.min(deficit, budgetLeft);
        }

        final long gen = targetPool.currentGeneration();
        for (int i = 0; i < deficit; i++) {
            if (targetPool.inFlight.incrementAndGet(bucket) > capForBucket) {
                targetPool.inFlight.decrementAndGet(bucket);
                break;
            }
            try {
                targetExec.execute(() -> {
                    WsSession session = null;
                    try {
                        if (gen != targetPool.currentGeneration()
                                || ColgramDpiBypass.wasExplicitlyStopped()
                                || ColgramDpiBypass.isOverlayVpnActive()
                                || ColgramDpiBypass.isStrictL3WhitelistDetected()) {
                            return;
                        }
                        if (!dialSlotsByDc[bucket].tryAcquire()) {
                            return;
                        }
                        try {
                            long deadlineMs = poolNowMs() + Math.min(2000L, maxDialWallMs());
                            session = dialFreshInternal(normDc, media, null, null, deadlineMs, true, true, null);
                        } finally {
                            dialSlotsByDc[bucket].release();
                        }
                        if (session != null) {
                            prewarmVerified = true;
                            long createdNow = poolNowMs();
                            if (gen == targetPool.currentGeneration()
                                    && !ColgramDpiBypass.wasExplicitlyStopped()
                                    && targetPool.offer(
                                            new PrewarmedEntry(session, createdNow, gen, wantProtected, bucket),
                                            createdNow)) {
                                session = null;
                            }
                            if (normDc == primaryMainDcId && !media && !allowScreenOnWake) {
                                scheduleSecondaryPrewarmStaggered();
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (session != null) session.close();
                        targetPool.inFlight.decrementAndGet(bucket);
                    }
                });
            } catch (Throwable rejected) {
                targetPool.inFlight.decrementAndGet(bucket);
                break;
            }
        }
    }

    private static void replenishPrewarmedAsync(final int normDc, final boolean media, final int maxToSpawn) {
        replenishHotPoolAsync(normDc, media, maxToSpawn);
    }

    private static void replenishPrewarmedAsync(final int normDc, final boolean media) {
        replenishHotPoolAsync(normDc, media, hotPoolCapFor(normDc, media, cellularNetwork));
    }

    static boolean offerHotMainAtForTest(WsSession session, long createdAtMs, long nowMs) {
        if (session == null) return false;
        int norm = Obfuscated2FrameSplitter.normalizeDcId(session.dcId);
        int bucket = bucketFor(norm, false);
        return HOT_MAIN_POOL.offer(
                new PrewarmedEntry(session, createdAtMs, HOT_MAIN_POOL.currentGeneration(), false, bucket),
                nowMs);
    }

    static boolean offerHotMediaAtForTest(WsSession session, long createdAtMs, long nowMs) {
        if (session == null) return false;
        int norm = Obfuscated2FrameSplitter.normalizeDcId(session.dcId);
        int bucket = bucketFor(norm, true);
        return HOT_MEDIA_POOL.offer(
                new PrewarmedEntry(session, createdAtMs, HOT_MEDIA_POOL.currentGeneration(), false, bucket),
                nowMs);
    }

    static boolean offerPrewarmedAtForTest(WsSession session, long createdAtMs, long nowMs, boolean wantProtected) {
        if (session == null) return false;
        int norm = Obfuscated2FrameSplitter.normalizeDcId(session.dcId);
        boolean media = Obfuscated2FrameSplitter.isMediaDcId(session.rawDcId != 0 ? session.rawDcId : session.dcId);
        int bucket = bucketFor(norm, media);
        return PREWARMED_POOL.offer(
                new PrewarmedEntry(session, createdAtMs, PREWARMED_POOL.currentGeneration(), wantProtected, bucket),
                nowMs);
    }

    static boolean offerHotMainForTest(WsSession session, long createdAtMs) {
        if (session == null) return false;
        int norm = Obfuscated2FrameSplitter.normalizeDcId(session.dcId);
        int bucket = bucketFor(norm, false);
        return HOT_MAIN_POOL.offer(
                new PrewarmedEntry(session, createdAtMs, HOT_MAIN_POOL.currentGeneration(), false, bucket),
                System.currentTimeMillis());
    }

    static boolean offerHotMediaForTest(WsSession session, long createdAtMs) {
        if (session == null) return false;
        int norm = Obfuscated2FrameSplitter.normalizeDcId(session.dcId);
        int bucket = bucketFor(norm, true);
        return HOT_MEDIA_POOL.offer(
                new PrewarmedEntry(session, createdAtMs, HOT_MEDIA_POOL.currentGeneration(), false, bucket),
                System.currentTimeMillis());
    }

    static int hotMainPoolSizeForTest(int normDc) {
        return HOT_MAIN_POOL.size(bucketFor(normDc, false));
    }

    static int hotMediaPoolSizeForTest(int normDc) {
        return HOT_MEDIA_POOL.size(bucketFor(normDc, true));
    }

    static boolean offerL3HotAtForTest(WsSession session, int signedDc, int relayPort,
                                       long createdAtMs, long nowMs) {
        if (session == null) return false;
        int norm = Obfuscated2FrameSplitter.normalizeDcId(signedDc);
        int wireDc = Obfuscated2FrameSplitter.isMediaDcId(signedDc) ? -norm : norm;
        int bucket = dcBucket(wireDc);
        return L3_HOT_POOL.offer(
                new L3HotEntry(session, createdAtMs, L3_HOT_POOL.currentGeneration(), relayPort, wireDc, bucket),
                nowMs);
    }

    static int l3HotPoolSizeForTest(int signedDc) {
        return L3_HOT_POOL.size(dcBucket(signedDc));
    }

    static int l3HotPoolTotalSizeForTest() {
        return L3_HOT_POOL.totalSize();
    }

    static int evictExpiredHotPoolsForTest(long nowMs) {
        return HOT_MAIN_POOL.evictExpired(nowMs) + HOT_MEDIA_POOL.evictExpired(nowMs);
    }

    static boolean offerPrewarmedForTest(WsSession session, long createdAtMs, boolean wantProtected) {
        if (session == null) return false;
        int norm = Obfuscated2FrameSplitter.normalizeDcId(session.dcId);
        boolean media = Obfuscated2FrameSplitter.isMediaDcId(session.rawDcId != 0 ? session.rawDcId : session.dcId);
        int bucket = bucketFor(norm, media);
        return PREWARMED_POOL.offer(
                new PrewarmedEntry(session, createdAtMs, PREWARMED_POOL.currentGeneration(), wantProtected, bucket),
                System.currentTimeMillis());
    }

    static int prewarmedPoolSizeForTest() {
        return PREWARMED_POOL.totalSize();
    }

    static int prewarmedPoolSizeForTest(int normDc, boolean media) {
        return PREWARMED_POOL.size(bucketFor(normDc, media));
    }

    static int evictExpiredPrewarmedForTest(long nowMs) {
        return PREWARMED_POOL.evictExpired(nowMs);
    }

    static void setPrewarmEnabledForTest(boolean enabled) {
        prewarmEnabled = enabled;
    }

    static int preferredFragModeForTest() {
        return preferredFragMode;
    }

    static void setLastWorkingForTest(int rawDcId, String ip, String sniHost) {
        int bucket = dcBucket(rawDcId);
        lastWorkingByDc.set(bucket, new EdgeEndpoint(ip, sniHost));
    }

    static String lastWorkingForTest(int rawDcId) {
        EdgeEndpoint ep = lastWorkingByDc.get(dcBucket(rawDcId));
        return ep != null ? ep.key() : null;
    }

    static boolean isDeprioritizedForTest(String ip, String sniHost) {
        Long until = deprioritizedUntil.get(new EdgeEndpoint(ip, sniHost).key());
        return until != null && until > poolNowMs();
    }

    static boolean needsForegroundRefreshForTest(int normDc, boolean media, boolean wantProtected, long nowMs) {
        return PREWARMED_POOL.needsForegroundRefresh(normDc, media, wantProtected, nowMs);
    }

    static void restoreBypassHint(boolean cellular, int fragMode, int sniCursor) {
        int safeSni = Math.floorMod(sniCursor, WHITELIST_SPOOF_SNIS.length);
        if (cellular) {
            cellularPreferredFragMode = fragMode;
            cellularSniCursor = safeSni;
            cellularFragHintRestored = true;
        } else {
            wifiPreferredFragMode = fragMode;
            wifiSniCursor = safeSni;
        }
        if (cellularNetwork == cellular) {
            preferredFragMode = fragMode;
            spoofSniCursor.set(safeSni);
        }
    }

    public static WsSession dial(String destHost, int destPort) {
        int signedDc = ColgramTelegramDcAddresses.signedDcIdFor(destHost);
        if (signedDc == 0) return null;
        return dial(destHost, destPort, signedDc < 0);
    }

    public static WsSession dial(String destHost, int destPort, boolean preferMediaEdge) {
        return dialProtected(destHost, destPort, null, null, preferMediaEdge, true, 0L);
    }

    public static WsSession dial(String destHost, int destPort, boolean preferMediaEdge, long wallDeadlineMs) {
        return dialProtected(destHost, destPort, null, null, preferMediaEdge, true, wallDeadlineMs);
    }

    public static WsSession dialProtected(String destHost, int destPort,
                                          ColgramDohResolver.SocketProtector protector) {
        return dialProtected(destHost, destPort, protector, null);
    }

    /**
     * Dial Telegram's official `/apiws` WebSocket bridge, optionally protecting every outbound TCP
     * socket via {@code protector} / {@code fdProtector} and racing carrier-safe spoofed RU-whitelist
     * SNI (TLS 1.3), Java TLS-record-split, and native ByeDPI multi-split modes across verified
     * IPv4+IPv6 WSS edges.
     */
    public static WsSession dialProtected(String destHost, int destPort,
                                          ColgramDohResolver.SocketProtector protector,
                                          ColgramNativeDesync.FdProtector fdProtector) {
        int signedDc = ColgramTelegramDcAddresses.signedDcIdFor(destHost);
        if (signedDc == 0) return null;
        return dialProtected(destHost, destPort, protector, fdProtector, signedDc < 0);
    }

    public static WsSession dialProtected(String destHost, int destPort,
                                          ColgramDohResolver.SocketProtector protector,
                                          ColgramNativeDesync.FdProtector fdProtector,
                                          boolean preferMediaEdge) {
        return dialProtected(destHost, destPort, protector, fdProtector, preferMediaEdge, false);
    }

    public static WsSession dialProtected(String destHost, int destPort,
                                          ColgramDohResolver.SocketProtector protector,
                                          ColgramNativeDesync.FdProtector fdProtector,
                                          boolean preferMediaEdge,
                                          boolean selfExcludedSoftFallback) {
        return dialProtected(destHost, destPort, protector, fdProtector, preferMediaEdge, selfExcludedSoftFallback, 0L);
    }

    public static WsSession dialProtected(String destHost, int destPort,
                                          ColgramDohResolver.SocketProtector protector,
                                          ColgramNativeDesync.FdProtector fdProtector,
                                          boolean preferMediaEdge,
                                          boolean selfExcludedSoftFallback,
                                          long wallDeadlineMs) {
        if (destPort != 443 && destPort != 80 && destPort != 5222) return null;
        int signedDc = ColgramTelegramDcAddresses.signedDcIdFor(destHost);
        if (signedDc == 0) return null;
        int normDc = Math.abs(signedDc);
        boolean media = preferMediaEdge || signedDc < 0;
        return dialDcInternal(normDc, media, protector, fdProtector, true, selfExcludedSoftFallback, null, wallDeadlineMs);
    }

    public static WsSession dialSignedDc(int signedDc,
                                         ColgramDohResolver.SocketProtector protector,
                                         ColgramNativeDesync.FdProtector fdProtector,
                                         boolean selfExcludedSoftFallback) {
        return dialSignedDc(signedDc, protector, fdProtector, selfExcludedSoftFallback, null, 0L);
    }

    public static WsSession dialSignedDc(int signedDc,
                                         ColgramDohResolver.SocketProtector protector,
                                         ColgramNativeDesync.FdProtector fdProtector,
                                         boolean selfExcludedSoftFallback,
                                         AtomicBoolean cancelled) {
        return dialSignedDc(signedDc, protector, fdProtector, selfExcludedSoftFallback, cancelled, 0L);
    }

    public static WsSession dialSignedDc(int signedDc,
                                         ColgramDohResolver.SocketProtector protector,
                                         ColgramNativeDesync.FdProtector fdProtector,
                                         boolean selfExcludedSoftFallback,
                                         AtomicBoolean cancelled,
                                         long wallDeadlineMs) {
        if (cancelled != null && cancelled.get()) return null;
        int normDc = Obfuscated2FrameSplitter.normalizeDcId(signedDc);
        if (normDc < 1 || normDc > 5) return null;
        boolean media = Obfuscated2FrameSplitter.isMediaDcId(signedDc);
        return dialDcInternal(normDc, media, protector, fdProtector, true, selfExcludedSoftFallback, cancelled, wallDeadlineMs);
    }

    @FunctionalInterface
    interface FreshDcDialer {
        WsSession dial(int signedDc,
                       ColgramDohResolver.SocketProtector protector,
                       ColgramNativeDesync.FdProtector fdProtector);
    }

    static volatile FreshDcDialer dialFreshOverrideForTest = null;

    public static WsSession dialFreshForDc(int signedDc,
                                           ColgramDohResolver.SocketProtector protector,
                                           ColgramNativeDesync.FdProtector fdProtector) {
        return dialFreshForDc(signedDc, protector, fdProtector, false, 0L);
    }

    public static WsSession dialFreshForDc(int signedDc,
                                           ColgramDohResolver.SocketProtector protector,
                                           ColgramNativeDesync.FdProtector fdProtector,
                                           boolean selfExcludedSoftFallback) {
        return dialFreshForDc(signedDc, protector, fdProtector, selfExcludedSoftFallback, 0L);
    }

    public static WsSession dialFreshForDc(int signedDc,
                                           ColgramDohResolver.SocketProtector protector,
                                           ColgramNativeDesync.FdProtector fdProtector,
                                           boolean selfExcludedSoftFallback,
                                           long wallDeadlineMs) {
        FreshDcDialer override = dialFreshOverrideForTest;
        if (override != null) {
            return override.dial(signedDc, protector, fdProtector);
        }
        int normDc = Obfuscated2FrameSplitter.normalizeDcId(signedDc);
        if (normDc < 1 || normDc > 5) return null;
        boolean media = Obfuscated2FrameSplitter.isMediaDcId(signedDc);
        return dialDcInternal(normDc, media, protector, fdProtector, false, selfExcludedSoftFallback, null, wallDeadlineMs);
    }

    private static WsSession dialDcInternal(int normDc, boolean media,
                                            ColgramDohResolver.SocketProtector protector,
                                            ColgramNativeDesync.FdProtector fdProtector,
                                            boolean allowPrewarm) {
        return dialDcInternal(normDc, media, protector, fdProtector, allowPrewarm, false, null, 0L);
    }

    private static WsSession dialDcInternal(int normDc, boolean media,
                                            ColgramDohResolver.SocketProtector protector,
                                            ColgramNativeDesync.FdProtector fdProtector,
                                            boolean allowPrewarm,
                                            boolean selfExcludedSoftFallback) {
        return dialDcInternal(normDc, media, protector, fdProtector, allowPrewarm, selfExcludedSoftFallback, null, 0L);
    }

    private static WsSession dialDcInternal(int normDc, boolean media,
                                            ColgramDohResolver.SocketProtector protector,
                                            ColgramNativeDesync.FdProtector fdProtector,
                                            boolean allowPrewarm,
                                            boolean selfExcludedSoftFallback,
                                            AtomicBoolean cancelled,
                                            long wallDeadlineMs) {
        if (cancelled != null && cancelled.get()) return null;
        if (ColgramProxyManager.isNetworkOffline()) return null;
        if (!media && normDc >= 1 && normDc <= 5) {
            primaryMainDcId = normDc;
        }
        int bucket = bucketFor(normDc, media);
        long now = poolNowMs();
        if (now < cooldownUntilByDc.get(bucket)) return null;
        long defaultDeadlineMs = now + maxDialWallMs();
        long deadlineMs = (wallDeadlineMs > 0L) ? Math.min(wallDeadlineMs, defaultDeadlineMs) : defaultDeadlineMs;

        if (isSecondaryDcFastFail(normDc)) {
            markSecondaryDcTouched(normDc, media);
            if (!ColgramDpiBypass.wasExplicitlyStopped()
                    && PREWARMED_POOL.size(bucket) == 0 && PREWARMED_POOL.inFlight.get(bucket) == 0) {
                replenishPrewarmedAsync(normDc, media, 1);
            }
        }

        if (allowPrewarm) {
            // Self-excluded callers (protector == null && fdProtector == null) ALWAYS bypass colgram0
            // natively by UID, so never drop hot prewarmed sockets when System-Wide VPN is running!
            boolean allowUnprot = selfExcludedSoftFallback || (protector == null && fdProtector == null);
            boolean wantProtected = (protector != null || fdProtector != null);
            WsSession prewarmed = takePrewarmed(normDc, media, wantProtected, allowUnprot);
            if (prewarmed != null) {
                // CG50 P1-1: Do NOT mark workedOnNetwork=true or clear cooldownUntilByDc until
                // the first upstream MTProto RX byte arrives in ColgramDpiBypass!
                lastWorkingEdgeLabel = prewarmed.sniHost + "@" + prewarmed.edgeIp;
                return prewarmed;
            }
        }

        long remBeforeSlot = deadlineMs - poolNowMs();
        if (remBeforeSlot < 250L) {
            return null;
        }

        // Coalesce concurrent tgnet dial storms per (DC, generic|media) bucket with 12 parallel slots
        // so parallel photo/avatar/emoji downloads never starve behind generic traffic.
        Semaphore dcSlot = dialSlotsByDc[bucket];
        boolean acquired = false;
        try {
            long slotWaitMs = Math.min(DIAL_SLOT_ACQUIRE_WAIT_MS, remBeforeSlot);
            acquired = dcSlot.tryAcquire(slotWaitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return null;
        }
        if (!acquired) {
            return null;
        }
        try {
            if (cancelled != null && cancelled.get()) return null;
            now = poolNowMs();
            if (now < cooldownUntilByDc.get(bucket)) return null;
            if (now >= deadlineMs - 200L) return null;
            WsSession dialed = dialFreshInternal(
                    normDc, media, protector, fdProtector, deadlineMs, false, selfExcludedSoftFallback, cancelled);
            if (dialed != null) {
                replenishPrewarmedAsync(normDc, media);
            }
            return dialed;
        } finally {
            dcSlot.release();
        }
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignored) {}
        }
    }

    private static boolean isSecondaryDcFastFail(int normDc) {
        return normDc == 1 || normDc == 3 || normDc == 5;
    }

    static int[] buildSecondaryDcRaceModes(int currentPreferred, boolean canNative) {
        int fastMode = (!canNative && isNativeFragMode(currentPreferred))
                ? FRAG_TLS_RECORD_SNI : currentPreferred;
        int firstDistinctFallback = isSpoofSniFragMode(fastMode)
                ? FRAG_TLS_RECORD_SNI : FRAG_SPOOF_SNI_TLSREC;
        int secondFallback = FRAG_NO_SNI_TLSREC;
        int thirdFallback = FRAG_SPOOF_SNI_PLAIN;
        int[] candidates = new int[]{
                fastMode,
                firstDistinctFallback,
                secondFallback,
                thirdFallback,
                canNative ? FRAG_NATIVE_MULTI_SPLIT_TLSREC : FRAG_TCP_SNI
        };
        int[] out = new int[3];
        int count = 0;
        for (int m : candidates) {
            boolean dup = false;
            for (int k = 0; k < count; k++) {
                if (out[k] == m) {
                    dup = true;
                    break;
                }
            }
            if (!dup) {
                out[count++] = m;
                if (count == out.length) break;
            }
        }
        return count == out.length ? out : java.util.Arrays.copyOf(out, count);
    }

    static long[] buildSecondaryDcRaceDelaysMs(int modeCount) {
        if (modeCount >= 3) {
            return new long[]{ 0L, 45L, 100L };
        }
        return new long[]{ 0L, 45L };
    }

    static int[] buildColdRaceModes(int currentPreferred, boolean canNative) {
        int effPref = (!canNative && isNativeFragMode(currentPreferred))
                ? FRAG_TLS_RECORD_SNI : currentPreferred;
        int secondRealMode = canNative ? FRAG_NATIVE_MULTI_SPLIT_TLSREC : FRAG_TCP_SNI;
        // CG38 NetPulse wire parity: include FRAG_SPOOF_SNI_PLAIN (mode=11, single TLS 1.3 record
        // + spoofed RU-whitelist SNI, 320ms live win vs 1720ms split timeout) in slot 0/1 alongside
        // FRAG_TLS_RECORD_SNI and FRAG_SPOOF_SNI_TLSREC.
        int[] pool = new int[]{
                effPref,
                FRAG_SPOOF_SNI_PLAIN,
                FRAG_TLS_RECORD_SNI,
                FRAG_SPOOF_SNI_TLSREC,
                secondRealMode,
                FRAG_NO_SNI_TLSREC
        };
        int[] picked = new int[4];
        int n = 0;
        for (int m : pool) {
            if (m == FRAG_NO_SNI_TLSREC && effPref != FRAG_NO_SNI_TLSREC) continue;
            boolean dup = false;
            for (int k = 0; k < n; k++) {
                if (picked[k] == m) {
                    dup = true;
                    break;
                }
            }
            if (!dup && n < 3) {
                picked[n++] = m;
            }
        }
        boolean hasNoSni = false;
        for (int k = 0; k < n; k++) {
            if (picked[k] == FRAG_NO_SNI_TLSREC) {
                hasNoSni = true;
                break;
            }
        }
        if (!hasNoSni && n < 4) {
            picked[n++] = FRAG_NO_SNI_TLSREC;
        }
        for (int m : pool) {
            if (n >= 4) break;
            boolean dup = false;
            for (int k = 0; k < n; k++) {
                if (picked[k] == m) {
                    dup = true;
                    break;
                }
            }
            if (!dup) picked[n++] = m;
        }
        return picked;
    }

    static long[] buildColdRaceDelaysMs() {
        return new long[]{ 0L, 0L, 0L, 150L };
    }

    static long[] buildColdRaceDelaysMs(boolean cellular) {
        if (cellular) {
            return new long[]{ 0L, 60L, 140L };
        }
        return buildColdRaceDelaysMs();
    }

    static long[] buildColdRaceDelaysMs(boolean cellular, boolean hasPersistedFragHint) {
        if (cellular && hasPersistedFragHint) {
            return new long[]{ 0L, 80L };
        }
        return buildColdRaceDelaysMs(cellular);
    }

    static int[] buildColdRaceModes(int currentPreferred, boolean canNative, boolean cellular) {
        int[] modes = buildColdRaceModes(currentPreferred, canNative);
        if (!cellular || modes.length <= 3) {
            return modes;
        }
        return trimColdModesForCellular(modes);
    }

    static int[] buildColdRaceModes(int currentPreferred, boolean canNative, boolean cellular,
                                    boolean hasPersistedFragHint) {
        int[] modes = buildColdRaceModes(currentPreferred, canNative, cellular);
        if (cellular && hasPersistedFragHint && modes.length > 2) {
            return new int[]{ modes[0], modes[1] };
        }
        return modes;
    }

    static int[] trimColdModesForCellular(int[] modes) {
        if (modes == null || modes.length <= 3) return modes;
        int m0 = modes[0];
        int m1 = modes[1];
        int m2 = modes[2];
        // Ensure No-SNI stays represented in the 3-mode cellular wave when not already in slots 0..1.
        if (m0 != FRAG_NO_SNI_TLSREC && m1 != FRAG_NO_SNI_TLSREC) {
            for (int m : modes) {
                if (m == FRAG_NO_SNI_TLSREC) {
                    m2 = FRAG_NO_SNI_TLSREC;
                    break;
                }
            }
        }
        return new int[]{ m0, m1, m2 };
    }

    static int[] buildStickyMergedColdRaceModes(int stickyMode, int currentPreferred,
                                                boolean canNative, boolean cellular,
                                                boolean hasPersistedFragHint) {
        int effSticky = (!canNative && isNativeFragMode(stickyMode)) ? FRAG_TLS_RECORD_SNI : stickyMode;
        int[] base = buildColdRaceModes(currentPreferred, canNative, cellular, hasPersistedFragHint);
        int cap = cellular ? 3 : 4;
        int[] merged = new int[cap];
        int n = 0;
        if (effSticky >= 0) {
            merged[n++] = effSticky;
        }
        for (int m : base) {
            if (n >= cap) break;
            boolean dup = false;
            for (int k = 0; k < n; k++) {
                if (merged[k] == m) {
                    dup = true;
                    break;
                }
            }
            if (!dup) merged[n++] = m;
        }
        if (n < cap) {
            int[] res = new int[n];
            System.arraycopy(merged, 0, res, 0, n);
            return res;
        }
        return merged;
    }

    static long[] buildStickyMergedColdRaceDelaysMs(int modeCount, boolean cellular) {
        int n = Math.max(1, modeCount);
        long[] out = new long[n];
        long[] template = cellular
                ? new long[]{0L, 45L, 100L, 160L}
                : new long[]{0L, 25L, 65L, 110L};
        for (int i = 0; i < n; i++) {
            out[i] = i < template.length ? template[i] : (template[template.length - 1] + 50L * (i - template.length + 1));
        }
        return out;
    }

    private static WsSession dialFreshInternal(int normDc, boolean media,
                                               ColgramDohResolver.SocketProtector protector,
                                               ColgramNativeDesync.FdProtector fdProtector,
                                               long deadlineMs, boolean forPrewarm,
                                               boolean softProtectFallback) {
        return dialFreshInternal(normDc, media, protector, fdProtector, deadlineMs, forPrewarm, softProtectFallback, null);
    }

    private static WsSession dialFreshInternal(int normDc, boolean media,
                                               ColgramDohResolver.SocketProtector protector,
                                               ColgramNativeDesync.FdProtector fdProtector,
                                               long deadlineMs, boolean forPrewarm,
                                               boolean softProtectFallback,
                                               AtomicBoolean cancelled) {
        if (cancelled != null && cancelled.get()) return null;
        boolean canNative = ColgramNativeDesync.isAvailable() && (protector == null || fdProtector != null);
        int bucket = bucketFor(normDc, media);

        // Single-mode ColgramNetworkWinnerCache fast path for prewarm/cold starts to avoid
        // 4-mode x 2-endpoint cold races across all DC buckets.
        if (forPrewarm && !workedOnNetwork && !prewarmVerified) {
            ColgramNetworkWinnerCache.Winner stickyFast = ColgramNetworkWinnerCache.getActiveWinner();
            if (stickyFast != null && stickyFast.hasWssWin()) {
                List<EdgeEndpoint> fastCands = candidateEndpointsFor(normDc, media);
                if (!fastCands.isEmpty()) {
                    if (stickyFast.wsEdgeIp != null && !stickyFast.wsEdgeIp.isEmpty()
                            && !(DEFAULT_EDGE_IP.equals(stickyFast.wsEdgeIp) && !isSharedEdgeAllowedForDc(normDc))) {
                        for (int i = 0; i < fastCands.size(); i++) {
                            if (stickyFast.wsEdgeIp.equals(fastCands.get(i).ip)) {
                                fastCands = Collections.singletonList(fastCands.get(i));
                                break;
                            }
                        }
                    } else if (fastCands.size() > 1) {
                        fastCands = Collections.singletonList(fastCands.get(0));
                    }
                    int stickyMode = stickyFast.wsFragMode;
                    if (!canNative && isNativeFragMode(stickyMode)) {
                        stickyMode = FRAG_TLS_RECORD_SNI;
                    }
                    if (stickyFast.wsSniIdx >= 0) {
                        spoofSniCursor.set(Math.floorMod(stickyFast.wsSniIdx, WHITELIST_SPOOF_SNIS.length));
                    }
                    long fastRem = deadlineMs - poolNowMs();
                    if (fastRem >= 350L) {
                        DialedTcp fastTcp = connectEdgeRace(
                                fastCands, protector, fdProtector, stickyMode,
                                (int) Math.min(connectAttemptTimeoutMs(), fastRem), softProtectFallback, cancelled);
                        if (fastTcp != null) {
                            if (cancelled != null && cancelled.get()) {
                                closeQuietly(fastTcp.socket);
                                return null;
                            }
                            long hsRem = deadlineMs - poolNowMs();
                            if (hsRem < 250L) {
                                closeQuietly(fastTcp.socket);
                                return null;
                            }
                            HandshakeResult fastRes = tryHandshake(fastTcp, normDc, media, stickyMode, true, (int) hsRem);
                            if (fastRes.session != null) {
                                setPreferredFragMode(stickyMode);
                                prewarmVerified = true;
                                return fastRes.session;
                            }
                            if (fastRes.transportFailure || fastRes.wrapperRejected) {
                                ColgramNetworkWinnerCache.demoteActiveWssFragMode(stickyMode);
                            }
                        }
                    }
                }
            }
        }
        if (cancelled != null && cancelled.get()) return null;
        if (poolNowMs() >= deadlineMs - 200L) return null;

        Set<String> failedSecondaryIps = null;
        if (workedOnNetwork && isSecondaryDcFastFail(normDc)) {
            long secRem = deadlineMs - poolNowMs();
            if (secRem >= 350L) {
                List<EdgeEndpoint> fastCands = candidateEndpointsFor(normDc, media);
                if (!fastCands.isEmpty()) {
                    int primaryMode = preferredFragMode;
                    if (!canNative && isNativeFragMode(primaryMode)) {
                        primaryMode = FRAG_TLS_RECORD_SNI;
                    }
                    DialedTcp tcp = connectEdgeRace(fastCands, protector, fdProtector, primaryMode,
                            (int) Math.min(connectAttemptTimeoutMs(), secRem), softProtectFallback, cancelled);
                    if (tcp != null) {
                        long hsRem = deadlineMs - poolNowMs();
                        if (hsRem < 250L) {
                            closeQuietly(tcp.socket);
                            return null;
                        }
                        HandshakeResult res = tryHandshake(tcp, normDc, media, primaryMode, forPrewarm, (int) hsRem);
                        if (res.session != null) {
                            dc135DeadUntil.set(bucket, 0L);
                            dc135DeadStreak.set(bucket, 0);
                            setPreferredFragMode(primaryMode);
                            return res.session;
                        }
                        failedSecondaryIps = new LinkedHashSet<>();
                        failedSecondaryIps.add(tcp.endpoint.ip);
                        recordEndpointFailureAndMaybeDeprioritize(
                                tcp.endpoint.ip, tcp.endpoint.sniHost, poolNowMs());
                    }
                }
            }
        }

        // DC1/DC3/DC5 immediate multi-endpoint + multi-frag-mode parallel failover (strictly bounded by deadlineMs).
        if (isSecondaryDcFastFail(normDc)) {
            long now = poolNowMs();
            long remDc135 = deadlineMs - now;
            if (remDc135 >= 350L) {
                List<EdgeEndpoint> fastCands = candidateEndpointsFor(normDc, media);
                if (failedSecondaryIps != null && !failedSecondaryIps.isEmpty()) {
                    fastCands = filterUnvisitedIps(fastCands, failedSecondaryIps);
                }
                if (!fastCands.isEmpty()) {
                    List<EdgeEndpoint> topCands = fastCands.subList(0, Math.min(4, fastCands.size()));
                    int[] dc135Modes = buildSecondaryDcRaceModes(preferredFragMode, canNative);
                    long[] dc135DelaysMs = buildSecondaryDcRaceDelaysMs(dc135Modes.length);
                    long dc135Budget = Math.min(cellularNetwork ? 3200L : 2600L, remDc135);
                    WsSession dc135Winner = raceHandshakeModes(
                            topCands, normDc, media, dc135Modes, dc135DelaysMs,
                            protector, fdProtector, dc135Budget, forPrewarm, softProtectFallback, -1, cancelled);
                    if (dc135Winner != null) {
                        dc135DeadUntil.set(bucket, 0L);
                        dc135DeadStreak.set(bucket, 0);
                        return dc135Winner;
                    }
                }
            }
            dc135DeadUntil.set(bucket, 0L);
        }

        // CG37 Parallel Sticky-First Cold Wave: promote verified sticky network winner into slot 0
        // (0ms delay) of the parallel cold race, strictly bounded by deadlineMs (no floor past expiry).
        if (!workedOnNetwork && (cancelled == null || !cancelled.get())) {
            long remBudget = deadlineMs - poolNowMs();
            if (remBudget >= 350L) {
                List<EdgeEndpoint> coldCandidates = candidateEndpointsFor(normDc, media);
                if (!coldCandidates.isEmpty()) {
                    ColgramNetworkWinnerCache.Winner sticky = ColgramNetworkWinnerCache.getActiveWinner();
                    int stickyModeToDemote = -1;
                    boolean hasPersistedCellHint = cellularNetwork && cellularFragHintRestored;
                    int[] coldModes;
                    long[] coldDelaysMs;
                    if (sticky != null && sticky.hasWssWin()) {
                        int stickyMode = sticky.wsFragMode;
                        if (!canNative && isNativeFragMode(stickyMode)) {
                            stickyMode = FRAG_TLS_RECORD_SNI;
                        }
                        stickyModeToDemote = stickyMode;
                        if (sticky.wsSniIdx >= 0) {
                            spoofSniCursor.set(Math.floorMod(sticky.wsSniIdx, WHITELIST_SPOOF_SNIS.length));
                        }
                        if (sticky.wsEdgeIp != null && !sticky.wsEdgeIp.isEmpty()
                                && !(DEFAULT_EDGE_IP.equals(sticky.wsEdgeIp) && !isSharedEdgeAllowedForDc(normDc))) {
                            for (int i = 0; i < coldCandidates.size(); i++) {
                                if (sticky.wsEdgeIp.equals(coldCandidates.get(i).ip)) {
                                    if (i > 0) {
                                        List<EdgeEndpoint> promoted = new ArrayList<>(coldCandidates.size());
                                        promoted.add(coldCandidates.get(i));
                                        for (int j = 0; j < coldCandidates.size(); j++) {
                                            if (j != i) promoted.add(coldCandidates.get(j));
                                        }
                                        coldCandidates = promoted;
                                    }
                                    break;
                                }
                            }
                        }
                        coldModes = buildStickyMergedColdRaceModes(
                                stickyMode, preferredFragMode, canNative, cellularNetwork, hasPersistedCellHint);
                        coldDelaysMs = buildStickyMergedColdRaceDelaysMs(coldModes.length, cellularNetwork);
                    } else {
                        coldModes = buildColdRaceModes(
                                preferredFragMode, canNative, cellularNetwork, hasPersistedCellHint);
                        if (coldModes.length == 0) {
                            coldModes = new int[]{FRAG_SPOOF_SNI_PLAIN, FRAG_TLS_RECORD_SNI, FRAG_SPOOF_SNI_TLSREC, FRAG_NO_SNI_TLSREC};
                        }
                        coldDelaysMs = buildColdRaceDelaysMs(cellularNetwork, hasPersistedCellHint);
                    }
                    long coldBudget = Math.min(cellularNetwork ? 6_000L : 4_000L, remBudget);
                    WsSession coldWinner = raceHandshakeModes(
                            coldCandidates, normDc, media, coldModes, coldDelaysMs,
                            protector, fdProtector, coldBudget, forPrewarm, softProtectFallback, stickyModeToDemote, cancelled);
                    if (coldWinner != null) {
                        return coldWinner;
                    }
                }
            }
        }

        Set<String> triedIps = new LinkedHashSet<>();
        int maxAltPerEndpoint = workedOnNetwork ? 2 : 2;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (cancelled != null && cancelled.get()) break;
            long remAttempt = deadlineMs - poolNowMs();
            if (remAttempt < 350L) break;
            List<EdgeEndpoint> candidates = filterUnvisitedIps(candidateEndpointsFor(normDc, media), triedIps);
            if (candidates.isEmpty()) break;

            int primaryMode = preferredFragMode;
            if (!canNative && isNativeFragMode(primaryMode)) {
                primaryMode = FRAG_TLS_RECORD_SNI;
            }
            DialedTcp tcp = connectEdgeRace(candidates, protector, fdProtector, primaryMode,
                    (int) Math.min(connectAttemptTimeoutMs(), remAttempt), softProtectFallback, cancelled);
            if (tcp == null) break;
            triedIps.add(tcp.endpoint.ip);

            long hsRem = deadlineMs - poolNowMs();
            if (hsRem < 250L) {
                closeQuietly(tcp.socket);
                break;
            }
            HandshakeResult res = tryHandshake(tcp, normDc, media, primaryMode, forPrewarm, (int) hsRem);
            if (res.session != null) {
                setPreferredFragMode(primaryMode);
                return res.session;
            }
            if (res.transportFailure || res.wrapperRejected) {
                ColgramNetworkWinnerCache.demoteActiveWssFragMode(primaryMode);
            }

            // Instant polymorphic failover: rotate to a distinct frag mode on the same verified edge
            // strictly while remaining monotonic deadline permits.
            if (!res.hostnameMismatch
                    && (res.wrapperRejected || res.transportFailure || !workedOnNetwork)
                    && (deadlineMs - poolNowMs()) >= 600L) {
                int[] fallbacks = fallbackFragModes(primaryMode, canNative);
                int maxFallbacks = consecutiveTransportFailures.get() >= 2 ? 3 : maxAltPerEndpoint;
                int altTried = 0;
                for (int altMode : fallbacks) {
                    long altRem = deadlineMs - poolNowMs();
                    if (altTried >= maxFallbacks || altRem < 550L) break;
                    altTried++;
                    DialedTcp altTcp = connectEdgeRace(
                            Collections.singletonList(tcp.endpoint), protector, fdProtector, altMode,
                            (int) Math.min(connectAttemptTimeoutMs(), altRem), softProtectFallback, cancelled);
                    if (altTcp == null) break;
                    long altHsRem = deadlineMs - poolNowMs();
                    if (altHsRem < 250L) {
                        closeQuietly(altTcp.socket);
                        break;
                    }
                    HandshakeResult altRes = tryHandshake(altTcp, normDc, media, altMode, forPrewarm, (int) altHsRem);
                    if (altRes.session != null) {
                        setPreferredFragMode(altMode);
                        return altRes.session;
                    }
                    if (altRes.hostnameMismatch) break;
                }
            }
            recordEndpointFailureAndMaybeDeprioritize(
                    tcp.endpoint.ip, tcp.endpoint.sniHost, poolNowMs());
        }
        if (!forPrewarm) {
            recordBurstFailure(normDc, media);
        }
        return null;
    }

    private static void setPreferredFragMode(int mode) {
        preferredFragMode = mode;
        boolean cell = cellularNetwork;
        if (cell) cellularPreferredFragMode = mode;
        else wifiPreferredFragMode = mode;
        int curSni = Math.floorMod(spoofSniCursor.get(), WHITELIST_SPOOF_SNIS.length);
        if (cell) cellularSniCursor = curSni;
        else wifiSniCursor = curSni;
        ColgramDpiBypass.persistWssHint(cell, mode, curSni);
    }

    private static List<EdgeEndpoint> filterUnvisitedIps(List<EdgeEndpoint> all, Set<String> triedIps) {
        if (all.isEmpty() || triedIps.isEmpty()) return all;
        List<EdgeEndpoint> fresh = new ArrayList<>(all.size());
        for (EdgeEndpoint ep : all) {
            if (!triedIps.contains(ep.ip)) fresh.add(ep);
        }
        return fresh.isEmpty() ? all : fresh;
    }

    private static void recordBurstFailure(int normDc, boolean media) {
        int bucket = bucketFor(normDc, media);
        long now = poolNowMs();
        long prev = lastBurstFailAtByDc.get(bucket);
        if ((prev == 0L || now < prev || (now - prev) >= BURST_FAILURE_WINDOW_MS)
                && lastBurstFailAtByDc.compareAndSet(bucket, prev, now)) {
            recordFailure(normDc, media);
        }
    }

    private static WsSession raceHandshakeModes(final List<EdgeEndpoint> candidates, final int normDc,
                                                final boolean media,
                                                final int[] modes,
                                                final long[] delaysMs,
                                                final ColgramDohResolver.SocketProtector protector,
                                                final ColgramNativeDesync.FdProtector fdProtector,
                                                final long budgetMs,
                                                final boolean forPrewarm,
                                                final boolean softProtectFallback) {
        return raceHandshakeModes(candidates, normDc, media, modes, delaysMs, protector, fdProtector,
                budgetMs, forPrewarm, softProtectFallback, -1);
    }

    private static WsSession raceHandshakeModes(final List<EdgeEndpoint> candidates, final int normDc,
                                                final boolean media,
                                                final int[] modes,
                                                final long[] delaysMs,
                                                final ColgramDohResolver.SocketProtector protector,
                                                final ColgramNativeDesync.FdProtector fdProtector,
                                                final long budgetMs,
                                                final boolean forPrewarm,
                                                final boolean softProtectFallback,
                                                final int stickyModeToDemote) {
        return raceHandshakeModes(candidates, normDc, media, modes, delaysMs, protector, fdProtector,
                budgetMs, forPrewarm, softProtectFallback, stickyModeToDemote, null);
    }

    private static WsSession raceHandshakeModes(final List<EdgeEndpoint> candidates, final int normDc,
                                                final boolean media,
                                                final int[] modes,
                                                final long[] delaysMs,
                                                final ColgramDohResolver.SocketProtector protector,
                                                final ColgramNativeDesync.FdProtector fdProtector,
                                                final long budgetMs,
                                                final boolean forPrewarm,
                                                final boolean softProtectFallback,
                                                final int stickyModeToDemote,
                                                final AtomicBoolean cancelled) {
        if (cancelled != null && cancelled.get()) return null;
        if (budgetMs < 250L) return null;
        final long raceDeadlineMs = poolNowMs() + budgetMs;
        final Object winnerLock = new Object();
        final AtomicReference<WsSession> winner = new AtomicReference<>();
        final boolean[] timedOut = new boolean[]{false};
        final AtomicBoolean done = new AtomicBoolean(false);
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicInteger left = new AtomicInteger(modes.length);
        final List<Socket> activeSockets = new ArrayList<>(modes.length);
        for (int i = 0; i < modes.length; i++) {
            final int mode = modes[i];
            final long delay = (delaysMs != null && i < delaysMs.length)
                    ? Math.max(0L, delaysMs[i])
                    : (i <= 1 ? 0L : (i == 2 ? 15L : 30L));
            try {
                RACE_POOL.execute(() -> {
                    WsSession sess = null;
                    Socket trackedSock = null;
                    try {
                        if (delay > 0L) Thread.sleep(delay);
                        if (done.get() || (cancelled != null && cancelled.get())) return;
                        long laneRem = raceDeadlineMs - poolNowMs();
                        if (laneRem < 250L) return;
                        // Thermal-safe fan-out cap: at most 2 endpoints per raced mode lane so a
                        // multi-mode wave never bursts 16 simultaneous TCP+TLS handshakes.
                        List<EdgeEndpoint> laneCands = (candidates != null && candidates.size() > 2)
                                ? candidates.subList(0, 2) : candidates;
                        DialedTcp tcp = connectEdgeRace(
                                laneCands, protector, fdProtector, mode,
                                (int) Math.min(connectAttemptTimeoutMs(), laneRem), softProtectFallback, cancelled);
                        if (tcp == null) {
                            return;
                        }
                        synchronized (winnerLock) {
                            if (timedOut[0] || done.get() || (cancelled != null && cancelled.get())) {
                                closeQuietly(tcp.socket);
                                return;
                            }
                            trackedSock = tcp.socket;
                            activeSockets.add(trackedSock);
                        }
                        long hsRem = raceDeadlineMs - poolNowMs();
                        if (hsRem < 200L) {
                            closeQuietly(tcp.socket);
                            return;
                        }
                        HandshakeResult res = tryHandshake(tcp, normDc, media, mode, forPrewarm, (int) hsRem);
                        if (res.session != null) {
                            synchronized (winnerLock) {
                                activeSockets.remove(trackedSock);
                                if (!timedOut[0] && winner.get() == null
                                        && (cancelled == null || !cancelled.get())) {
                                    winner.set(res.session);
                                    done.set(true);
                                    setPreferredFragMode(mode);
                                    latch.countDown();
                                } else {
                                    sess = res.session;
                                }
                            }
                        } else if (mode == stickyModeToDemote
                                && (res.transportFailure || res.wrapperRejected)) {
                            ColgramNetworkWinnerCache.demoteActiveWssFragMode(mode);
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (trackedSock != null) {
                            synchronized (winnerLock) {
                                activeSockets.remove(trackedSock);
                            }
                        }
                        if (sess != null) sess.close();
                        if (left.decrementAndGet() == 0) {
                            done.set(true);
                            latch.countDown();
                        }
                    }
                });
            } catch (Throwable rejected) {
                if (left.decrementAndGet() == 0) {
                    done.set(true);
                    latch.countDown();
                }
            }
        }
        awaitLatchCancelable(latch, budgetMs, cancelled);
        List<Socket> losingSockets;
        WsSession won;
        synchronized (winnerLock) {
            timedOut[0] = true;
            done.set(true);
            won = winner.get();
            losingSockets = new ArrayList<>(activeSockets);
            activeSockets.clear();
        }
        for (Socket loser : losingSockets) {
            closeQuietly(loser);
        }
        return won;
    }

    static int[] fallbackFragModes(int primary, boolean canNative) {
        int[] ordered = canNative
                ? new int[]{
                        FRAG_TLS_RECORD_SNI,
                        FRAG_SPOOF_SNI_TLSREC,
                        FRAG_NO_SNI_TLSREC,
                        FRAG_SPOOF_SNI_PLAIN,
                        FRAG_NATIVE_MULTI_SPLIT_TLSREC,
                        FRAG_SPOOF_SNI_ALT,
                        FRAG_TCP_SNI,
                        FRAG_NATIVE_COMPACT_4_RECORD,
                        FRAG_NATIVE_HDR2_SNI2_BULK,
                        FRAG_NATIVE_DISORDER_TLSREC,
                        FRAG_NATIVE_FAKE_TTL3_TLSREC,
                        FRAG_NATIVE_OOB1_ONLY_TLSREC,
                        FRAG_NATIVE_MSS_CLAMP_TLSREC,
                        FRAG_NONE
                }
                : new int[]{
                        FRAG_TLS_RECORD_SNI,
                        FRAG_SPOOF_SNI_TLSREC,
                        FRAG_NO_SNI_TLSREC,
                        FRAG_SPOOF_SNI_PLAIN,
                        FRAG_SPOOF_SNI_ALT,
                        FRAG_TCP_SNI,
                        FRAG_NONE
                };
        List<Integer> out = new ArrayList<>(ordered.length);
        for (int m : ordered) {
            if (m != primary) out.add(m);
        }
        int[] res = new int[out.size()];
        for (int i = 0; i < out.size(); i++) res[i] = out.get(i);
        return res;
    }

    private static final class HandshakeResult {
        final WsSession session;
        final boolean wrapperRejected;
        final boolean hostnameMismatch;
        final boolean transportFailure;

        HandshakeResult(WsSession session, boolean wrapperRejected, boolean hostnameMismatch, boolean transportFailure) {
            this.session = session;
            this.wrapperRejected = wrapperRejected;
            this.hostnameMismatch = hostnameMismatch;
            this.transportFailure = transportFailure;
        }
    }

    private static Socket wrapSocketForMode(Socket base, String sniHost, int fragMode) {
        if (base instanceof ColgramNativeDesync.NativeSocket && isNativeFragMode(fragMode)) {
            ColgramNativeDesync.NativeSocket ns = (ColgramNativeDesync.NativeSocket) base;
            boolean cell = cellularNetwork;
            switch (fragMode) {
                case FRAG_NATIVE_MULTI_SPLIT_TLSREC:
                    return ColgramNativeDesync.wrapForFirstTlsHello(
                            ns, ColgramNativeDesync.MODE_MULTI_SPLIT_SNI, 0, true, true, cell, 0);
                case FRAG_NATIVE_COMPACT_4_RECORD:
                    return ColgramNativeDesync.wrapForFirstTlsHello(
                            ns, ColgramNativeDesync.MODE_COMPACT_4_RECORD, 0, true, true, cell, 0);
                case FRAG_NATIVE_HDR2_SNI2_BULK:
                    return ColgramNativeDesync.wrapForFirstTlsHello(
                            ns, ColgramNativeDesync.MODE_HDR2_SNI2_BULK, 0, true, true, cell, 0);
                case FRAG_NATIVE_DISORDER_TLSREC:
                    return ColgramNativeDesync.wrapForFirstTlsHello(
                            ns, ColgramNativeDesync.MODE_DISORDER_BYTE1, 1, true, true, cell, 0);
                case FRAG_NATIVE_FAKE_TTL5_TLSREC:
                    return ColgramNativeDesync.wrapForFirstTlsHello(
                            ns, ColgramNativeDesync.MODE_FAKE_TTL, 5, true, false, cell, 0);
                case FRAG_NATIVE_OOB_DISORDER_TLSREC:
                    return ColgramNativeDesync.wrapForFirstTlsHello(
                            ns, ColgramNativeDesync.MODE_OOB_BYTE1_DISORDER, 1, true, true, cell, 1);
                case FRAG_NATIVE_FAKE_TTL3_TLSREC:
                    return ColgramNativeDesync.wrapForFirstTlsHello(
                            ns, ColgramNativeDesync.MODE_FAKE_TTL, 3, true, false, cell, 1);
                case FRAG_NATIVE_MSS_CLAMP_TLSREC:
                    return ColgramNativeDesync.wrapForFirstTlsHello(
                            ns, ColgramNativeDesync.MODE_MSS_SPLIT, 0, true, false, cell, 0);
                case FRAG_NATIVE_FAKE_TTL8_TLSREC:
                    return ColgramNativeDesync.wrapForFirstTlsHello(
                            ns, ColgramNativeDesync.MODE_FAKE_TTL, 8, true, false, cell, 3);
                case FRAG_NATIVE_MSS64_OOB1_TLSREC:
                    return ColgramNativeDesync.wrapForFirstTlsHello(
                            ns, ColgramNativeDesync.MODE_MSS_OOB_BYTE1, 0, true, true, cell, 4);
                case FRAG_NATIVE_OOB1_ONLY_TLSREC:
                    return ColgramNativeDesync.wrapForFirstTlsHello(
                            ns, ColgramNativeDesync.MODE_OOB_BYTE1_ONLY, 0, true, true, cell, 0);
                default:
                    return base;
            }
        }
        if (fragMode == FRAG_NONE || fragMode == FRAG_SPOOF_SNI_PLAIN) {
            return base;
        }
        return new FragmentedHelloSocket(base, sniHost, fragMode);
    }

    private static String pickSpoofSni(int fragMode) {
        int baseIdx = Math.floorMod(spoofSniCursor.get(), WHITELIST_SPOOF_SNIS.length);
        if (fragMode == FRAG_SPOOF_SNI_ALT) {
            return WHITELIST_SPOOF_SNIS[(baseIdx + 2) % WHITELIST_SPOOF_SNIS.length];
        }
        if (fragMode == FRAG_SPOOF_SNI_PLAIN) {
            return WHITELIST_SPOOF_SNIS[(baseIdx + 1) % WHITELIST_SPOOF_SNIS.length];
        }
        return WHITELIST_SPOOF_SNIS[baseIdx];
    }

    /**
     * Verifies that a CA-validated TLS {@link SSLSession} belongs to an official Telegram WebSocket
     * edge certificate ({@code *.web.telegram.org}, {@code *.telegram.org}, or {@code *.telesco.pe}).
     *
     * <p>When connecting with a spoofed RU-whitelist SNI (e.g. {@code max.ru} / {@code vk.com}) or
     * omitted SNI, Telegram's nginx edges upgrade cleanly to TLS 1.3 and serve their CA-signed
     * default-vhost certificate ({@code *.telegram.org} on DC2/DC4, {@code *.telesco.pe} on DC1/DC3,
     * {@code *.web.telegram.org} on DC5). The Android system {@code X509TrustManager} has already
     * validated the full signature chain during {@code startHandshake()}; this method enforces
     * Telegram SAN identity without weakening CA verification.
     */
    public static boolean verifyOfficialTelegramSession(SSLSession session, String realHost) {
        if (session == null) return false;
        try {
            if (realHost != null && isOfficialTelegramSan(realHost)
                    && HttpsURLConnection.getDefaultHostnameVerifier().verify(realHost, session)) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            Certificate[] certs = session.getPeerCertificates();
            if (certs == null || certs.length == 0 || !(certs[0] instanceof X509Certificate)) {
                return false;
            }
            X509Certificate leaf = (X509Certificate) certs[0];
            Collection<List<?>> sans = leaf.getSubjectAlternativeNames();
            if (sans == null) return false;
            for (List<?> entry : sans) {
                if (entry == null || entry.size() < 2) continue;
                Object type = entry.get(0);
                Object value = entry.get(1);
                if (type instanceof Integer && ((Integer) type) == 2 && value instanceof String) {
                    if (isOfficialTelegramSan((String) value)) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean isOfficialTelegramSan(String san) {
        if (san == null) return false;
        String s = san.trim().toLowerCase(Locale.US);
        while (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        if (s.isEmpty()) return false;
        return "*.web.telegram.org".equals(s)
                || "web.telegram.org".equals(s)
                || s.endsWith(".web.telegram.org")
                || "*.telegram.org".equals(s)
                || "telegram.org".equals(s)
                || "*.telesco.pe".equals(s)
                || "telesco.pe".equals(s);
    }

    static int selectConnectedSocketFragMode(int currentPreferred,
                                             boolean isNativeSocket,
                                             boolean cellular,
                                             boolean worked,
                                             int transportFailures) {
        int mode = currentPreferred;
        if (!isNativeSocket && isNativeFragMode(mode)) {
            mode = FRAG_TLS_RECORD_SNI;
        }
        if (mode == FRAG_TLS_RECORD_SNI && cellular && !worked && transportFailures > 0) {
            return FRAG_SPOOF_SNI_TLSREC;
        }
        return mode;
    }

    /**
     * Completes TLS + `/apiws` upgrade directly on an already-connected TCP socket (e.g. a live L3
     * recovery probe), avoiding a redundant second SYN RTT. Closes {@code tcpSocket} on failure.
     */
    public static WsSession dialWithConnectedSocket(Socket tcpSocket, String destHost, boolean preferMediaEdge) {
        if (tcpSocket == null) return null;
        int signedDc = ColgramTelegramDcAddresses.signedDcIdFor(destHost);
        if (signedDc == 0) {
            try { tcpSocket.close(); } catch (Throwable ignored) {}
            return null;
        }
        int normDc = Math.abs(signedDc);
        boolean media = preferMediaEdge || signedDc < 0;
        String ip = tcpSocket.getInetAddress() != null ? tcpSocket.getInetAddress().getHostAddress() : "";
        if (ip.isEmpty() || (DEFAULT_EDGE_IP.equals(ip) && !isSharedEdgeAllowedForDc(normDc))) {
            try { tcpSocket.close(); } catch (Throwable ignored) {}
            return null;
        }
        List<EdgeEndpoint> cands = candidateEndpointsFor(normDc, media);
        String realHost = primaryWssHostForSignedDc(media ? -normDc : normDc);
        for (EdgeEndpoint ep : cands) {
            if (ip.equals(ep.ip)) {
                realHost = ep.sniHost;
                break;
            }
        }
        int mode = selectConnectedSocketFragMode(
                preferredFragMode,
                tcpSocket instanceof ColgramNativeDesync.NativeSocket,
                cellularNetwork,
                workedOnNetwork,
                consecutiveTransportFailures.get());
        HandshakeResult res = tryHandshake(new DialedTcp(new EdgeEndpoint(ip, realHost), tcpSocket), normDc, media, mode, false);
        if (res.session != null) {
            return res.session;
        }
        return null;
    }

    private static HandshakeResult tryHandshake(DialedTcp tcp, int normDc, boolean media, int fragMode,
                                                boolean forPrewarm) {
        return tryHandshake(tcp, normDc, media, fragMode, forPrewarm, handshakeReadTimeoutMs());
    }

    private static HandshakeResult tryHandshake(DialedTcp tcp, int normDc, boolean media, int fragMode,
                                                boolean forPrewarm, int maxReadTimeoutMs) {
        final long startNs = System.nanoTime();
        boolean wrapperRejected = false;
        boolean hostnameMismatch = false;
        String ip = tcp.endpoint.ip;
        String realHost = tcp.endpoint.sniHost;
        int wireDcId = media ? -normDc : normDc;
        String tlsSni;
        if (fragMode == FRAG_NO_SNI_TLSREC) {
            tlsSni = ip;
        } else if (isSpoofSniFragMode(fragMode)) {
            tlsSni = pickSpoofSni(fragMode);
        } else {
            tlsSni = realHost;
        }
        SSLSocket ssl = null;
        try {
            SSLSocketFactory sf = ColgramNativeDesync.createEngineSslSocketFactory();
            Socket underlying = wrapSocketForMode(tcp.socket, tlsSni, fragMode);
            try {
                // Key TLS session tickets on realHost (per Telegram edge cluster) while overriding wire SNI via SSLParameters.
                ssl = (SSLSocket) sf.createSocket(underlying, realHost, 443, true);
            } catch (Throwable wrapErr) {
                if (fragMode == FRAG_NONE) throw wrapErr;
                wrapperRejected = true;
                throw wrapErr;
            }
            try {
                SSLParameters params = ssl.getSSLParameters();
                if (fragMode == FRAG_NO_SNI_TLSREC) {
                    params.setServerNames(Collections.<SNIServerName>emptyList());
                } else if (tlsSni != null && !ColgramDohResolver.isIpLiteral(tlsSni)) {
                    params.setServerNames(Collections.<SNIServerName>singletonList(new SNIHostName(tlsSni)));
                }
                ssl.setSSLParameters(params);
            } catch (Throwable ignored) {
            }
            ssl.setTcpNoDelay(true);
            int boundedReadMs = maxReadTimeoutMs > 0
                    ? Math.max(200, Math.min(handshakeReadTimeoutMs(), maxReadTimeoutMs))
                    : handshakeReadTimeoutMs();
            ssl.setSoTimeout(boundedReadMs);
            try {
                ssl.startHandshake();
            } catch (Throwable hsErr) {
                if (fragMode != FRAG_NONE && !(hsErr instanceof java.net.SocketTimeoutException)
                        && !(hsErr instanceof javax.net.ssl.SSLException)) {
                    wrapperRejected = true;
                }
                throw hsErr;
            }
            if (tcp.socket instanceof ColgramNativeDesync.NativeSocket) {
                ((ColgramNativeDesync.NativeSocket) tcp.socket).unclampWindow();
            }
            if (!verifyOfficialTelegramSession(ssl.getSession(), realHost)) {
                hostnameMismatch = true;
                throw new IOException("TLS cert not official Telegram edge for " + realHost);
            }
            OutputStream out = wrapBufferedOutput(ssl.getOutputStream());
            InputStream in = new BufferedInputStream(ssl.getInputStream(), WS_STREAM_BUFFER_BYTES);
            if (!upgradeWebSocket(in, out, realHost)) {
                throw new IOException("WebSocket upgrade rejected by " + ip + " (" + realHost + ")");
            }
            tuneConnectedSocket(tcp.socket, true, !media);
            tuneConnectedSocket(ssl, true, !media);
            ssl.setSoTimeout(0);
            try { tcp.socket.setSoTimeout(0); } catch (Throwable ignored) {}
            int bucket = bucketFor(normDc, media);
            int rttMs = (int) Math.max(1L, Math.min(60_000L, (System.nanoTime() - startNs) / 1_000_000L));
            lastHandshakeRttMs.set(rttMs);
            lastHandshakeRttUpdatedAtMs.set(poolNowMs());
            lastWorkingEdgeLabel = tcp.endpoint.toString();
            lastWorkingByDc.set(bucket, tcp.endpoint);
            lastSuccessAtByDc.set(bucket, poolNowMs());
            String epKey = tcp.endpoint.key();
            deprioritizedUntil.remove(epKey);
            endpointFailStrikes.remove(epKey);
            endpointFailWindowStartMs.remove(epKey);
            prewarmVerified = true;
            // CG50 P1-1: Defer workedOnNetwork=true & ColgramDpiBypass.onDirectLayer1Success()
            // until the first upstream MTProto RX byte arrives in ColgramDpiBypass!
            ColgramNetworkWinnerCache.recordWssWin(
                    ColgramDpiBypass.resolveAppContext(),
                    fragMode,
                    Math.floorMod(spoofSniCursor.get(), WHITELIST_SPOOF_SNIS.length),
                    ip,
                    rttMs);
            consecutiveTransportFailures.set(0);
            consecutiveFailuresByDc.set(bucket, 0);
            cooldownUntilByDc.set(bucket, 0L);
            Log.i(TAG, "WSS upgraded ok: " + tcp.endpoint + " tlsSni=" + tlsSni
                    + " fragMode=" + fragMode + " dc=" + normDc + " wireDc=" + wireDcId);
            return new HandshakeResult(new WsSession(normDc, wireDcId, ip, realHost, ssl, tcp.socket, in, out), false, false, false);
        } catch (Throwable t) {
            boolean timeoutSslOrEof = (t instanceof java.net.SocketTimeoutException)
                    || (t instanceof javax.net.ssl.SSLException)
                    || (t instanceof java.io.EOFException)
                    || (t instanceof java.io.IOException);
            if (!hostnameMismatch && timeoutSslOrEof && !forPrewarm) {
                consecutiveTransportFailures.incrementAndGet();
            }
            if (isSpoofSniFragMode(fragMode)) {
                spoofSniCursor.incrementAndGet();
            }
            logDebug("WSS handshake failed on " + ip + " (host=" + realHost + ", tlsSni=" + tlsSni
                    + ", fragMode=" + fragMode + "): " + t.getMessage());
            if (ssl != null) {
                try {
                    ssl.close();
                } catch (Throwable ignored) {
                }
            }
            try {
                tcp.socket.close();
            } catch (Throwable ignored) {
            }
            return new HandshakeResult(null, wrapperRejected, hostnameMismatch, timeoutSslOrEof);
        }
    }

    private static OutputStream wrapBufferedOutput(OutputStream rawOut) {
        if (rawOut == null || rawOut instanceof BufferedOutputStream) {
            return rawOut;
        }
        return new BufferedOutputStream(rawOut, WS_STREAM_BUFFER_BYTES);
    }

    /**
     * Primary official Telegram WebSocket hostname for a signed DC id:
     * {@code kws{abs}-1.web.telegram.org} for media ({@code < 0}) and
     * {@code kws{abs}.web.telegram.org} for generic ({@code > 0}).
     */
    public static String primaryWssHostForSignedDc(int signedDcId) {
        int norm = Obfuscated2FrameSplitter.normalizeDcId(signedDcId);
        if (norm < 1 || norm > 5) {
            return signedDcId < 0 ? "kws2-1.web.telegram.org" : "kws2.web.telegram.org";
        }
        return signedDcId < 0
                ? ("kws" + norm + "-1.web.telegram.org")
                : ("kws" + norm + ".web.telegram.org");
    }

    /** Primary official Telegram WebSocket hostname for DC 1..5 or media DC ids (-2, -4, 10002, -10004). */
    public static String primaryWssHostForDc(int dcId) {
        return primaryWssHostForDc(dcId, Obfuscated2FrameSplitter.isMediaDcId(dcId));
    }

    /** Primary official Telegram WebSocket hostname for a normalized DC and explicit media flag. */
    public static String primaryWssHostForDc(int dcId, boolean media) {
        int norm = Obfuscated2FrameSplitter.normalizeDcId(dcId);
        if (norm == 4 && !media) return "vesta.web.telegram.org";
        String[] hosts = hostCandidatesForDc(norm, media);
        return (hosts != null && hosts.length > 0) ? hosts[0] : "kws2.web.telegram.org";
    }

    /** Fallback non-media WebSocket hostname for a DC when media edge `kws{dc}-1` fails or stalls. */
    public static String fallbackWssHostForDc(int dcId) {
        int norm = Obfuscated2FrameSplitter.normalizeDcId(dcId);
        if (norm < 1 || norm > 5) return "kws2.web.telegram.org";
        return "kws" + norm + ".web.telegram.org";
    }

    /**
     * Completes a TLS 1.3 + WebSocket {@code /apiws} upgrade over an already-connected L3 relay
     * tunnel socket (e.g. segmented SOCKS5 {@code ATYP=0x03 kws*.web.telegram.org:443} or HTTP
     * {@code CONNECT}). Uses spoofed RU-whitelist SNI ({@code max.ru}/{@code vk.com}) + fragmented
     * TLS ClientHello to evade carrier TSPU SNI DPI inside plaintext SOCKS5 tunnels, while still
     * enforcing full CA + official Telegram SAN validation via {@link #verifyOfficialTelegramSession}.
     *
     * <p>Does NOT mark direct Layer-1 {@code workedOnNetwork} or clear L3-whitelist detection.
     */
    public static WsSession dialViaRelaySocket(Socket relayTcpSocket, int dcId,
                                               String realHost, String relayLabel) {
        return dialViaRelaySocket(relayTcpSocket, dcId, realHost, relayLabel, 0);
    }

    public static WsSession dialViaRelaySocket(Socket relayTcpSocket, int dcId,
                                               String realHost, String relayLabel,
                                               int maxHandshakeTimeoutMs) {
        int normDc = Obfuscated2FrameSplitter.normalizeDcId(dcId);
        if (relayTcpSocket == null || normDc < 1 || normDc > 5) return null;
        boolean media = Obfuscated2FrameSplitter.isMediaDcId(dcId);
        int wireDcId = media ? -normDc : normDc;
        String host = (realHost != null && !realHost.isEmpty()) ? realHost : primaryWssHostForSignedDc(wireDcId);
        String label = (relayLabel != null && !relayLabel.isEmpty()) ? relayLabel : host;
        boolean localMasqueRelay = label.startsWith("127.0.0.1:") || label.startsWith("[::1]:") || label.startsWith("localhost:");
        String tlsSni = localMasqueRelay ? host : pickSpoofSni(FRAG_SPOOF_SNI_TLSREC);
        SSLSocket ssl = null;
        try {
            relayTcpSocket.setTcpNoDelay(true);
            SSLSocketFactory sf = localMasqueRelay
                    ? (SSLSocketFactory) SSLSocketFactory.getDefault()
                    : ColgramNativeDesync.createEngineSslSocketFactory();
            Socket underlying = localMasqueRelay
                    ? relayTcpSocket
                    : new FragmentedHelloSocket(relayTcpSocket, tlsSni, FRAG_TCP_2BYTE_SNI);
            ssl = (SSLSocket) sf.createSocket(underlying, host, 443, true);
            try {
                SSLParameters params = ssl.getSSLParameters();
                if (tlsSni != null && !ColgramDohResolver.isIpLiteral(tlsSni)) {
                    params.setServerNames(Collections.<SNIServerName>singletonList(new SNIHostName(tlsSni)));
                }
                ssl.setSSLParameters(params);
            } catch (Throwable ignored) {}
            ssl.setTcpNoDelay(true);
            int baseTimeout = Math.max(localMasqueRelay ? 4500 : 3000, handshakeReadTimeoutMs());
            int effectiveTimeout = maxHandshakeTimeoutMs > 0
                    ? Math.max(250, Math.min(baseTimeout, maxHandshakeTimeoutMs))
                    : baseTimeout;
            ssl.setSoTimeout(effectiveTimeout);
            ssl.startHandshake();
            if (!verifyOfficialTelegramSession(ssl.getSession(), host)) {
                throw new IOException("TLS cert not official Telegram edge over relay for " + host);
            }
            OutputStream out = wrapBufferedOutput(ssl.getOutputStream());
            InputStream in = new BufferedInputStream(ssl.getInputStream(), WS_STREAM_BUFFER_BYTES);
            if (!upgradeWebSocket(in, out, host)) {
                throw new IOException("WebSocket upgrade rejected over relay " + label + " (" + host + ")");
            }
            tuneConnectedSocket(relayTcpSocket, true, !media);
            tuneConnectedSocket(ssl, true, !media);
            ssl.setSoTimeout(0);
            try { relayTcpSocket.setSoTimeout(0); } catch (Throwable ignored) {}
            try {
                Log.i(TAG, "WSS-over-L3-relay upgraded ok: relay=" + label + " host=" + host
                        + " tlsSni=" + tlsSni + " dc=" + normDc + " wireDc=" + wireDcId);
            } catch (Throwable ignored) {}
            return new WsSession(normDc, wireDcId, label, host, ssl, relayTcpSocket, in, out);
        } catch (Throwable t) {
            spoofSniCursor.incrementAndGet();
            try {
                logDebug("WSS-over-L3-relay failed relay=" + label + " host=" + host + ": " + t.getMessage());
            } catch (Throwable ignored) {}
            if (ssl != null) {
                try {
                    ssl.close();
                } catch (Throwable ignored) {}
            }
            try {
                relayTcpSocket.close();
            } catch (Throwable ignored) {}
            return null;
        }
    }

    public interface FrameConsumer {
        void onFrame(byte[] data, int off, int len) throws IOException;
    }

    /**
     * Stateful non-mutating MTProto transport packet boundary splitter for client-to-server
     * obfuscated2 streams.
     *
     * <p>Telegram's {@code /apiws} relay expects at most one complete MTProto packet per WebSocket
     * binary message; coalesced TCP writes (for example {@code msgs_ack + req_DH_params} sent
     * back-to-back during the MTProto handshake) otherwise drop the trailing packets silently.
     * We track a read-only shadow copy of the AES-CTR keystream to locate exact Abridged /
     * Intermediate / PaddedIntermediate boundaries while forwarding the original ciphertext bytes
     * verbatim.
     */
    public static final class Obfuscated2FrameSplitter {
        private static final int RESET_BUFFER_THRESHOLD = 65536;

        private final int proto;
        private final Cipher shadowCtr;
        private final int rawDcId;
        private final byte[] hdrPlain = new byte[4];
        private int hdrFilled = 0;
        private int payloadRemaining = -1;
        private boolean fallbackPassthrough = false;
        private byte[] plainScratch = new byte[4096];
        private byte[] txBuf = new byte[2048];
        private int txLen = 0;

        private Obfuscated2FrameSplitter(int proto, Cipher shadowCtr, int rawDcId) {
            this.proto = proto;
            this.shadowCtr = shadowCtr;
            this.rawDcId = rawDcId;
        }

        public static int normalizeDcId(int rawDc) {
            int absDc = Math.abs(rawDc);
            if (absDc >= 10000) absDc -= 10000;
            return (absDc >= 1 && absDc <= 5) ? absDc : 0;
        }

        public static boolean isMediaDcId(int rawDc) {
            return rawDc < 0 || Math.abs(rawDc) >= 10000;
        }

        public int rawDcId() {
            return rawDcId;
        }

        public boolean isMediaSession() {
            return isMediaDcId(rawDcId);
        }

        public static Obfuscated2FrameSplitter create(byte[] initBuf, int initLen, int dcId) {
            return create(initBuf, initLen, dcId, false);
        }

        public static Obfuscated2FrameSplitter create(byte[] initBuf, int initLen, int dcId,
                                                      boolean forcePatchDc) {
            return initAndPatch(initBuf, initLen, dcId, forcePatchDc);
        }

        private static Obfuscated2FrameSplitter initAndPatch(byte[] data, int length, int dcId,
                                                             boolean forcePatchDc) {
            if (data == null || length < 64 || normalizeDcId(dcId) <= 0) return null;
            try {
                byte[] key = new byte[32];
                byte[] iv = new byte[16];
                System.arraycopy(data, 8, key, 0, 32);
                System.arraycopy(data, 40, iv, 0, 16);
                Cipher ctr = Cipher.getInstance("AES/CTR/NoPadding");
                ctr.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
                byte[] ks = ctr.update(new byte[64]);
                if (ks == null || ks.length < 64) return null;
                int p0 = (data[56] ^ ks[56]) & 0xff;
                int p1 = (data[57] ^ ks[57]) & 0xff;
                int p2 = (data[58] ^ ks[58]) & 0xff;
                int p3 = (data[59] ^ ks[59]) & 0xff;
                if (p0 != p1 || p1 != p2 || p2 != p3) return null;
                if (p0 != 0xef && p0 != 0xdd && p0 != 0xee) return null;
                int existingRawDc = (short) (((data[60] ^ ks[60]) & 0xff)
                        | (((data[61] ^ ks[61]) & 0xff) << 8));
                int effectiveRawDc = existingRawDc;
                int existingNormDc = normalizeDcId(existingRawDc);
                int targetNormDc = normalizeDcId(dcId);
                // Preserve any already-valid signed DC id (+dc Main OR -dc Media) from tgnet
                // whenever it targets the same normalized DC (1..5): never corrupt Main-DC +4 into
                // Media-DC -4 on ambiguous IPs (e.g. 149.154.167.92) or Media-DC -4 into +4.
                boolean preserveValidSameDcSign = existingNormDc > 0 && existingNormDc == targetNormDc;
                if (!preserveValidSameDcSign
                        && ((forcePatchDc && targetNormDc > 0) || existingNormDc <= 0)) {
                    data[60] = (byte) ((dcId & 0xff) ^ (ks[60] & 0xff));
                    data[61] = (byte) (((dcId >> 8) & 0xff) ^ (ks[61] & 0xff));
                    effectiveRawDc = (short) dcId;
                }
                return new Obfuscated2FrameSplitter(p0, ctr, effectiveRawDc);
            } catch (Throwable t) {
                return null;
            }
        }

        public synchronized void feedInitAndTail(byte[] initBuf, int initLen, FrameConsumer sink)
                throws IOException {
            sink.onFrame(initBuf, 0, 64);
            if (initLen > 64) {
                feed(initBuf, 64, initLen - 64, sink);
            }
        }

        public synchronized void feedInitAndTailToSession(byte[] initBuf, int initLen, WsSession session)
                throws IOException {
            if (initLen <= 64) {
                session.sendBinary(initBuf, 0, 64);
                return;
            }
            session.sendBinaryUnflushed(initBuf, 0, 64);
            feed(initBuf, 64, initLen - 64, session::sendBinaryUnflushed);
            session.flushOut();
        }

        public synchronized void feedToSession(byte[] data, int off, int len, WsSession session)
                throws IOException {
            if (len <= 0) return;
            feed(data, off, len, session::sendBinaryUnflushed);
            session.flushOut();
        }

        private void appendTx(byte b) {
            if (txLen + 1 > txBuf.length) {
                growTx(txLen + 1);
            }
            txBuf[txLen++] = b;
        }

        private void appendTx(byte[] data, int off, int count) {
            if (count <= 0) return;
            if (txLen + count > txBuf.length) {
                growTx(txLen + count);
            }
            System.arraycopy(data, off, txBuf, txLen, count);
            txLen += count;
        }

        private void growTx(int needed) {
            int cap = txBuf.length;
            while (cap < needed) cap = cap * 2;
            byte[] next = new byte[cap];
            if (txLen > 0) System.arraycopy(txBuf, 0, next, 0, txLen);
            txBuf = next;
        }

        public synchronized void feed(byte[] data, int off, int len, FrameConsumer sink)
                throws IOException {
            if (len <= 0) return;
            if (fallbackPassthrough) {
                flushPartialAndRaw(data, off, len, sink);
                return;
            }
            if (plainScratch.length < len) {
                plainScratch = new byte[Math.max(len, plainScratch.length * 2)];
            }
            int produced;
            try {
                produced = shadowCtr.update(data, off, len, plainScratch, 0);
            } catch (Throwable err) {
                fallbackPassthrough = true;
                flushPartialAndRaw(data, off, len, sink);
                return;
            }
            if (produced != len) {
                fallbackPassthrough = true;
                flushPartialAndRaw(data, off, len, sink);
                return;
            }

            int pos = 0;
            while (pos < len) {
                if (payloadRemaining < 0) {
                    int hdrBytePos = pos;
                    byte cByte = data[off + pos];
                    byte pByte = plainScratch[pos];
                    pos++;
                    appendTx(cByte);
                    hdrPlain[hdrFilled++] = pByte;

                    if (hdrFilled == 1 && proto == 0xef) {
                        int low7 = (pByte & 0xff) & 0x7f;
                        if (low7 == 0) {
                            fallbackPassthrough = true;
                            flushPartialAndRaw(data, off + pos, len - pos, sink);
                            return;
                        }
                        if (low7 != 0x7f) {
                            payloadRemaining = low7 * 4;
                            hdrFilled = 0;
                        }
                    } else if (hdrFilled == 4) {
                        int hInt = (hdrPlain[0] & 0xff)
                                | ((hdrPlain[1] & 0xff) << 8)
                                | ((hdrPlain[2] & 0xff) << 16)
                                | ((hdrPlain[3] & 0xff) << 24);
                        int payloadBytes;
                        if (proto == 0xef) {
                            int words = (hInt >>> 8) & 0xffffff;
                            payloadBytes = words * 4;
                        } else {
                            payloadBytes = hInt & 0x7fffffff;
                        }
                        if (payloadBytes <= 0 || payloadBytes > MAX_PACKET_BYTES) {
                            fallbackPassthrough = true;
                            flushPartialAndRaw(data, off + pos, len - pos, sink);
                            return;
                        }
                        payloadRemaining = payloadBytes;
                        hdrFilled = 0;
                    }
                    // Fast zero-copy path when complete payload sits contiguously after its header
                    if (payloadRemaining > 0 && txLen <= 4 && (pos + payloadRemaining <= len)) {
                        int hdrStart = hdrBytePos - (txLen - 1);
                        if (hdrStart >= 0) {
                            int fullLen = txLen + payloadRemaining;
                            pos += payloadRemaining;
                            payloadRemaining = -1;
                            txLen = 0;
                            sink.onFrame(data, off + hdrStart, fullLen);
                            continue;
                        }
                    }
                } else {
                    int take = Math.min(payloadRemaining, len - pos);
                    appendTx(data, off + pos, take);
                    pos += take;
                    payloadRemaining -= take;
                    if (payloadRemaining == 0) {
                        payloadRemaining = -1;
                        emitPacket(sink);
                    }
                }
            }
        }

        private void emitPacket(FrameConsumer sink) throws IOException {
            int outLen = txLen;
            txLen = 0;
            sink.onFrame(txBuf, 0, outLen);
            if (txBuf.length > RESET_BUFFER_THRESHOLD) {
                txBuf = new byte[4096];
            }
        }

        private void flushPartialAndRaw(byte[] data, int off, int len, FrameConsumer sink)
                throws IOException {
            if (txLen > 0) {
                int pendingLen = txLen;
                txLen = 0;
                sink.onFrame(txBuf, 0, pendingLen);
                if (txBuf.length > RESET_BUFFER_THRESHOLD) {
                    txBuf = new byte[4096];
                }
            }
            if (len > 0) {
                sink.onFrame(data, off, len);
            }
        }
    }

    /** True when raw DC id represents a media / CDN session (`-2`, `-4`, `10002`, `-10004`). */
    public static boolean isMediaDcId(int rawDc) {
        return Obfuscated2FrameSplitter.isMediaDcId(rawDc);
    }

    /** Extracts signed obfuscated2 raw DC id (`-2`, `-4`, `10002`, `-10004`, `1..5`) without mutating. */
    public static int extractRawDcFromObfuscated2(byte[] data, int length) {
        if (data == null || length < 64) return 0;
        try {
            byte[] key = new byte[32];
            byte[] iv = new byte[16];
            System.arraycopy(data, 8, key, 0, 32);
            System.arraycopy(data, 40, iv, 0, 16);
            Cipher ctr = Cipher.getInstance("AES/CTR/NoPadding");
            ctr.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            byte[] ks = ctr.update(new byte[64]);
            if (ks == null || ks.length < 64) return 0;
            int p0 = (data[56] ^ ks[56]) & 0xff;
            int p1 = (data[57] ^ ks[57]) & 0xff;
            int p2 = (data[58] ^ ks[58]) & 0xff;
            int p3 = (data[59] ^ ks[59]) & 0xff;
            if (p0 != p1 || p1 != p2 || p2 != p3) return 0;
            if (p0 != 0xef && p0 != 0xdd && p0 != 0xee) return 0;
            return (short) (((data[60] ^ ks[60]) & 0xff) | (((data[61] ^ ks[61]) & 0xff) << 8));
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /**
     * Validate un-secreted obfuscated2 from `tgnet` (`useSecret == 0`) and inject `dc_id` into
     * bytes `[60..61]` without disturbing the AES-CTR keystream from byte `64` onward.
     * Existing valid positive or media DC ids (`-2`, `-4`, `10002`, `-10004`) are preserved verbatim.
     */
    public static boolean patchObfuscated2Header(byte[] data, int length, int dcId) {
        return Obfuscated2FrameSplitter.initAndPatch(data, length, dcId, false) != null;
    }

    private static void tuneConnectedSocket(Socket s) {
        tuneConnectedSocket(s, true, true);
    }

    private static void tuneConnectedSocket(Socket s, boolean applyCellularKeepalive) {
        tuneConnectedSocket(s, applyCellularKeepalive, true);
    }

    private static void tuneConnectedSocket(Socket s, boolean applyCellularKeepalive, boolean mainDc) {
        if (s == null) return;
        try { s.setTcpNoDelay(true); } catch (Throwable ignored) {}
        try { s.setKeepAlive(true); } catch (Throwable ignored) {}
        try { s.setReceiveBufferSize(WS_SOCKET_BUFFER_BYTES); } catch (Throwable ignored) {}
        try { s.setSendBufferSize(WS_SOCKET_BUFFER_BYTES); } catch (Throwable ignored) {}
        if (applyCellularKeepalive) {
            if (s instanceof ColgramNativeDesync.NativeSocket) {
                applyAdaptiveWsKeepalive((ColgramNativeDesync.NativeSocket) s, mainDc);
            } else if (!(s instanceof SSLSocket)) {
                applyAdaptiveWsKeepaliveToSocket(s, mainDc);
            }
        }
    }

    static void applyAdaptiveWsKeepalive(ColgramNativeDesync.NativeSocket ns) {
        applyAdaptiveWsKeepalive(ns, true);
    }

    static void applyAdaptiveWsKeepalive(ColgramNativeDesync.NativeSocket ns, boolean mainDc) {
        if (ns == null) return;
        boolean sysWide = ColgramDpiBypass.activeSystemDpiVpn() != null;
        int mode = cellularNetwork ? ColgramDpiBypass.cellularKeepaliveMode(sysWide)
                : ColgramDpiBypass.KEEPALIVE_MODE_ACTIVE;
        int[] p = ColgramDpiBypass.keepaliveParamsForMode(cellularNetwork, mode, mainDc);
        ns.setKeepalive(p[0], p[1], p[2], p[3]);
    }

    static void applyAdaptiveWsKeepaliveToSocket(Socket s) {
        applyAdaptiveWsKeepaliveToSocket(s, true);
    }

    static void applyAdaptiveWsKeepaliveToSocket(Socket s, boolean mainDc) {
        if (s == null || s.isClosed()) return;
        boolean sysWide = ColgramDpiBypass.activeSystemDpiVpn() != null;
        int mode = cellularNetwork ? ColgramDpiBypass.cellularKeepaliveMode(sysWide)
                : ColgramDpiBypass.KEEPALIVE_MODE_ACTIVE;
        int[] p = ColgramDpiBypass.keepaliveParamsForMode(cellularNetwork, mode, mainDc);
        ColgramNativeDesync.applySocketKeepalive(s, p[0], p[1], p[2], p[3]);
    }

    public static long pumpUpstreamFrames(WsSession session, OutputStream clientOut,
                                          OnBytes onReply) throws IOException {
        return pumpUpstreamFrames(session, clientOut, onReply, null);
    }

    public static long pumpUpstreamFrames(WsSession session, OutputStream clientOut,
                                          OnBytes onReply, Runnable onControlActivity) throws IOException {
        long total = 0L;
        byte[] buf = ColgramDpiBypass.borrowHighSpeedRelayBuffer();
        byte[] maskBuf = new byte[4];
        try {
            InputStream in = session.in;
            if (!(in instanceof BufferedInputStream) && !(in instanceof ByteArrayInputStream)) {
                in = new BufferedInputStream(in, WS_STREAM_BUFFER_BYTES);
            }
            boolean inFragmentedData = false;
            int unflushedBytes = 0;
            if (session.socket != null) {
                try { session.socket.setSoTimeout(0); } catch (Throwable ignored) {}
            }
            if (session.rawSocket != null && session.rawSocket != session.socket) {
                try { session.rawSocket.setSoTimeout(0); } catch (Throwable ignored) {}
            }
            while (true) {
                int b0 = in.read();
                if (b0 < 0) break;
                int b1 = in.read();
                if (b1 < 0) break;
                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0f;
                boolean masked = (b1 & 0x80) != 0;
                long payloadLen = b1 & 0x7f;
                if (payloadLen == 126) {
                    int hi = readUnsignedByte(in);
                    int lo = readUnsignedByte(in);
                    payloadLen = (hi << 8) | lo;
                } else if (payloadLen == 127) {
                    payloadLen = 0L;
                    for (int i = 0; i < 8; i++) {
                        payloadLen = (payloadLen << 8) | readUnsignedByte(in);
                    }
                    if (payloadLen < 0L) throw new IOException("Invalid WS frame length");
                }
                byte[] mask = null;
                if (masked) {
                    readFully(in, maskBuf, 4);
                    mask = maskBuf;
                }

                if (opcode >= 0x8 && (!fin || payloadLen > 125L)) {
                    drainPayload(in, payloadLen);
                    session.sendClose();
                    break;
                }
                if (opcode == 0x8) {
                    try {
                        logDebug("WS close frame from " + session.edgeIp + " payloadLen=" + payloadLen);
                    } catch (Throwable ignored) {}
                    drainPayload(in, payloadLen);
                    session.sendClose();
                    break;
                }
                if (opcode == 0x9) {
                    int ctrlLen = (int) Math.min(payloadLen, 125L);
                    byte[] ctrl = new byte[ctrlLen];
                    if (ctrlLen > 0) readFully(in, ctrl, ctrlLen);
                    if (mask != null && ctrlLen > 0) unmask(ctrl, 0, ctrlLen, mask, 0);
                    if (payloadLen > ctrlLen) drainPayload(in, payloadLen - ctrlLen);
                    session.recordUpstreamActivityAt(ColgramDpiBypass.safeElapsedRealtime());
                    WsSession.dispatchPongAsync(session, ctrl, ctrlLen);
                    if (onControlActivity != null) onControlActivity.run();
                    continue;
                }
                if (opcode == 0xA) {
                    drainPayload(in, payloadLen);
                    session.recordUpstreamActivityAt(ColgramDpiBypass.safeElapsedRealtime());
                    if (onControlActivity != null) onControlActivity.run();
                    continue;
                }
                if (opcode == 0x0) {
                    if (!inFragmentedData) {
                        drainPayload(in, payloadLen);
                        continue;
                    }
                    if (fin) inFragmentedData = false;
                } else if (opcode == 0x1 || opcode == 0x2) {
                    inFragmentedData = !fin;
                } else {
                    drainPayload(in, payloadLen);
                    continue;
                }

                long left = payloadLen;
                int maskOffset = 0;
                while (left > 0L) {
                    int toRead = (int) Math.min(left, buf.length);
                    int n = in.read(buf, 0, toRead);
                    if (n < 0) throw new EOFException("WS frame truncated");
                    if (mask != null) {
                        unmask(buf, 0, n, mask, maskOffset);
                        maskOffset = (maskOffset + n) & 3;
                    }
                    clientOut.write(buf, 0, n);
                    total += n;
                    unflushedBytes += n;
                    left -= n;
                    session.recordUpstreamActivityAt(ColgramDpiBypass.safeElapsedRealtime());
                    if (onReply != null) onReply.onBytes(n);
                }
                if ((fin && !inFragmentedData) || unflushedBytes >= WS_STREAM_BUFFER_BYTES) {
                    clientOut.flush();
                    unflushedBytes = 0;
                }
            }
            clientOut.flush();
            return total;
        } finally {
            ColgramDpiBypass.recycleHighSpeedRelayBuffer(buf);
        }
    }

    public interface OnBytes {
        void onBytes(int count);
    }

    private static String[] dcHosts(int dcId) {
        return hostCandidatesForDc(dcId, Obfuscated2FrameSplitter.isMediaDcId(dcId));
    }

    private static String[] dcHosts(int dcId, boolean media) {
        return hostCandidatesForDc(dcId, media);
    }

    static String[] hostCandidatesForDc(int normDc, boolean media) {
        int norm = Obfuscated2FrameSplitter.normalizeDcId(normDc);
        if (norm == 0) norm = normDc;
        switch (norm) {
            case 1:
                return media
                        ? new String[]{"kws1-1.web.telegram.org", "kws1.web.telegram.org", "zws1.web.telegram.org", "pluto.web.telegram.org"}
                        : new String[]{"kws1.web.telegram.org", "kws1-1.web.telegram.org", "zws1.web.telegram.org", "pluto.web.telegram.org"};
            case 2:
                return media
                        ? new String[]{"kws2-1.web.telegram.org", "kws2.web.telegram.org", "zws2.web.telegram.org", "venus.web.telegram.org"}
                        : new String[]{"kws2.web.telegram.org", "kws2-1.web.telegram.org", "zws2.web.telegram.org", "venus.web.telegram.org"};
            case 3:
                return media
                        ? new String[]{"kws3-1.web.telegram.org", "kws3.web.telegram.org", "zws3.web.telegram.org", "aurora.web.telegram.org"}
                        : new String[]{"kws3.web.telegram.org", "kws3-1.web.telegram.org", "zws3.web.telegram.org", "aurora.web.telegram.org"};
            case 4:
                return media
                        ? new String[]{"kws4-1.web.telegram.org", "kws4.web.telegram.org", "vesta.web.telegram.org", "zws4.web.telegram.org"}
                        : new String[]{"kws4.web.telegram.org", "vesta.web.telegram.org", "kws4-1.web.telegram.org", "zws4.web.telegram.org"};
            case 5:
                return media
                        ? new String[]{"kws5-1.web.telegram.org", "kws5.web.telegram.org", "zws5.web.telegram.org", "flora.web.telegram.org"}
                        : new String[]{"kws5.web.telegram.org", "kws5-1.web.telegram.org", "zws5.web.telegram.org", "flora.web.telegram.org"};
            default:
                return media
                        ? new String[]{"kws2-1.web.telegram.org", "kws2.web.telegram.org", "vesta.web.telegram.org"}
                        : new String[]{"kws2.web.telegram.org", "kws2-1.web.telegram.org", "vesta.web.telegram.org"};
        }
    }

    private static String[] sharedEdgeHostsForDc(int dcId) {
        return sharedEdgeHostsForDc(dcId, Obfuscated2FrameSplitter.isMediaDcId(dcId));
    }

    private static String[] sharedEdgeHostsForDc(int dcId, boolean media) {
        int norm = Obfuscated2FrameSplitter.normalizeDcId(dcId);
        if (norm == 2) {
            return media
                    ? new String[]{"kws2-1.web.telegram.org", "kws2.web.telegram.org", "zws2.web.telegram.org", "venus.web.telegram.org"}
                    : SHARED_EDGE_HOSTS_DC2;
        }
        if (norm == 4) {
            return media
                    ? new String[]{"kws4-1.web.telegram.org", "kws4.web.telegram.org", "vesta.web.telegram.org", "zws4.web.telegram.org"}
                    : SHARED_EDGE_HOSTS_DC4;
        }
        return new String[0];
    }

    private static boolean isSharedEdgeSniForDc(String sniHost, int dcId) {
        if (sniHost == null) return false;
        for (String host : sharedEdgeHostsForDc(dcId)) {
            if (host.equalsIgnoreCase(sniHost)) return true;
        }
        return false;
    }

    /**
     * Wraps the underlying plain TCP socket during TLS handshake so the very first TLS ClientHello
     * record is segmented at the SNI/record boundary via {@link ColgramTlsMimic#fragment(byte[])},
     * bypassing SNI inspection without altering any byte of the TLS transcript.
     */
    private static final class FragmentedHelloSocket extends Socket {
        private final Socket delegate;
        private final String sniHost;
        private final int fragMode;
        private volatile OutputStream wrappedOut;

        FragmentedHelloSocket(Socket delegate, String sniHost, int fragMode) {
            this.delegate = delegate;
            this.sniHost = sniHost;
            this.fragMode = fragMode;
        }

        @Override public java.io.InputStream getInputStream() throws IOException { return delegate.getInputStream(); }
        @Override public void connect(java.net.SocketAddress endpoint, int timeout) throws IOException { delegate.connect(endpoint, timeout); }
        @Override public boolean isConnected() { return delegate.isConnected(); }
        @Override public boolean isBound() { return delegate.isBound(); }
        @Override public boolean isClosed() { return delegate.isClosed(); }
        @Override public boolean isInputShutdown() { return delegate.isInputShutdown(); }
        @Override public boolean isOutputShutdown() { return delegate.isOutputShutdown(); }
        @Override public void shutdownInput() throws IOException { delegate.shutdownInput(); }
        @Override public void shutdownOutput() throws IOException { delegate.shutdownOutput(); }
        @Override public void setSoTimeout(int timeout) throws java.net.SocketException { delegate.setSoTimeout(timeout); }
        @Override public int getSoTimeout() throws java.net.SocketException { return delegate.getSoTimeout(); }
        @Override public void setTcpNoDelay(boolean on) throws java.net.SocketException { delegate.setTcpNoDelay(on); }
        @Override public boolean getTcpNoDelay() throws java.net.SocketException { return delegate.getTcpNoDelay(); }
        @Override public void setSendBufferSize(int size) throws java.net.SocketException { delegate.setSendBufferSize(size); }
        @Override public int getSendBufferSize() throws java.net.SocketException { return delegate.getSendBufferSize(); }
        @Override public void setReceiveBufferSize(int size) throws java.net.SocketException { delegate.setReceiveBufferSize(size); }
        @Override public int getReceiveBufferSize() throws java.net.SocketException { return delegate.getReceiveBufferSize(); }
        @Override public void setKeepAlive(boolean on) throws java.net.SocketException { delegate.setKeepAlive(on); }
        @Override public boolean getKeepAlive() throws java.net.SocketException { return delegate.getKeepAlive(); }
        @Override public void setSoLinger(boolean on, int linger) throws java.net.SocketException { delegate.setSoLinger(on, linger); }
        @Override public int getSoLinger() throws java.net.SocketException { return delegate.getSoLinger(); }
        @Override public void setReuseAddress(boolean on) throws java.net.SocketException { delegate.setReuseAddress(on); }
        @Override public boolean getReuseAddress() throws java.net.SocketException { return delegate.getReuseAddress(); }
        @Override public void setOOBInline(boolean on) throws java.net.SocketException { delegate.setOOBInline(on); }
        @Override public boolean getOOBInline() throws java.net.SocketException { return delegate.getOOBInline(); }
        @Override public java.net.InetAddress getInetAddress() { return delegate.getInetAddress(); }
        @Override public int getPort() { return delegate.getPort(); }
        @Override public java.net.InetAddress getLocalAddress() { return delegate.getLocalAddress(); }
        @Override public int getLocalPort() { return delegate.getLocalPort(); }
        @Override public java.net.SocketAddress getRemoteSocketAddress() { return delegate.getRemoteSocketAddress(); }
        @Override public java.net.SocketAddress getLocalSocketAddress() { return delegate.getLocalSocketAddress(); }
        @Override public void close() throws IOException { delegate.close(); }

        @Override
        public OutputStream getOutputStream() throws IOException {
            OutputStream existing = wrappedOut;
            if (existing != null) return existing;
            final OutputStream raw = delegate.getOutputStream();
            OutputStream fresh = new OutputStream() {
                private boolean firstHelloSent;

                @Override
                public synchronized void write(int b) throws IOException {
                    write(new byte[]{(byte) b}, 0, 1);
                }

                @Override
                public synchronized void write(byte[] b, int off, int len) throws IOException {
                    if (!firstHelloSent && len >= 11 && (b[off] & 0xFF) == 22 && b[off + 1] == 3 && (b[off + 5] & 0xFF) == 1) {
                        firstHelloSent = true;
                        byte[] copy = new byte[len];
                        System.arraycopy(b, off, copy, 0, len);
                        if (fragMode == FRAG_TCP_2BYTE_SNI) {
                            // Proven on MegaFon/Yota LTE inside plaintext SOCKS5: split TLS
                            // ClientHello into 2-record TLS SNI fragments + 2-byte TCP writes across SNI.
                            byte[][] recs = ColgramTlsMimic.splitTlsRecordAtSni(copy, 2);
                            if (recs != null && recs.length >= 2) {
                                byte[] r0 = recs[0];
                                int headCut = Math.min(r0.length, 6);
                                for (int pos = 0; pos < headCut; pos += 2) {
                                    raw.write(r0, pos, Math.min(2, headCut - pos));
                                    raw.flush();
                                }
                                if (headCut < r0.length) {
                                    raw.write(r0, headCut, r0.length - headCut);
                                    raw.flush();
                                }
                                for (int r = 1; r < recs.length; r++) {
                                    raw.write(recs[r]);
                                    raw.flush();
                                }
                                return;
                            }
                            int[] sniSpan = ColgramTlsMimic.findTlsSniSpan(copy, copy.length);
                            int segEnd = sniSpan != null ? Math.min(copy.length, sniSpan[1]) : Math.min(copy.length, 64);
                            int segStart = sniSpan != null ? Math.max(0, sniSpan[0] - 2) : 0;
                            if (segStart > 0) {
                                raw.write(copy, 0, segStart);
                                raw.flush();
                            }
                            for (int pos = segStart; pos < segEnd; pos += 2) {
                                raw.write(copy, pos, Math.min(2, segEnd - pos));
                                raw.flush();
                            }
                            if (segEnd < copy.length) {
                                raw.write(copy, segEnd, copy.length - segEnd);
                                raw.flush();
                            }
                            return;
                        }
                        byte[][] pieces = null;
                        if (fragMode == FRAG_TLS_RECORD_SNI
                                || fragMode == FRAG_SPOOF_SNI_TLSREC
                                || fragMode == FRAG_SPOOF_SNI_ALT
                                || fragMode == FRAG_NO_SNI_TLSREC) {
                            pieces = ColgramTlsMimic.splitTlsRecordAtSni(copy, 2);
                        }
                        if (pieces == null) {
                            pieces = ColgramTlsMimic.fragment(copy, new java.util.Random());
                        }
                        for (int i = 0; i < pieces.length; i++) {
                            raw.write(pieces[i]);
                            raw.flush();
                        }
                        return;
                    }
                    firstHelloSent = true;
                    raw.write(b, off, len);
                }

                @Override public void flush() throws IOException { raw.flush(); }
                @Override public void close() throws IOException { raw.close(); }
            };
            wrappedOut = fresh;
            return fresh;
        }
    }

    static void recordFailure(int dcId) {
        recordFailure(Obfuscated2FrameSplitter.normalizeDcId(dcId), Obfuscated2FrameSplitter.isMediaDcId(dcId));
    }

    static void recordFailure(int normDc, boolean media) {
        int bucket = bucketFor(normDc, media);
        if (consecutiveFailuresByDc.incrementAndGet(bucket) >= 5) {
            cooldownUntilByDc.set(bucket, poolNowMs() + FAILURE_COOLDOWN_MS);
            consecutiveFailuresByDc.set(bucket, 0);
        }
    }

    static boolean isInCooldown(int dcId) {
        return isInCooldown(Obfuscated2FrameSplitter.normalizeDcId(dcId), Obfuscated2FrameSplitter.isMediaDcId(dcId));
    }

    static boolean isInCooldown(int normDc, boolean media) {
        return poolNowMs() < cooldownUntilByDc.get(bucketFor(normDc, media));
    }

    private static Set<String> activeDeprioritizedKeys(long now) {
        if (deprioritizedUntil.isEmpty()) return Collections.emptySet();
        Set<String> active = new LinkedHashSet<>();
        for (Map.Entry<String, Long> e : deprioritizedUntil.entrySet()) {
            Long until = e.getValue();
            if (until == null || until <= now) {
                deprioritizedUntil.remove(e.getKey(), until);
            } else {
                active.add(e.getKey());
            }
        }
        return active;
    }

    private static List<EdgeEndpoint> candidateEndpointsFor(int dcId) {
        return candidateEndpointsFor(dcId, Obfuscated2FrameSplitter.isMediaDcId(dcId));
    }

    private static boolean isIncludeIpv6Current() {
        boolean isProtected = ColgramDpiBypass.activeSystemDpiVpn() != null;
        return ColgramDohResolver.hasRoutableIpv6ForCurrentSocket(isProtected)
                || (isIpv6BypassEnabledSafe() && (isProtected || !ColgramDpiBypass.isOverlayVpnActive()));
    }

    static boolean shouldSkipBackgroundCellularBulkDnsRefresh(
            boolean inForeground, boolean cellular, boolean hasCachedOrFallbackEndpoints) {
        return !inForeground && cellular && hasCachedOrFallbackEndpoints;
    }

    private static List<EdgeEndpoint> candidateEndpointsFor(int dcId, boolean media) {
        long monoNow = poolNowMs();
        long now = System.currentTimeMillis();
        int bucket = bucketFor(dcId, media);
        List<EdgeEndpoint> candidates = buildCandidateEndpoints(dcId, lastWorkingByDc.get(bucket), perHostIps,
                activeDeprioritizedKeys(monoNow), media, isIncludeIpv6Current());
        boolean isCell = cellularNetwork || ColgramDpiBypass.isCellularNetwork();
        int normDc = Obfuscated2FrameSplitter.normalizeDcId(dcId);
        if (media && isCell && normDc >= 1 && normDc <= 5) {
            String mediaHost = "kws" + normDc + "-1.web.telegram.org";
            List<String> cachedMediaIps = perHostIps.get(mediaHost);
            if (cachedMediaIps == null || cachedMediaIps.isEmpty()) {
                triggerSingleHostDnsRefreshAsync(mediaHost);
            }
        }
        boolean skipBgBulkRefresh = shouldSkipBackgroundCellularBulkDnsRefresh(
                isForegroundActiveForPrewarm(),
                ColgramDpiBypass.isCellularNetwork(),
                !candidates.isEmpty());
        if (!skipBgBulkRefresh && now >= nextDnsRefreshAllowedAt && now - resolvedAt > DNS_CACHE_TTL_MS
                && refreshInFlight.compareAndSet(false, true)) {
            try {
                DNS_REFRESH_POOL.execute(ColgramTelegramWsBridge::refreshResolvedIps);
            } catch (Throwable rejected) {
                refreshInFlight.set(false);
            }
        }
        return candidates;
    }

    /**
     * Pair each candidate IP strictly with an SNI/Host hostname belonging to {@code dcId}.
     * Telegram's shared European WebSocket edge ({@code 149.154.167.220}) enforces strict Host->DC
     * routing during {@code PQInnerDataDc} (returning MTProto error {@code -444} if e.g. DC2
     * traffic is sent over {@code vesta}/{@code kws4} or DC4 traffic over {@code kws2}).
     *
     * <p>For DC2/DC4, proven {@code 149.154.167.220} is ALWAYS ranked ahead of foreign DoH answers
     * (such as post-SYN blackholed {@code 149.154.167.99}).
     */
    static List<EdgeEndpoint> buildCandidateEndpoints(
            int dcId,
            EdgeEndpoint lastWorking,
            Map<String, List<String>> hostIps,
            Set<String> deprioritizedKeys) {
        return buildCandidateEndpoints(dcId, lastWorking, hostIps, deprioritizedKeys,
                Obfuscated2FrameSplitter.isMediaDcId(dcId), true);
    }

    static List<EdgeEndpoint> buildCandidateEndpoints(
            int dcId,
            EdgeEndpoint lastWorking,
            Map<String, List<String>> hostIps,
            Set<String> deprioritizedKeys,
            boolean media) {
        return buildCandidateEndpoints(dcId, lastWorking, hostIps, deprioritizedKeys, media, true);
    }

    /**
     * Only DC2 and DC4 share Telegram's European edge {@code 149.154.167.220}; routing DC1/DC3/DC5
     * to {@code .220} causes HTTP 302 redirects / MTProto -444 stalls and must ALWAYS be forbidden.
     */
    static boolean isSharedEdgeAllowedForDc(int dcId) {
        int norm = Obfuscated2FrameSplitter.normalizeDcId(dcId);
        return norm == 2 || norm == 4;
    }

    static List<EdgeEndpoint> buildCandidateEndpoints(
            int dcId,
            EdgeEndpoint lastWorking,
            Map<String, List<String>> hostIps,
            Set<String> deprioritizedKeys,
            boolean media,
            boolean includeIpv6) {
        LinkedHashMap<String, EdgeEndpoint> ordered = new LinkedHashMap<>();
        Set<String> skipped = deprioritizedKeys == null ? Collections.emptySet() : deprioritizedKeys;
        int normDc = Obfuscated2FrameSplitter.normalizeDcId(dcId);
        boolean allowShared220 = isSharedEdgeAllowedForDc(normDc);

        if (lastWorking != null
                && (includeIpv6 || lastWorking.ip.indexOf(':') < 0)
                && !"149.154.167.99".equals(lastWorking.ip)
                && !skipped.contains(lastWorking.key())
                && isDcHostMatch(lastWorking.sniHost, normDc)
                && !(DEFAULT_EDGE_IP.equals(lastWorking.ip)
                        && (!allowShared220 || !isSharedEdgeSniForDc(lastWorking.sniHost, normDc)))) {
            ordered.put(lastWorking.key(), lastWorking);
        }

        // For DC2/DC4, ALWAYS rank proven 149.154.167.220 ahead of DoH-resolved IPs (never dead .99).
        if (allowShared220) {
            for (String host : sharedEdgeHostsForDc(normDc, media)) {
                EdgeEndpoint primaryShared = new EdgeEndpoint(DEFAULT_EDGE_IP, host);
                if (!skipped.contains(primaryShared.key())) ordered.putIfAbsent(primaryShared.key(), primaryShared);
            }
        }

        // Next include fresh DoH-resolved DC-specific IPs (never pairing .220 with DC1/DC3/DC5, retiring .99).
        String[] dcSnis = hostCandidatesForDc(normDc, media);
        if (hostIps != null) {
            for (String host : dcSnis) {
                List<String> ips = hostIps.get(host);
                if (ips == null) continue;
                for (String ip : ips) {
                    if (ip == null || ip.isEmpty() || "149.154.167.99".equals(ip)) continue;
                    if (!includeIpv6 && ip.indexOf(':') >= 0) continue;
                    if (DEFAULT_EDGE_IP.equals(ip) && (!allowShared220 || !isSharedEdgeSniForDc(host, normDc))) continue;
                    EdgeEndpoint ep = new EdgeEndpoint(ip, host);
                    if (!skipped.contains(ep.key())) ordered.putIfAbsent(ep.key(), ep);
                }
            }
            // When kws{dc}-1 has no cached DNS entry yet, also pair cached kws{dc} IPs with Host: kws{dc}-1
            // so cellular avatars/stickers never stall waiting for single-host DoH resolution.
            if (media && normDc >= 1 && normDc <= 5) {
                String mediaHost = "kws" + normDc + "-1.web.telegram.org";
                List<String> mediaIps = hostIps.get(mediaHost);
                if (mediaIps == null || mediaIps.isEmpty()) {
                    String mainHost = "kws" + normDc + ".web.telegram.org";
                    List<String> mainIps = hostIps.get(mainHost);
                    if (mainIps != null) {
                        for (String ip : mainIps) {
                            if (ip == null || ip.isEmpty() || "149.154.167.99".equals(ip)) continue;
                            if (!includeIpv6 && ip.indexOf(':') >= 0) continue;
                            if (DEFAULT_EDGE_IP.equals(ip) && (!allowShared220 || !isSharedEdgeSniForDc(mediaHost, normDc))) continue;
                            EdgeEndpoint ep = new EdgeEndpoint(ip, mediaHost);
                            if (!skipped.contains(ep.key())) ordered.putIfAbsent(ep.key(), ep);
                        }
                    }
                }
            }
        }

        // Live-verified official Telegram WebSocket edge IPv4 (+ IPv6 only when includeIpv6) per DC.
        for (String secIp : secondaryEdgeIpsForDc(normDc)) {
            if (secIp == null) continue;
            if (!includeIpv6 && secIp.indexOf(':') >= 0) continue;
            for (String host : dcSnis) {
                if (DEFAULT_EDGE_IP.equals(secIp) && (!allowShared220 || !isSharedEdgeSniForDc(host, normDc))) continue;
                EdgeEndpoint sec = new EdgeEndpoint(secIp, host);
                if (!skipped.contains(sec.key())) ordered.putIfAbsent(sec.key(), sec);
            }
        }

        if (ordered.isEmpty()) {
            // Every candidate was temporarily deprioritized or filtered; re-seed strictly within dcId's
            // own verified WSS edges so DC1/DC3/DC5 NEVER cross-wire onto 149.154.167.220 / kws2!
            for (String secIp : secondaryEdgeIpsForDc(normDc)) {
                if (secIp == null) continue;
                if (!includeIpv6 && secIp.indexOf(':') >= 0) continue;
                for (String host : dcSnis) {
                    if (DEFAULT_EDGE_IP.equals(secIp) && (!allowShared220 || !isSharedEdgeSniForDc(host, normDc))) continue;
                    EdgeEndpoint ep = new EdgeEndpoint(secIp, host);
                    ordered.putIfAbsent(ep.key(), ep);
                }
            }
            if (ordered.isEmpty() && allowShared220) {
                ordered.put(DEFAULT_ENDPOINT.key(), DEFAULT_ENDPOINT);
            }
        }

        // Escape hatch at tail: always append fresh-dial shared primary IPv4 (.220 ONLY for DC2/DC4)
        // + DoH IPv4 endpoints so temporary cooldowns never collapse all IPv4 routes.
        if (allowShared220) {
            for (String host : sharedEdgeHostsForDc(normDc, media)) {
                EdgeEndpoint freshPrimary = new EdgeEndpoint(DEFAULT_EDGE_IP, host);
                ordered.putIfAbsent(freshPrimary.key(), freshPrimary);
            }
        }
        if (hostIps != null) {
            for (String host : dcSnis) {
                List<String> ips = hostIps.get(host);
                if (ips == null) continue;
                for (String ip : ips) {
                    if (ip == null || ip.isEmpty() || "149.154.167.99".equals(ip)) continue;
                    if (ip.indexOf(':') >= 0) continue;
                    if (DEFAULT_EDGE_IP.equals(ip) && (!allowShared220 || !isSharedEdgeSniForDc(host, normDc))) continue;
                    EdgeEndpoint ep = new EdgeEndpoint(ip, host);
                    ordered.putIfAbsent(ep.key(), ep);
                }
            }
        }
        return new ArrayList<>(ordered.values());
    }

    private static boolean isDcHostMatch(String sniHost, int dcId) {
        if (sniHost == null) return false;
        for (String host : dcHosts(dcId)) {
            if (host.equalsIgnoreCase(sniHost)) return true;
        }
        return false;
    }

    private static String[] secondaryEdgeIpsForDc(int dcId) {
        switch (dcId) {
            case 1:
            case 3:
                return VERIFIED_WSS_IPS_DC1_DC3;
            case 2:
            case 4:
                return VERIFIED_WSS_IPS_DC2_DC4;
            case 5:
                return VERIFIED_WSS_IPS_DC5;
            default:
                return new String[0];
        }
    }

    private static void finishResolvedIpRefresh(AtomicInteger resolvedCount) {
        long now = System.currentTimeMillis();
        if (resolvedCount.get() > 0) {
            resolvedAt = now;
            nextDnsRefreshAllowedAt = now + DNS_CACHE_TTL_MS;
            dnsRefreshFailStreak.set(0);
        } else {
            int streak = dnsRefreshFailStreak.incrementAndGet();
            long backoffMs = dnsFailureBackoffMs(cellularNetwork, streak);
            resolvedAt = Math.max(0L, now - DNS_CACHE_TTL_MS + backoffMs);
            nextDnsRefreshAllowedAt = now + backoffMs;
        }
        refreshInFlight.set(false);
    }

    private static void triggerSingleHostDnsRefreshAsync(final String host) {
        if (host == null || host.isEmpty()) return;
        long now = System.currentTimeMillis();
        Long last = singleHostRefreshLastAtMs.get(host);
        if (last != null && now >= last && (now - last) < DNS_RETRY_BACKOFF_MS) return;
        if (!singleHostRefreshInFlight.add(host)) return;
        singleHostRefreshLastAtMs.put(host, now);
        try {
            DNS_REFRESH_POOL.execute(() -> {
                try {
                    InetAddress[] addrs = ColgramDohResolver.resolveWithIpv6(host);
                    if (addrs == null || addrs.length == 0) {
                        addrs = ColgramDohResolver.resolveOrSystem(host);
                    }
                    if (addrs != null) {
                        List<String> v4 = new ArrayList<>();
                        List<String> v6 = new ArrayList<>();
                        for (InetAddress a : addrs) {
                            if (a == null || a.getAddress() == null) continue;
                            String ip = a.getHostAddress();
                            if (a.getAddress().length == 4) {
                                if (!v4.contains(ip)) v4.add(ip);
                            } else if (a.getAddress().length == 16) {
                                if (!v6.contains(ip)) v6.add(ip);
                            }
                        }
                        List<String> combined = new ArrayList<>(v4.size() + v6.size());
                        combined.addAll(v4);
                        combined.addAll(v6);
                        if (!combined.isEmpty()) {
                            perHostIps.put(host, Collections.unmodifiableList(combined));
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    singleHostRefreshInFlight.remove(host);
                }
            });
        } catch (Throwable rejected) {
            singleHostRefreshInFlight.remove(host);
        }
    }

    private static void refreshResolvedIps() {
        final AtomicInteger resolvedCount = new AtomicInteger(0);
        final String[] hosts = edgeHostsForDnsRefresh(cellularNetwork);
        if (hosts.length == 0) {
            finishResolvedIpRefresh(resolvedCount);
            return;
        }
        final AtomicInteger remaining = new AtomicInteger(hosts.length);
        for (final String host : hosts) {
            try {
                DNS_REFRESH_POOL.execute(() -> {
                    try {
                        InetAddress[] addrs = ColgramDohResolver.resolveWithIpv6(host);
                        if (addrs == null || addrs.length == 0) {
                            addrs = ColgramDohResolver.resolveOrSystem(host);
                        }
                        if (addrs != null) {
                            List<String> v4 = new ArrayList<>();
                            List<String> v6 = new ArrayList<>();
                            for (InetAddress a : addrs) {
                                if (a == null || a.getAddress() == null) continue;
                                String ip = a.getHostAddress();
                                if (a.getAddress().length == 4) {
                                    if (!v4.contains(ip)) v4.add(ip);
                                } else if (a.getAddress().length == 16) {
                                    if (!v6.contains(ip)) v6.add(ip);
                                }
                            }
                            List<String> combined = new ArrayList<>(v4.size() + v6.size());
                            combined.addAll(v4);
                            combined.addAll(v6);
                            if (!combined.isEmpty()) {
                                perHostIps.put(host, Collections.unmodifiableList(combined));
                                resolvedCount.incrementAndGet();
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (remaining.decrementAndGet() == 0) {
                            finishResolvedIpRefresh(resolvedCount);
                        }
                    }
                });
            } catch (Throwable rejected) {
                if (remaining.decrementAndGet() == 0) {
                    finishResolvedIpRefresh(resolvedCount);
                }
            }
        }
    }

    private static final class DialedTcp {
        final EdgeEndpoint endpoint;
        final Socket socket;

        DialedTcp(EdgeEndpoint endpoint, Socket socket) {
            this.endpoint = endpoint;
            this.socket = socket;
        }
    }

    private static boolean isIpv6BypassEnabledSafe() {
        try {
            return ColgramConfig.isIpv6BypassEnabled();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Selects up to 4 race endpoints from {@code candidates}. When {@code includeIpv6} is true,
     * scans the entire list so verified IPv6 WSS edges are NEVER hidden behind 3+ IPv4 entries,
     * interleaving IPv4 + IPv6 for fast Happy-Eyeballs dialing on dual-stack/IPv6-routed carriers.
     */
    static List<EdgeEndpoint> selectRaceEndpoints(List<EdgeEndpoint> candidates, boolean includeIpv6) {
        if (candidates == null || candidates.isEmpty()) return Collections.emptyList();
        List<EdgeEndpoint> v4 = new ArrayList<>(4);
        List<EdgeEndpoint> v6 = new ArrayList<>(2);
        Set<String> seenIps = new LinkedHashSet<>();
        for (EdgeEndpoint ep : candidates) {
            if (ep == null || ep.ip == null || ep.ip.isEmpty()) continue;
            boolean isV6 = ep.ip.indexOf(':') >= 0;
            if (isV6) {
                if (v6.size() < 2 && seenIps.add(ep.ip)) v6.add(ep);
            } else {
                if (v4.size() < 4 && seenIps.add(ep.ip)) v4.add(ep);
            }
            if (v4.size() >= 4 && (!includeIpv6 || v6.size() >= 2)) break;
        }
        List<EdgeEndpoint> picked = new ArrayList<>(4);
        if (includeIpv6 && !v6.isEmpty()) {
            // Interleave IPv4 and IPv6 so slot 1 races an IPv6 edge after just 40ms
            int i4 = 0, i6 = 0;
            while (picked.size() < 4 && (i4 < v4.size() || i6 < v6.size())) {
                if (i4 < v4.size() && picked.size() < 4) picked.add(v4.get(i4++));
                if (i6 < v6.size() && picked.size() < 4) picked.add(v6.get(i6++));
            }
        } else {
            for (EdgeEndpoint ep : v4) {
                if (picked.size() >= 4) break;
                picked.add(ep);
            }
            if (picked.isEmpty()) {
                for (EdgeEndpoint ep : v6) {
                    if (picked.size() >= 4) break;
                    picked.add(ep);
                }
            }
        }
        for (EdgeEndpoint ep : candidates) {
            if (picked.size() >= 4) break;
            if (ep != null && !picked.contains(ep) && (includeIpv6 || ep.ip.indexOf(':') < 0 || v4.isEmpty())) {
                picked.add(ep);
            }
        }
        return picked;
    }

    static List<EdgeEndpoint> buildUniqueEdgeRacePlan(List<EdgeEndpoint> picked) {
        return buildUniqueEdgeRacePlan(picked, 4);
    }

    static List<EdgeEndpoint> buildUniqueEdgeRacePlan(List<EdgeEndpoint> picked, int maxEndpoints) {
        if (picked == null || picked.isEmpty() || maxEndpoints <= 0) return Collections.emptyList();
        int cap = Math.min(maxEndpoints, picked.size());
        List<EdgeEndpoint> unique = new ArrayList<>(cap);
        Set<String> seenIps = new LinkedHashSet<>();
        for (EdgeEndpoint ep : picked) {
            if (ep == null || ep.ip == null || ep.ip.isEmpty()) continue;
            if (seenIps.add(ep.ip)) {
                unique.add(ep);
                if (unique.size() >= maxEndpoints) break;
            }
        }
        return unique;
    }

    static long[] connectEdgeRaceDelaysMs(boolean cellular) {
        return cellular ? new long[]{ 0L, 60L } : new long[]{ 0L, 40L, 140L, 260L };
    }

    /**
     * Staggered parallel Happy-Eyeballs (IPv4 + IPv6) SYN race: covers carrier IPv4 SYN drops on
     * Russian 4G/LTE towers by always reserving a race slot for an IPv6 Telegram edge when present,
     * and opens a native ByeDPI socket directly whenever a native desync mode is active.
     */
    private static void awaitLatchCancelable(CountDownLatch latch, long budgetMs, AtomicBoolean cancelled) {
        if (cancelled == null) {
            try {
                latch.await(budgetMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, budgetMs));
        try {
            while (!cancelled.get()) {
                long remNs = deadlineNs - System.nanoTime();
                if (remNs <= 0L) break;
                long stepMs = Math.min(40L, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remNs)));
                if (latch.await(stepMs, TimeUnit.MILLISECONDS)) {
                    break;
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private static DialedTcp connectEdgeRace(List<EdgeEndpoint> candidates,
                                             final ColgramDohResolver.SocketProtector protector,
                                             final ColgramNativeDesync.FdProtector fdProtector,
                                             final int fragMode,
                                             final int attemptTimeoutMs,
                                             final boolean softProtectFallback) {
        return connectEdgeRace(candidates, protector, fdProtector, fragMode, attemptTimeoutMs, softProtectFallback, null);
    }

    private static DialedTcp connectEdgeRace(List<EdgeEndpoint> candidates,
                                             final ColgramDohResolver.SocketProtector protector,
                                             final ColgramNativeDesync.FdProtector fdProtector,
                                             final int fragMode,
                                             final int attemptTimeoutMs,
                                             final boolean softProtectFallback,
                                             final AtomicBoolean cancelled) {
        if (candidates.isEmpty() || (cancelled != null && cancelled.get())) return null;
        boolean isProtected = (protector != null || fdProtector != null
                || ColgramDpiBypass.activeSystemDpiVpn() != null);
        boolean includeIpv6 = ColgramDohResolver.hasRoutableIpv6ForCurrentSocket(isProtected)
                || (isIpv6BypassEnabledSafe() && (isProtected || !ColgramDpiBypass.isOverlayVpnActive()));
        List<EdgeEndpoint> picked = selectRaceEndpoints(candidates, includeIpv6);
        List<EdgeEndpoint> uniquePlan = buildUniqueEdgeRacePlan(picked);
        if (cellularNetwork && uniquePlan.size() > 2) {
            uniquePlan = new ArrayList<>(uniquePlan.subList(0, 2));
        }
        if (uniquePlan.isEmpty()) return null;
        EdgeEndpoint[] plan = uniquePlan.toArray(new EdgeEndpoint[0]);
        long[] delaysMs = connectEdgeRaceDelaysMs(cellularNetwork);

        // Prefer NativeSocket for ALL WSS connections when available so every WSS socket inherits
        // bounded CGNAT/Always-Background keepalive (24-28s idle, <= 30s TCP_USER_TIMEOUT).
        final boolean useNativeSocket = ColgramNativeDesync.isAvailable()
                && (protector == null || fdProtector != null);
        final boolean useNativeDesync = useNativeSocket && isNativeFragMode(fragMode);
        // Never pass invalid TCP_MAXSEG < 88 (Linux TCP_MIN_MSS=88 -> EINVAL).
        final int mssClamp = (useNativeDesync
                && (fragMode == FRAG_NATIVE_MSS_CLAMP_TLSREC
                    || fragMode == FRAG_NATIVE_MSS64_OOB1_TLSREC)) ? 88 : 0;
        // Avoid pre-SYN TCP_WINDOW_CLAMP on primary/media/OOB modes (permanently caps TCP Window Scale).
        final int windowClamp = (useNativeDesync && cellularNetwork && fragMode == FRAG_NATIVE_MSS_CLAMP_TLSREC)
                ? 2048 : -1;

        final Object winnerLock = new Object();
        final AtomicReference<DialedTcp> winner = new AtomicReference<>();
        final boolean[] timedOut = new boolean[]{false};
        final AtomicBoolean done = new AtomicBoolean(false);
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicInteger pending = new AtomicInteger(plan.length);
        final List<Socket> inFlightSockets = new ArrayList<>();

        for (int i = 0; i < plan.length; i++) {
            final EdgeEndpoint ep = plan[i];
            final long delay = delaysMs[i];
            try {
                TCP_RACE_POOL.execute(() -> {
                    Socket sock = null;
                    try {
                        if (delay > 0L) Thread.sleep(delay);
                        if (done.get() || (cancelled != null && cancelled.get())) return;
                        if (useNativeSocket) {
                            try {
                                sock = ColgramNativeDesync.connect(
                                        ep.ip, 443, attemptTimeoutMs, mssClamp, windowClamp, fdProtector);
                            } catch (Throwable nativeErr) {
                                if (softProtectFallback && fdProtector != null && !done.get()
                                        && nativeErr instanceof ColgramNativeDesync.ProtectRejectedException) {
                                    Log.w(TAG, "WS protected native connect failed on self-excluded app for "
                                            + ep.ip + " (" + nativeErr.getClass().getSimpleName()
                                            + "); retrying unprotected native/Java socket");
                                    try {
                                        sock = ColgramNativeDesync.connect(
                                                ep.ip, 443, attemptTimeoutMs, mssClamp, windowClamp, null);
                                    } catch (Throwable unprotErr) {
                                        if (done.get()) return;
                                        Socket j = new Socket();
                                        j.setTcpNoDelay(true);
                                        if (protector != null && !protector.protect(j)) {
                                            Log.w(TAG, "WS Java socket protect returned false on self-excluded app; continuing unprotected");
                                        }
                                        synchronized (winnerLock) {
                                            if (done.get()) {
                                                try { j.close(); } catch (Throwable ignored) {}
                                                return;
                                            }
                                            inFlightSockets.add(j);
                                        }
                                        sock = j;
                                        ColgramDpiBypass.connectTracked(
                                                j, new InetSocketAddress(ep.ip, 443), attemptTimeoutMs);
                                    }
                                } else {
                                    throw nativeErr;
                                }
                            }
                        } else {
                            sock = new Socket();
                            sock.setTcpNoDelay(true);
                            if (protector != null && !protector.protect(sock)) {
                                if (!softProtectFallback) {
                                    return;
                                }
                                Log.w(TAG, "WS Java socket protect returned false on self-excluded app; continuing unprotected");
                            }
                            synchronized (winnerLock) {
                                if (done.get()) return;
                                inFlightSockets.add(sock);
                            }
                            ColgramDpiBypass.connectTracked(sock, new InetSocketAddress(ep.ip, 443), attemptTimeoutMs);
                        }
                        DialedTcp candidate = new DialedTcp(ep, sock);
                        List<Socket> losersToAbort = null;
                        synchronized (winnerLock) {
                            if (!timedOut[0] && winner.get() == null) {
                                winner.set(candidate);
                                done.set(true);
                                inFlightSockets.remove(sock);
                                if (!inFlightSockets.isEmpty()) {
                                    losersToAbort = new ArrayList<>(inFlightSockets);
                                    inFlightSockets.clear();
                                }
                                latch.countDown();
                                sock = null;
                            }
                        }
                        if (losersToAbort != null) {
                            for (Socket loser : losersToAbort) {
                                try { loser.close(); } catch (Throwable ignored) {}
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (sock != null) {
                            synchronized (winnerLock) {
                                inFlightSockets.remove(sock);
                            }
                            try {
                                sock.close();
                            } catch (Throwable ignored) {
                            }
                        }
                        if (pending.decrementAndGet() == 0) {
                            done.set(true);
                            latch.countDown();
                        }
                    }
                });
            } catch (Throwable rejected) {
                if (pending.decrementAndGet() == 0) {
                    done.set(true);
                    latch.countDown();
                }
            }
        }
        awaitLatchCancelable(latch, connectRaceBudgetMs(), cancelled);
        DialedTcp result;
        List<Socket> remainingInFlight;
        synchronized (winnerLock) {
            timedOut[0] = true;
            done.set(true);
            result = winner.get();
            remainingInFlight = inFlightSockets.isEmpty() ? null : new ArrayList<>(inFlightSockets);
            inFlightSockets.clear();
        }
        if (remainingInFlight != null) {
            Socket winnerSock = result != null ? result.socket : null;
            for (Socket loser : remainingInFlight) {
                if (loser != null && loser != winnerSock) {
                    try { loser.close(); } catch (Throwable ignored) {}
                }
            }
        }
        if (result == null) {
            logDebug("WS TCP connect race timed out (" + plan[0]
                    + (plan.length > 1 ? ", " + plan[1] : "") + ")");
        }
        return result;
    }

    private static DialedTcp connectEdgeRace(List<EdgeEndpoint> candidates,
                                             final ColgramDohResolver.SocketProtector protector,
                                             final ColgramNativeDesync.FdProtector fdProtector,
                                             final int fragMode) {
        return connectEdgeRace(candidates, protector, fdProtector, fragMode, connectAttemptTimeoutMs(), false);
    }

    private static DialedTcp connectEdgeRace(List<EdgeEndpoint> candidates,
                                             final ColgramDohResolver.SocketProtector protector,
                                             final ColgramNativeDesync.FdProtector fdProtector,
                                             final int fragMode,
                                             final boolean softProtectFallback) {
        return connectEdgeRace(candidates, protector, fdProtector, fragMode,
                connectAttemptTimeoutMs(), softProtectFallback);
    }

    private static boolean upgradeWebSocket(InputStream in, OutputStream out, String host)
            throws Exception {
        byte[] keyBytes = new byte[16];
        synchronized (SHARED_MASK_SEEDER) {
            SHARED_MASK_SEEDER.nextBytes(keyBytes);
        }
        String wsKey = encodeBase64(keyBytes);
        String expectedAccept = encodeBase64(MessageDigest.getInstance("SHA-1")
                .digest((wsKey + WS_GUID).getBytes(StandardCharsets.US_ASCII)));

        String req = ColgramPolymorphicStealth.buildPolymorphicWsUpgradeRequest(host, wsKey);
        out.write(req.getBytes(StandardCharsets.US_ASCII));
        out.flush();

        ByteArrayOutputStream rawHdr = new ByteArrayOutputStream();
        int window = 0;
        while (rawHdr.size() < 8192) {
            int b = in.read();
            if (b < 0) return false;
            rawHdr.write(b);
            window = (window << 8) | (b & 0xff);
            if (window == 0x0d0a0d0a) break;
        }
        String headers = rawHdr.toString(StandardCharsets.ISO_8859_1.name());
        String[] lines = headers.split("\r\n");
        if (lines.length == 0 || !lines[0].startsWith("HTTP/1.1 101")) return false;
        boolean acceptMatches = false;
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon <= 0) continue;
            String name = lines[i].substring(0, colon).trim();
            if ("Sec-WebSocket-Accept".equalsIgnoreCase(name)) {
                String value = lines[i].substring(colon + 1).trim();
                acceptMatches = expectedAccept.equals(value);
            }
        }
        return acceptMatches;
    }

    private static void unmask(byte[] buf, int off, int len, byte[] mask, int maskOffset) {
        if (len <= 0) return;
        byte m0 = mask[maskOffset & 3];
        byte m1 = mask[(maskOffset + 1) & 3];
        byte m2 = mask[(maskOffset + 2) & 3];
        byte m3 = mask[(maskOffset + 3) & 3];
        int i = 0;
        int limit4 = len - 3;
        while (i < limit4) {
            buf[off + i] ^= m0;
            buf[off + i + 1] ^= m1;
            buf[off + i + 2] ^= m2;
            buf[off + i + 3] ^= m3;
            i += 4;
        }
        if (i < len) {
            buf[off + i] ^= m0;
            if (i + 1 < len) {
                buf[off + i + 1] ^= m1;
                if (i + 2 < len) {
                    buf[off + i + 2] ^= m2;
                }
            }
        }
    }

    private static int readUnsignedByte(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) throw new EOFException("Unexpected EOF");
        return b;
    }

    private static void readFully(InputStream in, byte[] dst, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(dst, off, len - off);
            if (n < 0) throw new EOFException("Unexpected EOF");
            off += n;
        }
    }

    private static final ThreadLocal<byte[]> DRAIN_SCRATCH = new ThreadLocal<byte[]>() {
        @Override
        protected byte[] initialValue() {
            return new byte[4096];
        }
    };

    private static void drainPayload(InputStream in, long len) throws IOException {
        byte[] discard = DRAIN_SCRATCH.get();
        long left = len;
        while (left > 0L) {
            int n = in.read(discard, 0, (int) Math.min(left, discard.length));
            if (n < 0) throw new EOFException("Unexpected EOF");
            left -= n;
        }
    }

    private static final char[] B64 =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    private static String encodeBase64(byte[] input) {
        StringBuilder sb = new StringBuilder(((input.length + 2) / 3) * 4);
        for (int i = 0; i < input.length; i += 3) {
            int b0 = input[i] & 0xff;
            int b1 = i + 1 < input.length ? (input[i + 1] & 0xff) : 0;
            int b2 = i + 2 < input.length ? (input[i + 2] & 0xff) : 0;
            sb.append(B64[b0 >>> 2]);
            sb.append(B64[((b0 & 0x03) << 4) | (b1 >>> 4)]);
            sb.append(i + 1 < input.length ? B64[((b1 & 0x0f) << 2) | (b2 >>> 6)] : '=');
            sb.append(i + 2 < input.length ? B64[b2 & 0x3f] : '=');
        }
        return sb.toString();
    }
}
