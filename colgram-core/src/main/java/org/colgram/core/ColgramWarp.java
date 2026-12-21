package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONObject;

import java.security.SecureRandom;
import java.util.UUID;

/**
 * ColgramWarp — Cloudflare WARP identity, provisioned in-app.
 *
 * WARP is WireGuard over UDP to Cloudflare's edge. The official client is blocked by TSPU
 * (it pins engage.cloudflareclient.com:2408, which the DPI drops), but the registration API
 * is plain HTTPS on Cloudflare's own anycast and answers fine from inside Russia — measured
 * 2026-09-26: POST /reg returns a structured 400 in 0.8s from this network. So Colgram
 * registers its own device, keeps the keys, and hands the profile to the embedded
 * WireGuard userspace backend (com.wireguard.android:tunnel), with endpoint rotation across
 * the alternate UDP ports Cloudflare's edge answers on — the same trick the Oblivion /
 * warp-plus tools use. This class is the identity half; the transport half is
 * {@link ColgramWarpTunnel}.
 *
 * Why wire the peer over HTTPS here at all: without a registration there is no WARP session,
 * and every third-party "free config" generator is a third party that sees the identity.
 * One HTTPS POST to Cloudflare and the keys never leave the device.
 */
public final class ColgramWarp {

    private static final String TAG = "ColgramWarp";
    private static final String PREFS = "colgram_warp";
    private static final String KEY_PRIVATE = "private_key_b64";
    private static final String KEY_REGISTRATION = "registration_json";
    private static final String KEY_ENDPOINT_INDEX = "endpoint_index";
    /**
     * The addresses the endpoint name resolved to, newest first.
     *
     * <p>Why this exists, and it is measured. Cloudflare hands out an endpoint by NAME -
     * engage.cloudflareclient.com - and a WireGuard endpoint whose peer's address is a name does not
     * send its first initiation at all. Measured on the device, one variable at a time against the
     * same peer and the same tunnel: the profile as shipped sent nothing; adding a
     * persistent_keepalive_interval still sent nothing; adding that together with a LITERAL peer
     * address sent a real 148-byte initiation, and did so again on a second run. A name is not a
     * slower path to the same place, it is no path at all - which is why every run in this project
     * reported zero handshakes while the tunnel was up and the peer was healthy.
     *
     * <p>So the name is resolved here and the literal goes into the profile. And because Cloudflare's
     * addresses are anycast and change, a pinned address is a session with an expiry, so the address
     * rotates alongside the port rather than being pinned once.
     */
    private static final String KEY_ENDPOINT_IPS = "endpoint_ips";
    /** When the address list was last refreshed, so a stale one is not used for hours. */
    private static final String KEY_ENDPOINT_IPS_AT = "endpoint_ips_at";
    /** Anycast addresses rotate on the scale of hours; a day-old list is a list of dead ends. */
    private static final long ENDPOINT_IPS_TTL_MS = 6L * 60L * 60L * 1000L;
    /** A relay that carries WireGuard for us, for networks that drop Cloudflare's UDP. */
    private static final String KEY_RELAY_ADDRESS = "relay_address";
    private static final String KEY_RELAY_PORT = "relay_port";
    /** The relay's own WireGuard public key, which is NOT Cloudflare's. */
    private static final String KEY_RELAY_PUBLIC_KEY = "relay_public_key";
    private static final String KEY_RELAY_PRESHARED_KEY = "relay_preshared_key";

    /**
     * The enrolment API.
     *
     * <p>v0a4471, not the v0a2158 this used to name. The API answers 404 on the old version, and the
     * native MASQUE client registers against v0a4471, so the two halves of the app were asking for
     * different registrations of the same device.
     */
    private static final String REG_URL = "https://api.cloudflareclient.com/v0a4471/reg";

    /** Alternate UDP ports, newest first. Fallback and merged set so rotation covers all Cloudflare WARP ports. */
    private static final int[] ALTERNATE_PORTS = {
            2408, 500, 4500, 1701, 854, 859, 894, 908, 939, 987, 1074, 2371, 4198, 7156, 8854
    };

    /** Alternate MASQUE/QUIC/H2 ports ordered by RU ISP pass-through reliability. */
    private static final int[] MASQUE_PORTS = {
            443, 4500, 500, 8443, 4443, 8095, 2408, 1701, 854, 859, 894, 908, 939, 987, 1074, 2371, 4198, 7156, 8854
    };

    /** Multi-subnet Cloudflare WARP/MASQUE anycast IPv4 pool used when ISP DNS is blocked or poisoned. */
    private static final String[] FALLBACK_WARP_IPS = {
            "162.159.198.2", "162.159.198.1",
            "162.159.192.1", "162.159.192.2", "162.159.192.3", "162.159.192.7",
            "162.159.193.1", "162.159.193.2", "162.159.193.5", "162.159.193.10",
            "162.159.195.1", "162.159.195.2", "162.159.195.5", "162.159.195.10",
            "188.114.96.1", "188.114.96.2", "188.114.96.3", "188.114.96.7",
            "188.114.97.1", "188.114.97.2", "188.114.97.3", "188.114.97.7"
    };

    /** Live-verified Cloudflare enrolment API anycast IPv4 fallbacks (8.47.69.0 / 8.6.112.0 first). */
    private static final String[] FALLBACK_CLOUDFLARE_API_IPS = {
            "8.47.69.0", "8.6.112.0", "104.16.192.82", "104.16.24.84"
    };

    private static volatile int[] portCache = null;

    /** Returns a copy of the curated Cloudflare WARP alternate UDP port list. */
    public static int[] wireguardAlternatePorts() {
        return ALTERNATE_PORTS.clone();
    }

    /** Returns a copy of the curated Cloudflare MASQUE port list. */
    public static int[] masqueAlternatePorts() {
        return MASQUE_PORTS.clone();
    }

    /** Returns a copy of the curated multi-subnet Cloudflare WARP/MASQUE fallback IPv4 pool. */
    public static String[] fallbackWarpIps() {
        return FALLBACK_WARP_IPS.clone();
    }

    /** Returns a copy of the curated Cloudflare enrolment API fallback IPv4 pool. */
    public static String[] fallbackCloudflareApiIps() {
        return FALLBACK_CLOUDFLARE_API_IPS.clone();
    }

    /**
     * Validates that an IPv4 literal belongs to Cloudflare's public WARP/edge ranges and is NOT
     * a loopback, private, CGNAT, link-local, or ISP sinkhole/blockpage redirect address.
     */
    public static boolean isPlausibleCloudflareWarpIp(String ip) {
        if (ip == null) return false;
        String trimmed = ip.trim();
        if (trimmed.isEmpty() || trimmed.indexOf(':') >= 0) return false;
        String[] parts = trimmed.split("\\.");
        if (parts.length != 4) return false;
        int[] o = new int[4];
        for (int i = 0; i < 4; i++) {
            try {
                int v = Integer.parseInt(parts[i]);
                if (v < 0 || v > 255) return false;
                o[i] = v;
            } catch (NumberFormatException bad) {
                return false;
            }
        }
        if (o[0] == 0 || o[0] == 10 || o[0] == 127 || o[0] >= 224) return false;
        if (o[0] == 169 && o[1] == 254) return false;
        if (o[0] == 192 && o[1] == 168) return false;
        if (o[0] == 172 && o[1] >= 16 && o[1] <= 31) return false;
        if (o[0] == 100 && o[1] >= 64 && o[1] <= 127) return false;
        // Cloudflare WARP & Anycast edge public ranges:
        // 162.159.0.0/16, 188.114.96.0/20, 104.16.0.0/12, 172.64.0.0/13, 198.41.128.0/17,
        // plus live api.cloudflareclient.com anycast ranges 8.6.112.0/24 and 8.47.69.0/24.
        if (o[0] == 162 && o[1] == 159) return true;
        if (o[0] == 188 && o[1] == 114 && o[2] >= 96 && o[2] <= 111) return true;
        if (o[0] == 104 && o[1] >= 16 && o[1] <= 31) return true;
        if (o[0] == 172 && o[1] >= 64 && o[1] <= 71) return true;
        if (o[0] == 198 && o[1] == 41 && o[2] >= 128) return true;
        if (o[0] == 8 && o[1] == 6 && o[2] == 112) return true;
        if (o[0] == 8 && o[1] == 47 && o[2] == 69) return true;
        return false;
    }

    /**
     * Builds an ordered, deduplicated list of MASQUE {@code ip:port} edge candidates across
     * multiple Cloudflare WARP subnets and alternate ports. Respects {@code explicitOverride}
     * verbatim when the user configured a custom edge/relay.
     */
    public static String[] buildMasqueEdgeCandidates(String[] resolvedIps, String explicitOverride) {
        if (explicitOverride != null && !explicitOverride.trim().isEmpty()) {
            return new String[]{explicitOverride.trim()};
        }
        java.util.LinkedHashSet<String> edges = new java.util.LinkedHashSet<>();
        // Primary MASQUE edge & top alternate ports first (H3/QUIC + H2/TCP capable).
        String[] primaryEdges = {
                "162.159.198.2:443", "162.159.198.2:4500", "162.159.198.1:443",
                "162.159.198.2:500", "162.159.198.2:8443", "162.159.198.2:4443",
                "162.159.198.2:8095", "162.159.198.1:4500", "162.159.198.1:500"
        };
        for (String e : primaryEdges) edges.add(e);

        // Live DoH-resolved Cloudflare IPs paired with primary MASQUE ports.
        if (resolvedIps != null) {
            int[] livePorts = {443, 4500, 500, 2408, 8443};
            for (String raw : resolvedIps) {
                if (!isPlausibleCloudflareWarpIp(raw)) continue;
                String ip = raw.trim();
                for (int p : livePorts) {
                    edges.add(ip + ":" + p);
                }
            }
        }

        // Diverse subnet x port rotation across 162.159.192/193/195/198.x and 188.114.96/97.x
        // paired with Cloudflare WARP/MASQUE alternate ports so ISP per-subnet or per-port drops
        // rotate cleanly across distinct ranges.
        String[] subnetReps = {
                "162.159.192.1", "162.159.193.1", "162.159.195.1",
                "188.114.96.1", "188.114.97.1",
                "162.159.192.7", "162.159.193.10", "162.159.195.10",
                "188.114.96.7", "188.114.97.7"
        };
        for (int pIdx = 0; pIdx < MASQUE_PORTS.length; pIdx++) {
            int port = MASQUE_PORTS[pIdx];
            String ip = subnetReps[pIdx % subnetReps.length];
            edges.add(ip + ":" + port);
            String ip2 = subnetReps[(pIdx + 3) % subnetReps.length];
            edges.add(ip2 + ":" + port);
        }
        return edges.toArray(new String[0]);
    }

    /** Multi-endpoint/multi-port MASQUE candidate list for the current device/network. */
    public static String[] masqueEdgeCandidates(String explicitOverride) {
        return masqueEdgeCandidates(ColgramPythonEngine.appContext(), explicitOverride);
    }

    /** Context-aware MASQUE candidate list (safe for isolated :colgram_masque process where appContext() is null). */
    public static String[] masqueEdgeCandidates(Context ctx, String explicitOverride) {
        if (explicitOverride != null && !explicitOverride.trim().isEmpty()) {
            return new String[]{explicitOverride.trim()};
        }
        return buildMasqueEdgeCandidates(endpointIps(ctx), null);
    }

    /** Ports the edge answers WireGuard on, merging registration-advertised ports with all alternate WARP ports. */
    private static int[] endpointPorts() {
        if (portCache != null) return portCache;
        String reg = getRegistration();
        java.util.LinkedHashSet<Integer> unique = new java.util.LinkedHashSet<>();
        if (reg != null) {
            try {
                org.json.JSONArray ports = new org.json.JSONObject(reg)
                        .getJSONObject("config").getJSONArray("peers").getJSONObject(0)
                        .getJSONObject("endpoint").optJSONArray("ports");
                if (ports != null && ports.length() > 0) {
                    for (int i = 0; i < ports.length(); i++) {
                        int port = ports.optInt(i, 2408);
                        if (port > 0 && port <= 65535) unique.add(port);
                    }
                }
            } catch (Throwable ignored) {}
        }
        for (int port : ALTERNATE_PORTS) {
            unique.add(port);
        }
        int[] out = new int[unique.size()];
        int i = 0;
        for (Integer port : unique) out[i++] = port;
        if (reg != null) {
            portCache = out;
        }
        return out;
    }

    /** Number of distinct endpoint attempts advertised by Cloudflare for this registration. */
    public static int endpointPortCount() {
        return Math.max(1, endpointPorts().length);
    }

    /**
     * The endpoint's addresses, as literals, resolved through {@link ColgramDohResolver}.
     *
     * <p>Cached in the same preferences as the registration and refreshed on a short TTL, because
     * an anycast list that is cached for hours is a list of addresses that have moved. A resolution
     * that returns nothing is NOT cached as an empty result - that would turn a transient DNS
     * failure into a feature that stays broken until the app is cleared - so a failure falls through
     * to the system resolver and then to the name itself, which is where the profile builder's
     * documented no-send behaviour lives.
     */
    private static String[] endpointIps() {
        return endpointIps(ColgramPythonEngine.appContext());
    }

    private static String[] endpointIps(Context ctx) {
        if (ctx == null) ctx = ColgramPythonEngine.appContext();
        SharedPreferences prefs = ctx == null ? null : ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        java.util.LinkedHashSet<String> unique = new java.util.LinkedHashSet<>();
        long now = System.currentTimeMillis();
        boolean usedCache = false;
        if (prefs != null) {
            long at = ColgramConfig.safeGetLong(prefs, KEY_ENDPOINT_IPS_AT, 0L);
            if (at > 0 && now - at < ENDPOINT_IPS_TTL_MS) {
                String cached = ColgramConfig.safeGetString(prefs, KEY_ENDPOINT_IPS, null);
                if (cached != null && !cached.trim().isEmpty()) {
                    for (String ip : cached.split(",")) {
                        if (isPlausibleCloudflareWarpIp(ip)) {
                            unique.add(ip.trim());
                        }
                    }
                    usedCache = !unique.isEmpty();
                }
            }
        }
        if (!usedCache) {
            String host = endpointHost();
            if (host != null && !host.trim().isEmpty()) {
                java.net.InetAddress[] resolved = null;
                try {
                    // DoH first to avoid ISP-poisoned DNS; validate every IP against Cloudflare ranges.
                    resolved = ColgramDohResolver.resolve(host);
                    if (resolved == null || resolved.length == 0) {
                        resolved = ColgramDohResolver.resolveOrSystem(host);
                    }
                } catch (Throwable ignored) {}
                if (resolved != null) {
                    for (java.net.InetAddress address : resolved) {
                        if (address == null) continue;
                        String ip = address.getHostAddress();
                        if (isPlausibleCloudflareWarpIp(ip)) {
                            unique.add(ip.trim());
                        }
                    }
                }
                if (!unique.isEmpty() && prefs != null) {
                    String[] liveOnly = unique.toArray(new String[0]);
                    prefs.edit().putString(KEY_ENDPOINT_IPS, String.join(",", liveOnly))
                            .putLong(KEY_ENDPOINT_IPS_AT, now).apply();
                    Log.i(TAG, "the WARP endpoint name resolved to " + liveOnly.length + " address(es): "
                            + String.join(",", liveOnly));
                }
            }
        }
        // Always append curated multi-subnet Cloudflare WARP anycast IPs so rotation never
        // starves when ISP DNS is blocked or poisoned.
        for (String fallbackIp : FALLBACK_WARP_IPS) {
            unique.add(fallbackIp);
        }
        return unique.toArray(new String[0]);
    }

    /** How many endpoint addresses are available to rotate through right now. */
    public static int endpointAddressCount() {
        return Math.max(1, endpointIps().length);
    }

    /**
     * The address the profile should carry, chosen by the same counter that picks the port.
     *
     * <p>Read without advancing, so a profile and the port it uses stay on the same combination.
     */
    public static String currentEndpointAddress() {
        String[] ips = endpointIps();
        if (ips.length == 0) return null;
        Context ctx = ColgramPythonEngine.appContext();
        SharedPreferences prefs = ctx == null ? null : ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int i = prefs != null ? ColgramConfig.safeGetInt(prefs, KEY_ENDPOINT_INDEX, 0) : 0;
        return ips[Math.floorMod(i / Math.max(1, endpointPorts().length), ips.length)];
    }

    /** Advances the shared (address, port) rotation cursor by exactly 1 step without double-incrementing. */
    public static synchronized void advanceEndpointIndex() {
        Context ctx = ColgramPythonEngine.appContext();
        SharedPreferences prefs = ctx == null ? null : ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (prefs != null) {
            int i = ColgramConfig.safeGetInt(prefs, KEY_ENDPOINT_INDEX, 0);
            prefs.edit().putInt(KEY_ENDPOINT_INDEX, i + 1).apply();
        }
    }

    /**
     * The next address to try, advancing the counter shared with the port rotation.
     *
     * <p>One counter for both, deliberately: the product of addresses and ports is what actually
     * has to be walked, and two counters would walk the same pair twice and skip another.
     */
    public static synchronized String nextEndpointAddress() {
        String[] ips = endpointIps();
        if (ips.length == 0) return null;
        Context ctx = ColgramPythonEngine.appContext();
        SharedPreferences prefs = ctx == null ? null : ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int i = prefs != null ? ColgramConfig.safeGetInt(prefs, KEY_ENDPOINT_INDEX, 0) : 0;
        int chosen = Math.floorMod(i / Math.max(1, endpointPorts().length), ips.length);
        if (prefs != null) prefs.edit().putInt(KEY_ENDPOINT_INDEX, i + 1).apply();
        return ips[chosen];
    }

    /** Cloudflare's WireGuard peer key for every WARP registration. */
    public static final String WARP_PEER_PUBLIC_KEY = "bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=";

    private static volatile String cachedRegistration = null;
    private static volatile String cachedPrivateKey = null;

    private ColgramWarp() {}

    public static boolean isRegistered() {
        String reg = getRegistration();
        return reg != null && !reg.isEmpty();
    }

    public static String getRegistration() {
        if (cachedRegistration != null) return cachedRegistration;
        Context ctx = ColgramPythonEngine.appContext();
        if (ctx == null) return null;
        cachedRegistration = ColgramConfig.safeGetString(
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE), KEY_REGISTRATION, null);
        return cachedRegistration;
    }

    public static String getPrivateKey() {
        if (cachedPrivateKey != null) return cachedPrivateKey;
        Context ctx = ColgramPythonEngine.appContext();
        if (ctx == null) return null;
        cachedPrivateKey = ColgramConfig.safeGetString(
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE), KEY_PRIVATE, null);
        return cachedPrivateKey;
    }

    public static void deleteRegistration(Context ctx) {
        cachedRegistration = null;
        cachedPrivateKey = null;
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply();
    }

    /**
     * Register this device with WARP and persist the result.
     *
     * Network call — run off the main thread. Everything goes through {@link ColgramHttp},
     * so the registration survives the same filtered network the rest of the app does.
     *
     * @throws Exception with a human-readable message when Cloudflare refuses or is unreachable
     */
    public static synchronized void register(Context ctx) throws Exception {
        if (ctx == null) throw new Exception("нет контекста приложения");
        // One identity per device: re-registering would orphan the previous account.
        if (isRegistered()) return;

        byte[] privateKey = new byte[32];
        new SecureRandom().nextBytes(privateKey);
        byte[] publicKey = X25519.publicKey(privateKey);
        String pubB64 = android.util.Base64.encodeToString(publicKey, android.util.Base64.NO_WRAP);
        String privB64 = android.util.Base64.encodeToString(privateKey, android.util.Base64.NO_WRAP);

        JSONObject body = new JSONObject();
        body.put("fcm_token", "");
        body.put("install_id", "");
        body.put("tos", "2024-06-01T00:00:00.000Z");
        body.put("model", "Android");
        body.put("serial_number", UUID.randomUUID().toString());
        body.put("language", "en_US");
        body.put("locale", "en_US");
        body.put("region", "US");
        body.put("warp_enabled", true);
        body.put("enabled", true);
        body.put("device_type", "Android");
        body.put("key", pubB64);

        // Ensure Colgram's local DPI bypass and DoH resolver are warm BEFORE dialing
        // api.cloudflareclient.com so RU TSPU DNS poisoning and SNI drops never fail registration.
        prepareBypassForRegistration();
        ColgramHttp.Response r;
        try {
            r = ColgramHttp.post(REG_URL, body.toString(), null);
        } catch (java.io.IOException firstFailure) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Регистрация WARP отменена");
            }
            Log.w(TAG, "WARP registration attempt 1 failed (" + firstFailure.getMessage()
                    + "); refreshing DoH/DPI bypass and retrying");
            try {
                ColgramDohResolver.onNetworkChanged();
                if (!ColgramDpiBypass.wasExplicitlyStopped()) {
                    ColgramDpiBypass.restartIfDeadAndWait(2_000L);
                }
                ColgramDohResolver.resolve("api.cloudflareclient.com");
            } catch (Throwable ignored) {}
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Регистрация WARP отменена");
            }
            r = ColgramHttp.post(REG_URL, body.toString(), null);
        }
        if (r.code == 409) throw new Exception("устройство уже зарегистрировано");
        if (r.code == 429) throw new Exception("Cloudflare ограничил запросы, попробуйте позже");
        if (r.code < 200 || r.code >= 300) {
            throw new Exception("Cloudflare ответил HTTP " + r.code);
        }
        JSONObject resp = new JSONObject(r.body);
        if (resp.optJSONObject("config") == null
                || resp.optJSONObject("config").optJSONArray("peers") == null) {
            throw new Exception("ответ без конфигурации туннеля");
        }
        if (reservedBytes(resp) == null) {
            throw new Exception("Cloudflare не вернул трёхбайтовый client_id для WARP");
        }

        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_PRIVATE, privB64)
                .putString(KEY_REGISTRATION, resp.toString())
                .apply();
        cachedPrivateKey = privB64;
        cachedRegistration = resp.toString();
        portCache = null;
        Log.i(TAG, "WARP registration stored (account " + resp.optString("id") + ")");
    }

    /** Ensures DoH and local DPI bypass are ready so WARP API enrolment survives RU TSPU filtering. */
    private static void prepareBypassForRegistration() {
        try {
            if (!ColgramDpiBypass.wasExplicitlyStopped() && !ColgramDpiBypass.isBound()) {
                ColgramDpiBypass.startImmediately();
                ColgramDpiBypass.awaitReady(2_500L);
            }
        } catch (Throwable ignored) {}
        try {
            ColgramDohResolver.resolve("api.cloudflareclient.com");
        } catch (Throwable ignored) {}
    }

    /** The endpoint host Cloudflare assigned this registration (usually engage.cloudflareclient.com). */
    public static String endpointHost() {
        String reg = getRegistration();
        if (reg == null) return "engage.cloudflareclient.com";
        try {
            JSONObject cfg = new JSONObject(reg).optJSONObject("config");
            if (cfg != null && cfg.optJSONArray("peers") != null
                    && cfg.getJSONArray("peers").length() > 0) {
                JSONObject ep = cfg.getJSONArray("peers").getJSONObject(0).optJSONObject("endpoint");
                if (ep != null) {
                    String host = ep.optString("host", "");
                    if (host.contains(":")) host = host.substring(0, host.indexOf(':'));
                    if (!host.isEmpty()) return host;
                }
            }
        } catch (Throwable ignored) {}
        return "engage.cloudflareclient.com";
    }

    /** The 3 reserved bytes Cloudflare assigns this identity, or null for none. */
    public static String reservedHex() {
        byte[] reserved = reservedBytes();
        if (reserved == null) return null;
        StringBuilder sb = new StringBuilder(6);
        for (byte b : reserved) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    /**
     * The interface addresses Cloudflare assigned, as "v4,v6" without prefix lengths.
     *
     * The engine's WireGuard endpoint takes these itself, so the profile builder needs them
     * separately from the wg-quick text: the endpoint adds the /32 and /128 that the quick
     * format would have spelled out, and getting that wrong is a config the engine refuses.
     */
    public static String interfaceAddresses() {
        String reg = getRegistration();
        if (reg == null || reg.isEmpty()) return null;
        try {
            JSONObject addrs = new JSONObject(reg).getJSONObject("config")
                    .getJSONObject("interface").getJSONObject("addresses");
            String v4 = addrs.optString("v4", "").trim();
            String v6 = addrs.optString("v6", "").trim();
            if (v4.isEmpty() && v6.isEmpty()) return null;
            if (v6.isEmpty()) return v4;
            if (v4.isEmpty()) return "" + v6;
            return v4 + "," + v6;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Cloudflare places this 24-bit client identifier in WireGuard's reserved header bytes. */
    public static byte[] reservedBytes() {
        String reg = getRegistration();
        if (reg == null || reg.isEmpty()) return null;
        try {
            return reservedBytes(new JSONObject(reg));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] reservedBytes(JSONObject registration) {
        try {
            JSONObject config = registration.optJSONObject("config");
            String clientId = config == null ? "" : config.optString("client_id", "");
            if (clientId.isEmpty()) clientId = registration.optString("client_id", "");
            if (!clientId.isEmpty()) {
                byte[] bytes = android.util.Base64.decode(clientId, android.util.Base64.NO_WRAP);
                if (bytes.length == 3) return bytes;
            }
            org.json.JSONArray reserved = config == null ? null : config.optJSONArray("reserved");
            if (reserved == null) reserved = registration.optJSONArray("reserved");
            if (reserved == null || reserved.length() != 3) return null;
            byte[] bytes = new byte[3];
            for (int i = 0; i < bytes.length; i++) {
                int value = reserved.optInt(i, -1);
                if (value < 0 || value > 255) return null;
                bytes[i] = (byte) value;
            }
            return bytes;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Next UDP port to try, in rotation. Persisted so a working port survives restarts. */
    public static synchronized int nextEndpointPort() {
        Context ctx = ColgramPythonEngine.appContext();
        SharedPreferences prefs = ctx == null ? null : ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int i = prefs != null ? ColgramConfig.safeGetInt(prefs, KEY_ENDPOINT_INDEX, 0) : 0;
        int[] ports = endpointPorts();
        int port = ports[Math.floorMod(i, ports.length)];
        if (prefs != null) prefs.edit().putInt(KEY_ENDPOINT_INDEX, i + 1).apply();
        return port;
    }

    public static int currentEndpointPort() {
        Context ctx = ColgramPythonEngine.appContext();
        SharedPreferences prefs = ctx == null ? null : ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int i = prefs != null ? ColgramConfig.safeGetInt(prefs, KEY_ENDPOINT_INDEX, 0) : 0;
        int[] ports = endpointPorts();
        return ports[Math.floorMod(i, ports.length)];
    }

    /**
     * Point WARP at a relay instead of Cloudflare's own ingress.
     *
     * On a network that drops Cloudflare's UDP there is no port, no protocol version and no
     * client-side trick that reaches the real endpoint: WireGuard has no TCP transport, and
     * measured on this device every endpoint is silent while UDP itself is alive. What works is
     * a relay the user runs elsewhere, which accepts the WireGuard handshake over TCP and
     * forwards it to Cloudflare. The relay's public key is its own, not WARP's, which is why it
     * is configured here rather than reused.
     *
     * Empty values clear the relay and return to Cloudflare directly.
     */
    public static boolean setRelay(String address, int port, String publicKey,
                                  String presharedKey) {
        Context ctx = ColgramPythonEngine.appContext();
        if (ctx == null) return false;
        SharedPreferences.Editor editor =
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
        if (address == null || address.trim().isEmpty() || port <= 0) {
            editor.remove(KEY_RELAY_ADDRESS).remove(KEY_RELAY_PORT)
                    .remove(KEY_RELAY_PUBLIC_KEY).remove(KEY_RELAY_PRESHARED_KEY);
        } else {
            editor.putString(KEY_RELAY_ADDRESS, address.trim()).putInt(KEY_RELAY_PORT, port);
            putOrRemove(editor, KEY_RELAY_PUBLIC_KEY, publicKey);
            putOrRemove(editor, KEY_RELAY_PRESHARED_KEY, presharedKey);
        }
        // commit(), not apply(). apply() returns before the write has landed, and everything this
        // method enables reads the values back immediately: the profile builder calls relayPublicKey()
        // to pin the peer. With apply() the read can beat the write, the profile goes out carrying
        // Cloudflare's peer key while naming the relay's address, and the relay rejects the
        // handshake - which is indistinguishable, from the outside, from a relay that is simply
        // broken. Measured on the device, as a profile that named the relay and then failed the
        // assertion that it carries the relay's key.
        editor.commit();
        // The port list is cached; a relay has to take effect on the next start.
        portCache = null;
        return true;
    }

    private static void putOrRemove(SharedPreferences.Editor editor, String key, String value) {
        if (value == null || value.trim().isEmpty()) {
            editor.remove(key);
        } else {
            editor.putString(key, value.trim());
        }
    }

    public static boolean hasRelay() {
        return relayAddress() != null;
    }

    /**
     * A relay is only usable when its WireGuard key is here too.
     *
     * <p>{@link #hasRelay()} asks about the address alone, which is enough to decide that traffic
     * should go somewhere other than Cloudflare. It is NOT enough to build a profile that connects:
     * the peer has to be pinned to the relay's own public key, and with that key missing the builder
     * falls back to the well-known Cloudflare one, producing a profile that names the relay and can
     * never complete a handshake with it. So anything that decides whether to build a relay profile
     * asks this instead, and a half-configured relay is treated as no relay rather than as a broken
     * one.
     */
    public static boolean hasUsableRelay() {
        String key = relayPublicKey();
        return hasRelay() && key != null && !key.trim().isEmpty();
    }

    public static String relayAddress() {
        Context ctx = ColgramPythonEngine.appContext();
        if (ctx == null) return null;
        String address = ColgramConfig.safeGetString(
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE), KEY_RELAY_ADDRESS, null);
        return address == null || address.trim().isEmpty() ? null : address.trim();
    }

    public static int relayPort() {
        Context ctx = ColgramPythonEngine.appContext();
        return ctx == null ? 0
                : ColgramConfig.safeGetInt(
                        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE), KEY_RELAY_PORT, 0);
    }

    public static String relayPublicKey() {
        Context ctx = ColgramPythonEngine.appContext();
        return ctx == null ? null : ColgramConfig.safeGetString(
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE), KEY_RELAY_PUBLIC_KEY, null);
    }

    public static String relayPresharedKey() {
        Context ctx = ColgramPythonEngine.appContext();
        return ctx == null ? null : ColgramConfig.safeGetString(
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE), KEY_RELAY_PRESHARED_KEY, null);
    }

    /** A short description for the settings row, so it never claims a relay it does not have. */
    public static String relaySummary() {
        String address = relayAddress();
        return address == null ? null : address + ":" + relayPort();
    }

    /**
     * X25519 (RFC 7748) on BigInteger.
     *
     * Why not java.security: "X25519" KeyAgreement only exists on API 33+, and Conscrypt's
     * is not guaranteed on OEM builds below that. Key generation happens once per device,
     * so a plain RFC 7748 Montgomery ladder costs nothing in practice and runs everywhere.
     * Only the client-side half lives here — the tunnel's own handshake is done by the
     * WireGuard backend, which has its own implementation.
     */
    public static final class X25519 {
        private static final java.math.BigInteger P =
                java.math.BigInteger.TWO.pow(255).subtract(java.math.BigInteger.valueOf(19));
        private static final java.math.BigInteger A24 =
                java.math.BigInteger.valueOf(121665);

        private X25519() {}

        /** Public key = scalar multiply of the base point (u = 9) by the private scalar. */
        public static byte[] publicKey(byte[] privateKey32) {
            byte[] base = new byte[32];
            base[0] = 9;
            return scalarMult(privateKey32, base);
        }

        public static byte[] scalarMult(byte[] scalar32, byte[] uCoordinate32) {
            java.math.BigInteger k = decodeScalar(scalar32);
            java.math.BigInteger u = decodeUCoordinate(uCoordinate32);
            java.math.BigInteger x1 = u;
            java.math.BigInteger x2 = java.math.BigInteger.ONE;
            java.math.BigInteger z2 = java.math.BigInteger.ZERO;
            java.math.BigInteger x3 = x1;
            java.math.BigInteger z3 = java.math.BigInteger.ONE;
            boolean swap = false;
            for (int t = 254; t >= 0; --t) {
                boolean kt = k.testBit(t);
                if (swap != kt) {
                    java.math.BigInteger tx = x2; x2 = x3; x3 = tx;
                    java.math.BigInteger tz = z2; z2 = z3; z3 = tz;
                }
                swap = kt;
                java.math.BigInteger a = x2.add(z2).mod(P);
                java.math.BigInteger aa = a.multiply(a).mod(P);
                java.math.BigInteger b = x2.subtract(z2).mod(P);
                java.math.BigInteger bb = b.multiply(b).mod(P);
                java.math.BigInteger e = aa.subtract(bb).mod(P);
                java.math.BigInteger c = x3.add(z3).mod(P);
                java.math.BigInteger d = x3.subtract(z3).mod(P);
                java.math.BigInteger da = d.multiply(a).mod(P);
                java.math.BigInteger cb = c.multiply(b).mod(P);
                x3 = da.add(cb).modPow(java.math.BigInteger.ONE, P).pow(2).mod(P);
                z3 = x1.multiply(da.subtract(cb).pow(2)).mod(P);
                x2 = aa.multiply(bb).mod(P);
                z2 = e.multiply(aa.add(A24.multiply(e))).mod(P);
            }
            if (swap) {
                java.math.BigInteger tx = x2; x2 = x3; x3 = tx;
                java.math.BigInteger tz = z2; z2 = z3; z3 = tz;
            }
            java.math.BigInteger res = x2.multiply(z2.modPow(P.subtract(java.math.BigInteger.TWO), P)).mod(P);
            return encodeU(res);
        }

        private static java.math.BigInteger decodeScalar(byte[] s) {
            byte[] k = s.clone();
            k[0] &= 248;
            k[31] &= 127;
            k[31] |= 64;
            return littleEndian(k);
        }

        private static java.math.BigInteger decodeUCoordinate(byte[] u) {
            byte[] copy = u.clone();
            copy[31] &= 127; // mask the high bit; RFC 7748 §5 for 25519
            return littleEndian(copy);
        }

        private static byte[] encodeU(java.math.BigInteger v) {
            byte[] out = new byte[32];
            byte[] le = v.toByteArray();
            // BigInteger.toByteArray is big-endian with a possible sign byte; reverse into LE.
            int j = 0;
            for (int i = le.length - 1; i >= 0 && j < 32; i--) out[j++] = le[i];
            return out;
        }

        private static java.math.BigInteger littleEndian(byte[] in) {
            byte[] be = new byte[in.length];
            for (int i = 0; i < in.length; i++) be[i] = in[in.length - 1 - i];
            return new java.math.BigInteger(1, be);
        }
    }
}
