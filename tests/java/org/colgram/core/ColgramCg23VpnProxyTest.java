package org.colgram.core;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-JVM verification suite for CG23 VPN & Proxy Discovery fixes:
 * - API 33+ complementary IPv4 + IPv6 TUN DNS route preservation (172.19.0.2/32, fdfe:dcba:9876::2/128)
 * - org.colgram.messenger exclusion & VoIP call-lock separation (ColgramCallSocksTunnel + ColgramCallRoutePolicy)
 * - 1500ms client-speaks-first initial-packet timeout (443/80/8443/8080) vs 80ms server-speaks-first
 * - Independent bypass TCP screening budget (2800ms Wi-Fi / 3500ms 4G), 5000ms fast MTProto retry,
 *   18000ms batch timeout & true SOCKS5 ATYP=3 bridge fetch
 * - Byte-preserving proxy-hop native kernel mode selection & TCP segmentation
 */
public final class ColgramCg23VpnProxyTest {

    private static int checks;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg23VpnProxyTest failed [" + checks + "]: " + msg);
        }
    }

    public static void main(String[] args) throws Exception {
        try {
            testComplementaryIpv4AndIpv6TunDnsPreservation();
            testLocalDnsProxyEdns0QuestionTruncation();
            testVoipCallStatusSeparationFromSystemDpi();
            testInitialPacketWaitTimeoutAndDelayedClientHello();
            testIndependentBypassBudgetAndSocks5Atyp3Bridge();
            testAlwaysOnCatalogDiscoveryWithoutAutoSwitch();
            testBytePreservingProxyHopDesyncModesAndWireBytes();
            System.out.println("ColgramCg23VpnProxyTest PASSED (" + checks + " checks)");
        } finally {
            ColgramDpiBypass.setCellularNetwork(false);
            ColgramConfig.resetForTest();
        }
    }

    private static long ipv4ToLong(String ip) {
        String[] parts = ip.split("\\.", -1);
        long v = 0L;
        for (String p : parts) v = (v << 8) | Integer.parseInt(p);
        return v;
    }

    private static boolean cidrsContainIp(List<String> cidrs, String ip) {
        long target = ipv4ToLong(ip);
        for (String cidr : cidrs) {
            String[] sp = cidr.split("/");
            long base = ipv4ToLong(sp[0]);
            int prefix = Integer.parseInt(sp[1]);
            long mask = prefix == 0 ? 0L : (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
            if ((target & mask) == (base & mask)) return true;
        }
        return false;
    }

    private static boolean ipv6PrefixContains(String netIp, int prefixLen, String targetIp) throws Exception {
        byte[] net = InetAddress.getByName(netIp).getAddress();
        byte[] tgt = InetAddress.getByName(targetIp).getAddress();
        int fullBytes = prefixLen / 8;
        int remBits = prefixLen % 8;
        for (int i = 0; i < fullBytes; i++) {
            if (net[i] != tgt[i]) return false;
        }
        if (remBits > 0) {
            int mask = (0xFF << (8 - remBits)) & 0xFF;
            if ((net[fullBytes] & mask) != (tgt[fullBytes] & mask)) return false;
        }
        return true;
    }

    private static boolean cidrsContainIpv6(List<String> cidrs, String targetIp) throws Exception {
        for (String cidr : cidrs) {
            int slash = cidr.indexOf('/');
            String netIp = cidr.substring(0, slash);
            int prefixLen = Integer.parseInt(cidr.substring(slash + 1));
            if (ipv6PrefixContains(netIp, prefixLen, targetIp)) return true;
        }
        return false;
    }

    private static void testComplementaryIpv4AndIpv6TunDnsPreservation() throws Exception {
        String[] baseExcl = ColgramProfileBuilder.systemDpiRouteExcludeCidrs(true);
        List<String> exclList = Arrays.asList(baseExcl);
        for (String required : new String[]{
                "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "169.254.0.0/16",
                "172.16.0.0/12", "192.168.0.0/16", "224.0.0.0/4", "240.0.0.0/4",
                "255.255.255.255/32", "fe80::/10", "fc00::/7", "ff00::/8"}) {
            check(exclList.contains(required), "systemDpiRouteExcludeCidrs(true) missing " + required);
        }

        // Disjoint IPv4 exclude subtraction: subtracting TUN subnet 172.19.0.0/30 + TUN DNS 172.19.0.2/32
        // from excludes allows ALWAYS installing 0.0.0.0/0 (preserving NET_CAPABILITY_INTERNET) while
        // excluding LAN/CGNAT/reserved CIDRs with zero overlap on TUN/DNS.
        List<String> v4Disjoint = ColgramProfileBuilder.subtractIpv4Cidrs(
                exclList, Arrays.asList("172.19.0.0/30", "172.19.0.2/32"));
        check(!v4Disjoint.isEmpty(), "subtractIpv4Cidrs must return non-empty disjoint exclude list");
        check(!cidrsContainIp(v4Disjoint, "172.19.0.0"), "TUN network 172.19.0.0 must NOT be excluded");
        check(!cidrsContainIp(v4Disjoint, "172.19.0.1"), "TUN addr 172.19.0.1 must NOT be excluded");
        check(!cidrsContainIp(v4Disjoint, "172.19.0.2"), "TUN DNS 172.19.0.2 must NOT be excluded");
        check(!cidrsContainIp(v4Disjoint, "172.19.0.3"), "TUN broadcast 172.19.0.3 must NOT be excluded");
        check(cidrsContainIp(v4Disjoint, "172.16.0.1"), "Rest of 172.16.0.0/12 must stay excluded");
        check(cidrsContainIp(v4Disjoint, "172.19.0.4"), "172.19.0.4 outside /30 must stay excluded");
        check(cidrsContainIp(v4Disjoint, "10.0.0.1"), "10.0.0.0/8 must stay excluded");
        check(cidrsContainIp(v4Disjoint, "100.64.0.1"), "100.64.0.0/10 LTE CGNAT/IMS must stay excluded");
        check(cidrsContainIp(v4Disjoint, "192.168.1.1"), "192.168.0.0/16 must stay excluded");
        check(cidrsContainIp(v4Disjoint, "0.0.0.1"), "0.0.0.0/8 must stay excluded");
        check(cidrsContainIp(v4Disjoint, "240.0.0.1"), "240.0.0.0/4 must stay excluded");
        check(cidrsContainIp(v4Disjoint, "255.255.255.255"), "255.255.255.255/32 must stay excluded");
        check(!cidrsContainIp(v4Disjoint, "1.1.1.1"), "Public IPv4 1.1.1.1 must NOT be excluded");
        check(!cidrsContainIp(v4Disjoint, "149.154.167.51"), "Telegram DC IPv4 must NOT be excluded");
        // Verify strict pairwise disjointness of emitted IPv4 CIDRs.
        long prevEnd = -1L;
        for (String cidr : v4Disjoint) {
            String[] sp = cidr.split("/");
            long start = ipv4ToLong(sp[0]);
            int prefix = Integer.parseInt(sp[1]);
            long mask = prefix == 0 ? 0L : (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
            check((start & ~mask & 0xFFFFFFFFL) == 0L, "Unaligned IPv4 CIDR: " + cidr);
            long end = start | (~mask & 0xFFFFFFFFL);
            check(start > prevEnd, "Overlapping or unsorted IPv4 exclude CIDR: " + cidr);
            prevEnd = end;
        }

        // Disjoint IPv6 exclude subtraction: subtracting fdfe:dcba:9876::/126 + fdfe:dcba:9876::2/128
        // from fc00::/7 + fe80::/10 + ff00::/8 leaves zero overlap with TUN/DNS while excluding ULA/link-local/multicast.
        List<String> v6Disjoint = ColgramProfileBuilder.subtractIpv6Cidrs(
                exclList, Arrays.asList("fdfe:dcba:9876::/126", "fdfe:dcba:9876::2/128"));
        check(!v6Disjoint.isEmpty(), "subtractIpv6Cidrs must return non-empty disjoint exclude list");
        check(!cidrsContainIpv6(v6Disjoint, "fdfe:dcba:9876::0"), "TUN IPv6 ::0 must NOT be excluded");
        check(!cidrsContainIpv6(v6Disjoint, "fdfe:dcba:9876::1"), "TUN IPv6 addr ::1 must NOT be excluded");
        check(!cidrsContainIpv6(v6Disjoint, "fdfe:dcba:9876::2"), "TUN IPv6 DNS ::2 must NOT be excluded");
        check(!cidrsContainIpv6(v6Disjoint, "fdfe:dcba:9876::3"), "TUN IPv6 ::3 must NOT be excluded");
        check(cidrsContainIpv6(v6Disjoint, "fc00::1"), "fc00::/7 ULA must stay excluded");
        check(cidrsContainIpv6(v6Disjoint, "fdfe:dcba:9876::4"), "fdfe:dcba:9876::4 outside /126 must stay excluded");
        check(cidrsContainIpv6(v6Disjoint, "fe80::1"), "fe80::/10 link-local must stay excluded");
        check(cidrsContainIpv6(v6Disjoint, "ff02::1"), "ff00::/8 multicast must stay excluded");
        check(!cidrsContainIpv6(v6Disjoint, "2606:4700:4700::1111"), "Public IPv6 must NOT be excluded");
    }

    private static void testLocalDnsProxyEdns0QuestionTruncation() throws Exception {
        // Also verify systemDpiRouteExcludeCidrs(false) omits IPv6 CIDRs while keeping expanded IPv4 excludes.
        List<String> v4OnlyExcl = Arrays.asList(ColgramProfileBuilder.systemDpiRouteExcludeCidrs(false));
        check(v4OnlyExcl.contains("100.64.0.0/10") && v4OnlyExcl.contains("0.0.0.0/8")
                        && v4OnlyExcl.contains("240.0.0.0/4") && v4OnlyExcl.contains("255.255.255.255/32"),
                "IPv4-only systemDpiRouteExcludeCidrs must include RFC6598/reserved ranges");
        check(!v4OnlyExcl.contains("fc00::/7") && !v4OnlyExcl.contains("ff00::/8"),
                "IPv4-only systemDpiRouteExcludeCidrs must not include IPv6 ranges");

        // Build a synthetic DNS query for www.youtube.com (QTYPE=65 HTTPS) WITH an 11-byte EDNS0 OPT RR (ARCOUNT=1).
        ByteArrayOutputStream qOut = new ByteArrayOutputStream();
        qOut.write(new byte[]{0x12, 0x34}); // ID
        qOut.write(new byte[]{0x01, 0x00}); // RD=1
        qOut.write(new byte[]{0x00, 0x01}); // QDCOUNT=1
        qOut.write(new byte[]{0x00, 0x00}); // ANCOUNT=0
        qOut.write(new byte[]{0x00, 0x00}); // NSCOUNT=0
        qOut.write(new byte[]{0x00, 0x01}); // ARCOUNT=1 (EDNS0 OPT)
        qOut.write(new byte[]{3, 'w', 'w', 'w', 7, 'y', 'o', 'u', 't', 'u', 'b', 'e', 3, 'c', 'o', 'm', 0});
        qOut.write(new byte[]{0x00, 65, 0x00, 0x01}); // QTYPE=65 (HTTPS), QCLASS=IN
        int expectedQuestionEnd = qOut.size();
        // Append 11-byte EDNS0 OPT RR (NAME=0, TYPE=41, UDP=4096, RCODE=0, RDLEN=0)
        qOut.write(new byte[]{0x00, 0x00, 0x29, 0x10, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00});
        byte[] queryWithEdns0 = qOut.toByteArray();
        check(queryWithEdns0.length == expectedQuestionEnd + 11, "Sanity check query length with EDNS0");

        byte[] noError = ColgramLocalDnsProxy.buildEmptyNoErrorReply(queryWithEdns0);
        check(noError != null && noError.length == expectedQuestionEnd,
                "buildEmptyNoErrorReply must truncate trailing EDNS0 OPT bytes, got len="
                        + (noError == null ? -1 : noError.length) + " expected=" + expectedQuestionEnd);
        check(noError[0] == 0x12 && noError[1] == 0x34, "NOERROR reply must preserve DNS ID");
        check((noError[2] & 0x80) != 0 && (noError[3] & 0x0F) == 0, "NOERROR reply must have QR=1 and RCODE=0");
        check(noError[10] == 0 && noError[11] == 0, "NOERROR reply must have ARCOUNT=0");

        byte[] servFail = ColgramLocalDnsProxy.buildServFailReply(queryWithEdns0);
        check(servFail != null && servFail.length == expectedQuestionEnd,
                "buildServFailReply must truncate trailing EDNS0 OPT bytes, got len="
                        + (servFail == null ? -1 : servFail.length) + " expected=" + expectedQuestionEnd);
        check(servFail[0] == 0x12 && servFail[1] == 0x34, "SERVFAIL reply must preserve DNS ID");
        check((servFail[2] & 0x80) != 0 && (servFail[3] & 0x0F) == 2, "SERVFAIL reply must have QR=1 and RCODE=2");
        check(servFail[10] == 0 && servFail[11] == 0, "SERVFAIL reply must have ARCOUNT=0");

        // Also test plain query without EDNS0 (length stays unchanged).
        byte[] plainQuery = Arrays.copyOf(queryWithEdns0, expectedQuestionEnd);
        plainQuery[11] = 0; // ARCOUNT=0
        byte[] plainReply = ColgramLocalDnsProxy.buildEmptyNoErrorReply(plainQuery);
        check(plainReply != null && plainReply.length == expectedQuestionEnd,
                "Plain query without EDNS0 must keep exact Question length");
    }

    private static void testAlwaysOnCatalogDiscoveryWithoutAutoSwitch() throws Exception {
        ColgramConfig.resetForTest();
        check(ColgramConfig.isBuiltinProxyEnabled(), "Builtin proxy catalog must default enabled");
        check(!ColgramConfig.isAutoProxyEnabled(), "Auto-switching must remain opt-in (false by default)");
        check(ColgramProxyManager.catalogDiscoveryNeeded(),
                "Passive catalog discovery must be enabled even when autoProxyEnabled=false and system VPN is OFF");
        check(!ColgramConfig.isAutoProxyEnabled(), "catalogDiscoveryNeeded() must NEVER flip autoProxyEnabled");

        Method dpiBudgetMethod = ColgramProxyManager.class.getDeclaredMethod("dpiBypassFeedBudgetMs");
        dpiBudgetMethod.setAccessible(true);
        ColgramDpiBypass.setCellularNetwork(false);
        check(((Integer) dpiBudgetMethod.invoke(null)) == 8_500,
                "Wi-Fi DPI bypass feed budget must be 8500ms so TLS replay ladder finishes cleanly");
        ColgramDpiBypass.setCellularNetwork(true);
        check(((Integer) dpiBudgetMethod.invoke(null)) == 10_000,
                "4G DPI bypass feed budget must be 10000ms so cellular TLS replay ladder finishes cleanly");
        ColgramDpiBypass.setCellularNetwork(false);

        check(ColgramGuestProxyProbe.DIRECT_FIRST_PROBE_TIMEOUT_MS == 3_500L,
                "Guest direct first-probe timeout must be 3500ms for cold TL_help_getConfig + DH");

        ColgramProxyManager.ProxyItem mt = new ColgramProxyManager.ProxyItem("1.2.3.4", 443, "ee00112233", 1);
        mt.reachability = ColgramProxyManager.ProxyItem.Reachability.DIRECT;
        long testEpoch = 999_001L;
        boolean prevV2 = ColgramConfig.isNetPulseMobileV2Enabled();
        try {
            ColgramConfig.setNetPulseMobileV2Enabled(true);
            ColgramProxyManager.recordDirectMtprotoProbeOutcome(testEpoch, true, false, false, false);
            check(!ColgramProxyManager.shouldPreferBypassForBackgroundProbe(mt, testEpoch),
                    "CG78: NetPulse V2 must never prefer local bypass (MASQUE double-tunnel) for background probes");
            ColgramConfig.setNetPulseMobileV2Enabled(false);
            check(ColgramProxyManager.shouldPreferBypassForBackgroundProbe(mt, testEpoch),
                    "CG26: >= 1 direct MTProto DPI reset must switch subsequent V1 probes to bypass-first immediately");
            check(!ColgramProxyManager.shouldPreferBypassForBackgroundProbe(mt, testEpoch + 1L),
                    "Network epoch change must reset bypass-first preference");
            ColgramProxyManager.recordDirectMtprotoProbeOutcome(testEpoch, true, false, true, false);
            check(!ColgramProxyManager.shouldPreferBypassForBackgroundProbe(mt, testEpoch),
                    "Direct MTProto success must clear bypass-first preference");
        } finally {
            ColgramConfig.setNetPulseMobileV2Enabled(prevV2);
        }

        // CG26: both automatic and manual catalog discovery route through dedicated bounded CATALOG_BYPASS_SLOTS lane
        check(ColgramProxyManager.shouldAllowLocalBypassForCatalogProbe(false, false),
                "Auto catalog scan must allow local bypass through dedicated bounded lane");
        check(ColgramProxyManager.shouldAllowLocalBypassForCatalogProbe(true, false),
                "Manual catalog scan must allow local bypass tunneling");
        check(ColgramProxyManager.shouldAllowLocalBypassForCatalogProbe(false, true),
                "Strict-L3 rescue must allow local bypass tunneling");
    }

    private static void testVoipCallStatusSeparationFromSystemDpi() {
        check("unavailable".equals(ColgramCallSocksTunnel.status(null, true)),
                "ColgramCallSocksTunnel.status(null, true) must stay unavailable");
        check(!ColgramCallSocksTunnel.isSystemDpiStartingOrRunning(null),
                "isSystemDpiStartingOrRunning(null) must be false");
        // ColgramCallRoutePolicy lock: LOCAL_DPI only allows when androidVpn=true && dpi=true (bits == 17).
        check(!ColgramCallRoutePolicy.evaluate(ColgramCallRoutePolicy.Mode.LOCAL_DPI,
                        false, false, false, false, true).allowed,
                "LOCAL_DPI must reject call when androidVpn is false (system-dpi excludes Colgram)");
        check(ColgramCallRoutePolicy.evaluate(ColgramCallRoutePolicy.Mode.LOCAL_DPI,
                        true, false, false, false, true).allowed,
                "LOCAL_DPI allows call only when app-scoped colgram-call-dpi VPN is active");
    }

    private static byte[] buildSyntheticTlsClientHello(String sniHost) {
        byte[] host = sniHost.getBytes(StandardCharsets.US_ASCII);
        int serverNameEntryLen = 1 + 2 + host.length;
        int serverNameListLen = serverNameEntryLen;
        int sniExtPayloadLen = 2 + serverNameListLen;
        int extensionsLen = 4 + sniExtPayloadLen;

        ByteArrayOutputStream hsBody = new ByteArrayOutputStream();
        hsBody.write(0x03);
        hsBody.write(0x03);
        for (int i = 0; i < 32; i++) hsBody.write((i * 5 + 1) & 0xFF);
        hsBody.write(0x00);
        hsBody.write(0x00);
        hsBody.write(0x02);
        hsBody.write(0x13);
        hsBody.write(0x01);
        hsBody.write(0x01);
        hsBody.write(0x00);
        hsBody.write((extensionsLen >>> 8) & 0xFF);
        hsBody.write(extensionsLen & 0xFF);
        hsBody.write(0x00);
        hsBody.write(0x00);
        hsBody.write((sniExtPayloadLen >>> 8) & 0xFF);
        hsBody.write(sniExtPayloadLen & 0xFF);
        hsBody.write((serverNameListLen >>> 8) & 0xFF);
        hsBody.write(serverNameListLen & 0xFF);
        hsBody.write(0x00);
        hsBody.write((host.length >>> 8) & 0xFF);
        hsBody.write(host.length & 0xFF);
        hsBody.write(host, 0, host.length);

        byte[] body = hsBody.toByteArray();
        int hsTotal = 4 + body.length;
        ByteArrayOutputStream rec = new ByteArrayOutputStream();
        rec.write(0x16);
        rec.write(0x03);
        rec.write(0x01);
        rec.write((hsTotal >>> 8) & 0xFF);
        rec.write(hsTotal & 0xFF);
        rec.write(0x01);
        rec.write((body.length >>> 16) & 0xFF);
        rec.write((body.length >>> 8) & 0xFF);
        rec.write(body.length & 0xFF);
        rec.write(body, 0, body.length);
        return rec.toByteArray();
    }

    private static void testInitialPacketWaitTimeoutAndDelayedClientHello() throws Exception {
        for (int clientFirstPort : new int[]{443, 80, 8443, 8080}) {
            check(ColgramDpiBypass.initialPacketWaitMs(clientFirstPort) == 1500,
                    "Client-speaks-first port " + clientFirstPort + " must use 1500ms initial-packet timeout");
        }
        for (int serverFirstOrOther : new int[]{22, 25, 143, 993, 5222, 0}) {
            check(ColgramDpiBypass.initialPacketWaitMs(serverFirstOrOther) == 80,
                    "Unknown/server-speaks-first port " + serverFirstOrOther + " must stay 80ms");
        }

        // Verify a ClientHello delayed 180ms after TCP handshake (> old 80ms!) is captured completely on port 443.
        final byte[] hello = buildSyntheticTlsClientHello("www.youtube.com");
        final AtomicReference<byte[]> captured = new AtomicReference<>();
        final CountDownLatch acceptedDone = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Thread srv = new Thread(() -> {
                try (Socket cli = server.accept()) {
                    byte[] pkt = ColgramInitialPacketReader.readInitialPacket(
                            cli, 2048, 8192, ColgramDpiBypass.initialPacketWaitMs(443), 220);
                    captured.set(pkt);
                } catch (Throwable ignored) {
                } finally {
                    acceptedDone.countDown();
                }
            }, "cg23-delayed-hello-srv");
            srv.setDaemon(true);
            srv.start();

            try (Socket client = new Socket("127.0.0.1", server.getLocalPort())) {
                client.setTcpNoDelay(true);
                Thread.sleep(180L);
                client.getOutputStream().write(hello);
                client.getOutputStream().flush();
                check(acceptedDone.await(3, TimeUnit.SECONDS), "Server readInitialPacket did not finish");
            }
        }
        check(Arrays.equals(hello, captured.get()),
                "Delayed ClientHello (180ms post-SYN) must be captured cleanly under 1500ms timeout");

        // Verify port 22 returns empty quickly (~80ms) when client sends nothing.
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            final CountDownLatch idleDone = new CountDownLatch(1);
            final AtomicReference<byte[]> idleResult = new AtomicReference<>();
            final long[] elapsedMs = {0L};
            Thread srv = new Thread(() -> {
                try (Socket cli = server.accept()) {
                    long t0 = System.nanoTime();
                    idleResult.set(ColgramInitialPacketReader.readInitialPacket(
                            cli, 2048, 8192, ColgramDpiBypass.initialPacketWaitMs(22), 220));
                    elapsedMs[0] = (System.nanoTime() - t0) / 1_000_000L;
                } catch (Throwable ignored) {
                } finally {
                    idleDone.countDown();
                }
            }, "cg23-ssh-idle-srv");
            srv.setDaemon(true);
            srv.start();

            try (Socket client = new Socket("127.0.0.1", server.getLocalPort())) {
                check(idleDone.await(2, TimeUnit.SECONDS), "Port 22 idle readInitialPacket did not finish");
                check(idleResult.get() != null && idleResult.get().length == 0,
                        "Idle port 22 must yield empty initial payload");
                check(elapsedMs[0] < 700L, "Idle port 22 must stay bounded near 80ms, took " + elapsedMs[0] + "ms");
            }
        }
    }

    private static void testIndependentBypassBudgetAndSocks5Atyp3Bridge() throws Exception {
        ColgramDpiBypass.setCellularNetwork(false);
        check(ColgramProxyManager.bypassSelectionTcpBudgetMs() == 2_800,
                "Wi-Fi independent bypass TCP screening budget must be 2800ms");
        ColgramDpiBypass.setCellularNetwork(true);
        check(ColgramProxyManager.bypassSelectionTcpBudgetMs() == 3_500,
                "4G cellular independent bypass TCP screening budget must be 3500ms");
        ColgramDpiBypass.setCellularNetwork(false);

        Field batchTimeoutField = ColgramProxyManager.class.getDeclaredField("SOURCE_BATCH_TIMEOUT_MS");
        batchTimeoutField.setAccessible(true);
        check(batchTimeoutField.getLong(null) == 18_000L,
                "SOURCE_BATCH_TIMEOUT_MS must be raised to 18000ms");

        Field retryDelayField = ColgramProxyManager.class.getDeclaredField("DIRECT_BYPASS_RETRY_DELAY_MS");
        retryDelayField.setAccessible(true);
        check(retryDelayField.getLong(null) == 5_000L,
                "DIRECT_BYPASS_RETRY_DELAY_MS must be 5000ms");

        // Ensure probePublicCandidateTcpViaBypass has independent signature (no outer started timestamp)
        Method probeBypassMethod = ColgramProxyManager.class.getDeclaredMethod(
                "probePublicCandidateTcpViaBypass",
                ColgramProxyManager.ProxyItem.class,
                InetAddress.class);
        check(probeBypassMethod != null, "probePublicCandidateTcpViaBypass(ProxyItem, InetAddress) must exist");

        // Verify createProtectedConnectProxy emits true SOCKS5 ATYP=3 domain CONNECT over HTTP CONNECT bridge.
        final AtomicInteger observedAtyp = new AtomicInteger(-1);
        final AtomicInteger observedPort = new AtomicInteger(-1);
        final AtomicReference<String> observedDomain = new AtomicReference<>("");
        final CountDownLatch socksDone = new CountDownLatch(1);
        try (ServerSocket mockSocks = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Thread socksSrv = new Thread(() -> {
                try (Socket s = mockSocks.accept()) {
                    DataInputStream in = new DataInputStream(s.getInputStream());
                    OutputStream out = s.getOutputStream();
                    int ver = in.readUnsignedByte();
                    int nm = in.readUnsignedByte();
                    in.readFully(new byte[nm]);
                    out.write(new byte[]{0x05, 0x00});
                    out.flush();

                    int rVer = in.readUnsignedByte();
                    int cmd = in.readUnsignedByte();
                    int rsv = in.readUnsignedByte();
                    int atyp = in.readUnsignedByte();
                    observedAtyp.set(atyp);
                    if (ver == 5 && rVer == 5 && cmd == 1 && rsv == 0 && atyp == 3) {
                        int dlen = in.readUnsignedByte();
                        byte[] hb = new byte[dlen];
                        in.readFully(hb);
                        observedDomain.set(new String(hb, StandardCharsets.UTF_8));
                    }
                    observedPort.set(in.readUnsignedShort());
                    out.write(new byte[]{0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 80});
                    out.flush();
                } catch (Throwable ignored) {
                } finally {
                    socksDone.countDown();
                }
            }, "cg23-mock-socks-atyp3");
            socksSrv.setDaemon(true);
            socksSrv.start();

            Proxy localSocks = new Proxy(Proxy.Type.SOCKS,
                    new InetSocketAddress("127.0.0.1", mockSocks.getLocalPort()));
            Proxy httpBridge = ColgramDohResolver.createProtectedConnectProxy(
                    null, localSocks, null, 7_500, 7_500);
            check(httpBridge.type() == Proxy.Type.HTTP, "Bridge proxy must be HTTP CONNECT to avoid system DNS");
            try (Socket c = new Socket()) {
                c.connect((InetSocketAddress) httpBridge.address(), 3000);
                c.setSoTimeout(3000);
                c.getOutputStream().write(
                        "CONNECT cdn.jsdelivr.net:443 HTTP/1.1\r\nHost: cdn.jsdelivr.net:443\r\n\r\n"
                                .getBytes(StandardCharsets.US_ASCII));
                c.getOutputStream().flush();
                byte[] buf = new byte[128];
                int n = c.getInputStream().read(buf);
                String reply = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                check(reply.contains("200"), "Bridge must confirm CONNECT tunnel, got: " + reply);
            }
            check(socksDone.await(3, TimeUnit.SECONDS), "Mock SOCKS5 server did not receive CONNECT");
            check(observedAtyp.get() == 3, "Bridge must emit SOCKS5 ATYP=3 domain CONNECT, got " + observedAtyp.get());
            check("cdn.jsdelivr.net".equals(observedDomain.get()),
                    "Expected domain cdn.jsdelivr.net, got " + observedDomain.get());
            check(observedPort.get() == 443, "Expected port 443, got " + observedPort.get());
        }
    }

    private static void testBytePreservingProxyHopDesyncModesAndWireBytes() throws Exception {
        Set<Integer> allowedModes = new HashSet<>(Arrays.asList(
                ColgramNativeDesync.MODE_MULTI_SPLIT_SNI,
                ColgramNativeDesync.MODE_DISORDER,
                ColgramNativeDesync.MODE_FAKE_TTL));
        for (int seq = 0; seq < 12; seq++) {
            int wifiTls = ColgramDpiBypass.selectProxyHopNativeMode(true, false, seq);
            int cellTls = ColgramDpiBypass.selectProxyHopNativeMode(true, true, seq);
            int cellRaw = ColgramDpiBypass.selectProxyHopNativeMode(false, true, seq);
            check(allowedModes.contains(wifiTls), "Wi-Fi TLS proxy-hop mode must be byte-preserving: " + wifiTls);
            check(allowedModes.contains(cellTls), "Cellular TLS proxy-hop mode must be byte-preserving: " + cellTls);
            check(cellRaw == ColgramNativeDesync.MODE_MULTI_SPLIT_SNI,
                    "Non-TLS proxy-hop must use MODE_MULTI_SPLIT_SNI, got " + cellRaw);
        }

        int[] tlsFallback = ColgramDpiBypass.buildProxyHopFallbackModes(true, true);
        check(tlsFallback.length == 3, "TLS proxy-hop fallback must have 3 bounded byte-preserving modes");
        for (int m : tlsFallback) {
            check(allowedModes.contains(m), "Fallback proxy-hop mode must be byte-preserving: " + m);
        }
        int[] rawFallback = ColgramDpiBypass.buildProxyHopFallbackModes(false, false);
        check(rawFallback.length == 2, "Non-TLS proxy-hop fallback must have 2 bounded modes");

        byte[] hello = buildSyntheticTlsClientHello("mtproto.example.org");
        byte[] wireTls = roundtripProxyHopDesynced(hello);
        check(Arrays.equals(hello, wireTls), "sendProxyHopDesynced must preserve every TLS byte identically");
        int tlsRecs = 0;
        for (int i = 0; i + 2 < wireTls.length; i++) {
            if (wireTls[i] == 0x16 && wireTls[i + 1] == 0x03 && wireTls[i + 2] == 0x01) {
                tlsRecs++;
            }
        }
        check(tlsRecs == 1, "sendProxyHopDesynced must never split TLS records, headers=" + tlsRecs);

        byte[] rawHttp = "CONNECT 149.154.167.51:443 HTTP/1.1\r\nHost: 149.154.167.51:443\r\n\r\n"
                .getBytes(StandardCharsets.US_ASCII);
        byte[] wireRaw = roundtripProxyHopDesynced(rawHttp);
        check(Arrays.equals(rawHttp, wireRaw), "sendProxyHopDesynced must preserve raw HTTP/MTProto bytes identically");
    }

    private static byte[] roundtripProxyHopDesynced(byte[] payload) throws Exception {
        final ByteArrayOutputStream received = new ByteArrayOutputStream();
        final CountDownLatch done = new CountDownLatch(1);
        try (ServerSocket peer = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Thread srv = new Thread(() -> {
                try (Socket s = peer.accept()) {
                    InputStream in = s.getInputStream();
                    byte[] buf = new byte[1024];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        received.write(buf, 0, n);
                    }
                } catch (Throwable ignored) {
                } finally {
                    done.countDown();
                }
            }, "cg23-proxy-hop-peer");
            srv.setDaemon(true);
            srv.start();

            try (Socket client = new Socket("127.0.0.1", peer.getLocalPort())) {
                client.setTcpNoDelay(true);
                ColgramDpiBypass.sendProxyHopDesynced(client, client.getOutputStream(), payload, payload.length);
                client.shutdownOutput();
                check(done.await(3, TimeUnit.SECONDS), "Proxy-hop wire peer did not finish");
            }
        }
        return received.toByteArray();
    }
}
