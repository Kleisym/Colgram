package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.Enumeration;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;

/**
 * ColgramWarpMasqueTunnel — the WARP transport that works on this network.
 *
 * It replaces the WireGuard path, and it had to. Every WireGuard edge address is silent here,
 * measured port by port and address by address:
 *
 *   162.159.192.1:443                                    no initiation ever sent
 *   162.159.198.2 on 443, 500, 4500, 4443, 8443, 8095     no answer to a real initiation
 *
 * while the same 162.159.198.2 answers a QUIC Initial with a Retry in about 100 ms. The edge is
 * reachable and only the WireGuard handshake is not, so WARP is spoken over MASQUE instead, which
 * is the same edge over HTTP/3.
 *
 * The client is Go, built as libcolgrammasque.so, and it was verified on the device reading
 * Cloudflare's own trace: warp=on, ip=104.28.244.74, colo=FRA. That verdict is what this class
 * gates on. A tunnel that opens but cannot prove it is not up is reported as not up.
 *
 * Why the native client sits in this process at all, given that libbox.so is also a Go c-shared
 * runtime and two Go runtimes were believed to be fatal here: that belief was tested. Loading
 * libbox first, then libcolgrammasque, then running a full MASQUE session on the device returned
 * warp=on with no crash and no signal. The earlier crash was the wireguard-go backend, not Go
 * itself, so this path avoids it by not loading that library at all.
 *
 * One thing this class deliberately does not do is install a TUN device. The measurement proves
 * the tunnel carries traffic; turning that into a device-wide VPN needs the VpnService consent
 * flow, and until that exists this is a working transport with a measured verdict rather than a
 * claimed device-wide tunnel.
 */
public final class ColgramWarpMasqueTunnel {

    private static final String TAG = "ColgramWarpMasque";
    private static final String PREFS = "colgram_warp_masque";

    /** An explicit edge, host:port. Set when the edge has to be reached through a relay. */
    private static final String KEY_EDGE_OVERRIDE = "edge_override";
    /** The last verdict Cloudflare returned, kept so the settings row can show it. */
    private static final String KEY_LAST_TRACE = "last_trace";
    private static final String KEY_WARP_ON = "warp_on";
    private static final String KEY_LAST_RUN_AT = "last_run_at";

    // Aligned cleanly with V2 fail-fast budget (<= 8s enrol + 2x ~8.1s race + headroom).
    private static final long ATTEMPT_TIMEOUT_MS = 32_000L;

    /**
     * The SOCKS5 front the tunnel's UDP leaves through, host:port, or null for the device's own
     * socket.
     *
     * Set when a front is running, and cleared when it is not, because leaving it set after the
     * front goes away produces exactly the failure it was meant to fix: QUIC packets handed to a
     * TCP control connection nobody is reading, no Retry from the edge, and a tunnel that reports a
     * timeout with nothing in any log to explain it.
     */
    private static volatile String socksFront;
/** A SOCKS5 proxy whose UDP ASSOCIATE carries the tunnel datagrams, or null for a direct socket. */
private static volatile String udpRelay;

    private static volatile boolean up;
    private static final ColgramWarpState serviceState = new ColgramWarpState();
    private static volatile Context serviceContext;
    private static volatile String lastFailure;
    private static volatile String startupStage;
    private static volatile Map<String, String> lastTrace = Collections.emptyMap();
    private static final long LIVE_HEALTH_PROBE_INTERVAL_MS = 15_000L;
    private static final long VPN_ESTABLISH_GRACE_MS = 2_500L;
    private static final long VPN_DROP_CONFIRM_MS = 3_000L;
    static final long STALE_HEARTBEAT_PING_GRACE_MS = 5_000L;
    private static volatile long staleHeartbeatPingSentAtMs;
    private static volatile long lastHealthProbeAtMs;
    private static volatile int consecutiveVpnNotLiveCount;
    private static volatile long firstVpnNotLiveAtMs;
    private static final Object VPN_CB_LOCK = new Object();
    private static volatile boolean vpnCallbackRegistered = false;
    private static volatile android.net.ConnectivityManager.NetworkCallback vpnNetCallback = null;
    private static final java.util.Set<android.net.Network> CACHED_VPN_NETWORKS =
            Collections.newSetFromMap(new ConcurrentHashMap<android.net.Network, Boolean>());
    private static final Object STOP_DISPATCH_LOCK = new Object();
    private static final java.util.concurrent.atomic.AtomicBoolean vpnServiceStartDispatched =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static volatile long lastStopDispatchedAtMs = 0L;
    private static final long STOP_DISPATCH_DEDUP_MS = 1_500L;
    private static final java.util.concurrent.atomic.AtomicBoolean zombieCleanupInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    // Package-private deterministic hooks for pure-JVM liveness/zombie unit tests.
    private static volatile boolean probeTestOverrideActive;
    private static volatile boolean probeTestProcessAlive = true;
    private static volatile boolean probeTestVpnActive = true;
    private static volatile long testNowOverrideMs = -1L;

    private ColgramWarpMasqueTunnel() {}

    private static long safeElapsedMs() {
        long override = testNowOverrideMs;
        if (override >= 0L) return override;
        try {
            return android.os.SystemClock.elapsedRealtime();
        } catch (Throwable ignored) {
            return System.currentTimeMillis();
        }
    }

    static void resetForTest() {
        probeTestOverrideActive = false;
        probeTestProcessAlive = true;
        probeTestVpnActive = true;
        testNowOverrideMs = -1L;
        lastHealthProbeAtMs = 0L;
        staleHeartbeatPingSentAtMs = 0L;
        consecutiveVpnNotLiveCount = 0;
        firstVpnNotLiveAtMs = 0L;
        vpnCallbackRegistered = false;
        vpnNetCallback = null;
        CACHED_VPN_NETWORKS.clear();
        vpnServiceStartDispatched.set(false);
        lastStopDispatchedAtMs = 0L;
        zombieCleanupInFlight.set(false);
        serviceState.stop();
        up = false;
        startupStage = null;
        lastFailure = null;
        serviceContext = null;
        lastTrace = Collections.emptyMap();
        localBridgeTestStarter = null;
        localBridgeRecycleHookForTest = null;
        testLocalBridgeHealthyOverride = null;
        localBridgeLastFailAtMs = 0L;
        stopLocalSocksBridge();
    }

    static void setTestClockAndLiveness(long nowMs, boolean processAlive, boolean vpnActive) {
        testNowOverrideMs = nowMs;
        probeTestOverrideActive = true;
        probeTestProcessAlive = processAlive;
        probeTestVpnActive = vpnActive;
    }

    static long simulateStateForTest(int stateCode, long nowMs, int pid, String stage, String error) {
        long attempt = serviceState.begin();
        if (pid > 0) serviceState.recordServicePid(attempt, pid);
        serviceState.accept(attempt, stateCode, nowMs);
        up = (stateCode == ColgramWarpState.UP);
        startupStage = stage;
        lastFailure = error;
        lastHealthProbeAtMs = 0L;
        return attempt;
    }

    static boolean acceptSimulatedEventForTest(long attempt, int stateCode, long nowMs, int pid,
                                               String stage, String error) {
        if (pid > 0) serviceState.recordServicePid(attempt, pid);
        boolean accepted = serviceState.accept(attempt, stateCode, nowMs);
        if (!accepted) return false;
        up = (stateCode == ColgramWarpState.UP);
        startupStage = (stateCode == ColgramWarpState.STARTING || stateCode == ColgramWarpState.RECONNECTING)
                ? stage : null;
        if (error != null && !error.isEmpty()) lastFailure = error;
        else if (stateCode == ColgramWarpState.UP) lastFailure = null;
        lastHealthProbeAtMs = 0L;
        return true;
    }

    private static boolean checkProcPidAlive(int expectedPid) {
        try {
            java.io.File procSelf = new java.io.File("/proc/self");
            if (!procSelf.exists()) {
                return false; // Not Linux/Android /proc; caller should fall back to ActivityManager
            }
            java.io.File procDir = new java.io.File("/proc/" + expectedPid);
            if (!procDir.exists()) {
                return false;
            }
            java.io.File cmdlineFile = new java.io.File(procDir, "cmdline");
            try (java.io.FileInputStream fis = new java.io.FileInputStream(cmdlineFile)) {
                byte[] buf = new byte[256];
                int n = fis.read(buf);
                if (n > 0) {
                    String cmd = new String(buf, 0, n, StandardCharsets.US_ASCII);
                    int nul = cmd.indexOf('\0');
                    String procName = (nul >= 0 ? cmd.substring(0, nul) : cmd).trim();
                    if (!procName.isEmpty() && !procName.contains("<pre-initialized>")) {
                        return procName.contains(":colgram_masque");
                    }
                    // Empty / pre-initialized cmdline under hidepid or zygote rename window: accept dir.
                    return true;
                }
            } catch (Throwable ignored) {
                // If /proc/<pid> exists for same-UID process but cmdline isn't readable, accept dir presence.
                return true;
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean isMasqueProcessAlive(Context ctx, int expectedPid) {
        if (probeTestOverrideActive) return probeTestProcessAlive;
        if (ctx == null) return true;
        // CG64 [TOP-3]: Fast /proc/<pid> check avoids ActivityManager.getRunningAppProcesses() Binder IPC
        // on steady-state live-health probes, falling back to ActivityManager before declaring death
        // (avoids false "Сервис WARP остановлен системой" on Android hidepid/SELinux/short cmdline).
        if (expectedPid > 0) {
            try {
                if (new java.io.File("/proc/self").exists() && checkProcPidAlive(expectedPid)) {
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        try {
            android.app.ActivityManager am =
                    (android.app.ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                java.util.List<android.app.ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
                if (procs != null && !procs.isEmpty()) {
                    for (android.app.ActivityManager.RunningAppProcessInfo proc : procs) {
                        if (proc != null && proc.processName != null && proc.processName.endsWith(":colgram_masque")) {
                            if (expectedPid <= 0 || proc.pid == expectedPid) {
                                return true;
                            }
                        }
                    }
                    return false;
                }
            }
        } catch (Throwable ignored) {}
        if (expectedPid > 0) {
            try {
                return new java.io.File("/proc/" + expectedPid).exists();
            } catch (Throwable ignored) {}
        }
        return true;
    }

    private static final String REVOKED_MARKER_FILE = "colgram_masque_vpn_revoked";
    private static final String SESSION_GEN_FILE = "colgram_masque_session_gen";
    private static final String RECONNECTING_MARKER_FILE = "colgram_masque_reconnecting_until";
    private static final Object REVOKED_MARKER_LOCK = new Object();
    private static final long MAX_RECONNECTING_MARKER_AHEAD_MS = 60_000L;

    private static boolean isVpnPermissionRevoked(Context ctx) {
        return hasRevokedMarker(ctx);
    }

    private static boolean hasOwnLiveNonRevokedVpn(Context ctx) {
        if (ColgramDpiBypass.activeSystemDpiVpn() != null) {
            return true;
        }
        if (hasRevokedMarker(ctx)) {
            return false;
        }
        return isStateUpRaw() || ColgramWarpTunnel.isWireguardUpRaw();
    }

    private static boolean isOwnVpnCaps(android.net.NetworkCapabilities caps) {
        return isOwnVpnCaps(caps, serviceContext);
    }

    private static boolean isOwnVpnCaps(android.net.NetworkCapabilities caps, Context ctx) {
        if (caps == null || !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
            return false;
        }
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            try {
                int ownerUid = caps.getOwnerUid();
                if (ownerUid > 0) {
                    return ownerUid == android.os.Process.myUid();
                }
            } catch (Throwable ignored) {}
        }
        // Fail-closed when ownerUid <= 0 (redacted Process.INVALID_UID = -1 or API < 30):
        // treat as own ONLY when Colgram currently holds a live, non-revoked TUN/session.
        return hasOwnLiveNonRevokedVpn(ctx);
    }

    private static boolean isExternalVpnCaps(android.net.NetworkCapabilities caps, int myUid, boolean ownLive) {
        if (caps == null || !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
            return false;
        }
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            try {
                int ownerUid = caps.getOwnerUid();
                if (ownerUid > 0) {
                    return ownerUid != myUid;
                }
            } catch (Throwable ignored) {}
        }
        // Fail-closed when ownerUid <= 0 (API < 30 or redacted INVALID_UID = -1):
        // treat as external unless Colgram holds a live non-revoked TUN/session.
        return !ownLive;
    }

    /**
     * Returns true when an external (non-Colgram) Android VPN is active.
     * On API 30+ with visible ownerUid > 0, checks ownerUid != Process.myUid().
     * On API < 30 or when Android redacts ownerUid to <= 0, fails closed unless Colgram holds
     * a live, non-revoked own TUN/session.
     */
    static boolean hasAuthoritativeExternalVpn(Context ctx) {
        if (ctx == null) return false;
        try {
            android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            boolean ownLive = hasOwnLiveNonRevokedVpn(ctx);
            int myUid = android.os.Process.myUid();
            android.net.Network active = cm.getActiveNetwork();
            if (active != null) {
                android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                if (isExternalVpnCaps(caps, myUid, ownLive)) return true;
            }
            android.net.Network[] all = cm.getAllNetworks();
            if (all != null) {
                for (android.net.Network net : all) {
                    if (net == null) continue;
                    android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                    if (isExternalVpnCaps(caps, myUid, ownLive)) return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static java.io.File resolveMarkerFile(Context ctx, String fileName) {
        if (ctx == null || fileName == null) return null;
        Context app = null;
        try {
            app = ctx.getApplicationContext();
        } catch (Throwable ignored) {}
        Context target = app != null ? app : ctx;
        try {
            if (!ColgramBootJobService.isUserUnlocked(target)) {
                return null;
            }
        } catch (Throwable ignored) {}
        java.io.File dir = null;
        try {
            if (android.os.Build.VERSION.SDK_INT >= 21) {
                dir = target.getNoBackupFilesDir();
            }
        } catch (Throwable ignored) {}
        if (dir == null) {
            try {
                dir = target.getFilesDir();
            } catch (Throwable ignored) {}
        }
        return dir == null ? null : new java.io.File(dir, fileName);
    }

    private static java.io.File resolveRevokedMarkerFile(Context ctx) {
        return resolveMarkerFile(ctx, REVOKED_MARKER_FILE);
    }

    private static long readMarkerLongLocked(java.io.File f, long fallback) {
        if (f == null || !f.exists()) return fallback;
        try (java.io.FileInputStream fis = new java.io.FileInputStream(f)) {
            byte[] buf = new byte[64];
            int n = fis.read(buf);
            if (n <= 0) return fallback;
            String s = new String(buf, 0, n, StandardCharsets.US_ASCII).trim();
            return s.isEmpty() ? fallback : Long.parseLong(s);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static void writeMarkerLongLocked(java.io.File f, long value) {
        if (f == null) return;
        try {
            java.io.File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(f, false)) {
                fos.write(Long.toString(value).getBytes(StandardCharsets.US_ASCII));
            }
        } catch (Throwable ignored) {}
    }

    /** Returns the monotonic cross-process MASQUE session generation. */
    public static long currentSessionGeneration(Context ctx) {
        synchronized (REVOKED_MARKER_LOCK) {
            return readMarkerLongLocked(resolveMarkerFile(ctx, SESSION_GEN_FILE), 0L);
        }
    }

    /** Advances and persists the monotonic cross-process MASQUE session generation. */
    public static long nextSessionGeneration(Context ctx) {
        synchronized (REVOKED_MARKER_LOCK) {
            java.io.File f = resolveMarkerFile(ctx, SESSION_GEN_FILE);
            long next = readMarkerLongLocked(f, 0L) + 1L;
            if (next < 1L) next = 1L;
            writeMarkerLongLocked(f, next);
            return next;
        }
    }

    /** Cross-process marker written by :colgram_masque BEFORE closing oldTun during reconnect. */
    public static void markReconnectingUntil(Context ctx, long untilWallMs) {
        synchronized (REVOKED_MARKER_LOCK) {
            java.io.File f = resolveMarkerFile(ctx, RECONNECTING_MARKER_FILE);
            if (f == null) return;
            long nowWall = System.currentTimeMillis();
            long clamped = Math.min(untilWallMs, nowWall + MAX_RECONNECTING_MARKER_AHEAD_MS);
            if (clamped <= nowWall) {
                if (f.exists()) f.delete();
                return;
            }
            writeMarkerLongLocked(f, clamped);
        }
    }

    public static void clearReconnectingMarker(Context ctx) {
        synchronized (REVOKED_MARKER_LOCK) {
            try {
                java.io.File f = resolveMarkerFile(ctx, RECONNECTING_MARKER_FILE);
                if (f != null && f.exists()) f.delete();
            } catch (Throwable ignored) {}
        }
    }

    public static boolean isReconnectingMarkerActive(Context ctx) {
        if (probeTestOverrideActive) return false;
        synchronized (REVOKED_MARKER_LOCK) {
            java.io.File f = resolveMarkerFile(ctx, RECONNECTING_MARKER_FILE);
            long until = readMarkerLongLocked(f, 0L);
            if (until <= 0L) return false;
            long nowWall = System.currentTimeMillis();
            return nowWall < until && (until - nowWall) <= MAX_RECONNECTING_MARKER_AHEAD_MS;
        }
    }

    /** Zero-cache cross-process revoke marker written by :colgram_masque on onRevoke()/stopRevoked(). */
    public static void setRevokedMarker(Context ctx, boolean revoked) {
        synchronized (REVOKED_MARKER_LOCK) {
            try {
                java.io.File marker = resolveRevokedMarkerFile(ctx);
                if (marker == null) return;
                if (revoked) {
                    long curGen = readMarkerLongLocked(resolveMarkerFile(ctx, SESSION_GEN_FILE), 0L);
                    writeMarkerLongLocked(marker, curGen);
                } else if (marker.exists()) {
                    marker.delete();
                }
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Generation-guarded revoke write: a delayed {@code onRevoke()} from an older service
     * instance whose {@code revokedGen < currentSessionGeneration(ctx)} cannot kill a fresh session.
     */
    public static boolean setRevokedMarkerForGeneration(Context ctx, long revokedGen) {
        synchronized (REVOKED_MARKER_LOCK) {
            long curGen = readMarkerLongLocked(resolveMarkerFile(ctx, SESSION_GEN_FILE), 0L);
            if (revokedGen < curGen) {
                return false;
            }
            java.io.File marker = resolveRevokedMarkerFile(ctx);
            if (marker == null) return false;
            writeMarkerLongLocked(marker, Math.max(revokedGen, curGen));
            return true;
        }
    }

    /** Zero-cache cross-process read of the revoke marker file written by :colgram_masque. */
    public static boolean hasRevokedMarker(Context ctx) {
        synchronized (REVOKED_MARKER_LOCK) {
            try {
                java.io.File marker = resolveRevokedMarkerFile(ctx);
                if (marker == null || !marker.exists()) return false;
                long curGen = readMarkerLongLocked(resolveMarkerFile(ctx, SESSION_GEN_FILE), 0L);
                long markedGen = readMarkerLongLocked(marker, Long.MAX_VALUE);
                return markedGen >= curGen;
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    private static void unregisterVpnCallbackLocked(Context ctx) {
        android.net.ConnectivityManager.NetworkCallback prev = vpnNetCallback;
        vpnNetCallback = null;
        vpnCallbackRegistered = false;
        CACHED_VPN_NETWORKS.clear();
        if (prev != null && ctx != null && android.os.Build.VERSION.SDK_INT >= 21) {
            try {
                android.net.ConnectivityManager cm =
                        (android.net.ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) cm.unregisterNetworkCallback(prev);
            } catch (Throwable ignored) {}
        }
    }

    @SuppressWarnings("deprecation")
    private static void ensureVpnCallbackRegistered(android.net.ConnectivityManager cm) {
        if (vpnCallbackRegistered || cm == null || android.os.Build.VERSION.SDK_INT < 21) return;
        synchronized (VPN_CB_LOCK) {
            if (vpnCallbackRegistered) return;
            try {
                android.net.NetworkRequest req = new android.net.NetworkRequest.Builder()
                        .addTransportType(android.net.NetworkCapabilities.TRANSPORT_VPN)
                        .removeCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        .build();
                android.net.ConnectivityManager.NetworkCallback cb =
                        new android.net.ConnectivityManager.NetworkCallback() {
                            @Override
                            public void onAvailable(android.net.Network network) {
                                if (network == null) return;
                                try {
                                    android.net.NetworkCapabilities nc = cm.getNetworkCapabilities(network);
                                    if (nc != null && isOwnVpnCaps(nc)) {
                                        CACHED_VPN_NETWORKS.add(network);
                                    }
                                } catch (Throwable ignored) {}
                            }

                            @Override
                            public void onCapabilitiesChanged(android.net.Network network,
                                                              android.net.NetworkCapabilities nc) {
                                if (network == null) return;
                                if (nc != null && isOwnVpnCaps(nc)) {
                                    CACHED_VPN_NETWORKS.add(network);
                                } else if (nc != null && nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                                        try {
                                            int ownerUid = nc.getOwnerUid();
                                            if (ownerUid > 0 && ownerUid != android.os.Process.myUid()) {
                                                CACHED_VPN_NETWORKS.remove(network);
                                            }
                                        } catch (Throwable ignored) {}
                                    }
                                }
                            }

                            @Override
                            public void onLost(android.net.Network network) {
                                if (network != null) CACHED_VPN_NETWORKS.remove(network);
                            }
                        };
                cm.registerNetworkCallback(req, cb);
                vpnNetCallback = cb;
                vpnCallbackRegistered = true;
                // Prime from ALL networks (not just getActiveNetwork()) so already-up/non-default own VPNs are visible.
                try {
                    android.net.Network active = cm.getActiveNetwork();
                    if (active != null) {
                        android.net.NetworkCapabilities ac = cm.getNetworkCapabilities(active);
                        if (ac != null && isOwnVpnCaps(ac)) {
                            CACHED_VPN_NETWORKS.add(active);
                        }
                    }
                    android.net.Network[] all = cm.getAllNetworks();
                    if (all != null) {
                        for (android.net.Network net : all) {
                            if (net == null) continue;
                            android.net.NetworkCapabilities nc = cm.getNetworkCapabilities(net);
                            if (nc != null && isOwnVpnCaps(nc)) {
                                CACHED_VPN_NETWORKS.add(net);
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            } catch (Throwable ignored) {
                vpnCallbackRegistered = false;
            }
        }
    }

    static boolean isAndroidVpnInterfaceLive(Context ctx, long nowMs, long firstUpAtMs) {
        if (probeTestOverrideActive) return probeTestVpnActive;
        if (ctx == null) return true;
        if (isVpnPermissionRevoked(ctx)) return false;
        if (hasAuthoritativeExternalVpn(ctx)) return false;
        if (firstUpAtMs >= 0L && nowMs >= firstUpAtMs && (nowMs - firstUpAtMs) < VPN_ESTABLISH_GRACE_MS) {
            return true;
        }
        try {
            android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            ensureVpnCallbackRegistered(cm);
            if (vpnCallbackRegistered) {
                if (!CACHED_VPN_NETWORKS.isEmpty()) {
                    for (android.net.Network cached : CACHED_VPN_NETWORKS) {
                        android.net.NetworkCapabilities cc = cm.getNetworkCapabilities(cached);
                        if (cc != null && isOwnVpnCaps(cc, ctx)) {
                            return true;
                        }
                    }
                    CACHED_VPN_NETWORKS.clear();
                }
                android.net.Network active = cm.getActiveNetwork();
                if (active != null) {
                    android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                    if (caps != null && isOwnVpnCaps(caps, ctx)) {
                        CACHED_VPN_NETWORKS.add(active);
                        return true;
                    }
                }
            }
            android.net.Network active = cm.getActiveNetwork();
            if (active != null) {
                android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                if (caps != null && isOwnVpnCaps(caps, ctx)) {
                    return true;
                }
            }
            android.net.Network[] all = cm.getAllNetworks();
            if (all != null) {
                for (android.net.Network net : all) {
                    if (net == null) continue;
                    android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                    if (caps != null && isOwnVpnCaps(caps, ctx)) {
                        return true;
                    }
                }
            }
            return false;
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static Context resolveAppContext(Context ctx) {
        if (ctx != null) {
            try {
                Context app = ctx.getApplicationContext();
                return app != null ? app : ctx;
            } catch (Throwable ignored) {
                return ctx;
            }
        }
        if (serviceContext != null) return serviceContext;
        try {
            return ColgramPythonEngine.appContext();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Verifies that a cached {@code UP} state still has a fresh heartbeat, a live {@code :colgram_masque}
     * process PID, VPN permission, and an active {@code TRANSPORT_VPN} interface.
     * Immediately clears any zombie {@code UP} state and triggers seamless bypass failover.
     */
    public static boolean verifyLiveState(Context ctx, boolean force) {
        long now = safeElapsedMs();
        if (serviceState.state() != ColgramWarpState.UP) {
            if (up) up = false;
            try {
                org.colgram.core.net.MasqueH2Engine.setSuspendedForWarpTun(false);
            } catch (Throwable ignored) {}
            return false;
        }
        Context target = resolveAppContext(ctx);
        if (!serviceState.isUp(now)) {
            long graceStart = staleHeartbeatPingSentAtMs;
            if (graceStart > 0L && now >= graceStart
                    && (now - graceStart) < STALE_HEARTBEAT_PING_GRACE_MS) {
                boolean processAlive = isMasqueProcessAlive(target, serviceState.servicePid());
                boolean vpnLive = isAndroidVpnInterfaceLive(target, now, serviceState.firstUpAt());
                if (processAlive && vpnLive) {
                    return true;
                }
            }
            if (serviceState.invalidateIfUnhealthy(now, true, true)) {
                handleZombieUpCleared(target, "Соединение WARP потеряно (таймаут канала)");
            } else {
                try {
                    org.colgram.core.net.MasqueH2Engine.setSuspendedForWarpTun(false);
                } catch (Throwable ignored) {}
            }
            return false;
        }
        staleHeartbeatPingSentAtMs = 0L;
        long lastProbe = lastHealthProbeAtMs;
        if (!force && !probeTestOverrideActive && lastProbe > 0L
                && now >= lastProbe && (now - lastProbe) < LIVE_HEALTH_PROBE_INTERVAL_MS) {
            return true;
        }
        lastHealthProbeAtMs = now;
        boolean processAlive = isMasqueProcessAlive(target, serviceState.servicePid());
        boolean vpnLive = isAndroidVpnInterfaceLive(target, now, serviceState.firstUpAt());
        if (vpnLive) {
            consecutiveVpnNotLiveCount = 0;
            firstVpnNotLiveAtMs = 0L;
        }
        if (!processAlive || !vpnLive) {
            boolean revokedNow = isVpnPermissionRevoked(target);
            boolean externalVpnNow = hasAuthoritativeExternalVpn(target);
            if (processAlive && !vpnLive && !revokedNow && !externalVpnNow) {
                if (isReconnectingMarkerActive(target)) {
                    return true;
                }
                if (!probeTestOverrideActive) {
                    int strikes = ++consecutiveVpnNotLiveCount;
                    long firstAt = firstVpnNotLiveAtMs;
                    if (firstAt <= 0L || now < firstAt) {
                        firstVpnNotLiveAtMs = now > 0L ? now : 1L;
                        return true;
                    }
                    if (strikes < 2 || (now - firstAt) < VPN_DROP_CONFIRM_MS) {
                        return true;
                    }
                }
            }
            consecutiveVpnNotLiveCount = 0;
            firstVpnNotLiveAtMs = 0L;
            String reason = !processAlive
                    ? "Сервис WARP остановлен системой"
                    : (revokedNow
                            ? "Разрешение Android VPN отозвано"
                            : (externalVpnNow
                                    ? "Активен другой Android VPN"
                                    : "VPN-соединение WARP прервано"));
            if (serviceState.invalidateIfUnhealthy(now, processAlive, vpnLive)) {
                handleZombieUpCleared(target, reason);
            } else {
                try {
                    org.colgram.core.net.MasqueH2Engine.setSuspendedForWarpTun(false);
                } catch (Throwable ignored) {}
            }
            return false;
        }
        return true;
    }

    static boolean isStateUpRaw() {
        return serviceState.state() == ColgramWarpState.UP;
    }

    static void resetStaleHeartbeatGraceForTest() {
        staleHeartbeatPingSentAtMs = 0L;
    }

    /**
     * Wake-safe live check: pings {@link ColgramMasqueVpnService} first and grants a short
     * {@link #STALE_HEARTBEAT_PING_GRACE_MS} grace window when Doze delayed the handler heartbeat
     * on an otherwise live process + VPN interface.
     */
    public static boolean verifyLiveStateOnWake(Context ctx, boolean sendPingIfStartingGrace) {
        long now = safeElapsedMs();
        if (serviceState.state() != ColgramWarpState.UP) {
            if (up) up = false;
            try {
                org.colgram.core.net.MasqueH2Engine.setSuspendedForWarpTun(false);
            } catch (Throwable ignored) {}
            return false;
        }
        Context target = resolveAppContext(ctx);
        boolean processAlive = isMasqueProcessAlive(target, serviceState.servicePid());
        boolean vpnLive = isAndroidVpnInterfaceLive(target, now, serviceState.firstUpAt());
        if (vpnLive) {
            consecutiveVpnNotLiveCount = 0;
            firstVpnNotLiveAtMs = 0L;
        }
        if (!processAlive || !vpnLive) {
            boolean revokedNow = isVpnPermissionRevoked(target);
            boolean externalVpnNow = hasAuthoritativeExternalVpn(target);
            if (processAlive && !vpnLive && !revokedNow && !externalVpnNow) {
                if (isReconnectingMarkerActive(target)) {
                    return true;
                }
                if (!probeTestOverrideActive) {
                    int strikes = ++consecutiveVpnNotLiveCount;
                    long firstAt = firstVpnNotLiveAtMs;
                    if (firstAt <= 0L || now < firstAt) {
                        firstVpnNotLiveAtMs = now > 0L ? now : 1L;
                        return true;
                    }
                    if (strikes < 2 || (now - firstAt) < VPN_DROP_CONFIRM_MS) {
                        return true;
                    }
                }
            }
            consecutiveVpnNotLiveCount = 0;
            firstVpnNotLiveAtMs = 0L;
            staleHeartbeatPingSentAtMs = 0L;
            String reason = !processAlive
                    ? "Сервис WARP остановлен системой"
                    : (revokedNow
                            ? "Разрешение Android VPN отозвано"
                            : (externalVpnNow
                                    ? "Активен другой Android VPN"
                                    : "VPN-соединение WARP прервано"));
            if (serviceState.invalidateIfUnhealthy(now, processAlive, vpnLive)) {
                handleZombieUpCleared(target, reason);
            } else {
                try {
                    org.colgram.core.net.MasqueH2Engine.setSuspendedForWarpTun(false);
                } catch (Throwable ignored) {}
            }
            return false;
        }
        if (!serviceState.isUp(now)) {
            long graceStart = staleHeartbeatPingSentAtMs;
            if (graceStart <= 0L) {
                staleHeartbeatPingSentAtMs = now > 0L ? now : 1L;
                if (sendPingIfStartingGrace && target != null) {
                    ColgramMasqueVpnService.ping(target);
                }
                return true;
            }
            if (now >= graceStart && (now - graceStart) < STALE_HEARTBEAT_PING_GRACE_MS) {
                return true;
            }
            if (serviceState.invalidateIfUnhealthy(now, true, true)) {
                handleZombieUpCleared(target, "Соединение WARP потеряно (таймаут канала)");
            } else {
                try {
                    org.colgram.core.net.MasqueH2Engine.setSuspendedForWarpTun(false);
                } catch (Throwable ignored) {}
            }
            return false;
        }
        staleHeartbeatPingSentAtMs = 0L;
        lastHealthProbeAtMs = now;
        return true;
    }

    private static void handleZombieUpCleared(Context target, String reason) {
        try {
            ColgramProxyManager.markOwnWarpVpnStopping();
        } catch (Throwable ignored) {}
        try {
            org.colgram.core.net.MasqueH2Engine.setSuspendedForWarpTun(false);
        } catch (Throwable ignored) {}
        up = false;
        startupStage = null;
        lastFailure = reason;
        lastHealthProbeAtMs = 0L;
        staleHeartbeatPingSentAtMs = 0L;
        unregisterVpnCallbackLocked(target);
        if (!zombieCleanupInFlight.compareAndSet(false, true)) return;
        try {
            if (target != null) {
                try {
                    persist(target, lastTrace, false);
                } catch (Throwable ignored) {}
                try {
                    ColgramMasqueVpnService.stop(target);
                } catch (Throwable ignored) {}
            }
            try {
                ColgramDpiBypass.clearConnectionFailureBackoff();
            } catch (Throwable ignored) {}
            boolean allowAutoRecover = !ColgramWarpTunnel.isRevokeOrExternalVpnReason(reason)
                    && !hasRevokedMarker(target)
                    && !hasAuthoritativeExternalVpn(target);
            ColgramWarpTunnel.onBackgroundWarpDropped(target, reason, allowAutoRecover);
            try {
                ColgramProxyManager.notifyProxySettingsChanged();
            } catch (Throwable ignored) {}
        } finally {
            zombieCleanupInFlight.set(false);
        }
    }

    public static boolean isUp() {
        return verifyLiveState(serviceContext, false);
    }

    public static boolean isReconnecting() {
        return serviceState.isReconnecting();
    }

    public static boolean isStartingOrReconnecting() {
        return serviceState.isStartingOrReconnecting();
    }

    public static boolean isStartingOrUp() {
        return isUp() || serviceState.isStartingOrReconnecting();
    }

    private static boolean dispatchVpnServiceStopOnce(Context ctx, boolean forceIfCold) {
        if (ctx == null) return false;
        synchronized (STOP_DISPATCH_LOCK) {
            long now = safeElapsedMs();
            boolean hadStart = vpnServiceStartDispatched.getAndSet(false);
            if (!hadStart) {
                if (lastStopDispatchedAtMs > 0L && now >= lastStopDispatchedAtMs
                        && (now - lastStopDispatchedAtMs) < STOP_DISPATCH_DEDUP_MS) {
                    return false;
                }
                if (!forceIfCold && !isMasqueProcessAlive(ctx, 0)) {
                    return false;
                }
            }
            lastStopDispatchedAtMs = now;
        }
        try {
            ColgramMasqueVpnService.stop(ctx);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static int currentStateCode() {
        verifyLiveState(serviceContext, false);
        return serviceState.state();
    }

    /** Sends a lightweight non-FGS wake ping so :colgram_masque immediately refreshes heartbeat after Doze. */
    public static void refreshHeartbeatIfActive(Context ctx) {
        if (!verifyLiveState(ctx, true) && !serviceState.isReconnecting()) return;
        Context target = ctx != null ? ctx.getApplicationContext() : serviceContext;
        if (target != null) {
            ColgramMasqueVpnService.ping(target);
        }
    }

    public static String failure() {
        return lastFailure;
    }

    /** Latest actual startup phase, or null when no attempt is in progress. */
    public static String startupStage() {
        return startupStage;
    }

    /** The last trace Cloudflare returned, so the UI can show what the edge actually saw. */
    public static Map<String, String> trace() {
        return lastTrace;
    }

    /**
     * Whether the native client can run here at all.
     *
     * Checked before the toggle is enabled, so a device without the library is told the reason
     * instead of being offered a switch that does nothing.
     */
    public static boolean isAvailable(Context ctx) {
        try {
            if (ColgramConfig.isNetPulseMobileV2Enabled()) {
                return true; // Pure-Java MASQUE H2 V2 requires no libcolgrammasque.so.
            }
        } catch (Throwable ignored) {
            return true;
        }
        ColgramMasqueNative.setProbeContext(ctx == null ? null : ctx.getApplicationContext());
        if (!ColgramMasqueNative.isAvailableForProbe()) {
            lastFailure = "В сборке отсутствует MASQUE для этого устройства";
            return false;
        }
        return true; // Never load native code in the process that owns Telegram/libbox.
    }

    /** An edge override set by the caller, as host:port, or null for the edge's own address. */
    public static void setEdgeOverride(Context ctx, String hostAndPort) {
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        prefs.edit().putString(KEY_EDGE_OVERRIDE, hostAndPort).apply();
    }

    public static String edgeOverride(Context ctx) {
        if (ctx == null) return null;
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return ColgramConfig.safeGetString(prefs, KEY_EDGE_OVERRIDE, null);
    }

    /**
     * Names the SOCKS5 front to carry the tunnel's QUIC over TCP, or clears it with null.
     *
     * The reason it exists is measured, not assumed. On the networks this has to survive, UDP to the
     * WARP edge is filtered on every port the edge serves QUIC on - four to five seconds, no Retry,
     * no alert - while TCP to the same address and port connects at once:
     *
     * <pre>
     * device, real QUIC stack, 162.159.198.2:
     *   :443   handshake failed after 5003ms  timeout: no recent network activity
     *   :500   handshake failed after 5002ms  timeout
     *   :8443  handshake failed after 5004ms  timeout
     *   :4500  handshake failed after 5001ms  timeout
     *
     * device, TCP to the same address:
     *   nc 162.159.198.2 443   RC=0
     * </pre>
     *
     * QUIC needs a bidirectional UDP flow to the edge, so on such a network the datagrams have to
     * leave inside a TCP stream. A SOCKS5 front that already carries TCP to an egress the edge
     * answers from can carry them, and this is how it is named to the native client.
     */
    public static void setSocksFront(String hostAndPort) {
        socksFront = (hostAndPort == null || hostAndPort.trim().isEmpty())
                ? null : hostAndPort.trim();

        // The UDP relay, when one is named, is a separate thing from the front: the front carries
        // this app's own HTTPS through a SOCKS CONNECT, while the relay carries the MASQUE tunnel's
        // datagrams through a SOCKS UDP ASSOCIATE. They answer to different capabilities on the same
        // kind of node, so one being available says nothing about the other, and the tunnel needs the
        // second one precisely when the first cannot reach the edge by UDP.
        Log.i(TAG, socksFront == null
                ? "tunnel UDP leaves by the device's own socket"
                : "tunnel UDP leaves through SOCKS5 front " + socksFront);
    }

    public static String socksFront() {
        return socksFront;
    }

    /**
     * Names the proxy whose UDP ASSOCIATE carries the tunnel datagrams.
     *
     * <p>Separate from {@link #setSocksFront} on purpose: the front is asked for a CONNECT and
     * carries this app's own HTTPS, the relay is asked for an ASSOCIATE and carries the tunnel's
     * datagrams, and a node can do either without doing the other. Measured - every node in the pool
     * that completes an MTProto handshake answers a SOCKS greeting with EOF, because it speaks
     * MTProto on that port and closes anything else.
     */
    public static void setUdpRelay(String hostAndPort) {
        udpRelay = (hostAndPort == null || hostAndPort.trim().isEmpty())
                ? null : hostAndPort.trim();
        ColgramUdpTunnel.setUdpRelay(udpRelay);
        Log.i(TAG, udpRelay == null
                ? "tunnel UDP leaves from this device"
                : "tunnel UDP leaves through SOCKS5 relay " + udpRelay);
    }

    public static String udpRelay() {
        return udpRelay;
    }

    /**
     * Brings the tunnel up and records the verdict.
     *
     * Blocking, and it must be: the client opens a QUIC session, runs a TLS handshake and reads one
     * response, none of which belongs on the main thread. Callers are expected to own a worker.
     */
    public static void bringUp(Context ctx) throws Exception {
        bringUp(ctx, ColgramRouteEpoch.snapshot(), false);
    }

    public static void bringUp(Context ctx, long routeEpoch) throws Exception {
        bringUp(ctx, routeEpoch, false);
    }

    public static void bringUp(Context ctx, long routeEpoch, boolean explicitUserStart) throws Exception {
        if (!ColgramRouteEpoch.isCurrent(routeEpoch)) throw new InterruptedException("Запуск WARP отменён");
        if (ctx == null || !isAvailable(ctx)) throw new IllegalStateException(lastFailure);
        if (!explicitUserStart && hasRevokedMarker(ctx)) {
            throw new IllegalStateException("Разрешение Android VPN отозвано");
        }
        if (hasAuthoritativeExternalVpn(ctx)) throw new IllegalStateException("Активен другой Android VPN");
        serviceContext = ctx.getApplicationContext();
        final long sessionGen = explicitUserStart
                ? nextSessionGeneration(serviceContext)
                : currentSessionGeneration(serviceContext);
        if (explicitUserStart) {
            setRevokedMarker(serviceContext, false);
        }
        final long attempt = serviceState.begin();
        up = false;
        lastFailure = null;
        lastHealthProbeAtMs = 0L;
        staleHeartbeatPingSentAtMs = 0L;
        consecutiveVpnNotLiveCount = 0;
        firstVpnNotLiveAtMs = 0L;
        try {
            android.net.ConnectivityManager cmPre =
                    (android.net.ConnectivityManager) serviceContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            ensureVpnCallbackRegistered(cmPre);
        } catch (Throwable ignored) {}
        startupStage = "Запуск сервиса";
        final CountDownLatch done = new CountDownLatch(1);
        android.os.ResultReceiver callback = new android.os.ResultReceiver(null) {
            @Override protected void onReceiveResult(int code, android.os.Bundle data) {
                long now = safeElapsedMs();
                if (code == ColgramWarpState.FAILED || code == ColgramWarpState.STOPPED) {
                    try {
                        org.colgram.core.net.MasqueH2Engine.setSuspendedForWarpTun(false);
                    } catch (Throwable ignored) {}
                }
                if (!serviceState.accept(attempt, code, now)) return;
                if (data != null) {
                    int pid = data.getInt("pid", -1);
                    if (pid > 0) serviceState.recordServicePid(attempt, pid);
                }
                if (code == ColgramWarpState.STARTING) {
                    up = false;
                    try {
                        org.colgram.core.net.MasqueH2Engine.setSuspendedForWarpTun(false);
                    } catch (Throwable ignored) {}
                    String stage = data == null ? null : data.getString("stage");
                    if ("enrolling".equals(stage)) startupStage = "Регистрация в Cloudflare";
                    else if ("dialing".equals(stage)) startupStage = "Подключение к шлюзу Cloudflare";
                    else if ("trace".equals(stage)) startupStage = "Проверка трафика WARP";
                } else if (code == ColgramWarpState.RECONNECTING) {
                    up = false;
                    lastHealthProbeAtMs = 0L;
                    try {
                        org.colgram.core.net.MasqueH2Engine.setSuspendedForWarpTun(false);
                    } catch (Throwable ignored) {}
                    String stage = data == null ? null : data.getString("stage");
                    String err = data == null ? null : data.getString("error");
                    if ("offline".equals(stage)) {
                        startupStage = "Нет сети · ожидание WARP…";
                    } else if ("blackout".equals(stage)) {
                        startupStage = "Потерян трафик · переподключение WARP…";
                    } else if (err != null && !err.isEmpty()) {
                        startupStage = err;
                    } else {
                        startupStage = "Переподключение WARP…";
                    }
                    persist(serviceContext, lastTrace, false);
                    try {
                        ColgramDpiBypass.clearConnectionFailureBackoff();
                        ColgramDpiBypass.clearTransientCooldowns();
                    } catch (Throwable ignored) {}
                } else if (code == ColgramWarpState.UP) {
                    boolean firstUp = !up;
                    startupStage = null;
                    lastFailure = null;
                    lastHealthProbeAtMs = 0L;
                    staleHeartbeatPingSentAtMs = 0L;
                    consecutiveVpnNotLiveCount = 0;
                    firstVpnNotLiveAtMs = 0L;
                    clearReconnectingMarker(serviceContext);
                    String text = data == null ? null : data.getString("trace");
                    lastTrace = Collections.unmodifiableMap(ColgramMasqueNative.parseTrace(text == null ? "" : text));
                    up = true;
                    try {
                        ColgramProxyManager.clearOwnWarpVpnStopping();
                    } catch (Throwable ignored) {}
                    try {
                        org.colgram.core.net.MasqueH2Engine.setSuspendedForWarpTun(true);
                    } catch (Throwable ignored) {}
                    persist(serviceContext, lastTrace, true);
                    if (firstUp) {
                        ColgramDpiBypass.clearConnectionFailureBackoff();
                    }
                    boolean autonomousReconnectUp = firstUp && done.getCount() == 0L;
                    done.countDown();
                    if (autonomousReconnectUp && serviceContext != null) {
                        try {
                            ColgramProxyManager.onOverlayTransportChanged(
                                    serviceContext, ColgramRouteEpoch.snapshot());
                        } catch (Throwable ignored) {}
                    }
                } else if (code == ColgramWarpState.FAILED || code == ColgramWarpState.STOPPED) {
                    boolean wasUp = up;
                    try {
                        ColgramProxyManager.markOwnWarpVpnStopping();
                    } catch (Throwable ignored) {}
                    try {
                        org.colgram.core.net.MasqueH2Engine.setSuspendedForWarpTun(false);
                    } catch (Throwable ignored) {}
                    startupStage = null;
                    up = false;
                    lastHealthProbeAtMs = 0L;
                    String errMsg = data == null ? null : data.getString("error");
                    if (code == ColgramWarpState.FAILED) {
                        lastFailure = (errMsg == null || errMsg.isEmpty()) ? "WARP остановлен" : errMsg;
                    } else if (errMsg != null && !errMsg.isEmpty()) {
                        lastFailure = errMsg;
                    }
                    persist(serviceContext, lastTrace, false);
                    final Context ctxForNotify = serviceContext;
                    boolean revokeOrExternal = ColgramWarpTunnel.isRevokeOrExternalVpnReason(lastFailure);
                    if (wasUp || ColgramConfig.isWarpEnabled()
                            || (revokeOrExternal && ColgramWarpTunnel.isAutoRecoverWanted())) {
                        ColgramDpiBypass.clearConnectionFailureBackoff();
                        boolean allowAutoRecover = (code == ColgramWarpState.FAILED)
                                && !revokeOrExternal
                                && !hasRevokedMarker(ctxForNotify)
                                && !hasAuthoritativeExternalVpn(ctxForNotify);
                        ColgramWarpTunnel.onBackgroundWarpDropped(
                                ctxForNotify,
                                lastFailure,
                                allowAutoRecover);
                    }
                    done.countDown();
                }
                ColgramProxyManager.notifyProxySettingsChanged();
            }
        };
        try {
            String hintEdge = null;
            String hintMode = null;
            try {
                String lastEdge = org.colgram.core.net.MasqueH2Engine.getLastWorkingEdgeIp();
                if (lastEdge != null && !lastEdge.trim().isEmpty()) {
                    hintEdge = lastEdge.trim();
                }
                org.colgram.core.net.MasqueTlsDialer.TlsMode lastMode =
                        org.colgram.core.net.MasqueH2Engine.getLastWorkingTlsMode();
                if (lastMode != null) {
                    hintMode = lastMode.name();
                }
            } catch (Throwable ignored) {}
            final String finalHintEdge = hintEdge;
            final String finalHintMode = hintMode;
            AtomicReference<android.content.Intent> consent = new AtomicReference<>();
            boolean requested = ColgramRouteEpoch.runIfCurrent(routeEpoch, () -> {
                synchronized (STOP_DISPATCH_LOCK) {
                    vpnServiceStartDispatched.set(true);
                    lastStopDispatchedAtMs = 0L;
                }
                try {
                    consent.set(ColgramMasqueVpnService.startWithSessionGen(
                            serviceContext, localAddress(serviceContext),
                            effectiveEdgeForDial(serviceContext), socksFront, callback,
                            finalHintEdge, finalHintMode, explicitUserStart, sessionGen));
                } catch (RuntimeException startErr) {
                    vpnServiceStartDispatched.set(false);
                    throw startErr;
                }
                if (consent.get() != null) {
                    vpnServiceStartDispatched.set(false);
                }
            });
            if (!requested) throw new InterruptedException("Запуск WARP отменён");
            if (consent.get() != null) throw new IllegalStateException("Нужно разрешение Android на VPN");
            long deadline = android.os.SystemClock.elapsedRealtime() + ATTEMPT_TIMEOUT_MS;
            while (!done.await(250L, TimeUnit.MILLISECONDS)) {
                if (!serviceState.isCurrent(attempt) || !ColgramRouteEpoch.isCurrent(routeEpoch)) throw new InterruptedException("Запуск WARP отменён");
                if (serviceContext != null && !explicitUserStart && hasRevokedMarker(serviceContext)) {
                    throw new IllegalStateException("Разрешение Android VPN отозвано");
                }
                if (serviceContext != null && hasAuthoritativeExternalVpn(serviceContext)) {
                    throw new IllegalStateException("Активен другой Android VPN");
                }
                if (android.os.SystemClock.elapsedRealtime() >= deadline) {
                    String phase = startupStage;
                    Context stopCtx = serviceContext;
                    if (stopCtx != null) {
                        synchronized (STOP_DISPATCH_LOCK) {
                            vpnServiceStartDispatched.set(false);
                            lastStopDispatchedAtMs = safeElapsedMs();
                        }
                        try { ColgramMasqueVpnService.stop(stopCtx); } catch (Throwable ignored) {}
                    }
                    if (stopCtx != null && !explicitUserStart && hasRevokedMarker(stopCtx)) {
                        throw new IllegalStateException("Разрешение Android VPN отозвано");
                    }
                    if (stopCtx != null && hasAuthoritativeExternalVpn(stopCtx)) {
                        throw new IllegalStateException("Активен другой Android VPN");
                    }
                    throw new IllegalStateException((phase == null ? "Запуск WARP" : phase) + " — время ожидания истекло");
                }
            }
            if (!serviceState.isCurrent(attempt) || !isUp()) {
                if (lastFailure != null && ColgramWarpTunnel.isRevokeReasonOnly(lastFailure)) {
                    throw new IllegalStateException(lastFailure);
                }
                if (serviceContext != null && !explicitUserStart && hasRevokedMarker(serviceContext)) {
                    throw new IllegalStateException("Разрешение Android VPN отозвано");
                }
                if (serviceContext != null && hasAuthoritativeExternalVpn(serviceContext)) {
                    throw new IllegalStateException("Активен другой Android VPN");
                }
                throw new IllegalStateException(lastFailure == null ? "WARP не подключён" : lastFailure);
            }
        } catch (Exception error) {
            if (serviceState.isCurrent(attempt)) {
                lastFailure = error.getMessage();
                cancelPendingStart();
            }
            throw error;
        }
    }

    /** Invalidates late callbacks immediately; native teardown stays in the service process. */
    public static void cancelPendingStart() {
        try {
            ColgramProxyManager.markOwnWarpVpnStopping();
        } catch (Throwable ignored) {}
        try {
            org.colgram.core.net.MasqueH2Engine.setSuspendedForWarpTun(false);
        } catch (Throwable ignored) {}
        serviceState.stop();
        startupStage = null;
        up = false;
        lastHealthProbeAtMs = 0L;
        staleHeartbeatPingSentAtMs = 0L;
        unregisterVpnCallbackLocked(serviceContext);
        Context ctx = serviceContext;
        if (ctx != null) {
            dispatchVpnServiceStopOnce(ctx, true);
            try {
                persist(ctx, lastTrace, false);
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Whether the user asked for the whole device or only for a working tunnel.
     *
     * Default off, because installing a device-wide VPN changes what every other app on the phone
     * does, and that should be a choice rather than a side effect of switching WARP on.
     */
    private static boolean deviceWideRequested(Context ctx) {
        if (ctx == null) return false;
        return ColgramConfig.safeGetBoolean(
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE), "device_wide", false);
    }

    /** Turns the device-wide interface on or off. */
    public static void setDeviceWide(Context ctx, boolean enabled) {
        setDeviceWideInternal(ctx, enabled, true);
    }

    static void setDeviceWidePrefOnly(Context ctx, boolean enabled) {
        setDeviceWideInternal(ctx, enabled, false);
    }

    private static void setDeviceWideInternal(Context ctx, boolean enabled, boolean dispatchStop) {
        if (ctx == null) return;
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean("device_wide", enabled).apply();
        if (!enabled && dispatchStop) {
            try {
                ColgramProxyManager.markOwnWarpVpnStopping();
            } catch (Throwable ignored) {}
            try {
                org.colgram.core.net.MasqueH2Engine.setSuspendedForWarpTun(false);
            } catch (Throwable ignored) {}
            dispatchVpnServiceStopOnce(ctx.getApplicationContext(), true);
        }
    }

    public static boolean isDeviceWide(Context ctx) {
        return deviceWideRequested(ctx);
    }

    public static void bringDown() {
        bringDown(null);
    }

    static void bringDown(Context ctx) {
        Context target = resolveAppContext(ctx);
        boolean dispatchedStop = (serviceContext != null);
        cancelPendingStart();
        if (target != null) {
            setDeviceWideInternal(target, false, !dispatchedStop);
        }
    }

    private static void persist(Context ctx, Map<String, String> trace, boolean on) {
        if (ctx == null) return;
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        prefs.edit()
                .putBoolean(KEY_WARP_ON, on)
                .putLong(KEY_LAST_RUN_AT, System.currentTimeMillis())
                .putString(KEY_LAST_TRACE, trace.toString())
                .apply();
    }

    static final class InterfaceCandidate {
        final String name;
        final String ipv4;

        InterfaceCandidate(String name, String ipv4) {
            this.name = name;
            this.ipv4 = ipv4;
        }
    }

    /** True for interfaces that must NEVER be bound for MASQUE egress (loopback, VPN TUN, VoLTE/IMS/ePDG). */
    static boolean isDisallowedBindInterfaceName(String ifaceName) {
        if (ifaceName == null || ifaceName.isEmpty()) return true;
        String lower = ifaceName.trim().toLowerCase(Locale.ROOT);
        if (lower.isEmpty() || "lo".equals(lower)) return true;
        return lower.startsWith("tun")
                || lower.startsWith("wg")
                || lower.startsWith("ppp")
                || lower.startsWith("dummy")
                || lower.startsWith("sit")
                || lower.startsWith("ip6tnl")
                || lower.startsWith("p2p")
                || lower.startsWith("rmnet_ims")
                || lower.startsWith("ims")
                || lower.startsWith("epdg")
                || lower.startsWith("v4-")
                || lower.startsWith("r_rmnet_data")
                || lower.contains("ims");
    }

    /**
     * MediaTek devices (e.g. TECNO/Infinix/Xiaomi Helio/Dimensity) assign {@code ccmni0} to VoLTE IMS
     * (zero internet, restricted fwmark table) while LTE Internet lives on {@code ccmni2}/{@code ccmni1}.
     * Never pick {@code ccmni0} from blind interface enumeration when ConnectivityManager didn't name it active.
     */
    static boolean isFallbackSuspectImsInterface(String ifaceName) {
        if (ifaceName == null) return false;
        String lower = ifaceName.trim().toLowerCase(Locale.ROOT);
        return "ccmni0".equals(lower) || lower.startsWith("ccmni_ims");
    }

    static boolean isUsableBindIpv4(String ip) {
        if (ip == null || ip.isEmpty() || ip.indexOf(':') >= 0) return false;
        if (ip.startsWith("127.") || ip.startsWith("0.") || ip.startsWith("169.254.")) return false;
        // The emulator's NAT gateway cannot be used as a local bind address.
        if (ip.startsWith("10.0.2.") && ip.endsWith(".2")) return false;
        return true;
    }

    /**
     * Pure deterministic active-Internet IPv4 resolver used by {@link #localAddress(Context)} and tests.
     * Prefers ConnectivityManager's active {@code NET_CAPABILITY_INTERNET && !TRANSPORT_VPN} LinkProperties
     * IPv4 address and strictly skips IMS/VoLTE interfaces ({@code ccmni0} when non-active, {@code rmnet_ims*},
     * {@code ims*}, {@code epdg*}, {@code v4-*}).
     */
    static String resolveActiveInternetIpv4(String activeInternetIface,
                                            List<String> activeInternetIpv4s,
                                            List<InterfaceCandidate> enumerated) {
        boolean activeAllowed = activeInternetIface == null || activeInternetIface.isEmpty()
                || !isDisallowedBindInterfaceName(activeInternetIface);
        if (activeAllowed && activeInternetIpv4s != null) {
            for (String ip : activeInternetIpv4s) {
                if (isUsableBindIpv4(ip)) return ip;
            }
        }
        if (enumerated == null || enumerated.isEmpty()) return "";
        if (activeAllowed && activeInternetIface != null && !activeInternetIface.isEmpty()) {
            for (InterfaceCandidate c : enumerated) {
                if (c != null && activeInternetIface.equalsIgnoreCase(c.name) && isUsableBindIpv4(c.ipv4)) {
                    return c.ipv4;
                }
            }
        }
        String wifiOrEth = null;
        String otherNonIms = null;
        for (InterfaceCandidate c : enumerated) {
            if (c == null || isDisallowedBindInterfaceName(c.name) || isFallbackSuspectImsInterface(c.name)) {
                continue;
            }
            if (!isUsableBindIpv4(c.ipv4)) continue;
            String lower = c.name.toLowerCase(Locale.ROOT);
            if (wifiOrEth == null && (lower.startsWith("wlan") || lower.startsWith("eth"))) {
                wifiOrEth = c.ipv4;
            } else if (otherNonIms == null) {
                otherNonIms = c.ipv4;
            }
        }
        if (wifiOrEth != null) return wifiOrEth;
        if (otherNonIms != null) return otherNonIms;
        return "";
    }

    /**
     * Selects the bind IPv4 string passed to {@code libcolgrammasque.so}.
     * On real non-emulator cellular devices without a conflicting local VPN, returns {@code ""} (wildcard)
     * so Android {@code netd} fwmark routing (e.g. {@code table 1016 -> ccmni2}) always chooses the real
     * active Internet PDN and survives carrier IP/interface transitions without ever binding IMS {@code ccmni0}.
     */
    static String selectBindAddressForDial(String activeInternetIface,
                                           List<String> activeInternetIpv4s,
                                           boolean activeIsCellular,
                                           boolean activeIsVpn,
                                           boolean isEmulator,
                                           List<InterfaceCandidate> enumerated) {
        if (activeIsCellular && !isEmulator && !activeIsVpn) {
            return "";
        }
        return resolveActiveInternetIpv4(activeInternetIface, activeInternetIpv4s, enumerated);
    }

    static boolean isEmulatorBuild() {
        try {
            String fp = android.os.Build.FINGERPRINT;
            String model = android.os.Build.MODEL;
            String product = android.os.Build.PRODUCT;
            String hw = android.os.Build.HARDWARE;
            if (fp != null && (fp.startsWith("generic") || fp.startsWith("unknown")
                    || fp.contains("emulator") || fp.contains("sdk_gphone"))) {
                return true;
            }
            if (model != null && (model.contains("Emulator") || model.contains("Android SDK built for"))) {
                return true;
            }
            if (product != null && (product.contains("sdk_gphone") || product.contains("emulator")
                    || product.contains("vbox86p"))) {
                return true;
            }
            return hw != null && (hw.contains("goldfish") || hw.contains("ranchu"));
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Picks the MASQUE edge passed to {@code ColgramMasqueVpnService}: preserves explicit user override
     * verbatim; on confirmed strict-L3 cellular carriers passes {@code 162.159.198.1:443} so the
     * prebuilt {@code libcolgrammasque.so} skips the redundant 2.5s UDP/:4500 retry before H2 TCP/443
     * (while still trying {@code .1}, {@code .2}, {@code 193.10}, {@code 197.4} over H2).
     */
    static String effectiveEdgeForDial(Context ctx) {
        String override = ctx != null ? edgeOverride(ctx) : null;
        if (override != null && !override.trim().isEmpty()) {
            return override.trim();
        }
        try {
            if (ColgramConfig.isNetPulseMobileV2Enabled()) {
                return null;
            }
            if (ColgramDpiBypass.isStrictL3WhitelistDetected() && ColgramDpiBypass.isCellularNetwork()) {
                return "162.159.198.1:443";
            }
        } catch (Throwable ignored) {}
        return null;
    }

    static String localAddress() {
        return localAddress(resolveAppContext(null));
    }

    /**
     * Resolves the local bind IPv4 for MASQUE without ever binding MediaTek/Qualcomm VoLTE IMS
     * interfaces ({@code ccmni0}, {@code rmnet_ims*}, {@code ims*}, {@code epdg*}, {@code v4-*}).
     */
    static String localAddress(Context ctx) {
        String activeIface = null;
        List<String> activeIpv4s = new ArrayList<>();
        boolean activeIsCellular = false;
        boolean activeIsVpn = false;
        boolean cmQueried = false;
        if (ctx != null) {
            try {
                if (android.os.Build.VERSION.SDK_INT >= 23) {
                    android.net.ConnectivityManager cm =
                            (android.net.ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                    if (cm != null) {
                        cmQueried = true;
                        android.net.Network active = cm.getActiveNetwork();
                        android.net.NetworkCapabilities activeCaps =
                                active != null ? cm.getNetworkCapabilities(active) : null;
                        if (activeCaps != null
                                && activeCaps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                            activeIsVpn = true;
                        }
                        android.net.Network phys = null;
                        android.net.NetworkCapabilities physCaps = null;
                        if (active != null && activeCaps != null
                                && activeCaps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                                && !activeCaps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                            phys = active;
                            physCaps = activeCaps;
                        } else {
                            android.net.Network[] all = cm.getAllNetworks();
                            int bestScore = Integer.MIN_VALUE;
                            if (all != null) {
                                for (android.net.Network net : all) {
                                    if (net == null) continue;
                                    android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                                    if (caps == null
                                            || !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                                            || caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                                        continue;
                                    }
                                    android.net.LinkProperties lp = cm.getLinkProperties(net);
                                    String ifName = lp != null ? lp.getInterfaceName() : null;
                                    if (isDisallowedBindInterfaceName(ifName)) continue;
                                    int score = 0;
                                    if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) score += 1000;
                                    else if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)) score += 900;
                                    else if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) score += 200;
                                    if (caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) score += 400;
                                    if (score > bestScore) {
                                        bestScore = score;
                                        phys = net;
                                        physCaps = caps;
                                    }
                                }
                            }
                        }
                        if (phys != null && physCaps != null) {
                            boolean meteredWifiHotspot = physCaps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                                    && !physCaps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
                            activeIsCellular = (physCaps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)
                                    && !physCaps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI))
                                    || meteredWifiHotspot;
                            android.net.LinkProperties lp = cm.getLinkProperties(phys);
                            if (lp != null) {
                                activeIface = lp.getInterfaceName();
                                List<android.net.LinkAddress> addrs = lp.getLinkAddresses();
                                if (addrs != null) {
                                    for (android.net.LinkAddress la : addrs) {
                                        if (la == null || !(la.getAddress() instanceof Inet4Address)) continue;
                                        String ip = la.getAddress().getHostAddress();
                                        if (isUsableBindIpv4(ip)) activeIpv4s.add(ip);
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                safeLogW("ConnectivityManager active network lookup failed: " + t);
            }
        }
        boolean emulator = isEmulatorBuild();
        if (activeIsCellular && !emulator && !activeIsVpn) {
            return "";
        }
        if (!activeIpv4s.isEmpty() && (activeIface == null || !isDisallowedBindInterfaceName(activeIface))) {
            return selectBindAddressForDial(activeIface, activeIpv4s, activeIsCellular, activeIsVpn, emulator,
                    Collections.<InterfaceCandidate>emptyList());
        }
        if (!cmQueried && !emulator) {
            try {
                if (ColgramDpiBypass.isCellularNetwork()) return "";
            } catch (Throwable ignored) {}
        }
        List<InterfaceCandidate> enumerated = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
            while (nics != null && nics.hasMoreElements()) {
                NetworkInterface nic = nics.nextElement();
                if (nic == null || !nic.isUp() || nic.isLoopback()) continue;
                String name = nic.getName();
                if (isDisallowedBindInterfaceName(name)) continue;
                for (Enumeration<InetAddress> addrs = nic.getInetAddresses(); addrs.hasMoreElements(); ) {
                    InetAddress addr = addrs.nextElement();
                    if (!(addr instanceof Inet4Address)) continue;
                    String ip = addr.getHostAddress();
                    if (isUsableBindIpv4(ip)) {
                        enumerated.add(new InterfaceCandidate(name, ip));
                    }
                }
            }
        } catch (Throwable t) {
            safeLogW("cannot enumerate interfaces: " + t);
        }
        return selectBindAddressForDial(activeIface, activeIpv4s, activeIsCellular, activeIsVpn, emulator, enumerated);
    }

    private static void safeLogI(String msg) {
        try {
            Log.i(TAG, msg);
        } catch (Throwable ignored) {}
    }

    private static void safeLogW(String msg) {
        try {
            Log.w(TAG, msg);
        } catch (Throwable ignored) {}
    }

    // =========================================================================
    // CG38: Zero-VPN-Permission Local SOCKS5 WARP MASQUE H2 Bridge (127.0.0.1)
    // =========================================================================
    // Pure-Java Cloudflare WARP MASQUE over HTTP/2 TCP/443 (162.159.198.2/.1/193.10)
    // using real Cloudflare /v0a4471/reg enrolment + secp256r1 client cert + peer SPKI pin
    // + HTTP/2 CONNECT cf-connect-ip + RFC 9000 varint IPv4 capsules + userspace TCP.
    // Exists because:
    //   1. Strict-L3 Russian mobile carriers (e.g. YOTA/MegaFon LTE) blackhole 100% of
    //      Telegram CIDRs while leaving Cloudflare MASQUE H2 TCP/443 100% open.
    //   2. Free public SOCKS5 proxies churn within minutes, whereas Cloudflare MASQUE H2
    //      is zero-churn and requires NO Android VPN permission popup (and bypasses
    //      ColgramMasqueVpnService's addDisallowedApplication(ownPackage) exclusion!).

    interface LocalBridgeStarter {
        int start(Context ctx, long timeoutMs);
    }

    private static final String KEY_H2_PRIV_B64 = "h2_bridge_priv_pkcs8_b64";
    private static final String KEY_H2_PUB_B64 = "h2_bridge_pub_spki_b64";
    private static final String KEY_H2_PEER_SPKI_B64 = "h2_bridge_peer_spki_b64";
    private static final String KEY_H2_TUNNEL_V4 = "h2_bridge_tunnel_v4";
    private static final String KEY_H2_BULK_PRIV_B64 = "h2_bulk_priv_pkcs8_b64";
    private static final String KEY_H2_BULK_PUB_B64 = "h2_bulk_pub_spki_b64";
    private static final String KEY_H2_BULK_PEER_SPKI_B64 = "h2_bulk_peer_spki_b64";
    private static final String KEY_H2_BULK_TUNNEL_V4 = "h2_bulk_tunnel_v4";
    static final long LOCAL_BRIDGE_FAIL_COOLDOWN_MS = 4_000L;

    private static final Object LOCAL_BRIDGE_LOCK = new Object();
    private static final Object LOCAL_BRIDGE_START_SERIAL = new Object();
    private static final AtomicLong localBridgeGeneration = new AtomicLong(0L);
    private static final AtomicBoolean localBridgeStarting = new AtomicBoolean(false);
    private static volatile LocalMasqueH2Bridge activeLocalBridge;
    private static volatile int testLocalBridgePortOverride = 0;
    private static volatile Boolean testLocalBridgeHealthyOverride = null;
    private static volatile Boolean testLocalBridgeStartingOverride = null;
    private static volatile java.util.function.Consumer<String> localBridgeRecycleHookForTest;
    private static volatile long localBridgeLastFailAtMs = 0L;
    private static final AtomicLong lastUnhealthyRecycleAtMs = new AtomicLong(0L);
    static final long LOCAL_BRIDGE_UNHEALTHY_RECYCLE_COOLDOWN_MS = 10_000L;
    private static volatile LocalBridgeStarter localBridgeTestStarter;
    private static volatile MasqueIdentity cachedLocalIdentity;
    private static volatile MasqueIdentity cachedLocalBulkIdentity;
    private static volatile String lastLocalBridgeError;

    static String lastLocalBridgeError() {
        return lastLocalBridgeError;
    }

    static void setLocalBridgeStarterForTest(LocalBridgeStarter starter) {
        localBridgeTestStarter = starter;
    }

    static void setLocalBridgePortForTest(int port) {
        testLocalBridgePortOverride = Math.max(0, port);
    }

    static void setLocalBridgeHealthyForTest(Boolean healthy) {
        testLocalBridgeHealthyOverride = healthy;
    }

    static void setLocalBridgeStartingForTest(Boolean starting) {
        testLocalBridgeStartingOverride = starting;
    }

    static void setLocalBridgeRecycleHookForTest(java.util.function.Consumer<String> hook) {
        localBridgeRecycleHookForTest = hook;
    }

    static void setActiveLocalBridgeForTest(LocalMasqueH2Bridge bridge) {
        activeLocalBridge = bridge;
    }

    static void resetUnhealthyRecycleCooldownForTest() {
        lastUnhealthyRecycleAtMs.set(0L);
    }

    static boolean shouldRecycleUnhealthyLocalBridge(
            boolean bridgeActive, boolean bridgeHealthy, boolean openAndUnwedged) {
        return bridgeActive && !bridgeHealthy && !openAndUnwedged;
    }

    static boolean tryAcquireUnhealthyRecycleWindow(long nowMs) {
        long ts = nowMs > 0L ? nowMs : 1L;
        while (true) {
            long prev = lastUnhealthyRecycleAtMs.get();
            if (prev > 0L && ts >= prev && (ts - prev) < LOCAL_BRIDGE_UNHEALTHY_RECYCLE_COOLDOWN_MS) {
                return false;
            }
            if (lastUnhealthyRecycleAtMs.compareAndSet(prev, ts)) {
                return true;
            }
        }
    }

    public static int activeLocalSocksPort() {
        int override = testLocalBridgePortOverride;
        if (override > 0) return override;
        LocalMasqueH2Bridge bridge = activeLocalBridge;
        return (bridge != null && bridge.isAlive()) ? bridge.localPort() : 0;
    }

    public static boolean isLocalSocksBridgeActive() {
        return activeLocalSocksPort() > 0;
    }

    /**
     * True when the local WARP MASQUE H2 SOCKS5 bridge is bound, its H2 carrier is not wedged
     * (&gt; 8s TX/PING stall), and consecutive carrier handshake failures are below the health limit.
     */
    public static boolean isLocalSocksBridgeHealthy() {
        Boolean healthOverride = testLocalBridgeHealthyOverride;
        if (healthOverride != null) return healthOverride;
        if (testLocalBridgePortOverride > 0) return true;
        LocalMasqueH2Bridge bridge = activeLocalBridge;
        return bridge != null && bridge.isHealthy();
    }

    /**
     * CG49: True when the local WARP MASQUE H2 bridge is alive and currently holds an open,
     * unwedged interactive H2 carrier (even if {@code consecutiveCarrierFailStreak >= 4} while
     * awaiting the first PING ACK / DATA frame / 10s stability confirmation).
     */
    public static boolean isLocalSocksBridgeOpenAndUnwedged() {
        Boolean healthOverride = testLocalBridgeHealthyOverride;
        if (healthOverride != null) return healthOverride;
        if (testLocalBridgePortOverride > 0) return true;
        LocalMasqueH2Bridge bridge = activeLocalBridge;
        return bridge != null && bridge.isOpenAndUnwedged();
    }

    /**
     * CG49: True when the active local bridge hit {@code H2_MAX_PROACTIVE_RECONNECT_ATTEMPTS} and
     * paused automatic proactive reconnects until recovery reset.
     */
    public static boolean isLocalBridgeReconnectPaused() {
        LocalMasqueH2Bridge bridge = activeLocalBridge;
        return bridge != null && bridge.isAlive() && bridge.isReconnectPaused();
    }

    /**
     * CG49: Rate-limited wrapper around {@link #recycleLocalBridgeCarrier(String)} so repeated
     * unhealthy-bridge checks never thrash carriers faster than once per 10s.
     */
    public static boolean recycleLocalBridgeCarrierRateLimited(String reason) {
        if (!tryAcquireUnhealthyRecycleWindow(LocalMasqueH2Bridge.safeMonotonicMs())) {
            return false;
        }
        recycleLocalBridgeCarrier(reason);
        return true;
    }

    /**
     * CG47: Clears carrier reconnect fail streaks after an explicit network recovery or foreground resume
     * and wakes proactive reconnect if the bridge is alive with no open interactive carrier.
     */
    public static void resetLocalBridgeFailStreak(String reason) {
        localBridgeLastFailAtMs = 0L;
        LocalMasqueH2Bridge bridge = activeLocalBridge;
        if (bridge != null && bridge.isAlive()) {
            bridge.resetFailStreaksForRecovery(reason != null ? reason : "recovery");
        }
    }

    /**
     * Force-closes any wedged/stale H2 carrier inside the local WARP MASQUE SOCKS5 bridge and
     * proactively brings up a fresh H2 carrier across {@code H2_EDGE_IPS}.
     */
    public static void recycleLocalBridgeCarrier(String reason) {
        String why = (reason != null && !reason.isEmpty()) ? reason : "unspecified";
        try {
            ColgramTelegramWsBridge.drainL3HotPool();
        } catch (Throwable ignored) {}
        java.util.function.Consumer<String> hook = localBridgeRecycleHookForTest;
        if (hook != null) {
            try { hook.accept(why); } catch (Throwable ignored) {}
        }
        LocalMasqueH2Bridge bridge = activeLocalBridge;
        if (bridge != null && bridge.isAlive()) {
            bridge.recycleCarrier(why);
        } else {
            localBridgeLastFailAtMs = 0L;
        }
    }

    public static boolean isLocalSocksBridgeStarting() {
        Boolean override = testLocalBridgeStartingOverride;
        return override != null ? override : localBridgeStarting.get();
    }

    /**
     * CG42: Non-destructive liveness probe for cellular->cellular bearer flaps: enqueues a single
     * H2 PING on the active carrier without tearing down live flows or stopping the bridge.
     */
    public static boolean probeLocalBridgeLivenessAsync() {
        LocalMasqueH2Bridge bridge = activeLocalBridge;
        if (bridge == null || !bridge.isAlive()) return false;
        return bridge.probeCarrierLiveness();
    }

    static volatile java.util.function.LongConsumer wakeProbeHookForTest;

    static void setWakeProbeHookForTest(java.util.function.LongConsumer hook) {
        wakeProbeHookForTest = hook;
    }

    /**
     * CG43: Instant wake liveness probe for LocalMasqueH2Bridge. Sends an immediate H2 PING
     * with a clamped fast ACK deadline (1_000..4_500 ms) when last RX is stale (>= 5s) or
     * when fastAckTimeoutMs <= 2_500L and no ping is already in flight. Healthy carriers
     * answer in ~100ms with zero teardown; dead carriers recycle in <2.2s.
     */
    public static void probeLocalBridgeLivenessOnWakeAsync(long fastAckTimeoutMs) {
        long clamped = Math.max(LocalMasqueH2Bridge.H2_WAKE_PROBE_MIN_ACK_TIMEOUT_MS,
                Math.min(LocalMasqueH2Bridge.H2_PING_ACK_TIMEOUT_MS, fastAckTimeoutMs));
        java.util.function.LongConsumer hook = wakeProbeHookForTest;
        if (hook != null) {
            try { hook.accept(clamped); } catch (Throwable ignored) {}
        }
        LocalMasqueH2Bridge bridge = activeLocalBridge;
        if (bridge == null || !bridge.isAlive()) return;
        bridge.probeCarrierLivenessOnWake(clamped);
    }

    public static void stopLocalSocksBridge() {
        testLocalBridgePortOverride = 0;
        testLocalBridgeHealthyOverride = null;
        testLocalBridgeStartingOverride = null;
        lastUnhealthyRecycleAtMs.set(0L);
        localBridgeGeneration.incrementAndGet();
        try {
            ColgramTelegramWsBridge.drainL3HotPool();
        } catch (Throwable ignored) {}
        LocalMasqueH2Bridge old;
        synchronized (LOCAL_BRIDGE_LOCK) {
            old = activeLocalBridge;
            activeLocalBridge = null;
        }
        if (old != null) {
            old.close();
        }
    }

    private static boolean isExternalVpnActiveForLocalBridge(Context ctx) {
        if (ctx != null) {
            try {
                if (hasAuthoritativeExternalVpn(ctx)) return true;
            } catch (Throwable ignored) {}
            try {
                if (ColgramProxyManager.hasExternalSystemVpn(ctx)) return true;
            } catch (Throwable ignored) {}
        }
        return false;
    }

    public static void startLocalSocksBridgeAsync(final Context ctx, final Runnable onReady) {
        final Context app = resolveAppContext(ctx);
        if (isExternalVpnActiveForLocalBridge(app)) {
            return;
        }
        if (isLocalSocksBridgeActive()) {
            if (onReady != null) {
                try { onReady.run(); } catch (Throwable ignored) {}
            }
            return;
        }
        long now = safeElapsedMs();
        long lastFail = localBridgeLastFailAtMs;
        if (lastFail > 0L && now >= lastFail && (now - lastFail) < LOCAL_BRIDGE_FAIL_COOLDOWN_MS) {
            return;
        }
        if (!localBridgeStarting.compareAndSet(false, true)) return;
        Thread t = new Thread(() -> {
            try {
                if (isExternalVpnActiveForLocalBridge(app)) {
                    return;
                }
                int port = startLocalSocksBridgeInternal(app, 12_000L);
                if (port > 0) {
                    localBridgeLastFailAtMs = 0L;
                    safeLogI("WARP_MASQUE_H2_LOCAL_BRIDGE_UP 127.0.0.1:" + port);
                    if (onReady != null) {
                        try { onReady.run(); } catch (Throwable ignored) {}
                    }
                } else {
                    localBridgeLastFailAtMs = safeElapsedMs();
                }
            } catch (Throwable err) {
                localBridgeLastFailAtMs = safeElapsedMs();
                safeLogW("WARP_MASQUE_H2_LOCAL_BRIDGE failed: " + err.getMessage());
            } finally {
                localBridgeStarting.set(false);
            }
        }, "colgram-warp-h2-boot");
        t.setDaemon(true);
        installUncaughtHandler(t);
        t.start();
    }

    public static int startLocalSocksBridgeBlocking(Context ctx, long timeoutMs) {
        Context app = resolveAppContext(ctx);
        if (isExternalVpnActiveForLocalBridge(app)) return 0;
        if (isLocalSocksBridgeActive()) return activeLocalSocksPort();
        return startLocalSocksBridgeInternal(app, Math.max(3_000L, timeoutMs));
    }

    private static int startLocalSocksBridgeInternal(Context ctx, long timeoutMs) {
        LocalBridgeStarter testStarter = localBridgeTestStarter;
        if (testStarter != null) {
            int p = testStarter.start(ctx, timeoutMs);
            if (p > 0) {
                testLocalBridgePortOverride = p;
            }
            return p;
        }
        if (isExternalVpnActiveForLocalBridge(ctx)) {
            return 0;
        }
        // CG41: NEVER hold LOCAL_BRIDGE_LOCK across blocking Cloudflare enrolment or H2 connect I/O!
        // Serialize concurrent starts on LOCAL_BRIDGE_START_SERIAL while LOCAL_BRIDGE_LOCK stays
        // non-blocking so stopLocalSocksBridge() never freezes ConnectivityThread or callers.
        synchronized (LOCAL_BRIDGE_START_SERIAL) {
            if (isExternalVpnActiveForLocalBridge(ctx)) {
                return 0;
            }
            LocalMasqueH2Bridge stale = null;
            final long startGen;
            synchronized (LOCAL_BRIDGE_LOCK) {
                if (activeLocalBridge != null && activeLocalBridge.isAlive()) {
                    return activeLocalBridge.localPort();
                }
                if (activeLocalBridge != null) {
                    stale = activeLocalBridge;
                    activeLocalBridge = null;
                }
                startGen = localBridgeGeneration.get();
            }
            if (stale != null) {
                try { stale.close(); } catch (Throwable ignored) {}
            }
            LocalMasqueH2Bridge bridge = null;
            boolean installed = false;
            try {
                MasqueIdentity id = loadOrEnrolLocalIdentity(ctx, Math.min(timeoutMs, 8_000L));
                MasqueIdentity bulkId = loadCachedIdentity(ctx, true);
                if (localBridgeGeneration.get() != startGen || isExternalVpnActiveForLocalBridge(ctx)) {
                    return 0;
                }
                bridge = new LocalMasqueH2Bridge(id, bulkId, ctx);
                bridge.start(Math.min(timeoutMs, 8_000L));
                synchronized (LOCAL_BRIDGE_LOCK) {
                    if (localBridgeGeneration.get() != startGen || isExternalVpnActiveForLocalBridge(ctx)) {
                        return 0;
                    }
                    if (activeLocalBridge != null && activeLocalBridge.isAlive()) {
                        return activeLocalBridge.localPort();
                    }
                    activeLocalBridge = bridge;
                    installed = true;
                }
                lastLocalBridgeError = null;
                return bridge.localPort();
            } catch (Throwable err) {
                String msg = err.getClass().getSimpleName() + ": " + err.getMessage();
                if (err.getCause() != null) {
                    msg += " [cause=" + err.getCause().getClass().getSimpleName() + ": " + err.getCause().getMessage() + "]";
                }
                lastLocalBridgeError = msg;
                safeLogW("LocalMasqueH2Bridge start failed: " + msg);
                return 0;
            } finally {
                if (!installed && bridge != null) {
                    try { bridge.close(); } catch (Throwable ignored) {}
                }
            }
        }
    }

    static void clearCachedLocalIdentity(Context ctx) {
        clearCachedIdentityForRole(ctx, false);
    }

    static void clearCachedBulkIdentity(Context ctx) {
        clearCachedIdentityForRole(ctx, true);
    }

    private static void clearCachedIdentityForRole(Context ctx, boolean bulk) {
        if (bulk) {
            cachedLocalBulkIdentity = null;
        } else {
            cachedLocalIdentity = null;
        }
        if (ctx != null) {
            try {
                SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                prefs.edit()
                        .remove(bulk ? KEY_H2_BULK_PRIV_B64 : KEY_H2_PRIV_B64)
                        .remove(bulk ? KEY_H2_BULK_PUB_B64 : KEY_H2_PUB_B64)
                        .remove(bulk ? KEY_H2_BULK_PEER_SPKI_B64 : KEY_H2_PEER_SPKI_B64)
                        .remove(bulk ? KEY_H2_BULK_TUNNEL_V4 : KEY_H2_TUNNEL_V4)
                        .apply();
            } catch (Throwable ignored) {}
        }
    }

    static void installUncaughtHandler(Thread t) {
        if (t == null) return;
        t.setUncaughtExceptionHandler((th, ex) ->
                safeLogW("Uncaught exception on " + th.getName() + ": " + ex));
    }

    static final class MasqueIdentity {
        final PrivateKey privateKey;
        final byte[] publicSpki;
        final byte[] peerSpki;
        final byte[] tunnelIpv4;
        volatile X509Certificate cert;
        volatile long certExpiresAtMs;

        MasqueIdentity(PrivateKey privateKey, byte[] publicSpki, byte[] peerSpki, byte[] tunnelIpv4) {
            this.privateKey = privateKey;
            this.publicSpki = publicSpki;
            this.peerSpki = peerSpki;
            this.tunnelIpv4 = tunnelIpv4;
        }

        synchronized X509Certificate ensureCert() throws Exception {
            long now = System.currentTimeMillis();
            if (cert != null && now < certExpiresAtMs - 60_000L) {
                return cert;
            }
            byte[] der = mintBareSelfSignedCertDer(privateKey, publicSpki);
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            cert = (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(der));
            certExpiresAtMs = now + 23L * 3600L * 1000L;
            return cert;
        }
    }

    private static MasqueIdentity loadOrEnrolLocalIdentity(Context ctx, long timeoutMs) throws Exception {
        return loadOrEnrolIdentity(ctx, timeoutMs, false);
    }

    private static MasqueIdentity loadCachedIdentity(Context ctx, boolean bulk) {
        MasqueIdentity cached = bulk ? cachedLocalBulkIdentity : cachedLocalIdentity;
        if (cached != null) return cached;
        if (ctx != null) {
            try {
                SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                String privB64 = ColgramConfig.safeGetString(prefs, bulk ? KEY_H2_BULK_PRIV_B64 : KEY_H2_PRIV_B64, null);
                String pubB64 = ColgramConfig.safeGetString(prefs, bulk ? KEY_H2_BULK_PUB_B64 : KEY_H2_PUB_B64, null);
                String peerB64 = ColgramConfig.safeGetString(prefs, bulk ? KEY_H2_BULK_PEER_SPKI_B64 : KEY_H2_PEER_SPKI_B64, null);
                String v4 = ColgramConfig.safeGetString(prefs, bulk ? KEY_H2_BULK_TUNNEL_V4 : KEY_H2_TUNNEL_V4, null);
                if (privB64 != null && pubB64 != null && peerB64 != null && v4 != null) {
                    byte[] privDer = b64Decode(privB64);
                    byte[] pubDer = b64Decode(pubB64);
                    byte[] peerDer = b64Decode(peerB64);
                    byte[] ipBytes = parseIpv4Bytes(v4);
                    if (privDer.length > 0 && pubDer.length > 0 && peerDer.length > 0 && ipBytes != null) {
                        KeyFactory kf = KeyFactory.getInstance("EC");
                        PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(privDer));
                        MasqueIdentity loaded = new MasqueIdentity(priv, pubDer, peerDer, ipBytes);
                        loaded.ensureCert();
                        if (bulk) {
                            cachedLocalBulkIdentity = loaded;
                        } else {
                            cachedLocalIdentity = loaded;
                        }
                        return loaded;
                    }
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static MasqueIdentity loadOrEnrolIdentity(Context ctx, long timeoutMs, boolean bulk) throws Exception {
        MasqueIdentity existing = loadCachedIdentity(ctx, bulk);
        if (existing != null) return existing;
        MasqueIdentity fresh = enrolMasqueIdentity(timeoutMs);
        fresh.ensureCert();
        if (bulk) {
            cachedLocalBulkIdentity = fresh;
        } else {
            cachedLocalIdentity = fresh;
        }
        if (ctx != null) {
            try {
                SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                prefs.edit()
                        .putString(bulk ? KEY_H2_BULK_PRIV_B64 : KEY_H2_PRIV_B64, b64Encode(fresh.privateKey.getEncoded()))
                        .putString(bulk ? KEY_H2_BULK_PUB_B64 : KEY_H2_PUB_B64, b64Encode(fresh.publicSpki))
                        .putString(bulk ? KEY_H2_BULK_PEER_SPKI_B64 : KEY_H2_PEER_SPKI_B64, b64Encode(fresh.peerSpki))
                        .putString(bulk ? KEY_H2_BULK_TUNNEL_V4 : KEY_H2_TUNNEL_V4, formatIpv4(fresh.tunnelIpv4))
                        .apply();
            } catch (Throwable ignored) {}
        }
        return fresh;
    }

    private static MasqueIdentity enrolMasqueIdentity(long timeoutMs) throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"), new SecureRandom());
        KeyPair kp = kpg.generateKeyPair();
        byte[] pubSpki = kp.getPublic().getEncoded();
        byte[] wgDummy = new byte[32];
        new SecureRandom().nextBytes(wgDummy);

        String regBody = "{"
                + "\"fcm_token\":\"\","
                + "\"install_id\":\"\","
                + "\"tos\":\"2024-06-01T00:00:00.000Z\","
                + "\"model\":\"PC\","
                + "\"serial_number\":\"" + UUID.randomUUID().toString() + "\","
                + "\"locale\":\"en_US\","
                + "\"os_version\":\"\","
                + "\"key\":\"" + b64Encode(wgDummy) + "\","
                + "\"key_type\":\"curve25519\","
                + "\"tunnel_type\":\"wireguard\""
                + "}";
        long totalBudgetMs = Math.max(2_000L, Math.min(timeoutMs, 8_000L));
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(totalBudgetMs);
        int regTimeoutMs = (int) Math.max(500L, Math.min(totalBudgetMs, 5_000L));
        String regResp = callCloudflareApi("POST", "/v0a4471/reg", null, regBody, regTimeoutMs, deadlineNs);
        String id = extractJsonString(regResp, "id");
        String token = extractJsonString(regResp, "token");
        if (id == null || id.isEmpty() || token == null || token.isEmpty()) {
            throw new IOException("Cloudflare WARP reg missing id/token");
        }

        String patchBody = "{"
                + "\"key\":\"" + b64Encode(pubSpki) + "\","
                + "\"key_type\":\"secp256r1\","
                + "\"tunnel_type\":\"masque\""
                + "}";
        long remainingAfterRegMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
        if (remainingAfterRegMs <= 300L) {
            throw new IOException("Cloudflare WARP enrol deadline exceeded before PATCH");
        }
        String patchResp = callCloudflareApi("PATCH", "/v0a4471/reg/" + id, token, patchBody,
                (int) Math.min(remainingAfterRegMs, 5_000L), deadlineNs);
        String v4 = extractInterfaceIpv4(patchResp);
        if (v4 == null || v4.isEmpty()) v4 = "172.16.0.2";
        byte[] tunnelIp = parseIpv4Bytes(v4);
        if (tunnelIp == null) tunnelIp = new byte[]{(byte) 172, 16, 0, 2};
        String peerPub = extractJsonString(patchResp, "public_key");
        if (peerPub == null || peerPub.isEmpty()) {
            throw new IOException("Cloudflare WARP masque patch missing peer public_key");
        }
        String cleanPeer = peerPub
                .replace("\\n", "\n")
                .replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replaceAll("\\s+", "");
        byte[] peerSpki = b64Decode(cleanPeer);
        if (peerSpki.length < 32) {
            throw new IOException("Cloudflare WARP masque peer SPKI invalid");
        }
        // Validate SPKI parses cleanly
        KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(peerSpki));
        return new MasqueIdentity(kp.getPrivate(), pubSpki, peerSpki, tunnelIp);
    }

    private static volatile String lastWorkingCfApiIp;
    private static volatile boolean lastWorkingCfApiNeedsSplit;

    static List<String> buildCloudflareApiIpCandidates(String cachedIp, String[] resolvedIps) {
        List<String> ips = new ArrayList<>();
        if (cachedIp != null && ColgramWarp.isPlausibleCloudflareWarpIp(cachedIp)) {
            ips.add(cachedIp.trim());
        }
        if (resolvedIps != null) {
            for (String raw : resolvedIps) {
                if (raw != null && ColgramWarp.isPlausibleCloudflareWarpIp(raw)) {
                    String s = raw.trim();
                    if (!ips.contains(s)) ips.add(s);
                }
            }
        }
        for (String fallback : ColgramWarp.fallbackCloudflareApiIps()) {
            if (!ips.contains(fallback)) ips.add(fallback);
        }
        return ips;
    }

    private static String callCloudflareApi(String method, String path, String bearerToken,
                                            String jsonBody, int timeoutMs) throws IOException {
        long clamped = Math.max(1_000L, Math.min(timeoutMs, 8_000L));
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(clamped);
        return callCloudflareApi(method, path, bearerToken, jsonBody, (int) clamped, deadlineNs);
    }

    private static String callCloudflareApi(String method, String path, String bearerToken,
                                            String jsonBody, int timeoutMs, long deadlineNs) throws IOException {
        final String host = "api.cloudflareclient.com";
        List<String> resolvedList = new ArrayList<>();
        if (!ColgramNetworkPolicy.mustForbidSystemDns()) {
            try {
                for (InetAddress a : InetAddress.getAllByName(host)) {
                    if (a instanceof Inet4Address) {
                        String s = a.getHostAddress();
                        if (ColgramWarp.isPlausibleCloudflareWarpIp(s) && !resolvedList.contains(s)) {
                            resolvedList.add(s);
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (resolvedList.isEmpty() && TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime()) > 500L) {
            try {
                InetAddress[] resolved = ColgramDohResolver.resolve(host);
                if (resolved != null) {
                    for (InetAddress a : resolved) {
                        if (a instanceof Inet4Address) {
                            String s = a.getHostAddress();
                            if (ColgramWarp.isPlausibleCloudflareWarpIp(s) && !resolvedList.contains(s)) {
                                resolvedList.add(s);
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        List<String> ips = buildCloudflareApiIpCandidates(
                lastWorkingCfApiIp, resolvedList.toArray(new String[0]));
        IOException lastErr = null;
        byte[] bodyBytes = jsonBody.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < Math.min(ips.size(), 4); i++) {
            long remIpMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
            if (remIpMs <= 300L) {
                lastErr = lastErr != null ? lastErr : new IOException("Cloudflare API deadline exceeded");
                break;
            }
            String ip = ips.get(i);
            // CG40: Try plain TLS 1.3 first (live-verified 133-356ms on 8.47.69.0/8.6.112.0),
            // falling back to HelloRecordSplitSocket only if plain TLS fails after TCP connect
            // (or reuse split immediately if this exact IP needed split on the prior call).
            boolean preferSplit = lastWorkingCfApiNeedsSplit && ip.equals(lastWorkingCfApiIp);
            boolean[] modes = preferSplit ? new boolean[]{true, false} : new boolean[]{false, true};
            for (int m = 0; m < modes.length; m++) {
                long remTryMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
                if (remTryMs <= 300L) {
                    lastErr = lastErr != null ? lastErr : new IOException("Cloudflare API deadline exceeded");
                    break;
                }
                int perTry = (int) Math.max(300L, Math.min(remTryMs, Math.min(Math.max(timeoutMs, 300), 3_000)));
                boolean splitHello = modes[m];
                boolean[] tcpConnected = new boolean[]{false};
                try {
                    String resp = callCloudflareApiSingleAttempt(
                            ip, host, method, path, bearerToken, bodyBytes, perTry, splitHello, tcpConnected);
                    lastWorkingCfApiIp = ip;
                    lastWorkingCfApiNeedsSplit = splitHello;
                    return resp;
                } catch (IOException io) {
                    lastErr = io;
                    // If TCP itself never connected to this IP, skip retrying the second TLS mode on it.
                    if (!tcpConnected[0]) {
                        break;
                    }
                }
            }
        }
        throw lastErr != null ? lastErr : new IOException("Cloudflare API unreachable");
    }

    private static String callCloudflareApiSingleAttempt(String ip, String host, String method, String path,
                                                         String bearerToken, byte[] bodyBytes,
                                                         int timeoutMs, boolean splitHello,
                                                         boolean[] tcpConnectedOut) throws IOException {
        Socket raw = null;
        SSLSocket ssl = null;
        try {
            raw = new Socket(java.net.Proxy.NO_PROXY);
            raw.setTcpNoDelay(true);
            protectIfSystemDpi(raw);
            raw.connect(new InetSocketAddress(ip, 443), timeoutMs);
            if (tcpConnectedOut != null && tcpConnectedOut.length > 0) {
                tcpConnectedOut[0] = true;
            }
            raw.setSoTimeout(timeoutMs);
            Socket transport = splitHello ? new HelloRecordSplitSocket(raw, host) : raw;
            SSLSocketFactory sf = ColgramNativeDesync.createEngineSslSocketFactory();
            ssl = (SSLSocket) sf.createSocket(transport, host, 443, true);
            applySniAndAlpn(ssl, host, null);
            try {
                SSLParameters ep = ssl.getSSLParameters();
                ep.setEndpointIdentificationAlgorithm("HTTPS");
                ssl.setSSLParameters(ep);
            } catch (Throwable ignored) {}
            ssl.setSoTimeout(timeoutMs);
            ssl.startHandshake();
            verifyTlsPeerHost(host, ssl.getSession());
            StringBuilder req = new StringBuilder(256);
            req.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(host).append("\r\n");
            req.append("User-Agent: WARP for Android\r\n");
            req.append("CF-Client-Version: a-6.35-4471\r\n");
            req.append("Content-Type: application/json; charset=UTF-8\r\n");
            if (bearerToken != null && !bearerToken.isEmpty()) {
                req.append("Authorization: Bearer ").append(bearerToken).append("\r\n");
            }
            req.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
            req.append("Connection: close\r\n\r\n");
            OutputStream out = ssl.getOutputStream();
            out.write(req.toString().getBytes(StandardCharsets.US_ASCII));
            out.write(bodyBytes);
            out.flush();
            return readHttp1ResponseBody(ssl.getInputStream());
        } finally {
            if (ssl != null) try { ssl.close(); } catch (Throwable ignored) {}
            if (raw != null) try { raw.close(); } catch (Throwable ignored) {}
        }
    }

    private static void verifyTlsPeerHost(String host, javax.net.ssl.SSLSession session) throws IOException {
        try {
            java.security.cert.Certificate[] certs = session.getPeerCertificates();
            if (certs != null && certs.length > 0 && certs[0] instanceof X509Certificate) {
                X509Certificate x509 = (X509Certificate) certs[0];
                java.util.Collection<List<?>> sans = x509.getSubjectAlternativeNames();
                if (sans != null) {
                    String lowerHost = host.toLowerCase(Locale.ROOT);
                    for (List<?> entry : sans) {
                        if (entry != null && entry.size() >= 2 && Integer.valueOf(2).equals(entry.get(0))) {
                            String dns = String.valueOf(entry.get(1)).toLowerCase(Locale.ROOT);
                            if (dns.equals(lowerHost)) return;
                            if (dns.startsWith("*.") && lowerHost.endsWith(dns.substring(1))
                                    && lowerHost.indexOf('.') == lowerHost.length() - dns.length() + 1) {
                                return;
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, session)) {
            throw new IOException("TLS hostname mismatch for " + host);
        }
    }

    private static String readHttp1ResponseBody(InputStream in) throws IOException {
        BufferedInputStream bis = new BufferedInputStream(in, 4096);
        String statusLine = readAsciiLine(bis);
        if (statusLine == null) throw new EOFException("empty HTTP response");
        String[] parts = statusLine.split(" ");
        int status = parts.length >= 2 ? parseIntOr(parts[1], -1) : -1;
        boolean chunked = false;
        int contentLength = -1;
        String line;
        while ((line = readAsciiLine(bis)) != null && !line.isEmpty()) {
            int c = line.indexOf(':');
            if (c <= 0) continue;
            String k = line.substring(0, c).trim().toLowerCase(Locale.ROOT);
            String v = line.substring(c + 1).trim();
            if ("transfer-encoding".equals(k) && v.toLowerCase(Locale.ROOT).contains("chunked")) {
                chunked = true;
            } else if ("content-length".equals(k)) {
                contentLength = parseIntOr(v, -1);
            }
        }
        if (status < 200 || status >= 300) {
            throw new IOException("Cloudflare API HTTP " + status);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
        byte[] buf = new byte[4096];
        if (chunked) {
            while (true) {
                String lenLine = readAsciiLine(bis);
                if (lenLine == null) break;
                int semi = lenLine.indexOf(';');
                if (semi >= 0) lenLine = lenLine.substring(0, semi);
                String trimmed = lenLine.trim();
                if (trimmed.isEmpty()) {
                    throw new IOException("empty HTTP chunk length");
                }
                int chunkLen;
                try {
                    chunkLen = Integer.parseInt(trimmed, 16);
                } catch (NumberFormatException nfe) {
                    throw new IOException("invalid HTTP chunk length: " + trimmed, nfe);
                }
                if (chunkLen < 0 || chunkLen > 262_144) {
                    throw new IOException("invalid HTTP chunk length: " + chunkLen);
                }
                if (chunkLen == 0) break;
                int rem = chunkLen;
                while (rem > 0) {
                    int n = bis.read(buf, 0, Math.min(buf.length, rem));
                    if (n < 0) throw new EOFException("truncated chunk");
                    out.write(buf, 0, n);
                    rem -= n;
                    if (out.size() > 262_144) throw new IOException("API response too large");
                }
                readAsciiLine(bis); // trailing CRLF
            }
        } else if (contentLength >= 0) {
            int rem = Math.min(contentLength, 262_144);
            while (rem > 0) {
                int n = bis.read(buf, 0, Math.min(buf.length, rem));
                if (n < 0) break;
                out.write(buf, 0, n);
                rem -= n;
            }
        } else {
            int n;
            while ((n = bis.read(buf)) >= 0) {
                out.write(buf, 0, n);
                if (out.size() > 262_144) break;
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String readAsciiLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(64);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                byte[] arr = baos.toByteArray();
                int len = (arr.length > 0 && arr[arr.length - 1] == '\r') ? arr.length - 1 : arr.length;
                return new String(arr, 0, len, StandardCharsets.US_ASCII);
            }
            if (baos.size() < 8192) baos.write(b);
        }
        return baos.size() == 0 ? null : new String(baos.toByteArray(), StandardCharsets.US_ASCII);
    }

    private static void protectIfSystemDpi(Socket sock) {
        try {
            android.net.VpnService sysVpn = ColgramDpiBypass.activeSystemDpiVpn();
            if (sysVpn != null) sysVpn.protect(sock);
        } catch (Throwable ignored) {}
    }

    private static void applySniAndAlpn(SSLSocket ssl, String sniHost, String[] alpn) {
        try {
            SSLParameters params = ssl.getSSLParameters();
            if (sniHost != null && !sniHost.isEmpty()) {
                params.setServerNames(Collections.<SNIServerName>singletonList(new SNIHostName(sniHost)));
            }
            if (alpn != null && alpn.length > 0) {
                try {
                    SSLParameters.class.getMethod("setApplicationProtocols", String[].class)
                            .invoke(params, (Object) alpn);
                } catch (Throwable ignored) {}
            }
            ssl.setSSLParameters(params);
        } catch (Throwable ignored) {}
    }

    /**
     * Mints a minimal self-signed X.509v3 DER certificate ({@code CN=warp}, positive serial 1, no extensions)
     * accepted by both SunJCE/Conscrypt {@code CertificateFactory} and Cloudflare's MASQUE mTLS edge.
     */
    static byte[] mintBareSelfSignedCertDer(PrivateKey privKey, byte[] subjectPublicKeyInfoDer) throws Exception {
        byte[] sigAlg = new byte[]{
                0x30, 0x0a,
                0x06, 0x08, 0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x04, 0x03, 0x02
        }; // SEQUENCE { OID 1.2.840.10045.4.3.2 ecdsa-with-SHA256 }
        byte[] version = new byte[]{(byte) 0xa0, 0x03, 0x02, 0x01, 0x02}; // [0] EXPLICIT INTEGER 2 (v3)
        byte[] serial = new byte[]{0x02, 0x01, 0x01}; // INTEGER 1
        // SEQUENCE { SET { SEQUENCE { OID 2.5.4.3 (CN), UTF8String "warp" } } }
        byte[] minimalDn = new byte[]{
                0x30, 0x0f,
                0x31, 0x0d,
                0x30, 0x0b,
                0x06, 0x03, 0x55, 0x04, 0x03,
                0x0c, 0x04, 'w', 'a', 'r', 'p'
        };

        long nowMs = System.currentTimeMillis();
        SimpleDateFormat fmt = new SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        byte[] notBefore = derWrap(0x17, fmt.format(new Date(nowMs - 5L * 60_000L)).getBytes(StandardCharsets.US_ASCII));
        byte[] notAfter = derWrap(0x17, fmt.format(new Date(nowMs + 24L * 3600_000L)).getBytes(StandardCharsets.US_ASCII));
        ByteArrayOutputStream valBuf = new ByteArrayOutputStream(32);
        valBuf.write(notBefore);
        valBuf.write(notAfter);
        byte[] validity = derWrap(0x30, valBuf.toByteArray());

        ByteArrayOutputStream tbsInner = new ByteArrayOutputStream(256);
        tbsInner.write(version);
        tbsInner.write(serial);
        tbsInner.write(sigAlg);
        tbsInner.write(minimalDn); // issuer
        tbsInner.write(validity);
        tbsInner.write(minimalDn); // subject
        tbsInner.write(subjectPublicKeyInfoDer);
        byte[] tbsCert = derWrap(0x30, tbsInner.toByteArray());

        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(privKey);
        signer.update(tbsCert);
        byte[] sigBytes = signer.sign();

        byte[] bitStringPayload = new byte[1 + sigBytes.length];
        bitStringPayload[0] = 0x00;
        System.arraycopy(sigBytes, 0, bitStringPayload, 1, sigBytes.length);
        byte[] sigBitString = derWrap(0x03, bitStringPayload);

        ByteArrayOutputStream certInner = new ByteArrayOutputStream(tbsCert.length + sigAlg.length + sigBitString.length);
        certInner.write(tbsCert);
        certInner.write(sigAlg);
        certInner.write(sigBitString);
        return derWrap(0x30, certInner.toByteArray());
    }

    private static byte[] derWrap(int tag, byte[] content) {
        int len = content.length;
        ByteArrayOutputStream out = new ByteArrayOutputStream(len + 6);
        out.write(tag);
        if (len < 128) {
            out.write(len);
        } else if (len < 256) {
            out.write(0x81);
            out.write(len);
        } else if (len < 65536) {
            out.write(0x82);
            out.write((len >>> 8) & 0xff);
            out.write(len & 0xff);
        } else {
            out.write(0x83);
            out.write((len >>> 16) & 0xff);
            out.write((len >>> 8) & 0xff);
            out.write(len & 0xff);
        }
        out.write(content, 0, len);
        return out.toByteArray();
    }

    static void enableConscryptEngineSocket(SSLSocketFactory factory) {
        if (factory == null) return;
        try {
            for (Class<?> c = factory.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    java.lang.reflect.Method m = c.getDeclaredMethod("setUseEngineSocket", boolean.class);
                    m.setAccessible(true);
                    m.invoke(factory, Boolean.TRUE);
                    return;
                } catch (NoSuchMethodException ignored) {}
            }
        } catch (Throwable ignored) {}
        String[] conscryptClasses = {
                "com.android.org.conscrypt.Conscrypt",
                "org.conscrypt.Conscrypt",
                "com.google.android.gms.org.conscrypt.Conscrypt"
        };
        for (String clsName : conscryptClasses) {
            try {
                Class<?> c = Class.forName(clsName);
                java.lang.reflect.Method m = c.getMethod("setUseEngineSocket", SSLSocketFactory.class, boolean.class);
                m.invoke(null, factory, Boolean.TRUE);
                return;
            } catch (Throwable ignored) {}
        }
        try {
            for (Class<?> c = factory.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    java.lang.reflect.Field f = c.getDeclaredField("useEngineSocket");
                    if (f.getType() == boolean.class || f.getType() == Boolean.class) {
                        f.setAccessible(true);
                        f.setBoolean(factory, true);
                        return;
                    }
                } catch (NoSuchFieldException ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Splits the first TLS ClientHello record into <=128-byte TLS handshake records with an extra split
     * across the SNI midpoint (exact Java port of {@code tools/warpgo/native/record_shape.go}).
     */
    static final class HelloRecordSplitSocket extends Socket {
        private final Socket delegate;
        private final String sniHost;
        private final OutputStream splitOut;

        HelloRecordSplitSocket(Socket delegate, String sniHost) throws IOException {
            this.delegate = delegate;
            this.sniHost = sniHost;
            this.splitOut = new SplitOutputStream(delegate.getOutputStream(), sniHost);
        }

        @Override public InputStream getInputStream() throws IOException { return delegate.getInputStream(); }
        @Override public OutputStream getOutputStream() { return splitOut; }
        @Override public void connect(java.net.SocketAddress endpoint) throws IOException { delegate.connect(endpoint); }
        @Override public void connect(java.net.SocketAddress endpoint, int timeout) throws IOException { delegate.connect(endpoint, timeout); }
        @Override public void bind(java.net.SocketAddress bindpoint) throws IOException { delegate.bind(bindpoint); }
        @Override public void setSoTimeout(int timeout) throws java.net.SocketException { delegate.setSoTimeout(timeout); }
        @Override public int getSoTimeout() throws java.net.SocketException { return delegate.getSoTimeout(); }
        @Override public void setTcpNoDelay(boolean on) throws java.net.SocketException { delegate.setTcpNoDelay(on); }
        @Override public boolean getTcpNoDelay() throws java.net.SocketException { return delegate.getTcpNoDelay(); }
        @Override public void setKeepAlive(boolean on) throws java.net.SocketException { delegate.setKeepAlive(on); }
        @Override public boolean getKeepAlive() throws java.net.SocketException { return delegate.getKeepAlive(); }
        @Override public void setReceiveBufferSize(int size) throws java.net.SocketException { delegate.setReceiveBufferSize(size); }
        @Override public int getReceiveBufferSize() throws java.net.SocketException { return delegate.getReceiveBufferSize(); }
        @Override public void setSendBufferSize(int size) throws java.net.SocketException { delegate.setSendBufferSize(size); }
        @Override public int getSendBufferSize() throws java.net.SocketException { return delegate.getSendBufferSize(); }
        @Override public void setSoLinger(boolean on, int linger) throws java.net.SocketException { delegate.setSoLinger(on, linger); }
        @Override public int getSoLinger() throws java.net.SocketException { return delegate.getSoLinger(); }
        @Override public void setOOBInline(boolean on) throws java.net.SocketException { delegate.setOOBInline(on); }
        @Override public boolean getOOBInline() throws java.net.SocketException { return delegate.getOOBInline(); }
        @Override public void setTrafficClass(int tc) throws java.net.SocketException { delegate.setTrafficClass(tc); }
        @Override public int getTrafficClass() throws java.net.SocketException { return delegate.getTrafficClass(); }
        @Override public void setReuseAddress(boolean on) throws java.net.SocketException { delegate.setReuseAddress(on); }
        @Override public boolean getReuseAddress() throws java.net.SocketException { return delegate.getReuseAddress(); }
        @Override public void shutdownInput() throws IOException { delegate.shutdownInput(); }
        @Override public void shutdownOutput() throws IOException { delegate.shutdownOutput(); }
        @Override public boolean isInputShutdown() { return delegate.isInputShutdown(); }
        @Override public boolean isOutputShutdown() { return delegate.isOutputShutdown(); }
        @Override public boolean isConnected() { return delegate.isConnected(); }
        @Override public boolean isBound() { return delegate.isBound(); }
        @Override public boolean isClosed() { return delegate.isClosed(); }
        @Override public InetAddress getInetAddress() { return delegate.getInetAddress(); }
        @Override public int getPort() { return delegate.getPort(); }
        @Override public InetAddress getLocalAddress() { return delegate.getLocalAddress(); }
        @Override public int getLocalPort() { return delegate.getLocalPort(); }
        @Override public java.net.SocketAddress getRemoteSocketAddress() { return delegate.getRemoteSocketAddress(); }
        @Override public java.net.SocketAddress getLocalSocketAddress() { return delegate.getLocalSocketAddress(); }
        @Override public java.nio.channels.SocketChannel getChannel() { return delegate.getChannel(); }
        @Override public void close() throws IOException { delegate.close(); }

        private static final class SplitOutputStream extends FilterOutputStream {
            private final byte[] hostBytes;
            private boolean done = false;

            SplitOutputStream(OutputStream out, String host) {
                super(out);
                this.hostBytes = (host != null && !host.isEmpty())
                        ? host.getBytes(StandardCharsets.US_ASCII) : null;
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                if (done) {
                    out.write(b, off, len);
                    return;
                }
                done = true;
                if (len < 9 || (b[off] & 0xff) != 22 || (b[off + 1] & 0xff) != 3 || (b[off + 5] & 0xff) != 1) {
                    out.write(b, off, len);
                    return;
                }
                int recLen = ((b[off + 3] & 0xff) << 8) | (b[off + 4] & 0xff);
                int endRecord = 5 + recLen;
                if (endRecord > len || endRecord <= 9) {
                    out.write(b, off, len);
                    return;
                }
                int cut = -1;
                if (hostBytes != null) {
                    int idx = indexOfBytes(b, off + 5, off + endRecord, hostBytes);
                    if (idx >= off + 5) {
                        cut = (idx - off) + hostBytes.length / 2;
                    }
                }
                byte vMaj = b[off + 1];
                byte vMin = b[off + 2];
                for (int start = 5; start < endRecord; ) {
                    int end = Math.min(start + 128, endRecord);
                    if (start < cut && cut < end) {
                        end = cut;
                    }
                    int chunk = end - start;
                    byte[] hdr = new byte[]{22, vMaj, vMin, (byte) (chunk >>> 8), (byte) chunk};
                    out.write(hdr);
                    out.write(b, off + start, chunk);
                    out.flush();
                    start = end;
                    if (start < endRecord) {
                        try { Thread.sleep(1L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    }
                }
                if (endRecord < len) {
                    out.write(b, off + endRecord, len - endRecord);
                    out.flush();
                }
            }
        }
    }

    /**
     * Local loopback SOCKS5 server backed by a real Cloudflare WARP MASQUE HTTP/2 TCP/443 carrier
     * and minimal RFC-compliant userspace TCP-over-IPv4 engine.
     */
    static final class LocalMasqueH2Bridge {
        private static final String EDGE_SNI = "consumer-masque.cloudflareclient.com";
        static final String[] H2_EDGE_IPS = {
                "162.159.198.2", "162.159.198.1", "162.159.193.10", "162.159.197.4"
        };
        private static final byte[] H2_PREFACE =
                "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        static final int MAX_TCP_SEG_PAYLOAD = 1200;
        static final long MAX_TX_WINDOW_BYTES = 524_288L;
        static final long BULK_SMALL_CARRIER_TX_WINDOW_BYTES = 65_536L;
        static final long BULK_CARRIER_WINDOW_CAP_THRESHOLD_BYTES = 131_072L;
        static final long H2_HIGH_PRIO_WINDOW_RESERVE_BYTES = 8_192L;
        static final int H2_MAX_COALESCED_DATA_FRAME_BYTES = 16_384;
        static final int MAX_TCP_RTO_RETRIES = 8;
        static final int H2_CARRIER_TCP_USER_TIMEOUT_MS = 18_000;
        static final long H2_CARRIER_MIN_DIAL_TIMEOUT_MS = 4_000L;
        static final int H2_EDGE_CONNECT_CAP_MS = 4_000;
        static final long[] H2_EDGE_RACE_STAGGER_MS = {0L, 150L, 300L, 450L};
        static final int RX_BUF_INITIAL_CAPACITY = 65_536;
        static final int RX_BUF_CAPACITY = 524_288;
        static final int MAX_BRIDGE_WORKERS = 64;
        static final int MAX_BRIDGE_TX_WORKERS = 128;
        static final int MAX_BRIDGE_RX_WORKERS = 128;
        static final int SERVER_SOCKET_BACKLOG = 128;
        static final long H2_BG_PING_INTERVAL_MS = 55_000L;
        static final long BRIDGE_TIMER_TICK_MS = 25L;
        static final long BRIDGE_TIMER_IDLE_SWEEP_MS = 1_000L;
        static final long BRIDGE_TIMER_MAX_FLOW_DELAY_MS = 5_000L;
        static final int DELAYED_ACK_SEG_THRESHOLD = 4;
        static final long DELAYED_ACK_TIMEOUT_MS = 25L;
        static final long INITIAL_RTO_MS = 450L;
        static final long MIN_RTO_MS = 200L;
        static final long MAX_RTO_MS = 3_500L;
        static final int H2_INITIAL_WINDOW_BYTES = 4_194_304;
        static final int H2_DEFAULT_WINDOW_BYTES = 65_535;
        static final int H2_INITIAL_CONN_WINDOW_INCREMENT = H2_INITIAL_WINDOW_BYTES - H2_DEFAULT_WINDOW_BYTES;
        static final int H2_RX_WINDOW_CREDIT_BATCH = 262_144;
        static final long H2_WRITE_STALL_TIMEOUT_MS = 6_000L;
        static final long H2_SEND_WINDOW_STALL_TIMEOUT_MS = 12_000L;
        static final long H2_PING_INTERVAL_MS = 45_000L;
        static final long H2_INTERACTIVE_THROTTLED_PING_INTERVAL_MS = 45_000L;
        static final long H2_INTERACTIVE_CARRIER_MAX_PING_INTERVAL_MS = 45_000L;
        static final long H2_IDLE_PING_INTERVAL_MS = 90_000L;
        static final long H2_DEEP_DOZE_PING_INTERVAL_MS = 180_000L;
        static final long H2_PING_ACK_TIMEOUT_MS = 9_000L;
        static final long H2_WAKE_PROBE_MIN_ACK_TIMEOUT_MS = 3_000L;
        static final long H2_PING_RECENT_RX_GRACE_MS = 8_000L;
        static final int H2_PING_MISS_STREAK_LIMIT = 2;
        static final long H2_WAKE_PROBE_STALE_RX_MS = 5_000L;
        static final long H2_WAKE_PROBE_ALWAYS_FAST_MS = 2_500L;
        static final long H2_INTERACTIVE_HS_PING_DEADLINE_MS = 3_500L;
        static final long H2_INTERACTIVE_HS_RX_STALE_MS = 10_000L;
        static final long H2_DEGRADED_PING_RTT_MS = 2_500L;
        static final int H2_DEGRADED_PING_STREAK_LIMIT = 3;
        static final int H2_DNS_CACHE_MAX_ENTRIES = 256;
        static final long H2_BRIDGE_HYGIENE_INTERVAL_MS = 60_000L;
        static final long H2_ORPHAN_UNESTABLISHED_FLOW_TTL_MS = 15_000L;
        static final long H2_CARRIER_WEDGED_HEALTH_MS = 8_000L;
        static final int H2_MAX_HEALTHY_FAIL_STREAK = 4;
        static final long H2_CARRIER_STABILITY_RESET_MS = 10_000L;
        static final long H2_RECONNECT_FG_CAP_MS = 20_000L;
        static final long H2_RECONNECT_BG_CAP_MS = 60_000L;
        static final long[] H2_RECONNECT_BACKOFF_STEPS_MS = {
                1_000L, 2_000L, 5_000L, 12_000L, 20_000L, 30_000L, 45_000L, 60_000L
        };
        static final int H2_MAX_PROACTIVE_RECONNECT_ATTEMPTS = 12;
        static final int H2_TX_QUEUE_CAPACITY = 512;
        static final int H2_MAIN_DC_QUEUE_CAPACITY = 2_048;
        static final int H2_CTRL_QUEUE_CAPACITY = 4_096;
        static final int TX_PRIO_BULK = 0;
        static final int TX_PRIO_MAIN_DC = 1;
        static final int TX_PRIO_CTRL = 2;
        private static final long PROCESS_ORIGIN_MS = System.nanoTime() / 1_000_000L;

        private final Context appContext;
        private volatile MasqueIdentity identity;
        private volatile MasqueIdentity bulkIdentity;
        // CG46: Dual isolated H2 carriers — priority Main-DC/Interactive/Push traffic runs on
        // interactiveCarrier (primary identity), while Bulk/Download/Upload runs on bulkCarrier
        // with its own independent mTLS MasqueIdentity so cf-connect-ip never collides or HOL-stalls.
        // carrierLock guards ONLY fast state transitions; blocking edge dials run completely off-lock.
        private final Object carrierLock = new Object();
        private final AtomicLong carrierEpoch = new AtomicLong(0L);
        private final AtomicLong bulkCarrierEpoch = new AtomicLong(0L);
        private volatile H2Carrier interactiveCarrier;
        private volatile H2Carrier bulkCarrier;
        private DialAttempt inFlightDial;
        private DialAttempt inFlightBulkDial;
        private volatile ServerSocket server;
        private volatile int boundPort;
        private volatile boolean closed;
        private final AtomicInteger consecutiveCarrierFailStreak = new AtomicInteger(0);
        private final AtomicInteger consecutiveBulkCarrierFailStreak = new AtomicInteger(0);
        private final AtomicBoolean proactiveReconnectInFlight = new AtomicBoolean(false);
        private final AtomicBoolean proactiveBulkReconnectInFlight = new AtomicBoolean(false);
        private final AtomicBoolean bulkIdentityEnrolling = new AtomicBoolean(false);
        private final AtomicInteger bulkEnrolFailStreak = new AtomicInteger(0);
        private volatile long bulkEnrolBackoffUntilMs = 0L;
        static final long BULK_ENROL_BACKOFF_BASE_MS = 30_000L;
        static final long BULK_ENROL_BACKOFF_MAX_MS = 5L * 60_000L;
        private final AtomicInteger nextEphemeralPort =
                new AtomicInteger(49152 + (new SecureRandom().nextInt(16000)));
        private final ConcurrentHashMap<Long, MasqueTcpFlow> tcpFlows = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Integer, MasqueUdpWaiter> udpWaiters = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, CachedDnsIpv4> dnsCache = new ConcurrentHashMap<>();
        private final AtomicInteger nextIpId = new AtomicInteger(1 + (new SecureRandom().nextInt(30_000)));
        private volatile long lastBridgeHygieneAtMs = 0L;
        private final Object timerLock = new Object();
        private volatile java.util.concurrent.ScheduledFuture<?> rtoTimerTask;
        private long timerGen = 0L;
        private long runningTickGen = 0L;
        private boolean runningTickInProgress = false;
        private volatile long scheduledTimerDelayMs = 0L;
        private long scheduledTimerDeadlineMs = 0L;
        private final AtomicInteger timerTickCountForTest = new AtomicInteger(0);

        private static final class DialAttempt {
            final long epoch;
            final CountDownLatch done = new CountDownLatch(1);
            volatile H2Carrier result;
            volatile Exception error;

            DialAttempt(long epoch) {
                this.epoch = epoch;
            }

            void complete(H2Carrier c) {
                this.result = c;
                done.countDown();
            }

            void fail(Exception e) {
                this.error = e;
                done.countDown();
            }
        }

        private static final class CachedDnsIpv4 {
            final byte[] ip;
            final long expiresAtMs;

            CachedDnsIpv4(byte[] ip, long expiresAtMs) {
                this.ip = ip;
                this.expiresAtMs = expiresAtMs;
            }
        }
        // CG40: Dedicated TX and RX worker pools (128+128, core threads time out to 0 when idle)
        // permanently eliminate the 32-flow single-pool starvation deadlock!
        private final ThreadPoolExecutor txWorkers =
                createBoundedWorkers("colgram-masque-h2-sock-tx", MAX_BRIDGE_TX_WORKERS);
        private final ThreadPoolExecutor rxWorkers =
                createBoundedWorkers("colgram-masque-h2-sock-rx", MAX_BRIDGE_RX_WORKERS);
        private final ScheduledExecutorService rtoTimer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "colgram-masque-h2-rto");
            t.setDaemon(true);
            installUncaughtHandler(t);
            return t;
        });

        private static ThreadPoolExecutor createBoundedWorkers(String threadName, int maxWorkers) {
            ThreadPoolExecutor exec = new ThreadPoolExecutor(
                    maxWorkers,
                    maxWorkers,
                    30L,
                    TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(maxWorkers),
                    r -> {
                        Thread t = new Thread(r, threadName);
                        t.setDaemon(true);
                        installUncaughtHandler(t);
                        return t;
                    });
            exec.allowCoreThreadTimeOut(true);
            return exec;
        }

        LocalMasqueH2Bridge(MasqueIdentity identity) {
            this(identity, null, null);
        }

        LocalMasqueH2Bridge(MasqueIdentity identity, Context ctx) {
            this(identity, null, ctx);
        }

        LocalMasqueH2Bridge(MasqueIdentity identity, MasqueIdentity bulkIdentity, Context ctx) {
            this.identity = identity;
            this.bulkIdentity = bulkIdentity;
            this.appContext = ctx;
        }

        int localPort() { return boundPort; }

        int maxWorkerThreadsForTest() { return txWorkers.getMaximumPoolSize(); }

        int maxTxWorkerThreadsForTest() { return txWorkers.getMaximumPoolSize(); }

        int maxRxWorkerThreadsForTest() { return rxWorkers.getMaximumPoolSize(); }

        int activeTcpFlowCountForTest() { return tcpFlows.size(); }

        boolean isAlive() {
            ServerSocket ss = server;
            return !closed && ss != null && !ss.isClosed() && boundPort > 0;
        }

        boolean isHealthy() {
            return isHealthyAt(nowMs());
        }

        boolean isHealthyAt(long now) {
            if (!isAlive()) return false;
            if (consecutiveCarrierFailStreak.get() >= H2_MAX_HEALTHY_FAIL_STREAK) return false;
            H2Carrier c = interactiveCarrier;
            if (c != null && c.isWedgedAt(now)) return false;
            return true;
        }

        boolean isOpenAndUnwedged() {
            return isOpenAndUnwedgedAt(nowMs());
        }

        boolean isOpenAndUnwedgedAt(long now) {
            if (!isAlive()) return false;
            H2Carrier c = interactiveCarrier;
            return c != null && c.isOpen() && !c.isWedgedAt(now);
        }

        boolean isReconnectPaused() {
            return consecutiveCarrierFailStreak.get() >= H2_MAX_PROACTIVE_RECONNECT_ATTEMPTS;
        }

        interface EdgeOpener {
            H2Carrier open(LocalMasqueH2Bridge owner, MasqueIdentity id,
                           String edgeIp, int port, int timeoutMs) throws Exception;
        }

        private static volatile EdgeOpener edgeOpenerForTest;

        static void setEdgeOpenerForTest(EdgeOpener opener) {
            edgeOpenerForTest = opener;
        }

        void setCarrierForTest(H2Carrier c) {
            synchronized (carrierLock) {
                this.interactiveCarrier = c;
            }
            if (c != null && server != null) {
                rescheduleRtoTimer();
            }
        }

        void setBulkCarrierForTest(H2Carrier c) {
            synchronized (carrierLock) {
                this.bulkCarrier = c;
            }
            if (c != null && server != null) {
                rescheduleRtoTimer();
            }
        }

        void setBulkIdentityForTest(MasqueIdentity id) {
            this.bulkIdentity = id;
        }

        void registerTcpFlowForTest(MasqueTcpFlow flow) {
            if (flow != null) {
                tcpFlows.put(flow.key, flow);
                wakeRtoTimer();
            }
        }

        boolean isFastTimerActiveForTest() {
            java.util.concurrent.ScheduledFuture<?> task = rtoTimerTask;
            return scheduledTimerDelayMs == BRIDGE_TIMER_TICK_MS
                    && task != null && !task.isDone() && !task.isCancelled();
        }

        long scheduledTimerDelayMsForTest() {
            return scheduledTimerDelayMs;
        }

        int timerTickCountForTest() {
            return timerTickCountForTest.get();
        }

        void resetTimerTickCountForTest() {
            timerTickCountForTest.set(0);
        }

        boolean probeCarrierLiveness() {
            H2Carrier b = bulkCarrier;
            if (b != null && b.isOpen()) {
                b.enqueueLivenessPingIfIdle();
            }
            H2Carrier c = interactiveCarrier;
            return c != null && c.isOpen() && c.enqueueLivenessPingIfIdle();
        }

        boolean probeCarrierLivenessOnWake(long fastAckTimeoutMs) {
            H2Carrier b = bulkCarrier;
            if (b != null && b.isOpen()) {
                b.armWakePingDeadline(fastAckTimeoutMs, nowMs());
            }
            H2Carrier c = interactiveCarrier;
            if (c == null || !c.isOpen()) return false;
            return c.armWakePingDeadline(fastAckTimeoutMs, nowMs());
        }

        int dnsCacheSizeForTest() { return dnsCache.size(); }

        void putDnsCacheForTest(String host, byte[] ip, long expiresAtMs) {
            if (host != null && ip != null) {
                putDnsCache(host.trim().toLowerCase(Locale.ROOT), ip, expiresAtMs);
            }
        }

        int pruneBridgeHygieneAtForTest(long now) {
            return pruneBridgeHygieneAt(now);
        }

        private void putDnsCache(String key, byte[] ip, long expiresAtMs) {
            if (key == null || key.isEmpty() || ip == null) return;
            long now = nowMs();
            if (dnsCache.size() >= H2_DNS_CACHE_MAX_ENTRIES) {
                dnsCache.entrySet().removeIf(e -> e.getValue() == null || now >= e.getValue().expiresAtMs);
                if (dnsCache.size() >= H2_DNS_CACHE_MAX_ENTRIES) {
                    dnsCache.clear();
                }
            }
            dnsCache.put(key, new CachedDnsIpv4(ip, expiresAtMs));
        }

        private int pruneBridgeHygieneAt(long now) {
            int pruned = 0;
            for (Map.Entry<String, CachedDnsIpv4> e : dnsCache.entrySet()) {
                CachedDnsIpv4 val = e.getValue();
                if (val == null || now >= val.expiresAtMs) {
                    if (dnsCache.remove(e.getKey(), val)) pruned++;
                }
            }
            for (MasqueTcpFlow f : tcpFlows.values()) {
                if (f.isClosed() || (f.carrier != null && !f.carrier.isOpen()) || f.isOrphanHandshakeAt(now)) {
                    f.forceClose();
                    if (tcpFlows.remove(f.key, f)) pruned++;
                }
            }
            return pruned;
        }

        H2Carrier ensureCarrierForTest(long timeoutMs) throws Exception {
            return ensureCarrier(timeoutMs);
        }

        H2Carrier ensureBulkCarrierForTest(long timeoutMs) throws Exception {
            return ensureBulkCarrier(timeoutMs);
        }

        H2Carrier interactiveCarrierForTest() { return interactiveCarrier; }

        H2Carrier bulkCarrierForTest() { return bulkCarrier; }

        void setConsecutiveCarrierFailStreakForTest(int streak) {
            this.consecutiveCarrierFailStreak.set(Math.max(0, streak));
        }

        int consecutiveCarrierFailStreakForTest() {
            return this.consecutiveCarrierFailStreak.get();
        }

        int consecutiveBulkCarrierFailStreakForTest() {
            return this.consecutiveBulkCarrierFailStreak.get();
        }

        void onCarrierClosedForTest(H2Carrier dead) {
            onCarrierClosed(dead);
        }

        static long computeCarrierReconnectBackoffMs(int failStreak) {
            int idx = Math.max(0, Math.min(Math.max(0, failStreak - 1), H2_RECONNECT_BACKOFF_STEPS_MS.length - 1));
            return H2_RECONNECT_BACKOFF_STEPS_MS[idx];
        }

        static long computeCarrierReconnectDelayWithJitterMs(int failStreak, double unitRandom) {
            return computeCarrierReconnectDelayWithJitterMs(failStreak, unitRandom, false);
        }

        static long computeCarrierReconnectDelayWithJitterMs(int failStreak, double unitRandom, boolean screenInteractive) {
            long capMs = screenInteractive ? H2_RECONNECT_FG_CAP_MS : H2_RECONNECT_BG_CAP_MS;
            long base = Math.min(capMs, computeCarrierReconnectBackoffMs(failStreak));
            double clamped = Math.max(0.0, Math.min(1.0, unitRandom));
            long maxJitter = Math.min(15_000L, base / 4L);
            long delayed = base + Math.round(maxJitter * clamped);
            return Math.min(capMs, delayed);
        }

        void resetFailStreaksForRecovery(String reason) {
            consecutiveCarrierFailStreak.set(0);
            consecutiveBulkCarrierFailStreak.set(0);
            boolean needInteractive;
            boolean needBulk;
            synchronized (carrierLock) {
                needInteractive = !closed && identity != null
                        && (interactiveCarrier == null || !interactiveCarrier.isOpen())
                        && inFlightDial == null;
                needBulk = !closed && bulkIdentity != null
                        && (bulkCarrier == null || !bulkCarrier.isOpen())
                        && inFlightBulkDial == null;
            }
            if (needInteractive) {
                scheduleProactiveReconnect("reset:" + reason);
            }
            if (needBulk) {
                scheduleProactiveBulkReconnect("reset:" + reason);
            }
        }

        static boolean shouldPauseAutoCarrierReconnect(
                int failStreak,
                boolean networkOffline,
                boolean screenInteractive,
                boolean deviceIdle,
                boolean appInForeground,
                boolean hasActiveFlows) {
            return shouldPauseAutoCarrierReconnect(
                    failStreak, networkOffline, screenInteractive, deviceIdle,
                    appInForeground, hasActiveFlows, false);
        }

        static boolean shouldPauseAutoCarrierReconnect(
                int failStreak,
                boolean networkOffline,
                boolean screenInteractive,
                boolean deviceIdle,
                boolean appInForeground,
                boolean hasActiveFlows,
                boolean externalVpnActive) {
            if (externalVpnActive) return true;
            if (networkOffline) return true;
            if (failStreak >= H2_MAX_PROACTIVE_RECONNECT_ATTEMPTS) return true;
            if (!hasActiveFlows && (!screenInteractive || deviceIdle || !appInForeground)) return true;
            return false;
        }

        private void confirmCarrierHealth(H2Carrier carrier, boolean fromStabilityTimer) {
            if (carrier == null || !carrier.markHealthConfirmed()) return;
            synchronized (carrierLock) {
                if (carrier == interactiveCarrier) {
                    consecutiveCarrierFailStreak.set(0);
                } else if (carrier == bulkCarrier) {
                    consecutiveBulkCarrierFailStreak.set(0);
                } else if (!fromStabilityTimer) {
                    return;
                }
            }
        }

        void setBoundForTest(ServerSocket ss) {
            this.server = ss;
            this.boundPort = (ss != null && !ss.isClosed()) ? ss.getLocalPort() : 0;
        }

        void startAcceptAndTimersForTest() throws IOException {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), SERVER_SOCKET_BACKLOG);
            server = ss;
            boundPort = ss.getLocalPort();
            rescheduleRtoTimer();
            Thread acceptThread = new Thread(this::acceptLoop, "colgram-masque-h2-accept");
            acceptThread.setDaemon(true);
            installUncaughtHandler(acceptThread);
            acceptThread.start();
        }

        /**
         * CG41/CG44 Single-Identity Priority Scheduler classifier:
         * - Interactive (mainDcQueue, strictly ahead of bulk): Telegram Main-DC IPs (+1..+5:
         *   .50/.51/.53/.91/.130 etc.), ambiguous DC4 .92, verified Main WSS fallback IPv4 edges,
         *   Main WSS hosts, and DNS (port 53).
         * - Bulk (txQueue): Telegram Media-DCs (-1..-5), Telegram web frontend (.99), CDNs,
         *   and non-Main HTTP/download traffic.
         */
        static boolean isInteractiveDestination(byte[] dstIpv4, int dstPort) {
            return isInteractiveDestination(dstIpv4, dstPort, false);
        }

        static boolean isInteractiveDestination(byte[] dstIpv4, int dstPort, boolean mainDcHint) {
            if (mainDcHint || dstPort == 53) return true;
            if (dstIpv4 == null || dstIpv4.length != 4) return true;
            int a = dstIpv4[0] & 0xff;
            int b = dstIpv4[1] & 0xff;
            int c = dstIpv4[2] & 0xff;
            int d = dstIpv4[3] & 0xff;
            // Ambiguous DC4 .92 carries Main +4 control traffic as well as -4 -> Interactive priority!
            if (a == 149 && b == 154 && c == 167 && d == 92) return true;
            // Telegram web frontend .99 -> Bulk
            if (a == 149 && b == 154 && c == 167 && d == 99) return false;
            String ipStr = a + "." + b + "." + c + "." + d;
            if (ColgramTelegramWsBridge.isVerifiedMainDcWssFallbackEdgeIp(ipStr)) return true;
            if (ColgramTelegramDcAddresses.isCdnHost(ipStr)) return false;
            return ColgramTelegramDcAddresses.signedDcIdFor(ipStr) > 0;
        }

        static boolean isInteractiveHostOrDest(String reqHost, byte[] dstIpv4, int dstPort) {
            if (reqHost != null && !reqHost.isEmpty()) {
                String lower = reqHost.trim().toLowerCase(Locale.ROOT);
                if (lower.endsWith(".web.telegram.org")) {
                    return !lower.contains("-1.");
                }
            }
            return isInteractiveDestination(dstIpv4, dstPort);
        }

        static long computeH2PingIntervalMs(boolean flowsEmpty, boolean screenInteractive,
                                            boolean throttleNetwork, boolean deepScreenOffThermalOrDoze) {
            if (screenInteractive) {
                return (!ColgramUiBridge.isAppInForeground() || throttleNetwork)
                        ? H2_BG_PING_INTERVAL_MS : H2_PING_INTERVAL_MS;
            }
            if (deepScreenOffThermalOrDoze) {
                return H2_DEEP_DOZE_PING_INTERVAL_MS;
            }
            return H2_IDLE_PING_INTERVAL_MS;
        }

        static long computeH2PingIntervalMs(boolean flowsEmpty, boolean screenInteractive, boolean throttleBgWork) {
            return computeH2PingIntervalMs(flowsEmpty, screenInteractive, throttleBgWork, false);
        }

        boolean isScreenInteractiveNow() {
            Context ctx = appContext != null ? appContext : resolveAppContext(null);
            return ColgramPowerGuard.isScreenInteractive(ctx);
        }

        long effectiveH2PingIntervalMs() {
            Context ctx = appContext != null ? appContext : resolveAppContext(null);
            boolean screenInteractive = ColgramPowerGuard.isScreenInteractive(ctx);
            boolean throttleNet = ctx != null && ColgramPowerGuard.shouldThrottle(ctx);
            boolean deepDozeOrThermal = ctx != null && !screenInteractive
                    && (ColgramPowerGuard.isDeviceIdle(ctx)
                        || ColgramPowerGuard.isThermalThrottled(ctx)
                        || ColgramPowerGuard.isPowerSaveMode(ctx));
            return computeH2PingIntervalMs(
                    tcpFlows.isEmpty(),
                    screenInteractive,
                    throttleNet,
                    deepDozeOrThermal);
        }

        private static boolean carrierNeedsFastTick(H2Carrier c) {
            return c != null && c.isOpen()
                    && (c.pingSentAtMs() > 0L
                        || c.writeInFlightSinceMs() > 0L
                        || c.hasPendingTxForTimer());
        }

        private boolean needsFastTimerTickLocked() {
            if (closed) return false;
            if (!tcpFlows.isEmpty()) {
                for (MasqueTcpFlow f : tcpFlows.values()) {
                    if (f != null && !f.isClosed() && f.needsFastTimerTick()) {
                        return true;
                    }
                }
            }
            return carrierNeedsFastTick(interactiveCarrier) || carrierNeedsFastTick(bulkCarrier);
        }

        private long nextCarrierPingDelayMs(H2Carrier c, long now) {
            if (c == null || !c.isOpen()) return -1L;
            return c.nextWatchdogDelayMs(now);
        }

        private long computeNextTimerDelayMs(long now) {
            if (closed) return -1L;
            long best = Long.MAX_VALUE;
            if (!tcpFlows.isEmpty()) {
                for (MasqueTcpFlow f : tcpFlows.values()) {
                    if (f == null) continue;
                    long dl = f.nextTimerDeadlineMs(now);
                    if (dl != Long.MIN_VALUE) {
                        // CG71: unclamp idle flow timer so quiet flows sleep until their real deadline
                        long rem = Math.max(BRIDGE_TIMER_TICK_MS, dl - now);
                        if (rem < best) best = rem;
                    }
                }
            }
            long dInt = nextCarrierPingDelayMs(interactiveCarrier, now);
            if (dInt > 0L && dInt < best) best = dInt;
            long dBulk = nextCarrierPingDelayMs(bulkCarrier, now);
            if (dBulk > 0L && dBulk < best) best = dBulk;
            return best == Long.MAX_VALUE ? -1L : best;
        }

        void wakeRtoTimer() {
            if (closed || rtoTimer.isShutdown()) return;
            long now = nowMs();
            long desiredDelay = computeNextTimerDelayMs(now);
            if (desiredDelay <= 0L) return;
            long desiredDeadline = now + desiredDelay;
            synchronized (timerLock) {
                if (closed || rtoTimer.isShutdown()) return;
                boolean hasFutureTask = (!runningTickInProgress || timerGen != runningTickGen)
                        && rtoTimerTask != null && !rtoTimerTask.isDone() && !rtoTimerTask.isCancelled();
                if (hasFutureTask
                        && scheduledTimerDeadlineMs > 0L
                        && desiredDeadline >= scheduledTimerDeadlineMs - 5L) {
                    return;
                }
                if (hasFutureTask) {
                    rtoTimerTask.cancel(false);
                }
                final long nextGen = ++timerGen;
                scheduledTimerDelayMs = desiredDelay;
                scheduledTimerDeadlineMs = desiredDeadline;
                try {
                    rtoTimerTask = rtoTimer.schedule(() -> tickTimers(nextGen), desiredDelay, TimeUnit.MILLISECONDS);
                } catch (Throwable ignored) {
                    scheduledTimerDelayMs = 0L;
                    scheduledTimerDeadlineMs = 0L;
                    rtoTimerTask = null;
                }
            }
        }

        void onCarrierPeerWindowUnstalled(H2Carrier c) {
            if (closed || c == null) return;
            long now = nowMs();
            if (!tcpFlows.isEmpty()) {
                for (MasqueTcpFlow f : tcpFlows.values()) {
                    if (f != null && f.carrier == c && !f.isClosed()) {
                        f.deferRtoAfterCarrierStall(now);
                    }
                }
            }
            wakeRtoTimer();
        }

        private void rescheduleRtoTimer() {
            rescheduleRtoTimer(0L);
        }

        private void rescheduleRtoTimer(long finishedGen) {
            if (closed || rtoTimer.isShutdown()) return;
            for (int attempt = 0; attempt < 4; attempt++) {
                long genBefore;
                synchronized (timerLock) {
                    if (closed || rtoTimer.isShutdown()) {
                        if (finishedGen > 0L && runningTickGen == finishedGen) {
                            runningTickInProgress = false;
                        }
                        return;
                    }
                    if (finishedGen > 0L && finishedGen != timerGen) {
                        if (runningTickGen == finishedGen) {
                            runningTickInProgress = false;
                        }
                        return;
                    }
                    genBefore = timerGen;
                }
                long now = nowMs();
                long nextDelay = computeNextTimerDelayMs(now);
                long nextDeadline = nextDelay > 0L ? (now + nextDelay) : 0L;
                synchronized (timerLock) {
                    if (finishedGen > 0L && runningTickGen == finishedGen) {
                        runningTickInProgress = false;
                    }
                    if (closed || rtoTimer.isShutdown()) return;
                    if (finishedGen > 0L && finishedGen != timerGen) {
                        return;
                    }
                    if (timerGen != genBefore) {
                        continue;
                    }
                    boolean hasFutureTask = (!runningTickInProgress || timerGen != runningTickGen)
                            && rtoTimerTask != null && !rtoTimerTask.isDone() && !rtoTimerTask.isCancelled();
                    if (finishedGen == 0L && hasFutureTask) {
                        rtoTimerTask.cancel(false);
                    }
                    if (nextDelay <= 0L) {
                        scheduledTimerDelayMs = 0L;
                        scheduledTimerDeadlineMs = 0L;
                        rtoTimerTask = null;
                        return;
                    }
                    final long nextGen = ++timerGen;
                    scheduledTimerDelayMs = nextDelay;
                    scheduledTimerDeadlineMs = nextDeadline;
                    try {
                        rtoTimerTask = rtoTimer.schedule(() -> tickTimers(nextGen), nextDelay, TimeUnit.MILLISECONDS);
                    } catch (Throwable ignored) {
                        scheduledTimerDelayMs = 0L;
                        scheduledTimerDeadlineMs = 0L;
                        rtoTimerTask = null;
                    }
                    return;
                }
            }
            if (finishedGen == 0L) {
                wakeRtoTimer();
            }
        }

        void recycleCarrier(String reason) {
            recycleCarrier(reason, true);
        }

        void recycleCarrier(String reason, boolean includeBulk) {
            if (closed) return;
            safeLogW("LocalMasqueH2Bridge recycleCarrier reason=" + reason + " includeBulk=" + includeBulk);
            recycleInteractiveCarrier(reason);
            if (includeBulk) {
                recycleBulkCarrier(reason);
            }
        }

        void recycleInteractiveCarrier(String reason) {
            if (closed) return;
            H2Carrier dead;
            DialAttempt cancelledDial;
            synchronized (carrierLock) {
                carrierEpoch.incrementAndGet();
                dead = interactiveCarrier;
                interactiveCarrier = null;
                cancelledDial = inFlightDial;
                inFlightDial = null;
            }
            boolean hadFlows = detachRecycledCarrier(dead, cancelledDial, "recycle:" + reason);
            if (dead != null && (dead.isHealthConfirmed() || dead.hasSurvivedStabilityAt(nowMs()))) {
                consecutiveCarrierFailStreak.set(0);
            }
            scheduleProactiveReconnect("recycle:" + reason, hadFlows);
        }

        void recycleBulkCarrier(String reason) {
            if (closed) return;
            H2Carrier dead;
            DialAttempt cancelledDial;
            synchronized (carrierLock) {
                bulkCarrierEpoch.incrementAndGet();
                dead = bulkCarrier;
                bulkCarrier = null;
                cancelledDial = inFlightBulkDial;
                inFlightBulkDial = null;
            }
            boolean hadFlows = detachRecycledCarrier(dead, cancelledDial, "recycle-bulk:" + reason);
            if (dead != null && (dead.isHealthConfirmed() || dead.hasSurvivedStabilityAt(nowMs()))) {
                consecutiveBulkCarrierFailStreak.set(0);
            }
            if (bulkIdentity != null) {
                scheduleProactiveBulkReconnect("recycle-bulk:" + reason, hadFlows);
            }
        }

        private boolean detachRecycledCarrier(H2Carrier dead, DialAttempt cancelledDial, String closeTag) {
            if (cancelledDial != null) {
                cancelledDial.fail(new IOException(closeTag));
            }
            boolean hadFlows = false;
            if (dead != null) {
                for (MasqueTcpFlow flow : tcpFlows.values()) {
                    if (flow.carrier == dead) {
                        hadFlows = true;
                        break;
                    }
                }
                dead.forceCloseOnStall(closeTag);
                for (MasqueTcpFlow flow : tcpFlows.values()) {
                    if (flow.carrier == dead) {
                        hadFlows = true;
                        flow.forceClose();
                        tcpFlows.remove(flow.key, flow);
                    }
                }
            }
            return hadFlows;
        }

        void start(long timeoutMs) throws Exception {
            ensureCarrier(timeoutMs);
            // Defer bulkIdentity enrolment and bulkCarrier dial until the first active bulk flow
            // so cold start never doubles TLS handshakes or 15s H2 PING overhead.
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), SERVER_SOCKET_BACKLOG);
            server = ss;
            boundPort = ss.getLocalPort();
            rescheduleRtoTimer();
            Thread acceptThread = new Thread(this::acceptLoop, "colgram-masque-h2-accept");
            acceptThread.setDaemon(true);
            installUncaughtHandler(acceptThread);
            acceptThread.start();
        }

        void close() {
            closed = true;
            boundPort = 0;
            synchronized (timerLock) {
                scheduledTimerDelayMs = 0L;
                scheduledTimerDeadlineMs = 0L;
                runningTickInProgress = false;
                if (rtoTimerTask != null) {
                    rtoTimerTask.cancel(false);
                    rtoTimerTask = null;
                }
            }
            ServerSocket ss = server;
            server = null;
            if (ss != null) try { ss.close(); } catch (Throwable ignored) {}
            H2Carrier c0;
            H2Carrier b0;
            DialAttempt cancelledDial;
            DialAttempt cancelledBulkDial;
            synchronized (carrierLock) {
                carrierEpoch.incrementAndGet();
                bulkCarrierEpoch.incrementAndGet();
                c0 = interactiveCarrier;
                interactiveCarrier = null;
                b0 = bulkCarrier;
                bulkCarrier = null;
                cancelledDial = inFlightDial;
                inFlightDial = null;
                cancelledBulkDial = inFlightBulkDial;
                inFlightBulkDial = null;
            }
            if (cancelledDial != null) {
                cancelledDial.fail(new IOException("bridge closed"));
            }
            if (cancelledBulkDial != null) {
                cancelledBulkDial.fail(new IOException("bridge closed"));
            }
            if (c0 != null) c0.close();
            if (b0 != null) b0.close();
            for (MasqueTcpFlow flow : tcpFlows.values()) {
                flow.forceClose();
            }
            tcpFlows.clear();
            for (MasqueUdpWaiter w : udpWaiters.values()) {
                w.fail();
            }
            udpWaiters.clear();
            try { rtoTimer.shutdownNow(); } catch (Throwable ignored) {}
            try { txWorkers.shutdownNow(); } catch (Throwable ignored) {}
            try { rxWorkers.shutdownNow(); } catch (Throwable ignored) {}
        }

        private H2Carrier ensureCarrier(long timeoutMs) throws Exception {
            return ensureCarrierInternal(false, timeoutMs);
        }

        private H2Carrier ensureBulkCarrier(long timeoutMs) throws Exception {
            return ensureCarrierInternal(true, timeoutMs);
        }

        private H2Carrier ensureCarrierInternal(boolean bulk, long timeoutMs) throws Exception {
            H2Carrier cur = bulk ? bulkCarrier : interactiveCarrier;
            if (cur != null && cur.isOpen()) return cur;
            DialAttempt attempt;
            boolean leader = false;
            synchronized (carrierLock) {
                if (closed) throw new IOException("bridge closed");
                cur = bulk ? bulkCarrier : interactiveCarrier;
                if (cur != null && cur.isOpen()) return cur;
                MasqueIdentity targetId = bulk ? bulkIdentity : identity;
                if (targetId == null) {
                    throw new IOException(bulk ? "no MASQUE bulk identity" : "no MASQUE identity");
                }
                AtomicLong epochCounter = bulk ? bulkCarrierEpoch : carrierEpoch;
                long epoch = epochCounter.get();
                DialAttempt existingAttempt = bulk ? inFlightBulkDial : inFlightDial;
                if (existingAttempt != null && existingAttempt.epoch == epoch) {
                    attempt = existingAttempt;
                } else {
                    attempt = new DialAttempt(epoch);
                    if (bulk) {
                        inFlightBulkDial = attempt;
                    } else {
                        inFlightDial = attempt;
                    }
                    leader = true;
                }
            }
            long dialTimeoutMs = Math.max(H2_CARRIER_MIN_DIAL_TIMEOUT_MS, timeoutMs);
            if (!leader) {
                if (!attempt.done.await(dialTimeoutMs, TimeUnit.MILLISECONDS)) {
                    throw new IOException(bulk ? "MASQUE bulk H2 carrier dial timeout" : "MASQUE H2 carrier dial timeout");
                }
                if (attempt.result != null && attempt.result.isOpen()) {
                    return attempt.result;
                }
                if (attempt.error != null) throw attempt.error;
                throw new IOException(bulk ? "MASQUE bulk H2 carrier dial failed" : "MASQUE H2 carrier dial failed");
            }

            // Leader dials completely OFF carrierLock so close()/recycleCarrier() never block!
            // CG42: Race H2_EDGE_IPS in parallel (staggered 0/150/300/450ms) with a >= 4s carrier
            // dial floor decoupled from shorter per-IP TCP SYN timeouts.
            final AtomicLong epochCounter = bulk ? bulkCarrierEpoch : carrierEpoch;
            final AtomicInteger failStreak = bulk ? consecutiveBulkCarrierFailStreak : consecutiveCarrierFailStreak;
            H2Carrier opened = null;
            Exception lastErr = null;
            boolean reenrolled = false;
            try {
                int perEdge = (int) Math.max(H2_CARRIER_MIN_DIAL_TIMEOUT_MS,
                        Math.min(dialTimeoutMs, Math.max(H2_CARRIER_MIN_DIAL_TIMEOUT_MS, H2_EDGE_CONNECT_CAP_MS)));
                while (true) {
                    MasqueIdentity id = bulk ? bulkIdentity : identity;
                    if (id == null) {
                        throw new IOException(bulk ? "no MASQUE bulk identity" : "no MASQUE identity");
                    }
                    if (closed || epochCounter.get() != attempt.epoch) {
                        throw new IOException("bridge closed");
                    }
                    AtomicBoolean spkiMismatch = new AtomicBoolean(false);
                    java.util.concurrent.atomic.AtomicReference<Exception> raceErr =
                            new java.util.concurrent.atomic.AtomicReference<>();
                    opened = raceEdgeIpsParallel(id, epochCounter, attempt.epoch, perEdge, spkiMismatch, raceErr);
                    if (opened != null) {
                        break;
                    }
                    if (raceErr.get() != null) {
                        lastErr = raceErr.get();
                    }
                    if (spkiMismatch.get() && !reenrolled && !closed && epochCounter.get() == attempt.epoch) {
                        reenrolled = true;
                        safeLogW("MASQUE " + (bulk ? "bulk " : "")
                                + "edge SPKI pin mismatch; clearing cached identity and re-enrolling once");
                        clearCachedIdentityForRole(appContext, bulk);
                        try {
                            MasqueIdentity fresh = loadOrEnrolIdentity(appContext, Math.min(timeoutMs, 8_000L), bulk);
                            if (bulk) {
                                this.bulkIdentity = fresh;
                            } else {
                                this.identity = fresh;
                            }
                            continue;
                        } catch (Exception enrolErr) {
                            lastErr = enrolErr;
                            break;
                        }
                    }
                    break;
                }
                if (opened == null) {
                    failStreak.incrementAndGet();
                    Exception err = lastErr != null ? lastErr : new IOException("all MASQUE H2 edges failed");
                    synchronized (carrierLock) {
                        if (bulk && inFlightBulkDial == attempt) inFlightBulkDial = null;
                        if (!bulk && inFlightDial == attempt) inFlightDial = null;
                    }
                    attempt.fail(err);
                    throw err;
                }
                boolean installed = false;
                boolean probeHealthNow = false;
                synchronized (carrierLock) {
                    if (bulk && inFlightBulkDial == attempt) inFlightBulkDial = null;
                    if (!bulk && inFlightDial == attempt) inFlightDial = null;
                    if (!closed && epochCounter.get() == attempt.epoch) {
                        if (bulk) {
                            bulkCarrier = opened;
                        } else {
                            interactiveCarrier = opened;
                        }
                        // Never reset failStreak on TLS+H2 open() alone: only valid PING ACK,
                        // valid DATA frame, or >= 10s stability resets the backoff streak.
                        probeHealthNow = failStreak.get() >= H2_MAX_HEALTHY_FAIL_STREAK;
                        installed = true;
                    }
                }
                if (!installed) {
                    opened.close();
                    IOException cancelled = new IOException("bridge closed during carrier dial");
                    attempt.fail(cancelled);
                    throw cancelled;
                }
                if (probeHealthNow) {
                    // CG49: Enqueue an immediate async H2 PING when failStreak >= H2_MAX_HEALTHY_FAIL_STREAK
                    // so PING ACK confirms health in <1 RTT without blindly zeroing failStreak.
                    opened.enqueueLivenessPingIfIdle();
                }
                attempt.complete(opened);
                if (server != null) {
                    rescheduleRtoTimer();
                }
                return opened;
            } catch (Exception ex) {
                synchronized (carrierLock) {
                    if (bulk && inFlightBulkDial == attempt) inFlightBulkDial = null;
                    if (!bulk && inFlightDial == attempt) inFlightDial = null;
                }
                if (attempt.done.getCount() > 0) {
                    attempt.fail(ex);
                }
                throw ex;
            }
        }

        private H2Carrier raceEdgeIpsParallel(final MasqueIdentity id,
                                              final AtomicLong expectedEpochCounter,
                                              final long expectedEpoch,
                                              final int perEdgeTimeoutMs,
                                              final AtomicBoolean outSpkiMismatch,
                                              final java.util.concurrent.atomic.AtomicReference<Exception> outLastErr) {
            final AtomicLong epochCheck = expectedEpochCounter != null ? expectedEpochCounter : carrierEpoch;
            final EdgeOpener opener = edgeOpenerForTest != null ? edgeOpenerForTest : H2Carrier::open;
            final int count = H2_EDGE_IPS.length;
            final Object raceLock = new Object();
            final H2Carrier[] winner = new H2Carrier[1];
            final boolean[] finished = new boolean[1];
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicInteger remaining = new AtomicInteger(count);
            final Thread[] racers = new Thread[count];

            for (int i = 0; i < count; i++) {
                final String edgeIp = H2_EDGE_IPS[i];
                final long staggerMs = i < H2_EDGE_RACE_STAGGER_MS.length
                        ? H2_EDGE_RACE_STAGGER_MS[i]
                        : (i * 150L);
                Thread racer = new Thread(() -> {
                    H2Carrier candidate = null;
                    boolean claimed = false;
                    try {
                        if (staggerMs > 0L) {
                            Thread.sleep(staggerMs);
                        }
                        synchronized (raceLock) {
                            if (finished[0] || winner[0] != null) return;
                        }
                        if (closed || epochCheck.get() != expectedEpoch) return;
                        candidate = opener.open(this, id, edgeIp, 443, perEdgeTimeoutMs);
                        if (candidate != null) {
                            synchronized (raceLock) {
                                if (!finished[0] && winner[0] == null
                                        && !closed && epochCheck.get() == expectedEpoch) {
                                    winner[0] = candidate;
                                    finished[0] = true;
                                    claimed = true;
                                    latch.countDown();
                                }
                            }
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    } catch (Exception err) {
                        outLastErr.set(err);
                        if (isSpkiPinMismatch(err)) {
                            outSpkiMismatch.set(true);
                        }
                    } finally {
                        if (!claimed && candidate != null) {
                            try { candidate.close(); } catch (Throwable ignored) {}
                        }
                        if (remaining.decrementAndGet() == 0) {
                            synchronized (raceLock) {
                                finished[0] = true;
                            }
                            latch.countDown();
                        }
                    }
                }, "colgram-masque-edge-" + i);
                racer.setDaemon(true);
                installUncaughtHandler(racer);
                racers[i] = racer;
                racer.start();
            }

            long maxStagger = count > 0
                    ? H2_EDGE_RACE_STAGGER_MS[Math.min(count - 1, H2_EDGE_RACE_STAGGER_MS.length - 1)]
                    : 0L;
            long waitBudgetMs = perEdgeTimeoutMs + maxStagger + 200L;
            try {
                latch.await(waitBudgetMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            H2Carrier won;
            synchronized (raceLock) {
                finished[0] = true;
                won = winner[0];
            }
            for (Thread racer : racers) {
                if (racer != null) {
                    racer.interrupt();
                }
            }
            return won;
        }

        H2Carrier selectCarrierForDestination(boolean interactive, long timeoutMs) throws Exception {
            if (interactive) {
                return ensureCarrier(timeoutMs);
            }
            H2Carrier b = bulkCarrier;
            if (b != null && b.isOpen()) {
                return b;
            }
            if (bulkIdentity != null) {
                try {
                    return ensureBulkCarrier(timeoutMs);
                } catch (Exception bulkErr) {
                    safeLogW("MASQUE bulk carrier dial failed, falling back to interactive: " + bulkErr.getMessage());
                    return ensureCarrier(timeoutMs);
                }
            }
            if (appContext != null) {
                scheduleBulkIdentityEnrolmentAsync();
            }
            return ensureCarrier(timeoutMs);
        }

        static long computeBulkEnrolBackoffMs(int failStreak) {
            int clamped = Math.max(0, Math.min(4, failStreak - 1));
            return Math.min(BULK_ENROL_BACKOFF_MAX_MS, BULK_ENROL_BACKOFF_BASE_MS << clamped);
        }

        private static long safeMonotonicMs() {
            try {
                return android.os.SystemClock.elapsedRealtime();
            } catch (Throwable ignored) {
                return System.currentTimeMillis();
            }
        }

        boolean isBulkEnrolBackoffActiveAt(long nowMs) {
            long until = bulkEnrolBackoffUntilMs;
            return until > 0L && nowMs < until;
        }

        void recordBulkEnrolFailureAt(long nowMs) {
            int streak = bulkEnrolFailStreak.incrementAndGet();
            bulkEnrolBackoffUntilMs = nowMs + computeBulkEnrolBackoffMs(streak);
        }

        void resetBulkEnrolBackoff() {
            bulkEnrolFailStreak.set(0);
            bulkEnrolBackoffUntilMs = 0L;
        }

        private void scheduleBulkIdentityEnrolmentAsync() {
            if (closed || bulkIdentity != null || appContext == null) return;
            if (isBulkEnrolBackoffActiveAt(safeMonotonicMs())) return;
            if (!bulkIdentityEnrolling.compareAndSet(false, true)) return;
            Thread t = new Thread(() -> {
                try {
                    if (closed || bulkIdentity != null) return;
                    MasqueIdentity fresh = loadOrEnrolIdentity(appContext, 8_000L, true);
                    if (!closed && bulkIdentity == null) {
                        bulkIdentity = fresh;
                        resetBulkEnrolBackoff();
                        scheduleProactiveBulkReconnect("bulk-identity-enrolled");
                    }
                } catch (Throwable err) {
                    recordBulkEnrolFailureAt(safeMonotonicMs());
                    safeLogW("LocalMasqueH2Bridge bulk identity enrol failed: " + err.getMessage());
                } finally {
                    bulkIdentityEnrolling.set(false);
                }
            }, "colgram-masque-h2-bulk-id");
            t.setDaemon(true);
            installUncaughtHandler(t);
            t.start();
        }

        private volatile java.util.function.BiConsumer<String, Boolean> proactiveReconnectHookForTest;

        void setProactiveReconnectHookForTest(java.util.function.BiConsumer<String, Boolean> hook) {
            this.proactiveReconnectHookForTest = hook;
        }

        private void scheduleProactiveReconnect(final String reason) {
            scheduleProactiveReconnectInternal(false, reason, !tcpFlows.isEmpty());
        }

        private void scheduleProactiveReconnect(final String reason, final boolean hadDroppedFlows) {
            scheduleProactiveReconnectInternal(false, reason, hadDroppedFlows);
        }

        private void scheduleProactiveBulkReconnect(final String reason) {
            scheduleProactiveReconnectInternal(true, reason, !tcpFlows.isEmpty());
        }

        private void scheduleProactiveBulkReconnect(final String reason, final boolean hadDroppedFlows) {
            scheduleProactiveReconnectInternal(true, reason, hadDroppedFlows);
        }

        private void scheduleProactiveReconnectInternal(final boolean bulk, final String reason,
                                                        final boolean hadDroppedFlows) {
            MasqueIdentity targetId = bulk ? bulkIdentity : identity;
            if (closed || targetId == null) return;
            boolean hasFlows = hadDroppedFlows || !tcpFlows.isEmpty();
            java.util.function.BiConsumer<String, Boolean> hook = proactiveReconnectHookForTest;
            if (hook != null) {
                try { hook.accept(reason, hasFlows); } catch (Throwable ignored) {}
            }
            AtomicInteger streakCounter = bulk ? consecutiveBulkCarrierFailStreak : consecutiveCarrierFailStreak;
            int streakSnapshot = streakCounter.get();
            Context ctx = appContext != null ? appContext : resolveAppContext(null);
            boolean offline = ColgramProxyManager.isNetworkOffline();
            boolean extVpn = isExternalVpnActiveForLocalBridge(ctx);
            boolean screenOn = ctx == null || ColgramPowerGuard.isScreenInteractive(ctx);
            boolean doze = ctx != null && ColgramPowerGuard.isDeviceIdle(ctx);
            boolean fg = ColgramUiBridge.isForegroundOrLaunching();
            if (shouldPauseAutoCarrierReconnect(streakSnapshot, offline, screenOn, doze, fg, hasFlows, extVpn)) {
                safeLogI("LocalMasqueH2Bridge pausing proactive " + (bulk ? "bulk " : "")
                        + "reconnect (" + reason + ") streak=" + streakSnapshot
                        + " offline=" + offline + " extVpn=" + extVpn + " screenOn=" + screenOn
                        + " doze=" + doze + " fg=" + fg + " flows=" + hasFlows);
                return;
            }
            AtomicBoolean inFlight = bulk ? proactiveBulkReconnectInFlight : proactiveReconnectInFlight;
            if (!inFlight.compareAndSet(false, true)) return;
            Thread t = new Thread(() -> {
                boolean shouldRetry = false;
                try {
                    if (closed) return;
                    int streak = streakCounter.get();
                    long delay = computeCarrierReconnectDelayWithJitterMs(streak, Math.random(), screenOn);
                    try { Thread.sleep(delay); } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (closed) return;
                    Context curCtx = appContext != null ? appContext : resolveAppContext(null);
                    boolean curOffline = ColgramProxyManager.isNetworkOffline();
                    boolean curExtVpn = isExternalVpnActiveForLocalBridge(curCtx);
                    boolean curScreenOn = curCtx == null || ColgramPowerGuard.isScreenInteractive(curCtx);
                    boolean curDoze = curCtx != null && ColgramPowerGuard.isDeviceIdle(curCtx);
                    boolean curFg = ColgramUiBridge.isForegroundOrLaunching();
                    boolean curHasFlows = hasFlows || !tcpFlows.isEmpty();
                    if (shouldPauseAutoCarrierReconnect(
                            streakCounter.get(), curOffline, curScreenOn, curDoze, curFg, curHasFlows, curExtVpn)) {
                        return;
                    }
                    ensureCarrierInternal(bulk, 5_000L);
                    safeLogI("LocalMasqueH2Bridge " + (bulk ? "bulk " : "")
                            + "carrier reconnected proactively (" + reason + ")");
                } catch (Throwable err) {
                    safeLogW("LocalMasqueH2Bridge proactive " + (bulk ? "bulk " : "")
                            + "reconnect failed (" + reason + "): " + err.getMessage());
                    H2Carrier current = bulk ? bulkCarrier : interactiveCarrier;
                    Context retryCtx = appContext != null ? appContext : resolveAppContext(null);
                    boolean retryOffline = ColgramProxyManager.isNetworkOffline();
                    boolean retryExtVpn = isExternalVpnActiveForLocalBridge(retryCtx);
                    boolean retryScreenOn = retryCtx == null || ColgramPowerGuard.isScreenInteractive(retryCtx);
                    boolean retryDoze = retryCtx != null && ColgramPowerGuard.isDeviceIdle(retryCtx);
                    boolean retryFg = ColgramUiBridge.isForegroundOrLaunching();
                    boolean retryHasFlows = hasFlows || !tcpFlows.isEmpty();
                    shouldRetry = !closed
                            && (current == null || !current.isOpen())
                            && !shouldPauseAutoCarrierReconnect(
                                    streakCounter.get(), retryOffline, retryScreenOn, retryDoze, retryFg, retryHasFlows, retryExtVpn);
                } finally {
                    inFlight.set(false);
                    if (shouldRetry && !closed) {
                        scheduleProactiveReconnectInternal(bulk, reason + ":retry", hasFlows);
                    }
                }
            }, bulk ? "colgram-masque-h2-bulk-reconn" : "colgram-masque-h2-reconn");
            t.setDaemon(true);
            installUncaughtHandler(t);
            t.start();
        }

        private void onCarrierClosed(H2Carrier dead) {
            boolean detachedInteractive = false;
            boolean detachedBulk = false;
            synchronized (carrierLock) {
                if (interactiveCarrier == dead) {
                    interactiveCarrier = null;
                    detachedInteractive = true;
                }
                if (bulkCarrier == dead) {
                    bulkCarrier = null;
                    detachedBulk = true;
                }
            }
            long now = nowMs();
            if (dead != null) {
                boolean confirmedOrStable = dead.isHealthConfirmed() || dead.hasSurvivedStabilityAt(now);
                if (detachedInteractive) {
                    if (confirmedOrStable) {
                        consecutiveCarrierFailStreak.set(0);
                    } else {
                        consecutiveCarrierFailStreak.incrementAndGet();
                    }
                }
                if (detachedBulk) {
                    if (confirmedOrStable) {
                        consecutiveBulkCarrierFailStreak.set(0);
                    } else {
                        consecutiveBulkCarrierFailStreak.incrementAndGet();
                    }
                }
            }
            boolean hadInteractiveFlows = false;
            boolean hadBulkFlows = false;
            for (MasqueTcpFlow flow : tcpFlows.values()) {
                if (flow.carrier == dead) {
                    if (detachedInteractive) hadInteractiveFlows = true;
                    if (detachedBulk) hadBulkFlows = true;
                    flow.forceClose();
                    tcpFlows.remove(flow.key, flow);
                }
            }
            if (!closed) {
                if (detachedInteractive) {
                    scheduleProactiveReconnect("carrier-closed", hadInteractiveFlows);
                }
                if (detachedBulk) {
                    scheduleProactiveBulkReconnect("bulk-carrier-closed", hadBulkFlows);
                }
            }
        }

        private void acceptLoop() {
            while (!closed) {
                ServerSocket ss = server;
                if (ss == null || ss.isClosed()) return;
                Socket client;
                try {
                    client = ss.accept();
                } catch (Throwable t) {
                    if (!closed) safeLogW("LocalMasqueH2Bridge accept ended: " + t.getMessage());
                    return;
                }
                try {
                    txWorkers.execute(() -> handleSocksClient(client));
                } catch (Throwable rejected) {
                    try { client.close(); } catch (Throwable ignored) {}
                }
            }
        }

        private static void abortSocksClientFast(Socket client) {
            if (client == null) return;
            try {
                if (!client.isClosed()) {
                    client.setSoLinger(true, 0);
                }
            } catch (Throwable ignored) {}
            try {
                client.close();
            } catch (Throwable ignored) {}
        }

        private void handleSocksClient(Socket client) {
            MasqueTcpFlow flow = null;
            boolean clientEofReached = false;
            try {
                client.setTcpNoDelay(true);
                client.setSoTimeout(5_000);
                InputStream in = client.getInputStream();
                OutputStream out = client.getOutputStream();
                int ver = ColgramSocks5Codec.readByte(in);
                int nMethods = ColgramSocks5Codec.readByte(in);
                byte[] methods = ColgramSocks5Codec.readFully(in, nMethods);
                boolean noAuth = false;
                for (byte m : methods) {
                    if ((m & 0xff) == 0) { noAuth = true; break; }
                }
                out.write(new byte[]{5, (byte) (ver == 5 && noAuth ? 0 : 0xff)});
                out.flush();
                if (ver != 5 || !noAuth) return;

                byte[] req = ColgramSocks5Codec.readFully(in, 4);
                if ((req[0] & 0xff) != 5 || (req[1] & 0xff) != 1) {
                    out.write(new byte[]{5, 7, 0, 1, 0, 0, 0, 0, 0, 0});
                    out.flush();
                    return;
                }
                int atyp = req[3] & 0xff;
                byte[] dstIpv4 = null;
                List<byte[]> dstCandidates = null;
                String reqHost = null;
                if (atyp == 1) {
                    dstIpv4 = ColgramSocks5Codec.readFully(in, 4);
                } else if (atyp == 3) {
                    int hLen = ColgramSocks5Codec.readByte(in);
                    if (hLen <= 0) {
                        out.write(new byte[]{5, 8, 0, 1, 0, 0, 0, 0, 0, 0});
                        out.flush();
                        return;
                    }
                    reqHost = new String(ColgramSocks5Codec.readFully(in, hLen), StandardCharsets.US_ASCII);
                    dstCandidates = resolveIpv4Candidates(reqHost);
                    if (dstCandidates.isEmpty()) {
                        out.write(new byte[]{5, 4, 0, 1, 0, 0, 0, 0, 0, 0});
                        out.flush();
                        return;
                    }
                } else {
                    out.write(new byte[]{5, 8, 0, 1, 0, 0, 0, 0, 0, 0});
                    out.flush();
                    return;
                }
                byte[] portBuf = ColgramSocks5Codec.readFully(in, 2);
                int dstPort = ((portBuf[0] & 0xff) << 8) | (portBuf[1] & 0xff);
                if (dstPort <= 0) {
                    out.write(new byte[]{5, 1, 0, 1, 0, 0, 0, 0, 0, 0});
                    out.flush();
                    return;
                }

                if (dstCandidates != null) {
                    flow = openTcpFlowCandidates(reqHost, dstCandidates, dstPort);
                } else {
                    flow = openTcpFlowWithRetry(dstIpv4, dstPort, 2_200L, isInteractiveDestination(dstIpv4, dstPort));
                }
                if (flow == null) {
                    out.write(new byte[]{5, 4, 0, 1, 0, 0, 0, 0, 0, 0});
                    out.flush();
                    return;
                }
                out.write(new byte[]{5, 0, 0, 1, 0, 0, 0, 0, 0, 0});
                out.flush();
                client.setSoTimeout(0);

                final MasqueTcpFlow f = flow;
                final CountDownLatch done = new CountDownLatch(1);
                rxWorkers.execute(() -> {
                    try {
                        byte[] rxBuf = new byte[32_768];
                        while (true) {
                            int n = f.read(rxBuf, 0, rxBuf.length);
                            if (n < 0) break;
                            if (n > 0) {
                                out.write(rxBuf, 0, n);
                                out.flush();
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (f.isClosed()) {
                            // Peer RST or carrier death: reset client socket immediately (SO_LINGER=0 ->
                            // tgnet 0x68 -> 50ms retry) and wake TX thread blocked in in.read(txBuf).
                            abortSocksClientFast(client);
                        } else {
                            try { client.shutdownOutput(); } catch (Throwable ignored) {}
                        }
                        done.countDown();
                    }
                });
                byte[] txBuf = new byte[32_768];
                try {
                    while (true) {
                        int n = in.read(txBuf);
                        if (n < 0) {
                            clientEofReached = true;
                            break;
                        }
                        if (n > 0) {
                            f.write(txBuf, 0, n);
                        }
                    }
                    f.sendFin();
                } catch (Throwable ignored) {}
                done.await(3_000L, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {
            } finally {
                boolean rstClient = !clientEofReached || flow == null || flow.isClosed();
                if (flow != null) {
                    flow.close();
                    tcpFlows.remove(flow.key, flow);
                }
                if (rstClient) {
                    abortSocksClientFast(client);
                } else {
                    try { client.close(); } catch (Throwable ignored) {}
                }
            }
        }

        MasqueTcpFlow openTcpFlowWithRetry(byte[] dstIpv4, int dstPort, long timeoutMs, boolean interactive) {
            for (int attempt = 0; attempt < 2; attempt++) {
                if (closed) return null;
                MasqueTcpFlow f = null;
                boolean established = false;
                try {
                    H2Carrier c = selectCarrierForDestination(interactive, timeoutMs);
                    MasqueIdentity curId = (c == bulkCarrier && bulkIdentity != null) ? bulkIdentity : identity;
                    byte[] srcIp = (curId != null && curId.tunnelIpv4 != null)
                            ? curId.tunnelIpv4
                            : new byte[]{(byte) 172, 16, 0, 2};
                    int srcPort = allocEphemeralPort(dstIpv4, dstPort);
                    f = new MasqueTcpFlow(this, c, srcIp, dstIpv4, srcPort, dstPort, interactive);
                    tcpFlows.put(f.key, f);
                    wakeRtoTimer();
                    if (f.handshake(timeoutMs)) {
                        established = true;
                        return f;
                    }
                    if (!c.isOpen()) continue;
                    long now = nowMs();
                    long pStart = c.pingSentAtMs();
                    boolean recentRx = c.hasRecentCarrierRxAt(now);
                    boolean pingSentAndOverdue = pStart > 0L && now >= pStart
                            && (now - pStart) >= H2_INTERACTIVE_HS_PING_DEADLINE_MS
                            && !recentRx;
                    boolean pingUnackedConfirmed = pingSentAndOverdue
                            && c.consecutiveMissedPingAcksForTest() >= (H2_PING_MISS_STREAK_LIMIT - 1);
                    if (interactive) {
                        if (pingUnackedConfirmed) {
                            recycleCarrier("interactive-hs-ping-overdue", false);
                            if (attempt == 0) continue;
                        } else {
                            c.armWakePingDeadline(H2_INTERACTIVE_HS_PING_DEADLINE_MS, now);
                        }
                    } else if (c == bulkCarrier) {
                        if (pingUnackedConfirmed) {
                            recycleBulkCarrier("bulk-hs-ping-overdue");
                            if (attempt == 0) continue;
                        } else {
                            c.armWakePingDeadline(H2_INTERACTIVE_HS_PING_DEADLINE_MS, now);
                        }
                    }
                    return null;
                } catch (Throwable t) {
                    if (attempt == 1) return null;
                } finally {
                    if (!established && f != null) {
                        tcpFlows.remove(f.key, f);
                        f.forceClose();
                    }
                }
            }
            return null;
        }

        private MasqueTcpFlow openTcpFlowCandidates(String host, List<byte[]> candidates, int dstPort) {
            String key = host != null ? host.trim().toLowerCase(Locale.ROOT) : "";
            int limit = Math.min(candidates.size(), 4);
            long perIpTimeout = limit > 1 ? 1_200L : 2_200L;
            for (int i = 0; i < limit; i++) {
                byte[] ip = candidates.get(i);
                boolean interactive = isInteractiveHostOrDest(host, ip, dstPort);
                MasqueTcpFlow f = openTcpFlowWithRetry(ip, dstPort, perIpTimeout, interactive);
                if (f != null) {
                    if (!key.isEmpty()) {
                        putDnsCache(key, ip, nowMs() + 300_000L);
                    }
                    return f;
                }
            }
            return null;
        }

        private List<byte[]> resolveIpv4Candidates(String host) {
            List<byte[]> out = new ArrayList<>();
            byte[] lit = parseIpv4Bytes(host);
            if (lit != null) {
                out.add(lit);
                return out;
            }
            String key = host.trim().toLowerCase(Locale.ROOT);
            long now = nowMs();
            CachedDnsIpv4 cached = dnsCache.get(key);
            if (cached != null && now < cached.expiresAtMs) {
                addUniqueIpv4(out, cached.ip);
            }
            // Known Telegram WSS edges (e.g. kws2/kws4/zws2/zws4 -> 149.154.167.220):
            // 1.1.1.1 frequently returns 149.154.167.99 which drops SYNs from some WARP PoPs (e.g. HEL),
            // whereas the verified WSS edge 149.154.167.220 responds in ~120ms.
            appendTelegramWssEdgeCandidates(key, out);
            if (out.isEmpty()) {
                byte[] tunnelAns = resolveIpv4InTunnelDns(host, 2_200L);
                if (tunnelAns != null) {
                    putDnsCache(key, tunnelAns, now + 300_000L);
                    addUniqueIpv4(out, tunnelAns);
                }
            }
            if (out.isEmpty()) {
                try {
                    InetAddress[] doh = ColgramDohResolver.resolve(host);
                    if (doh != null) {
                        for (InetAddress a : doh) {
                            if (a instanceof Inet4Address) addUniqueIpv4(out, a.getAddress());
                        }
                    }
                } catch (Throwable ignored) {}
            }
            if (out.isEmpty() && !ColgramNetworkPolicy.mustForbidSystemDns()) {
                try {
                    for (InetAddress a : InetAddress.getAllByName(host)) {
                        if (a instanceof Inet4Address) addUniqueIpv4(out, a.getAddress());
                    }
                } catch (Throwable ignored) {}
            }
            return out;
        }

        private static void appendTelegramWssEdgeCandidates(String lowerHost, List<byte[]> out) {
            if (!lowerHost.endsWith(".web.telegram.org")) return;
            int dc = 0;
            if (lowerHost.startsWith("kws") || lowerHost.startsWith("zws")) {
                if (lowerHost.length() >= 4 && lowerHost.charAt(3) >= '1' && lowerHost.charAt(3) <= '5') {
                    dc = lowerHost.charAt(3) - '0';
                }
            } else if (lowerHost.startsWith("pluto")) dc = 1;
            else if (lowerHost.startsWith("venus")) dc = 2;
            else if (lowerHost.startsWith("aurora")) dc = 3;
            else if (lowerHost.startsWith("vesta")) dc = 4;
            else if (lowerHost.startsWith("flora")) dc = 5;
            if (dc <= 0) return;
            if (dc == 2 || dc == 4) {
                addUniqueIpv4(out, new byte[]{(byte) 149, (byte) 154, (byte) 167, (byte) 220});
            }
            try {
                String[] edges = ColgramTelegramWsBridge.getVerifiedWssEdgeIpsForDc(dc);
                if (edges != null) {
                    for (String e : edges) {
                        byte[] b = parseIpv4Bytes(e);
                        if (b != null) addUniqueIpv4(out, b);
                    }
                }
            } catch (Throwable ignored) {}
        }

        private static void addUniqueIpv4(List<byte[]> list, byte[] ip) {
            if (ip == null || ip.length != 4) return;
            for (byte[] existing : list) {
                if (Arrays.equals(existing, ip)) return;
            }
            list.add(ip);
        }

        private byte[] resolveIpv4InTunnelDns(String host, long timeoutMs) {
            H2Carrier c = interactiveCarrier;
            if (c == null || !c.isOpen()) return null;
            MasqueIdentity curId = identity;
            byte[] srcIp = (curId != null && curId.tunnelIpv4 != null)
                    ? curId.tunnelIpv4
                    : new byte[]{(byte) 172, 16, 0, 2};
            int srcPort = allocEphemeralPort(null, 53);
            int txId = (srcPort ^ (int) System.nanoTime()) & 0xffff;
            byte[] query = buildDnsAQuery(host, txId);
            byte[] pkt = buildIpv4UdpPacket(srcIp, new byte[]{1, 1, 1, 1}, srcPort, 53, query);
            MasqueUdpWaiter waiter = new MasqueUdpWaiter();
            udpWaiters.put(srcPort, waiter);
            try {
                c.sendIpPacket(pkt, TX_PRIO_CTRL);
                byte[] resp = waiter.await(timeoutMs);
                if (resp == null) return null;
                return parseFirstDnsARecord(resp, txId);
            } catch (Throwable ignored) {
                return null;
            } finally {
                udpWaiters.remove(srcPort, waiter);
            }
        }

        int allocEphemeralPort(byte[] dstIpv4, int dstPort) {
            for (int tries = 0; tries < 256; tries++) {
                int p = nextEphemeralPort.getAndIncrement();
                if (p > 64500) {
                    nextEphemeralPort.compareAndSet(p + 1, 49152);
                    p = 49152 + Math.floorMod(p, 15000);
                }
                if (dstIpv4 != null && dstIpv4.length == 4) {
                    long k = flowKey(dstIpv4, 0, dstPort, p);
                    if (!tcpFlows.containsKey(k)) return p;
                } else if (!udpWaiters.containsKey(p)) {
                    return p;
                }
            }
            int p = nextEphemeralPort.getAndIncrement();
            return 49152 + Math.floorMod(p, 15000);
        }

        private MasqueTcpFlow dispatchInboundIp(byte[] ip) {
            if (ip == null || ip.length < 20 || ((ip[0] >>> 4) & 0xf) != 4) return null;
            int ihl = (ip[0] & 0x0f) * 4;
            if (ihl < 20 || ip.length < ihl) return null;
            int proto = ip[9] & 0xff;
            if (proto == 6 && ip.length >= ihl + 20) {
                int sport = ((ip[ihl] & 0xff) << 8) | (ip[ihl + 1] & 0xff);
                int dport = ((ip[ihl + 2] & 0xff) << 8) | (ip[ihl + 3] & 0xff);
                long k = flowKey(ip, 12, sport, dport);
                MasqueTcpFlow f = tcpFlows.get(k);
                if (f != null) {
                    f.onInboundSegment(ip, ihl);
                    return f;
                }
            } else if (proto == 17 && ip.length >= ihl + 8) {
                int dport = ((ip[ihl + 2] & 0xff) << 8) | (ip[ihl + 3] & 0xff);
                MasqueUdpWaiter w = udpWaiters.get(dport);
                if (w != null) {
                    byte[] payload = Arrays.copyOfRange(ip, ihl + 8, ip.length);
                    w.complete(payload);
                }
            }
            return null;
        }

        private void tickTimers(long gen) {
            synchronized (timerLock) {
                if (closed || gen != timerGen) return;
                runningTickInProgress = true;
                runningTickGen = gen;
                scheduledTimerDeadlineMs = 0L;
            }
            timerTickCountForTest.incrementAndGet();
            try {
                long now = nowMs();
                H2Carrier c0 = interactiveCarrier;
                if (c0 != null) {
                    if (c0.isOpen() && c0.hasSurvivedStabilityAt(now)) {
                        confirmCarrierHealth(c0, true);
                    }
                    c0.checkWatchdogAt(now);
                }
                H2Carrier b0 = bulkCarrier;
                if (b0 != null && b0 != c0) {
                    if (b0.isOpen() && b0.hasSurvivedStabilityAt(now)) {
                        confirmCarrierHealth(b0, true);
                    }
                    // CG71: tear down idle bulkCarrier off-lock with zero reconnect churn (60s FG / 15s BG)
                    boolean bulkHasFlows = false;
                    if (!tcpFlows.isEmpty()) {
                        for (MasqueTcpFlow f : tcpFlows.values()) {
                            if (f != null && f.carrier == b0 && !f.isClosed()) {
                                bulkHasFlows = true;
                                break;
                            }
                        }
                    }
                    long bulkIdleLimitMs = isScreenInteractiveNow() ? 60_000L : 15_000L;
                    long bulkLastRx = b0.lastRxFrameAtMs();
                    if (!bulkHasFlows && bulkLastRx > 0L && now >= bulkLastRx && (now - bulkLastRx) >= bulkIdleLimitMs) {
                        H2Carrier idleBulk = null;
                        synchronized (carrierLock) {
                            if (bulkCarrier == b0) {
                                bulkCarrierEpoch.incrementAndGet();
                                idleBulk = bulkCarrier;
                                bulkCarrier = null;
                            }
                        }
                        if (idleBulk != null) {
                            idleBulk.forceCloseOnStall("idle-bulk-teardown");
                        }
                    } else {
                        b0.checkWatchdogAt(now);
                    }
                }
                if (!tcpFlows.isEmpty()) {
                    for (MasqueTcpFlow f : tcpFlows.values()) {
                        if (f.isClosed() || (f.carrier != null && !f.carrier.isOpen()) || f.isOrphanHandshakeAt(now)) {
                            f.forceClose();
                            tcpFlows.remove(f.key, f);
                            continue;
                        }
                        f.checkRetransmit(now);
                        if (f.isClosed()) {
                            tcpFlows.remove(f.key, f);
                        }
                    }
                }
                long lastHygiene = lastBridgeHygieneAtMs;
                if (lastHygiene == 0L || now < lastHygiene || (now - lastHygiene) >= H2_BRIDGE_HYGIENE_INTERVAL_MS) {
                    lastBridgeHygieneAtMs = now;
                    pruneBridgeHygieneAt(now);
                }
            } finally {
                rescheduleRtoTimer(gen);
            }
        }

        private static long flowKey(byte[] ip, int ipOff, int remotePort, int localPort) {
            long ipBits = ((long) (ip[ipOff] & 0xff) << 24)
                    | ((long) (ip[ipOff + 1] & 0xff) << 16)
                    | ((long) (ip[ipOff + 2] & 0xff) << 8)
                    | ((long) (ip[ipOff + 3] & 0xff));
            return (ipBits << 32) | ((long) (remotePort & 0xffff) << 16) | (localPort & 0xffffL);
        }

        private static final class MasqueUdpWaiter {
            private final CountDownLatch latch = new CountDownLatch(1);
            private volatile byte[] reply;

            void complete(byte[] data) {
                reply = data;
                latch.countDown();
            }

            void fail() {
                latch.countDown();
            }

            byte[] await(long timeoutMs) throws InterruptedException {
                latch.await(timeoutMs, TimeUnit.MILLISECONDS);
                return reply;
            }
        }

        static byte[] buildClientPrefaceAndInitialFrames() {
            ByteArrayOutputStream settings = new ByteArrayOutputStream(30);
            putH2Setting(settings, 0x2, 0);                        // ENABLE_PUSH=0
            putH2Setting(settings, 0x4, H2_INITIAL_WINDOW_BYTES);  // INITIAL_WINDOW_SIZE=4MB
            putH2Setting(settings, 0x5, 16_384);                   // MAX_FRAME_SIZE=16KB
            putH2Setting(settings, 0x6, 10_485_760);               // MAX_HEADER_LIST_SIZE
            putH2Setting(settings, 0x8, 1);                        // ENABLE_CONNECT_PROTOCOL=1
            ByteArrayOutputStream out = new ByteArrayOutputStream(96);
            try {
                out.write(H2_PREFACE);
                writeH2FrameTo(out, 0x4, 0, 0, settings.toByteArray());
                // RFC 7540 §6.9.2: SETTINGS_INITIAL_WINDOW_SIZE only updates stream windows;
                // send connection-level WINDOW_UPDATE(stream=0) so Cloudflare gets a full 4MB tunnel window!
                byte[] connInc = encodeWindowIncrement(H2_INITIAL_CONN_WINDOW_INCREMENT);
                writeH2FrameTo(out, 0x8, 0, 0, connInc);
            } catch (IOException ignored) {}
            return out.toByteArray();
        }

        private static byte[] encodeWindowIncrement(int delta) {
            int clamped = delta & 0x7fffffff;
            return new byte[]{
                    (byte) (clamped >>> 24), (byte) (clamped >>> 16), (byte) (clamped >>> 8), (byte) clamped
            };
        }

        private static final class SpkiPinMismatchException extends CertificateException {
            SpkiPinMismatchException(String msg) {
                super(msg);
            }
        }

        static boolean isSpkiPinMismatch(Throwable t) {
            for (Throwable cur = t; cur != null; cur = cur.getCause()) {
                if (cur instanceof SpkiPinMismatchException) return true;
                String msg = cur.getMessage();
                if (msg != null && msg.contains("SPKI pin mismatch")) return true;
            }
            return false;
        }

        static final class H2Carrier {
            private static final byte[] PING_PAYLOAD = "cgmping!".getBytes(StandardCharsets.US_ASCII);

            private static final class TxItem {
                final byte[] wireOrCapsule;
                final int dataPayloadLen;
                final int priority;
                final boolean dataCapsule;

                TxItem(byte[] wireOrCapsule, int dataPayloadLen, int priority, boolean dataCapsule) {
                    this.wireOrCapsule = wireOrCapsule;
                    this.dataPayloadLen = dataPayloadLen;
                    this.priority = priority;
                    this.dataCapsule = dataCapsule;
                }
            }

            private final LocalMasqueH2Bridge owner;
            private final Socket rawSock;
            private final SSLSocket sslSock;
            private final DataInputStream in;
            private final OutputStream out;
            private final ArrayBlockingQueue<TxItem> txQueue = new ArrayBlockingQueue<>(H2_TX_QUEUE_CAPACITY);
            // CG41: Strict 3-tier TX priority on single carrier:
            //   1. h2CtrlQueue (H2 PING/SETTINGS/WINDOW_UPDATE, 0 window cost)
            //   2. ctrlQueue (TCP SYN/ACK/FIN/RST & DNS :53) -> mainDcQueue (Telegram Main-DC interactive data)
            //   3. txQueue (Bulk Media-DC / CDN downloads)
            private final ConcurrentLinkedQueue<TxItem> h2CtrlQueue = new ConcurrentLinkedQueue<>();
            private final AtomicInteger h2CtrlQueueSize = new AtomicInteger(0);
            private final ConcurrentLinkedQueue<TxItem> ctrlQueue = new ConcurrentLinkedQueue<>();
            private final AtomicInteger ctrlQueueSize = new AtomicInteger(0);
            private final ConcurrentLinkedQueue<TxItem> mainDcQueue = new ConcurrentLinkedQueue<>();
            private final AtomicInteger mainDcQueueSize = new AtomicInteger(0);
            private final Object txWakeLock = new Object();
            private volatile boolean open = true;
            private volatile boolean asyncTxActive = false;
            private volatile long openedAtMs;
            private final AtomicBoolean healthConfirmed = new AtomicBoolean(false);
            private volatile long writeInFlightSinceMs = 0L;
            private volatile long peerWindowStalledSinceMs = 0L;
            private volatile long lastRxFrameAtMs;
            private volatile long pingSentAtMs = 0L;
            private volatile long pingAckTimeoutOverrideMs = 0L;
            private volatile long lastPingRttMs = -1L;
            private volatile int appliedTcpKeepIdleSec = -1;
            private final AtomicInteger consecutiveSlowPings = new AtomicInteger(0);
            private final AtomicInteger consecutiveMissedPingAcks = new AtomicInteger(0);
            private volatile long peerInitialStreamWindow = H2_DEFAULT_WINDOW_BYTES;
            private volatile long peerConnSendWindow = H2_DEFAULT_WINDOW_BYTES;
            private volatile long peerStreamSendWindow = H2_DEFAULT_WINDOW_BYTES;
            private volatile int peerMaxFrameSize = 16_384;
            private int pendingRxWindowCredit = 0;
            private boolean seenFramedCapsule = false;
            // CG40: Zero-copy cursor ring for capsule parsing (eliminates O(N^2) Arrays.copyOfRange per capsule)
            private byte[] capsuleBuf = new byte[32_768];
            private int capsuleReadOff = 0;
            private int capsuleWriteOff = 0;
            private int capsuleCompactions = 0;
            private final List<MasqueTcpFlow> batchTouchedFlows = new ArrayList<>(4);
            private final byte[] readFrameHdr = new byte[9];
            private final byte[] txFrameHdr = new byte[9];
            private Thread txThread;
            private java.util.function.Consumer<byte[]> testPacketSink;

            private static final class ReusableByteArrayOutputStream extends ByteArrayOutputStream {
                ReusableByteArrayOutputStream(int size) {
                    super(size);
                }

                byte[] rawBuf() {
                    return buf;
                }

                int rawSize() {
                    return count;
                }
            }

            private static void writeH2FrameHeader(byte[] hdr, int len, int type, int flags, int sid) {
                hdr[0] = (byte) ((len >>> 16) & 0xff);
                hdr[1] = (byte) ((len >>> 8) & 0xff);
                hdr[2] = (byte) (len & 0xff);
                hdr[3] = (byte) (type & 0xff);
                hdr[4] = (byte) (flags & 0xff);
                hdr[5] = (byte) ((sid >>> 24) & 0x7f);
                hdr[6] = (byte) ((sid >>> 16) & 0xff);
                hdr[7] = (byte) ((sid >>> 8) & 0xff);
                hdr[8] = (byte) (sid & 0xff);
            }

            private H2Carrier(LocalMasqueH2Bridge owner, Socket rawSock, SSLSocket sslSock,
                              DataInputStream in, OutputStream out) {
                this.owner = owner;
                this.rawSock = rawSock;
                this.sslSock = sslSock;
                this.in = in;
                this.out = out;
                long now = nowMs();
                this.openedAtMs = now;
                this.lastRxFrameAtMs = now;
            }

            boolean isHealthConfirmed() { return healthConfirmed.get(); }

            boolean markHealthConfirmed() { return healthConfirmed.compareAndSet(false, true); }

            boolean hasSurvivedStabilityAt(long now) {
                return openedAtMs > 0L && now >= openedAtMs && (now - openedAtMs) >= H2_CARRIER_STABILITY_RESET_MS;
            }

            void setOpenedAtMsForTest(long ts) { this.openedAtMs = ts; }

            static H2Carrier createForTest(LocalMasqueH2Bridge owner, Socket rawSock,
                                           InputStream in, OutputStream out,
                                           java.util.function.Consumer<byte[]> packetSink,
                                           boolean startIoThreads) {
                DataInputStream dis = new DataInputStream(in);
                H2Carrier c = new H2Carrier(owner, rawSock, null, dis, out);
                c.testPacketSink = packetSink;
                if (startIoThreads) {
                    c.startAsyncIoThreads();
                } else {
                    c.asyncTxActive = true;
                }
                return c;
            }

            boolean isOpen() {
                if (!open) return false;
                if (sslSock != null && sslSock.isClosed()) return false;
                if (rawSock != null && rawSock.isClosed()) return false;
                return true;
            }

            long writeInFlightSinceMs() { return writeInFlightSinceMs; }

            long peerWindowStalledSinceMs() { return peerWindowStalledSinceMs; }

            long pingSentAtMs() { return pingSentAtMs; }

            long lastRxFrameAtMs() { return lastRxFrameAtMs; }

            void setLastRxFrameAtMsForTest(long ts) { this.lastRxFrameAtMs = ts; }

            long pingAckTimeoutOverrideMsForTest() { return pingAckTimeoutOverrideMs; }

            long lastPingRttMsForTest() { return lastPingRttMs; }

            int consecutiveSlowPingsForTest() { return consecutiveSlowPings.get(); }

            int consecutiveMissedPingAcksForTest() { return consecutiveMissedPingAcks.get(); }

            boolean hasRecentCarrierRxAt(long now) {
                long lastRx = lastRxFrameAtMs;
                return lastRx > 0L && now >= lastRx && (now - lastRx) < H2_PING_RECENT_RX_GRACE_MS;
            }

            boolean armWakePingDeadlineForTest(long fastAckTimeoutMs, long now) {
                return armWakePingDeadline(fastAckTimeoutMs, now);
            }

            boolean handleInboundPingAckAtForTest(long now) {
                return handleInboundPingAckAt(now);
            }

            long peerConnSendWindow() { return peerConnSendWindow; }

            long peerStreamSendWindow() { return peerStreamSendWindow; }

            int peerMaxFrameSize() { return peerMaxFrameSize; }

            int pendingRxWindowCredit() { return pendingRxWindowCredit; }

            int queuedTxCount() { return h2CtrlQueue.size() + ctrlQueueSize.get() + mainDcQueueSize.get() + txQueue.size(); }

            int ctrlQueueSizeForTest() { return ctrlQueueSize.get(); }

            int mainDcQueueSizeForTest() { return mainDcQueueSize.get(); }

            int txQueueSizeForTest() { return txQueue.size(); }

            int capsuleCompactionsForTest() { return capsuleCompactions; }

            int capsuleReadOffForTest() { return capsuleReadOff; }

            int capsuleWriteOffForTest() { return capsuleWriteOff; }

            void setPeerSendWindowsForTest(long connWindow, long streamWindow) {
                synchronized (txWakeLock) {
                    this.peerConnSendWindow = connWindow;
                    this.peerStreamSendWindow = streamWindow;
                }
            }

            byte[] pollNextWritableFrameForTest() {
                TxItem item = pollNextWritableItemLocked();
                if (item == null) return null;
                return item.dataCapsule
                        ? encodeSingleH2Frame(0x0, 0x0, 1, item.wireOrCapsule)
                        : item.wireOrCapsule;
            }

            byte[] pollNextCoalescedWireFrameForTest() {
                TxItem h2Ctrl = pollH2CtrlItem();
                if (h2Ctrl != null) return h2Ctrl.wireOrCapsule;
                ReusableByteArrayOutputStream payload = new ReusableByteArrayOutputStream(H2_MAX_COALESCED_DATA_FRAME_BYTES);
                ReusableByteArrayOutputStream frame = new ReusableByteArrayOutputStream(9 + H2_MAX_COALESCED_DATA_FRAME_BYTES);
                if (!pollNextCoalescedDataFrameInto(payload, frame, txFrameHdr)) return null;
                return frame.toByteArray();
            }

            boolean enqueueLivenessPingIfIdle() {
                if (!open) return false;
                if (pingSentAtMs == 0L) {
                    pingSentAtMs = nowMs();
                    enqueueControlFrame(0x6, 0x0, 0, PING_PAYLOAD);
                }
                return true;
            }

            boolean armWakePingDeadline(long fastAckTimeoutMs, long now) {
                if (!open) return false;
                long clamped = Math.max(H2_WAKE_PROBE_MIN_ACK_TIMEOUT_MS,
                        Math.min(H2_PING_ACK_TIMEOUT_MS, fastAckTimeoutMs));
                long pStart = pingSentAtMs;
                if (pStart > 0L) {
                    if (hasRecentCarrierRxAt(now)) {
                        if (now >= pStart && (now - pStart) <= clamped) {
                            long prev = pingAckTimeoutOverrideMs;
                            pingAckTimeoutOverrideMs = prev > 0L ? Math.min(prev, clamped) : clamped;
                        }
                        return true;
                    }
                    long prev = pingAckTimeoutOverrideMs;
                    long tightened = prev > 0L ? Math.min(prev, clamped) : clamped;
                    pingAckTimeoutOverrideMs = tightened;
                    if (now >= pStart && (now - pStart) > tightened) {
                        if (consecutiveMissedPingAcks.incrementAndGet() < H2_PING_MISS_STREAK_LIMIT) {
                            pingAckTimeoutOverrideMs = 0L;
                            pingSentAtMs = now;
                            enqueueControlFrame(0x6, 0x0, 0, PING_PAYLOAD);
                            return true;
                        }
                        consecutiveMissedPingAcks.set(0);
                        forceCloseOnStall("h2-wake-ping-overdue-" + (now - pStart) + "ms");
                    }
                    return true;
                }
                long lastRx = lastRxFrameAtMs;
                boolean rxStale = lastRx <= 0L || (now >= lastRx && (now - lastRx) >= H2_WAKE_PROBE_STALE_RX_MS);
                if (!rxStale && clamped > H2_WAKE_PROBE_ALWAYS_FAST_MS) {
                    return false;
                }
                pingAckTimeoutOverrideMs = clamped;
                pingSentAtMs = now;
                enqueueControlFrame(0x6, 0x0, 0, PING_PAYLOAD);
                return true;
            }

            private boolean handleInboundPingAckAt(long now) {
                long sentAt = pingSentAtMs;
                pingSentAtMs = 0L;
                pingAckTimeoutOverrideMs = 0L;
                consecutiveMissedPingAcks.set(0);
                lastRxFrameAtMs = now;
                if (owner != null) {
                    owner.confirmCarrierHealth(this, false);
                }
                if (sentAt > 0L && now >= sentAt) {
                    long rtt = now - sentAt;
                    lastPingRttMs = rtt;
                    if (rtt >= H2_DEGRADED_PING_RTT_MS) {
                        if (consecutiveSlowPings.incrementAndGet() >= H2_DEGRADED_PING_STREAK_LIMIT) {
                            consecutiveSlowPings.set(0);
                            forceCloseOnStall("h2-sustained-high-rtt-" + rtt + "ms");
                            return true;
                        }
                    } else {
                        consecutiveSlowPings.set(0);
                    }
                }
                return false;
            }

            private long effectivePingAckTimeoutMs() {
                long ov = pingAckTimeoutOverrideMs;
                return ov > 0L ? Math.min(H2_PING_ACK_TIMEOUT_MS, ov) : H2_PING_ACK_TIMEOUT_MS;
            }

            boolean isWedgedAt(long now) {
                if (!open) return true;
                long wStart = writeInFlightSinceMs;
                if (wStart > 0L && now >= wStart && (now - wStart) > H2_CARRIER_WEDGED_HEALTH_MS) {
                    return true;
                }
                long sStart = peerWindowStalledSinceMs;
                if (sStart > 0L && now >= sStart && (now - sStart) >= H2_SEND_WINDOW_STALL_TIMEOUT_MS) {
                    return true;
                }
                long pStart = pingSentAtMs;
                if (pStart > 0L && now >= pStart && (now - pStart) > effectivePingAckTimeoutMs()) {
                    if (consecutiveMissedPingAcks.get() >= (H2_PING_MISS_STREAK_LIMIT - 1)) {
                        return true;
                    }
                }
                return false;
            }

            void startAsyncIoThreads() {
                asyncTxActive = true;
                Thread writer = new Thread(this::txLoop, "colgram-masque-h2-tx");
                writer.setDaemon(true);
                installUncaughtHandler(writer);
                txThread = writer;
                writer.start();
                Thread reader = new Thread(this::readLoop, "colgram-masque-h2-rx");
                reader.setDaemon(true);
                installUncaughtHandler(reader);
                reader.start();
            }

            static H2Carrier open(LocalMasqueH2Bridge owner, MasqueIdentity id,
                                  String edgeIp, int port, int timeoutMs) throws Exception {
                final X509Certificate clientCert = id.ensureCert();
                final PrivateKey privKey = id.privateKey;
                final byte[] expectedPeerSpki = id.peerSpki;

                SSLContext sslCtx = SSLContext.getInstance("TLS");
                KeyManager km = new X509ExtendedKeyManager() {
                    @Override public String[] getClientAliases(String keyType, Principal[] issuers) { return new String[]{"masque"}; }
                    @Override public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) { return "masque"; }
                    @Override public String chooseEngineClientAlias(String[] keyType, Principal[] issuers, SSLEngine engine) { return "masque"; }
                    @Override public String[] getServerAliases(String keyType, Principal[] issuers) { return null; }
                    @Override public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) { return null; }
                    @Override public X509Certificate[] getCertificateChain(String alias) { return new X509Certificate[]{clientCert}; }
                    @Override public PrivateKey getPrivateKey(String alias) { return privKey; }
                };
                TrustManager tm = new X509TrustManager() {
                    @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
                    @Override public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                        if (chain == null || chain.length == 0 || chain[0] == null) {
                            throw new CertificateException("empty MASQUE server certificate chain");
                        }
                        byte[] got = chain[0].getPublicKey().getEncoded();
                        if (!MessageDigest.isEqual(got, expectedPeerSpki)) {
                            throw new SpkiPinMismatchException("MASQUE edge SPKI pin mismatch");
                        }
                    }
                    @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                };
                sslCtx.init(new KeyManager[]{km}, new TrustManager[]{tm}, new SecureRandom());

                Socket raw = new Socket(java.net.Proxy.NO_PROXY);
                SSLSocket ssl = null;
                boolean ok = false;
                try {
                    raw.setTcpNoDelay(true);
                    raw.setKeepAlive(true);
                    try {
                        raw.setReceiveBufferSize(262_144);
                        raw.setSendBufferSize(262_144);
                    } catch (Throwable ignored) {}
                    protectIfSystemDpi(raw);
                    ColgramDpiBypass.setThreadTrafficTagSafe(0x4347_0100);
                    raw.connect(new InetSocketAddress(edgeIp, port), timeoutMs);
                    ColgramDpiBypass.tagSocketSafe(raw, 0x4347_0100);
                    // CG64 [TOP-1]: Align kernel TCP keepalive with adaptive H2 PING tier
                    // (invariant: tcpIdleSec >= h2PingSec + 15, >= 45s) instead of hardcoded 15/5/3.
                    long initPingMs = owner != null ? owner.effectiveH2PingIntervalMs() : H2_PING_INTERVAL_MS;
                    int initIdleSec = computeAdaptiveTcpKeepIdleSec(initPingMs);
                    int initIntvlSec = initIdleSec >= 100 ? 20 : (initIdleSec >= 70 ? 15 : 10);
                    int initUserTimeoutMs = initIdleSec >= 70 ? 20_000 : H2_CARRIER_TCP_USER_TIMEOUT_MS;
                    try {
                        ColgramNativeDesync.applySocketKeepalive(raw, initIdleSec, initIntvlSec, 3, initUserTimeoutMs);
                    } catch (Throwable ignored) {}
                    raw.setSoTimeout(timeoutMs);
                    Socket split = new HelloRecordSplitSocket(raw, EDGE_SNI);
                    SSLSocketFactory sf = sslCtx.getSocketFactory();
                    enableConscryptEngineSocket(sf);
                    ssl = (SSLSocket) sf.createSocket(split, EDGE_SNI, port, true);
                    applySniAndAlpn(ssl, EDGE_SNI, new String[]{"h2"});
                    ssl.setTcpNoDelay(true);
                    ssl.setSoTimeout(timeoutMs);
                    ssl.startHandshake();

                    DataInputStream dis = new DataInputStream(new BufferedInputStream(ssl.getInputStream(), 65_536));
                    OutputStream os = ssl.getOutputStream();

                    // Send HTTP/2 preface + client SETTINGS + initial 4MB connection WINDOW_UPDATE(stream=0)
                    os.write(buildClientPrefaceAndInitialFrames());
                    os.flush();

                    H2Carrier carrier = new H2Carrier(owner, raw, ssl, dis, os);
                    carrier.appliedTcpKeepIdleSec = initIdleSec;
                    carrier.awaitSettingsAndConnect(timeoutMs);
                    // CG39 RC2: Clean blocking reads (setSoTimeout(0)) avoid mid-frame SocketTimeoutException
                    // desync; liveness is enforced by the 15s H2 PING / 6s ACK + 6s TX-write stall watchdog.
                    ssl.setSoTimeout(0);
                    try { raw.setSoTimeout(0); } catch (Throwable ignored) {}
                    carrier.startAsyncIoThreads();
                    ok = true;
                    return carrier;
                } finally {
                    if (!ok) {
                        if (ssl != null) try { ssl.close(); } catch (Throwable ignored) {}
                        try { raw.close(); } catch (Throwable ignored) {}
                    }
                }
            }

            void awaitSettingsAndConnectForTest(int timeoutMs) throws IOException {
                awaitSettingsAndConnect(timeoutMs);
            }

            private void awaitSettingsAndConnect(int timeoutMs) throws IOException {
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
                boolean gotSettings = false;
                while (!gotSettings) {
                    if (System.nanoTime() > deadline) throw new IOException("H2 SETTINGS timeout");
                    H2Frame f = readFrame();
                    if (f.type == 0x4) { // SETTINGS
                        if ((f.flags & 0x1) == 0) {
                            applyPeerSettings(f.payload);
                            writeFrameSync(0x4, 0x1, 0, new byte[0]);
                            gotSettings = true;
                        }
                    } else if (f.type == 0x8) {
                        handleInboundWindowUpdate(f);
                    } else if (f.type == 0x7) {
                        throw new IOException("H2 GOAWAY before SETTINGS");
                    } else if (f.type == 0x6 && (f.flags & 0x1) == 0) {
                        writeFrameSync(0x6, 0x1, 0, f.payload);
                    }
                }
                // Send extended CONNECT on stream 1 (END_HEADERS=0x4, NO END_STREAM)
                ByteArrayOutputStream hdrs = new ByteArrayOutputStream(160);
                writeHpackLiteral(hdrs, ":authority", "cloudflareaccess.com:443");
                writeHpackLiteral(hdrs, ":method", "CONNECT");
                writeHpackLiteral(hdrs, "cf-connect-proto", "cf-connect-ip");
                writeHpackLiteral(hdrs, "pq-enabled", "false");
                writeHpackLiteral(hdrs, "accept-encoding", "gzip");
                writeFrameSync(0x1, 0x4, 1, hdrs.toByteArray());

                while (true) {
                    if (System.nanoTime() > deadline) throw new IOException("H2 CONNECT response timeout");
                    H2Frame f = readFrame();
                    if (f.type == 0x1 && f.streamId == 1) {
                        int status = parseHpackStatusCode(f.payload);
                        if (status != 200) {
                            throw new IOException("MASQUE H2 CONNECT status=" + status);
                        }
                        lastRxFrameAtMs = nowMs();
                        return;
                    } else if (f.type == 0x3 && f.streamId == 1) {
                        throw new IOException("MASQUE H2 RST_STREAM on CONNECT");
                    } else if (f.type == 0x7) {
                        throw new IOException("MASQUE H2 GOAWAY on CONNECT");
                    } else if (f.type == 0x4 && (f.flags & 0x1) == 0) {
                        applyPeerSettings(f.payload);
                        writeFrameSync(0x4, 0x1, 0, new byte[0]);
                    } else if (f.type == 0x8) {
                        handleInboundWindowUpdate(f);
                    } else if (f.type == 0x6 && (f.flags & 0x1) == 0) {
                        writeFrameSync(0x6, 0x1, 0, f.payload);
                    }
                }
            }

            private boolean clearPeerWindowStallLocked() {
                if (peerWindowStalledSinceMs > 0L) {
                    peerWindowStalledSinceMs = 0L;
                    return true;
                }
                peerWindowStalledSinceMs = 0L;
                return false;
            }

            void applyPeerSettings(byte[] payload) {
                if (payload == null || payload.length < 6) return;
                boolean clearedStall = false;
                synchronized (txWakeLock) {
                    for (int i = 0; i + 6 <= payload.length; i += 6) {
                        int id = ((payload[i] & 0xff) << 8) | (payload[i + 1] & 0xff);
                        long val = ((long) (payload[i + 2] & 0xff) << 24)
                                | ((long) (payload[i + 3] & 0xff) << 16)
                                | ((long) (payload[i + 4] & 0xff) << 8)
                                | (payload[i + 5] & 0xffL);
                        if (id == 0x4) { // SETTINGS_INITIAL_WINDOW_SIZE
                            if (val <= 0x7fffffffL) {
                                long delta = val - peerInitialStreamWindow;
                                peerInitialStreamWindow = val;
                                peerStreamSendWindow = Math.min(0x7fffffffL, peerStreamSendWindow + delta);
                                if (hasWritableDataLocked()) {
                                    if (clearPeerWindowStallLocked()) {
                                        clearedStall = true;
                                    }
                                }
                                txWakeLock.notifyAll();
                            }
                        } else if (id == 0x5) { // SETTINGS_MAX_FRAME_SIZE
                            if (val >= 16_384L && val <= 16_777_215L) {
                                peerMaxFrameSize = (int) val;
                            }
                        }
                    }
                }
                if (clearedStall && owner != null) {
                    owner.onCarrierPeerWindowUnstalled(this);
                }
            }

            void applyPeerWindowUpdate(int streamId, int inc) {
                if (inc <= 0) return;
                boolean clearedStall = false;
                synchronized (txWakeLock) {
                    if (streamId == 0) {
                        peerConnSendWindow = Math.min(0x7fffffffL, peerConnSendWindow + inc);
                    } else if (streamId == 1) {
                        peerStreamSendWindow = Math.min(0x7fffffffL, peerStreamSendWindow + inc);
                    }
                    if (hasWritableDataLocked()) {
                        clearedStall = clearPeerWindowStallLocked();
                    }
                    txWakeLock.notifyAll();
                }
                if (clearedStall && owner != null) {
                    owner.onCarrierPeerWindowUnstalled(this);
                }
            }

            private void handleInboundWindowUpdate(H2Frame f) {
                if (f.payload == null || f.payload.length < 4) return;
                int inc = ((f.payload[0] & 0x7f) << 24)
                        | ((f.payload[1] & 0xff) << 16)
                        | ((f.payload[2] & 0xff) << 8)
                        | (f.payload[3] & 0xff);
                applyPeerWindowUpdate(f.streamId, inc);
            }

            void sendIpPacket(byte[] ipv4) throws IOException {
                sendIpPacket(ipv4, TX_PRIO_BULK);
            }

            void sendIpPacket(byte[] ipv4, boolean highPriority) throws IOException {
                sendIpPacket(ipv4, highPriority ? TX_PRIO_CTRL : TX_PRIO_BULK);
            }

            void sendIpPacket(byte[] ipv4, int priority) throws IOException {
                if (!open) throw new IOException("carrier closed");
                ByteArrayOutputStream cap = new ByteArrayOutputStream(ipv4.length + 6);
                appendQuicVarint(cap, 0L);
                appendQuicVarint(cap, ipv4.length);
                cap.write(ipv4);
                byte[] capBytes = cap.toByteArray();
                if (!asyncTxActive) {
                    writeRawSync(encodeSingleH2Frame(0x0, 0x0, 1, capBytes));
                    return;
                }
                TxItem item = new TxItem(capBytes, capBytes.length, priority, true);
                if (priority >= TX_PRIO_CTRL) {
                    if (ctrlQueueSize.get() >= H2_CTRL_QUEUE_CAPACITY) {
                        return;
                    }
                    ctrlQueue.offer(item);
                    ctrlQueueSize.incrementAndGet();
                } else if (priority == TX_PRIO_MAIN_DC) {
                    if (mainDcQueueSize.get() >= H2_MAIN_DC_QUEUE_CAPACITY) {
                        return;
                    }
                    mainDcQueue.offer(item);
                    mainDcQueueSize.incrementAndGet();
                } else if (!txQueue.offer(item)) {
                    // Never block RX thread; TCP retransmits dropped bulk data cleanly.
                    return;
                }
                synchronized (txWakeLock) {
                    txWakeLock.notifyAll();
                }
                if (owner != null) owner.wakeRtoTimer();
            }

            private TxItem pollH2CtrlItem() {
                TxItem item = h2CtrlQueue.poll();
                if (item != null) {
                    h2CtrlQueueSize.updateAndGet(v -> v > 0 ? v - 1 : 0);
                }
                return item;
            }

            private void offerH2CtrlItem(TxItem item) {
                if (h2CtrlQueueSize.get() >= H2_CTRL_QUEUE_CAPACITY) {
                    return;
                }
                h2CtrlQueue.offer(item);
                h2CtrlQueueSize.incrementAndGet();
                synchronized (txWakeLock) {
                    txWakeLock.notifyAll();
                }
                if (owner != null) owner.wakeRtoTimer();
            }

            private void enqueueControlFrame(int type, int flags, int streamId, byte[] payload) {
                if (!open) return;
                byte[] wire = encodeSingleH2Frame(type, flags, streamId, payload);
                offerH2CtrlItem(new TxItem(wire, 0, TX_PRIO_CTRL, false));
            }

            private void enqueueWindowCredit(int delta) {
                if (!open || delta <= 0) return;
                byte[] inc = encodeWindowIncrement(delta);
                ByteArrayOutputStream both = new ByteArrayOutputStream(26);
                writeH2FrameTo(both, 0x8, 0, 0, inc);
                writeH2FrameTo(both, 0x8, 0, 1, inc);
                offerH2CtrlItem(new TxItem(both.toByteArray(), 0, TX_PRIO_CTRL, false));
            }

            private void enqueueConnWindowCredit(int delta) {
                if (!open || delta <= 0) return;
                byte[] inc = encodeWindowIncrement(delta);
                offerH2CtrlItem(new TxItem(encodeSingleH2Frame(0x8, 0, 0, inc), 0, TX_PRIO_CTRL, false));
            }

            private static byte[] encodeSingleH2Frame(int type, int flags, int streamId, byte[] payload) {
                ByteArrayOutputStream frame = new ByteArrayOutputStream(9 + payload.length);
                writeH2FrameTo(frame, type, flags, streamId, payload);
                return frame.toByteArray();
            }

            private void writeFrameSync(int type, int flags, int streamId, byte[] payload) throws IOException {
                writeRawSync(encodeSingleH2Frame(type, flags, streamId, payload));
            }

            private void writeRawSync(byte[] bytes) throws IOException {
                if (!open) throw new IOException("carrier closed");
                out.write(bytes);
                out.flush();
            }

            private void txLoop() {
                try {
                    ReusableByteArrayOutputStream batch = new ReusableByteArrayOutputStream(16_384);
                    ReusableByteArrayOutputStream dataPayload =
                            new ReusableByteArrayOutputStream(H2_MAX_COALESCED_DATA_FRAME_BYTES);
                    while (open) {
                        batch.reset();
                        TxItem h2Ctrl;
                        while (open && batch.rawSize() < 32_768 && (h2Ctrl = pollH2CtrlItem()) != null) {
                            byte[] w = h2Ctrl.wireOrCapsule;
                            batch.write(w, 0, w.length);
                        }
                        while (open && batch.rawSize() < 32_768) {
                            if (!pollNextCoalescedDataFrameInto(dataPayload, batch, txFrameHdr)) break;
                            while (open && batch.rawSize() < 32_768 && (h2Ctrl = pollH2CtrlItem()) != null) {
                                byte[] w = h2Ctrl.wireOrCapsule;
                                batch.write(w, 0, w.length);
                            }
                        }
                        int sendLen = batch.rawSize();
                        if (sendLen == 0) {
                            synchronized (txWakeLock) {
                                if (!open) break;
                                if (h2CtrlQueue.isEmpty() && (!hasWritableDataLocked())) {
                                    try {
                                        txWakeLock.wait();
                                    } catch (InterruptedException ie) {
                                        Thread.currentThread().interrupt();
                                        break;
                                    }
                                }
                            }
                            continue;
                        }
                        byte[] sendBuf = batch.rawBuf();
                        writeInFlightSinceMs = nowMs();
                        try {
                            out.write(sendBuf, 0, sendLen);
                            out.flush();
                        } finally {
                            writeInFlightSinceMs = 0L;
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    writeInFlightSinceMs = 0L;
                    peerWindowStalledSinceMs = 0L;
                    close();
                    if (owner != null) owner.onCarrierClosed(this);
                }
            }

            boolean hasPendingTxForTimer() {
                return !h2CtrlQueue.isEmpty() || !ctrlQueue.isEmpty()
                        || !mainDcQueue.isEmpty() || !txQueue.isEmpty();
            }

            private boolean hasPendingDataQueues() {
                return !ctrlQueue.isEmpty() || !mainDcQueue.isEmpty() || !txQueue.isEmpty();
            }

            private boolean canBulkConsumeWindowLocked(int dataLen) {
                // CG42: Reserve 8,192B H2 send-window headroom exclusively for ctrlQueue + mainDcQueue
                // so bulk Media-DC uploads NEVER HOL-starve interactive Telegram sendMessage RPCs!
                return (peerConnSendWindow - dataLen) >= H2_HIGH_PRIO_WINDOW_RESERVE_BYTES
                        && (peerStreamSendWindow - dataLen) >= H2_HIGH_PRIO_WINDOW_RESERVE_BYTES;
            }

            private boolean hasWritableDataLocked() {
                TxItem ctrlPeek = ctrlQueue.peek();
                if (ctrlPeek != null) {
                    return peerConnSendWindow >= ctrlPeek.dataPayloadLen
                            && peerStreamSendWindow >= ctrlPeek.dataPayloadLen;
                }
                TxItem mainPeek = mainDcQueue.peek();
                if (mainPeek != null) {
                    return peerConnSendWindow >= mainPeek.dataPayloadLen
                            && peerStreamSendWindow >= mainPeek.dataPayloadLen;
                }
                TxItem peek = txQueue.peek();
                if (peek == null) return false;
                return canBulkConsumeWindowLocked(peek.dataPayloadLen);
            }

            private boolean pollNextCoalescedDataFrameInto(ReusableByteArrayOutputStream payloadScratch,
                                                           ReusableByteArrayOutputStream outBatch,
                                                           byte[] frameHdr) {
                payloadScratch.reset();
                boolean clearedStall = false;
                synchronized (txWakeLock) {
                    int frameLimit = Math.max(1, Math.min(peerMaxFrameSize, H2_MAX_COALESCED_DATA_FRAME_BYTES));
                    while (true) {
                        int curLen = payloadScratch.rawSize();
                        TxItem ctrlPeek = ctrlQueue.peek();
                        if (ctrlPeek != null) {
                            int need = ctrlPeek.dataPayloadLen;
                            if (curLen > 0 && curLen + need > frameLimit) break;
                            if (peerConnSendWindow < need || peerStreamSendWindow < need) break;
                            TxItem takenCtrl = ctrlQueue.poll();
                            if (takenCtrl == null) continue;
                            ctrlQueueSize.decrementAndGet();
                            if (need > 0) {
                                peerConnSendWindow -= need;
                                peerStreamSendWindow -= need;
                            }
                            if (clearPeerWindowStallLocked()) {
                                clearedStall = true;
                            }
                            payloadScratch.write(takenCtrl.wireOrCapsule, 0, takenCtrl.wireOrCapsule.length);
                            continue;
                        }
                        TxItem mainPeek = mainDcQueue.peek();
                        if (mainPeek != null) {
                            int need = mainPeek.dataPayloadLen;
                            if (curLen > 0 && curLen + need > frameLimit) break;
                            if (peerConnSendWindow < need || peerStreamSendWindow < need) break;
                            TxItem takenMain = mainDcQueue.poll();
                            if (takenMain == null) continue;
                            mainDcQueueSize.decrementAndGet();
                            if (need > 0) {
                                peerConnSendWindow -= need;
                                peerStreamSendWindow -= need;
                            }
                            if (clearPeerWindowStallLocked()) {
                                clearedStall = true;
                            }
                            payloadScratch.write(takenMain.wireOrCapsule, 0, takenMain.wireOrCapsule.length);
                            continue;
                        }
                        TxItem bulkPeek = txQueue.peek();
                        if (bulkPeek == null) break;
                        int need = bulkPeek.dataPayloadLen;
                        if (curLen > 0 && curLen + need > frameLimit) break;
                        if (!canBulkConsumeWindowLocked(need)) break;
                        TxItem takenBulk = txQueue.poll();
                        if (takenBulk == null) continue;
                        if (need > 0) {
                            peerConnSendWindow -= need;
                            peerStreamSendWindow -= need;
                        }
                        if (clearPeerWindowStallLocked()) {
                            clearedStall = true;
                        }
                        payloadScratch.write(takenBulk.wireOrCapsule, 0, takenBulk.wireOrCapsule.length);
                    }
                }
                if (clearedStall && owner != null) {
                    owner.onCarrierPeerWindowUnstalled(this);
                }
                int payloadLen = payloadScratch.rawSize();
                if (payloadLen == 0) return false;
                writeH2FrameHeader(frameHdr, payloadLen, 0x0, 0x0, 1);
                outBatch.write(frameHdr, 0, 9);
                outBatch.write(payloadScratch.rawBuf(), 0, payloadLen);
                return true;
            }

            private TxItem pollNextWritableItemLocked() {
                TxItem h2Ctrl = pollH2CtrlItem();
                if (h2Ctrl != null) return h2Ctrl;
                TxItem result = null;
                boolean clearedStall = false;
                synchronized (txWakeLock) {
                    pollBlock: {
                        TxItem ctrlPeek = ctrlQueue.peek();
                        if (ctrlPeek != null) {
                            if (peerConnSendWindow >= ctrlPeek.dataPayloadLen
                                    && peerStreamSendWindow >= ctrlPeek.dataPayloadLen) {
                                TxItem takenCtrl = ctrlQueue.poll();
                                if (takenCtrl != null) {
                                    ctrlQueueSize.decrementAndGet();
                                    if (takenCtrl.dataPayloadLen > 0) {
                                        peerConnSendWindow -= takenCtrl.dataPayloadLen;
                                        peerStreamSendWindow -= takenCtrl.dataPayloadLen;
                                    }
                                    clearedStall = clearPeerWindowStallLocked();
                                    result = takenCtrl;
                                    break pollBlock;
                                }
                            } else {
                                // Wait for H2 window rather than starving high-priority SYN/ACK behind data.
                                break pollBlock;
                            }
                        }
                        TxItem mainPeek = mainDcQueue.peek();
                        if (mainPeek != null) {
                            if (peerConnSendWindow >= mainPeek.dataPayloadLen
                                    && peerStreamSendWindow >= mainPeek.dataPayloadLen) {
                                TxItem takenMain = mainDcQueue.poll();
                                if (takenMain != null) {
                                    mainDcQueueSize.decrementAndGet();
                                    if (takenMain.dataPayloadLen > 0) {
                                        peerConnSendWindow -= takenMain.dataPayloadLen;
                                        peerStreamSendWindow -= takenMain.dataPayloadLen;
                                    }
                                    clearedStall = clearPeerWindowStallLocked();
                                    result = takenMain;
                                    break pollBlock;
                                }
                            } else {
                                // Wait for H2 window rather than starving Main-DC interactive packets behind bulk media.
                                break pollBlock;
                            }
                        }
                        TxItem peek = txQueue.peek();
                        if (peek == null) break pollBlock;
                        if (!canBulkConsumeWindowLocked(peek.dataPayloadLen)) {
                            break pollBlock;
                        }
                        TxItem taken = txQueue.poll();
                        if (taken != null && taken.dataPayloadLen > 0) {
                            peerConnSendWindow -= taken.dataPayloadLen;
                            peerStreamSendWindow -= taken.dataPayloadLen;
                        }
                        clearedStall = clearPeerWindowStallLocked();
                        result = taken;
                    }
                }
                if (clearedStall && owner != null) {
                    owner.onCarrierPeerWindowUnstalled(this);
                }
                return result;
            }

            long nextWatchdogDelayMs(long now) {
                if (!open) return -1L;
                long earliestDelay = Long.MAX_VALUE;
                long wStart = writeInFlightSinceMs;
                if (wStart > 0L) {
                    long rem = (wStart + H2_WRITE_STALL_TIMEOUT_MS) - now;
                    earliestDelay = Math.min(earliestDelay, Math.max(BRIDGE_TIMER_TICK_MS, rem));
                }
                long sStart = peerWindowStalledSinceMs;
                if (sStart > 0L) {
                    long rem = (sStart + H2_SEND_WINDOW_STALL_TIMEOUT_MS) - now;
                    earliestDelay = Math.min(earliestDelay, Math.max(BRIDGE_TIMER_TICK_MS, rem));
                } else if (hasPendingDataQueues()) {
                    boolean blocked;
                    synchronized (txWakeLock) {
                        blocked = hasPendingDataQueues() && !hasWritableDataLocked();
                    }
                    if (blocked) {
                        earliestDelay = Math.min(earliestDelay, BRIDGE_TIMER_MAX_FLOW_DELAY_MS);
                    }
                }
                long pStart = pingSentAtMs;
                if (pStart > 0L) {
                    long rem = (pStart + effectivePingAckTimeoutMs()) - now;
                    earliestDelay = Math.min(earliestDelay, Math.max(BRIDGE_TIMER_TICK_MS, rem));
                    return earliestDelay;
                }
                long lastRx = lastRxFrameAtMs;
                long pingIntervalMs = effectiveH2PingIntervalMs();
                long elapsed = (lastRx > 0L && now >= lastRx) ? (now - lastRx) : 0L;
                long pingRem = pingIntervalMs - elapsed;
                if (pingRem <= 0L) {
                    pingRem = (hasPendingDataQueues() || (owner != null && !owner.tcpFlows.isEmpty()))
                            ? BRIDGE_TIMER_TICK_MS : BRIDGE_TIMER_IDLE_SWEEP_MS;
                }
                return Math.min(earliestDelay, pingRem);
            }

            boolean checkWatchdogAt(long now) {
                if (!open) return false;
                long wStart = writeInFlightSinceMs;
                if (wStart > 0L && now >= wStart && (now - wStart) > H2_WRITE_STALL_TIMEOUT_MS) {
                    forceCloseOnStall("tx-write-stall-" + (now - wStart) + "ms");
                    return true;
                }
                // CG41 P0-2D: Catch peer H2 connection/stream send-window deadlock even while H2 PINGs pass!
                long windowStalledMs = -1L;
                synchronized (txWakeLock) {
                    if (hasPendingDataQueues() && !hasWritableDataLocked()) {
                        long sStart = peerWindowStalledSinceMs;
                        if (sStart == 0L) {
                            peerWindowStalledSinceMs = now;
                        } else if (now >= sStart && (now - sStart) >= H2_SEND_WINDOW_STALL_TIMEOUT_MS) {
                            windowStalledMs = now - sStart;
                        }
                    } else {
                        peerWindowStalledSinceMs = 0L;
                    }
                }
                if (windowStalledMs >= 0L) {
                    forceCloseOnStall("h2-send-window-stalled-" + windowStalledMs + "ms");
                    return true;
                }
                long pStart = pingSentAtMs;
                if (pStart > 0L) {
                    if (now >= pStart && (now - pStart) > effectivePingAckTimeoutMs()) {
                        if (consecutiveMissedPingAcks.incrementAndGet() < H2_PING_MISS_STREAK_LIMIT) {
                            pingAckTimeoutOverrideMs = 0L;
                            pingSentAtMs = now;
                            enqueueControlFrame(0x6, 0x0, 0, PING_PAYLOAD);
                            return false;
                        }
                        consecutiveMissedPingAcks.set(0);
                        forceCloseOnStall("h2-ping-ack-timeout-" + (now - pStart) + "ms");
                        return true;
                    }
                    return false;
                }
                long lastRx = lastRxFrameAtMs;
                long pingIntervalMs = effectiveH2PingIntervalMs();
                retuneKeepaliveForPingInterval(pingIntervalMs);
                if (now >= lastRx && (now - lastRx) >= pingIntervalMs) {
                    pingAckTimeoutOverrideMs = 0L;
                    pingSentAtMs = now;
                    enqueueControlFrame(0x6, 0x0, 0, PING_PAYLOAD);
                }
                return false;
            }

            static int computeAdaptiveTcpKeepIdleSec(long pingIntervalMs) {
                long pingSec = Math.max(15L, pingIntervalMs / 1_000L);
                return (int) Math.max(45L, pingSec + 15L);
            }

            private void retuneKeepaliveForPingInterval(long pingIntervalMs) {
                Socket raw = rawSock;
                if (raw == null || raw.isClosed()) return;
                int desiredIdle = computeAdaptiveTcpKeepIdleSec(pingIntervalMs);
                if (appliedTcpKeepIdleSec == desiredIdle) return;
                int intvl = desiredIdle >= 100 ? 20 : (desiredIdle >= 70 ? 15 : 10);
                int userTimeout = desiredIdle >= 70 ? 20_000 : H2_CARRIER_TCP_USER_TIMEOUT_MS;
                try {
                    ColgramNativeDesync.applySocketKeepalive(raw, desiredIdle, intvl, 3, userTimeout);
                    appliedTcpKeepIdleSec = desiredIdle;
                } catch (Throwable ignored) {}
            }

            long effectiveH2PingIntervalMs() {
                if (owner == null) return H2_PING_INTERVAL_MS;
                long base = owner.effectiveH2PingIntervalMs();
                if (this == owner.interactiveCarrier && owner.isScreenInteractiveNow()) {
                    return Math.min(base, H2_INTERACTIVE_CARRIER_MAX_PING_INTERVAL_MS);
                }
                return base;
            }

            void forceCloseOnStall(String reason) {
                if (!open) return;
                safeLogW("H2Carrier force-closing stalled carrier: " + reason);
                close();
                if (owner != null) {
                    owner.onCarrierClosed(this);
                }
            }

            private H2Frame readFrame() throws IOException {
                byte[] hdr = readFrameHdr;
                in.readFully(hdr, 0, 9);
                int len = ((hdr[0] & 0xff) << 16) | ((hdr[1] & 0xff) << 8) | (hdr[2] & 0xff);
                int type = hdr[3] & 0xff;
                int flags = hdr[4] & 0xff;
                int sid = ((hdr[5] & 0x7f) << 24) | ((hdr[6] & 0xff) << 16)
                        | ((hdr[7] & 0xff) << 8) | (hdr[8] & 0xff);
                byte[] payload = len > 0 ? new byte[len] : new byte[0];
                if (len > 0) in.readFully(payload);
                return new H2Frame(type, flags, sid, payload);
            }

            /**
             * RFC 7540 §6.1: Strips Pad Length (1B) + trailing Padding bytes when DATA has PADDED (0x08).
             * Returns {@code null} on malformed padding (padLen >= payload.length).
             */
            static byte[] stripH2DataPadding(int flags, byte[] payload) {
                if (payload == null) return new byte[0];
                if ((flags & 0x08) == 0) return payload;
                if (payload.length < 1) return null;
                int padLen = payload[0] & 0xff;
                int dataLen = payload.length - 1 - padLen;
                if (dataLen < 0) return null;
                if (dataLen == 0) return new byte[0];
                return Arrays.copyOfRange(payload, 1, 1 + dataLen);
            }

            boolean handleInboundDataFrameForTest(int flags, byte[] payload) {
                return handleInboundDataFrame(flags, payload);
            }

            private boolean handleInboundDataFrame(int flags, byte[] payload) {
                if (payload == null || payload.length == 0) return true;
                pendingRxWindowCredit += payload.length;
                if (pendingRxWindowCredit >= H2_RX_WINDOW_CREDIT_BATCH) {
                    int credit = pendingRxWindowCredit;
                    pendingRxWindowCredit = 0;
                    enqueueWindowCredit(credit);
                }
                byte[] data = stripH2DataPadding(flags, payload);
                if (data == null) {
                    return false;
                }
                if (data.length > 0) {
                    if (owner != null) {
                        owner.confirmCarrierHealth(this, false);
                    }
                    appendCapsuleBytes(data);
                    drainCapsules();
                }
                return true;
            }

            private void readLoop() {
                try {
                    while (open) {
                        H2Frame f = readFrame();
                        lastRxFrameAtMs = nowMs();
                        switch (f.type) {
                            case 0x0: // DATA
                                if (f.streamId != 1) {
                                    if (f.payload != null && f.payload.length > 0) {
                                        enqueueConnWindowCredit(f.payload.length);
                                    }
                                    break;
                                }
                                if (!handleInboundDataFrame(f.flags, f.payload)) {
                                    return;
                                }
                                if ((f.flags & 0x1) != 0) {
                                    return; // END_STREAM
                                }
                                break;
                            case 0x4: // SETTINGS
                                if ((f.flags & 0x1) == 0) {
                                    applyPeerSettings(f.payload);
                                    enqueueControlFrame(0x4, 0x1, 0, new byte[0]);
                                }
                                break;
                            case 0x6: // PING
                                if ((f.flags & 0x1) != 0) {
                                    if (handleInboundPingAckAt(nowMs())) {
                                        return;
                                    }
                                } else if (f.payload.length == 8) {
                                    enqueueControlFrame(0x6, 0x1, 0, f.payload);
                                }
                                break;
                            case 0x8: // WINDOW_UPDATE
                                handleInboundWindowUpdate(f);
                                break;
                            case 0x3: // RST_STREAM
                                if (f.streamId == 1) return;
                                break;
                            case 0x7: // GOAWAY
                                return;
                            default:
                                break;
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    close();
                    if (owner != null) owner.onCarrierClosed(this);
                }
            }

            void feedCapsuleBytesForTest(byte[] chunk) {
                appendCapsuleBytes(chunk);
                drainCapsules();
            }

            private void appendCapsuleBytes(byte[] chunk) {
                if (chunk == null || chunk.length == 0) return;
                int len = chunk.length;
                int unread = capsuleWriteOff - capsuleReadOff;
                if (unread == 0) {
                    capsuleReadOff = 0;
                    capsuleWriteOff = 0;
                }
                if (capsuleBuf.length - capsuleWriteOff < len) {
                    if (unread + len <= capsuleBuf.length) {
                        if (unread > 0 && capsuleReadOff > 0) {
                            System.arraycopy(capsuleBuf, capsuleReadOff, capsuleBuf, 0, unread);
                            capsuleCompactions++;
                        }
                        capsuleReadOff = 0;
                        capsuleWriteOff = unread;
                    } else {
                        int newCap = Math.max(capsuleBuf.length * 2, unread + len);
                        byte[] grown = new byte[newCap];
                        if (unread > 0) {
                            System.arraycopy(capsuleBuf, capsuleReadOff, grown, 0, unread);
                        }
                        capsuleBuf = grown;
                        capsuleReadOff = 0;
                        capsuleWriteOff = unread;
                        capsuleCompactions++;
                    }
                }
                System.arraycopy(chunk, 0, capsuleBuf, capsuleWriteOff, len);
                capsuleWriteOff += len;
            }

            private MasqueTcpFlow dispatchPacket(byte[] pkt) {
                java.util.function.Consumer<byte[]> sink = testPacketSink;
                if (sink != null) {
                    sink.accept(pkt);
                    return null;
                } else if (owner != null) {
                    return owner.dispatchInboundIp(pkt);
                }
                return null;
            }

            private void drainCapsules() {
                MasqueTcpFlow singleTouched = null;
                batchTouchedFlows.clear();
                try {
                    while ((capsuleWriteOff - capsuleReadOff) >= 2) {
                        byte[] buf = capsuleBuf;
                        int r = capsuleReadOff;
                        int w = capsuleWriteOff;
                        int avail = w - r;
                        // CG39 RC2: ALWAYS parse RFC 9297/9484 capsule type 0x00 (DATAGRAM) FIRST,
                        // BEFORE any bare-IPv4 heuristic, so 2-byte QUIC varints (0x40..0x7f) are
                        // NEVER misparsed as bare IPv4 headers!
                        if (buf[r] == 0x00) {
                            long[] typeV = readQuicVarint(buf, r, w);
                            if (typeV == null || typeV[0] != 0L) break;
                            int typeLen = (int) typeV[1];
                            long[] lenV = readQuicVarint(buf, r + typeLen, w);
                            if (lenV == null) break;
                            int lenLen = (int) lenV[1];
                            int hdrLen = typeLen + lenLen;
                            long capLenL = lenV[0];
                            if (capLenL < 0 || capLenL > 65_535L) {
                                capsuleReadOff = 0;
                                capsuleWriteOff = 0;
                                return;
                            }
                            int total = hdrLen + (int) capLenL;
                            if (avail < total) break;
                            seenFramedCapsule = true;
                            byte[] pkt = Arrays.copyOfRange(buf, r + hdrLen, r + total);
                            capsuleReadOff = r + total;
                            if (capsuleReadOff == capsuleWriteOff) {
                                capsuleReadOff = 0;
                                capsuleWriteOff = 0;
                            }
                            singleTouched = recordBatchTouchedFlow(singleTouched, dispatchPacket(pkt));
                            continue;
                        }
                        // Parse non-zero QUIC varint capsules (including 2-byte 0x40..0x7f types) cleanly,
                        // only treating input as bare IPv4 if no framed capsule was ever seen AND the header
                        // passes strict IPv4 IHL + protocol + header-checksum validation.
                        if (!seenFramedCapsule && looksLikeBareIpv4Packet(buf, r, avail)) {
                            int total = ((buf[r + 2] & 0xff) << 8) | (buf[r + 3] & 0xff);
                            if (avail < total) break;
                            byte[] pkt = Arrays.copyOfRange(buf, r, r + total);
                            capsuleReadOff = r + total;
                            if (capsuleReadOff == capsuleWriteOff) {
                                capsuleReadOff = 0;
                                capsuleWriteOff = 0;
                            }
                            singleTouched = recordBatchTouchedFlow(singleTouched, dispatchPacket(pkt));
                            continue;
                        }
                        long[] typeV = readQuicVarint(buf, r, w);
                        if (typeV == null) break;
                        int typeLen = (int) typeV[1];
                        long[] lenV = readQuicVarint(buf, r + typeLen, w);
                        if (lenV == null) break;
                        int lenLen = (int) lenV[1];
                        int hdrLen = typeLen + lenLen;
                        long capLenL = lenV[0];
                        if (capLenL < 0 || capLenL > 65_535L) {
                            capsuleReadOff = 0;
                            capsuleWriteOff = 0;
                            return;
                        }
                        int total = hdrLen + (int) capLenL;
                        if (avail < total) break;
                        seenFramedCapsule = true;
                        byte[] pkt = (typeV[0] == 0L) ? Arrays.copyOfRange(buf, r + hdrLen, r + total) : null;
                        capsuleReadOff = r + total;
                        if (capsuleReadOff == capsuleWriteOff) {
                            capsuleReadOff = 0;
                            capsuleWriteOff = 0;
                        }
                        if (pkt != null) {
                            singleTouched = recordBatchTouchedFlow(singleTouched, dispatchPacket(pkt));
                        }
                    }
                    if (capsuleReadOff == capsuleWriteOff) {
                        capsuleReadOff = 0;
                        capsuleWriteOff = 0;
                        if (capsuleBuf.length > 131_072) {
                            capsuleBuf = new byte[32_768];
                        }
                    } else if (capsuleReadOff > 0 && capsuleReadOff >= (capsuleBuf.length >>> 1)) {
                        int rem = capsuleWriteOff - capsuleReadOff;
                        System.arraycopy(capsuleBuf, capsuleReadOff, capsuleBuf, 0, rem);
                        capsuleReadOff = 0;
                        capsuleWriteOff = rem;
                        capsuleCompactions++;
                    }
                } finally {
                    // CG42 Zero-Delay Batch-End ACK (0ms instead of 30-47ms timer lag):
                    // synchronously flush pending ACKs for every flow touched in this H2 DATA batch!
                    if (singleTouched != null) {
                        if (batchTouchedFlows.isEmpty()) {
                            singleTouched.flushPendingAck();
                        } else {
                            for (int i = 0; i < batchTouchedFlows.size(); i++) {
                                batchTouchedFlows.get(i).flushPendingAck();
                            }
                            batchTouchedFlows.clear();
                        }
                    }
                }
            }

            private MasqueTcpFlow recordBatchTouchedFlow(MasqueTcpFlow single, MasqueTcpFlow flow) {
                if (flow == null) return single;
                if (single == null) return flow;
                if (single == flow) return single;
                if (batchTouchedFlows.isEmpty()) {
                    batchTouchedFlows.add(single);
                    batchTouchedFlows.add(flow);
                } else if (!batchTouchedFlows.contains(flow)) {
                    batchTouchedFlows.add(flow);
                }
                return single;
            }

            private static boolean looksLikeBareIpv4Packet(byte[] buf, int off, int len) {
                if (buf == null || len < 20) return false;
                if (((buf[off] >>> 4) & 0xf) != 4) return false;
                int ihl = (buf[off] & 0x0f) * 4;
                if (ihl < 20 || ihl > 60 || len < ihl) return false;
                int total = ((buf[off + 2] & 0xff) << 8) | (buf[off + 3] & 0xff);
                if (total < ihl) return false;
                int proto = buf[off + 9] & 0xff;
                if (proto != 6 && proto != 17 && proto != 1) return false;
                return ipChecksum(buf, off, ihl) == 0;
            }

            void close() {
                open = false;
                pingAckTimeoutOverrideMs = 0L;
                consecutiveMissedPingAcks.set(0);
                h2CtrlQueue.clear();
                h2CtrlQueueSize.set(0);
                ctrlQueue.clear();
                ctrlQueueSize.set(0);
                mainDcQueue.clear();
                mainDcQueueSize.set(0);
                txQueue.clear();
                synchronized (txWakeLock) {
                    txWakeLock.notifyAll();
                }
                Thread writer = txThread;
                if (writer != null && writer != Thread.currentThread()) {
                    writer.interrupt();
                }
                if (sslSock != null) {
                    try { sslSock.close(); } catch (Throwable ignored) {}
                }
                if (rawSock != null) {
                    try { rawSock.close(); } catch (Throwable ignored) {}
                }
            }
        }

        private static final class H2Frame {
            final int type, flags, streamId;
            final byte[] payload;

            H2Frame(int type, int flags, int streamId, byte[] payload) {
                this.type = type;
                this.flags = flags;
                this.streamId = streamId;
                this.payload = payload;
            }
        }

        private static final class TxSeg {
            final long seq;
            final byte[] payload;
            final int flags;
            final long firstSentMs;
            long lastSentMs;
            int retries;

            TxSeg(long seq, byte[] payload, int flags, long sentMs) {
                this.seq = seq;
                this.payload = payload;
                this.flags = flags;
                this.firstSentMs = sentMs;
                this.lastSentMs = sentMs;
            }

            long endSeq() {
                int len = payload != null ? payload.length : 0;
                if ((flags & 0x02) != 0) len++;
                if ((flags & 0x01) != 0) len++;
                return (seq + len) & 0xffffffffL;
            }
        }

        private static final class RxPart {
            final long seq;
            final byte[] data;

            RxPart(long seq, byte[] data) {
                this.seq = seq;
                this.data = data;
            }
        }

        static final class MasqueTcpFlow {
            // CG40: Trigger prompt window-update ACKs whenever rxRing accumulated >=192KB backlog
            // and consumer drains >=64KB (works cleanly with 512KB RX ring and zero spurious ACKs when empty).
            private static final int RX_WINDOW_LOW_WATER_FREE = RX_BUF_CAPACITY - 196_608;
            private static final int RX_WINDOW_UPDATE_DELTA = 65_536;

            final LocalMasqueH2Bridge owner;
            final H2Carrier carrier;
            final byte[] srcIp;
            final byte[] dstIp;
            final int srcPort;
            final int dstPort;
            final boolean interactive;
            final long key;

            private final Object lock = new Object();
            private final long createdAtMs = nowMs();
            private long synSeq;
            private long synSentAtMs;
            private int synRetries;
            private long sndNxt;
            private long sndUna;
            private long rcvNxt;
            private int peerTsVal;
            private boolean hasPeerTs;
            private boolean peerHasWndScale;
            private int peerWndScale = 1;
            private long peerAdvWnd = 65535;
            private int dupAckCount;
            private boolean inFastRecovery;
            private long recoverSeq;
            // CG40: RFC 6298 Jacobson/Karels adaptive RTO state
            private double srttMs = -1.0;
            private double rttvarMs = 0.0;
            private long rtoMs = INITIAL_RTO_MS;
            // CG40: Delayed/coalesced ACK state (1 ACK per 4 in-order segments or <=25ms flush)
            private int pendingAckSegs;
            private long pendingAckSinceMs;
            private volatile boolean synAcked;
            private boolean rxEof;
            private volatile boolean closed;
            // CG64.7: Lock-free timer deadline snapshots (Long.MIN_VALUE = none) so wakeRtoTimer/
            // rescheduleRtoTimer never acquire flow.lock (eliminates timerLock <-> flow.lock deadlock).
            private volatile long cachedAckDeadlineMs = Long.MIN_VALUE;
            private volatile long cachedRtoDeadlineMs = Long.MIN_VALUE;
            private boolean finSent;
            private boolean hasFinSeq;
            private long finSeq;
            // CG41: Lazy RX ring buffer (0B before RX, 64KB initial, grows dynamically up to 512KB on demand)
            private byte[] rxRing = null;
            private int rxHead = 0;
            private int rxTail = 0;
            private int rxCount = 0;
            private int lastAdvertisedRxFree = RX_BUF_CAPACITY;
            private final List<RxPart> rxPending = new ArrayList<>();
            private int rxPendingBytes;
            private final ArrayDeque<TxSeg> txUnacked = new ArrayDeque<>();
            private java.util.function.Consumer<byte[]> testTxSink;

            MasqueTcpFlow(LocalMasqueH2Bridge owner, H2Carrier carrier,
                          byte[] srcIp, byte[] dstIp, int srcPort, int dstPort) {
                this(owner, carrier, srcIp, dstIp, srcPort, dstPort, isInteractiveDestination(dstIp, dstPort));
            }

            MasqueTcpFlow(LocalMasqueH2Bridge owner, H2Carrier carrier,
                          byte[] srcIp, byte[] dstIp, int srcPort, int dstPort, boolean interactive) {
                this.owner = owner;
                this.carrier = carrier;
                this.srcIp = srcIp;
                this.dstIp = dstIp;
                this.srcPort = srcPort;
                this.dstPort = dstPort;
                this.interactive = interactive;
                this.key = flowKey(dstIp, 0, dstPort, srcPort);
                long isn = new SecureRandom().nextInt() & 0x7fffffffL;
                this.synSeq = isn;
                this.sndUna = isn;
                this.sndNxt = isn;
            }

            boolean isClosed() {
                return closed;
            }

            boolean isOrphanHandshakeAt(long now) {
                synchronized (lock) {
                    return !closed && !synAcked && now >= createdAtMs
                            && (now - createdAtMs) >= H2_ORPHAN_UNESTABLISHED_FLOW_TTL_MS;
                }
            }

            int rxRingCapacityForTest() {
                synchronized (lock) { return rxRing == null ? 0 : rxRing.length; }
            }

            int txUnackedCountForTest() {
                synchronized (lock) { return txUnacked.size(); }
            }

            int headRetriesForTest() {
                synchronized (lock) {
                    TxSeg head = txUnacked.peekFirst();
                    return head != null ? head.retries : 0;
                }
            }

            long effectiveMaxTxWindowBytes() {
                if (interactive) {
                    return MAX_TX_WINDOW_BYTES;
                }
                // CG42/CG46: Cap non-interactive bulk flow TX window to 32KB when its carrier
                // connection window <= 128KB (never throttling interactive/Main-DC streams!).
                if (carrier != null
                        && carrier.peerConnSendWindow() <= BULK_CARRIER_WINDOW_CAP_THRESHOLD_BYTES) {
                    return BULK_SMALL_CARRIER_TX_WINDOW_BYTES;
                }
                return MAX_TX_WINDOW_BYTES;
            }

            void flushPendingAck() {
                synchronized (lock) {
                    if (closed || !synAcked || pendingAckSegs <= 0) return;
                    pendingAckSegs = 0;
                    pendingAckSinceMs = 0L;
                    refreshAckDeadlineLocked();
                    try {
                        emitSegmentLocked(sndNxt, null, 0x10, false);
                    } catch (Throwable ignored) {}
                }
            }

            void setTestTxSink(java.util.function.Consumer<byte[]> sink) {
                this.testTxSink = sink;
            }

            long peerAdvWndForTest() {
                synchronized (lock) { return peerAdvWnd; }
            }

            int peerWndScaleForTest() {
                synchronized (lock) { return peerWndScale; }
            }

            int rxBufferedBytesForTest() {
                synchronized (lock) { return rxCount; }
            }

            long synSeqForTest() {
                synchronized (lock) { return synSeq; }
            }

            long rtoMsForTest() {
                synchronized (lock) { return rtoMs; }
            }

            double srttMsForTest() {
                synchronized (lock) { return srttMs; }
            }

            int pendingAckSegsForTest() {
                synchronized (lock) { return pendingAckSegs; }
            }

            private void refreshAckDeadlineLocked() {
                if (closed || pendingAckSegs <= 0 || pendingAckSinceMs <= 0L) {
                    cachedAckDeadlineMs = Long.MIN_VALUE;
                    return;
                }
                long dl = pendingAckSinceMs + DELAYED_ACK_TIMEOUT_MS;
                cachedAckDeadlineMs = (dl == Long.MIN_VALUE) ? (Long.MIN_VALUE + 1L) : dl;
            }

            private void refreshRtoDeadlineLocked() {
                if (closed || txUnacked.isEmpty()) {
                    cachedRtoDeadlineMs = Long.MIN_VALUE;
                    return;
                }
                TxSeg head = txUnacked.peekFirst();
                if (head == null) {
                    cachedRtoDeadlineMs = Long.MIN_VALUE;
                    return;
                }
                long segRto = Math.min(MAX_RTO_MS, rtoMs << Math.min(4, head.retries));
                long dl = head.lastSentMs + segRto;
                cachedRtoDeadlineMs = (dl == Long.MIN_VALUE) ? (Long.MIN_VALUE + 1L) : dl;
            }

            private void clearCachedTimerDeadlinesLocked() {
                cachedAckDeadlineMs = Long.MIN_VALUE;
                cachedRtoDeadlineMs = Long.MIN_VALUE;
            }

            void deferRtoAfterCarrierStall(long now) {
                if (closed || cachedRtoDeadlineMs == Long.MIN_VALUE) return;
                synchronized (lock) {
                    if (closed || txUnacked.isEmpty()) return;
                    TxSeg head = txUnacked.peekFirst();
                    if (head != null && now > head.lastSentMs) {
                        head.lastSentMs = now;
                        refreshRtoDeadlineLocked();
                    }
                }
            }

            long nextTimerDeadlineMs(long now) {
                if (closed) return Long.MIN_VALUE;
                if (!synAcked) {
                    long dl = now + 250L;
                    return (dl == Long.MIN_VALUE) ? (Long.MIN_VALUE + 1L) : dl;
                }
                long earliest = Long.MIN_VALUE;
                long ackDl = cachedAckDeadlineMs;
                if (ackDl != Long.MIN_VALUE && (earliest == Long.MIN_VALUE || ackDl < earliest)) {
                    earliest = ackDl;
                }
                long rtoDl = cachedRtoDeadlineMs;
                if (rtoDl != Long.MIN_VALUE
                        && !(carrier != null && carrier.peerWindowStalledSinceMs() > 0L)
                        && (earliest == Long.MIN_VALUE || rtoDl < earliest)) {
                    earliest = rtoDl;
                }
                return earliest;
            }

            boolean needsFastTimerTick() {
                if (closed) return false;
                return !synAcked
                        || cachedAckDeadlineMs != Long.MIN_VALUE
                        || cachedRtoDeadlineMs != Long.MIN_VALUE;
            }

            boolean inFastRecoveryForTest() {
                synchronized (lock) { return inFastRecovery; }
            }

            void recordRttSampleForTest(long sampleMs) {
                synchronized (lock) { updateRttSampleLocked(sampleMs); }
            }

            private void updateRttSampleLocked(long sampleMs) {
                long clamped = Math.max(1L, Math.min(MAX_RTO_MS, sampleMs));
                if (srttMs < 0.0) {
                    srttMs = clamped;
                    rttvarMs = clamped / 2.0;
                } else if ((srttMs > 200.0 || rttvarMs > 120.0) && clamped < (rtoMs * 0.25)) {
                    // CG43: Fast downward RTT/variance recovery after transient LTE fades
                    // (avoid inflating rttvar on large downward improvements so RTO recovers swiftly).
                    srttMs = 0.5 * srttMs + 0.5 * clamped;
                    rttvarMs = Math.max(clamped * 0.5, 0.5 * rttvarMs);
                } else {
                    double err = Math.abs(srttMs - clamped);
                    rttvarMs = 0.75 * rttvarMs + 0.25 * err;
                    srttMs = 0.875 * srttMs + 0.125 * clamped;
                }
                long computed = Math.round(srttMs + Math.max(25.0, 4.0 * rttvarMs));
                rtoMs = Math.max(MIN_RTO_MS, Math.min(MAX_RTO_MS, computed));
                refreshRtoDeadlineLocked();
            }

            void emitSynForTest() throws IOException {
                synchronized (lock) {
                    synRetries = 0;
                    synSentAtMs = nowMs();
                    emitSegmentLocked(synSeq, null, 0x02, true);
                    sndNxt = (synSeq + 1L) & 0xffffffffL;
                }
            }

            private int rxRingWriteLocked(byte[] data, int off, int len) {
                int space = RX_BUF_CAPACITY - rxCount;
                int toWrite = Math.min(len, space);
                if (toWrite <= 0) return 0;
                int needed = rxCount + toWrite;
                if (rxRing == null) {
                    int cap = RX_BUF_INITIAL_CAPACITY;
                    while (cap < needed && cap < RX_BUF_CAPACITY) {
                        cap = Math.min(RX_BUF_CAPACITY, cap * 2);
                    }
                    rxRing = new byte[cap];
                    rxHead = 0;
                    rxTail = 0;
                } else if (needed > rxRing.length) {
                    int cap = rxRing.length;
                    while (cap < needed && cap < RX_BUF_CAPACITY) {
                        cap = Math.min(RX_BUF_CAPACITY, cap * 2);
                    }
                    byte[] grown = new byte[cap];
                    if (rxCount > 0) {
                        int first = Math.min(rxCount, rxRing.length - rxHead);
                        System.arraycopy(rxRing, rxHead, grown, 0, first);
                        int second = rxCount - first;
                        if (second > 0) {
                            System.arraycopy(rxRing, 0, grown, first, second);
                        }
                    }
                    rxRing = grown;
                    rxHead = 0;
                    rxTail = rxCount;
                }
                int ringLen = rxRing.length;
                int first = Math.min(toWrite, ringLen - rxTail);
                System.arraycopy(data, off, rxRing, rxTail, first);
                int second = toWrite - first;
                if (second > 0) {
                    System.arraycopy(data, off + first, rxRing, 0, second);
                }
                rxTail = (rxTail + toWrite) % ringLen;
                rxCount += toWrite;
                return toWrite;
            }

            private int rxRingReadLocked(byte[] dst, int off, int len) {
                int toRead = Math.min(len, rxCount);
                if (toRead <= 0 || rxRing == null) return 0;
                int ringLen = rxRing.length;
                int first = Math.min(toRead, ringLen - rxHead);
                System.arraycopy(rxRing, rxHead, dst, off, first);
                int second = toRead - first;
                if (second > 0) {
                    System.arraycopy(rxRing, 0, dst, off + first, second);
                }
                rxHead = (rxHead + toRead) % ringLen;
                rxCount -= toRead;
                if (rxCount == 0) {
                    rxHead = 0;
                    rxTail = 0;
                    if (rxRing.length > RX_BUF_INITIAL_CAPACITY) {
                        rxRing = null;
                    }
                }
                return toRead;
            }

            boolean handshake(long timeoutMs) throws IOException {
                synchronized (lock) {
                    synRetries = 0;
                    synSentAtMs = nowMs();
                    emitSegmentLocked(synSeq, null, 0x02, true);
                    sndNxt = (synSeq + 1L) & 0xffffffffL;
                }
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
                synchronized (lock) {
                    while (!synAcked && !rxEof && !closed) {
                        long remMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                        if (remMs <= 0L) return false;
                        try {
                            lock.wait(Math.min(remMs, 350L));
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return false;
                        }
                        if (!synAcked && !rxEof && !closed && synRetries < 3) {
                            synRetries++;
                            emitSegmentLocked(synSeq, null, 0x02, true);
                        }
                    }
                    return synAcked && !closed;
                }
            }

            int read(byte[] dst, int off, int len) throws IOException {
                synchronized (lock) {
                    while (rxCount == 0 && !rxEof && !closed) {
                        try {
                            lock.wait();
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return -1;
                        }
                    }
                    if (rxCount == 0) return -1;
                    int n = rxRingReadLocked(dst, off, len);
                    int nowFree = RX_BUF_CAPACITY - rxCount;
                    // CG39 RC2: Emit TCP window-update ACK once rxRing drains past low-water mark!
                    if (synAcked && !closed && !rxEof
                            && lastAdvertisedRxFree <= RX_WINDOW_LOW_WATER_FREE
                            && (nowFree - lastAdvertisedRxFree) >= RX_WINDOW_UPDATE_DELTA) {
                        try {
                            emitSegmentLocked(sndNxt, null, 0x10, false);
                        } catch (Throwable ignored) {}
                    }
                    return n;
                }
            }

            void write(byte[] src, int off, int len) throws IOException {
                int pos = off;
                int end = off + len;
                while (pos < end) {
                    byte[] segData;
                    long segSeq;
                    synchronized (lock) {
                        // CG41: Keep enforcing TCP send window even in CLOSE_WAIT (rxEof == true)
                        // so outbound data never blasts unbounded segments into txUnacked.
                        while (!closed) {
                            long inFlight = (sndNxt - sndUna) & 0xffffffffL;
                            long limit = Math.max(MAX_TCP_SEG_PAYLOAD * 4L,
                                    Math.min(peerAdvWnd, effectiveMaxTxWindowBytes()));
                            if (inFlight < limit) break;
                            try {
                                lock.wait(100L);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                throw new IOException("interrupted");
                            }
                        }
                        if (closed) throw new IOException("flow closed");
                        int chunk = Math.min(MAX_TCP_SEG_PAYLOAD, end - pos);
                        segData = Arrays.copyOfRange(src, pos, pos + chunk);
                        segSeq = sndNxt;
                        sndNxt = (sndNxt + chunk) & 0xffffffffL;
                        txUnacked.addLast(new TxSeg(segSeq, segData, 0x18, nowMs()));
                        refreshRtoDeadlineLocked();
                        emitSegmentLocked(segSeq, segData, 0x18, false);
                    }
                    if (owner != null) {
                        owner.wakeRtoTimer();
                    }
                    pos += segData.length;
                }
            }

            void sendFin() {
                boolean wakeTimer = false;
                synchronized (lock) {
                    if (closed || finSent || !synAcked) return;
                    finSent = true;
                    long seq = sndNxt;
                    sndNxt = (sndNxt + 1L) & 0xffffffffL;
                    // CG41: Queue FIN in txUnacked so lost FIN segments are retransmitted by RTO.
                    txUnacked.addLast(new TxSeg(seq, null, 0x11, nowMs()));
                    refreshRtoDeadlineLocked();
                    wakeTimer = true;
                    try {
                        emitSegmentLocked(seq, null, 0x11, false);
                    } catch (Throwable ignored) {}
                }
                if (wakeTimer && owner != null) {
                    owner.wakeRtoTimer();
                }
            }

            void close() {
                synchronized (lock) {
                    if (closed) return;
                    if (!finSent && synAcked) {
                        finSent = true;
                        try { emitSegmentLocked(sndNxt, null, 0x11, false); } catch (Throwable ignored) {}
                        sndNxt = (sndNxt + 1L) & 0xffffffffL;
                    }
                    closed = true;
                    rxEof = true;
                    pendingAckSegs = 0;
                    pendingAckSinceMs = 0L;
                    txUnacked.clear();
                    clearCachedTimerDeadlinesLocked();
                    rxPending.clear();
                    rxPendingBytes = 0;
                    rxRing = null;
                    rxHead = 0;
                    rxTail = 0;
                    rxCount = 0;
                    lock.notifyAll();
                }
            }

            void forceClose() {
                synchronized (lock) {
                    closed = true;
                    rxEof = true;
                    pendingAckSegs = 0;
                    pendingAckSinceMs = 0L;
                    txUnacked.clear();
                    clearCachedTimerDeadlinesLocked();
                    rxPending.clear();
                    rxPendingBytes = 0;
                    rxRing = null;
                    rxHead = 0;
                    rxTail = 0;
                    rxCount = 0;
                    lock.notifyAll();
                }
            }

            void checkRetransmit(long now) {
                synchronized (lock) {
                    if (closed || !synAcked) return;
                    // CG40: Flush coalesced delayed ACK within <= 25ms when inbound stream pauses.
                    if (pendingAckSegs > 0 && pendingAckSinceMs > 0L
                            && now >= pendingAckSinceMs
                            && (now - pendingAckSinceMs) >= DELAYED_ACK_TIMEOUT_MS) {
                        pendingAckSegs = 0;
                        pendingAckSinceMs = 0L;
                        refreshAckDeadlineLocked();
                        try {
                            emitSegmentLocked(sndNxt, null, 0x10, false);
                        } catch (Throwable ignored) {}
                    }
                    if (txUnacked.isEmpty()) return;
                    TxSeg head = txUnacked.peekFirst();
                    if (head == null) return;
                    // CG42: Pause RTO while locally queued behind peer H2 flow-control window
                    // so we never burn head.retries or emit spurious RTO duplicate packets!
                    if (carrier != null && carrier.peerWindowStalledSinceMs() > 0L) {
                        if (now > head.lastSentMs) {
                            head.lastSentMs = now;
                            refreshRtoDeadlineLocked();
                        }
                        return;
                    }
                    long segRto = Math.min(MAX_RTO_MS, rtoMs << Math.min(4, head.retries));
                    if (now - head.lastSentMs < segRto) return;
                    if (head.retries >= MAX_TCP_RTO_RETRIES) {
                        closed = true;
                        rxEof = true;
                        pendingAckSegs = 0;
                        pendingAckSinceMs = 0L;
                        txUnacked.clear();
                        clearCachedTimerDeadlinesLocked();
                        rxPending.clear();
                        rxPendingBytes = 0;
                        rxRing = null;
                        rxHead = 0;
                        rxTail = 0;
                        rxCount = 0;
                        lock.notifyAll();
                        if (owner != null) owner.tcpFlows.remove(key, this);
                        return;
                    }
                    head.retries++;
                    head.lastSentMs = now;
                    refreshRtoDeadlineLocked();
                    inFastRecovery = false;
                    try {
                        emitSegmentLocked(head.seq, head.payload, head.flags, false);
                    } catch (Throwable ignored) {
                        closed = true;
                        rxEof = true;
                        pendingAckSegs = 0;
                        pendingAckSinceMs = 0L;
                        txUnacked.clear();
                        clearCachedTimerDeadlinesLocked();
                        rxPending.clear();
                        rxPendingBytes = 0;
                        rxRing = null;
                        rxHead = 0;
                        rxTail = 0;
                        rxCount = 0;
                        lock.notifyAll();
                        if (owner != null) owner.tcpFlows.remove(key, this);
                    }
                }
            }

            void onInboundSegment(byte[] ip, int ihl) {
                boolean wakeTimer = false;
                int tcpOff = ihl;
                if (ip.length < tcpOff + 20) return;
                long seq = readUint32(ip, tcpOff + 4);
                long ack = readUint32(ip, tcpOff + 8);
                int offFlags = ((ip[tcpOff + 12] & 0xff) << 8) | (ip[tcpOff + 13] & 0xff);
                int flags = offFlags & 0x1ff;
                int doff = ((offFlags >>> 12) & 0xf) * 4;
                if (doff < 20 || tcpOff + doff > ip.length) return;
                int rawWnd = ((ip[tcpOff + 14] & 0xff) << 8) | (ip[tcpOff + 15] & 0xff);
                int totalIpLen = ((ip[2] & 0xff) << 8) | (ip[3] & 0xff);
                int ipEnd = Math.min(ip.length, Math.max(tcpOff + doff, totalIpLen));
                int payloadLen = Math.max(0, ipEnd - (tcpOff + doff));

                synchronized (lock) {
                    if (closed) return;
                    parseInboundTcpOptionsLocked(ip, tcpOff + 20, tcpOff + doff, (flags & 0x02) != 0);

                    if ((flags & 0x04) != 0) { // RST
                        rxEof = true;
                        closed = true;
                        pendingAckSegs = 0;
                        pendingAckSinceMs = 0L;
                        txUnacked.clear();
                        clearCachedTimerDeadlinesLocked();
                        rxPending.clear();
                        rxPendingBytes = 0;
                        rxRing = null;
                        rxHead = 0;
                        rxTail = 0;
                        rxCount = 0;
                        lock.notifyAll();
                        if (owner != null) owner.tcpFlows.remove(key, this);
                        return;
                    }

                    if ((flags & 0x02) != 0 && (flags & 0x10) != 0) { // SYN+ACK
                        if (!synAcked) {
                            long now = nowMs();
                            if (synRetries == 0 && synSentAtMs > 0L && now >= synSentAtMs) {
                                updateRttSampleLocked(now - synSentAtMs);
                            }
                            rcvNxt = (seq + 1L) & 0xffffffffL;
                            sndUna = ack;
                            synAcked = true;
                            // RFC 7323 §2.2: The window field in SYN and SYN-ACK segments is NEVER scaled.
                            peerAdvWnd = rawWnd & 0xffffL;
                            try { emitSegmentLocked(sndNxt, null, 0x10, false); } catch (Throwable ignored) {}
                            lock.notifyAll();
                        } else {
                            try { emitSegmentLocked(sndNxt, null, 0x10, false); } catch (Throwable ignored) {}
                        }
                        return;
                    }

                    if (!synAcked) return;

                    if ((flags & 0x10) != 0) { // ACK
                        peerAdvWnd = (long) rawWnd * peerWndScale;
                        int adv = (int) (ack - sndUna);
                        if (adv > 0) {
                            long now = nowMs();
                            sndUna = ack;
                            while (!txUnacked.isEmpty()) {
                                TxSeg s = txUnacked.peekFirst();
                                if ((int) (ack - s.endSeq()) >= 0) {
                                    txUnacked.removeFirst();
                                    if (s.retries == 0 && now >= s.firstSentMs) {
                                        updateRttSampleLocked(now - s.firstSentMs);
                                    }
                                } else {
                                    break;
                                }
                            }
                            refreshRtoDeadlineLocked();
                            if (inFastRecovery) {
                                if ((int) (ack - recoverSeq) >= 0 || txUnacked.isEmpty()) {
                                    inFastRecovery = false;
                                    dupAckCount = 0;
                                } else {
                                    // CG40: NewReno partial-ACK recovery -> immediately retransmit next lost segment
                                    dupAckCount = 0;
                                    TxSeg nextLost = txUnacked.peekFirst();
                                    if (nextLost != null) {
                                        nextLost.retries++;
                                        nextLost.lastSentMs = now;
                                        refreshRtoDeadlineLocked();
                                        try { emitSegmentLocked(nextLost.seq, nextLost.payload, nextLost.flags, false); } catch (Throwable ignored) {}
                                    }
                                }
                            } else {
                                dupAckCount = 0;
                            }
                            lock.notifyAll();
                        } else if (adv == 0 && payloadLen == 0 && !txUnacked.isEmpty()) {
                            if (++dupAckCount == 3) {
                                TxSeg head = txUnacked.peekFirst();
                                if (head != null) {
                                    inFastRecovery = true;
                                    recoverSeq = sndNxt;
                                    head.retries++;
                                    head.lastSentMs = nowMs();
                                    refreshRtoDeadlineLocked();
                                    try { emitSegmentLocked(head.seq, head.payload, head.flags, false); } catch (Throwable ignored) {}
                                }
                            }
                        }
                    }

                    boolean fin = (flags & 0x01) != 0;
                    if (payloadLen > 0 || fin) {
                        long prevRcvNxt = rcvNxt;
                        byte[] data = payloadLen > 0
                                ? Arrays.copyOfRange(ip, tcpOff + doff, tcpOff + doff + payloadLen)
                                : new byte[0];
                        boolean delivered = pushRxDataLocked(seq, data, fin);
                        boolean immediateAck = fin
                                || (seq != prevRcvNxt)
                                || !rxPending.isEmpty()
                                || (payloadLen > 0 && rcvNxt == prevRcvNxt);
                        if (immediateAck) {
                            pendingAckSegs = 0;
                            pendingAckSinceMs = 0L;
                            refreshAckDeadlineLocked();
                            try { emitSegmentLocked(sndNxt, null, 0x10, false); } catch (Throwable ignored) {}
                        } else {
                            if (pendingAckSegs == 0) {
                                pendingAckSinceMs = nowMs();
                            }
                            pendingAckSegs++;
                            if (pendingAckSegs >= DELAYED_ACK_SEG_THRESHOLD) {
                                pendingAckSegs = 0;
                                pendingAckSinceMs = 0L;
                                refreshAckDeadlineLocked();
                                try { emitSegmentLocked(sndNxt, null, 0x10, false); } catch (Throwable ignored) {}
                            } else {
                                refreshAckDeadlineLocked();
                                wakeTimer = true;
                            }
                        }
                        if (delivered || rxEof) {
                            lock.notifyAll();
                        }
                    }
                }
                if (wakeTimer && owner != null) {
                    owner.wakeRtoTimer();
                }
            }

            private boolean pushRxDataLocked(long seq, byte[] data, boolean fin) {
                if (rxEof) return false;
                if (fin) {
                    long at = (seq + data.length) & 0xffffffffL;
                    int dist = (int) (at - rcvNxt);
                    if (dist >= 0 && dist <= 524_288 && !hasFinSeq) {
                        finSeq = at;
                        hasFinSeq = true;
                    }
                }
                int before = rxCount;
                if (data.length > 0) {
                    int dist = (int) (seq - rcvNxt);
                    if (dist < 0) {
                        long trim = -((long) dist);
                        if (trim >= data.length) {
                            data = new byte[0];
                        } else {
                            data = Arrays.copyOfRange(data, (int) trim, data.length);
                            seq = rcvNxt;
                        }
                    }
                    if (data.length > 0 && seq == rcvNxt) {
                        int written = rxRingWriteLocked(data, 0, data.length);
                        rcvNxt = (rcvNxt + written) & 0xffffffffL;
                    } else if (data.length > 0 && (int) (seq - rcvNxt) > 0
                            && ((seq - rcvNxt) & 0xffffffffL) <= 524_288L) {
                        boolean dup = false;
                        for (RxPart p : rxPending) {
                            if (p.seq == seq && p.data.length >= data.length) { dup = true; break; }
                        }
                        if (!dup && rxPending.size() < 256 && rxPendingBytes + data.length <= RX_BUF_CAPACITY) {
                            rxPending.add(new RxPart(seq, data));
                            rxPendingBytes += data.length;
                        }
                    }
                }
                boolean progressed = true;
                while (progressed) {
                    progressed = false;
                    Iterator<RxPart> it = rxPending.iterator();
                    while (it.hasNext()) {
                        RxPart p = it.next();
                        int dist = (int) (p.seq - rcvNxt);
                        if (dist > 0) continue;
                        int trim = -dist;
                        int avail = p.data.length - trim;
                        if (avail <= 0) {
                            it.remove();
                            rxPendingBytes -= p.data.length;
                            progressed = true;
                            break;
                        }
                        int written = rxRingWriteLocked(p.data, trim, avail);
                        if (written <= 0) {
                            break;
                        }
                        rcvNxt = (rcvNxt + written) & 0xffffffffL;
                        if (written >= avail) {
                            it.remove();
                            rxPendingBytes -= p.data.length;
                            progressed = true;
                        }
                        break;
                    }
                }
                if (hasFinSeq && finSeq == rcvNxt) {
                    rcvNxt = (rcvNxt + 1L) & 0xffffffffL;
                    rxEof = true;
                }
                return rxCount > before;
            }

            private void parseInboundTcpOptionsLocked(byte[] buf, int start, int end, boolean isSyn) {
                for (int i = start; i < end; ) {
                    int kind = buf[i] & 0xff;
                    if (kind == 0) break;
                    if (kind == 1) { i++; continue; }
                    if (i + 1 >= end) break;
                    int optLen = buf[i + 1] & 0xff;
                    if (optLen < 2 || i + optLen > end) break;
                    if (kind == 8 && optLen >= 10) {
                        peerTsVal = (int) readUint32(buf, i + 2);
                        hasPeerTs = true;
                    } else if (isSyn && kind == 3 && optLen >= 3) {
                        int shift = Math.min(14, buf[i + 2] & 0xff);
                        peerHasWndScale = true;
                        peerWndScale = 1 << shift;
                    }
                    i += optLen;
                }
            }

            private void emitSegmentLocked(long seq, byte[] payload, int flags, boolean synPkt) throws IOException {
                int tsNow = (int) Math.max(1L, (System.nanoTime() / 1_000_000L) - PROCESS_ORIGIN_MS);
                byte[] opts;
                if (synPkt) {
                    // CG39 RC2: Omit SACK-permitted (0x04 0x02) since SACK blocks are not emitted.
                    opts = new byte[]{
                            0x02, 0x04, 0x04, (byte) 0xd8, // MSS 1240
                            0x01, 0x03, 0x03, 0x07,        // NOP + Window scale 7 (128x)
                            0x01, 0x01,                    // NOP NOP
                            0x08, 0x0a,                    // Timestamps
                            (byte) (tsNow >>> 24), (byte) (tsNow >>> 16), (byte) (tsNow >>> 8), (byte) tsNow,
                            0, 0, 0, 0
                    };
                } else if (hasPeerTs) {
                    int echo = peerTsVal;
                    opts = new byte[]{
                            0x01, 0x01,                     // NOP NOP
                            0x08, 0x0a,                     // Timestamps
                            (byte) (tsNow >>> 24), (byte) (tsNow >>> 16), (byte) (tsNow >>> 8), (byte) tsNow,
                            (byte) (echo >>> 24), (byte) (echo >>> 16), (byte) (echo >>> 8), (byte) echo
                    };
                } else {
                    opts = new byte[0];
                }
                int payLen = payload != null ? payload.length : 0;
                int tcpLen = 20 + opts.length + payLen;
                int ipTotal = 20 + tcpLen;
                byte[] pkt = new byte[ipTotal];

                // IPv4 header
                int ipId = (owner != null ? owner.nextIpId.getAndIncrement() : 1) & 0xffff;
                pkt[0] = 0x45;
                pkt[2] = (byte) (ipTotal >>> 8);
                pkt[3] = (byte) ipTotal;
                pkt[4] = (byte) (ipId >>> 8);
                pkt[5] = (byte) ipId;
                pkt[6] = 0x40; // Don't Fragment
                pkt[8] = 63;   // TTL 63
                pkt[9] = 6;    // TCP
                System.arraycopy(srcIp, 0, pkt, 12, 4);
                System.arraycopy(dstIp, 0, pkt, 16, 4);
                int ipSum = ipChecksum(pkt, 0, 20);
                pkt[10] = (byte) (ipSum >>> 8);
                pkt[11] = (byte) ipSum;

                // TCP header
                int t = 20;
                pkt[t] = (byte) (srcPort >>> 8);
                pkt[t + 1] = (byte) srcPort;
                pkt[t + 2] = (byte) (dstPort >>> 8);
                pkt[t + 3] = (byte) dstPort;
                putUint32(pkt, t + 4, seq);
                putUint32(pkt, t + 8, synPkt ? 0L : rcvNxt);
                pkt[t + 12] = (byte) (((20 + opts.length) / 4) << 4);
                pkt[t + 13] = (byte) (flags & 0xff);
                int wnd;
                if (synPkt) {
                    wnd = 24704;
                    lastAdvertisedRxFree = RX_BUF_CAPACITY;
                } else {
                    int free = Math.max(0, RX_BUF_CAPACITY - rxCount);
                    lastAdvertisedRxFree = free;
                    wnd = peerHasWndScale
                            ? Math.min(65535, free / 128)
                            : Math.min(65535, free);
                }
                pkt[t + 14] = (byte) (wnd >>> 8);
                pkt[t + 15] = (byte) wnd;
                System.arraycopy(opts, 0, pkt, t + 20, opts.length);
                if (payLen > 0) {
                    System.arraycopy(payload, 0, pkt, t + 20 + opts.length, payLen);
                }
                int tcpSum = transportChecksum(srcIp, dstIp, 6, pkt, t, tcpLen);
                pkt[t + 16] = (byte) (tcpSum >>> 8);
                pkt[t + 17] = (byte) tcpSum;

                if (!synPkt) {
                    // Piggybacking latest rcvNxt ACK number satisfies any pending delayed ACK.
                    pendingAckSegs = 0;
                    pendingAckSinceMs = 0L;
                    refreshAckDeadlineLocked();
                }
                java.util.function.Consumer<byte[]> sink = testTxSink;
                if (sink != null) {
                    sink.accept(pkt);
                } else if (carrier != null) {
                    int prio;
                    if (synPkt || payLen == 0 || ((flags & (0x02 | 0x01 | 0x04)) != 0)) {
                        prio = TX_PRIO_CTRL;
                    } else if (interactive) {
                        prio = TX_PRIO_MAIN_DC;
                    } else {
                        prio = TX_PRIO_BULK;
                    }
                    carrier.sendIpPacket(pkt, prio);
                }
            }
        }

        private static long nowMs() {
            return System.nanoTime() / 1_000_000L;
        }

        private static void putH2Setting(ByteArrayOutputStream out, int id, int val) {
            out.write((id >>> 8) & 0xff);
            out.write(id & 0xff);
            out.write((val >>> 24) & 0xff);
            out.write((val >>> 16) & 0xff);
            out.write((val >>> 8) & 0xff);
            out.write(val & 0xff);
        }

        private static void writeH2FrameTo(ByteArrayOutputStream out, int type, int flags, int sid, byte[] payload) {
            int ln = payload.length;
            out.write((ln >>> 16) & 0xff);
            out.write((ln >>> 8) & 0xff);
            out.write(ln & 0xff);
            out.write(type & 0xff);
            out.write(flags & 0xff);
            out.write((sid >>> 24) & 0x7f);
            out.write((sid >>> 16) & 0xff);
            out.write((sid >>> 8) & 0xff);
            out.write(sid & 0xff);
            if (ln > 0) out.write(payload, 0, ln);
        }

        private static void writeHpackLiteral(ByteArrayOutputStream out, String name, String value) {
            byte[] nb = name.getBytes(StandardCharsets.US_ASCII);
            byte[] vb = value.getBytes(StandardCharsets.US_ASCII);
            out.write(0x00); // Literal Header Field without Indexing - New Name
            writeHpackInt(out, nb.length, 7, 0);
            out.write(nb, 0, nb.length);
            writeHpackInt(out, vb.length, 7, 0);
            out.write(vb, 0, vb.length);
        }

        private static void writeHpackInt(ByteArrayOutputStream out, int val, int prefixBits, int prefixFlags) {
            int max = (1 << prefixBits) - 1;
            if (val < max) {
                out.write(prefixFlags | val);
                return;
            }
            out.write(prefixFlags | max);
            val -= max;
            while (val >= 128) {
                out.write((val & 0x7f) | 0x80);
                val >>>= 7;
            }
            out.write(val);
        }

        static int parseHpackStatusCode(byte[] block) {
            int i = 0;
            while (i < block.length) {
                int b = block[i] & 0xff;
                if ((b & 0x80) != 0) { // Indexed Header Field
                    int idx = b & 0x7f;
                    i++;
                    if (idx == 8) return 200;
                    if (idx == 9) return 204;
                    if (idx == 10) return 206;
                    if (idx == 11) return 304;
                    if (idx == 12) return 400;
                    if (idx == 13) return 404;
                    if (idx == 14) return 500;
                } else if ((b & 0xe0) == 0x20) { // Dynamic table size update
                    i++;
                } else {
                    int namePrefix = (b & 0x40) != 0 ? 6 : 4;
                    int maxN = (1 << namePrefix) - 1;
                    int nameIdx = b & maxN;
                    i++;
                    if (nameIdx == maxN) {
                        int shift = 0;
                        while (i < block.length) {
                            int nb = block[i++] & 0xff;
                            nameIdx += (nb & 0x7f) << shift;
                            if ((nb & 0x80) == 0) break;
                            shift += 7;
                        }
                    }
                    String name = null;
                    if (nameIdx == 0) {
                        if (i >= block.length) break;
                        boolean huff = (block[i] & 0x80) != 0;
                        int nLen = block[i++] & 0x7f;
                        if (i + nLen > block.length) break;
                        if (!huff) name = new String(block, i, nLen, StandardCharsets.US_ASCII);
                        i += nLen;
                    }
                    if (i >= block.length) break;
                    boolean vHuff = (block[i] & 0x80) != 0;
                    int vLen = block[i++] & 0x7f;
                    if (i + vLen > block.length) break;
                    if (!vHuff && (nameIdx == 8 || ":status".equals(name))) {
                        return parseIntOr(new String(block, i, vLen, StandardCharsets.US_ASCII), 0);
                    }
                    i += vLen;
                }
            }
            return 0;
        }

        private static void appendQuicVarint(ByteArrayOutputStream out, long v) {
            if (v < 64L) {
                out.write((int) v);
            } else if (v < 16384L) {
                out.write((int) ((v >>> 8) | 0x40L));
                out.write((int) (v & 0xffL));
            } else if (v < (1L << 30)) {
                out.write((int) ((v >>> 24) | 0x80L));
                out.write((int) ((v >>> 16) & 0xffL));
                out.write((int) ((v >>> 8) & 0xffL));
                out.write((int) (v & 0xffL));
            } else {
                out.write((int) ((v >>> 56) | 0xc0L));
                for (int s = 48; s >= 0; s -= 8) out.write((int) ((v >>> s) & 0xffL));
            }
        }

        private static long[] readQuicVarint(byte[] b, int off, int end) {
            if (off >= end) return null;
            int prefix = (b[off] & 0xff) >>> 6;
            int size = 1 << prefix;
            if (off + size > end) return null;
            long v = b[off] & 0x3f;
            for (int i = 1; i < size; i++) {
                v = (v << 8) | (b[off + i] & 0xffL);
            }
            return new long[]{v, size};
        }

        private static byte[] buildDnsAQuery(String host, int txId) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(64);
            out.write((txId >>> 8) & 0xff);
            out.write(txId & 0xff);
            out.write(0x01); out.write(0x00); // RD=1
            out.write(0x00); out.write(0x01); // QDCOUNT=1
            out.write(0x00); out.write(0x00);
            out.write(0x00); out.write(0x00);
            out.write(0x00); out.write(0x00);
            for (String label : host.split("\\.")) {
                if (label.isEmpty()) continue;
                byte[] lb = label.getBytes(StandardCharsets.US_ASCII);
                out.write(lb.length & 0x3f);
                out.write(lb, 0, Math.min(63, lb.length));
            }
            out.write(0x00);
            out.write(0x00); out.write(0x01); // QTYPE=A
            out.write(0x00); out.write(0x01); // QCLASS=IN
            return out.toByteArray();
        }

        private static byte[] parseFirstDnsARecord(byte[] msg, int expectedTxId) {
            if (msg.length < 12) return null;
            int txId = ((msg[0] & 0xff) << 8) | (msg[1] & 0xff);
            if (txId != expectedTxId) return null;
            int qd = ((msg[4] & 0xff) << 8) | (msg[5] & 0xff);
            int an = ((msg[6] & 0xff) << 8) | (msg[7] & 0xff);
            int p = 12;
            for (int q = 0; q < qd; q++) {
                p = skipDnsName(msg, p);
                if (p < 0 || p + 4 > msg.length) return null;
                p += 4;
            }
            for (int a = 0; a < an; a++) {
                p = skipDnsName(msg, p);
                if (p < 0 || p + 10 > msg.length) return null;
                int type = ((msg[p] & 0xff) << 8) | (msg[p + 1] & 0xff);
                int rdLen = ((msg[p + 8] & 0xff) << 8) | (msg[p + 9] & 0xff);
                p += 10;
                if (p + rdLen > msg.length) return null;
                if (type == 1 && rdLen == 4) {
                    return Arrays.copyOfRange(msg, p, p + 4);
                }
                p += rdLen;
            }
            return null;
        }

        private static int skipDnsName(byte[] msg, int p) {
            int jumps = 0;
            while (p < msg.length && jumps < 64) {
                int len = msg[p] & 0xff;
                if (len == 0) return p + 1;
                if ((len & 0xc0) == 0xc0) return p + 2;
                p += 1 + len;
                jumps++;
            }
            return -1;
        }

        private static byte[] buildIpv4UdpPacket(byte[] srcIp, byte[] dstIp, int srcPort, int dstPort, byte[] payload) {
            int udpLen = 8 + payload.length;
            int total = 20 + udpLen;
            byte[] pkt = new byte[total];
            pkt[0] = 0x45;
            pkt[2] = (byte) (total >>> 8);
            pkt[3] = (byte) total;
            pkt[6] = 0x40;
            pkt[8] = 63;
            pkt[9] = 17;
            System.arraycopy(srcIp, 0, pkt, 12, 4);
            System.arraycopy(dstIp, 0, pkt, 16, 4);
            int ipSum = ipChecksum(pkt, 0, 20);
            pkt[10] = (byte) (ipSum >>> 8);
            pkt[11] = (byte) ipSum;
            pkt[20] = (byte) (srcPort >>> 8);
            pkt[21] = (byte) srcPort;
            pkt[22] = (byte) (dstPort >>> 8);
            pkt[23] = (byte) dstPort;
            pkt[24] = (byte) (udpLen >>> 8);
            pkt[25] = (byte) udpLen;
            System.arraycopy(payload, 0, pkt, 28, payload.length);
            int udpSum = transportChecksum(srcIp, dstIp, 17, pkt, 20, udpLen);
            pkt[26] = (byte) (udpSum >>> 8);
            pkt[27] = (byte) udpSum;
            return pkt;
        }

        private static int ipChecksum(byte[] buf, int off, int len) {
            long sum = 0;
            for (int i = 0; i + 1 < len; i += 2) {
                sum += ((buf[off + i] & 0xff) << 8) | (buf[off + i + 1] & 0xff);
            }
            if ((len & 1) != 0) {
                sum += (buf[off + len - 1] & 0xff) << 8;
            }
            while ((sum >>> 16) != 0) {
                sum = (sum & 0xffffL) + (sum >>> 16);
            }
            return (int) (~sum & 0xffffL);
        }

        private static int transportChecksum(byte[] srcIp, byte[] dstIp, int proto,
                                             byte[] buf, int off, int len) {
            long sum = 0;
            sum += ((srcIp[0] & 0xff) << 8) | (srcIp[1] & 0xff);
            sum += ((srcIp[2] & 0xff) << 8) | (srcIp[3] & 0xff);
            sum += ((dstIp[0] & 0xff) << 8) | (dstIp[1] & 0xff);
            sum += ((dstIp[2] & 0xff) << 8) | (dstIp[3] & 0xff);
            sum += proto & 0xff;
            sum += len & 0xffff;
            for (int i = 0; i + 1 < len; i += 2) {
                sum += ((buf[off + i] & 0xff) << 8) | (buf[off + i + 1] & 0xff);
            }
            if ((len & 1) != 0) {
                sum += (buf[off + len - 1] & 0xff) << 8;
            }
            while ((sum >>> 16) != 0) {
                sum = (sum & 0xffffL) + (sum >>> 16);
            }
            return (int) (~sum & 0xffffL);
        }

        private static long readUint32(byte[] b, int off) {
            return ((long) (b[off] & 0xff) << 24)
                    | ((long) (b[off + 1] & 0xff) << 16)
                    | ((long) (b[off + 2] & 0xff) << 8)
                    | ((long) (b[off + 3] & 0xff));
        }

        private static void putUint32(byte[] b, int off, long v) {
            b[off] = (byte) ((v >>> 24) & 0xffL);
            b[off + 1] = (byte) ((v >>> 16) & 0xffL);
            b[off + 2] = (byte) ((v >>> 8) & 0xffL);
            b[off + 3] = (byte) (v & 0xffL);
        }
    }

    private static int indexOfBytes(byte[] hay, int start, int end, byte[] needle) {
        int limit = end - needle.length;
        outer:
        for (int i = start; i <= limit; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    private static int parseIntOr(String s, int fallback) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static byte[] parseIpv4Bytes(String s) {
        if (s == null) return null;
        String[] p = s.trim().split("\\.");
        if (p.length != 4) return null;
        byte[] out = new byte[4];
        for (int i = 0; i < 4; i++) {
            int v = parseIntOr(p[i], -1);
            if (v < 0 || v > 255) return null;
            out[i] = (byte) v;
        }
        return out;
    }

    private static String formatIpv4(byte[] ip) {
        return (ip[0] & 0xff) + "." + (ip[1] & 0xff) + "." + (ip[2] & 0xff) + "." + (ip[3] & 0xff);
    }

    /**
     * CG40: Extracts the assigned TUN IPv4 strictly from {@code "interface" -> "addresses" -> "v4"}
     * so {@code endpoint.v4} (e.g. {@code "162.159.198.2:0"}) is NEVER mistaken for the client TUN IP.
     */
    static String extractInterfaceIpv4(String json) {
        if (json == null || json.isEmpty()) return null;
        String ifaceObj = extractJsonObject(json, "interface");
        if (ifaceObj != null) {
            String addrsObj = extractJsonObject(ifaceObj, "addresses");
            if (addrsObj != null) {
                String v4 = extractJsonString(addrsObj, "v4");
                if (v4 != null && parseIpv4Bytes(v4) != null) {
                    return v4.trim();
                }
            }
            String directV4 = extractJsonString(ifaceObj, "v4");
            if (directV4 != null && parseIpv4Bytes(directV4) != null) {
                return directV4.trim();
            }
        }
        String addrsTop = extractJsonObject(json, "addresses");
        if (addrsTop != null) {
            String v4 = extractJsonString(addrsTop, "v4");
            if (v4 != null && parseIpv4Bytes(v4) != null) {
                return v4.trim();
            }
        }
        return null;
    }

    static String extractJsonObject(String json, String key) {
        if (json == null || key == null) return null;
        String needle = "\"" + key + "\"";
        int from = 0;
        while (true) {
            int idx = json.indexOf(needle, from);
            if (idx < 0) return null;
            int p = idx + needle.length();
            while (p < json.length() && Character.isWhitespace(json.charAt(p))) p++;
            if (p < json.length() && json.charAt(p) == ':') {
                p++;
                while (p < json.length() && Character.isWhitespace(json.charAt(p))) p++;
                if (p < json.length() && json.charAt(p) == '{') {
                    int start = p;
                    int depth = 0;
                    boolean inStr = false;
                    boolean esc = false;
                    while (p < json.length()) {
                        char ch = json.charAt(p++);
                        if (inStr) {
                            if (esc) {
                                esc = false;
                            } else if (ch == '\\') {
                                esc = true;
                            } else if (ch == '"') {
                                inStr = false;
                            }
                        } else {
                            if (ch == '"') {
                                inStr = true;
                            } else if (ch == '{') {
                                depth++;
                            } else if (ch == '}') {
                                depth--;
                                if (depth == 0) {
                                    return json.substring(start, p);
                                }
                            }
                        }
                    }
                    return null;
                }
            }
            from = idx + needle.length();
        }
    }

    static String extractJsonString(String json, String key) {
        if (json == null || key == null) return null;
        String needle = "\"" + key + "\"";
        int from = 0;
        while (true) {
            int idx = json.indexOf(needle, from);
            if (idx < 0) return null;
            int p = idx + needle.length();
            while (p < json.length() && Character.isWhitespace(json.charAt(p))) p++;
            if (p < json.length() && json.charAt(p) == ':') {
                p++;
                while (p < json.length() && Character.isWhitespace(json.charAt(p))) p++;
                if (p < json.length() && json.charAt(p) == '"') {
                    p++;
                    StringBuilder sb = new StringBuilder();
                    while (p < json.length()) {
                        char ch = json.charAt(p++);
                        if (ch == '\\' && p < json.length()) {
                            char esc = json.charAt(p++);
                            if (esc == 'n') sb.append('\n');
                            else if (esc == 'r') sb.append('\r');
                            else if (esc == 't') sb.append('\t');
                            else sb.append(esc);
                        } else if (ch == '"') {
                            return sb.toString();
                        } else {
                            sb.append(ch);
                        }
                    }
                }
            }
            from = idx + needle.length();
        }
    }

    private static final char[] B64_ENC =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    private static String b64Encode(byte[] data) {
        StringBuilder sb = new StringBuilder(((data.length + 2) / 3) * 4);
        int i = 0;
        while (i < data.length) {
            int b0 = data[i++] & 0xff;
            int b1 = i < data.length ? (data[i++] & 0xff) : -1;
            int b2 = i < data.length ? (data[i++] & 0xff) : -1;
            sb.append(B64_ENC[b0 >>> 2]);
            sb.append(B64_ENC[((b0 & 0x03) << 4) | (b1 >= 0 ? (b1 >>> 4) : 0)]);
            sb.append(b1 >= 0 ? B64_ENC[((b1 & 0x0f) << 2) | (b2 >= 0 ? (b2 >>> 6) : 0)] : '=');
            sb.append(b2 >= 0 ? B64_ENC[b2 & 0x3f] : '=');
        }
        return sb.toString();
    }

    private static byte[] b64Decode(String s) {
        if (s == null || s.isEmpty()) return new byte[0];
        ByteArrayOutputStream out = new ByteArrayOutputStream((s.length() * 3) / 4);
        int acc = 0, bits = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int v;
            if (c >= 'A' && c <= 'Z') v = c - 'A';
            else if (c >= 'a' && c <= 'z') v = c - 'a' + 26;
            else if (c >= '0' && c <= '9') v = c - '0' + 52;
            else if (c == '+') v = 62;
            else if (c == '/') v = 63;
            else if (c == '=') break;
            else continue;
            acc = (acc << 6) | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((acc >>> bits) & 0xff);
            }
        }
        return out.toByteArray();
    }
}
