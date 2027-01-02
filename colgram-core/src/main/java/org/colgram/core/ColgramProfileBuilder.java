package org.colgram.core;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

/**
 * Turns a parsed subscription into a sing-box profile the engine can start.
 *
 * The subscription is what the user paid for and the engine is what knows how to speak every
 * protocol in it. This sits between them and does the one job neither does: express each node in
 * the engine's own JSON shape. Everything below the profile - the cryptography, the framing, the
 * obfuscation - is the engine's, which is why a Reality or a Hysteria2 node needs no code here
 * beyond saying which fields it has.
 *
 * A profile that is subtly wrong fails at connect time, where the user sees a dead network and no
 * reason. So the output is checked with the engine's own checkConfig before it is written, and a
 * node that cannot be expressed is refused while the user is still looking at the list rather than
 * after they pressed connect.
 */
public final class ColgramProfileBuilder {

    private static final String TAG = "ColgramProfile";

    /** The engine's preferred local mixed inbound port, probed with dynamic fallback if occupied. */
    static final int MIXED_INBOUND_PORT = 2080;

    public static int resolveLocalMixedInboundPort() {
        return resolveAvailableLocalPort(MIXED_INBOUND_PORT);
    }

    public static int resolveAvailableLocalPort(int preferredPort) {
        if (preferredPort > 0 && isLocalPortAvailable(preferredPort)) {
            return preferredPort;
        }
        try (java.net.ServerSocket ss = new java.net.ServerSocket()) {
            ss.setReuseAddress(true);
            ss.bind(new java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0));
            return ss.getLocalPort();
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static boolean isLocalPortAvailable(int port) {
        try (java.net.ServerSocket ss = new java.net.ServerSocket()) {
            ss.setReuseAddress(false);
            ss.bind(new java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), port));
            return true;
        } catch (Throwable occupied) {
            return false;
        }
    }

    /** Explicit sing-box outbound tag forwarding Telegram DC/domain TCP traffic to Colgram's local MTProto-WSS bridge. */
    public static final String TELEGRAM_BRIDGE_OUTBOUND_TAG = "telegram-bridge";

    private static final String[] TELEGRAM_DC_IPV4_CIDRS = {
            "149.154.160.0/20",
            "91.108.4.0/22",
            "91.108.8.0/22",
            "91.108.12.0/22",
            "91.108.16.0/22",
            "91.108.20.0/22",
            "91.108.56.0/22",
            "95.161.64.0/20"
    };

    private static final String[] TELEGRAM_DC_IPV6_CIDRS = {
            "2001:67c:4e8::/48",
            "2001:b28:f23c::/47",
            "2001:b28:f23f::/48"
    };

    private static final String[] TELEGRAM_DOMAIN_SUFFIXES = {
            "telegram.org",
            "t.me",
            "telegra.ph",
            "telesco.pe",
            "tdesktop.com",
            "cdn-telegram.org",
            "telegram.dog",
            "tx.me"
    };

    private static final String[] ANYDESK_DOMAIN_SUFFIXES = {
            "net.anydesk.com",
            "anydesk.com"
    };

    private static final String[] DISCORD_VOICE_DOMAIN_SUFFIXES = {
            "discord.media",
            "discord.gg",
            "discordapp.com",
            "discordapp.net",
            "discord.com"
    };

    private static final String[] DOMESTIC_UDP_DIRECT_SUFFIXES = {
            ".ru",
            ".xn--p1ai",
            ".su"
    };

    private static final ThreadLocal<Boolean> SYSTEM_DPI_METERED_OVERRIDE = new ThreadLocal<>();
    private static final ThreadLocal<Integer> SYSTEM_DPI_MASQUE_UDP_PORT_OVERRIDE = new ThreadLocal<>();

    private static int resolveSystemDpiMasqueUdpPort(int masqueTelegramPort) {
        Integer override = SYSTEM_DPI_MASQUE_UDP_PORT_OVERRIDE.get();
        if (override != null) {
            return override.intValue();
        }
        if (masqueTelegramPort > 0 && masqueTelegramPort <= 65535) {
            return masqueTelegramPort;
        }
        try {
            if (org.colgram.core.net.MasqueH2Engine.isBound()) {
                int p = org.colgram.core.net.MasqueH2Engine.activePort();
                if (p > 0 && p <= 65535) {
                    return p;
                }
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    private static boolean resolveSystemDpiMetered() {
        Boolean override = SYSTEM_DPI_METERED_OVERRIDE.get();
        if (override != null) {
            return override.booleanValue();
        }
        try {
            if (ColgramDpiBypass.isCellularNetwork()) {
                return true;
            }
            android.content.Context ctx = ColgramDpiBypass.resolveAppContext();
            if (ctx != null) {
                android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                        ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
                if (cm != null && cm.isActiveNetworkMetered()) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** Returns official Telegram DC IPv4 (and optionally IPv6) CIDRs for system-wide VPN routing rules. */
    public static String[] telegramDcIpCidrs(boolean includeIpv6) {
        if (!includeIpv6) {
            return TELEGRAM_DC_IPV4_CIDRS.clone();
        }
        String[] all = new String[TELEGRAM_DC_IPV4_CIDRS.length + TELEGRAM_DC_IPV6_CIDRS.length];
        System.arraycopy(TELEGRAM_DC_IPV4_CIDRS, 0, all, 0, TELEGRAM_DC_IPV4_CIDRS.length);
        System.arraycopy(TELEGRAM_DC_IPV6_CIDRS, 0, all, TELEGRAM_DC_IPV4_CIDRS.length, TELEGRAM_DC_IPV6_CIDRS.length);
        return all;
    }

    /** Returns Telegram domain suffixes matched for system-wide TCP bridge routing and VoIP UDP exemption. */
    public static String[] telegramDomainSuffixes() {
        return TELEGRAM_DOMAIN_SUFFIXES.clone();
    }

    private static JSONArray toJsonArray(String[] items) {
        JSONArray arr = new JSONArray();
        for (String item : items) {
            arr.put(item);
        }
        return arr;
    }

    private static JSONObject buildTelegramBridgeOutbound(String host, int port, String username, String password)
            throws org.json.JSONException {
        JSONObject bridge = new JSONObject()
                .put("type", "socks")
                .put("tag", TELEGRAM_BRIDGE_OUTBOUND_TAG)
                .put("server", host.trim())
                .put("server_port", port)
                .put("version", "5");
        if (username != null && !username.isEmpty()) {
            bridge.put("username", username).put("password", password);
        }
        return bridge;
    }

    private static void appendTelegramVoipUdpRules(JSONArray rules) throws org.json.JSONException {
        // Exempt Telegram VoIP / STUN / DC UDP traffic BEFORE UDP:443 QUIC rejection so calls never drop.
        rules.put(new JSONObject()
                .put("network", "udp")
                .put("ip_cidr", toJsonArray(telegramDcIpCidrs(true)))
                .put("outbound", "direct"));
        rules.put(new JSONObject()
                .put("network", "udp")
                .put("domain_suffix", toJsonArray(TELEGRAM_DOMAIN_SUFFIXES))
                .put("outbound", "direct"));
    }

    private static void appendTelegramTcpBridgeRules(JSONArray rules) throws org.json.JSONException {
        // Explicitly forward ALL stock Telegram / third-party TG client TCP traffic (DC1..DC5 IPv4+IPv6 CIDRs
        // on ports 443/80/5222 and Telegram domains) to Colgram's protected local MTProto-WSS bridge.
        rules.put(new JSONObject()
                .put("network", "tcp")
                .put("ip_cidr", toJsonArray(telegramDcIpCidrs(true)))
                .put("outbound", TELEGRAM_BRIDGE_OUTBOUND_TAG));
        rules.put(new JSONObject()
                .put("network", "tcp")
                .put("domain_suffix", toJsonArray(TELEGRAM_DOMAIN_SUFFIXES))
                .put("outbound", TELEGRAM_BRIDGE_OUTBOUND_TAG));
    }

    private ColgramProfileBuilder() {}

    /**
     * A profile for one node.
     *
     * @throws IllegalArgumentException when the node cannot be expressed, with the reason
     */
    public static String forNode(ColgramSubscription.Node node) {
        if (node == null) throw new IllegalArgumentException("не выбран узел");
        JSONObject outbound;
        try {
            outbound = outboundFor(node);
        } catch (Exception e) {
            // A node whose own fields are malformed is refused here, with the reason, rather than
            // becoming a profile the engine rejects later with nothing to point at.
            throw new IllegalArgumentException("узел не удалось описать: " + e.getMessage(), e);
        }
        if (outbound == null) {
            throw new IllegalArgumentException("протокол " + node.protocol + " движок не понимает");
        }
        return assemble(new JSONArray().put(outbound));
    }

    /** A pinned node: selection never silently changes country or escapes via direct/urltest. */
    public static String forSelectedNode(ColgramSubscription.Node node) {
        if (node == null || !node.usable) throw new IllegalArgumentException("не выбран подходящий узел");
        try {
            JSONObject outbound = outboundFor(node);
            if (outbound == null) throw new IllegalArgumentException("протокол узла не поддерживается");
            outbound.put("tag", "selected");
            JSONObject root = new JSONObject();
            boolean enableIpv6 = ColgramDohResolver.hasGlobalRoutableIpv6();
            JSONArray routeCidrs = new JSONArray().put("0.0.0.0/0");
            if (enableIpv6) routeCidrs.put("::/0");
            root.put("log", new JSONObject().put("level", "warn").put("timestamp", true));
            root.put("dns", dns(enableIpv6, "selected"));
            root.put("inbounds", inbounds(enableIpv6));
            root.put("outbounds", new JSONArray().put(outbound)
                    .put(new JSONObject().put("type", "direct").put("tag", "direct")));
            JSONArray rules = new JSONArray()
                    .put(new JSONObject().put("action", "sniff"))
                    .put(new JSONObject().put("protocol", "dns").put("action", "hijack-dns"))
                    .put(new JSONObject()
                            .put("ip_cidr", routeCidrs)
                            .put("outbound", "selected"));
            root.put("route", new JSONObject()
                    .put("final", "selected")
                    .put("auto_detect_interface", true)
                    .put("default_domain_resolver", "dns-bootstrap")
                    .put("rules", rules));
            return root.toString();
        } catch (Exception failure) {
            throw new IllegalArgumentException("узел не удалось описать: " + failure.getMessage(), failure);
        }
    }

    /**
     * A profile that fails over between nodes, in the order given.
     *
     * A subscription is rarely one server. When the first is blocked or simply slow, the engine
     * moving to the next without the user noticing is the whole point of holding several.
     */
    public static String forNodes(List<ColgramSubscription.Node> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            throw new IllegalArgumentException("в подписке нет узлов");
        }
        JSONArray outbounds = new JSONArray();
        for (ColgramSubscription.Node node : nodes) {
            try {
                JSONObject outbound = outboundFor(node);
                if (outbound != null) outbounds.put(outbound);
            } catch (Throwable t) {
                Log.i(TAG, "skipping " + node + ": " + t.getMessage());
            }
        }
        if (outbounds.length() == 0) {
            throw new IllegalArgumentException("ни один узел подписки не удалось описать");
        }
        return assemble(outbounds);
    }

    private static String assemble(JSONArray outbounds) {
        try {
            JSONArray members = new JSONArray();
            for (int i = 0; i < outbounds.length(); i++) {
                members.put(outbounds.getJSONObject(i).getString("tag"));
            }
            // Keep "direct" as a declared outbound for sing-box rules, but exclude it from the
            // urltest group so a fast direct probe on a blocked ISP cannot hijack subscription traffic.
            outbounds.put(new JSONObject().put("type", "direct").put("tag", "direct"));
            // A urltest group, because a subscription is rarely one server and the point of
            // holding several is that the engine moves on when the first is blocked. Without it
            // the tunnel happily binds to a dead node and stays there.
            outbounds.put(new JSONObject()
                    .put("type", "urltest")
                    .put("tag", "auto")
                    .put("outbounds", members)
                    .put("interval", "10m")
                    .put("tolerance", 150)
                    .put("interrupt_exist_connections", false));

            // Everything through the group: that is what the user paid for. Without this rule
            // the TUN comes up and routes nothing, which looks exactly like a broken subscription.
            boolean enableIpv6 = ColgramDohResolver.hasGlobalRoutableIpv6();
            JSONArray routeCidrs = new JSONArray().put("0.0.0.0/0");
            if (enableIpv6) routeCidrs.put("::/0");
            JSONArray rules = new JSONArray()
                    .put(new JSONObject().put("action", "sniff"))
                    .put(new JSONObject().put("protocol", "dns").put("action", "hijack-dns"))
                    .put(new JSONObject()
                            .put("ip_cidr", routeCidrs)
                            .put("outbound", "auto"));

            JSONObject root = new JSONObject();
            root.put("log", new JSONObject().put("level", "warn").put("timestamp", true));
            root.put("dns", dns(enableIpv6, "auto"));
            root.put("inbounds", inbounds(enableIpv6));
            root.put("outbounds", outbounds);
            root.put("route", new JSONObject()
                    .put("final", "auto")
                    .put("auto_detect_interface", true)
                    .put("default_domain_resolver", "dns-bootstrap")
                    .put("rules", rules));
            return root.toString();
        } catch (Exception e) {
            throw new IllegalStateException("не удалось собрать профиль: " + e.getMessage(), e);
        }
    }

    private static JSONObject outboundFor(ColgramSubscription.Node node) throws Exception {
        String type = outboundType(node.protocol);
        if (type == null) return null;
        JSONObject out = new JSONObject();
        out.put("tag", node.name != null ? node.name : node.protocol + "-outbound");
        out.put("type", type);
        out.put("server", node.address);
        out.put("server_port", node.port);

        if (ColgramSubscription.TROJAN.equals(node.protocol)) {
            out.put("password", orEmpty(node.password));
            addStreamSecurity(out, node, false);
        } else if (ColgramSubscription.VLESS.equals(node.protocol)) {
            out.put("uuid", orEmpty(node.uuid));
            out.put("flow", orEmpty(node.flow));
            addStreamSecurity(out, node, true);
        } else if (ColgramSubscription.VMESS.equals(node.protocol)) {
            out.put("uuid", orEmpty(node.uuid));
            out.put("security", node.method != null ? node.method : "auto");
            out.put("alter_id", 0);
            if ("tls".equalsIgnoreCase(node.security)) addStreamSecurity(out, node, false);
        } else if (ColgramSubscription.SHADOWSOCKS.equals(node.protocol)) {
            out.put("method", orEmpty(node.method));
            out.put("password", orEmpty(node.password));
        } else if (ColgramSubscription.HYSTERIA2.equals(node.protocol)) {
            out.put("password", orEmpty(node.password));
            // Let sing-box Hysteria2 use adaptive BBR congestion control instead of Brutal 200 Mbps flood on weak links.
            // Hysteria is QUIC, and QUIC is what a censor fingerprints most easily, so a wrong
            // server name is rejected in a way that looks exactly like packet loss.
            if (node.sni != null && !node.sni.isEmpty()) {
                out.put("tls", new JSONObject()
                        .put("enabled", true)
                        .put("server_name", node.sni)
                        .put("insecure", false));
            }
        } else if (ColgramSubscription.HYSTERIA.equals(node.protocol)) {
            // Hysteria v1 takes "auth", not "password". The engine rejects the wrong field by
            // name rather than ignoring it, so a profile written from v2's shape would fail to
            // start with a v1 node and look like a broken subscription.
            out.put("auth", orEmpty(node.password));
            out.put("up_mbps", 50);
            out.put("down_mbps", 200);
            // Hysteria v1 is QUIC, and QUIC has no plain form: the engine refuses to start
            // without TLS rather than falling back, so this is required, not conditional. The
            // server name still has to be right or the handshake is rejected in a way that looks
            // exactly like packet loss.
            out.put("tls", new JSONObject()
                    .put("enabled", true)
                    .put("server_name", orEmpty(node.sni))
                    .put("insecure", false));
        } else if (ColgramSubscription.SOCKS.equals(node.protocol)
                || ColgramSubscription.HTTP.equals(node.protocol)) {
            if (node.password != null && !node.password.isEmpty()) {
                out.put("username", orEmpty(node.uuid));
                out.put("password", node.password);
            }
        }

        if ((ColgramSubscription.VLESS.equals(node.protocol) || ColgramSubscription.TROJAN.equals(node.protocol))
                && node.transport != null && !node.transport.isEmpty()
                && !"tcp".equalsIgnoreCase(node.transport) && !"raw".equalsIgnoreCase(node.transport)
                && !"ws".equalsIgnoreCase(node.transport)) {
            throw new IllegalArgumentException("этот транспорт узла не поддерживается");
        }
        if (node.network == 1 || "ws".equalsIgnoreCase(node.transport)) {
            out.put("transport", new JSONObject()
                    .put("type", "ws")
                    .put("path", node.path != null ? node.path : "/")
                    .put("headers", node.host == null || node.host.isEmpty() ? new JSONObject()
                            : new JSONObject().put("Host", node.host)));
        }
        return out;
    }

    private static void addStreamSecurity(JSONObject outbound, ColgramSubscription.Node node,
                                          boolean allowPlain) throws Exception {
        String mode = node.security == null ? "" : node.security.trim().toLowerCase(java.util.Locale.ROOT);
        boolean hasKey = node.publicKey != null && !node.publicKey.isEmpty();
        if ("none".equals(mode) && allowPlain && !hasKey) return;
        if (!mode.isEmpty() && !"tls".equals(mode) && !"reality".equals(mode)) {
            throw new IllegalArgumentException("этот режим защиты узла не поддерживается");
        }
        boolean reality = "reality".equals(mode) || (mode.isEmpty() && hasKey);
        if (reality && (!hasKey || node.sni == null || node.sni.isEmpty())) {
            throw new IllegalArgumentException("для REALITY нужны публичный ключ и SNI");
        }
        JSONObject tls = new JSONObject().put("enabled", true).put("insecure", false);
        if (node.sni != null && !node.sni.isEmpty()) tls.put("server_name", node.sni);
        if (reality) {
            tls.put("utls", new JSONObject().put("enabled", true).put("fingerprint", "chrome"));
            tls.put("reality", new JSONObject().put("enabled", true)
                    .put("public_key", node.publicKey).put("short_id", orEmpty(node.shortId)));
        }
        outbound.put("tls", tls);
    }

    private static String outboundType(String protocol) {
        if (protocol == null) return null;
        switch (protocol) {
            case ColgramSubscription.VLESS: return "vless";
            case ColgramSubscription.VMESS: return "vmess";
            case ColgramSubscription.TROJAN: return "trojan";
            case ColgramSubscription.SHADOWSOCKS: return "shadowsocks";
            case ColgramSubscription.HYSTERIA: return "hysteria";
            case ColgramSubscription.HYSTERIA2: return "hysteria2";
            case ColgramSubscription.SOCKS: return "socks";
            case ColgramSubscription.HTTP: return "http";
            case ColgramSubscription.WIREGUARD: return "wireguard";
            default: return null;
        }
    }

    /** Ephemeral TUN profile. The service additionally enforces the caller package. */
    public static String forCallSocks(String host, int port, String username, String password) {
        if (host == null || host.trim().isEmpty() || port < 1 || port > 65535) {
            throw new IllegalArgumentException("Некорректный адрес SOCKS5");
        }
        if ((username == null || username.isEmpty()) != (password == null || password.isEmpty())
                || (username != null && username.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 255)
                || (password != null && password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 255)) {
            throw new IllegalArgumentException("Некорректные данные авторизации SOCKS5");
        }
        try {
            JSONObject outbound = new JSONObject().put("type", "socks").put("tag", "call-socks")
                    .put("server", host.trim()).put("server_port", port).put("version", "5");
            if (username != null && !username.isEmpty()) {
                outbound.put("username", username).put("password", password);
            }
            return new JSONObject()
                    .put("log", new JSONObject().put("disabled", true))
                    .put("dns", new JSONObject().put("servers", new JSONArray()
                            .put(new JSONObject()
                                    .put("type", "https").put("tag", "call-dns")
                                    .put("server", "94.140.14.14").put("path", "/dns-query")
                                    .put("detour", "call-socks"))
                            .put(new JSONObject()
                                    .put("type", "https").put("tag", "call-dns-google")
                                    .put("server", "8.8.8.8").put("path", "/dns-query")
                                    .put("detour", "call-socks")))
                            .put("final", "call-dns"))
                    .put("inbounds", new JSONArray().put(tunInbound().put("mtu", 1400)))
                    .put("outbounds", new JSONArray().put(outbound))
                    .put("route", new JSONObject().put("final", "call-socks")
                            .put("auto_detect_interface", true)
                            .put("rules", new JSONArray().put(new JSONObject()
                                    .put("port", 53).put("action", "hijack-dns"))))
                    .toString();
        } catch (org.json.JSONException invalid) {
            throw new IllegalArgumentException("Некорректный профиль SOCKS5");
        }
    }

    /**
     * Whole-device Local DPI Bypass TUN profile (YouTube, Discord, Chrome, Instagram, Telegram).
     * Rejects UDP:443 (QUIC/HTTP3) so browsers/apps fall back in <1ms to TCP TLS 443, where
     * ColgramDpiBypass slices the TLS SNI hostname across RFC-valid TLS records and TCP segments;
     * hijacks port 53 DNS through uncensored AdGuard/Google/Cloudflare/Quad9 DoH over the
     * protected, SNI-desynced local SOCKS5 so ISP DNS poisoning and 1.1.1.1 drops are defeated.
     */
    public static String forSystemDpiSocks(String host, int port, String username, String password) {
        return forSystemDpiSocks(host, port, username, password, 0);
    }

    /**
     * Whole-device Local DPI Bypass TUN profile with optional local multi-provider DoH DNS proxy
     * port (`localDnsPort > 0`), eliminating single-provider DNS blackouts on mobile carriers,
     * using MTU 1400 on IPv4-only / Wi-Fi networks and 1280 when IPv6 is enabled (LTE/464XLAT safety).
     */
    public static String forSystemDpiSocks(String host, int port, String username, String password,
                                           int localDnsPort) {
        return forSystemDpiSocks(host, port, username, password, localDnsPort, false);
    }

    static String[] systemDpiRouteExcludeCidrs(boolean enableIpv6) {
        if (enableIpv6) {
            return new String[]{
                    "0.0.0.0/8",
                    "10.0.0.0/8", "100.64.0.0/10", "169.254.0.0/16",
                    "172.16.0.0/12", "192.168.0.0/16",
                    "224.0.0.0/4", "240.0.0.0/4", "255.255.255.255/32",
                    "fe80::/10", "fc00::/7", "ff00::/8"
            };
        }
        return new String[]{
                "0.0.0.0/8",
                "10.0.0.0/8", "100.64.0.0/10", "169.254.0.0/16",
                "172.16.0.0/12", "192.168.0.0/16",
                "224.0.0.0/4", "240.0.0.0/4", "255.255.255.255/32"
        };
    }

    /**
     * Subtracts {@code keeps} IPv4 CIDRs (such as TUN subnet {@code 172.19.0.0/30} and TUN DNS
     * {@code 172.19.0.2/32}) from {@code excludes} IPv4 CIDRs, returning minimal strictly disjoint
     * IPv4 exclude CIDRs safe to pass to Android 13+ {@code VpnService.Builder.excludeRoute}
     * alongside {@code addRoute("0.0.0.0", 0)}.
     */
    public static java.util.List<String> subtractIpv4Cidrs(
            java.util.List<String> excludes, java.util.List<String> keeps) {
        java.util.List<long[]> excluded = new java.util.ArrayList<>();
        if (excludes != null) {
            for (String raw : excludes) {
                long[] interval = parseIpv4CidrInterval(raw);
                if (interval != null) excluded.add(interval);
            }
        }
        java.util.List<String> out = new java.util.ArrayList<>();
        if (excluded.isEmpty()) return out;
        excluded.sort((a, b) -> {
            int cmp = Long.compare(a[0], b[0]);
            return cmp != 0 ? cmp : Long.compare(a[1], b[1]);
        });
        java.util.List<long[]> merged = new java.util.ArrayList<>();
        for (long[] cur : excluded) {
            if (merged.isEmpty()) {
                merged.add(new long[]{cur[0], cur[1]});
            } else {
                long[] prev = merged.get(merged.size() - 1);
                if (cur[0] <= prev[1] + 1L) {
                    if (cur[1] > prev[1]) prev[1] = cur[1];
                } else {
                    merged.add(new long[]{cur[0], cur[1]});
                }
            }
        }
        if (keeps != null && !keeps.isEmpty()) {
            for (String rawKeep : keeps) {
                long[] keep = parseIpv4CidrInterval(rawKeep);
                if (keep == null) continue;
                java.util.List<long[]> nextMerged = new java.util.ArrayList<>(merged.size() + 2);
                for (long[] blk : merged) {
                    if (keep[1] < blk[0] || keep[0] > blk[1]) {
                        nextMerged.add(blk);
                    } else {
                        if (keep[0] > blk[0]) {
                            nextMerged.add(new long[]{blk[0], keep[0] - 1L});
                        }
                        if (keep[1] < blk[1]) {
                            nextMerged.add(new long[]{keep[1] + 1L, blk[1]});
                        }
                    }
                }
                merged = nextMerged;
            }
        }
        for (long[] blk : merged) {
            appendIpv4RangeAsCidrs(blk[0], blk[1], out);
        }
        return out;
    }

    /**
     * Subtracts {@code keeps} IPv6 CIDRs (such as TUN subnet {@code fdfe:dcba:9876::/126} and TUN
     * DNS {@code fdfe:dcba:9876::2/128}) from {@code excludes} IPv6 CIDRs, returning minimal
     * strictly disjoint IPv6 exclude CIDRs safe to pass to Android 13+
     * {@code VpnService.Builder.excludeRoute} alongside {@code addRoute("::", 0)}.
     */
    public static java.util.List<String> subtractIpv6Cidrs(
            java.util.List<String> excludes, java.util.List<String> keeps) {
        java.util.List<java.math.BigInteger[]> excluded = new java.util.ArrayList<>();
        if (excludes != null) {
            for (String raw : excludes) {
                java.math.BigInteger[] interval = parseIpv6CidrInterval(raw);
                if (interval != null) excluded.add(interval);
            }
        }
        java.util.List<String> out = new java.util.ArrayList<>();
        if (excluded.isEmpty()) return out;
        excluded.sort((a, b) -> {
            int cmp = a[0].compareTo(b[0]);
            return cmp != 0 ? cmp : a[1].compareTo(b[1]);
        });
        java.util.List<java.math.BigInteger[]> merged = new java.util.ArrayList<>();
        for (java.math.BigInteger[] cur : excluded) {
            if (merged.isEmpty()) {
                merged.add(new java.math.BigInteger[]{cur[0], cur[1]});
            } else {
                java.math.BigInteger[] prev = merged.get(merged.size() - 1);
                if (cur[0].compareTo(prev[1].add(java.math.BigInteger.ONE)) <= 0) {
                    if (cur[1].compareTo(prev[1]) > 0) prev[1] = cur[1];
                } else {
                    merged.add(new java.math.BigInteger[]{cur[0], cur[1]});
                }
            }
        }
        if (keeps != null && !keeps.isEmpty()) {
            for (String rawKeep : keeps) {
                java.math.BigInteger[] keep = parseIpv6CidrInterval(rawKeep);
                if (keep == null) continue;
                java.util.List<java.math.BigInteger[]> nextMerged = new java.util.ArrayList<>(merged.size() + 2);
                for (java.math.BigInteger[] blk : merged) {
                    if (keep[1].compareTo(blk[0]) < 0 || keep[0].compareTo(blk[1]) > 0) {
                        nextMerged.add(blk);
                    } else {
                        if (keep[0].compareTo(blk[0]) > 0) {
                            nextMerged.add(new java.math.BigInteger[]{
                                    blk[0], keep[0].subtract(java.math.BigInteger.ONE)});
                        }
                        if (keep[1].compareTo(blk[1]) < 0) {
                            nextMerged.add(new java.math.BigInteger[]{
                                    keep[1].add(java.math.BigInteger.ONE), blk[1]});
                        }
                    }
                }
                merged = nextMerged;
            }
        }
        for (java.math.BigInteger[] blk : merged) {
            appendIpv6RangeAsCidrs(blk[0], blk[1], out);
        }
        return out;
    }

    private static final java.math.BigInteger MAX_IPV6 =
            java.math.BigInteger.ONE.shiftLeft(128).subtract(java.math.BigInteger.ONE);

    private static java.math.BigInteger[] parseIpv6CidrInterval(String cidr) {
        if (cidr == null) return null;
        String trimmed = cidr.trim();
        if (trimmed.isEmpty() || trimmed.indexOf(':') < 0) return null;
        int slash = trimmed.indexOf('/');
        String ipPart = slash >= 0 ? trimmed.substring(0, slash).trim() : trimmed;
        if (ipPart.startsWith("[") && ipPart.endsWith("]") && ipPart.length() > 2) {
            ipPart = ipPart.substring(1, ipPart.length() - 1);
        }
        int prefix = 128;
        if (slash >= 0) {
            try {
                prefix = Integer.parseInt(trimmed.substring(slash + 1).trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        if (prefix < 0 || prefix > 128) return null;
        for (int i = 0; i < ipPart.length(); i++) {
            char c = ipPart.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex && c != ':' && c != '.') return null;
        }
        try {
            java.net.InetAddress addr = java.net.InetAddress.getByName(ipPart);
            if (!(addr instanceof java.net.Inet6Address)) return null;
            byte[] bytes = addr.getAddress();
            if (bytes == null || bytes.length != 16) return null;
            java.math.BigInteger ip = new java.math.BigInteger(1, bytes);
            int hostBits = 128 - prefix;
            if (hostBits == 128) {
                return new java.math.BigInteger[]{java.math.BigInteger.ZERO, MAX_IPV6};
            }
            java.math.BigInteger start = ip.shiftRight(hostBits).shiftLeft(hostBits);
            java.math.BigInteger end = start.add(
                    java.math.BigInteger.ONE.shiftLeft(hostBits).subtract(java.math.BigInteger.ONE));
            return new java.math.BigInteger[]{start, end};
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void appendIpv6RangeAsCidrs(
            java.math.BigInteger lo, java.math.BigInteger hi, java.util.List<String> out) {
        while (lo.compareTo(hi) <= 0) {
            int maxAlign = (lo.signum() == 0) ? 128 : Math.min(128, lo.getLowestSetBit());
            java.math.BigInteger span = hi.subtract(lo).add(java.math.BigInteger.ONE);
            int maxSpan = span.bitLength() - 1;
            int k = Math.min(maxAlign, maxSpan);
            int prefix = 128 - k;
            String formatted = formatIpv6Address(lo);
            if (formatted == null) break;
            out.add(formatted + "/" + prefix);
            lo = lo.add(java.math.BigInteger.ONE.shiftLeft(k));
        }
    }

    private static String formatIpv6Address(java.math.BigInteger value) {
        if (value == null || value.signum() < 0 || value.compareTo(MAX_IPV6) > 0) return null;
        byte[] raw = value.toByteArray();
        byte[] bytes16 = new byte[16];
        int srcPos = Math.max(0, raw.length - 16);
        int len = Math.min(raw.length, 16);
        System.arraycopy(raw, srcPos, bytes16, 16 - len, len);
        try {
            return java.net.InetAddress.getByAddress(bytes16).getHostAddress();
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Computes minimal complementary IPv4 CIDRs covering {@code 0.0.0.0/0} minus the supplied
     * IPv4 exclusion CIDRs (for Android API &lt; 33 where {@code VpnService.Builder.excludeRoute}
     * is unavailable).
     */
    public static java.util.List<String> computeComplementaryIpv4Routes(String[] excludeCidrs) {
        return computeComplementaryIpv4Routes(excludeCidrs, null);
    }

    /**
     * Computes minimal complementary IPv4 CIDRs covering {@code 0.0.0.0/0} minus {@code excludeCidrs},
     * while preserving any {@code includeCidrs} (such as the TUN DNS server {@code 172.19.0.2/32} and
     * TUN subnet {@code 172.19.0.0/30} that fall inside RFC1918 {@code 172.16.0.0/12}).
     */
    public static java.util.List<String> computeComplementaryIpv4Routes(
            String[] excludeCidrs, String[] includeCidrs) {
        java.util.List<long[]> excluded = new java.util.ArrayList<>();
        if (excludeCidrs != null) {
            for (String raw : excludeCidrs) {
                long[] interval = parseIpv4CidrInterval(raw);
                if (interval != null) excluded.add(interval);
            }
        }
        java.util.List<String> out = new java.util.ArrayList<>();
        if (excluded.isEmpty()) {
            out.add("0.0.0.0/0");
            return out;
        }
        excluded.sort((a, b) -> {
            int cmp = Long.compare(a[0], b[0]);
            return cmp != 0 ? cmp : Long.compare(a[1], b[1]);
        });
        java.util.List<long[]> merged = new java.util.ArrayList<>();
        for (long[] cur : excluded) {
            if (merged.isEmpty()) {
                merged.add(new long[]{cur[0], cur[1]});
            } else {
                long[] prev = merged.get(merged.size() - 1);
                if (cur[0] <= prev[1] + 1L) {
                    if (cur[1] > prev[1]) prev[1] = cur[1];
                } else {
                    merged.add(new long[]{cur[0], cur[1]});
                }
            }
        }
        if (includeCidrs != null && includeCidrs.length > 0) {
            for (String rawInc : includeCidrs) {
                long[] inc = parseIpv4CidrInterval(rawInc);
                if (inc == null) continue;
                java.util.List<long[]> nextMerged = new java.util.ArrayList<>(merged.size() + 2);
                for (long[] blk : merged) {
                    if (inc[1] < blk[0] || inc[0] > blk[1]) {
                        nextMerged.add(blk);
                    } else {
                        if (inc[0] > blk[0]) {
                            nextMerged.add(new long[]{blk[0], inc[0] - 1L});
                        }
                        if (inc[1] < blk[1]) {
                            nextMerged.add(new long[]{inc[1] + 1L, blk[1]});
                        }
                    }
                }
                merged = nextMerged;
            }
        }
        long cursor = 0L;
        final long maxIp = 0xFFFFFFFFL;
        for (long[] blk : merged) {
            if (cursor < blk[0]) {
                appendIpv4RangeAsCidrs(cursor, blk[0] - 1L, out);
            }
            if (blk[1] >= maxIp) {
                cursor = maxIp + 1L;
                break;
            }
            if (blk[1] + 1L > cursor) {
                cursor = blk[1] + 1L;
            }
        }
        if (cursor <= maxIp) {
            appendIpv4RangeAsCidrs(cursor, maxIp, out);
        }
        return out;
    }

    private static long[] parseIpv4CidrInterval(String cidr) {
        if (cidr == null) return null;
        String trimmed = cidr.trim();
        if (trimmed.isEmpty() || trimmed.indexOf(':') >= 0) return null;
        int slash = trimmed.indexOf('/');
        String ipPart = slash >= 0 ? trimmed.substring(0, slash).trim() : trimmed;
        int prefix = 32;
        if (slash >= 0) {
            try {
                prefix = Integer.parseInt(trimmed.substring(slash + 1).trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        if (prefix < 0 || prefix > 32) return null;
        String[] parts = ipPart.split("\\.", -1);
        if (parts.length != 4) return null;
        long ip = 0L;
        for (String p : parts) {
            int octet;
            try {
                octet = Integer.parseInt(p);
            } catch (NumberFormatException ignored) {
                return null;
            }
            if (octet < 0 || octet > 255) return null;
            ip = (ip << 8) | octet;
        }
        long mask = prefix == 0 ? 0L : (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
        long start = ip & mask;
        long end = start | (~mask & 0xFFFFFFFFL);
        return new long[]{start, end};
    }

    private static void appendIpv4RangeAsCidrs(long lo, long hi, java.util.List<String> out) {
        while (lo <= hi) {
            int maxAlign = (lo == 0L) ? 32 : Long.numberOfTrailingZeros(lo);
            long span = hi - lo + 1L;
            int maxSpan = 63 - Long.numberOfLeadingZeros(span);
            int k = Math.min(maxAlign, maxSpan);
            int prefix = 32 - k;
            out.add(((lo >>> 24) & 0xFF) + "." + ((lo >>> 16) & 0xFF) + "."
                    + ((lo >>> 8) & 0xFF) + "." + (lo & 0xFF) + "/" + prefix);
            long step = 1L << k;
            if (lo > 0xFFFFFFFFL - step + 1L) break;
            lo += step;
        }
    }

    /**
     * Whole-device Local DPI Bypass TUN profile with optional local multi-provider DoH DNS proxy
     * and automatic Dual-Stack IPv6 support when the carrier provides globally routable IPv6
     * (punching through IPv4-only mobile whitelists while avoiding dead IPv6 routes on IPv4-only Wi-Fi).
     */
    public static String forSystemDpiSocks(String host, int port, String username, String password,
                                           int localDnsPort, boolean enableIpv6) {
        return forSystemDpiSocks(host, port, username, password, localDnsPort, enableIpv6, 0);
    }

    private static void appendMasqueUdpRules(JSONArray rules) throws org.json.JSONException {
        // Keep domestic UDP direct before routing AnyDesk & Discord Voice UDP through masque-udp.
        rules.put(new JSONObject()
                        .put("network", "udp")
                        .put("domain_suffix", toJsonArray(DOMESTIC_UDP_DIRECT_SUFFIXES))
                        .put("outbound", "direct"))
                .put(new JSONObject()
                        .put("network", "udp")
                        .put("domain_suffix", toJsonArray(ANYDESK_DOMAIN_SUFFIXES))
                        .put("outbound", "masque-udp"))
                .put(new JSONObject()
                        .put("network", "udp")
                        .put("port", new JSONArray().put(6568).put(7070))
                        .put("outbound", "masque-udp"))
                .put(new JSONObject()
                        .put("network", "udp")
                        .put("domain_suffix", toJsonArray(DISCORD_VOICE_DOMAIN_SUFFIXES))
                        .put("outbound", "masque-udp"))
                .put(new JSONObject()
                        .put("network", "udp")
                        .put("domain_suffix", new JSONArray()
                                .put("googlevideo.com")
                                .put("youtube.com")
                                .put("ytimg.com")
                                .put("ggpht.com")
                                .put("googleapis.com")
                                .put("google.com"))
                        .put("outbound", "direct"))
                .put(new JSONObject()
                        .put("network", "udp")
                        .put("port_range", new JSONArray().put("50000:65535"))
                        .put("outbound", "masque-udp"));
    }

    private static JSONObject buildMasqueUdpOutbound(int masqueUdpPort) throws org.json.JSONException {
        return new JSONObject()
                .put("type", "socks")
                .put("tag", "masque-udp")
                .put("server", "127.0.0.1")
                .put("server_port", masqueUdpPort)
                .put("version", "5");
    }

    public static String forSystemDpiSocks(String host, int port, String username, String password,
                                           int localDnsPort, boolean enableIpv6, int masqueTelegramPort) {
        if (host == null || host.trim().isEmpty() || port < 1 || port > 65535) {
            throw new IllegalArgumentException("Некорректный адрес локального обхода");
        }
        try {
            boolean isCellularOrMetered = resolveSystemDpiMetered();
            int masqueUdpPort = resolveSystemDpiMasqueUdpPort(masqueTelegramPort);
            boolean hasMasqueUdp = masqueUdpPort > 0 && masqueUdpPort <= 65535;
            JSONObject outbound = new JSONObject().put("type", "socks").put("tag", "call-socks")
                    .put("server", host.trim()).put("server_port", port).put("version", "5");
            if (username != null && !username.isEmpty()) {
                outbound.put("username", username).put("password", password);
            }
            JSONArray dnsServers = new JSONArray();
            String finalDnsTag;
            if (localDnsPort > 0 && localDnsPort <= 65535) {
                dnsServers.put(new JSONObject()
                        .put("type", "udp")
                        .put("tag", "sys-dns-local")
                        .put("server", "127.0.0.1")
                        .put("server_port", localDnsPort));
                finalDnsTag = "sys-dns-local";
            } else {
                dnsServers
                        .put(new JSONObject()
                                .put("type", "https").put("tag", "sys-dns-adguard")
                                .put("server", "94.140.14.14").put("path", "/dns-query")
                                .put("detour", "call-socks"))
                        .put(new JSONObject()
                                .put("type", "https").put("tag", "sys-dns-google")
                                .put("server", "8.8.8.8").put("path", "/dns-query")
                                .put("detour", "call-socks"))
                        .put(new JSONObject()
                                .put("type", "https").put("tag", "sys-dns-cf")
                                .put("server", "1.1.1.1").put("path", "/dns-query")
                                .put("detour", "call-socks"))
                        .put(new JSONObject()
                                .put("type", "https").put("tag", "sys-dns-q9")
                                .put("server", "9.9.9.9").put("path", "/dns-query")
                                .put("detour", "call-socks"));
                finalDnsTag = "sys-dns-adguard";
            }
            JSONArray rules = new JSONArray()
                    .put(new JSONObject().put("port", 53).put("action", "hijack-dns"));
            appendTelegramVoipUdpRules(rules);
            // Reject QUIC before sniff (no_drop avoids 50/30s silent blackhole & 300ms UDP stalls).
            rules.put(new JSONObject().put("network", "udp").put("port", 443).put("action", "reject")
                            .put("method", "default").put("no_drop", true))
                    .put(new JSONObject().put("network", "tcp")
                            .put("port", new JSONArray().put(80).put(443).put(853).put(8443))
                            .put("action", "sniff").put("timeout", "100ms"))
                    .put(new JSONObject().put("ip_is_private", true).put("outbound", "direct"));
            appendTelegramTcpBridgeRules(rules);
            if (hasMasqueUdp) {
                appendMasqueUdpRules(rules);
            }
            // Generic UDP goes direct so idle app UDP never pins CallListener SOCKS5 slots.
            rules.put(new JSONObject().put("network", "udp").put("outbound", "direct"));
            JSONArray tunAddrs = new JSONArray().put("198.18.0.1/30");
            JSONArray routeAddrs = new JSONArray().put("0.0.0.0/0");
            if (enableIpv6) {
                tunAddrs.put("fdfe:dcba:9876::1/126");
                routeAddrs.put("::/0");
            }
            JSONArray routeExcludeAddrs = new JSONArray();
            for (String cidr : systemDpiRouteExcludeCidrs(enableIpv6)) {
                routeExcludeAddrs.put(cidr);
            }
            // MTU 1280 for IPv6 / cellular / metered hotspot (RFC 8200 / 464XLAT); 1400 on IPv4 Wi-Fi.
            int tunMtu = (enableIpv6 || isCellularOrMetered) ? 1280 : 1400;
            JSONObject sysTun = new JSONObject()
                    .put("type", "tun")
                    .put("tag", "tun-in")
                    .put("interface_name", "colgram0")
                    .put("stack", "gvisor")
                    .put("address", tunAddrs)
                    .put("mtu", tunMtu)
                    .put("auto_route", true)
                    .put("route_address", routeAddrs)
                    .put("route_exclude_address", routeExcludeAddrs)
                    .put("strict_route", true);
            // CG68: When NetPulse V2 MasqueH2Engine is running locally, route stock Telegram traffic
            // straight through MasqueH2Engine's working MASQUE H2 + NAT64 bridge instead of V1 CallListener!
            JSONObject tgBridgeOutbound = (masqueTelegramPort > 0 && masqueTelegramPort <= 65535)
                    ? buildTelegramBridgeOutbound("127.0.0.1", masqueTelegramPort, null, null)
                    : buildTelegramBridgeOutbound(host, port, username, password);
            JSONArray outbounds = new JSONArray().put(outbound).put(tgBridgeOutbound);
            if (hasMasqueUdp) {
                outbounds.put(buildMasqueUdpOutbound(masqueUdpPort));
            }
            outbounds.put(directOutbound());
            return new JSONObject()
                    .put("log", new JSONObject().put("level", "warn").put("timestamp", true))
                    .put("dns", new JSONObject()
                            .put("servers", dnsServers)
                            .put("final", finalDnsTag)
                            .put("strategy", enableIpv6 ? "prefer_ipv4" : "ipv4_only"))
                    .put("inbounds", new JSONArray().put(sysTun))
                    .put("outbounds", outbounds)
                    .put("route", new JSONObject()
                            .put("final", "call-socks")
                            .put("auto_detect_interface", true)
                            .put("rules", rules))
                    .toString();
        } catch (org.json.JSONException invalid) {
            throw new IllegalArgumentException("Некорректный профиль системного DPI-обхода");
        }
    }

    public static String forSystemDpiSocks(String host, int port, String username, String password,
                                           int localDnsPort, boolean enableIpv6, int masqueTelegramPort,
                                           boolean isCellularOrMetered) {
        return forSystemDpiSocks(host, port, username, password, localDnsPort, enableIpv6,
                masqueTelegramPort, isCellularOrMetered, masqueTelegramPort);
    }

    public static String forSystemDpiSocks(String host, int port, String username, String password,
                                           int localDnsPort, boolean enableIpv6, int masqueTelegramPort,
                                           boolean isCellularOrMetered, int masqueUdpPort) {
        Boolean prevMetered = SYSTEM_DPI_METERED_OVERRIDE.get();
        Integer prevUdpPort = SYSTEM_DPI_MASQUE_UDP_PORT_OVERRIDE.get();
        SYSTEM_DPI_METERED_OVERRIDE.set(isCellularOrMetered);
        SYSTEM_DPI_MASQUE_UDP_PORT_OVERRIDE.set(masqueUdpPort);
        try {
            return forSystemDpiSocks(host, port, username, password, localDnsPort, enableIpv6, masqueTelegramPort);
        } finally {
            if (prevMetered == null) SYSTEM_DPI_METERED_OVERRIDE.remove();
            else SYSTEM_DPI_METERED_OVERRIDE.set(prevMetered);
            if (prevUdpPort == null) SYSTEM_DPI_MASQUE_UDP_PORT_OVERRIDE.remove();
            else SYSTEM_DPI_MASQUE_UDP_PORT_OVERRIDE.set(prevUdpPort);
        }
    }

    private static JSONArray inbounds() throws Exception {
        return inbounds(ColgramDohResolver.hasGlobalRoutableIpv6());
    }

    private static JSONArray inbounds(boolean enableIpv6) throws Exception {
        JSONArray inbounds = new JSONArray();
        inbounds.put(tunInbound(enableIpv6));
        inbounds.put(new JSONObject()
                .put("type", "mixed")
                .put("tag", "mixed-in")
                .put("listen", "127.0.0.1")
                .put("listen_port", resolveLocalMixedInboundPort()));
        return inbounds;
    }

    /**
     * The TUN that makes the subscription cover the whole phone.
     *
     * This was missing, and its absence is the difference between a VPN and a local SOCKS port.
     * sing-box hands the operating system the addresses and routes it wants captured through
     * PlatformInterface.openTun, and it only does that for a `tun` inbound. Without one there is no
     * openTun call, no file descriptor and no routes installed: the service starts, the switch
     * turns blue, and every byte the phone sends goes out directly exactly as before. Nothing in
     * the app can tell that apart from a working tunnel.
     *
     * auto_route is what claims the traffic, and the field names come from the engine's own
     * published schema rather than from documentation - this engine version has no route_address
     * key at all, so a profile written against that older shape would be refused by name.
     */
    private static JSONObject tunInbound() throws org.json.JSONException {
        return tunInbound(ColgramDohResolver.hasGlobalRoutableIpv6());
    }

    private static JSONObject tunInbound(boolean enableIpv6) throws org.json.JSONException {
        JSONArray address = new JSONArray().put("172.19.0.1/30");
        JSONArray routeAddress = new JSONArray().put("0.0.0.0/0");
        if (enableIpv6) {
            address.put("fdfe:dcba:9876::1/126");
            routeAddress.put("::/0");
        }
        return new JSONObject()
                .put("type", "tun")
                .put("tag", "tun-in")
                // A fixed name so the interface is recognisable in `ip addr` when diagnosing.
                .put("interface_name", "colgram0")
                .put("stack", "gvisor")
                // The list under "address", which is this field's current name.
                //
                // An intermediate version of this wrote inet4_address and inet6_address instead, on the
                // reading that they were the modern spelling. They are the deprecated ones. The engine's
                // own schema says so, and it is the authority:
                //     Address       badoption.Listable[netip.Prefix] `json:"address"`
                //     // Deprecated: merged to Address
                //     Inet4Address  badoption.Listable[netip.Prefix] `json:"inet4_address"` schema:"omit"`
                //     // Deprecated: merged to Address
                //     Inet6Address  badoption.Listable[netip.Prefix] `json:"inet6_address"` schema:"omit"`
                // and the published TUN keys are address, route_address, route_exclude_address - with no
                // inet4 or inet6 among them. So a profile using the per-family names is refused with
                //     initialize inbound[0]: legacy tun address fields are deprecated in sing-box 1.10.0
                //     and removed in sing-box 1.12.0
                // which reads like the list form being the problem when it is the opposite: both spellings
                // are legacy and the merged one is the address list. The schema test in
                // ColgramTunInboundDeviceTest is what settles this rather than the error message.
                .put("address", address)
                .put("mtu", enableIpv6 ? 1280 : 1400)
                // The whole point: every route the device has goes into the tunnel.
                .put("auto_route", true)
                // AND the default routes, named explicitly. auto_route on its own is not enough,
                // and the engine proved it: with only auto_route it asked Android for the tunnel
                // ADDRESSES and then for NO routes at all, so the TUN would come up carrying
                // nothing - which is the same invisible failure the missing TUN inbound caused,
                // one layer further in. Measured on the device:
                //   engine asked for addresses=[172.19.0.1/30, ...] routes=[]
                .put("route_address", routeAddress)
                // strict_route stops traffic escaping around the tunnel via the physical
                // interface, which is what makes "covers the whole phone" true rather than
                // "usually covers the phone".
                .put("strict_route", true);
    }

    /**
     * Resolvers reached outside the tunnel with RU-safe DoH fallbacks alongside 1.1.1.1 so
     * TSPU throttling of 1.1.1.1 never stalls Subscription VPN DNS resolution.
     */
    private static JSONObject dns() throws Exception {
        return dns(ColgramDohResolver.hasGlobalRoutableIpv6());
    }

    private static JSONObject dns(boolean enableIpv6) throws Exception {
        return dns(enableIpv6, null);
    }

    private static JSONObject dns(boolean enableIpv6, String detourTag) throws Exception {
        boolean hasDetour = detourTag != null && !detourTag.isEmpty();
        JSONObject dnsAdguard = new JSONObject()
                .put("type", "https")
                .put("tag", "dns-adguard")
                .put("server", "94.140.14.14")
                .put("path", "/dns-query");
        JSONObject dnsGoogleIp = new JSONObject()
                .put("type", "https")
                .put("tag", "dns-google-ip")
                .put("server", "8.8.8.8")
                .put("path", "/dns-query");
        JSONObject dnsGoogle = new JSONObject()
                .put("type", "https")
                .put("tag", "dns-google")
                .put("server", "dns.google")
                .put("path", "/dns-query")
                .put("domain_resolver", "dns-google-ip");
        JSONObject dnsSb = new JSONObject()
                .put("type", "https")
                .put("tag", "dns-sb")
                .put("server", "doh.dns.sb")
                .put("path", "/dns-query")
                .put("domain_resolver", "dns-adguard");
        JSONObject dnsOut = new JSONObject()
                .put("type", "https")
                .put("tag", "dns-out")
                .put("server", "1.1.1.1")
                .put("path", "/dns-query");
        if (hasDetour) {
            dnsAdguard.put("detour", detourTag);
            dnsGoogleIp.put("detour", detourTag);
            dnsGoogle.put("detour", detourTag);
            dnsSb.put("detour", detourTag);
            dnsOut.put("detour", detourTag);
        }
        // Direct IP-literal bootstrap resolver avoids routing loops when resolving outbound hostnames.
        JSONArray servers = new JSONArray()
                .put(new JSONObject()
                        .put("type", "https")
                        .put("tag", "dns-bootstrap")
                        .put("server", "94.140.14.14")
                        .put("path", "/dns-query"))
                .put(dnsAdguard)
                .put(dnsGoogleIp)
                .put(dnsGoogle)
                .put(new JSONObject()
                        .put("type", "udp")
                        .put("tag", "dns-yandex-udp")
                        .put("server", "77.88.8.8"))
                .put(new JSONObject()
                        .put("type", "https")
                        .put("tag", "dns-yandex")
                        .put("server", "common.dot.dns.yandex.net")
                        .put("path", "/dns-query")
                        .put("domain_resolver", "dns-yandex-udp"))
                .put(dnsSb)
                .put(dnsOut);
        JSONArray dnsRules = new JSONArray()
                .put(new JSONObject()
                        .put("domain_suffix", new JSONArray()
                                .put(".ru").put(".xn--p1ai").put(".su").put(".by").put(".kz"))
                        .put("action", "route")
                        .put("server", "dns-yandex"));
        return new JSONObject()
                .put("servers", servers)
                .put("rules", dnsRules)
                .put("final", "dns-adguard")
                .put("strategy", enableIpv6 ? "prefer_ipv4" : "ipv4_only");
    }

    private static JSONObject directOutbound() throws org.json.JSONException {
        return new JSONObject().put("type", "direct").put("tag", "direct");
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }
}
