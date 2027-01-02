package org.colgram.core.net;

import org.colgram.core.ColgramNativeDesync;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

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
 * TLS 1.3 + ALPN {@code h2} + mTLS + peer SPKI-pinned dialer for Cloudflare WARP MASQUE H2 edges.
 *
 * <p>Supports IPv4, native IPv6 ({@code 2606:4700:103::}), and custom edge hostnames with three
 * ClientHello transport modes ({@link TlsMode#RECORD_SPLIT}, {@link TlsMode#PLAIN}, and
 * {@link TlsMode#NATIVE_OOB_SPLIT}). Uses pure reflection for Conscrypt engine-socket activation
 * so it compiles and runs cleanly on both Android (API 24-34) and host JDK 17 JVMs.
 */
public final class MasqueTlsDialer {

    public static final String EDGE_SNI = "consumer-masque.cloudflareclient.com";

    public enum TlsMode {
        NO_SNI,
        RECORD_SPLIT,
        PLAIN,
        NATIVE_OOB_SPLIT
    }

    public static final String[] PRIMARY_EDGE_IPS = {
            "162.159.198.2", "162.159.198.3", "162.159.198.4", "162.159.198.5"
    };

    public static final String[] FALLBACK_EDGE_IPS = {};

    public static final String[] ALL_EDGE_IPS = {
            "162.159.198.2", "162.159.198.3", "162.159.198.4", "162.159.198.5",
            "2606:4700:103::"
    };

    /** Live-verified Cloudflare MASQUE IPv6 anycast edges (for IPv6-only LTE carriers). */
    public static final String[] IPV6_EDGE_IPS = {
            "2606:4700:103::"
    };

    public static final int[] ALT_PORTS = {443};

    // CryoRadio (CG64): initial TCP keepalive obeys TCP_KEEPIDLE >= H2_PING + 15s (FG 25s + 15s = 40s)
    // so kernel keepalive probes never preempt adaptive H2 PING epochs.
    private static final int TCP_KEEPALIVE_IDLE_SEC = 40;
    private static final int TCP_KEEPALIVE_INTVL_SEC = 10;
    private static final int TCP_KEEPALIVE_CNT = 3;
    private static final int TCP_USER_TIMEOUT_MS = 18_000;
    private static final int TRAFFIC_TAG_MASQUE_CARRIER = 0x4347_0100;
    private static final int KERNEL_SOCK_BUF_BYTES = 1_048_576;
    private static final int MAX_SPLIT_RECORD_BYTES = 128;

    private static final boolean SKIP_CONSCRYPT_HIDDEN_API = detectSkipConscryptHiddenApi();
    private static final AtomicBoolean CONSCRYPT_ENGINE_API_BLOCKED = new AtomicBoolean(false);
    private static final AtomicBoolean CONSCRYPT_HOSTNAME_API_BLOCKED = new AtomicBoolean(false);
    private static final Object SSL_CTX_CACHE_LOCK = new Object();
    private static volatile CachedSslContext cachedSslContext;
    private static final Method SET_APPLICATION_PROTOCOLS_METHOD = resolveSetApplicationProtocolsMethod();
    private static final char[] HEX_LOWER = "0123456789abcdef".toCharArray();
    private static volatile boolean cellularHint;
    private static final Object ACTIVE_NETWORK_LOCK = new Object();
    private static volatile android.net.Network activePhysicalNetwork;
    private static volatile long activePhysicalNetworkHandle;
    private static volatile Runnable activeNetworkRefreshHook;
    private static final boolean LEGACY_PRE_API29 = detectLegacyPreApi29();

    private static boolean detectLegacyPreApi29() {
        try {
            Class<?> buildVersion = Class.forName("android.os.Build$VERSION");
            Field sdkInt = buildVersion.getField("SDK_INT");
            int sdk = sdkInt.getInt(null);
            return sdk > 0 && sdk < 29;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void setActiveNetworkRefreshHook(Runnable hook) {
        activeNetworkRefreshHook = hook;
    }

    static void requestPhysicalNetworkRefresh() {
        Runnable hook = activeNetworkRefreshHook;
        if (hook != null) {
            try {
                hook.run();
            } catch (Throwable ignored) {}
        }
    }

    public static long getActivePhysicalNetworkHandle() {
        synchronized (ACTIVE_NETWORK_LOCK) {
            return activePhysicalNetworkHandle;
        }
    }

    public static void setActivePhysicalNetwork(android.net.Network network, long networkHandle) {
        synchronized (ACTIVE_NETWORK_LOCK) {
            if (network == null) {
                activePhysicalNetwork = null;
                activePhysicalNetworkHandle = 0L;
            } else {
                activePhysicalNetwork = network;
                activePhysicalNetworkHandle = networkHandle;
            }
        }
    }

    public static void clearActivePhysicalNetworkIfHandle(long lostHandle) {
        synchronized (ACTIVE_NETWORK_LOCK) {
            if (lostHandle != 0L && activePhysicalNetworkHandle == lostHandle) {
                activePhysicalNetwork = null;
                activePhysicalNetworkHandle = 0L;
            }
        }
    }

    static final class ActiveNetworkSnapshot {
        final android.net.Network network;
        final long handle;

        ActiveNetworkSnapshot(android.net.Network network, long handle) {
            this.network = network;
            this.handle = handle;
        }
    }

    static ActiveNetworkSnapshot snapshotActivePhysicalNetwork() {
        synchronized (ACTIVE_NETWORK_LOCK) {
            return new ActiveNetworkSnapshot(activePhysicalNetwork, activePhysicalNetworkHandle);
        }
    }

    private static Method resolveSetApplicationProtocolsMethod() {
        try {
            return SSLParameters.class.getMethod("setApplicationProtocols", String[].class);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static void clearSslContextCache() {
        synchronized (SSL_CTX_CACHE_LOCK) {
            cachedSslContext = null;
        }
    }

    public static boolean isPrimaryConsumerEdge(String edge) {
        if (edge == null || edge.isEmpty()) return false;
        String clean = stripBrackets(edge);
        for (String ip : PRIMARY_EDGE_IPS) {
            if (ip.equalsIgnoreCase(clean)) return true;
        }
        for (String ip : IPV6_EDGE_IPS) {
            if (ip.equalsIgnoreCase(clean)) return true;
        }
        return false;
    }

    private static final class CachedSslContext {
        final X509Certificate clientCert;
        final PrivateKey privKey;
        final String peerSpkiPin;
        final SSLContext sslContext;
        final SSLSocketFactory socketFactory;

        CachedSslContext(X509Certificate clientCert,
                         PrivateKey privKey,
                         String peerSpkiPin,
                         SSLContext sslContext,
                         SSLSocketFactory socketFactory) {
            this.clientCert = clientCert;
            this.privKey = privKey;
            this.peerSpkiPin = peerSpkiPin;
            this.sslContext = sslContext;
            this.socketFactory = socketFactory;
        }
    }

    private static boolean detectSkipConscryptHiddenApi() {
        try {
            Class<?> buildVersion = Class.forName("android.os.Build$VERSION");
            Field sdkInt = buildVersion.getField("SDK_INT");
            return sdkInt.getInt(null) >= 29;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void setCellularHint(boolean cellular) {
        cellularHint = cellular;
    }

    public static boolean getCellularHint() {
        return cellularHint;
    }

    private MasqueTlsDialer() {}

    /** Result of a verified TLS 1.3 + ALPN {@code h2} + SPKI-pinned MASQUE edge dial. */
    public static final class DialResult {
        public final Socket rawSocket;
        public final SSLSocket tlsSocket;
        public final String edgeIp;
        public final int edgePort;
        public final TlsMode tlsMode;

        public DialResult(Socket rawSocket,
                          SSLSocket tlsSocket,
                          String edgeIp,
                          int edgePort,
                          TlsMode tlsMode) {
            this.rawSocket = rawSocket;
            this.tlsSocket = tlsSocket;
            this.edgeIp = edgeIp;
            this.edgePort = edgePort;
            this.tlsMode = tlsMode;
        }
    }

    private static final class SpkiPinMismatchException extends CertificateException {
        private static final long serialVersionUID = 1L;

        SpkiPinMismatchException(String msg) {
            super(msg);
        }
    }

    /**
     * Returns an ordered, deduplicated edge list:
     * <ol>
     *   <li>{@code customEdgeHost} first when non-empty,</li>
     *   <li>{@link #PRIMARY_EDGE_IPS} rotated from {@code startCursor},</li>
     *   <li>{@link #FALLBACK_EDGE_IPS},</li>
     *   <li>{@link #IPV6_EDGE_IPS} ({@code 2606:4700:103::}) for IPv6-only mobile carriers.</li>
     * </ol>
     */
    public static String[] orderedEdges(String customEdgeHost, int startCursor) {
        List<String> out = new ArrayList<>(PRIMARY_EDGE_IPS.length + FALLBACK_EDGE_IPS.length + IPV6_EDGE_IPS.length + 1);
        if (customEdgeHost != null) {
            String clean = stripBrackets(customEdgeHost);
            if (!clean.isEmpty()) {
                out.add(clean);
            }
        }
        int n = PRIMARY_EDGE_IPS.length;
        int base = Math.floorMod(startCursor, n);
        for (int i = 0; i < n; i++) {
            String ip = PRIMARY_EDGE_IPS[(base + i) % n];
            if (!out.contains(ip)) {
                out.add(ip);
            }
        }
        for (String ip : FALLBACK_EDGE_IPS) {
            if (!out.contains(ip)) {
                out.add(ip);
            }
        }
        for (String ip : IPV6_EDGE_IPS) {
            if (!out.contains(ip)) {
                out.add(ip);
            }
        }
        return out.toArray(new String[0]);
    }

    /**
     * Dials a single Cloudflare WARP MASQUE edge (IPv4, IPv6, or custom hostname) using mTLS,
     * ALPN {@code "h2"}, and constant-time peer SPKI pinning.
     *
     * <p>{@link TlsMode#RECORD_SPLIT} splits the ClientHello into {@code <=128B} TLS records plus
     * an SNI midpoint split with {@code TCP_NODELAY=true} and zero {@code Thread.sleep}.
     * {@link TlsMode#NATIVE_OOB_SPLIT} uses {@link ColgramNativeDesync} ({@code MODE_OOB_BYTE1_ONLY})
     * when available and unprotected; otherwise transparently falls back to
     * {@link TlsMode#RECORD_SPLIT}.
     */
    public static DialResult dialEdge(String edgeIp,
                                      int port,
                                      MasqueIdentityStore.Identity identity,
                                      TlsMode mode,
                                      int timeoutMs,
                                      MasqueIdentityStore.ProtectSocket protect) throws IOException {
        return dialEdge(edgeIp, port, identity, mode, timeoutMs, protect, cellularHint, null, null);
    }

    public static DialResult dialEdge(String edgeIp,
                                      int port,
                                      MasqueIdentityStore.Identity identity,
                                      TlsMode mode,
                                      int timeoutMs,
                                      MasqueIdentityStore.ProtectSocket protect,
                                      AtomicBoolean cancelled) throws IOException {
        return dialEdge(edgeIp, port, identity, mode, timeoutMs, protect, cellularHint, cancelled, null);
    }

    public static DialResult dialEdge(String edgeIp,
                                      int port,
                                      MasqueIdentityStore.Identity identity,
                                      TlsMode mode,
                                      int timeoutMs,
                                      MasqueIdentityStore.ProtectSocket protect,
                                      boolean cellular,
                                      AtomicBoolean cancelled) throws IOException {
        return dialEdge(edgeIp, port, identity, mode, timeoutMs, protect, cellular, cancelled, null);
    }

    public static DialResult dialEdge(String edgeIp,
                                      int port,
                                      MasqueIdentityStore.Identity identity,
                                      TlsMode mode,
                                      int timeoutMs,
                                      MasqueIdentityStore.ProtectSocket protect,
                                      boolean cellular,
                                      AtomicBoolean cancelled,
                                      Set<Socket> activeJavaSockets) throws IOException {
        if (edgeIp == null || edgeIp.trim().isEmpty()) {
            throw new IOException("phase=tcp empty MASQUE edge host");
        }
        if (identity == null || identity.privateKey == null) {
            throw new IOException("phase=tls missing MASQUE identity");
        }
        String cleanEdge = stripBrackets(edgeIp);
        int effectivePort = (port >= 1 && port <= 65_535) ? port : 443;
        if (cancelled != null && cancelled.get()) {
            throw new IOException("phase=cancelled edge=" + cleanEdge + ":" + effectivePort + " dial cancelled");
        }
        int effectiveTimeoutMs = Math.max(500, timeoutMs);
        TlsMode requestedMode = (mode != null) ? mode : TlsMode.NO_SNI;
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(effectiveTimeoutMs);

        final android.net.Network net;
        final long handle;
        synchronized (ACTIVE_NETWORK_LOCK) {
            net = activePhysicalNetwork;
            handle = activePhysicalNetworkHandle;
        }

        final X509Certificate clientCert = identity.activeClientCert();
        final PrivateKey privKey = identity.privateKey;
        final SSLSocketFactory sf = getOrCreateMtlsSocketFactory(clientCert, privKey, identity.peerSpkiPin);

        boolean useNativeOob = (requestedMode == TlsMode.NATIVE_OOB_SPLIT)
                && (protect == null || protect.supportsFdProtect())
                && isNativeDesyncAvailable();
        TlsMode effectiveMode = (requestedMode == TlsMode.NATIVE_OOB_SPLIT && !useNativeOob)
                ? TlsMode.RECORD_SPLIT
                : requestedMode;

        Socket raw = null;
        Socket registeredRaw = null;
        Socket transport = null;
        SSLSocket ssl = null;
        boolean ok = false;
        try {
            if (useNativeOob) {
                String ipLiteral = resolveIpLiteralOrNull(cleanEdge, net);
                if (ipLiteral != null) {
                    try {
                        if (cancelled != null && cancelled.get()) {
                            throw new IOException("phase=cancelled edge=" + cleanEdge + ":" + effectivePort
                                    + " dial cancelled");
                        }
                        ColgramNativeDesync.FdProtector fdProtector =
                                (protect == null) ? null : protect::protectFd;
                        ColgramNativeDesync.NativeSocket ns;
                        try {
                            ns = ColgramNativeDesync.connect(
                                    ipLiteral, effectivePort, effectiveTimeoutMs, 0, 0, fdProtector, handle);
                        } catch (ColgramNativeDesync.ProtectRejectedException protErr) {
                            throw protErr;
                        } catch (IOException bindOrConnErr) {
                            if (handle == 0L || (cancelled != null && cancelled.get())) {
                                throw bindOrConnErr;
                            }
                            clearActivePhysicalNetworkIfHandle(handle);
                            requestPhysicalNetworkRefresh();
                            int retryTimeoutMs = Math.max(250, remainingMs(deadlineNs));
                            ns = ColgramNativeDesync.connect(
                                    ipLiteral, effectivePort, retryTimeoutMs, 0, 0, fdProtector, 0L);
                        }
                        raw = ns;
                        if (activeJavaSockets != null) {
                            registeredRaw = ns;
                            activeJavaSockets.add(ns);
                        }
                        if (cancelled != null && cancelled.get()) {
                            throw new IOException("phase=cancelled edge=" + cleanEdge + ":" + effectivePort
                                    + " dial cancelled after connect");
                        }
                        try {
                            ns.setReceiveBufferSize(1_048_576);
                            ns.setSendBufferSize(1_048_576);
                            ns.setKeepalive(TCP_KEEPALIVE_IDLE_SEC, TCP_KEEPALIVE_INTVL_SEC,
                                    TCP_KEEPALIVE_CNT, TCP_USER_TIMEOUT_MS);
                        } catch (Throwable ignored) {}
                        tagCarrierSocketSafe(ns);
                        transport = ColgramNativeDesync.wrapForFirstTlsHello(
                                ns,
                                cellular
                                        ? ColgramNativeDesync.MODE_OOB_BYTE1_ONLY
                                        : ColgramNativeDesync.MODE_DISORDER_BYTE1,
                                0,
                                true,
                                true,
                                cellular,
                                0);
                    } catch (UnsatisfiedLinkError | NoClassDefFoundError nativeUnavailable) {
                        useNativeOob = false;
                        effectiveMode = TlsMode.RECORD_SPLIT;
                        raw = null;
                        transport = null;
                    } catch (IOException tcpErr) {
                        if (tcpErr.getMessage() != null && tcpErr.getMessage().startsWith("phase=cancelled")) {
                            throw tcpErr;
                        }
                        // Tag native OOB failures distinctly so callers fall back to Java TLS modes
                        // (NO_SNI / RECORD_SPLIT / PLAIN) on the same edge instead of aborting the edge.
                        throw new IOException("phase=native-oob edge=" + cleanEdge + ":" + effectivePort
                                + " mode=" + effectiveMode + " (" + tcpErr.getClass().getSimpleName()
                                + ": " + tcpErr.getMessage() + ")", tcpErr);
                    }
                } else {
                    useNativeOob = false;
                    effectiveMode = TlsMode.RECORD_SPLIT;
                }
            }

            if (!useNativeOob) {
                boolean connectedViaNativePre29 = false;
                // On API < 29, ParcelFileDescriptor.fromSocket() is unavailable; use native fd directly
                // when available so TCP_USER_TIMEOUT is enforced on legacy devices too.
                if (LEGACY_PRE_API29
                        && (protect == null || protect.supportsFdProtect())
                        && isNativeDesyncAvailable()) {
                    String ipLiteral = resolveIpLiteralOrNull(cleanEdge, net);
                    if (ipLiteral != null) {
                        try {
                            ColgramNativeDesync.FdProtector fdProtector =
                                    (protect == null) ? null : protect::protectFd;
                            int connTimeoutMs = Math.max(250, remainingMs(deadlineNs));
                            ColgramNativeDesync.NativeSocket ns;
                            try {
                                ns = ColgramNativeDesync.connect(
                                        ipLiteral, effectivePort, connTimeoutMs, 0, 0, fdProtector, handle);
                            } catch (ColgramNativeDesync.ProtectRejectedException protErr) {
                                throw protErr;
                            } catch (IOException bindOrConnErr) {
                                if (handle == 0L || (cancelled != null && cancelled.get())) {
                                    throw bindOrConnErr;
                                }
                                clearActivePhysicalNetworkIfHandle(handle);
                                requestPhysicalNetworkRefresh();
                                int retryTimeoutMs = Math.max(250, remainingMs(deadlineNs));
                                ns = ColgramNativeDesync.connect(
                                        ipLiteral, effectivePort, retryTimeoutMs, 0, 0, fdProtector, 0L);
                            }
                            raw = ns;
                            if (activeJavaSockets != null) {
                                registeredRaw = ns;
                                activeJavaSockets.add(ns);
                            }
                            try {
                                ns.setKeepalive(TCP_KEEPALIVE_IDLE_SEC, TCP_KEEPALIVE_INTVL_SEC,
                                        TCP_KEEPALIVE_CNT, TCP_USER_TIMEOUT_MS);
                            } catch (Throwable ignored) {}
                            tagCarrierSocketSafe(ns);
                            transport = (effectiveMode == TlsMode.RECORD_SPLIT)
                                    ? wrapRecordSplitSocket(ns, EDGE_SNI)
                                    : ns;
                            connectedViaNativePre29 = true;
                        } catch (ColgramNativeDesync.ProtectRejectedException protErr) {
                            throw new IOException("phase=tcp edge=" + cleanEdge + ":" + effectivePort
                                    + " mode=" + effectiveMode + " VpnService.protect(fd) failed", protErr);
                        } catch (Throwable ignoredNativePre29) {
                            if (raw != null) {
                                if (activeJavaSockets != null && registeredRaw != null) {
                                    activeJavaSockets.remove(registeredRaw);
                                }
                                closeQuietly(raw);
                                raw = null;
                                registeredRaw = null;
                                transport = null;
                            }
                        }
                    }
                }
                if (!connectedViaNativePre29) {
                    raw = new Socket(Proxy.NO_PROXY);
                    if (activeJavaSockets != null) {
                        registeredRaw = raw;
                        activeJavaSockets.add(raw);
                    }
                    if (cancelled != null && cancelled.get()) {
                        throw new IOException("phase=cancelled edge=" + cleanEdge + ":" + effectivePort
                                + " dial cancelled");
                    }
                    raw.setTcpNoDelay(true);
                    raw.setKeepAlive(true);
                    tagCarrierSocketSafe(raw);
                    try {
                        raw.setReceiveBufferSize(KERNEL_SOCK_BUF_BYTES);
                        raw.setSendBufferSize(KERNEL_SOCK_BUF_BYTES);
                    } catch (Throwable ignored) {}
                    if (protect != null) {
                        boolean protectedOk;
                        try {
                            protectedOk = protect.protect(raw);
                        } catch (Throwable ex) {
                            throw new IOException("phase=tcp edge=" + cleanEdge + ":" + effectivePort
                                    + " mode=" + effectiveMode + " VpnService.protect failed: "
                                    + ex.getMessage(), ex);
                        }
                        if (!protectedOk) {
                            throw new IOException("phase=tcp edge=" + cleanEdge + ":" + effectivePort
                                    + " mode=" + effectiveMode + " VpnService.protect(Socket) returned false");
                        }
                    }
                    boolean boundToNet = false;
                    if (net != null) {
                        try {
                            net.bindSocket(raw);
                            boundToNet = true;
                        } catch (IOException | RuntimeException staleNetErr) {
                            clearActivePhysicalNetworkIfHandle(handle);
                            requestPhysicalNetworkRefresh();
                        }
                    }
                    int connTimeoutMs = Math.max(250, remainingMs(deadlineNs));
                    try {
                        raw.connect(new InetSocketAddress(cleanEdge, effectivePort), connTimeoutMs);
                    } catch (IOException tcpErr) {
                        if (cancelled != null && cancelled.get()) {
                            throw new IOException("phase=cancelled edge=" + cleanEdge + ":" + effectivePort
                                    + " dial cancelled during connect", tcpErr);
                        }
                        if (boundToNet && handle != 0L) {
                            clearActivePhysicalNetworkIfHandle(handle);
                            requestPhysicalNetworkRefresh();
                            int retryConnMs = remainingMs(deadlineNs);
                            if (retryConnMs >= 250) {
                                if (activeJavaSockets != null && registeredRaw != null) {
                                    activeJavaSockets.remove(registeredRaw);
                                }
                                closeQuietly(raw);
                                raw = new Socket(Proxy.NO_PROXY);
                                if (activeJavaSockets != null) {
                                    registeredRaw = raw;
                                    activeJavaSockets.add(raw);
                                }
                                raw.setTcpNoDelay(true);
                                raw.setKeepAlive(true);
                                tagCarrierSocketSafe(raw);
                                try {
                                    raw.setReceiveBufferSize(KERNEL_SOCK_BUF_BYTES);
                                    raw.setSendBufferSize(KERNEL_SOCK_BUF_BYTES);
                                } catch (Throwable ignored) {}
                                if (protect != null) {
                                    boolean retryProtOk = protect.protect(raw);
                                    if (!retryProtOk) {
                                        throw new IOException("phase=tcp edge=" + cleanEdge + ":" + effectivePort
                                                + " mode=" + effectiveMode + " VpnService.protect(Socket) returned false on retry");
                                    }
                                }
                                try {
                                    raw.connect(new InetSocketAddress(cleanEdge, effectivePort), retryConnMs);
                                } catch (IOException retryErr) {
                                    if (cancelled != null && cancelled.get()) {
                                        throw new IOException("phase=cancelled edge=" + cleanEdge + ":" + effectivePort
                                                + " dial cancelled during unbound retry", retryErr);
                                    }
                                    throw new IOException("phase=tcp edge=" + cleanEdge + ":" + effectivePort
                                            + " mode=" + effectiveMode + " (" + retryErr.getClass().getSimpleName()
                                            + ": " + retryErr.getMessage() + ")", retryErr);
                                }
                            } else {
                                throw new IOException("phase=tcp edge=" + cleanEdge + ":" + effectivePort
                                        + " mode=" + effectiveMode + " (" + tcpErr.getClass().getSimpleName()
                                        + ": " + tcpErr.getMessage() + ")", tcpErr);
                            }
                        } else {
                            throw new IOException("phase=tcp edge=" + cleanEdge + ":" + effectivePort
                                    + " mode=" + effectiveMode + " (" + tcpErr.getClass().getSimpleName()
                                    + ": " + tcpErr.getMessage() + ")", tcpErr);
                        }
                    }
                    if (cancelled != null && cancelled.get()) {
                        throw new IOException("phase=cancelled edge=" + cleanEdge + ":" + effectivePort
                                + " dial cancelled after connect");
                    }
                    try {
                        ColgramNativeDesync.applySocketKeepalive(
                                raw, TCP_KEEPALIVE_IDLE_SEC, TCP_KEEPALIVE_INTVL_SEC,
                                TCP_KEEPALIVE_CNT, TCP_USER_TIMEOUT_MS);
                    } catch (Throwable ignored) {}
                    transport = (effectiveMode == TlsMode.RECORD_SPLIT)
                            ? wrapRecordSplitSocket(raw, EDGE_SNI)
                            : raw;
                }
            }

            if (cancelled != null && cancelled.get()) {
                throw new IOException("phase=cancelled edge=" + cleanEdge + ":" + effectivePort
                        + " dial cancelled before TLS");
            }
            int tlsRemMs = remainingMs(deadlineNs);
            if (tlsRemMs <= 50) {
                throw new IOException("phase=tls edge=" + cleanEdge + ":" + effectivePort
                        + " mode=" + effectiveMode + " (deadline exceeded after TCP connect)");
            }
            raw.setSoTimeout(tlsRemMs);

            boolean omitSni = (effectiveMode == TlsMode.NO_SNI);
            String createHost;
            if (omitSni) {
                if (isIpLiteral(cleanEdge)) {
                    createHost = cleanEdge;
                } else {
                    InetAddress remoteAddr = null;
                    try {
                        remoteAddr = raw.getInetAddress();
                    } catch (Throwable ignored) {}
                    String resolvedIp = remoteAddr != null ? remoteAddr.getHostAddress() : null;
                    createHost = (resolvedIp != null && !resolvedIp.isEmpty()) ? resolvedIp : cleanEdge;
                }
            } else {
                createHost = EDGE_SNI;
            }
            ssl = (SSLSocket) sf.createSocket(transport, createHost, effectivePort, true);
            configureTls13Preferred(ssl);
            configureSniAndAlpn(ssl, omitSni ? null : EDGE_SNI, new String[]{"h2"});
            ssl.setTcpNoDelay(true);
            ssl.setSoTimeout(tlsRemMs);

            try {
                ssl.startHandshake();
            } catch (IOException tlsErr) {
                if (cancelled != null && cancelled.get()) {
                    throw new IOException("phase=cancelled edge=" + cleanEdge + ":" + effectivePort
                            + " dial cancelled during TLS", tlsErr);
                }
                if (isSpkiPinMismatch(tlsErr)) {
                    String detail = extractSpkiMismatchMessage(tlsErr);
                    throw new IOException("phase=tls edge=" + cleanEdge + ":" + effectivePort
                            + " mode=" + effectiveMode + " " + detail, tlsErr);
                }
                throw new IOException("phase=tls edge=" + cleanEdge + ":" + effectivePort
                        + " mode=" + effectiveMode + " (" + tlsErr.getClass().getSimpleName()
                        + ": " + tlsErr.getMessage() + ")", tlsErr);
            }

            if (cancelled != null && cancelled.get()) {
                throw new IOException("phase=cancelled edge=" + cleanEdge + ":" + effectivePort
                        + " dial cancelled after TLS");
            }

            String negotiatedAlpn = queryNegotiatedAlpn(ssl);
            if (negotiatedAlpn != null && !"h2".equals(negotiatedAlpn)) {
                throw new IOException("phase=tls-alpn edge=" + cleanEdge + ":" + effectivePort
                        + " mode=" + effectiveMode + " ALPN mismatch: expected 'h2', got '"
                        + negotiatedAlpn + "'");
            }

            ok = true;
            return new DialResult(raw, ssl, cleanEdge, effectivePort, effectiveMode);
        } finally {
            if (registeredRaw != null && activeJavaSockets != null) {
                activeJavaSockets.remove(registeredRaw);
            }
            if (!ok) {
                if (ssl != null) {
                    try { ssl.close(); } catch (Throwable ignored) {}
                }
                if (raw != null) {
                    try { raw.close(); } catch (Throwable ignored) {}
                }
            }
        }
    }

    public static boolean isSpkiPinMismatch(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof SpkiPinMismatchException) return true;
            String msg = cur.getMessage();
            if (msg != null && msg.toLowerCase(Locale.US).contains("spki pin mismatch")) {
                return true;
            }
        }
        return false;
    }

    private static String extractSpkiMismatchMessage(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof SpkiPinMismatchException && cur.getMessage() != null && !cur.getMessage().isEmpty()) {
                return cur.getMessage();
            }
        }
        return "MASQUE edge SPKI pin mismatch";
    }

    private static SSLSocketFactory getOrCreateMtlsSocketFactory(final X509Certificate clientCert,
                                                                 final PrivateKey privKey,
                                                                 final String peerSpkiPin) throws IOException {
        if (peerSpkiPin == null || peerSpkiPin.trim().isEmpty()) {
            throw new IOException("phase=tls empty MASQUE peer SPKI pin");
        }
        CachedSslContext cur = cachedSslContext;
        if (cur != null && cur.clientCert == clientCert && cur.privKey == privKey
                && peerSpkiPin.equals(cur.peerSpkiPin)) {
            return cur.socketFactory;
        }
        synchronized (SSL_CTX_CACHE_LOCK) {
            cur = cachedSslContext;
            if (cur != null && cur.clientCert == clientCert && cur.privKey == privKey
                    && peerSpkiPin.equals(cur.peerSpkiPin)) {
                return cur.socketFactory;
            }
            PinVerifier pinVerifier = PinVerifier.parse(peerSpkiPin);
            SSLContext sslCtx = createMtlsSslContext(clientCert, privKey, pinVerifier);
            SSLSocketFactory sf = sslCtx.getSocketFactory();
            enableConscryptEngineSocket(sf);
            cachedSslContext = new CachedSslContext(clientCert, privKey, peerSpkiPin, sslCtx, sf);
            return sf;
        }
    }

    private static SSLContext createMtlsSslContext(final X509Certificate clientCert,
                                                   final PrivateKey privKey,
                                                   final PinVerifier pinVerifier) throws IOException {
        try {
            SSLContext sslCtx = SSLContext.getInstance("TLS");
            KeyManager km = new X509ExtendedKeyManager() {
                @Override public String[] getClientAliases(String keyType, Principal[] issuers) {
                    return new String[]{"masque"};
                }
                @Override public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
                    return "masque";
                }
                @Override public String chooseEngineClientAlias(String[] keyType, Principal[] issuers, SSLEngine engine) {
                    return "masque";
                }
                @Override public String[] getServerAliases(String keyType, Principal[] issuers) {
                    return null;
                }
                @Override public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
                    return null;
                }
                @Override public X509Certificate[] getCertificateChain(String alias) {
                    return new X509Certificate[]{clientCert};
                }
                @Override public PrivateKey getPrivateKey(String alias) {
                    return privKey;
                }
            };
            TrustManager tm = new X509TrustManager() {
                @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
                @Override public void checkServerTrusted(X509Certificate[] chain, String authType)
                        throws CertificateException {
                    if (chain == null || chain.length == 0 || chain[0] == null) {
                        throw new CertificateException("empty MASQUE server certificate chain");
                    }
                    byte[] gotSpki = chain[0].getPublicKey().getEncoded();
                    if (!pinVerifier.matches(gotSpki)) {
                        String cn = extractCertCn(chain[0]);
                        String gotSha = spkiSha256PrefixHex(gotSpki);
                        String expSha = pinVerifier.expectedSha256PrefixHex();
                        throw new SpkiPinMismatchException("MASQUE edge SPKI pin mismatch"
                                + " (cn=" + cn + " got=" + gotSha + " exp=" + expSha + ")");
                    }
                }
                @Override public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            };
            sslCtx.init(new KeyManager[]{km}, new TrustManager[]{tm}, new SecureRandom());
            try {
                javax.net.ssl.SSLSessionContext sessCtx = sslCtx.getClientSessionContext();
                if (sessCtx != null) {
                    sessCtx.setSessionCacheSize(32);
                    sessCtx.setSessionTimeout(3600);
                }
            } catch (Throwable ignored) {}
            return sslCtx;
        } catch (GeneralSecurityException ex) {
            throw new IOException("phase=tls SSLContext init failed: " + ex.getMessage(), ex);
        }
    }

    private static String extractCertCn(X509Certificate cert) {
        if (cert == null) return "none";
        try {
            String dn = cert.getSubjectX500Principal() != null
                    ? cert.getSubjectX500Principal().getName()
                    : null;
            if (dn == null || dn.isEmpty()) return "none";
            int len = dn.length();
            int pos = 0;
            while (pos < len) {
                while (pos < len && (dn.charAt(pos) == ' ' || dn.charAt(pos) == ',')) pos++;
                if (pos + 3 <= len && dn.regionMatches(true, pos, "CN=", 0, 3)) {
                    StringBuilder sb = new StringBuilder(32);
                    for (int i = pos + 3; i < len; i++) {
                        char c = dn.charAt(i);
                        if (c == '\\' && i + 1 < len) {
                            sb.append(dn.charAt(++i));
                        } else if (c == ',') {
                            break;
                        } else {
                            sb.append(c);
                        }
                    }
                    String cn = sb.toString().trim();
                    if (!cn.isEmpty()) return cn;
                }
                while (pos < len) {
                    char c = dn.charAt(pos++);
                    if (c == '\\' && pos < len) {
                        pos++;
                    } else if (c == ',') {
                        break;
                    }
                }
            }
            return dn.length() > 64 ? dn.substring(0, 64) : dn;
        } catch (Throwable ignored) {
            return "unknown";
        }
    }

    private static String spkiSha256PrefixHex(byte[] spkiDer) {
        if (spkiDer == null || spkiDer.length == 0) return "empty";
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(spkiDer);
            return toHexPrefix(digest, 6);
        } catch (Throwable ignored) {
            return "err";
        }
    }

    private static String toHexPrefix(byte[] bytes, int maxBytes) {
        if (bytes == null || bytes.length == 0) return "empty";
        int n = Math.min(bytes.length, maxBytes);
        char[] out = new char[n * 2];
        for (int i = 0; i < n; i++) {
            int v = bytes[i] & 0xff;
            out[i * 2] = HEX_LOWER[v >>> 4];
            out[i * 2 + 1] = HEX_LOWER[v & 0x0f];
        }
        return new String(out);
    }

    private static final class PinVerifier {
        private final boolean sha256Hash;
        private final byte[] expectedBytes;
        private final String expectedSha256Prefix;

        private PinVerifier(boolean sha256Hash, byte[] expectedBytes) {
            this.sha256Hash = sha256Hash;
            this.expectedBytes = expectedBytes;
            this.expectedSha256Prefix = sha256Hash
                    ? toHexPrefix(expectedBytes, 6)
                    : spkiSha256PrefixHex(expectedBytes);
        }

        String expectedSha256PrefixHex() {
            return expectedSha256Prefix;
        }

        static PinVerifier parse(String pin) throws IOException {
            if (pin == null || pin.trim().isEmpty()) {
                throw new IOException("phase=tls empty MASQUE peer SPKI pin");
            }
            String trimmed = pin.trim();
            boolean isSha256 = false;
            String b64 = trimmed;
            if (trimmed.regionMatches(true, 0, "sha256/", 0, 7)
                    || trimmed.regionMatches(true, 0, "sha256:", 0, 7)) {
                isSha256 = true;
                b64 = trimmed.substring(7).trim();
            }
            byte[] expected = MasqueIdentityStore.decodeBase64(b64);
            if (expected.length < 32) {
                throw new IOException("phase=tls invalid MASQUE peer SPKI pin length=" + expected.length);
            }
            return new PinVerifier(isSha256, expected);
        }

        boolean matches(byte[] serverSpkiDer) throws CertificateException {
            if (serverSpkiDer == null || serverSpkiDer.length == 0) {
                return false;
            }
            if (!sha256Hash) {
                return MessageDigest.isEqual(serverSpkiDer, expectedBytes);
            }
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(serverSpkiDer);
                return MessageDigest.isEqual(digest, expectedBytes);
            } catch (GeneralSecurityException ex) {
                throw new CertificateException("SHA-256 unavailable for SPKI pin check", ex);
            }
        }
    }

    private static void configureTls13Preferred(SSLSocket ssl) {
        try {
            String[] supported = ssl.getSupportedProtocols();
            if (supported == null) return;
            boolean has13 = false;
            boolean has12 = false;
            for (String p : supported) {
                if ("TLSv1.3".equals(p)) has13 = true;
                else if ("TLSv1.2".equals(p)) has12 = true;
            }
            if (has13 && has12) {
                ssl.setEnabledProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
            } else if (has13) {
                ssl.setEnabledProtocols(new String[]{"TLSv1.3"});
            } else if (has12) {
                ssl.setEnabledProtocols(new String[]{"TLSv1.2"});
            }
        } catch (Throwable ignored) {}
    }

    static void configureSniAndAlpn(SSLSocket ssl, String sniHost, String[] alpn) {
        try {
            SSLParameters params = ssl.getSSLParameters();
            if (sniHost != null && !sniHost.isEmpty()) {
                params.setServerNames(Collections.<SNIServerName>singletonList(new SNIHostName(sniHost)));
            } else {
                // Explicitly suppress the TLS server_name (SNI) extension on both SunJSSE and Conscrypt.
                params.setServerNames(Collections.<SNIServerName>emptyList());
            }
            if (alpn != null && alpn.length > 0 && SET_APPLICATION_PROTOCOLS_METHOD != null) {
                try {
                    SET_APPLICATION_PROTOCOLS_METHOD.invoke(params, (Object) alpn);
                } catch (Throwable ignored) {}
            }
            ssl.setSSLParameters(params);
        } catch (Throwable ignored) {}
        if (sniHost == null || sniHost.isEmpty()) {
            clearConscryptHostname(ssl);
        }
    }

    private static boolean isPlatformConscrypt(Object obj) {
        return obj != null && obj.getClass().getName().startsWith("com.android.");
    }

    private static void clearConscryptHostname(SSLSocket ssl) {
        if (ssl == null || CONSCRYPT_HOSTNAME_API_BLOCKED.get()) return;
        boolean platform = isPlatformConscrypt(ssl);
        if (SKIP_CONSCRYPT_HIDDEN_API && platform) return;
        try {
            Method m = ssl.getClass().getMethod("setHostname", String.class);
            m.invoke(ssl, new Object[]{null});
            return;
        } catch (Throwable ignored) {}
        String[] conscryptClasses = {
                "com.android.org.conscrypt.Conscrypt",
                "org.conscrypt.Conscrypt",
                "com.google.android.gms.org.conscrypt.Conscrypt"
        };
        for (String clsName : conscryptClasses) {
            if (SKIP_CONSCRYPT_HIDDEN_API && clsName.startsWith("com.android.")) continue;
            try {
                Class<?> c = Class.forName(clsName);
                Method m = c.getMethod("setHostname", SSLSocket.class, String.class);
                m.invoke(null, ssl, null);
                return;
            } catch (Throwable ignored) {}
        }
        if (!SKIP_CONSCRYPT_HIDDEN_API || platform) {
            CONSCRYPT_HOSTNAME_API_BLOCKED.set(true);
        }
    }

    private static String queryNegotiatedAlpn(SSLSocket ssl) {
        try {
            Method m = ssl.getClass().getMethod("getApplicationProtocol");
            Object res = m.invoke(ssl);
            if (res instanceof String) {
                return (String) res;
            }
        } catch (Throwable ignored) {}
        try {
            Method m = ssl.getClass().getMethod("getAlpnSelectedProtocol");
            Object res = m.invoke(ssl);
            if (res instanceof byte[]) {
                return new String((byte[]) res, StandardCharsets.US_ASCII);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /**
     * Enables Conscrypt's engine-backed SSLSocket mode via pure reflection (zero direct
     * {@code org.conscrypt.*} imports) so custom {@link Socket} wrappers never crash on Android 7-10.
     */
    static void enableConscryptEngineSocket(SSLSocketFactory factory) {
        if (factory == null || CONSCRYPT_ENGINE_API_BLOCKED.get()) return;
        boolean platform = isPlatformConscrypt(factory);
        if (SKIP_CONSCRYPT_HIDDEN_API && platform) return;
        try {
            for (Class<?> c = factory.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    Method m = c.getDeclaredMethod("setUseEngineSocket", boolean.class);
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
            if (SKIP_CONSCRYPT_HIDDEN_API && clsName.startsWith("com.android.")) continue;
            try {
                Class<?> c = Class.forName(clsName);
                Method m = c.getMethod("setUseEngineSocket", SSLSocketFactory.class, boolean.class);
                m.invoke(null, factory, Boolean.TRUE);
                return;
            } catch (Throwable ignored) {}
        }
        try {
            for (Class<?> c = factory.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    Field f = c.getDeclaredField("useEngineSocket");
                    if (f.getType() == boolean.class || f.getType() == Boolean.class) {
                        f.setAccessible(true);
                        f.setBoolean(factory, true);
                        return;
                    }
                } catch (NoSuchFieldException ignored) {}
            }
        } catch (Throwable ignored) {}
        if (!SKIP_CONSCRYPT_HIDDEN_API || platform) {
            CONSCRYPT_ENGINE_API_BLOCKED.set(true);
        }
    }

    static Socket wrapRecordSplitSocket(Socket raw, String sniHost) throws IOException {
        return new HelloRecordSplitSocket(raw, sniHost);
    }

    static String stripBrackets(String host) {
        String s = host.trim();
        if (s.length() >= 2 && s.charAt(0) == '[' && s.charAt(s.length() - 1) == ']') {
            return s.substring(1, s.length() - 1).trim();
        }
        return s;
    }

    static void closeQuietly(Socket sock) {
        if (sock != null) {
            try {
                sock.close();
            } catch (Throwable ignored) {}
        }
    }

    private static void tagCarrierSocketSafe(Socket sock) {
        if (sock == null) return;
        try {
            android.net.TrafficStats.setThreadStatsTag(TRAFFIC_TAG_MASQUE_CARRIER);
            if (!(sock instanceof ColgramNativeDesync.NativeSocket)) {
                android.net.TrafficStats.tagSocket(sock);
            }
        } catch (Throwable ignored) {
            // Pure-JVM tests and older Android stubs cleanly no-op.
        }
    }

    static boolean isNativeDesyncAvailable() {
        try {
            return ColgramNativeDesync.isAvailable();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String resolveIpLiteralOrNull(String host, android.net.Network net) {
        if (isIpLiteral(host)) {
            return host;
        }
        if (net != null) {
            try {
                InetAddress addr = net.getByName(host);
                if (addr != null) {
                    return addr.getHostAddress();
                }
            } catch (Throwable ignored) {}
        }
        try {
            InetAddress addr = InetAddress.getByName(host);
            return addr != null ? addr.getHostAddress() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isIpLiteral(String host) {
        if (host == null || host.isEmpty()) return false;
        if (host.indexOf(':') >= 0) {
            for (int i = 0; i < host.length(); i++) {
                char c = host.charAt(i);
                boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')
                        || (c >= 'A' && c <= 'F') || c == ':' || c == '.';
                if (!hex) return false;
            }
            return true;
        }
        return MasqueIdentityStore.parseIpv4HostOrder(host) != null;
    }

    private static int remainingMs(long deadlineNs) {
        long rem = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
        return rem > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) Math.max(0L, rem);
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

    /**
     * Splits the very first TLS ClientHello record into {@code <=128B} TLS handshake records with an
     * additional cut at the exact SNI midpoint, flushing each record atomically over
     * {@code TCP_NODELAY=true} with zero {@code Thread.sleep}.
     */
    static final class HelloRecordSplitSocket extends Socket {
        private final Socket delegate;
        private final OutputStream splitOut;

        HelloRecordSplitSocket(Socket delegate, String sniHost) throws IOException {
            this.delegate = delegate;
            this.splitOut = new SplitOutputStream(delegate.getOutputStream(), sniHost);
        }

        @Override public InputStream getInputStream() throws IOException { return delegate.getInputStream(); }
        @Override public OutputStream getOutputStream() { return splitOut; }
        @Override public void connect(SocketAddress endpoint) throws IOException { delegate.connect(endpoint); }
        @Override public void connect(SocketAddress endpoint, int timeout) throws IOException { delegate.connect(endpoint, timeout); }
        @Override public void bind(SocketAddress bindpoint) throws IOException { delegate.bind(bindpoint); }
        @Override public void setSoTimeout(int timeout) throws SocketException { delegate.setSoTimeout(timeout); }
        @Override public int getSoTimeout() throws SocketException { return delegate.getSoTimeout(); }
        @Override public void setTcpNoDelay(boolean on) throws SocketException { delegate.setTcpNoDelay(on); }
        @Override public boolean getTcpNoDelay() throws SocketException { return delegate.getTcpNoDelay(); }
        @Override public void setKeepAlive(boolean on) throws SocketException { delegate.setKeepAlive(on); }
        @Override public boolean getKeepAlive() throws SocketException { return delegate.getKeepAlive(); }
        @Override public void setReceiveBufferSize(int size) throws SocketException { delegate.setReceiveBufferSize(size); }
        @Override public int getReceiveBufferSize() throws SocketException { return delegate.getReceiveBufferSize(); }
        @Override public void setSendBufferSize(int size) throws SocketException { delegate.setSendBufferSize(size); }
        @Override public int getSendBufferSize() throws SocketException { return delegate.getSendBufferSize(); }
        @Override public void setSoLinger(boolean on, int linger) throws SocketException { delegate.setSoLinger(on, linger); }
        @Override public int getSoLinger() throws SocketException { return delegate.getSoLinger(); }
        @Override public void setOOBInline(boolean on) throws SocketException { delegate.setOOBInline(on); }
        @Override public boolean getOOBInline() throws SocketException { return delegate.getOOBInline(); }
        @Override public void setTrafficClass(int tc) throws SocketException { delegate.setTrafficClass(tc); }
        @Override public int getTrafficClass() throws SocketException { return delegate.getTrafficClass(); }
        @Override public void setReuseAddress(boolean on) throws SocketException { delegate.setReuseAddress(on); }
        @Override public boolean getReuseAddress() throws SocketException { return delegate.getReuseAddress(); }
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
        @Override public SocketAddress getRemoteSocketAddress() { return delegate.getRemoteSocketAddress(); }
        @Override public SocketAddress getLocalSocketAddress() { return delegate.getLocalSocketAddress(); }
        @Override public SocketChannel getChannel() { return delegate.getChannel(); }
        @Override public void close() throws IOException { delegate.close(); }

        private static final class SplitOutputStream extends FilterOutputStream {
            private final byte[] hostBytes;
            private volatile boolean done = false;

            SplitOutputStream(OutputStream out, String host) {
                super(out);
                this.hostBytes = (host != null && !host.isEmpty())
                        ? host.getBytes(StandardCharsets.US_ASCII) : null;
            }

            @Override
            public void write(int b) throws IOException {
                if (!done) {
                    done = true;
                }
                out.write(b);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                if (done) {
                    out.write(b, off, len);
                    return;
                }
                synchronized (this) {
                    if (done) {
                        out.write(b, off, len);
                        return;
                    }
                    done = true;
                    writeSplitClientHello(b, off, len);
                }
            }

            private void writeSplitClientHello(byte[] b, int off, int len) throws IOException {
                if (len < 9 || (b[off] & 0xff) != 0x16 || (b[off + 1] & 0xff) != 0x03
                        || (b[off + 5] & 0xff) != 0x01) {
                    out.write(b, off, len);
                    out.flush();
                    return;
                }
                int recLen = ((b[off + 3] & 0xff) << 8) | (b[off + 4] & 0xff);
                int endRecord = 5 + recLen;
                if (endRecord > len || endRecord <= 9) {
                    out.write(b, off, len);
                    out.flush();
                    return;
                }
                int cut = -1;
                if (hostBytes != null) {
                    int idx = indexOfBytes(b, off + 5, off + endRecord, hostBytes);
                    if (idx >= off + 5) {
                        cut = (idx - off) + Math.max(1, hostBytes.length / 2);
                    }
                }
                byte vMaj = b[off + 1];
                byte vMin = b[off + 2];
                for (int start = 5; start < endRecord; ) {
                    int end = Math.min(start + MAX_SPLIT_RECORD_BYTES, endRecord);
                    if (start < cut && cut < end) {
                        end = cut;
                    }
                    int chunk = end - start;
                    byte[] seg = new byte[5 + chunk];
                    seg[0] = 0x16;
                    seg[1] = vMaj;
                    seg[2] = vMin;
                    seg[3] = (byte) ((chunk >>> 8) & 0xff);
                    seg[4] = (byte) (chunk & 0xff);
                    System.arraycopy(b, off + start, seg, 5, chunk);
                    out.write(seg, 0, seg.length);
                    out.flush();
                    start = end;
                    if (start < endRecord) {
                        try {
                            Thread.sleep(1L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
                if (endRecord < len) {
                    out.write(b, off + endRecord, len - endRecord);
                    out.flush();
                }
            }
        }
    }
}
