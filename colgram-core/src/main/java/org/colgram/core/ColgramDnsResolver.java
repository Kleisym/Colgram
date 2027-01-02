package org.colgram.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;

/**
 * ColgramDnsResolver — DNS-over-HTTPS (DoH) resolver.
 * Circumvents ISP-level DNS poisoning and censorship by querying
 * encrypted DoH endpoints (Cloudflare 1.1.1.1 / IP-pinned Google DNS).
 */
public class ColgramDnsResolver {

    private static final String CLOUDFLARE_DOH = "https://1.1.1.1/dns-query?name=";
    private static final String GOOGLE_DOH = "https://dns.google/resolve?name=";
    private static final String GOOGLE_DOH_HOST = "dns.google";
    private static final String[] GOOGLE_DOH_IPS = { "8.8.8.8", "8.8.4.4" };

    /**
     * Resolves a hostname to a list of IP addresses via SNI-pinned DoH ({@link ColgramDohResolver}),
     * preventing plaintext DNS or unpinned system fallback leaks.
     */
    public static List<InetAddress> resolve(String hostname) {
        List<InetAddress> addresses = new ArrayList<>();
        if ((!ColgramConfig.isDohEnabled() && !ColgramNetworkPolicy.mustForbidSystemDns())
                || hostname == null) {
            return addresses;
        }
        String trimmed = hostname.trim();
        if (trimmed.isEmpty()) {
            return addresses;
        }
        if (ColgramDohResolver.isIpLiteral(trimmed)) {
            try {
                addresses.add(InetAddress.getByName(trimmed));
            } catch (Exception ignored) {}
            return addresses;
        }
        InetAddress[] resolved = ColgramDohResolver.resolve(trimmed);
        if (resolved != null) {
            for (InetAddress addr : resolved) {
                if (addr != null && addr.getAddress() != null && addr.getAddress().length == 4) {
                    addresses.add(addr);
                }
            }
            if (addresses.isEmpty()) {
                for (InetAddress addr : resolved) {
                    if (addr != null) addresses.add(addr);
                }
            }
        }
        // Secondary IP-pinned JSON DoH fallback (never touches OS plaintext UDP/53 DNS);
        // queryDoh() enforces proxy/tunnel routing and refuses direct sockets under Max Anonymity.
        if (addresses.isEmpty()
                && (!ColgramNetworkPolicy.isFailClosedPrivacyActive()
                        || ColgramNetworkPolicy.isSystemTunnelActive()
                        || ColgramHttp.pickRelayProxy() != null
                        || ColgramDpiBypass.isBound())) {
            final String encodedHost;
            try {
                encodedHost = URLEncoder.encode(trimmed, StandardCharsets.UTF_8.name());
            } catch (Exception ignored) {
                return addresses;
            }
            addresses = queryDoh(CLOUDFLARE_DOH + encodedHost + "&type=A", null, "1.1.1.1");
            if (addresses.isEmpty()) {
                for (String googleIp : GOOGLE_DOH_IPS) {
                    try {
                        InetAddress pinnedGoogle = InetAddress.getByName(googleIp);
                        addresses = queryDoh(
                                GOOGLE_DOH + encodedHost + "&type=A",
                                pinnedGoogle,
                                GOOGLE_DOH_HOST);
                    } catch (Exception ignored) {}
                    if (!addresses.isEmpty()) {
                        break;
                    }
                }
            }
        }
        return addresses;
    }

    private static List<InetAddress> queryDoh(String requestUrl, InetAddress pinnedAddr, String expectedHost) {
        List<InetAddress> list = new ArrayList<>();
        HttpURLConnection conn = null;
        try {
            URL url = new URL(requestUrl);
            Proxy proxy = ColgramHttp.pickRelayProxy();
            if (proxy == null && ColgramDpiBypass.isBound()) {
                proxy = new Proxy(Proxy.Type.SOCKS,
                        new InetSocketAddress("127.0.0.1", ColgramDpiBypass.activePort()));
            }
            Proxy effectiveProxy;
            if (proxy != null) {
                effectiveProxy = proxy;
            } else {
                if (!ColgramNetworkPolicy.isDirectFallbackAllowed()) {
                    return list;
                }
                effectiveProxy = Proxy.NO_PROXY;
            }
            conn = (HttpURLConnection) url.openConnection(effectiveProxy);
            if (conn instanceof HttpsURLConnection) {
                HttpsURLConnection https = (HttpsURLConnection) conn;
                if (pinnedAddr != null) {
                    HttpsURLConnection pinned = ColgramPinnedConnection.create(https, url, pinnedAddr, effectiveProxy);
                    if (pinned == https && (effectiveProxy == Proxy.NO_PROXY
                            || effectiveProxy.type() == Proxy.Type.DIRECT)) {
                        // Refuse unpinned direct connection to dns.google so OS DNS is never queried.
                        https.disconnect();
                        conn = null;
                        return list;
                    }
                    final String verifyHost = (expectedHost != null && !expectedHost.isEmpty())
                            ? expectedHost : url.getHost();
                    final HostnameVerifier defaultVerifier = HttpsURLConnection.getDefaultHostnameVerifier();
                    pinned.setHostnameVerifier((h, session) ->
                            defaultVerifier != null && verifyHost != null && defaultVerifier.verify(verifyHost, session));
                    conn = pinned;
                }
            }
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", ColgramPolymorphicStealth.pickBrowserUserAgent());
            conn.setRequestProperty("Accept", "application/dns-json");
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);

            if (conn.getResponseCode() == 200) {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    StringBuilder response = new StringBuilder();
                    String line;
                    while ((line = reader.readLine()) != null) {
                        response.append(line);
                    }

                    JSONObject json = new JSONObject(response.toString());
                    if (json.has("Answer")) {
                        JSONArray answers = json.getJSONArray("Answer");
                        for (int i = 0; i < answers.length(); i++) {
                            JSONObject ans = answers.getJSONObject(i);
                            // Type 1 = A (IPv4)
                            if (ans.optInt("type") == 1 && ans.has("data")) {
                                String ip = ans.getString("data");
                                if (ColgramDohResolver.isIpLiteral(ip)) {
                                    list.add(InetAddress.getByName(ip));
                                }
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            // Fail closed: callers must never fall back to OS plaintext DNS when forbidden by policy.
            if (ColgramNetworkPolicy.mustForbidSystemDns()) {
                return list;
            }
        } finally {
            if (conn != null) {
                // Always disconnect, even for non-200 responses: returning the socket to
                // the keep-alive pool is the only way the next DoH query reuses it. This
                // runs on the name-resolution path, so leaked connections surface as slow
                // connects rather than as an obvious error.
                conn.disconnect();
            }
        }
        return list;
    }
}
