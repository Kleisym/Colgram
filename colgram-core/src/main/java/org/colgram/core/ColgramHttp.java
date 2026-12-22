package org.colgram.core;

import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

/**
 * ColgramHttp — HTTP GET with a relay fallback.
 *
 * Why this exists: on the network Colgram is developed against, whole IP ranges are dropped
 * silently while ordinary internet still works. That is per-address blocking, so DNS-over-HTTPS
 * does not help - the name resolves fine and the connection to the answer is what dies. Measured
 * on 2026-09-22: api.mail.tm resolves to 49.12.20.211 and times out at TCP, while
 * api.guerrillamail.com on another address answers in 243 ms.
 *
 * The way through a per-IP block without a VPN is a relay, and Colgram already harvests hundreds
 * of public SOCKS5 proxies. This class uses them: direct first, then the proxy the user applied,
 * then the pool. Every attempt is reported, so a failure says which hosts were unreachable
 * instead of returning nothing.
 *
 * Only SOCKS5 can be used this way. A plain Java HttpURLConnection cannot tunnel through an
 * MTProto or a WebSocket proxy - those are understood by tgnet, not by the JDK - so when the
 * applied proxy is one of those, the pool's SOCKS5 entries are what carry the request.
 */
public final class ColgramHttp {

    private static final String TAG = "ColgramHttp";
    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int READ_TIMEOUT_MS = 12000;
    private static final int MAX_REDIRECT_HOPS = 6;
    /** Public source feeds are expendable; one stalled mirror must not stall the entire refresh. */
    private static final int FAST_CONNECT_TIMEOUT_MS = 1800;
    private static final int FAST_READ_TIMEOUT_MS = 2800;
    private static final int MAX_FAST_RELAY_ATTEMPTS = 2;
    private static final int MAX_CONNECT_BODY_BYTES = 8 * 1024 * 1024;
    private static final int MAX_FEED_BYTES = 1024 * 1024;
    /** How many relay candidates one request is allowed to walk before giving up. */
    private static final int MAX_RELAY_ATTEMPTS = 4;

    private ColgramHttp() {}

    /** Response plus the HTTP status, because callers need to tell 4xx from a transport failure. */
    public static final class Response {
        public final int code;
        public final String body;

        Response(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }

    private static boolean isLocalBypassSuspendedForExternalVpn() {
        try {
            if (isExternalAnonymizingVpnActive() || ColgramDpiBypass.isOverlayVpnActive()) {
                return true;
            }
            android.content.Context ctx = ColgramProxyManager.getAppContext();
            return ctx != null && ColgramProxyManager.hasExternalSystemVpn(ctx);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean preferProxyFirst() {
        String relayUrl = ColgramConfig.getRelayUrl();
        boolean externalVpn = isLocalBypassSuspendedForExternalVpn();
        boolean hasExplicitRemoteRoute = false;
        if (ColgramProxyManager.hasActiveRouteForUi()) {
            ColgramProxyManager.ProxyItem active = ColgramProxyManager.getCurrentActiveProxy();
            hasExplicitRemoteRoute = !externalVpn || (active != null && !active.isLocalDpi());
        }
        return ColgramConfig.isStrictProxySecurityEnabled()
                || ColgramConfig.isMaxAnonymityEnabled()
                || (!externalVpn && ColgramDpiBypass.isBound())
                || hasExplicitRemoteRoute
                || (relayUrl != null && !relayUrl.trim().isEmpty());
    }

    /**
     * True when an external anonymizing VPN (WARP, sing-box subscription VPN, or non-Colgram
     * system VPN — explicitly NOT Colgram's local DPI VPN) is currently active.
     */
    public static boolean isExternalAnonymizingVpnActive() {
        try {
            if (ColgramWarpTunnel.isConnected() || ColgramWarpTunnel.isUp()) {
                return true;
            }
        } catch (Throwable ignored) {}
        android.content.Context ctx = null;
        try {
            ctx = ColgramProxyManager.getAppContext();
        } catch (Throwable ignored) {}
        if (ctx == null) {
            try {
                ctx = ColgramPythonEngine.appContext();
            } catch (Throwable ignored) {}
        }
        if (ctx != null) {
            try {
                Class<?> vpnCls = Class.forName("org.colgram.singbox.ColgramVpnService");
                Object st = vpnCls.getMethod("status", String.class)
                        .invoke(null, ColgramSubscriptionStore.profileLocation(ctx));
                if ("running".equals(st)) {
                    return true;
                }
            } catch (Throwable ignored) {}
            try {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                    android.net.ConnectivityManager cm =
                            (android.net.ConnectivityManager) ctx.getSystemService(
                                    android.content.Context.CONNECTIVITY_SERVICE);
                    if (cm != null) {
                        android.net.Network activeNet = cm.getActiveNetwork();
                        if (activeNet != null) {
                            android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(activeNet);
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
                                if (ownerClass < 0) {
                                    return true;
                                }
                                if (ownerClass == 0) {
                                    String sysSt = ColgramCallSocksTunnel.systemDpiStatus(ctx);
                                    boolean ownLive = ColgramDpiBypass.activeSystemDpiVpn() != null
                                            || "starting".equals(sysSt)
                                            || "running".equals(sysSt)
                                            || "stopping".equals(sysSt);
                                    if (!ownLive) {
                                        return true;
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        return false;
    }

    /** True when a redirect downgrades from HTTPS to a non-HTTPS scheme. */
    static boolean isRedirectDowngrade(URL from, URL to) {
        return from != null && to != null
                && "https".equalsIgnoreCase(from.getProtocol())
                && !"https".equalsIgnoreCase(to.getProtocol());
    }

    /** True when both URLs match in scheme, host (case-insensitive), and effective port. */
    static boolean isSameOrigin(URL a, URL b) {
        if (a == null || b == null) return false;
        String pa = a.getProtocol();
        String pb = b.getProtocol();
        if (pa == null || !pa.equalsIgnoreCase(pb)) return false;
        String ha = a.getHost();
        String hb = b.getHost();
        if (ha == null || !ha.equalsIgnoreCase(hb)) return false;
        int portA = a.getPort() > 0 ? a.getPort() : a.getDefaultPort();
        int portB = b.getPort() > 0 ? b.getPort() : b.getDefaultPort();
        return portA == portB;
    }

    /**
     * Preserves {@code currentBearer} across an HTTP redirect ONLY when the target stays on the
     * exact same origin and never downgrades from HTTPS; strips it otherwise.
     */
    static String bearerForRedirect(URL from, URL to, String currentBearer) {
        if (currentBearer == null || currentBearer.isEmpty()) return null;
        if (isRedirectDowngrade(from, to) || !isSameOrigin(from, to)) {
            return null;
        }
        return currentBearer;
    }

    /**
     * GET a URL, routing through active proxy/DPI tunnel first when configured or strict mode is
     * active, falling back through relays or direct DoH-pinned route only when permitted.
     */
    public static Response get(String urlStr) throws IOException {
        return executeWithRelays(urlStr, null, null);
    }

    static String acceptHeaderForUrl(String urlStr, String explicitAccept) {
        if (explicitAccept != null && !explicitAccept.isEmpty()) return explicitAccept;
        if (urlStr != null) {
            String host = hostOf(urlStr).toLowerCase(java.util.Locale.US);
            if ("api.github.com".equals(host)) {
                return "application/vnd.github+json";
            }
            String low = urlStr.toLowerCase(java.util.Locale.US);
            if (low.endsWith(".atom") || low.contains(".atom?") || low.endsWith(".xml") || low.contains(".xml?")) {
                return "application/atom+xml, application/xml, text/xml;q=0.9, */*;q=0.8";
            }
        }
        return "application/json";
    }

    private static boolean isRateLimitedGithubApi(String urlStr, Response r) {
        if (r == null || (r.code != 403 && r.code != 429)) return false;
        return "api.github.com".equalsIgnoreCase(hostOf(urlStr));
    }

    private static Response executeWithRelays(String urlStr, String jsonBody, String bearer) throws IOException {
        List<String> attempts = new ArrayList<>();
        boolean botTokenUrl = ColgramSessionHygiene.isBotApiTokenUrl(urlStr);
        if (!ColgramConfig.isMaxAnonymityEnabled()
                && !isLocalBypassSuspendedForExternalVpn()
                && ColgramConfig.isDpiBypassEnabled()
                && !ColgramDpiBypass.wasExplicitlyStopped()
                && !ColgramDpiBypass.isBound()) {
            try {
                ColgramDpiBypass.startImmediately();
            } catch (Throwable ignored) {}
        }
        boolean proxyFirst = preferProxyFirst();
        Response rateLimitedFallback = null;
        boolean strictNoDirect = ColgramConfig.isMaxAnonymityEnabled()
                || (botTokenUrl && ColgramConfig.isStrictProxySecurityEnabled());
        if (!proxyFirst && !strictNoDirect) {
            try {
                Response directResp = open(urlStr, null, jsonBody, bearer);
                if (!isRateLimitedGithubApi(urlStr, directResp)) return directResp;
                rateLimitedFallback = directResp;
                attempts.add("напрямую: HTTP " + directResp.code);
            } catch (Throwable t) {
                attempts.add("напрямую: " + ColgramSessionHygiene.redactBotToken(reason(t)));
            }
        }

        if (!botTokenUrl) {
            Response configured = viaConfiguredRelay(urlStr, jsonBody, bearer, attempts);
            if (configured != null) {
                if (!isRateLimitedGithubApi(urlStr, configured)) return configured;
                if (rateLimitedFallback == null) rateLimitedFallback = configured;
            }
        }

        List<ColgramProxyManager.ProxyItem> relays = relayCandidatesForUrl(urlStr);
        int used = 0;
        for (ColgramProxyManager.ProxyItem relay : relays) {
            if (used++ >= MAX_RELAY_ATTEMPTS) break;
            try {
                Response r = open(urlStr, relay, jsonBody, bearer);
                if (isRateLimitedGithubApi(urlStr, r)) {
                    if (rateLimitedFallback == null) rateLimitedFallback = r;
                    attempts.add(relay.address + ":" + relay.port + " -> HTTP " + r.code);
                    continue;
                }
                Log.i(TAG, "fetched " + hostOf(urlStr) + " through relay " + relay.address
                        + ":" + relay.port);
                return r;
            } catch (Throwable t) {
                attempts.add(relay.address + ":" + relay.port + " -> "
                        + ColgramSessionHygiene.redactBotToken(reason(t)));
            }
        }
        if (!botTokenUrl) {
            Response tunneled = viaConnectRelays(urlStr, jsonBody, bearer, attempts);
            if (tunneled != null) {
                if (!isRateLimitedGithubApi(urlStr, tunneled)) return tunneled;
                if (rateLimitedFallback == null) rateLimitedFallback = tunneled;
            }
        }

        if (proxyFirst && (!strictNoDirect || isExternalAnonymizingVpnActive())) {
            try {
                Response directResp = open(urlStr, null, jsonBody, bearer);
                if (!isRateLimitedGithubApi(urlStr, directResp)) return directResp;
                if (rateLimitedFallback == null) rateLimitedFallback = directResp;
                attempts.add("напрямую: HTTP " + directResp.code);
            } catch (Throwable t) {
                attempts.add("напрямую: " + ColgramSessionHygiene.redactBotToken(reason(t)));
            }
        }
        if (rateLimitedFallback != null) {
            return rateLimitedFallback;
        }
        if (relays.isEmpty() && attempts.isEmpty()) {
            attempts.add("нет доступного прокси/релея");
        }
        throw new IOException(ColgramSessionHygiene.redactBotToken(join(attempts)));
    }

    /**
     * Short-budget GET for public candidate feeds. Routes via configured proxy/DPI tunnel first
     * when active or in strict mode.
     */
    public static Response getFast(String urlStr) throws IOException {
        List<String> attempts = new ArrayList<>();
        if (!ColgramConfig.isMaxAnonymityEnabled()
                && !isLocalBypassSuspendedForExternalVpn()
                && ColgramConfig.isDpiBypassEnabled()
                && !ColgramDpiBypass.wasExplicitlyStopped()
                && !ColgramDpiBypass.isBound()) {
            try {
                ColgramDpiBypass.startImmediately();
            } catch (Throwable ignored) {}
        }
        boolean proxyFirst = preferProxyFirst();
        boolean botTokenUrl = ColgramSessionHygiene.isBotApiTokenUrl(urlStr);
        boolean strictNoDirect = ColgramConfig.isMaxAnonymityEnabled()
                || (botTokenUrl && ColgramConfig.isStrictProxySecurityEnabled());
        if (!proxyFirst && !strictNoDirect) {
            try {
                return openFast(urlStr, null);
            } catch (Throwable t) {
                attempts.add("напрямую: " + reason(t));
            }
        }

        Response configured = viaConfiguredRelayFast(urlStr, attempts);
        if (configured != null) return configured;

        int used = 0;
        ColgramProxyManager.ProxyItem active = ColgramProxyManager.getCurrentActiveProxy();
        for (ColgramProxyManager.ProxyItem relay : relayCandidates()) {
            boolean userSelected = relay != null && relay.equals(active);
            if (relay == null || (!relay.isLocalDpi() && !userSelected && !relay.isAvailable)) continue;
            if (used++ >= MAX_FAST_RELAY_ATTEMPTS) break;
            try {
                return openFast(urlStr, relay);
            } catch (Throwable t) {
                attempts.add(relay.address + ":" + relay.port + " -> " + reason(t));
            }
        }

        int connectAttempts = 0;
        if (allowThirdPartyRelays()) {
            for (ColgramProxyChain.Relay relay : ColgramProxyManager.getReachableRelays()) {
                if (relay == null || relay.rttMs < 0) continue;
                if (ColgramConfig.isStrictProxySecurityEnabled()
                        && !urlStr.toLowerCase(java.util.Locale.ROOT).startsWith("https://")) {
                    break;
                }
                if (connectAttempts++ >= 1) break;
                try {
                    Response response = openFastConnection(urlStr, new Proxy(
                            relay.socks ? Proxy.Type.SOCKS : Proxy.Type.HTTP,
                            new InetSocketAddress(relay.host, relay.port)));
                    if (response.code >= 200 && response.code < 300) return response;
                    attempts.add(relay.key() + " -> HTTP " + response.code);
                } catch (Throwable t) {
                    attempts.add(relay.key() + " -> " + reason(t));
                }
            }
        }
        if (proxyFirst && (!strictNoDirect || isExternalAnonymizingVpnActive())) {
            try {
                return openFast(urlStr, null);
            } catch (Throwable t) {
                attempts.add("напрямую: " + reason(t));
            }
        }
        throw new IOException(join(attempts));
    }

    private static Response viaConfiguredRelayFast(String urlStr, List<String> attempts) {
        if (!ColgramSessionHygiene.allowUntrustedRelayForUrl(urlStr)) return null;
        String relay = ColgramConfig.getRelayUrl();
        if (relay == null || relay.trim().isEmpty()) return null;
        HttpURLConnection conn = null;
        try {
            String target = URLEncoder.encode(urlStr, "UTF-8");
            String sep = relay.contains("?") ? "&" : "?";
            conn = ColgramDohResolver.openProtectedHttpConnection(
                    new URL(relay + sep + "url=" + target), Proxy.NO_PROXY, null,
                    FAST_CONNECT_TIMEOUT_MS, FAST_READ_TIMEOUT_MS);
            conn.setConnectTimeout(FAST_CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(FAST_READ_TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", ColgramSessionHygiene.getStableAndroidWebUa());
            conn.setRequestProperty("Accept", "application/json");
            int code = conn.getResponseCode();
            InputStream stream = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
            String body = readBounded(stream);
            if (code >= 200 && code < 300) return new Response(code, body);
            attempts.add("реле-адрес: HTTP " + code);
        } catch (Throwable t) {
            attempts.add("реле-адрес: " + reason(t));
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    private static Response openFast(String urlStr, ColgramProxyManager.ProxyItem relay) throws Exception {
        Proxy proxy = relay == null ? Proxy.NO_PROXY : new Proxy(Proxy.Type.SOCKS,
                new InetSocketAddress(relay.address, relay.port));
        return openFastConnection(urlStr, proxy);
    }

    private static Response openFastConnection(String urlStr, Proxy proxy) throws Exception {
        // Standard HTTP framing handles chunked responses without returning chunk headers as data.
        URL url = new URL(urlStr);
        boolean externalProxy = proxy != null && proxy.type() != Proxy.Type.DIRECT;
        if (externalProxy && ColgramConfig.isStrictProxySecurityEnabled()
                && !"https".equalsIgnoreCase(url.getProtocol())) {
            throw new IOException("в строгом режиме через чужой прокси разрешён только HTTPS");
        }
        Proxy effectiveProxy = proxy != null ? proxy : Proxy.NO_PROXY;
        boolean followRedirects = !(externalProxy && ColgramConfig.isStrictProxySecurityEnabled());
        if (externalProxy && effectiveProxy.type() == Proxy.Type.SOCKS
                && effectiveProxy.address() instanceof InetSocketAddress) {
            InetSocketAddress isa = (InetSocketAddress) effectiveProxy.address();
            String socksHost = isa.getHostString();
            int socksPort = isa.getPort();
            if (socksHost != null && !socksHost.isEmpty() && socksPort > 0 && socksPort <= 65535) {
                return openViaSocks5(urlStr, socksHost, socksPort, null, null,
                        FAST_CONNECT_TIMEOUT_MS, FAST_READ_TIMEOUT_MS, MAX_FEED_BYTES, followRedirects);
            }
        }
        HttpURLConnection conn;
        if (externalProxy && "https".equalsIgnoreCase(url.getProtocol())) {
            conn = (HttpURLConnection) url.openConnection(effectiveProxy);
        } else {
            conn = ColgramDohResolver.openProtectedHttpConnection(
                    url, effectiveProxy, null, FAST_CONNECT_TIMEOUT_MS, FAST_READ_TIMEOUT_MS);
        }
        if (!followRedirects) {
            conn.setInstanceFollowRedirects(false);
        }
        if (conn instanceof javax.net.ssl.HttpsURLConnection
                && (externalProxy || ColgramDpiBypass.activeSystemDpiVpn() != null)) {
            java.net.InetAddress viaProxy = (externalProxy && effectiveProxy.type() == Proxy.Type.SOCKS)
                    ? null : ColgramDohResolver.resolveOrNull(url.getHost());
            conn = ColgramPinnedConnection.create(
                    (javax.net.ssl.HttpsURLConnection) conn, url, viaProxy, effectiveProxy);
        }
        try {
            conn.setConnectTimeout(FAST_CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(FAST_READ_TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", ColgramSessionHygiene.getStableAndroidWebUa());
            conn.setRequestProperty("Accept", "application/json");
            int code = conn.getResponseCode();
            InputStream stream = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
            String body = readBounded(stream);
            return new Response(code, body);
        } finally {
            conn.disconnect();
        }
    }

    private static String readBounded(InputStream stream) throws IOException {
        return ColgramProxyPolicy.readBounded(stream, MAX_FEED_BYTES);
    }

    /** POST a JSON body, with the same proxy-first and relay fallback as GET. */
    public static Response post(String urlStr, String jsonBody, String bearer) throws IOException {
        return executeWithRelays(urlStr, jsonBody, bearer);
    }

    /** GET with an optional bearer token. */
    public static Response get(String urlStr, String bearer) throws IOException {
        return executeWithRelays(urlStr, null, bearer);
    }

    /**
     * A user-supplied fetch relay, tried before anything else.
     *
     * On a network that drops api.telegram.org by IP and where every public SOCKS list is dead,
     * the one route that reliably works is a tiny forwarder on a host the block will not touch:
     * a Cloudflare Worker on <name>.workers.dev. It is not a proxy in the tgnet sense - it
     * forwards one HTTPS request at a time - so it cannot carry Telegram itself, but it carries
     * the Bot API, the mail providers and proxy-list fetches, which is where "сеть недоступна"
     * actually bit. The worker source ships in the repo (deploy/colgram-relay-worker.js); pasting
     * its URL into settings is the whole setup.
     */
    private static Response viaConfiguredRelay(String urlStr, String jsonBody, String bearer,
                                               List<String> attempts) {
        if (!ColgramSessionHygiene.allowUntrustedRelayForUrl(urlStr)) return null;
        String relay = ColgramConfig.getRelayUrl();
        if (relay == null || relay.trim().isEmpty()) return null;
        HttpURLConnection conn = null;
        try {
            String target = URLEncoder.encode(urlStr, "UTF-8");
            String sep = relay.contains("?") ? "&" : "?";
            String via = relay + sep + "url=" + target;
            conn = ColgramDohResolver.openProtectedHttpConnection(
                    new URL(via), Proxy.NO_PROXY, null, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", ColgramSessionHygiene.getStableAndroidWebUa());
            conn.setRequestProperty("Accept", "application/json");
            if (bearer != null && !bearer.isEmpty()) {
                conn.setRequestProperty("X-Colgram-Authorization", bearer);
            }
            if (jsonBody != null) {
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("X-Colgram-Method", "POST");
                try (java.io.OutputStream os = conn.getOutputStream()) {
                    os.write(jsonBody.getBytes("UTF-8"));
                }
            }
            int code = conn.getResponseCode();
            String relayHeader = conn.getHeaderField("X-Colgram-Relay");
            InputStream stream = (code >= 200 && code < 300)
                    ? conn.getInputStream() : conn.getErrorStream();
            StringBuilder sb = new StringBuilder();
            if (stream != null) {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, Charset.forName("UTF-8")))) {
                    String line;
                    while ((line = reader.readLine()) != null) sb.append(line).append('\n');
                }
            }
            if (code >= 200 && code < 300) {
                Log.i(TAG, "fetched " + hostOf(urlStr) + " through the configured relay");
                return new Response(code, sb.toString());
            }
            if (code >= 400 && code < 500 && "1".equals(relayHeader)) {
                return new Response(code, sb.toString());
            }
            attempts.add("реле-адрес: HTTP " + code);
        } catch (Throwable t) {
            attempts.add("реле-адрес: " + reason(t));
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private static boolean isThirdPartySocks(ColgramProxyManager.ProxyItem item) {
        return item != null && item.type == 0 && !item.isLocalDpi()
                && !ColgramDohResolver.isLoopbackHost(item.address);
    }

    static boolean allowThirdPartyRelays() {
        return ColgramConfig.isAutoProxyEnabled()
                || isThirdPartySocks(ColgramProxyManager.getCurrentActiveProxy());
    }

    /**
     * A {@link Proxy} that can carry HTTPS right now: the local desync listener when the user
     * switched it on, else a live SOCKS5 node, else a loopback front tunnelled through a
     * reachable CONNECT relay. Third-party nodes are never selected while local direct bypass
     * owns the path unless auto-proxy or an explicit third-party SOCKS proxy is enabled.
     */
    public static synchronized Proxy pickRelayProxy() {
        long now = System.currentTimeMillis();
        if (now - transportPickedAt < TRANSPORT_CACHE_MS) return transportProxy;
        Proxy picked = null;
        for (ColgramProxyManager.ProxyItem relay : relayCandidates()) {
            if (ColgramProxyManager.probeTcp(relay.address, relay.port, 900) >= 0) {
                picked = new Proxy(Proxy.Type.SOCKS, new InetSocketAddress(relay.address, relay.port));
                break;
            }
        }
        if (picked == null && allowThirdPartyRelays()) {
            for (ColgramProxyChain.Relay relay : ColgramProxyManager.getReachableRelays()) {
                if (relay.socks) continue;
                int port = ColgramProxyChain.openProxyFront(relay);
                if (port > 0) {
                    picked = new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", port));
                    break;
                }
            }
        }
        transportProxy = picked;
        transportPickedAt = now;
        if (picked != null) {
            Log.i(TAG, "transport proxy for plain HTTP is " + picked.type() + " " + picked.address());
        }
        return picked;
    }

    private static Proxy transportProxy;
    private static long transportPickedAt;
    private static final long TRANSPORT_CACHE_MS = 60000L;

    /**
     * Returns ONLY a Bot-API-safe transport proxy: local DPI bypass listener or explicit
     * user-configured SOCKS5 proxy. Scraped public proxies are NEVER returned for Bot API tokens.
     */
    public static synchronized Proxy pickSafeBotApiProxy() {
        if (!ColgramConfig.isMaxAnonymityEnabled()
                && !isLocalBypassSuspendedForExternalVpn()
                && ColgramDpiBypass.isBound()) {
            int port = ColgramDpiBypass.activePort();
            if (port > 0) {
                return new Proxy(Proxy.Type.SOCKS, new InetSocketAddress("127.0.0.1", port));
            }
        }
        ColgramProxyManager.ProxyItem active = ColgramProxyManager.getCurrentActiveProxy();
        if (isThirdPartySocks(active) && !active.autoSelected) {
            return new Proxy(Proxy.Type.SOCKS, new InetSocketAddress(active.address, active.port));
        }
        return null;
    }

    /** True if {@code proxy} is safe for carrying Telegram Bot API tokens (never a scraped public relay). */
    public static boolean isSafeBotApiProxy(Proxy proxy) {
        if (proxy == null || Proxy.NO_PROXY.equals(proxy)) return true;
        if (proxy.address() instanceof InetSocketAddress) {
            InetSocketAddress isa = (InetSocketAddress) proxy.address();
            String host = isa.getHostString();
            if (ColgramDohResolver.isLoopbackHost(host)) return true;
            ColgramProxyManager.ProxyItem active = ColgramProxyManager.getCurrentActiveProxy();
            if (isThirdPartySocks(active) && !active.autoSelected
                    && active.address != null && active.address.equalsIgnoreCase(host)
                    && active.port == isa.getPort()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Relays worth trying: local desync listener first; explicit or auto-proxy third-party
     * SOCKS5 relays only when allowed by user settings and NEVER for Bot API token URLs.
     */
    private static List<ColgramProxyManager.ProxyItem> relayCandidatesForUrl(String urlStr) {
        if (ColgramSessionHygiene.isBotApiTokenUrl(urlStr)) {
            List<ColgramProxyManager.ProxyItem> safe = new ArrayList<>();
            if (!ColgramConfig.isMaxAnonymityEnabled()
                    && !isLocalBypassSuspendedForExternalVpn()
                    && ColgramDpiBypass.isBound()) {
                safe.add(new ColgramProxyManager.ProxyItem("127.0.0.1", ColgramDpiBypass.activePort(), "", 0));
            }
            ColgramProxyManager.ProxyItem active = ColgramProxyManager.getCurrentActiveProxy();
            if (isThirdPartySocks(active) && !active.autoSelected) {
                safe.add(active);
            }
            return safe;
        }
        return relayCandidates();
    }

    private static List<ColgramProxyManager.ProxyItem> relayCandidates() {
        List<ColgramProxyManager.ProxyItem> out = new ArrayList<>();
        ColgramProxyManager.ProxyItem active = ColgramProxyManager.getCurrentActiveProxy();
        if (!ColgramConfig.isMaxAnonymityEnabled()
                && !isLocalBypassSuspendedForExternalVpn()
                && ColgramDpiBypass.isBound()) {
            out.add(new ColgramProxyManager.ProxyItem("127.0.0.1", ColgramDpiBypass.activePort(), "", 0));
        }
        if (isThirdPartySocks(active)) out.add(active);
        if (!allowThirdPartyRelays()) {
            return out;
        }
        List<ColgramProxyManager.ProxyItem> pool = ColgramProxyManager.getVerifiedPool();
        for (ColgramProxyManager.ProxyItem p : pool) {
            if (p.type != 0 || p.isLocalDpi() || p.equals(active)) continue;
            if (p.isAvailable) out.add(p);
        }
        for (ColgramProxyManager.ProxyItem p : pool) {
            if (p.type != 0 || p.isLocalDpi() || p.isAvailable || p.equals(active)) continue;
            out.add(p);
        }
        return out;
    }

    /**
     * Last resort when the pool has no usable SOCKS5: the harvested tunnel list (only when
     * third-party fallback is explicitly allowed).
     */
    private static Response viaConnectRelays(String urlStr, String jsonBody, String bearer,
                                             List<String> attempts) {
        if (!allowThirdPartyRelays()) return null;
        List<ColgramProxyChain.Relay> relays = ColgramProxyManager.getReachableRelays();
        int used = 0;
        for (ColgramProxyChain.Relay relay : relays) {
            if (used++ >= MAX_RELAY_ATTEMPTS) break;
            try {
                Response r = relay.socks
                        ? open(urlStr, relay.host, relay.port, jsonBody, bearer)
                        : openViaConnect(urlStr, relay.host, relay.port, jsonBody, bearer);
                Log.i(TAG, "fetched " + hostOf(urlStr) + " through tunnel " + relay);
                return r;
            } catch (Throwable t) {
                attempts.add(relay.key() + " -> " + reason(t));
            }
        }
        return null;
    }

    private static Response open(String urlStr, ColgramProxyManager.ProxyItem relay) throws Exception {
        return open(urlStr, relay, null, null);
    }

    private static Response open(String urlStr, ColgramProxyManager.ProxyItem relay,
                                 String jsonBody, String bearer) throws Exception {
        if (relay == null) {
            return open(urlStr, (String) null, 0, jsonBody, bearer);
        }
        return open(urlStr, relay.address, relay.port, jsonBody, bearer);
    }

    /** Opens a configured HTTP(S) connection for binary downloads via active Colgram SOCKS5/DPI/DoH route. */
    public static HttpURLConnection openBinaryStream(String urlStr, int connectTimeoutMs, int readTimeoutMs) throws IOException {
        return openBinaryStream(urlStr, connectTimeoutMs, readTimeoutMs, false);
    }

    /**
     * Opens a configured HTTP(S) connection for binary downloads.
     * When {@code directOnly} is true, dials directly with DoH resolution (no loopback proxy overhead);
     * otherwise uses the active SOCKS5 proxy or local DPI bypass listener when bound.
     */
    public static HttpURLConnection openBinaryStream(
            String urlStr, int connectTimeoutMs, int readTimeoutMs, boolean directOnly) throws IOException {
        boolean maxAnon = ColgramConfig.isMaxAnonymityEnabled();
        String socksHost = null;
        int socksPort = 0;
        if (maxAnon) {
            // Under Max Anonymity, never fall back to Proxy.NO_PROXY or local 127.0.0.1 DPI exit
            // unless an external anonymizing VPN (WARP / sing-box / external system VPN) is active.
            ColgramProxyManager.ProxyItem relay = ColgramProxyManager.getCurrentActiveProxy();
            if (isThirdPartySocks(relay)) {
                socksHost = relay.address;
                socksPort = relay.port;
            }
            if (socksHost == null && !isExternalAnonymizingVpnActive()) {
                throw new IOException("Прямая загрузка заблокирована режимом максимальной анонимности (требуется внешний SOCKS5 или VPN)");
            }
        } else if (!directOnly) {
            boolean externalVpn = isLocalBypassSuspendedForExternalVpn();
            if (!externalVpn
                    && ColgramConfig.isDpiBypassEnabled()
                    && !ColgramDpiBypass.wasExplicitlyStopped()
                    && !ColgramDpiBypass.isBound()) {
                try {
                    ColgramDpiBypass.startImmediately();
                } catch (Throwable ignored) {}
            }
            ColgramProxyManager.ProxyItem relay = ColgramProxyManager.getCurrentActiveProxy();
            if (relay != null && relay.type == 0 && !(externalVpn && relay.isLocalDpi())) {
                socksHost = relay.address;
                socksPort = relay.port;
            }
            if (socksHost == null && !externalVpn && ColgramDpiBypass.isBound()) {
                socksHost = "127.0.0.1";
                socksPort = ColgramDpiBypass.activePort();
            }
        }
        HttpURLConnection conn;
        try {
            conn = openConfiguredConnection(
                    urlStr, socksHost, socksPort, connectTimeoutMs, readTimeoutMs);
        } catch (IOException socksErr) {
            if (socksHost != null && ColgramDohResolver.isLoopbackHost(socksHost)
                    && (!maxAnon || isExternalAnonymizingVpnActive())) {
                conn = openConfiguredConnection(
                        urlStr, null, 0, connectTimeoutMs, readTimeoutMs);
            } else {
                throw socksErr;
            }
        }
        conn.setConnectTimeout(connectTimeoutMs);
        conn.setReadTimeout(readTimeoutMs);
        conn.setInstanceFollowRedirects(false);
        conn.setRequestProperty("User-Agent", ColgramSessionHygiene.getStableAndroidWebUa());
        conn.setRequestProperty("Accept", "application/octet-stream, */*");
        conn.setRequestProperty("Accept-Encoding", "identity");
        return conn;
    }

    /** Metadata discovered by probing a binary download URL across HTTP redirects. */
    public static final class BinaryStreamProbe {
        public final String resolvedUrl;
        public final int httpCode;
        public final long totalBytes;
        public final boolean acceptsRanges;

        public BinaryStreamProbe(String resolvedUrl, int httpCode, long totalBytes, boolean acceptsRanges) {
            this.resolvedUrl = resolvedUrl;
            this.httpCode = httpCode;
            this.totalBytes = totalBytes;
            this.acceptsRanges = acceptsRanges;
        }
    }

    /**
     * Resolves redirects for a binary asset and probes exact total size + byte-range support
     * using a minimal 1-byte Range request ({@code bytes=0-0}) so CDNs (such as GitHub Releases /
     * Azure Blob) return final signed URL, {@code Content-Range}, and {@code Accept-Ranges}.
     */
    public static BinaryStreamProbe probeBinaryStream(
            String urlStr,
            int connectTimeoutMs,
            int readTimeoutMs,
            boolean directOnly
    ) throws IOException {
        String currentUrl = urlStr;
        boolean allowDirectFallback = !directOnly
                && (!ColgramConfig.isMaxAnonymityEnabled() || isExternalAnonymizingVpnActive());
        boolean useDirect = directOnly;
        for (int hop = 0; hop <= MAX_REDIRECT_HOPS; hop++) {
            HttpURLConnection conn = openBinaryStream(currentUrl, connectTimeoutMs, readTimeoutMs, useDirect);
            conn.setRequestProperty("Range", "bytes=0-0");
            int code;
            try {
                code = conn.getResponseCode();
            } catch (IOException ioErr) {
                conn.disconnect();
                if (!useDirect && allowDirectFallback) {
                    useDirect = true;
                    conn = openBinaryStream(currentUrl, connectTimeoutMs, readTimeoutMs, true);
                    conn.setRequestProperty("Range", "bytes=0-0");
                    code = conn.getResponseCode();
                } else {
                    throw ioErr;
                }
            }
            try {
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.isEmpty()) {
                        throw new IOException("Empty redirect location from " + hostOf(currentUrl));
                    }
                    URL prevUrl = new URL(currentUrl);
                    URL nextUrl = new URL(prevUrl, loc);
                    String proto = nextUrl.getProtocol();
                    if (!"https".equalsIgnoreCase(proto) && !"http".equalsIgnoreCase(proto)) {
                        throw new IOException("Unsupported redirect scheme: " + proto);
                    }
                    if (isRedirectDowngrade(prevUrl, nextUrl)) {
                        throw new IOException("Blocked HTTPS-to-HTTP redirect downgrade");
                    }
                    currentUrl = nextUrl.toString();
                    continue;
                }
                String contentRange = conn.getHeaderField("Content-Range");
                String acceptRanges = conn.getHeaderField("Accept-Ranges");
                long contentLen = conn.getContentLengthLong();
                long total = (code == HttpURLConnection.HTTP_PARTIAL)
                        ? ColgramUpdatePolicy.parseContentRangeTotal(contentRange, 0L, contentLen)
                        : contentLen;
                boolean acceptsRanges = ColgramUpdatePolicy.supportsByteRanges(code, acceptRanges, contentRange);
                if (code == HttpURLConnection.HTTP_PARTIAL) {
                    try (InputStream tiny = conn.getInputStream()) {
                        if (tiny != null) {
                            // Consume at most the single probed byte so connection closes cleanly.
                            //noinspection ResultOfMethodCallIgnored
                            tiny.read();
                        }
                    } catch (Throwable ignored) {}
                }
                return new BinaryStreamProbe(currentUrl, code, total, acceptsRanges);
            } finally {
                conn.disconnect();
            }
        }
        throw new IOException("Too many redirects (>" + MAX_REDIRECT_HOPS + ")");
    }

    /**
     * Resolves a single HTTP redirect target Location (e.g. GitHub {@code /releases/latest} ->
     * {@code /releases/tag/v12.10.6-ci282}) without consuming API rate-limit quota.
     */
    public static String resolveRedirectLocation(
            String urlStr, int connectTimeoutMs, int readTimeoutMs) throws IOException {
        boolean maxAnon = ColgramConfig.isMaxAnonymityEnabled();
        IOException lastErr = null;
        for (int pass = 0; pass < 2; pass++) {
            boolean directOnly = (pass == 1);
            if (directOnly && maxAnon && !isExternalAnonymizingVpnActive()) {
                break;
            }
            HttpURLConnection conn = null;
            try {
                conn = openBinaryStream(urlStr, connectTimeoutMs, readTimeoutMs, directOnly);
                conn.setRequestMethod("HEAD");
                conn.setRequestProperty("Accept", "text/html, */*");
                int code = conn.getResponseCode();
                String loc = conn.getHeaderField("Location");
                if ((code == 301 || code == 302 || code == 303 || code == 307 || code == 308)
                        && loc != null && !loc.trim().isEmpty()) {
                    return new URL(new URL(urlStr), loc.trim()).toString();
                }
                if (code == 405) {
                    conn.disconnect();
                    conn = openBinaryStream(urlStr, connectTimeoutMs, readTimeoutMs, directOnly);
                    conn.setRequestProperty("Accept", "text/html, */*");
                    int getCode = conn.getResponseCode();
                    String getLoc = conn.getHeaderField("Location");
                    if ((getCode == 301 || getCode == 302 || getCode == 303 || getCode == 307 || getCode == 308)
                            && getLoc != null && !getLoc.trim().isEmpty()) {
                        return new URL(new URL(urlStr), getLoc.trim()).toString();
                    }
                }
            } catch (IOException err) {
                lastErr = err;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        if (lastErr != null) throw lastErr;
        return null;
    }

    /**
     * Connects a binary download stream while manually resolving up to 6 HTTP redirects,
     * opening a freshly pinned connection to each redirect target host (e.g. GitHub Release ->
     * release-assets.githubusercontent.com) and preserving any {@code Range} header across hops.
     */
    public static HttpURLConnection openConnectedBinaryStream(
            String urlStr,
            int connectTimeoutMs,
            int readTimeoutMs,
            boolean directOnly,
            String rangeHeader
    ) throws IOException {
        String currentUrl = urlStr;
        boolean allowDirectFallback = !directOnly
                && (!ColgramConfig.isMaxAnonymityEnabled() || isExternalAnonymizingVpnActive());
        boolean useDirect = directOnly;
        for (int hop = 0; hop <= MAX_REDIRECT_HOPS; hop++) {
            HttpURLConnection conn = openBinaryStream(currentUrl, connectTimeoutMs, readTimeoutMs, useDirect);
            if (rangeHeader != null && !rangeHeader.isEmpty()) {
                conn.setRequestProperty("Range", rangeHeader);
            }
            int code;
            try {
                code = conn.getResponseCode();
            } catch (IOException ioErr) {
                conn.disconnect();
                if (!useDirect && allowDirectFallback) {
                    useDirect = true;
                    conn = openBinaryStream(currentUrl, connectTimeoutMs, readTimeoutMs, true);
                    if (rangeHeader != null && !rangeHeader.isEmpty()) {
                        conn.setRequestProperty("Range", rangeHeader);
                    }
                    code = conn.getResponseCode();
                } else {
                    throw ioErr;
                }
            }
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new IOException("Empty redirect location from " + hostOf(currentUrl));
                }
                URL prevUrl = new URL(currentUrl);
                URL nextUrl = new URL(prevUrl, loc);
                String proto = nextUrl.getProtocol();
                if (!"https".equalsIgnoreCase(proto) && !"http".equalsIgnoreCase(proto)) {
                    throw new IOException("Unsupported redirect scheme: " + proto);
                }
                if (isRedirectDowngrade(prevUrl, nextUrl)) {
                    throw new IOException("Blocked HTTPS-to-HTTP redirect downgrade");
                }
                currentUrl = nextUrl.toString();
                continue;
            }
            return conn;
        }
        throw new IOException("Too many redirects (>" + MAX_REDIRECT_HOPS + ")");
    }

    private static HttpURLConnection openConfiguredConnection(String urlStr, String socksHost, int socksPort) throws IOException {
        return openConfiguredConnection(urlStr, socksHost, socksPort, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
    }

    private static HttpURLConnection openConfiguredConnection(
            String urlStr,
            String socksHost,
            int socksPort,
            int connectTimeoutMs,
            int readTimeoutMs
    ) throws IOException {
        int safeConnectMs = connectTimeoutMs > 0 ? connectTimeoutMs : CONNECT_TIMEOUT_MS;
        int safeReadMs = readTimeoutMs > 0 ? readTimeoutMs : READ_TIMEOUT_MS;
        HttpURLConnection conn;
        URL url = new URL(urlStr);
        if (socksHost == null) {
            if (ColgramSessionHygiene.isBotApiTokenUrl(urlStr)
                    && (ColgramConfig.isStrictProxySecurityEnabled() || ColgramConfig.isMaxAnonymityEnabled())
                    && !isExternalAnonymizingVpnActive()) {
                throw new IOException("Blocked direct Bot API call under strict proxy / max-anonymity policy");
            }
            java.net.InetAddress resolved = ColgramDohResolver.resolveOrNull(url.getHost());
            if (resolved != null && "https".equalsIgnoreCase(url.getProtocol())) {
                conn = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
                conn.setConnectTimeout(safeConnectMs);
                conn.setReadTimeout(safeReadMs);
                conn.setInstanceFollowRedirects(false);
                if (conn instanceof javax.net.ssl.HttpsURLConnection) {
                    conn = ColgramPinnedConnection.create(
                            (javax.net.ssl.HttpsURLConnection) conn, url, resolved, Proxy.NO_PROXY);
                }
            } else if ("https".equalsIgnoreCase(url.getProtocol())
                    && ColgramDpiBypass.activeSystemDpiVpn() != null) {
                conn = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
                conn.setConnectTimeout(safeConnectMs);
                conn.setReadTimeout(safeReadMs);
                conn.setInstanceFollowRedirects(false);
                if (conn instanceof javax.net.ssl.HttpsURLConnection) {
                    conn = ColgramPinnedConnection.create(
                            (javax.net.ssl.HttpsURLConnection) conn, url, null, Proxy.NO_PROXY);
                }
            } else {
                conn = ColgramDohResolver.openProtectedHttpConnection(
                        url, Proxy.NO_PROXY, resolved, safeConnectMs, safeReadMs);
                conn.setConnectTimeout(safeConnectMs);
                conn.setReadTimeout(safeReadMs);
                conn.setInstanceFollowRedirects(false);
            }
        } else {
            if (ColgramConfig.isStrictProxySecurityEnabled()
                    && !ColgramDohResolver.isLoopbackHost(socksHost)
                    && !"https".equalsIgnoreCase(url.getProtocol())) {
                throw new IOException("в строгом режиме через чужой прокси разрешён только HTTPS");
            }
            if ("https".equalsIgnoreCase(url.getProtocol())) {
                int connectFrontPort = ColgramProxyChain.openProxyFront(
                        new ColgramProxyChain.Relay(socksHost, socksPort, true));
                if (connectFrontPort > 0) {
                    Proxy httpConnectProxy = new Proxy(Proxy.Type.HTTP,
                            new InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), connectFrontPort));
                    conn = (HttpURLConnection) url.openConnection(httpConnectProxy);
                    conn.setConnectTimeout(safeConnectMs);
                    conn.setReadTimeout(safeReadMs);
                    conn.setInstanceFollowRedirects(false);
                } else {
                    Proxy socksProxy = new Proxy(Proxy.Type.SOCKS,
                            new InetSocketAddress(socksHost, socksPort));
                    conn = (HttpURLConnection) url.openConnection(socksProxy);
                    conn.setConnectTimeout(safeConnectMs);
                    conn.setReadTimeout(safeReadMs);
                    conn.setInstanceFollowRedirects(false);
                    if (conn instanceof javax.net.ssl.HttpsURLConnection) {
                        conn = ColgramPinnedConnection.create(
                                (javax.net.ssl.HttpsURLConnection) conn, url, null, socksProxy);
                    }
                }
            } else {
                Proxy socksProxy = new Proxy(Proxy.Type.SOCKS,
                        new InetSocketAddress(socksHost, socksPort));
                conn = ColgramDohResolver.openProtectedHttpConnection(
                        url, socksProxy, null, safeConnectMs, safeReadMs);
                conn.setConnectTimeout(safeConnectMs);
                conn.setReadTimeout(safeReadMs);
                conn.setInstanceFollowRedirects(false);
            }
        }
        return conn;
    }

    private static Response open(String urlStr, String socksHost, int socksPort,
                                 String jsonBody, String bearer) throws Exception {
        if (socksHost != null) {
            return openViaSocks5(urlStr, socksHost, socksPort, jsonBody, bearer,
                    CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
        }
        String currentUrl = urlStr;
        String methodBody = jsonBody;
        String activeBearer = bearer;
        for (int hop = 0; hop <= MAX_REDIRECT_HOPS; hop++) {
            try {
                HttpURLConnection conn = openConfiguredConnection(
                        currentUrl, null, 0, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
                try {
                    conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                    conn.setReadTimeout(READ_TIMEOUT_MS);
                    conn.setInstanceFollowRedirects(false);
                    conn.setRequestProperty("User-Agent", ColgramSessionHygiene.getStableAndroidWebUa());
                    conn.setRequestProperty("Accept", acceptHeaderForUrl(currentUrl, null));
                    if (activeBearer != null && !activeBearer.isEmpty()) {
                        conn.setRequestProperty("Authorization", "Bearer " + activeBearer);
                    }
                    if (methodBody != null) {
                        conn.setRequestMethod("POST");
                        conn.setDoOutput(true);
                        conn.setRequestProperty("Content-Type", "application/json");
                        try (java.io.OutputStream os = conn.getOutputStream()) {
                            os.write(methodBody.getBytes("UTF-8"));
                        }
                    }
                    int code = conn.getResponseCode();
                    if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                        String loc = conn.getHeaderField("Location");
                        if (loc == null || loc.isEmpty()) {
                            return new Response(code, "");
                        }
                        URL prevUrl = new URL(currentUrl);
                        URL nextUrl = new URL(prevUrl, loc);
                        String proto = nextUrl.getProtocol();
                        if (!"https".equalsIgnoreCase(proto) && !"http".equalsIgnoreCase(proto)) {
                            throw new IOException("Unsupported redirect scheme: " + proto);
                        }
                        if (isRedirectDowngrade(prevUrl, nextUrl)) {
                            throw new IOException("Blocked HTTPS-to-HTTP redirect downgrade");
                        }
                        if (ColgramSessionHygiene.isBotApiTokenUrl(currentUrl)
                                && !isSameOrigin(prevUrl, nextUrl)) {
                            throw new IOException("Blocked cross-origin redirect for Bot API token URL");
                        }
                        activeBearer = bearerForRedirect(prevUrl, nextUrl, activeBearer);
                        if (code == 303) {
                            methodBody = null;
                        }
                        currentUrl = nextUrl.toString();
                        continue;
                    }
                    InputStream stream = (code >= 200 && code < 300)
                            ? conn.getInputStream() : conn.getErrorStream();
                    StringBuilder sb = new StringBuilder();
                    if (stream != null) {
                        int maxRespBytes = ColgramSessionHygiene.isBotApiTokenUrl(currentUrl) ? (8 * 1024 * 1024) : (16 * 1024 * 1024);
                        try (BufferedReader reader = new BufferedReader(
                                new InputStreamReader(stream, Charset.forName("UTF-8")))) {
                            char[] cbuf = new char[4096];
                            int n;
                            while ((n = reader.read(cbuf)) != -1) {
                                if (sb.length() + n > maxRespBytes) {
                                    throw new IOException("HTTP response exceeded max byte limit");
                                }
                                sb.append(cbuf, 0, n);
                            }
                        }
                    }
                    return new Response(code, sb.toString());
                } finally {
                    conn.disconnect();
                }
            } catch (IOException directErr) {
                if (!ColgramConfig.isMaxAnonymityEnabled()
                        && currentUrl.toLowerCase(java.util.Locale.US).startsWith("https://")
                        && ColgramNativeDesync.isAvailable()) {
                    try {
                        return openDirectWithNativeDesync(
                                currentUrl, methodBody, activeBearer, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
                    } catch (Throwable ignored) {}
                }
                throw directErr;
            }
        }
        throw new IOException("Too many redirects (>" + MAX_REDIRECT_HOPS + ")");
    }

    /**
     * Speaks RFC 1928 SOCKS5 CONNECT directly (always ATYP=3 remote hostname, bypassing Android
     * OkHttp's broken Proxy.Type.SOCKS local-DNS quirk) so requests through local DPI bypass
     * (127.0.0.1:9876) and SOCKS5 relays get DoH + ByeDPI SNI-split cleanly with full TLS
     * hostname verification and safe redirect following.
     */
    private static Response openViaSocks5(String urlStr, String socksHost, int socksPort,
                                          String jsonBody, String bearer,
                                          int connectTimeoutMs, int readTimeoutMs) throws Exception {
        return openViaSocks5(urlStr, socksHost, socksPort, jsonBody, bearer,
                connectTimeoutMs, readTimeoutMs, MAX_CONNECT_BODY_BYTES, true);
    }

    private static Response openViaSocks5(String urlStr, String socksHost, int socksPort,
                                          String jsonBody, String bearer,
                                          int connectTimeoutMs, int readTimeoutMs,
                                          int maxBodyBytes, boolean followRedirects) throws Exception {
        String currentUrl = urlStr;
        String methodBody = jsonBody;
        String activeBearer = bearer;
        for (int hop = 0; hop <= MAX_REDIRECT_HOPS; hop++) {
            URL url = new URL(currentUrl);
            boolean tls = "https".equalsIgnoreCase(url.getProtocol());
            if (ColgramConfig.isStrictProxySecurityEnabled()
                    && !tls && !ColgramDohResolver.isLoopbackHost(socksHost)) {
                throw new IOException("в строгом режиме через чужой прокси разрешён только HTTPS");
            }
            int port = url.getPort() > 0 ? url.getPort() : (tls ? 443 : 80);
            String host = url.getHost();
            String path = url.getFile().isEmpty() ? "/" : url.getFile();

            java.net.Socket tunnel = new java.net.Socket(Proxy.NO_PROXY);
            javax.net.ssl.SSLSocket ssl = null;
            try {
                tunnel.setTcpNoDelay(true);
                android.net.VpnService sysVpn = ColgramDpiBypass.activeSystemDpiVpn();
                if (sysVpn != null && !ColgramDohResolver.isLoopbackHost(socksHost) && !sysVpn.protect(tunnel)) {
                    throw new IOException("VPN socket protection failed");
                }
                tunnel.connect(new InetSocketAddress(socksHost, socksPort), connectTimeoutMs);
                tunnel.setSoTimeout(readTimeoutMs);
                if (!ColgramSocks5Codec.requestConnectHost(
                        tunnel.getOutputStream(), tunnel.getInputStream(), host, port, null, null)) {
                    throw new IOException("SOCKS5 CONNECT failed for " + host + ":" + port);
                }

                java.io.OutputStream out;
                InputStream in;
                if (tls) {
                    javax.net.ssl.SSLSocketFactory factory = ColgramNativeDesync.createEngineSslSocketFactory();
                    ssl = (javax.net.ssl.SSLSocket) factory.createSocket(tunnel, host, port, true);
                    ssl.setSoTimeout(readTimeoutMs);
                    ColgramDohResolver.hardenTlsSocket(ssl);
                    ssl.startHandshake();
                    if (!javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier()
                            .verify(host, ssl.getSession())) {
                        throw new IOException("сертификат не для " + host);
                    }
                    out = ssl.getOutputStream();
                    in = ssl.getInputStream();
                } else {
                    out = tunnel.getOutputStream();
                    in = tunnel.getInputStream();
                }

                writeHttp11Request(out, host, path, currentUrl, methodBody, activeBearer);
                HttpParsedResult parsed = readHttp11Response(in, maxBodyBytes);
                if (parsed.code == 301 || parsed.code == 302 || parsed.code == 303
                        || parsed.code == 307 || parsed.code == 308) {
                    if (!followRedirects || parsed.location == null || parsed.location.isEmpty()) {
                        return new Response(parsed.code, "");
                    }
                    URL nextUrl = new URL(url, parsed.location);
                    String proto = nextUrl.getProtocol();
                    if (!"https".equalsIgnoreCase(proto) && !"http".equalsIgnoreCase(proto)) {
                        throw new IOException("Unsupported redirect scheme: " + proto);
                    }
                    if (isRedirectDowngrade(url, nextUrl)) {
                        throw new IOException("Blocked HTTPS-to-HTTP redirect downgrade");
                    }
                    if (ColgramSessionHygiene.isBotApiTokenUrl(currentUrl)
                            && !isSameOrigin(url, nextUrl)) {
                        throw new IOException("Blocked cross-origin redirect for Bot API token URL");
                    }
                    activeBearer = bearerForRedirect(url, nextUrl, activeBearer);
                    if (parsed.code == 303) {
                        methodBody = null;
                    }
                    currentUrl = nextUrl.toString();
                    continue;
                }
                return new Response(parsed.code, parsed.body);
            } finally {
                if (ssl != null) {
                    try { ssl.close(); } catch (Throwable ignored) {}
                }
                try { tunnel.close(); } catch (Throwable ignored) {}
            }
        }
        throw new IOException("Too many redirects (>" + MAX_REDIRECT_HOPS + ")");
    }

    /**
     * Direct HTTPS fallback with DoH resolution + native ByeDPI multi-split SNI ClientHello
     * when loopback DPI is unavailable and plain direct TLS was reset/dropped by ISP TSPU.
     */
    private static Response openDirectWithNativeDesync(String urlStr, String jsonBody, String bearer,
                                                       int connectTimeoutMs, int readTimeoutMs) throws Exception {
        String currentUrl = urlStr;
        String methodBody = jsonBody;
        String activeBearer = bearer;
        for (int hop = 0; hop <= MAX_REDIRECT_HOPS; hop++) {
            URL url = new URL(currentUrl);
            if (!"https".equalsIgnoreCase(url.getProtocol())) {
                throw new IOException("Native desync direct fallback requires HTTPS");
            }
            int port = url.getPort() > 0 ? url.getPort() : 443;
            String host = url.getHost();
            String path = url.getFile().isEmpty() ? "/" : url.getFile();

            java.net.InetAddress resolved = ColgramDohResolver.resolveOrNull(host);
            if (resolved == null) {
                resolved = java.net.InetAddress.getByName(host);
            }
            android.net.VpnService sysVpn = ColgramDpiBypass.activeSystemDpiVpn();
            ColgramNativeDesync.FdProtector prot = sysVpn != null ? sysVpn::protect : null;
            ColgramNativeDesync.NativeSocket raw = ColgramNativeDesync.connect(
                    resolved.getHostAddress(), port, connectTimeoutMs, 0, 0, prot);
            javax.net.ssl.SSLSocket ssl = null;
            try {
                raw.setSoTimeout(readTimeoutMs);
                java.net.Socket desyncSock = ColgramNativeDesync.wrapForFirstTlsHello(
                        raw, ColgramNativeDesync.MODE_MULTI_SPLIT_SNI, 0, true, 0);
                javax.net.ssl.SSLSocketFactory factory = ColgramNativeDesync.createEngineSslSocketFactory();
                ssl = (javax.net.ssl.SSLSocket) factory.createSocket(desyncSock, host, port, true);
                ssl.setSoTimeout(readTimeoutMs);
                ColgramDohResolver.hardenTlsSocket(ssl);
                ssl.startHandshake();
                if (!javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier()
                        .verify(host, ssl.getSession())) {
                    throw new IOException("сертификат не для " + host);
                }
                writeHttp11Request(ssl.getOutputStream(), host, path, currentUrl, methodBody, activeBearer);
                HttpParsedResult parsed = readHttp11Response(ssl.getInputStream(), MAX_CONNECT_BODY_BYTES);
                if (parsed.code == 301 || parsed.code == 302 || parsed.code == 303
                        || parsed.code == 307 || parsed.code == 308) {
                    if (parsed.location == null || parsed.location.isEmpty()) {
                        return new Response(parsed.code, "");
                    }
                    URL nextUrl = new URL(url, parsed.location);
                    if (!"https".equalsIgnoreCase(nextUrl.getProtocol())) {
                        throw new IOException("Blocked HTTPS-to-HTTP redirect downgrade");
                    }
                    activeBearer = bearerForRedirect(url, nextUrl, activeBearer);
                    if (parsed.code == 303) {
                        methodBody = null;
                    }
                    currentUrl = nextUrl.toString();
                    continue;
                }
                return new Response(parsed.code, parsed.body);
            } finally {
                if (ssl != null) {
                    try { ssl.close(); } catch (Throwable ignored) {}
                }
                try { raw.close(); } catch (Throwable ignored) {}
            }
        }
        throw new IOException("Too many redirects (>" + MAX_REDIRECT_HOPS + ")");
    }

    static final class HttpParsedResult {
        final int code;
        final String location;
        final String body;

        HttpParsedResult(int code, String location, String body) {
            this.code = code;
            this.location = location;
            this.body = body;
        }
    }

    static void writeHttp11Request(java.io.OutputStream out, String host, String path,
                                   String fullUrl, String jsonBody, String bearer) throws IOException {
        StringBuilder req = new StringBuilder();
        req.append(jsonBody != null ? "POST " : "GET ").append(path).append(" HTTP/1.1\r\n");
        req.append("Host: ").append(host).append("\r\n");
        req.append("User-Agent: ").append(ColgramSessionHygiene.getStableAndroidWebUa()).append("\r\n");
        req.append("Accept: ").append(acceptHeaderForUrl(fullUrl, null)).append("\r\n");
        req.append("Accept-Encoding: gzip\r\n");
        if (bearer != null && !bearer.isEmpty()) {
            req.append("Authorization: Bearer ").append(bearer).append("\r\n");
        }
        if (jsonBody != null) {
            byte[] body = jsonBody.getBytes("UTF-8");
            req.append("Content-Type: application/json\r\n");
            req.append("Content-Length: ").append(body.length).append("\r\n");
            req.append("Connection: close\r\n\r\n");
            out.write(req.toString().getBytes("UTF-8"));
            out.write(body);
        } else {
            req.append("Connection: close\r\n\r\n");
            out.write(req.toString().getBytes("UTF-8"));
        }
        out.flush();
    }

    static HttpParsedResult readHttp11Response(InputStream in, int maxBytes) throws IOException {
        String statusLine = readLine(in);
        if (statusLine == null) throw new IOException("пустой ответ из туннеля");
        int code = parseCode(statusLine);
        boolean chunked = false;
        boolean gzip = false;
        String location = null;
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            if (colon > 0) {
                String k = line.substring(0, colon).trim();
                String v = line.substring(colon + 1).trim();
                if ("Transfer-Encoding".equalsIgnoreCase(k)
                        && v.toLowerCase(java.util.Locale.US).contains("chunked")) {
                    chunked = true;
                } else if ("Content-Encoding".equalsIgnoreCase(k)
                        && v.toLowerCase(java.util.Locale.US).contains("gzip")) {
                    gzip = true;
                } else if ("Location".equalsIgnoreCase(k) && !v.isEmpty()) {
                    location = v;
                }
            }
        }
        if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
            return new HttpParsedResult(code, location, "");
        }
        byte[] rawBody = readHttpBody(in, chunked, maxBytes);
        byte[] decoded = maybeDecodeGzipBody(rawBody, gzip, maxBytes);
        return new HttpParsedResult(code, location, new String(decoded, Charset.forName("UTF-8")));
    }

    /**
     * Decodes a gzip-compressed HTTP response body when {@code Content-Encoding: gzip} was signaled,
     * falling back safely to raw bytes if the payload is uncompressed or not valid gzip.
     */
    static byte[] maybeDecodeGzipBody(byte[] rawBody, boolean contentEncodingGzip, int maxBytes) throws IOException {
        if (rawBody == null) return new byte[0];
        if (!contentEncodingGzip || rawBody.length < 2) return rawBody;
        if ((rawBody[0] & 0xFF) != 0x1F || (rawBody[1] & 0xFF) != 0x8B) {
            return rawBody;
        }
        int cap = Math.max(1024, maxBytes);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(
                Math.min(cap, Math.max(256, rawBody.length * 2)));
        try (java.util.zip.GZIPInputStream gis = new java.util.zip.GZIPInputStream(
                new java.io.ByteArrayInputStream(rawBody))) {
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = gis.read(buf)) > 0) {
                if (total + n > cap) {
                    throw new IOException("тело ответа превысило лимит " + cap + " байт");
                }
                out.write(buf, 0, n);
                total += n;
            }
            return out.toByteArray();
        } catch (IOException ioe) {
            if (ioe.getMessage() != null && ioe.getMessage().contains("превысило лимит")) {
                throw ioe;
            }
            return rawBody;
        }
    }

    /**
     * HTTPS through an HTTP CONNECT proxy, spoken by hand.
     *
     * HttpURLConnection cannot be given a raw tunnelled socket, so the tunnel is opened here and
     * TLS is layered over it with the real hostname (SNI and certificate verification included).
     * Connection: close keeps the response framing trivial: read until the peer hangs up.
     */
    private static Response openViaConnect(String urlStr, String proxyHost, int proxyPort,
                                           String jsonBody, String bearer) throws Exception {
        return openViaConnect(urlStr, proxyHost, proxyPort, jsonBody, bearer,
                CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
    }

    private static Response openViaConnect(String urlStr, String proxyHost, int proxyPort,
                                           String jsonBody, String bearer,
                                           int connectTimeoutMs, int readTimeoutMs) throws Exception {
        URL url = new URL(urlStr);
        boolean tls = "https".equalsIgnoreCase(url.getProtocol());
        if (ColgramConfig.isStrictProxySecurityEnabled()
                && !tls && !ColgramDohResolver.isLoopbackHost(proxyHost)) {
            throw new IOException("в строгом режиме через чужой прокси разрешён только HTTPS");
        }
        int port = url.getPort() > 0 ? url.getPort() : (tls ? 443 : 80);
        String host = url.getHost();
        String path = url.getFile().isEmpty() ? "/" : url.getFile();

        java.net.Socket tunnel = new java.net.Socket();
        javax.net.ssl.SSLSocket ssl = null;
        try {
            android.net.VpnService sysVpn = ColgramDpiBypass.activeSystemDpiVpn();
            if (sysVpn != null && !ColgramDohResolver.isLoopbackHost(proxyHost) && !sysVpn.protect(tunnel)) {
                throw new IOException("VPN socket protection failed");
            }
            tunnel.connect(new InetSocketAddress(proxyHost, proxyPort), connectTimeoutMs);
            tunnel.setSoTimeout(readTimeoutMs);

            java.io.OutputStream rawOut = tunnel.getOutputStream();
            rawOut.write(("CONNECT " + host + ":" + port + " HTTP/1.1\r\n"
                    + "Host: " + host + ":" + port + "\r\n"
                    + "User-Agent: " + ColgramSessionHygiene.getStableAndroidWebUa() + "\r\n\r\n").getBytes("UTF-8"));
            rawOut.flush();
            String status = readLine(tunnel.getInputStream());
            if (status == null || !status.contains(" 200")) {
                throw new IOException("CONNECT отклонён: " + status);
            }
            drainHeaders(tunnel.getInputStream());

            java.io.OutputStream out;
            InputStream in;
            if (tls) {
                ssl = (javax.net.ssl.SSLSocket)
                        ((javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault())
                                .createSocket(tunnel, host, port, true);
                ColgramDohResolver.hardenTlsSocket(ssl);
                ssl.startHandshake();
                if (!javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier()
                        .verify(host, ssl.getSession())) {
                    throw new IOException("сертификат не для " + host);
                }
                out = ssl.getOutputStream();
                in = ssl.getInputStream();
            } else {
                out = tunnel.getOutputStream();
                in = tunnel.getInputStream();
            }

            StringBuilder req = new StringBuilder();
            req.append(jsonBody != null ? "POST " : "GET ").append(path).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(host).append("\r\n");
            req.append("User-Agent: ").append(ColgramSessionHygiene.getStableAndroidWebUa()).append("\r\n");
            req.append("Accept: application/json\r\n");
            req.append("Accept-Encoding: gzip\r\n");
            if (bearer != null && !bearer.isEmpty()) {
                req.append("Authorization: Bearer ").append(bearer).append("\r\n");
            }
            if (jsonBody != null) {
                byte[] body = jsonBody.getBytes("UTF-8");
                req.append("Content-Type: application/json\r\n");
                req.append("Content-Length: ").append(body.length).append("\r\n");
                req.append("Connection: close\r\n\r\n");
                out.write(req.toString().getBytes("UTF-8"));
                out.write(body);
            } else {
                req.append("Connection: close\r\n\r\n");
                out.write(req.toString().getBytes("UTF-8"));
            }
            out.flush();

            HttpParsedResult parsed = readHttp11Response(in, MAX_CONNECT_BODY_BYTES);
            return new Response(parsed.code, parsed.body);
        } finally {
            if (ssl != null) {
                try { ssl.close(); } catch (Throwable ignored) {}
            }
            try { tunnel.close(); } catch (Throwable ignored) {}
        }
    }

    private static boolean readHeadersDetectChunked(InputStream in) throws IOException {
        boolean chunked = false;
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            if (colon > 0) {
                String k = line.substring(0, colon).trim();
                if ("Transfer-Encoding".equalsIgnoreCase(k)) {
                    String v = line.substring(colon + 1).toLowerCase(java.util.Locale.US);
                    if (v.contains("chunked")) {
                        chunked = true;
                    }
                }
            }
        }
        return chunked;
    }

    static byte[] readHttpBody(InputStream in, boolean chunked, int maxBytes) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(4096);
        int cap = Math.max(1024, maxBytes);
        byte[] buf = new byte[8192];
        int total = 0;
        if (chunked) {
            while (true) {
                String sizeLine = readLine(in);
                if (sizeLine == null) break;
                int semi = sizeLine.indexOf(';');
                String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
                if (hex.isEmpty()) continue;
                int chunkSize;
                try {
                    chunkSize = Integer.parseInt(hex, 16);
                } catch (NumberFormatException nfe) {
                    throw new IOException("некорректный chunked размер: " + hex);
                }
                if (chunkSize < 0) throw new IOException("отрицательный chunked размер");
                if (chunkSize == 0) {
                    drainHeaders(in);
                    break;
                }
                if (total + chunkSize > cap) {
                    throw new IOException("тело ответа превысило лимит " + cap + " байт");
                }
                int remaining = chunkSize;
                while (remaining > 0) {
                    int n = in.read(buf, 0, Math.min(buf.length, remaining));
                    if (n < 0) throw new IOException("неожиданный конец chunked потока");
                    bos.write(buf, 0, n);
                    remaining -= n;
                    total += n;
                }
                // Consume chunk-terminating CRLF
                readLine(in);
            }
        } else {
            int n;
            while ((n = in.read(buf)) > 0) {
                if (total + n > cap) {
                    throw new IOException("тело ответа превысило лимит " + cap + " байт");
                }
                bos.write(buf, 0, n);
                total += n;
            }
        }
        return bos.toByteArray();
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') sb.append((char) c);
        }
        return c == -1 && sb.length() == 0 ? null : sb.toString();
    }

    private static void drainHeaders(InputStream in) throws IOException {
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            // headers are irrelevant to the callers; they only have to be consumed
        }
    }

    private static int parseCode(String statusLine) {
        int space = statusLine.indexOf(' ');
        if (space < 0 || space + 4 > statusLine.length()) return -1;
        try {
            return Integer.parseInt(statusLine.substring(space + 1, space + 4));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String reason(Throwable t) {
        String m = t.getMessage();
        return m == null || m.isEmpty() ? t.getClass().getSimpleName() : m;
    }

    private static String hostOf(String urlStr) {
        try {
            return new URL(urlStr).getHost();
        } catch (Throwable t) {
            return urlStr;
        }
    }

    private static String join(List<String> parts) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) sb.append("; ");
            sb.append(parts.get(i));
        }
        return sb.toString();
    }
}
