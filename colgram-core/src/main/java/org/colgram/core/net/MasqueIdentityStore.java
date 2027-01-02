package org.colgram.core.net;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.colgram.core.ColgramNativeDesync;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Persistent Cloudflare WARP MASQUE ECDSA-P256 identity store and bounded-budget enrolment client.
 *
 * <p>Reads and writes the existing {@code colgram_warp_masque} preference keys ({@code h2_bridge_*})
 * for zero-latency migration from previous Colgram builds. Enrolment uses a single shared monotonic
 * {@code 8_000ms} deadline across {@code POST /v0a4471/reg} and {@code PATCH /v0a4471/reg/{id}},
 * trying {@code PLAIN} then {@code RECORD_SPLIT} directly against Cloudflare API anycast IPs
 * (zero blocking DNS lookups, zero nested retry hangs).
 */
public final class MasqueIdentityStore {

    private static final String TAG = "MasqueIdentityStore";
    private static final String CF_API_HOST = "api.cloudflareclient.com";
    private static final int CF_API_PORT = 443;

    /** SharedPreferences file holding existing Colgram H2 bridge credentials (0ms migration). */
    private static final String PREFS_MASQUE = "colgram_warp_masque";
    /** Legacy fallback prefs name checked read-only if primary prefs has no H2 keys. */
    private static final String PREFS_LEGACY = "colgram_warp";

    private static final String KEY_H2_PRIV_B64 = "h2_bridge_priv_pkcs8_b64";
    private static final String KEY_H2_PUB_B64 = "h2_bridge_pub_spki_b64";
    private static final String KEY_H2_PEER_SPKI_B64 = "h2_bridge_peer_spki_b64";
    private static final String KEY_H2_TUNNEL_V4 = "h2_bridge_tunnel_v4";
    private static final String KEY_H2_TUNNEL_V6 = "h2_bridge_tunnel_v6";

    private static final int DEFAULT_TUNNEL_IPV4 = 0xAC100002; // 172.16.0.2
    private static final long DEFAULT_ENROL_BUDGET_MS = 8_000L;
    private static final long MIN_ATTEMPT_BUDGET_MS = 300L;
    private static final long PER_ATTEMPT_CAP_MS = 2_000L;
    private static final long CERT_REFRESH_MARGIN_MS = 10L * 60_000L;
    private static final int MAX_HTTP_BODY_BYTES = 262_144;
    private static final int API_RACE_WAVE_SIZE = 3;
    private static final long[] API_RACE_STAGGER_MS = {0L, 0L, 0L};

    public static final String[] CF_API_IPS = {
            "8.47.69.0", "8.6.112.0", "162.159.143.174", "172.66.3.170",
            "104.16.192.82", "104.16.24.84"
    };

    private static final Object ENROL_LOCK = new Object();
    private static volatile Identity cachedIdentity;
    private static volatile String lastWorkingCfApiIp;
    private static volatile MasqueTlsDialer.TlsMode lastWorkingCfApiMode = MasqueTlsDialer.TlsMode.PLAIN;
    private static volatile boolean oobDemotedForNetwork;

    public static void markOobDemoted() {
        oobDemotedForNetwork = true;
    }

    public static boolean isOobDemoted() {
        return oobDemotedForNetwork;
    }

    public static void resetOobDemotion() {
        oobDemotedForNetwork = false;
    }

    private static final char[] B64_ENC =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    private MasqueIdentityStore() {}

    /** Optional socket protector (e.g., {@code VpnService.protect(Socket)}) invoked before connect. */
    public interface ProtectSocket {
        boolean protect(Socket s);

        default boolean protectFd(int fd) {
            return false;
        }

        default boolean supportsFdProtect() {
            return false;
        }
    }

    /** Immutable Cloudflare WARP MASQUE ECDSA-P256 identity and pinned edge SPKI. */
    public static final class Identity {
        public final PrivateKey privateKey;
        public final byte[] publicSpkiDer;
        public final String peerSpkiPin;
        public final int tunnelIpv4HostOrder;
        public final X509Certificate clientCert;
        public final byte[] tunnelIpv6;
        public final String tunnelIpv6Str;
        private volatile X509Certificate liveCert;

        public Identity(PrivateKey privateKey,
                        byte[] publicSpkiDer,
                        String peerSpkiPin,
                        int tunnelIpv4HostOrder,
                        X509Certificate clientCert) {
            this(privateKey, publicSpkiDer, peerSpkiPin, tunnelIpv4HostOrder, clientCert, null, null);
        }

        public Identity(PrivateKey privateKey,
                        byte[] publicSpkiDer,
                        String peerSpkiPin,
                        int tunnelIpv4HostOrder,
                        X509Certificate clientCert,
                        byte[] tunnelIpv6,
                        String tunnelIpv6Str) {
            this.privateKey = privateKey;
            this.publicSpkiDer = publicSpkiDer;
            this.peerSpkiPin = peerSpkiPin;
            this.tunnelIpv4HostOrder = tunnelIpv4HostOrder;
            this.clientCert = clientCert;
            this.liveCert = clientCert;
            if (tunnelIpv6 != null && tunnelIpv6.length == 16) {
                this.tunnelIpv6 = Arrays.copyOf(tunnelIpv6, 16);
                this.tunnelIpv6Str = !isBlank(tunnelIpv6Str)
                        ? tunnelIpv6Str.trim()
                        : MasqueTcpFlow.NetPacketCodec.formatIpv6(this.tunnelIpv6, 0);
            } else if (!isBlank(tunnelIpv6Str)) {
                byte[] parsed = parseIpv6Bytes(tunnelIpv6Str);
                this.tunnelIpv6 = parsed;
                this.tunnelIpv6Str = (parsed != null) ? tunnelIpv6Str.trim() : null;
            } else {
                this.tunnelIpv6 = null;
                this.tunnelIpv6Str = null;
            }
        }

        public int tunnelIpv4() {
            return tunnelIpv4HostOrder;
        }

        public byte[] tunnelIpv6() {
            return tunnelIpv6 != null ? Arrays.copyOf(tunnelIpv6, 16) : null;
        }

        public boolean hasTunnelIpv6() {
            return tunnelIpv6 != null && tunnelIpv6.length == 16;
        }

        /**
         * Returns a valid self-signed client certificate, re-minting transparently if the cached
         * 24-hour cert is missing or within 10 minutes of expiry.
         */
        X509Certificate activeClientCert() throws IOException {
            X509Certificate cur = this.liveCert;
            if (cur != null && !isCertNearExpiry(cur)) {
                return cur;
            }
            if (privateKey == null || publicSpkiDer == null || publicSpkiDer.length == 0) {
                if (cur != null) return cur;
                throw new IOException("MASQUE identity missing client certificate and key material");
            }
            synchronized (this) {
                cur = this.liveCert;
                if (cur != null && !isCertNearExpiry(cur)) {
                    return cur;
                }
                X509Certificate minted = mintSelfSignedCert(privateKey, publicSpkiDer);
                this.liveCert = minted;
                return minted;
            }
        }
    }

    /**
     * Fast check indicating whether a cached MASQUE identity exists in memory or preferences,
     * without parsing keys or minting X.509 certificates.
     */
    public static boolean hasCachedIdentity(Context ctx) {
        if (cachedIdentity != null) {
            return true;
        }
        if (ctx == null) {
            return false;
        }
        return hasIdentityKeysInPrefs(ctx, PREFS_MASQUE)
                || hasIdentityKeysInPrefs(ctx, PREFS_LEGACY);
    }

    private static boolean hasIdentityKeysInPrefs(Context ctx, String prefsName) {
        try {
            SharedPreferences prefs = ctx.getSharedPreferences(prefsName, Context.MODE_PRIVATE);
            if (prefs == null) return false;
            return !isBlank(org.colgram.core.ColgramConfig.safeGetString(prefs, KEY_H2_PRIV_B64, null))
                    && !isBlank(org.colgram.core.ColgramConfig.safeGetString(prefs, KEY_H2_PUB_B64, null))
                    && !isBlank(org.colgram.core.ColgramConfig.safeGetString(prefs, KEY_H2_PEER_SPKI_B64, null))
                    && !isBlank(org.colgram.core.ColgramConfig.safeGetString(prefs, KEY_H2_TUNNEL_V4, null));
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Loads a cached MASQUE identity from memory or {@code colgram_warp_masque} SharedPreferences.
     * Returns {@code null} if absent or invalid.
     */
    public static Identity loadCached(Context ctx) {
        Identity mem = cachedIdentity;
        if (mem != null) {
            if (mem.clientCert != null && !isCertNearExpiry(mem.clientCert)) {
                return mem;
            }
            try {
                X509Certificate freshCert = mem.activeClientCert();
                Identity refreshed = new Identity(
                        mem.privateKey, mem.publicSpkiDer, mem.peerSpkiPin,
                        mem.tunnelIpv4HostOrder, freshCert,
                        mem.tunnelIpv6, mem.tunnelIpv6Str);
                cachedIdentity = refreshed;
                return refreshed;
            } catch (Throwable ignored) {
                return mem;
            }
        }
        if (ctx == null) {
            return null;
        }
        Identity loaded = readIdentityFromPrefs(ctx, PREFS_MASQUE);
        if (loaded == null) {
            loaded = readIdentityFromPrefs(ctx, PREFS_LEGACY);
        }
        if (loaded != null) {
            cachedIdentity = loaded;
        }
        return loaded;
    }

    /**
     * Returns a cached identity if valid, or enrols a fresh Cloudflare WARP MASQUE identity
     * within one shared monotonic deadline (capped at {@code 8_000ms}).
     */
    public static Identity loadOrEnrol(Context ctx, long deadlineNs, ProtectSocket protect)
            throws IOException {
        return loadOrEnrol(ctx, deadlineNs, protect, null, null);
    }

    public static Identity loadOrEnrol(Context ctx,
                                       long deadlineNs,
                                       ProtectSocket protect,
                                       AtomicBoolean cancelled,
                                       Set<Socket> activeSockets)
            throws IOException {
        Identity existing = loadCached(ctx);
        if (existing != null) {
            return existing;
        }
        synchronized (ENROL_LOCK) {
            existing = loadCached(ctx);
            if (existing != null) {
                return existing;
            }
            if (isCancelled(cancelled)) {
                throw new IOException("phase=cancelled WARP MASQUE enrolment cancelled");
            }
            long nowNs = System.nanoTime();
            long maxDeadlineNs = nowNs + TimeUnit.MILLISECONDS.toNanos(DEFAULT_ENROL_BUDGET_MS);
            long effectiveDeadlineNs = (deadlineNs > 0L)
                    ? Math.min(deadlineNs, maxDeadlineNs)
                    : maxDeadlineNs;
            if (effectiveDeadlineNs <= nowNs) {
                throw new IOException("phase=enrol-post WARP MASQUE enrolment deadline already expired");
            }
            Identity fresh = enrolFresh(effectiveDeadlineNs, protect, cancelled, activeSockets,
                    allowParallelApiWave(ctx));
            cachedIdentity = fresh;
            MasqueTlsDialer.clearSslContextCache();
            persistIdentity(ctx, fresh);
            return fresh;
        }
    }

    /**
     * Returns a cached identity if valid and already carrying an IPv6 tunnel address, upgrades
     * a legacy IPv4-only cached identity once without wiping preferences on failure, or enrols
     * a fresh dual-stack Cloudflare WARP MASQUE identity within one shared monotonic deadline.
     */
    public static Identity loadOrUpgradeIpv6(Context ctx, long deadlineNs, ProtectSocket protect)
            throws IOException {
        return loadOrUpgradeIpv6(ctx, deadlineNs, protect, null, null);
    }

    public static Identity loadOrUpgradeIpv6(Context ctx,
                                             long deadlineNs,
                                             ProtectSocket protect,
                                             AtomicBoolean cancelled,
                                             Set<Socket> activeSockets)
            throws IOException {
        Identity existing = loadCached(ctx);
        if (existing != null && existing.hasTunnelIpv6()) {
            return existing;
        }
        synchronized (ENROL_LOCK) {
            existing = loadCached(ctx);
            if (existing != null && existing.hasTunnelIpv6()) {
                return existing;
            }
            if (isCancelled(cancelled)) {
                if (existing != null) {
                    return existing;
                }
                throw new IOException("phase=cancelled WARP MASQUE enrolment cancelled");
            }
            long nowNs = System.nanoTime();
            long maxDeadlineNs = nowNs + TimeUnit.MILLISECONDS.toNanos(DEFAULT_ENROL_BUDGET_MS);
            long effectiveDeadlineNs = (deadlineNs > 0L)
                    ? Math.min(deadlineNs, maxDeadlineNs)
                    : maxDeadlineNs;
            if (effectiveDeadlineNs <= nowNs) {
                if (existing != null) {
                    return existing;
                }
                throw new IOException("phase=enrol-post WARP MASQUE enrolment deadline already expired");
            }
            try {
                Identity fresh = enrolFresh(effectiveDeadlineNs, protect, cancelled, activeSockets,
                        allowParallelApiWave(ctx));
                if (existing == null || fresh.hasTunnelIpv6()) {
                    cachedIdentity = fresh;
                    MasqueTlsDialer.clearSslContextCache();
                    persistIdentity(ctx, fresh);
                    return fresh;
                }
                return existing;
            } catch (IOException ex) {
                if (existing != null) {
                    safeLogW("WARP MASQUE IPv6 upgrade failed; keeping cached IPv4 identity: "
                            + ex.getMessage());
                    return existing;
                }
                throw ex;
            }
        }
    }

    /**
     * Clears the cached identity from memory and preferences. Should be called only if ALL
     * MASQUE edges reject the credential with HTTP 401/403 or SPKI pin mismatch.
     */
    public static void clearCached(Context ctx) {
        synchronized (ENROL_LOCK) {
            cachedIdentity = null;
            MasqueTlsDialer.clearSslContextCache();
            if (ctx != null) {
                clearPrefsKeys(ctx, PREFS_MASQUE);
                clearPrefsKeys(ctx, PREFS_LEGACY);
            }
        }
    }

    private static Identity readIdentityFromPrefs(Context ctx, String prefsName) {
        try {
            SharedPreferences prefs = ctx.getSharedPreferences(prefsName, Context.MODE_PRIVATE);
            if (prefs == null) return null;
            String privB64 = org.colgram.core.ColgramConfig.safeGetString(prefs, KEY_H2_PRIV_B64, null);
            String pubB64 = org.colgram.core.ColgramConfig.safeGetString(prefs, KEY_H2_PUB_B64, null);
            String peerB64 = org.colgram.core.ColgramConfig.safeGetString(prefs, KEY_H2_PEER_SPKI_B64, null);
            String v4 = org.colgram.core.ColgramConfig.safeGetString(prefs, KEY_H2_TUNNEL_V4, null);
            if (isBlank(privB64) || isBlank(pubB64) || isBlank(peerB64) || isBlank(v4)) {
                return null;
            }
            byte[] privDer = decodeBase64(privB64);
            byte[] pubDer = decodeBase64(pubB64);
            byte[] peerDer = decodeBase64(peerB64);
            Integer ipHostOrder = parseIpv4HostOrder(v4);
            if (privDer.length == 0 || pubDer.length < 32 || peerDer.length < 32 || ipHostOrder == null) {
                return null;
            }
            KeyFactory kf = KeyFactory.getInstance("EC");
            PrivateKey privKey = kf.generatePrivate(new PKCS8EncodedKeySpec(privDer));
            kf.generatePublic(new X509EncodedKeySpec(pubDer));
            kf.generatePublic(new X509EncodedKeySpec(peerDer));
            X509Certificate cert = mintSelfSignedCert(privKey, pubDer);
            String v6 = org.colgram.core.ColgramConfig.safeGetString(prefs, KEY_H2_TUNNEL_V6, null);
            byte[] v6Bytes = parseIpv6Bytes(v6);
            String v6Clean = (v6Bytes != null && v6 != null) ? v6.trim() : null;
            return new Identity(privKey, pubDer, encodeBase64(peerDer), ipHostOrder.intValue(),
                    cert, v6Bytes, v6Clean);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void persistIdentity(Context ctx, Identity id) {
        if (ctx == null || id == null) return;
        try {
            byte[] privEncoded = id.privateKey != null ? id.privateKey.getEncoded() : null;
            if (privEncoded == null || privEncoded.length == 0) return;
            SharedPreferences prefs = ctx.getSharedPreferences(PREFS_MASQUE, Context.MODE_PRIVATE);
            if (prefs == null) return;
            SharedPreferences.Editor editor = prefs.edit()
                    .putString(KEY_H2_PRIV_B64, encodeBase64(privEncoded))
                    .putString(KEY_H2_PUB_B64, encodeBase64(id.publicSpkiDer))
                    .putString(KEY_H2_PEER_SPKI_B64, id.peerSpkiPin)
                    .putString(KEY_H2_TUNNEL_V4, formatIpv4HostOrder(id.tunnelIpv4HostOrder));
            if (id.hasTunnelIpv6() && !isBlank(id.tunnelIpv6Str)) {
                editor.putString(KEY_H2_TUNNEL_V6, id.tunnelIpv6Str);
            } else {
                editor.remove(KEY_H2_TUNNEL_V6);
            }
            editor.commit();
        } catch (Throwable ignored) {}
    }

    private static void clearPrefsKeys(Context ctx, String prefsName) {
        try {
            SharedPreferences prefs = ctx.getSharedPreferences(prefsName, Context.MODE_PRIVATE);
            if (prefs == null) return;
            if (prefs.contains(KEY_H2_PRIV_B64)
                    || prefs.contains(KEY_H2_PUB_B64)
                    || prefs.contains(KEY_H2_PEER_SPKI_B64)
                    || prefs.contains(KEY_H2_TUNNEL_V4)
                    || prefs.contains(KEY_H2_TUNNEL_V6)) {
                prefs.edit()
                        .remove(KEY_H2_PRIV_B64)
                        .remove(KEY_H2_PUB_B64)
                        .remove(KEY_H2_PEER_SPKI_B64)
                        .remove(KEY_H2_TUNNEL_V4)
                        .remove(KEY_H2_TUNNEL_V6)
                        .commit();
            }
        } catch (Throwable ignored) {}
    }

    private static boolean isCancelled(AtomicBoolean cancelled) {
        return (cancelled != null && cancelled.get()) || Thread.currentThread().isInterrupted();
    }

    private static boolean allowParallelApiWave(Context ctx) {
        if (!MasqueH2Engine.isForegroundScreenOn()) {
            return false;
        }
        if (ctx != null) {
            try {
                if (org.colgram.core.ColgramPowerGuard.isDeviceIdle(ctx)
                        || !org.colgram.core.ColgramPowerGuard.isScreenInteractive(ctx)) {
                    return false;
                }
            } catch (Throwable ignored) {}
        }
        return true;
    }

    private static Identity enrolFresh(long deadlineNs,
                                       ProtectSocket protect,
                                       AtomicBoolean cancelled,
                                       Set<Socket> activeSockets,
                                       boolean allowParallelWave) throws IOException {
        if (isCancelled(cancelled)) {
            throw new IOException("phase=cancelled WARP MASQUE enrolment cancelled");
        }
        KeyPair kp;
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
            kpg.initialize(new ECGenParameterSpec("secp256r1"), new SecureRandom());
            kp = kpg.generateKeyPair();
        } catch (GeneralSecurityException ex) {
            throw new IOException("phase=enrol-keygen EC secp256r1 failed: " + ex.getMessage(), ex);
        }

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
                + "\"key\":\"" + encodeBase64(wgDummy) + "\","
                + "\"key_type\":\"curve25519\","
                + "\"tunnel_type\":\"wireguard\""
                + "}";

        ApiCallResult regResult = callCloudflareApiWithWinner(
                "enrol-post", "POST", "/v0a4471/reg", null, regBody,
                deadlineNs, protect, cancelled, activeSockets, allowParallelWave, null, null);
        String regResp = regResult.body;
        if (isCancelled(cancelled)) {
            throw new IOException("phase=cancelled WARP MASQUE enrolment cancelled after POST");
        }
        String accountId = extractJsonString(regResp, "id");
        String token = extractJsonString(regResp, "token");
        if (isBlank(accountId) || isBlank(token)) {
            throw new IOException("phase=enrol-post Cloudflare WARP reg missing id/token");
        }

        long remBeforePatchMs = remainingMs(deadlineNs);
        if (remBeforePatchMs < MIN_ATTEMPT_BUDGET_MS) {
            throw new IOException("phase=enrol-patch deadline exceeded before PATCH ("
                    + remBeforePatchMs + "ms left)");
        }

        String patchBody = "{"
                + "\"key\":\"" + encodeBase64(pubSpki) + "\","
                + "\"key_type\":\"secp256r1\","
                + "\"tunnel_type\":\"masque\""
                + "}";
        ApiCallResult patchResult = callCloudflareApiWithWinner(
                "enrol-patch", "PATCH", "/v0a4471/reg/" + accountId, token, patchBody,
                deadlineNs, protect, cancelled, activeSockets, allowParallelWave,
                regResult.ip, regResult.mode);
        String patchResp = patchResult.body;

        String v4Str = extractInterfaceIpv4(patchResp);
        Integer parsedIp = parseIpv4HostOrder(v4Str);
        int tunnelIp = (parsedIp != null) ? parsedIp.intValue() : DEFAULT_TUNNEL_IPV4;
        String v6Str = extractInterfaceIpv6(patchResp);
        byte[] tunnelIpv6 = parseIpv6Bytes(v6Str);

        String peerPub = extractJsonString(patchResp, "public_key");
        if (isBlank(peerPub)) {
            throw new IOException("phase=enrol-patch Cloudflare WARP masque missing peer public_key");
        }
        String cleanPeer = peerPub
                .replace("\\n", "")
                .replace("\r", "")
                .replace("\n", "")
                .replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replace(" ", "")
                .trim();
        byte[] peerSpki = decodeBase64(cleanPeer);
        if (peerSpki.length < 32) {
            throw new IOException("phase=enrol-patch Cloudflare WARP peer SPKI too short ("
                    + peerSpki.length + "B)");
        }
        try {
            KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(peerSpki));
        } catch (GeneralSecurityException ex) {
            throw new IOException("phase=enrol-patch Cloudflare WARP peer SPKI invalid: "
                    + ex.getMessage(), ex);
        }

        X509Certificate cert = mintSelfSignedCert(kp.getPrivate(), pubSpki);
        safeLogI("WARP MASQUE identity enrolled: tunnel=" + formatIpv4HostOrder(tunnelIp)
                + (v6Str != null ? (" v6=" + v6Str) : " v6=none")
                + " apiIp=" + lastWorkingCfApiIp
                + " mode=" + lastWorkingCfApiMode);
        return new Identity(kp.getPrivate(), pubSpki, encodeBase64(peerSpki), tunnelIp, cert,
                tunnelIpv6, v6Str);
    }

    private static final class ApiCallResult {
        final String body;
        final String ip;
        final MasqueTlsDialer.TlsMode mode;

        ApiCallResult(String body, String ip, MasqueTlsDialer.TlsMode mode) {
            this.body = body;
            this.ip = ip;
            this.mode = mode;
        }
    }

    private static List<String> buildApiIpOrder(String preferredIp) {
        List<String> order = new ArrayList<>(CF_API_IPS.length + 6);
        if (!isBlank(preferredIp)) {
            order.add(preferredIp.trim());
        }
        String last = lastWorkingCfApiIp;
        if (!isBlank(last) && !order.contains(last.trim())) {
            order.add(last.trim());
        }
        for (String ip : CF_API_IPS) {
            if (!order.contains(ip)) {
                order.add(ip);
            }
        }
        try {
            java.net.InetAddress[] dohAddrs = org.colgram.core.ColgramDohResolver.resolveWithIpv6(CF_API_HOST);
            boolean allowV6 = org.colgram.core.ColgramDohResolver.hasGlobalRoutableIpv6();
            if (dohAddrs != null) {
                for (java.net.InetAddress addr : dohAddrs) {
                    if (addr == null) continue;
                    if (addr instanceof java.net.Inet6Address && !allowV6) continue;
                    String ip = addr.getHostAddress();
                    if (!isBlank(ip) && !order.contains(ip)) {
                        order.add(ip);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return order;
    }

    private static List<MasqueTlsDialer.TlsMode> buildApiModesForLane(String ip,
                                                                    ProtectSocket protect,
                                                                    int laneIdx,
                                                                    String preferredIp,
                                                                    MasqueTlsDialer.TlsMode preferredMode) {
        List<MasqueTlsDialer.TlsMode> modes = new ArrayList<>(3);
        MasqueTlsDialer.TlsMode remembered = (preferredMode != null && ip.equals(preferredIp))
                ? preferredMode
                : lastWorkingCfApiMode;
        String rememberedIp = (preferredIp != null && ip.equals(preferredIp))
                ? preferredIp
                : lastWorkingCfApiIp;
        boolean nativeOk = (protect == null || protect.supportsFdProtect()) && isNativeDesyncAvailable();
        boolean preferSplitOverOob = oobDemotedForNetwork || MasqueTlsDialer.getCellularHint();
        if (laneIdx == 0 && remembered != null && ip.equals(rememberedIp)) {
            if (remembered != MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT
                    || (nativeOk && !preferSplitOverOob)) {
                modes.add(remembered);
            }
        }
        if (preferSplitOverOob) {
            if (laneIdx == 0) {
                addModeUnique(modes, MasqueTlsDialer.TlsMode.RECORD_SPLIT, nativeOk);
                addModeUnique(modes, MasqueTlsDialer.TlsMode.PLAIN, nativeOk);
                addModeUnique(modes, MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT, nativeOk);
            } else {
                addModeUnique(modes, MasqueTlsDialer.TlsMode.PLAIN, nativeOk);
                addModeUnique(modes, MasqueTlsDialer.TlsMode.RECORD_SPLIT, nativeOk);
                addModeUnique(modes, MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT, nativeOk);
            }
        } else if (laneIdx == 1) {
            addModeUnique(modes, MasqueTlsDialer.TlsMode.RECORD_SPLIT, nativeOk);
            addModeUnique(modes, MasqueTlsDialer.TlsMode.PLAIN, nativeOk);
            addModeUnique(modes, MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT, nativeOk);
        } else if (laneIdx == 2) {
            addModeUnique(modes, MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT, nativeOk);
            addModeUnique(modes, MasqueTlsDialer.TlsMode.RECORD_SPLIT, nativeOk);
            addModeUnique(modes, MasqueTlsDialer.TlsMode.PLAIN, nativeOk);
        } else {
            addModeUnique(modes, MasqueTlsDialer.TlsMode.PLAIN, nativeOk);
            addModeUnique(modes, MasqueTlsDialer.TlsMode.RECORD_SPLIT, nativeOk);
            addModeUnique(modes, MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT, nativeOk);
        }
        return modes;
    }

    private static void addModeUnique(List<MasqueTlsDialer.TlsMode> modes,
                                      MasqueTlsDialer.TlsMode mode,
                                      boolean nativeOk) {
        if (mode == MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT && !nativeOk) {
            return;
        }
        if (!modes.contains(mode)) {
            modes.add(mode);
        }
    }

    private static boolean isNativeDesyncAvailable() {
        try {
            return ColgramNativeDesync.isAvailable();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void closeSocketsQuietly(Set<Socket> sockets) {
        if (sockets == null || sockets.isEmpty()) return;
        for (Socket s : sockets) {
            if (s != null) {
                try { s.close(); } catch (Throwable ignored) {}
            }
        }
        sockets.clear();
    }

    private static ApiCallResult callCloudflareApiWithWinner(final String phase,
                                                             final String method,
                                                             final String path,
                                                             final String bearerToken,
                                                             final String jsonBody,
                                                             final long deadlineNs,
                                                             final ProtectSocket protect,
                                                             final AtomicBoolean cancelled,
                                                             final Set<Socket> activeSockets,
                                                             final boolean allowParallelWave,
                                                             final String preferredIp,
                                                             final MasqueTlsDialer.TlsMode preferredMode) throws IOException {
        final List<String> ips = buildApiIpOrder(preferredIp);
        final byte[] bodyBytes = jsonBody.getBytes(StandardCharsets.UTF_8);
        final AtomicReference<IOException> lastErrRef = new AtomicReference<>(null);
        // Reuse the winning (ip, tlsMode) from POST /v0a4471/reg directly for PATCH before racing fallbacks.
        if (!isBlank(preferredIp) && preferredMode != null) {
            long remDirectMs = remainingMs(deadlineNs);
            boolean nativeOk = (protect == null || protect.supportsFdProtect()) && isNativeDesyncAvailable();
            if (remDirectMs >= MIN_ATTEMPT_BUDGET_MS
                    && !isCancelled(cancelled)
                    && (preferredMode != MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT || nativeOk)) {
                int directMs = (int) Math.max(MIN_ATTEMPT_BUDGET_MS,
                        Math.min(remDirectMs, PER_ATTEMPT_CAP_MS));
                boolean[] tcpConnected = new boolean[]{false};
                try {
                    String resp = callCloudflareApiSingleAttempt(
                            phase, preferredIp, method, path, bearerToken, bodyBytes,
                            directMs, preferredMode, protect, cancelled, null,
                            null, activeSockets, tcpConnected);
                    lastWorkingCfApiIp = preferredIp;
                    lastWorkingCfApiMode = preferredMode;
                    return new ApiCallResult(resp, preferredIp, preferredMode);
                } catch (IOException ex) {
                    IOException wrapped = new IOException("phase=" + phase + " api=" + preferredIp + ":" + CF_API_PORT
                            + " mode=" + preferredMode + " (" + ex.getClass().getSimpleName()
                            + ": " + ex.getMessage() + ")", ex);
                    lastErrRef.set(wrapped);
                    safeLogW(wrapped.getMessage());
                }
            }
        }
        final int maxLanesPerWave = allowParallelWave ? API_RACE_WAVE_SIZE : 1;

        for (int waveStart = 0; waveStart < ips.size(); waveStart += maxLanesPerWave) {
            if (isCancelled(cancelled)) {
                throw new IOException("phase=" + phase + " Cloudflare API cancelled");
            }
            long remWaveMs = remainingMs(deadlineNs);
            if (remWaveMs < MIN_ATTEMPT_BUDGET_MS) {
                IOException prev = lastErrRef.get();
                throw (prev != null) ? prev
                        : new IOException("phase=" + phase + " Cloudflare API deadline exceeded");
            }
            final int waveEnd = Math.min(ips.size(), waveStart + maxLanesPerWave);
            final int laneCount = waveEnd - waveStart;
            final AtomicBoolean waveCancelled = new AtomicBoolean(false);
            final CountDownLatch waveCancelLatch = new CountDownLatch(1);
            final AtomicReference<ApiCallResult> winnerResp = new AtomicReference<>(null);
            final Set<Socket> waveSockets = Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>());
            final CountDownLatch waveDone = new CountDownLatch(laneCount);
            final Thread[] lanes = new Thread[laneCount];

            for (int lane = 0; lane < laneCount; lane++) {
                final int laneIdx = lane;
                final String ip = ips.get(waveStart + lane);
                final long staggerMs = API_RACE_STAGGER_MS[Math.min(laneIdx, API_RACE_STAGGER_MS.length - 1)];
                final List<MasqueTlsDialer.TlsMode> modes = buildApiModesForLane(
                        ip, protect, laneIdx, preferredIp, preferredMode);
                Thread t = new Thread(() -> {
                    try {
                        if (staggerMs > 0L) {
                            if (waveCancelled.get() || isCancelled(cancelled) || winnerResp.get() != null) {
                                return;
                            }
                            try {
                                if (waveCancelLatch.await(staggerMs, TimeUnit.MILLISECONDS)) {
                                    return;
                                }
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                return;
                            }
                        }
                        for (int m = 0; m < modes.size(); m++) {
                            if (waveCancelled.get() || isCancelled(cancelled) || winnerResp.get() != null) {
                                return;
                            }
                            long remTryMs = remainingMs(deadlineNs);
                            if (remTryMs < MIN_ATTEMPT_BUDGET_MS) {
                                lastErrRef.compareAndSet(null,
                                        new IOException("phase=" + phase + " Cloudflare API deadline exceeded"));
                                return;
                            }
                            int perTryMs = (int) Math.max(MIN_ATTEMPT_BUDGET_MS,
                                    Math.min(remTryMs, PER_ATTEMPT_CAP_MS));
                            MasqueTlsDialer.TlsMode mode = modes.get(m);
                            boolean[] tcpConnected = new boolean[]{false};
                            try {
                                String resp = callCloudflareApiSingleAttempt(
                                        phase, ip, method, path, bearerToken, bodyBytes,
                                        perTryMs, mode, protect, cancelled, waveCancelled,
                                        waveSockets, activeSockets, tcpConnected);
                                if (winnerResp.compareAndSet(null, new ApiCallResult(resp, ip, mode))) {
                                    waveCancelled.set(true);
                                    waveCancelLatch.countDown();
                                    lastWorkingCfApiIp = ip;
                                    lastWorkingCfApiMode = mode;
                                    closeSocketsQuietly(waveSockets);
                                    for (Thread other : lanes) {
                                        if (other != null && other != Thread.currentThread()) {
                                            try { other.interrupt(); } catch (Throwable ignored) {}
                                        }
                                    }
                                    while (waveDone.getCount() > 1L) {
                                        waveDone.countDown();
                                    }
                                }
                                return;
                            } catch (IOException ex) {
                                if (mode == MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT && tcpConnected[0]) {
                                    oobDemotedForNetwork = true;
                                }
                                if (!waveCancelled.get() && !isCancelled(cancelled)) {
                                    IOException wrapped = new IOException("phase=" + phase + " api=" + ip + ":" + CF_API_PORT
                                            + " mode=" + mode + " (" + ex.getClass().getSimpleName()
                                            + ": " + ex.getMessage() + ")", ex);
                                    lastErrRef.set(wrapped);
                                    safeLogW(wrapped.getMessage());
                                }
                                // Never skip Java PLAIN/RECORD_SPLIT modes when native OOB connect failed!
                                if (!tcpConnected[0] && mode != MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT) {
                                    break;
                                }
                            }
                        }
                    } catch (Throwable err) {
                        if (!waveCancelled.get() && !isCancelled(cancelled)) {
                            lastErrRef.compareAndSet(null, new IOException("phase=" + phase + " api=" + ip
                                    + " (" + err.getClass().getSimpleName() + ": " + err.getMessage() + ")", err));
                        }
                    } finally {
                        waveDone.countDown();
                    }
                }, "masque-enrol-" + laneIdx);
                t.setDaemon(true);
                t.setUncaughtExceptionHandler((th, e) ->
                        safeLogW("uncaught in " + (th != null ? th.getName() : "masque-enrol")
                                + ": " + (e != null ? e.getClass().getSimpleName() : "unknown")));
                lanes[lane] = t;
            }

            for (int lane = 0; lane < laneCount; lane++) {
                if (waveCancelled.get() || isCancelled(cancelled) || winnerResp.get() != null) {
                    waveDone.countDown();
                    continue;
                }
                lanes[lane].start();
            }

            try {
                if (winnerResp.get() == null && !isCancelled(cancelled)) {
                    long remWaitMs = remainingMs(deadlineNs);
                    if (remWaitMs > 0L) {
                        waveDone.await(remWaitMs, TimeUnit.MILLISECONDS);
                    }
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } finally {
                waveCancelled.set(true);
                waveCancelLatch.countDown();
                for (Thread laneThread : lanes) {
                    if (laneThread != null) {
                        try { laneThread.interrupt(); } catch (Throwable ignored) {}
                    }
                }
                closeSocketsQuietly(waveSockets);
            }

            ApiCallResult won = winnerResp.get();
            if (won != null) {
                return won;
            }
            if (isCancelled(cancelled)) {
                throw new IOException("phase=" + phase + " Cloudflare API cancelled");
            }
        }
        IOException lastErr = lastErrRef.get();
        throw (lastErr != null)
                ? lastErr
                : new IOException("phase=" + phase + " Cloudflare API unreachable");
    }

    private static String callCloudflareApiSingleAttempt(String phase,
                                                         String ip,
                                                         String method,
                                                         String path,
                                                         String bearerToken,
                                                         byte[] bodyBytes,
                                                         int timeoutMs,
                                                         MasqueTlsDialer.TlsMode mode,
                                                         ProtectSocket protect,
                                                         AtomicBoolean cancelled,
                                                         AtomicBoolean waveCancelled,
                                                         Set<Socket> waveSockets,
                                                         Set<Socket> activeSockets,
                                                         boolean[] tcpConnectedOut) throws IOException {
        if ((waveCancelled != null && waveCancelled.get()) || isCancelled(cancelled)) {
            throw new IOException("phase=cancelled api=" + ip + ":" + CF_API_PORT);
        }
        long attemptDeadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        String cleanIp = MasqueTlsDialer.stripBrackets(ip);
        MasqueTlsDialer.ActiveNetworkSnapshot netSnap = MasqueTlsDialer.snapshotActivePhysicalNetwork();
        Socket raw = null;
        Socket registeredRaw = null;
        Socket transport = null;
        SSLSocket ssl = null;
        try {
            if (mode == MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT
                    && (protect == null || protect.supportsFdProtect()) && isNativeDesyncAvailable()) {
                try {
                    ColgramNativeDesync.FdProtector fdProtector =
                            (protect == null) ? null : protect::protectFd;
                    ColgramNativeDesync.NativeSocket ns;
                    try {
                        ns = ColgramNativeDesync.connect(
                                cleanIp, CF_API_PORT, timeoutMs, 0, 0, fdProtector, netSnap.handle);
                    } catch (ColgramNativeDesync.ProtectRejectedException protErr) {
                        throw protErr;
                    } catch (IOException bindOrConnErr) {
                        if (netSnap.handle == 0L || (waveCancelled != null && waveCancelled.get()) || isCancelled(cancelled)) {
                            throw bindOrConnErr;
                        }
                        MasqueTlsDialer.clearActivePhysicalNetworkIfHandle(netSnap.handle);
                        MasqueTlsDialer.requestPhysicalNetworkRefresh();
                        int retryMs = (int) Math.max(MIN_ATTEMPT_BUDGET_MS, remainingMs(attemptDeadlineNs));
                        ns = ColgramNativeDesync.connect(
                                cleanIp, CF_API_PORT, retryMs, 0, 0, fdProtector, 0L);
                    }
                    raw = ns;
                    registeredRaw = ns;
                    if (waveSockets != null) waveSockets.add(ns);
                    if (activeSockets != null) activeSockets.add(ns);
                    tcpConnectedOut[0] = true;
                    if ((waveCancelled != null && waveCancelled.get()) || isCancelled(cancelled)) {
                        throw new IOException("phase=cancelled api=" + cleanIp + ":" + CF_API_PORT);
                    }
                    transport = ColgramNativeDesync.wrapForFirstTlsHello(
                            ns, ColgramNativeDesync.MODE_OOB_BYTE1_ONLY, 0, true, true, false, 0);
                } catch (UnsatisfiedLinkError | NoClassDefFoundError fallback) {
                    raw = null;
                    registeredRaw = null;
                    transport = null;
                }
            }

            if (raw == null) {
                raw = new Socket(Proxy.NO_PROXY);
                registeredRaw = raw;
                if (waveSockets != null) waveSockets.add(raw);
                if (activeSockets != null) activeSockets.add(raw);
                if ((waveCancelled != null && waveCancelled.get()) || isCancelled(cancelled)) {
                    throw new IOException("phase=cancelled api=" + cleanIp + ":" + CF_API_PORT);
                }
                raw.setTcpNoDelay(true);
                if (protect != null) {
                    boolean protectedOk;
                    try {
                        protectedOk = protect.protect(raw);
                    } catch (Throwable ex) {
                        throw new IOException("phase=" + phase + " VpnService.protect failed: "
                                + ex.getMessage(), ex);
                    }
                    if (!protectedOk) {
                        throw new IOException("phase=" + phase + " VpnService.protect(Socket) returned false");
                    }
                }
                boolean boundToNet = false;
                if (netSnap.network != null) {
                    try {
                        netSnap.network.bindSocket(raw);
                        boundToNet = true;
                    } catch (IOException | RuntimeException staleNetErr) {
                        MasqueTlsDialer.clearActivePhysicalNetworkIfHandle(netSnap.handle);
                        MasqueTlsDialer.requestPhysicalNetworkRefresh();
                    }
                }
                int connMs = (int) Math.max(MIN_ATTEMPT_BUDGET_MS, remainingMs(attemptDeadlineNs));
                try {
                    raw.connect(new InetSocketAddress(cleanIp, CF_API_PORT), connMs);
                } catch (IOException connErr) {
                    if (!boundToNet || netSnap.handle == 0L
                            || (waveCancelled != null && waveCancelled.get()) || isCancelled(cancelled)) {
                        throw connErr;
                    }
                    MasqueTlsDialer.clearActivePhysicalNetworkIfHandle(netSnap.handle);
                    MasqueTlsDialer.requestPhysicalNetworkRefresh();
                    int retryConnMs = (int) Math.max(MIN_ATTEMPT_BUDGET_MS, remainingMs(attemptDeadlineNs));
                    if (waveSockets != null) waveSockets.remove(registeredRaw);
                    if (activeSockets != null) activeSockets.remove(registeredRaw);
                    MasqueTlsDialer.closeQuietly(raw);
                    raw = new Socket(Proxy.NO_PROXY);
                    registeredRaw = raw;
                    if (waveSockets != null) waveSockets.add(raw);
                    if (activeSockets != null) activeSockets.add(raw);
                    raw.setTcpNoDelay(true);
                    if (protect != null) {
                        boolean retryProtOk = protect.protect(raw);
                        if (!retryProtOk) {
                            throw new IOException("phase=" + phase + " VpnService.protect(Socket) returned false on retry");
                        }
                    }
                    raw.connect(new InetSocketAddress(cleanIp, CF_API_PORT), retryConnMs);
                }
                tcpConnectedOut[0] = true;
                if ((waveCancelled != null && waveCancelled.get()) || isCancelled(cancelled)) {
                    throw new IOException("phase=cancelled api=" + cleanIp + ":" + CF_API_PORT);
                }
                transport = (mode == MasqueTlsDialer.TlsMode.RECORD_SPLIT)
                        ? MasqueTlsDialer.wrapRecordSplitSocket(raw, CF_API_HOST)
                        : raw;
            }

            int tlsRemMs = (int) Math.max(MIN_ATTEMPT_BUDGET_MS, remainingMs(attemptDeadlineNs));
            raw.setSoTimeout(tlsRemMs);

            SSLSocketFactory sf = createApiSslSocketFactory();
            ssl = (SSLSocket) sf.createSocket(transport, CF_API_HOST, CF_API_PORT, true);
            MasqueTlsDialer.configureSniAndAlpn(ssl, CF_API_HOST, null);
            try {
                SSLParameters ep = ssl.getSSLParameters();
                ep.setEndpointIdentificationAlgorithm("HTTPS");
                ssl.setSSLParameters(ep);
            } catch (Throwable ignored) {}
            ssl.setTcpNoDelay(true);
            ssl.setSoTimeout(tlsRemMs);
            ssl.startHandshake();
            verifyTlsPeerHost(CF_API_HOST, ssl.getSession());
            if ((waveCancelled != null && waveCancelled.get()) || isCancelled(cancelled)) {
                throw new IOException("phase=cancelled api=" + cleanIp + ":" + CF_API_PORT);
            }

            int ioRemMs = (int) Math.max(MIN_ATTEMPT_BUDGET_MS, remainingMs(attemptDeadlineNs));
            ssl.setSoTimeout(ioRemMs);

            StringBuilder req = new StringBuilder(256);
            req.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(CF_API_HOST).append("\r\n");
            req.append("User-Agent: WARP for Android\r\n");
            req.append("CF-Client-Version: a-6.35-4471\r\n");
            req.append("Content-Type: application/json; charset=UTF-8\r\n");
            if (!isBlank(bearerToken)) {
                req.append("Authorization: Bearer ").append(bearerToken).append("\r\n");
            }
            req.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
            req.append("Connection: close\r\n\r\n");

            OutputStream out = ssl.getOutputStream();
            out.write(req.toString().getBytes(StandardCharsets.US_ASCII));
            out.write(bodyBytes);
            out.flush();

            return readHttp1ResponseBody(phase, ssl.getInputStream());
        } finally {
            if (registeredRaw != null) {
                if (waveSockets != null) waveSockets.remove(registeredRaw);
                if (activeSockets != null) activeSockets.remove(registeredRaw);
            }
            if (ssl != null) {
                try { ssl.close(); } catch (Throwable ignored) {}
            }
            if (raw != null) {
                try { raw.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static SSLSocketFactory createApiSslSocketFactory() throws IOException {
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, null, null);
            SSLSocketFactory sf = ctx.getSocketFactory();
            MasqueTlsDialer.enableConscryptEngineSocket(sf);
            return sf;
        } catch (GeneralSecurityException ex) {
            throw new IOException("TLS context init failed: " + ex.getMessage(), ex);
        }
    }

    private static void verifyTlsPeerHost(String host, SSLSession session) throws IOException {
        try {
            Certificate[] certs = session.getPeerCertificates();
            if (certs != null && certs.length > 0 && certs[0] instanceof X509Certificate) {
                X509Certificate x509 = (X509Certificate) certs[0];
                Collection<List<?>> sans = x509.getSubjectAlternativeNames();
                if (sans != null) {
                    String lowerHost = host.toLowerCase(Locale.US);
                    for (List<?> entry : sans) {
                        if (entry != null && entry.size() >= 2 && Integer.valueOf(2).equals(entry.get(0))) {
                            String dns = String.valueOf(entry.get(1)).toLowerCase(Locale.US);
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

    private static String readHttp1ResponseBody(String phase, InputStream in) throws IOException {
        BufferedInputStream bis = new BufferedInputStream(in, 4096);
        String statusLine = readAsciiLine(bis);
        if (statusLine == null) {
            throw new EOFException("empty HTTP response");
        }
        String[] parts = statusLine.split(" ");
        int status = parts.length >= 2 ? parseIntOr(parts[1], -1) : -1;
        boolean chunked = false;
        int contentLength = -1;
        String line;
        while ((line = readAsciiLine(bis)) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String k = line.substring(0, colon).trim().toLowerCase(Locale.US);
            String v = line.substring(colon + 1).trim();
            if ("transfer-encoding".equals(k) && v.toLowerCase(Locale.US).contains("chunked")) {
                chunked = true;
            } else if ("content-length".equals(k)) {
                contentLength = parseIntOr(v, -1);
            }
        }
        if (status < 200 || status >= 300) {
            throw new IOException("phase=" + phase + " HTTP " + status);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
        byte[] buf = new byte[4096];
        if (chunked) {
            while (true) {
                String lenLine = readAsciiLine(bis);
                if (lenLine == null) break;
                int semi = lenLine.indexOf(';');
                if (semi >= 0) lenLine = lenLine.substring(0, semi);
                int chunkLen;
                try {
                    chunkLen = Integer.parseInt(lenLine.trim(), 16);
                } catch (NumberFormatException nfe) {
                    throw new IOException("invalid chunk length: " + lenLine, nfe);
                }
                if (chunkLen < 0 || chunkLen > MAX_HTTP_BODY_BYTES) {
                    throw new IOException("invalid chunk length: " + chunkLen);
                }
                if (chunkLen == 0) break;
                int rem = chunkLen;
                while (rem > 0) {
                    int n = bis.read(buf, 0, Math.min(buf.length, rem));
                    if (n < 0) throw new EOFException("truncated HTTP chunk");
                    out.write(buf, 0, n);
                    rem -= n;
                    if (out.size() > MAX_HTTP_BODY_BYTES) {
                        throw new IOException("HTTP API response too large");
                    }
                }
                readAsciiLine(bis);
            }
        } else if (contentLength >= 0) {
            int rem = Math.min(contentLength, MAX_HTTP_BODY_BYTES);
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
                if (out.size() > MAX_HTTP_BODY_BYTES) break;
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
            if (baos.size() < 8192) {
                baos.write(b);
            }
        }
        return baos.size() == 0 ? null : new String(baos.toByteArray(), StandardCharsets.US_ASCII);
    }

    /**
     * Mints a minimal RFC 5280 self-signed X.509v3 certificate ({@code CN=warp}, serial 1,
     * 24-hour validity, {@code ecdsa-with-SHA256}) accepted by SunJCE, Conscrypt, and Cloudflare
     * MASQUE mTLS edges.
     */
    static X509Certificate mintSelfSignedCert(PrivateKey privKey, byte[] subjectPublicKeyInfoDer)
            throws IOException {
        try {
            byte[] der = mintSelfSignedCertDer(privKey, subjectPublicKeyInfoDer);
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            return (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(der));
        } catch (GeneralSecurityException ex) {
            throw new IOException("Failed to mint MASQUE client X.509 certificate: "
                    + ex.getMessage(), ex);
        }
    }

    static byte[] mintSelfSignedCertDer(PrivateKey privKey, byte[] subjectPublicKeyInfoDer)
            throws GeneralSecurityException, IOException {
        byte[] sigAlg = new byte[]{
                0x30, 0x0a,
                0x06, 0x08, 0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x04, 0x03, 0x02
        }; // SEQUENCE { OID 1.2.840.10045.4.3.2 ecdsa-with-SHA256 }
        byte[] version = new byte[]{(byte) 0xa0, 0x03, 0x02, 0x01, 0x02}; // [0] EXPLICIT INTEGER 2 (v3)
        byte[] serial = new byte[]{0x02, 0x01, 0x01}; // INTEGER 1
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
        byte[] notBefore = derWrap(0x17,
                fmt.format(new Date(nowMs - 5L * 60_000L)).getBytes(StandardCharsets.US_ASCII));
        byte[] notAfter = derWrap(0x17,
                fmt.format(new Date(nowMs + 24L * 3600_000L)).getBytes(StandardCharsets.US_ASCII));
        ByteArrayOutputStream valBuf = new ByteArrayOutputStream(32);
        valBuf.write(notBefore);
        valBuf.write(notAfter);
        byte[] validity = derWrap(0x30, valBuf.toByteArray());

        ByteArrayOutputStream tbsInner = new ByteArrayOutputStream(256);
        tbsInner.write(version);
        tbsInner.write(serial);
        tbsInner.write(sigAlg);
        tbsInner.write(minimalDn);
        tbsInner.write(validity);
        tbsInner.write(minimalDn);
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

        ByteArrayOutputStream certInner = new ByteArrayOutputStream(
                tbsCert.length + sigAlg.length + sigBitString.length);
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
        } else if (len < 65_536) {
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

    private static boolean isCertNearExpiry(X509Certificate cert) {
        try {
            Date notAfter = cert.getNotAfter();
            if (notAfter == null) return false;
            return System.currentTimeMillis() >= (notAfter.getTime() - CERT_REFRESH_MARGIN_MS);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static long remainingMs(long deadlineNs) {
        return TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
    }

    static Integer parseIpv4HostOrder(String s) {
        if (isBlank(s)) return null;
        String trimmed = s.trim();
        if (trimmed.indexOf(':') >= 0) return null;
        String[] parts = trimmed.split("\\.");
        if (parts.length != 4) return null;
        int ip = 0;
        for (int i = 0; i < 4; i++) {
            int octet = parseIntOr(parts[i], -1);
            if (octet < 0 || octet > 255) return null;
            ip = (ip << 8) | octet;
        }
        return Integer.valueOf(ip);
    }

    static String formatIpv4HostOrder(int ip) {
        return ((ip >>> 24) & 0xff) + "."
                + ((ip >>> 16) & 0xff) + "."
                + ((ip >>> 8) & 0xff) + "."
                + (ip & 0xff);
    }

    static String extractInterfaceIpv4(String json) {
        if (isBlank(json)) return null;
        String ifaceObj = extractJsonObject(json, "interface");
        if (ifaceObj != null) {
            String addrsObj = extractJsonObject(ifaceObj, "addresses");
            if (addrsObj != null) {
                String v4 = extractJsonString(addrsObj, "v4");
                if (parseIpv4HostOrder(v4) != null) return v4.trim();
            }
            String directV4 = extractJsonString(ifaceObj, "v4");
            if (parseIpv4HostOrder(directV4) != null) return directV4.trim();
        }
        String addrsTop = extractJsonObject(json, "addresses");
        if (addrsTop != null) {
            String v4 = extractJsonString(addrsTop, "v4");
            if (parseIpv4HostOrder(v4) != null) return v4.trim();
        }
        return null;
    }

    public static String extractInterfaceIpv6(String json) {
        if (isBlank(json)) return null;
        String ifaceObj = extractJsonObject(json, "interface");
        if (ifaceObj != null) {
            String addrsObj = extractJsonObject(ifaceObj, "addresses");
            if (addrsObj != null) {
                String v6 = cleanIpv6Candidate(extractJsonString(addrsObj, "v6"));
                if (parseIpv6Bytes(v6) != null) return v6;
            }
            String directV6 = cleanIpv6Candidate(extractJsonString(ifaceObj, "v6"));
            if (parseIpv6Bytes(directV6) != null) return directV6;
        }
        String addrsTop = extractJsonObject(json, "addresses");
        if (addrsTop != null) {
            String v6 = cleanIpv6Candidate(extractJsonString(addrsTop, "v6"));
            if (parseIpv6Bytes(v6) != null) return v6;
        }
        return null;
    }

    private static String cleanIpv6Candidate(String raw) {
        if (isBlank(raw)) return null;
        String s = raw.trim();
        if (s.startsWith("[") && s.endsWith("]") && s.length() > 2) {
            s = s.substring(1, s.length() - 1).trim();
        }
        int slash = s.indexOf('/');
        if (slash > 0) {
            String prefix = s.substring(slash + 1).trim();
            int pVal = parseIntOr(prefix, -1);
            if (pVal >= 0 && pVal <= 128) {
                s = s.substring(0, slash).trim();
            }
        }
        return s;
    }

    /**
     * Pure-Java IPv6 literal parser (zero DNS lookups). Supports {@code ::} zero-compression,
     * full 8-group form, optional {@code [...]} brackets, and IPv4-embedded trailing quads.
     */
    public static byte[] parseIpv6Bytes(String raw) {
        if (isBlank(raw)) return null;
        String s = raw.trim();
        if (s.startsWith("[") && s.endsWith("]") && s.length() > 2) {
            s = s.substring(1, s.length() - 1).trim();
        }
        if (s.isEmpty() || s.indexOf(':') < 0 || s.indexOf('%') >= 0) {
            return null;
        }
        int dc = s.indexOf("::");
        int[] groups = new int[8];
        if (dc >= 0) {
            // Reject triple-colon ":::" and multiple "::" occurrences.
            if (s.indexOf("::", dc + 1) >= 0) {
                return null;
            }
            String left = s.substring(0, dc);
            String right = s.substring(dc + 2);
            int[] leftGroups = new int[8];
            int leftCount = 0;
            if (!left.isEmpty()) {
                leftCount = parseIpv6Groups(left, leftGroups, false);
                if (leftCount <= 0) return null;
            }
            int[] rightGroups = new int[8];
            int rightCount = 0;
            if (!right.isEmpty()) {
                rightCount = parseIpv6Groups(right, rightGroups, true);
                if (rightCount <= 0) return null;
            }
            if (leftCount + rightCount >= 8) {
                return null;
            }
            System.arraycopy(leftGroups, 0, groups, 0, leftCount);
            System.arraycopy(rightGroups, 0, groups, 8 - rightCount, rightCount);
        } else {
            int count = parseIpv6Groups(s, groups, true);
            if (count != 8) return null;
        }
        byte[] out = new byte[16];
        for (int i = 0; i < 8; i++) {
            out[i * 2] = (byte) ((groups[i] >>> 8) & 0xFF);
            out[i * 2 + 1] = (byte) (groups[i] & 0xFF);
        }
        return out;
    }

    private static int parseIpv6Groups(String part, int[] dst, boolean allowTrailingIpv4) {
        String[] tokens = part.split(":", -1);
        int count = 0;
        for (int i = 0; i < tokens.length; i++) {
            String tok = tokens[i];
            if (tok.isEmpty()) return -1;
            if (allowTrailingIpv4 && i == tokens.length - 1 && tok.indexOf('.') >= 0) {
                Integer v4 = parseIpv4HostOrder(tok);
                if (v4 == null || count + 2 > dst.length) return -1;
                int ip = v4.intValue();
                dst[count++] = (ip >>> 16) & 0xFFFF;
                dst[count++] = ip & 0xFFFF;
                continue;
            }
            int val = parseHexGroup(tok);
            if (val < 0 || count >= dst.length) return -1;
            dst[count++] = val;
        }
        return count;
    }

    private static int parseHexGroup(String tok) {
        int len = tok.length();
        if (len < 1 || len > 4) return -1;
        int val = 0;
        for (int i = 0; i < len; i++) {
            char c = tok.charAt(i);
            int d;
            if (c >= '0' && c <= '9') d = c - '0';
            else if (c >= 'a' && c <= 'f') d = 10 + (c - 'a');
            else if (c >= 'A' && c <= 'F') d = 10 + (c - 'A');
            else return -1;
            val = (val << 4) | d;
        }
        return val;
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

    static String encodeBase64(byte[] data) {
        if (data == null || data.length == 0) return "";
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

    static byte[] decodeBase64(String s) {
        if (s == null || s.isEmpty()) return new byte[0];
        ByteArrayOutputStream out = new ByteArrayOutputStream((s.length() * 3) / 4);
        int acc = 0;
        int bits = 0;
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

    private static int parseIntOr(String s, int fallback) {
        if (s == null) return fallback;
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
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
}
