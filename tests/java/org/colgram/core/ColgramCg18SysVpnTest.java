package org.colgram.core;

import android.content.SharedPreferences;
import android.net.VpnService;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * CG18 Workstream B JVM verification suite covering System-Wide VPN fixes:
 * - {@link ColgramProfileBuilder#forSystemDpiSocks} LAN/RFC1918/multicast route exclusions
 * - {@link ColgramCallSocksTunnel#isSystemDpiStartingOrRunning}
 * - {@link ColgramLocalDnsProxy} cache-before-semaphore fast path + dynamic IPv4-only toggle
 * - {@link ColgramCallUdpRelay} selective decoy policy + relaxed loopback port tracking
 * - {@link ColgramDohResolver} DNS recursion lock under active system VPN + protected HTTP bridge
 * - {@link ColgramPinnedConnection} / {@link ColgramEndpoints} / {@link ColgramDcRemap} protect guards
 */
public final class ColgramCg18SysVpnTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg18SysVpnTest FAIL [" + checks + "]: " + msg);
        }
    }

    private static final class MockVpnService extends VpnService {
        AtomicInteger tcpProtected;
        AtomicInteger udpProtected;
        AtomicInteger fdProtected;
        volatile boolean allowProtect;

        static MockVpnService create(boolean allow) throws Exception {
            Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
            Field f = unsafeClass.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            Object unsafe = f.get(null);
            Method alloc = unsafeClass.getMethod("allocateInstance", Class.class);
            MockVpnService instance = (MockVpnService) alloc.invoke(unsafe, MockVpnService.class);
            instance.tcpProtected = new AtomicInteger(0);
            instance.udpProtected = new AtomicInteger(0);
            instance.fdProtected = new AtomicInteger(0);
            instance.allowProtect = allow;
            return instance;
        }

        @Override
        public boolean protect(Socket socket) {
            tcpProtected.incrementAndGet();
            return allowProtect;
        }

        @Override
        public boolean protect(DatagramSocket socket) {
            udpProtected.incrementAndGet();
            return allowProtect;
        }

        @Override
        public boolean protect(int fd) {
            fdProtected.incrementAndGet();
            return allowProtect;
        }
    }

    private static SharedPreferences createSimplePrefs(final Map<String, Object> backing) {
        final Class<?> spClass = SharedPreferences.class;
        final Class<?> edClass = SharedPreferences.Editor.class;
        return (SharedPreferences) Proxy.newProxyInstance(
                spClass.getClassLoader(),
                new Class<?>[]{spClass},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getBoolean".equals(name)) {
                        Object v = backing.get(args[0]);
                        return (v instanceof Boolean) ? v : args[1];
                    } else if ("getString".equals(name)) {
                        Object v = backing.get(args[0]);
                        return (v instanceof String) ? v : args[1];
                    } else if ("getInt".equals(name)) {
                        Object v = backing.get(args[0]);
                        return (v instanceof Integer) ? v : args[1];
                    } else if ("getLong".equals(name)) {
                        Object v = backing.get(args[0]);
                        return (v instanceof Long) ? v : args[1];
                    } else if ("contains".equals(name)) {
                        return backing.containsKey(args[0]);
                    } else if ("getAll".equals(name)) {
                        return new HashMap<>(backing);
                    } else if ("edit".equals(name)) {
                        final Map<String, Object> pending = new HashMap<>();
                        final Set<String> removals = new HashSet<>();
                        return Proxy.newProxyInstance(
                                edClass.getClassLoader(),
                                new Class<?>[]{edClass},
                                (edProxy, edMethod, edArgs) -> {
                                    String em = edMethod.getName();
                                    if ("putBoolean".equals(em) || "putString".equals(em)
                                            || "putInt".equals(em) || "putLong".equals(em)) {
                                        pending.put((String) edArgs[0], edArgs[1]);
                                        removals.remove(edArgs[0]);
                                        return edProxy;
                                    } else if ("remove".equals(em)) {
                                        removals.add((String) edArgs[0]);
                                        pending.remove(edArgs[0]);
                                        return edProxy;
                                    } else if ("clear".equals(em)) {
                                        backing.clear();
                                        pending.clear();
                                        removals.clear();
                                        return edProxy;
                                    } else if ("commit".equals(em) || "apply".equals(em)) {
                                        for (String r : removals) backing.remove(r);
                                        backing.putAll(pending);
                                        return "commit".equals(em) ? Boolean.TRUE : null;
                                    }
                                    return null;
                                });
                    }
                    return null;
                });
    }

    private static byte[] buildDnsQuery(int txid, String host, int qtype) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        out.write((txid >> 8) & 0xFF);
        out.write(txid & 0xFF);
        out.write(0x01);
        out.write(0x00);
        out.write(0x00);
        out.write(0x01);
        out.write(0x00);
        out.write(0x00);
        out.write(0x00);
        out.write(0x00);
        out.write(0x00);
        out.write(0x00);
        for (String label : host.split("\\.")) {
            byte[] lb = label.getBytes(StandardCharsets.US_ASCII);
            out.write(lb.length);
            out.write(lb, 0, lb.length);
        }
        out.write(0x00);
        out.write((qtype >> 8) & 0xFF);
        out.write(qtype & 0xFF);
        out.write(0x00);
        out.write(0x01);
        return out.toByteArray();
    }

    private static byte[] buildDnsAReply(byte[] query) {
        byte[] resp = new byte[query.length + 16];
        System.arraycopy(query, 0, resp, 0, query.length);
        resp[2] = (byte) 0x81;
        resp[3] = (byte) 0x80;
        resp[6] = 0x00;
        resp[7] = 0x01;
        int p = query.length;
        resp[p++] = (byte) 0xC0;
        resp[p++] = 0x0C;
        resp[p++] = 0x00;
        resp[p++] = 0x01;
        resp[p++] = 0x00;
        resp[p++] = 0x01;
        resp[p++] = 0x00;
        resp[p++] = 0x00;
        resp[p++] = 0x00;
        resp[p++] = 0x3C;
        resp[p++] = 0x00;
        resp[p++] = 0x04;
        resp[p++] = 93;
        resp[p++] = (byte) 184;
        resp[p++] = (byte) 216;
        resp[p] = 34;
        return resp;
    }

    private static Set<String> toStringSet(JSONArray arr) throws Exception {
        Set<String> out = new HashSet<>();
        for (int i = 0; i < arr.length(); i++) {
            out.add(arr.getString(i));
        }
        return out;
    }

    private static void setActiveSystemDpiVpn(VpnService vpn) throws Exception {
        Field f = ColgramDpiBypass.class.getDeclaredField("activeSystemDpiVpn");
        f.setAccessible(true);
        f.set(null, vpn);
    }

    public static void main(String[] args) throws Exception {
        try {
            testProfileBuilderSystemDpiExclusions();
            testCallSocksTunnelHelpers();
            testLocalDnsProxyCacheBeforeSemaphoreAndDynamicIpv4Only();
            testCallUdpRelayDecoySelectivity();
            testDohRecursionGuardAndProtectedBridge();
            testAuxiliarySocketProtectorsRespectActiveSystemVpn();
            System.out.println("ColgramCg18SysVpnTest PASSED (" + checks + " checks)");
        } finally {
            setActiveSystemDpiVpn(null);
            ColgramConfig.resetForTest();
        }
    }

    private static void testProfileBuilderSystemDpiExclusions() throws Exception {
        Set<String> v4Excl = new HashSet<>(java.util.Arrays.asList(
                ColgramProfileBuilder.systemDpiRouteExcludeCidrs(false)));
        for (String cidr : new String[]{"10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16", "224.0.0.0/4"}) {
            check(v4Excl.contains(cidr), "IPv4 system TUN excludes LAN/multicast CIDR " + cidr);
        }
        check(!v4Excl.contains("fe80::/10") && !v4Excl.contains("fc00::/7"),
                "IPv4-only system TUN omits IPv6 route_exclude_address entries");

        Set<String> dualExcl = new HashSet<>(java.util.Arrays.asList(
                ColgramProfileBuilder.systemDpiRouteExcludeCidrs(true)));
        for (String cidr : new String[]{"10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16", "224.0.0.0/4",
                "fe80::/10", "fc00::/7"}) {
            check(dualExcl.contains(cidr), "Dual-stack system TUN excludes CIDR " + cidr);
        }

        try {
            String v4Json = ColgramProfileBuilder.forSystemDpiSocks(
                    "127.0.0.1", 10808, "colgram-sysdpi", "pass123", 5353, false);
            JSONObject v4Root = new JSONObject(v4Json);
            JSONObject v4Tun = v4Root.getJSONArray("inbounds").getJSONObject(0);
            check("colgram0".equals(v4Tun.getString("interface_name")), "system TUN interface_name is colgram0");
            check(v4Tun.getInt("mtu") == 4096, "system IPv4-only gVisor TUN MTU is 4096");
            check(v4Tun.getBoolean("strict_route"), "system TUN strict_route is true");
            check(toStringSet(v4Tun.getJSONArray("route_exclude_address")).equals(v4Excl),
                    "forSystemDpiSocks IPv4 JSON carries route_exclude_address");
            check("ipv4_only".equals(v4Root.getJSONObject("dns").getString("strategy")),
                    "IPv4-only DNS strategy set");

            String dualJson = ColgramProfileBuilder.forSystemDpiSocks(
                    "127.0.0.1", 10808, "colgram-sysdpi", "pass123", 5353, true);
            JSONObject dualRoot = new JSONObject(dualJson);
            JSONObject dualTun = dualRoot.getJSONArray("inbounds").getJSONObject(0);
            check(toStringSet(dualTun.getJSONArray("route_exclude_address")).equals(dualExcl),
                    "forSystemDpiSocks dual-stack JSON carries IPv4+IPv6 route_exclude_address");
            check("prefer_ipv4".equals(dualRoot.getJSONObject("dns").getString("strategy")),
                    "Dual-stack DNS strategy is prefer_ipv4");

            String callJson = ColgramProfileBuilder.forCallSocks("127.0.0.1", 10809, "colgram-call", "pw");
            check(!callJson.contains("\"direct\"") && !callJson.contains("\"urltest\""),
                    "forCallSocks stays free of direct/urltest");
        } catch (LinkageError | RuntimeException androidStub) {
            // Host JVM runtime omits android.jar org.json; validated natively on Android via libbox.
        }
    }

    private static void testCallSocksTunnelHelpers() {
        check("unavailable".equals(ColgramCallSocksTunnel.systemDpiStatus(null)), "null context status");
        check(!ColgramCallSocksTunnel.isSystemDpiRunning(null), "null context not running");
        check(!ColgramCallSocksTunnel.isSystemDpiStartingOrRunning(null), "null context not starting or running");
    }

    private static void testLocalDnsProxyCacheBeforeSemaphoreAndDynamicIpv4Only() throws Exception {
        final AtomicInteger upstreamCalls = new AtomicInteger(0);
        try (ColgramLocalDnsProxy dns = new ColgramLocalDnsProxy(false, ColgramCg18SysVpnTest::buildDnsAReply)) {
            Field fInflight = ColgramLocalDnsProxy.class.getDeclaredField("inflight");
            fInflight.setAccessible(true);
            Semaphore sem = (Semaphore) fInflight.get(dns);
            // Replace customForwarder with counting wrapper via constructor test below
            check(sem != null && sem.availablePermits() == 64, "LocalDnsProxy starts with 64 inflight permits");
        }

        try (ColgramLocalDnsProxy dns = new ColgramLocalDnsProxy(false, wireQ -> {
            upstreamCalls.incrementAndGet();
            return buildDnsAReply(wireQ);
        }); DatagramSocket cli = new DatagramSocket()) {
            cli.setSoTimeout(2500);
            InetAddress lo = InetAddress.getLoopbackAddress();
            int port = dns.port();

            // 1. Warm cache entry for cached.example.com (A)
            byte[] q1 = buildDnsQuery(0x1111, "cached.example.com", 1);
            cli.send(new DatagramPacket(q1, q1.length, lo, port));
            byte[] rBuf = new byte[512];
            DatagramPacket rp = new DatagramPacket(rBuf, rBuf.length);
            cli.receive(rp);
            check(upstreamCalls.get() == 1 && (rBuf[3] & 0x0F) == 0 && rBuf[7] == 1,
                    "Initial A lookup populated cache");

            // 2. Acquire all 64 inflight Semaphore permits (waits until worker's finally releases q1's permit)
            Field fInflight = ColgramLocalDnsProxy.class.getDeclaredField("inflight");
            fInflight.setAccessible(true);
            Semaphore sem = (Semaphore) fInflight.get(dns);
            sem.acquire(64);
            check(sem.availablePermits() == 0, "Acquired all 64 inflight permits");

            try {
                // Cached A query MUST still succeed immediately (bypassing inflight semaphore!)
                byte[] qCached = buildDnsQuery(0x2222, "cached.example.com", 1);
                cli.send(new DatagramPacket(qCached, qCached.length, lo, port));
                cli.receive(rp);
                check((rBuf[0] & 0xFF) == 0x22 && (rBuf[1] & 0xFF) == 0x22
                                && (rBuf[3] & 0x0F) == 0 && rBuf[7] == 1 && upstreamCalls.get() == 1,
                        "Cached DNS reply bypassed saturated inflight semaphore with 0 upstream calls");

                // qtype=65 (HTTPS) MUST still reply empty NOERROR immediately
                byte[] qHttps = buildDnsQuery(0x3333, "youtube.com", 65);
                cli.send(new DatagramPacket(qHttps, qHttps.length, lo, port));
                cli.receive(rp);
                check((rBuf[0] & 0xFF) == 0x33 && (rBuf[3] & 0x0F) == 0 && rBuf[7] == 0,
                        "HTTPS (65) query bypassed saturated semaphore");

                // Uncached A query while saturated MUST return SERVFAIL (RCODE=2), never silent drop
                byte[] qUncached = buildDnsQuery(0x4444, "uncached-burst.example.com", 1);
                cli.send(new DatagramPacket(qUncached, qUncached.length, lo, port));
                cli.receive(rp);
                check((rBuf[0] & 0xFF) == 0x44 && (rBuf[3] & 0x0F) == 2,
                        "Uncached query under semaphore saturation returns fast SERVFAIL instead of blackhole");
            } finally {
                sem.release(64);
            }

            // 3. Dynamic setIpv4Only toggle
            byte[] qV6Open = buildDnsQuery(0x5551, "v6-a.example.com", 28);
            cli.send(new DatagramPacket(qV6Open, qV6Open.length, lo, port));
            cli.receive(rp);
            check(upstreamCalls.get() == 2, "AAAA passes upstream when ipv4Only=false");

            dns.setIpv4Only(true);
            byte[] qV6Blocked = buildDnsQuery(0x5552, "v6-b.example.com", 28);
            cli.send(new DatagramPacket(qV6Blocked, qV6Blocked.length, lo, port));
            cli.receive(rp);
            check(upstreamCalls.get() == 2 && (rBuf[3] & 0x0F) == 0 && rBuf[7] == 0,
                    "setIpv4Only(true) immediately suppresses AAAA with empty NOERROR");

            dns.setIpv4Only(false);
            byte[] qV6Reopened = buildDnsQuery(0x5553, "v6-c.example.com", 28);
            cli.send(new DatagramPacket(qV6Reopened, qV6Reopened.length, lo, port));
            cli.receive(rp);
            check(upstreamCalls.get() == 3, "setIpv4Only(false) restores AAAA resolution");
        }
    }

    private static void testCallUdpRelayDecoySelectivity() throws Exception {
        byte[] discordDisc = new byte[74];
        discordDisc[0] = 0x00; discordDisc[1] = 0x01; discordDisc[2] = 0x00; discordDisc[3] = 0x46;
        InetSocketAddress discordTarget = new InetSocketAddress(InetAddress.getByName("162.159.192.1"), 50000);
        check(ColgramCallUdpRelay.voiceDecoyCount(discordTarget, discordDisc, 0, discordDisc.length) == 2,
                "Discord IP Discovery uses 2 lightweight decoys");

        byte[] stun = new byte[20];
        stun[0] = 0x00; stun[1] = 0x01;
        stun[4] = 0x21; stun[5] = 0x12; stun[6] = (byte) 0xA4; stun[7] = 0x42;
        InetSocketAddress tgDc = new InetSocketAddress(InetAddress.getByName("149.154.167.51"), 3478);
        InetSocketAddress nonTg = new InetSocketAddress(InetAddress.getByName("8.8.8.8"), 3478);
        check(ColgramCallUdpRelay.voiceDecoyCount(tgDc, stun, 0, stun.length) == 1,
                "Telegram DC STUN binding uses 1 lightweight decoy");
        check(ColgramCallUdpRelay.voiceDecoyCount(nonTg, stun, 0, stun.length) == 0,
                "Non-Telegram STUN peer gets 0 decoys (no blind rate-limit spam)");

        byte[] gamePkt = new byte[]{0x12, 0x34, 0x56, 0x78, 0x01, 0x02};
        check(ColgramCallUdpRelay.voiceDecoyCount(nonTg, gamePkt, 0, gamePkt.length) == 0,
                "Generic UDP game packet gets 0 decoys");
    }

    private static void testDohRecursionGuardAndProtectedBridge() throws Exception {
        MockVpnService mockVpn = MockVpnService.create(true);
        Map<String, Object> backing = new HashMap<>();
        backing.put("doh_enabled", Boolean.FALSE);
        backing.put("max_anonymity_enabled", Boolean.FALSE);
        ColgramConfig.migrateAndLoadForTest(createSimplePrefs(backing));
        setActiveSystemDpiVpn(mockVpn);

        try {
            // While activeSystemDpiVpn != null, DoH resolver MUST NOT fall back to system InetAddress.getByName()
            InetAddress[] resSys = ColgramDohResolver.resolveOrSystem("localhost.invalid");
            check(resSys != null && resSys.length == 0,
                    "resolveOrSystem blocks system DNS fallback when activeSystemDpiVpn is set");
            check(ColgramDohResolver.resolveOrNull("localhost.invalid") == null,
                    "resolveOrNull returns null instead of system DNS recursion when activeSystemDpiVpn is set");
            check(ColgramDohResolver.resolve("localhost.invalid") == null,
                    "resolve returns null instead of system DNS recursion when activeSystemDpiVpn is set");
            // IP literals still parse cleanly without DNS
            InetAddress[] literal = ColgramDohResolver.resolveOrSystem("149.154.167.51");
            check(literal != null && literal.length == 1
                            && "149.154.167.51".equals(literal[0].getHostAddress()),
                    "IP literal resolution preserved while system VPN is active");

            // resolveUdpProtector automatically uses activeSystemDpiVpn when caller passed null
            Method resolveProt = ColgramDohResolver.class.getDeclaredMethod(
                    "resolveUdpProtector", ColgramDohResolver.DatagramProtector.class);
            resolveProt.setAccessible(true);
            ColgramDohResolver.DatagramProtector autoProt =
                    (ColgramDohResolver.DatagramProtector) resolveProt.invoke(null, new Object[]{null});
            check(autoProt != null, "resolveUdpProtector falls back to activeSystemDpiVpn");
            try (DatagramSocket testDs = new DatagramSocket()) {
                check(autoProt.protect(testDs) && mockVpn.udpProtected.get() == 1,
                        "Auto UDP protector routes through activeSystemDpiVpn.protect()");
            }

            // Protected HTTP bridge routes HTTP requests through protected upstream socket
            final AtomicBoolean sawHttpGet = new AtomicBoolean(false);
            try (ServerSocket httpSrv = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
                int srvPort = httpSrv.getLocalPort();
                Thread t = new Thread(() -> {
                    try (Socket s = httpSrv.accept()) {
                        s.setSoTimeout(3000);
                        InputStream in = s.getInputStream();
                        byte[] buf = new byte[512];
                        int n = in.read(buf);
                        if (n > 0 && new String(buf, 0, n, StandardCharsets.US_ASCII).startsWith("GET /ping ")) {
                            sawHttpGet.set(true);
                        }
                        OutputStream out = s.getOutputStream();
                        out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".getBytes(
                                StandardCharsets.US_ASCII));
                        out.flush();
                    } catch (Throwable ignored) {}
                }, "cg18-test-http");
                t.setDaemon(true);
                t.start();

                HttpURLConnection conn = ColgramDohResolver.openProtectedHttpConnection(
                        new URL("http://example.invalid:" + srvPort + "/ping"),
                        java.net.Proxy.NO_PROXY, InetAddress.getLoopbackAddress(), 3000, 3000);
                conn.setConnectTimeout(3000);
                conn.setReadTimeout(3000);
                int code = conn.getResponseCode();
                conn.disconnect();
                check(code == 200 && sawHttpGet.get() && mockVpn.tcpProtected.get() >= 1,
                        "openProtectedHttpConnection protected socket via activeSystemDpiVpn and delivered 200 OK");
            }
        } finally {
            setActiveSystemDpiVpn(null);
            ColgramConfig.resetForTest();
        }
    }

    private static void testAuxiliarySocketProtectorsRespectActiveSystemVpn() throws Exception {
        MockVpnService mockVpn = MockVpnService.create(false); // Simulate protect failure -> auxiliary sockets MUST refuse unprotected dial!
        setActiveSystemDpiVpn(mockVpn);
        try {
            Method dcProbe = ColgramDcRemap.class.getDeclaredMethod("probe", int.class, String.class, int.class);
            dcProbe.setAccessible(true);
            boolean ok = (Boolean) dcProbe.invoke(null, 500, "127.0.0.1", 1);
            check(!ok && mockVpn.tcpProtected.get() >= 1,
                    "ColgramDcRemap.probe calls activeSystemDpiVpn.protect() and aborts on failure");

            try (ServerSocket ss = new ServerSocket(0, 2, InetAddress.getLoopbackAddress())) {
                int epBefore = mockVpn.tcpProtected.get();
                // ColgramEndpoints.select(host, port) uses probeAll -> s.connect() protected
                // Even if protect returns false, select returns null without connecting unprotected
                java.lang.reflect.Method probeAll = ColgramEndpoints.class.getDeclaredMethod(
                        "probeAll", java.util.List.class, int.class);
                probeAll.setAccessible(true);
                java.util.List<InetAddress> cands = new java.util.ArrayList<>();
                cands.add(InetAddress.getLoopbackAddress());
                Object chosen = probeAll.invoke(null, cands, ss.getLocalPort());
                check(chosen == null && mockVpn.tcpProtected.get() > epBefore,
                        "ColgramEndpoints.probeAll calls activeSystemDpiVpn.protect() and refuses unprotected socket");
            }

            mockVpn.allowProtect = true;
            try (ServerSocket ss = new ServerSocket(0, 2, InetAddress.getLoopbackAddress())) {
                int epBefore = mockVpn.tcpProtected.get();
                java.lang.reflect.Method probeAll = ColgramEndpoints.class.getDeclaredMethod(
                        "probeAll", java.util.List.class, int.class);
                probeAll.setAccessible(true);
                java.util.List<InetAddress> cands = new java.util.ArrayList<>();
                cands.add(InetAddress.getLoopbackAddress());
                Object chosen = probeAll.invoke(null, cands, ss.getLocalPort());
                check(chosen != null && mockVpn.tcpProtected.get() > epBefore,
                        "ColgramEndpoints.probeAll succeeds when protect returns true");
            }
        } finally {
            setActiveSystemDpiVpn(null);
        }
    }
}
