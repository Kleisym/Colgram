package org.colgram.core;

import org.colgram.core.net.MasqueH2Carrier;
import org.colgram.core.net.MasqueH2Engine;
import org.colgram.core.net.MasqueIdentityStore;
import org.colgram.core.net.MasqueTcpFlow;
import org.colgram.core.net.MasqueTlsDialer;
import org.colgram.core.net.MasqueUdpSession;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * CG51 NetPulse-Mobile V2 verification suite:
 *   1. ColgramConfig defaults (netPulseMobileV2Enabled == true).
 *   2. NO_SNI mode ordering, edge ordering (.2/.3/.4/.5 before .1/.193.10 + IPv6 2606:4700:103::).
 *   3. Honest unifiedUserStatus() (never emits legacy "резервный маршрут" / "Подбираем").
 *   4. State transitions (STOPPED -> CONNECTING -> CONNECTED -> OFFLINE -> CONNECTED -> STOPPED).
 *   5. Single-owner loopback SOCKS5 CONNECT (IPv4, DOMAIN via in-tunnel DNS, TG IPv6->IPv4 map)
 *      and RFC 1928 UDP ASSOCIATE over a mock loopback MasqueH2Carrier.
 *   6. 0ms cross-slot fallback (slot0 closed while slot1 open) and make-before-break replacement.
 *   7. ColgramDpiBypass V2 delegation invariants.
 */
public final class ColgramNetPulseMobileV2Test {
    private static int checks = 0;

    private ColgramNetPulseMobileV2Test() {}

    public static void main(String[] args) throws Exception {
        try {
            testConfigAndModeOrder();
            testStateTransitionsAndHonestStatus();
            testDpiBypassV2Delegation();
            testLoopbackSocks5TcpDnsIpv6AndUdp();
            testCrossSlotFallbackAndMakeBeforeBreak();
            testCg52IdentityIpv6ParsingAndCompat();
            testCg52TelegramIpv4ToIpv6AndDomains();
            testCg52FlowKeyBulkAndIpv6TcpPacketFlow();
            testCg52DualStackLoopbackSocks5AndAaaaDns();
            testCg53FirstCloseReasonPreserved();
            testCg53ZeroRxWatchdogBlackholeAndIdleSafe();
            testCg53ReconnectBackoffOnZeroRxAndResetOnRx();
            testCg53MasqueUdpSessionIpv6Mappings();
        } finally {
            MasqueH2Engine.resetStateForTest();
            ColgramConfig.resetForTest();
        }
        System.out.println("ColgramNetPulseMobileV2Test: ALL " + checks + " CHECKS PASSED");
    }

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
        checks++;
    }

    private static void checkEq(long expected, long actual, String msg) {
        if (expected != actual) {
            throw new AssertionError("FAIL: " + msg + " expected=" + expected + " actual=" + actual);
        }
        checks++;
    }

    private static void testConfigAndModeOrder() throws Exception {
        ColgramConfig.resetForTest();
        check(ColgramConfig.isNetPulseMobileV2Enabled(),
                "ColgramConfig.isNetPulseMobileV2Enabled() must default to true");
        checkEq(0, ColgramConfig.getCustomMasqueEdge().length(),
                "ColgramConfig.getCustomMasqueEdge() must default to empty");

        MasqueTlsDialer.TlsMode[] modes = MasqueTlsDialer.TlsMode.values();
        check(modes.length == 4, "Expected 4 TlsModes");
        check(modes[0] == MasqueTlsDialer.TlsMode.NO_SNI,
                "NO_SNI must be index 0 in TlsMode enum");
        check(modes[1] == MasqueTlsDialer.TlsMode.RECORD_SPLIT,
                "RECORD_SPLIT must follow NO_SNI");
        check(modes[2] == MasqueTlsDialer.TlsMode.PLAIN,
                "PLAIN must be index 2");
        check(modes[3] == MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT,
                "NATIVE_OOB_SPLIT must be index 3");

        MasqueH2Engine.resetStateForTest();
        Field lastModeF = MasqueH2Engine.class.getDeclaredField("lastWorkingTlsMode");
        lastModeF.setAccessible(true);
        check(lastModeF.get(MasqueH2Engine.getInstance()) == MasqueTlsDialer.TlsMode.NO_SNI,
                "MasqueH2Engine.lastWorkingTlsMode must default to NO_SNI");

        Method orderedModesM = MasqueH2Engine.class.getDeclaredMethod(
                "orderedTlsModes", MasqueTlsDialer.TlsMode.class);
        orderedModesM.setAccessible(true);
        MasqueTlsDialer.TlsMode[] ordered =
                (MasqueTlsDialer.TlsMode[]) orderedModesM.invoke(null, MasqueTlsDialer.TlsMode.NO_SNI);
        check(ordered[0] == MasqueTlsDialer.TlsMode.NO_SNI
                        && ordered[1] == MasqueTlsDialer.TlsMode.RECORD_SPLIT
                        && ordered[2] == MasqueTlsDialer.TlsMode.PLAIN
                        && ordered[3] == MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT,
                "orderedTlsModes(NO_SNI) must put NO_SNI first before RECORD_SPLIT/PLAIN/NATIVE_OOB_SPLIT");

        String[] edges = MasqueTlsDialer.orderedEdges("", 0);
        check(edges.length == 5, "orderedEdges must include the 5 verified consumer-MASQUE edges");
        check("162.159.198.2".equals(edges[0]) && "162.159.198.3".equals(edges[1])
                        && "162.159.198.4".equals(edges[2]) && "162.159.198.5".equals(edges[3]),
                "orderedEdges must place .2/.3/.4/.5 first");
        check(indexOf(edges, "162.159.198.1") == -1
                        && indexOf(edges, "162.159.193.10") == -1
                        && indexOf(edges, "162.159.197.4") == -1
                        && indexOf(edges, "2606:4700:103::1") == -1,
                "SPKI-mismatched non-consumer edges must be excluded from orderedEdges");
        int idxV6 = indexOf(edges, "2606:4700:103::");
        check(idxV6 == 4, "2606:4700:103:: must follow primary IPv4 edges in orderedEdges");

        String[] customEdges = MasqueTlsDialer.orderedEdges("[2606:4700:103::]", 1);
        check("2606:4700:103::".equals(customEdges[0]),
                "Custom IPv6 edge (bracketed) must be stripped and placed first");
        byte[] v4Udp = new byte[40];
        v4Udp[0] = 0x45;
        v4Udp[9] = 17;
        check(ColgramMasqueVpnService.classifyTunPacketPriority(v4Udp, v4Udp.length)
                        == MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS,
                "TUN IPv4 UDP packet must use CTRL_UDP_DNS priority");
        byte[] v6TcpSmall = new byte[80];
        v6TcpSmall[0] = 0x60;
        v6TcpSmall[6] = 6;
        check(ColgramMasqueVpnService.classifyTunPacketPriority(v6TcpSmall, v6TcpSmall.length)
                        == MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS,
                "TUN small IPv6 TCP packet must use CTRL_UDP_DNS priority");
        byte[] v6Bulk = new byte[1200];
        v6Bulk[0] = 0x60;
        v6Bulk[6] = 6;
        check(ColgramMasqueVpnService.classifyTunPacketPriority(v6Bulk, v6Bulk.length)
                        == MasqueH2Carrier.TX_PRIO_BULK,
                "TUN large IPv6 TCP packet must use BULK priority");
    }

    private static void testStateTransitionsAndHonestStatus() throws Exception {
        MasqueH2Engine.resetStateForTest();
        check(MasqueH2Engine.getState() == MasqueH2Engine.State.STOPPED, "Initial state must be STOPPED");
        assertHonestStatus(MasqueH2Engine.unifiedUserStatus(), "STOPPED");

        // Mark offline before start so background dialer never attempts real network egress.
        MasqueH2Engine.onNetworkChanged(false, false, false);
        check(MasqueH2Engine.start(null, 0), "MasqueH2Engine.start must bind loopback port");
        check(MasqueH2Engine.isRunning() && MasqueH2Engine.isBound(), "Engine must be running and bound");
        check(MasqueH2Engine.activePort() > 0, "Bound port must be > 0");
        check(MasqueH2Engine.getState() == MasqueH2Engine.State.OFFLINE,
                "Offline start must transition to OFFLINE");
        assertHonestStatus(MasqueH2Engine.unifiedUserStatus(), "OFFLINE");

        // Injecting an open loopback carrier transitions straight to CONNECTED.
        try (MockH2Tunnel tunnel = new MockH2Tunnel()) {
            MasqueH2Carrier c = MasqueH2Carrier.openLoopbackForTest(
                    tunnel.clientSocket, MasqueH2Engine.getPacketHandler());
            MasqueH2Engine.injectCarrierForTest(0, c);
            check(MasqueH2Engine.getState() == MasqueH2Engine.State.CONNECTED,
                    "Open carrier must transition state to CONNECTED");
            check(MasqueH2Engine.isConnected(), "isConnected() must be true");
            String st = MasqueH2Engine.unifiedUserStatus();
            assertHonestStatus(st, "CONNECTED");
            check(st.contains("WARP MASQUE H2"), "CONNECTED status must contain WARP MASQUE H2");

            // Drop back to OFFLINE while keeping engine bound.
            MasqueH2Engine.onNetworkChanged(false, true, false);
            check(MasqueH2Engine.getState() == MasqueH2Engine.State.OFFLINE,
                    "onNetworkChanged(false) must transition to OFFLINE");
            assertHonestStatus(MasqueH2Engine.unifiedUserStatus(), "OFFLINE");

            // Closing carrier while offline leaves state OFFLINE.
            c.close("test-drop");
            waitFor(() -> !c.isOpen(), 1_000L);
            check(MasqueH2Engine.getState() == MasqueH2Engine.State.OFFLINE,
                    "Closed carrier while offline stays OFFLINE");

            // Transition through UNREACHABLE and CONNECTING via state field check + stop.
            setState(MasqueH2Engine.State.CONNECTING);
            assertHonestStatus(MasqueH2Engine.unifiedUserStatus(), "CONNECTING");
            setState(MasqueH2Engine.State.UNREACHABLE);
            assertHonestStatus(MasqueH2Engine.unifiedUserStatus(), "UNREACHABLE");
        } finally {
            MasqueH2Engine.stop();
        }
        check(MasqueH2Engine.getState() == MasqueH2Engine.State.STOPPED, "stop() must transition to STOPPED");
        check(!MasqueH2Engine.isBound() && MasqueH2Engine.activePort() == 0, "stop() must unbind port");
    }

    private static void testDpiBypassV2Delegation() throws Exception {
        MasqueH2Engine.resetStateForTest();
        ColgramConfig.resetForTest();
        check(ColgramConfig.isNetPulseMobileV2Enabled(), "V2 must be enabled");
        check(!ColgramDpiBypass.isStrictL3WhitelistDetected(),
                "V2 must report isStrictL3WhitelistDetected() == false");
        check(!ColgramDpiBypass.isL3SearchExhausted(),
                "V2 must report isL3SearchExhausted() == false");
        check(!ColgramDpiBypass.isL3RelayCascadeActive(),
                "V2 isL3RelayCascadeActive() must be false when disconnected");

        MasqueH2Engine.onNetworkChanged(false, false, false);
        ColgramDpiBypass.startImmediately();
        check(MasqueH2Engine.isRunning() && MasqueH2Engine.isBound(),
                "ColgramDpiBypass.startImmediately() must delegate to MasqueH2Engine.start()");
        check(ColgramDpiBypass.isRunning() && ColgramDpiBypass.isBound(),
                "ColgramDpiBypass reports running+bound under V2");
        checkEq(MasqueH2Engine.activePort(), ColgramDpiBypass.activePort(),
                "ColgramDpiBypass.activePort() must equal MasqueH2Engine.activePort()");
        check(ColgramDpiBypass.unifiedUserStatus().equals(MasqueH2Engine.unifiedUserStatus()),
                "ColgramDpiBypass.unifiedUserStatus() must delegate to MasqueH2Engine");
        assertHonestStatus(ColgramDpiBypass.unifiedUserStatus(false, false, true, false), "DELEGATED_4ARG");

        try (MockH2Tunnel tunnel = new MockH2Tunnel()) {
            MasqueH2Carrier c = MasqueH2Carrier.openLoopbackForTest(
                    tunnel.clientSocket, MasqueH2Engine.getPacketHandler());
            MasqueH2Engine.injectCarrierForTest(0, c);
            check(ColgramDpiBypass.isL3RelayCascadeActive(),
                    "V2 isL3RelayCascadeActive() must mirror MasqueH2Engine.isConnected()");
            check(ColgramDpiBypass.unifiedUserStatus().contains("WARP MASQUE H2"),
                    "V2 connected status propagated via ColgramDpiBypass");
            check(!ColgramDpiBypass.isStrictL3WhitelistDetected(),
                    "isStrictL3WhitelistDetected() remains false when connected");
            check(!ColgramDpiBypass.isL3SearchExhausted(),
                    "isL3SearchExhausted() remains false when connected");
        } finally {
            ColgramDpiBypass.stop();
        }
    }

    private static void testLoopbackSocks5TcpDnsIpv6AndUdp() throws Exception {
        MasqueH2Engine.resetStateForTest();
        ColgramConfig.resetForTest();
        MasqueH2Engine.onNetworkChanged(false, false, false);
        check(MasqueH2Engine.start(null, 0), "Start engine on ephemeral loopback port");
        int socksPort = MasqueH2Engine.activePort();

        try (MockH2Tunnel tunnel = new MockH2Tunnel()) {
            MasqueH2Carrier carrier = MasqueH2Carrier.openLoopbackForTest(
                    tunnel.clientSocket, MasqueH2Engine.getPacketHandler());
            MasqueH2Engine.injectCarrierForTest(0, carrier);

            // 1. SOCKS5 CONNECT IPv4 (149.154.167.50:443 — Main-DC interactive).
            socks5EchoRoundTrip(socksPort,
                    new byte[]{1, (byte) 149, (byte) 154, (byte) 167, 50}, 443, "hello-ipv4-v2");
            check(tunnel.lastTcpDstIp.equals("149.154.167.50"),
                    "IPv4 CONNECT must dial 149.154.167.50, got " + tunnel.lastTcpDstIp);

            // 2. SOCKS5 CONNECT DOMAIN via in-tunnel DNS (non-static host -> 1.1.1.1:53 query -> 149.154.167.91).
            int dnsBefore = tunnel.dnsQueries.get();
            byte[] domain = "echo.v2.test".getBytes(StandardCharsets.US_ASCII);
            byte[] domainAddr = new byte[2 + domain.length];
            domainAddr[0] = 3;
            domainAddr[1] = (byte) domain.length;
            System.arraycopy(domain, 0, domainAddr, 2, domain.length);
            socks5EchoRoundTrip(socksPort, domainAddr, 443, "hello-dns-v2");
            check(tunnel.dnsQueries.get() == dnsBefore + 1,
                    "DOMAIN CONNECT must issue in-tunnel DNS A query");
            check("149.154.167.91".equals(tunnel.lastTcpDstIp),
                    "DOMAIN CONNECT must dial DNS-resolved IP 149.154.167.91, got " + tunnel.lastTcpDstIp);

            // 3. SOCKS5 CONNECT IPv6 TG DC2 literal (2001:67c:4e8:f002::d -> 149.154.167.51).
            byte[] tgV6 = InetAddress.getByName("2001:67c:4e8:f002::d").getAddress();
            byte[] mapped = MasqueUdpSession.mapIpv6TelegramDcToIpv4(tgV6);
            check(mapped != null && Arrays.equals(mapped, new byte[]{(byte) 149, (byte) 154, (byte) 167, 51}),
                    "TG IPv6 DC2 must map to 149.154.167.51");
            byte[] v6Addr = new byte[1 + 16];
            v6Addr[0] = 4;
            System.arraycopy(tgV6, 0, v6Addr, 1, 16);
            socks5EchoRoundTrip(socksPort, v6Addr, 443, "hello-ipv6-tg");
            check("149.154.167.51".equals(tunnel.lastTcpDstIp),
                    "IPv6 TG DC2 CONNECT must carry IPv4 149.154.167.51 inside tunnel, got " + tunnel.lastTcpDstIp);

            // 4. SOCKS5 UDP ASSOCIATE (RFC 1928 CMD=0x03).
            try (Socket ctrl = new Socket("127.0.0.1", socksPort);
                 DatagramSocket udpClient = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"))) {
                ctrl.setSoTimeout(3_000);
                udpClient.setSoTimeout(3_000);
                OutputStream out = ctrl.getOutputStream();
                InputStream in = ctrl.getInputStream();
                out.write(new byte[]{5, 1, 0});
                out.flush();
                byte[] auth = readFully(in, 2);
                check(auth[0] == 5 && auth[1] == 0, "UDP ASSOCIATE auth accepted");

                int cp = udpClient.getLocalPort();
                out.write(new byte[]{5, 3, 0, 1, 127, 0, 0, 1, (byte) (cp >>> 8), (byte) cp});
                out.flush();
                byte[] rep = readFully(in, 10);
                check(rep[0] == 5 && rep[1] == 0 && rep[3] == 1, "UDP ASSOCIATE replied OK");
                int relayPort = ((rep[8] & 0xFF) << 8) | (rep[9] & 0xFF);
                check(relayPort > 0, "UDP relay port must be > 0");

                byte[] payload = "udp-echo-v2".getBytes(StandardCharsets.US_ASCII);
                byte[] dgram = new byte[10 + payload.length];
                dgram[3] = 1; // IPv4
                dgram[4] = 8; dgram[5] = 8; dgram[6] = 8; dgram[7] = 8;
                dgram[8] = (byte) (3478 >>> 8);
                dgram[9] = (byte) (3478 & 0xFF);
                System.arraycopy(payload, 0, dgram, 10, payload.length);
                udpClient.send(new DatagramPacket(dgram, dgram.length,
                        InetAddress.getByName("127.0.0.1"), relayPort));

                byte[] rxBuf = new byte[256];
                DatagramPacket rx = new DatagramPacket(rxBuf, rxBuf.length);
                udpClient.receive(rx);
                check(rx.getLength() == 10 + payload.length, "UDP echo length match");
                String echoed = new String(rxBuf, 10, payload.length, StandardCharsets.US_ASCII);
                check("udp-echo-v2".equals(echoed), "UDP ASSOCIATE echoed payload intact");
                check(tunnel.udpEchoCount.get() >= 1, "Mock tunnel handled UDP datagram");
            }

            check(MasqueH2Engine.relayedConnections() >= 3L, "relayedConnections >= 3");
            check(MasqueH2Engine.bytesToTarget() > 0L && MasqueH2Engine.bytesFromTarget() > 0L,
                    "TX and RX byte counters incremented");
        } finally {
            MasqueH2Engine.stop();
        }
    }

    private static void testCrossSlotFallbackAndMakeBeforeBreak() throws Exception {
        MasqueH2Engine.resetStateForTest();
        MasqueH2Engine.onNetworkChanged(false, false, false);
        check(MasqueH2Engine.start(null, 0), "Start engine for slot tests");
        int socksPort = MasqueH2Engine.activePort();

        try (MockH2Tunnel t0 = new MockH2Tunnel();
             MockH2Tunnel t1 = new MockH2Tunnel();
             MockH2Tunnel t2 = new MockH2Tunnel()) {
            MasqueH2Carrier c0 = MasqueH2Carrier.openLoopbackForTest(
                    t0.clientSocket, MasqueH2Engine.getPacketHandler());
            MasqueH2Carrier c1 = MasqueH2Carrier.openLoopbackForTest(
                    t1.clientSocket, MasqueH2Engine.getPacketHandler());
            MasqueH2Engine.injectCarrierForTest(0, c0);
            MasqueH2Engine.injectCarrierForTest(1, c1);

            // Close slot0: interactive traffic MUST fall back instantly (0ms) to open slot1.
            c0.close("simulated-slot0-drop");
            waitFor(() -> !c0.isOpen(), 1_000L);
            check(MasqueH2Engine.isConnected(), "Engine stays CONNECTED via slot1 after slot0 drop");
            check(MasqueH2Engine.getState() != MasqueH2Engine.State.UNREACHABLE
                            && MasqueH2Engine.getState() != MasqueH2Engine.State.CONNECTING,
                    "slot0 drop with live slot1 must never surface UNREACHABLE/CONNECTING");
            socks5EchoRoundTrip(socksPort,
                    new byte[]{1, (byte) 149, (byte) 154, (byte) 167, 50}, 443, "slot1-fallback");
            check(t1.tcpDataFrames.get() > 0, "Interactive flow fell back directly to slot1");

            // Make-before-break replacement on slot0: new carrier is installed BEFORE old is closed.
            MasqueH2Carrier cOld = MasqueH2Carrier.openLoopbackForTest(
                    t0.isClosed() ? t2.clientSocket : t0.clientSocket,
                    MasqueH2Engine.getPacketHandler());
            MasqueH2Engine.injectCarrierForTest(0, cOld);
            check(cOld.isOpen() && MasqueH2Engine.isConnected(), "cOld active on slot0");

            try (MockH2Tunnel tNew = new MockH2Tunnel()) {
                MasqueH2Carrier cNew = MasqueH2Carrier.openLoopbackForTest(
                        tNew.clientSocket, MasqueH2Engine.getPacketHandler());
                MasqueH2Engine.injectCarrierForTest(0, cNew);
                check(cNew.isOpen(), "New slot0 carrier must stay open after make-before-break");
                check(!cOld.isOpen(), "Old slot0 carrier must be closed after new carrier takes over");
                check(MasqueH2Engine.isConnected()
                                && MasqueH2Engine.getState() != MasqueH2Engine.State.UNREACHABLE
                                && MasqueH2Engine.getState() != MasqueH2Engine.State.CONNECTING,
                        "Make-before-break must never surface UNREACHABLE/CONNECTING");
                socks5EchoRoundTrip(socksPort,
                        new byte[]{1, (byte) 149, (byte) 154, (byte) 167, 50}, 443, "after-handover");
                check(tNew.tcpDataFrames.get() > 0, "Post-handover flow uses new slot0 carrier");
            }
        } finally {
            MasqueH2Engine.stop();
        }
    }

    private static void testCg52IdentityIpv6ParsingAndCompat() throws Exception {
        // Pure-Java IPv6 parsing (compressed, full 8-group, brackets, edge forms, invalid rejection).
        byte[] apiV6 = MasqueIdentityStore.parseIpv6Bytes("2001:67c:4e8:f004::9");
        check(apiV6 != null && apiV6.length == 16, "parseIpv6Bytes must parse 2001:67c:4e8:f004::9");
        check(Arrays.equals(apiV6, InetAddress.getByName("2001:67c:4e8:f004::9").getAddress()),
                "parseIpv6Bytes compressed form must match InetAddress bytes");

        byte[] fullV6 = MasqueIdentityStore.parseIpv6Bytes("2606:4700:0110:8a36:0001:0002:0003:0004");
        check(fullV6 != null && Arrays.equals(fullV6,
                InetAddress.getByName("2606:4700:0110:8a36:0001:0002:0003:0004").getAddress()),
                "parseIpv6Bytes full 8-group form must match InetAddress bytes");

        byte[] bracketV6 = MasqueIdentityStore.parseIpv6Bytes("[2606:4700:103::]");
        check(bracketV6 != null && Arrays.equals(bracketV6,
                InetAddress.getByName("2606:4700:103::").getAddress()),
                "parseIpv6Bytes must strip brackets and handle trailing ::");

        byte[] loopV6 = MasqueIdentityStore.parseIpv6Bytes("::1");
        check(loopV6 != null && loopV6[15] == 1 && loopV6[0] == 0, "parseIpv6Bytes must handle ::1");
        byte[] zeroV6 = MasqueIdentityStore.parseIpv6Bytes("::");
        check(zeroV6 != null && Arrays.equals(zeroV6, new byte[16]), "parseIpv6Bytes must handle ::");

        check(MasqueIdentityStore.parseIpv6Bytes(null) == null, "parseIpv6Bytes rejects null");
        check(MasqueIdentityStore.parseIpv6Bytes("") == null, "parseIpv6Bytes rejects empty");
        check(MasqueIdentityStore.parseIpv6Bytes("149.154.167.51") == null, "parseIpv6Bytes rejects IPv4");
        check(MasqueIdentityStore.parseIpv6Bytes("2001:db8:::1") == null, "parseIpv6Bytes rejects :::");
        check(MasqueIdentityStore.parseIpv6Bytes("2001::db8::1") == null, "parseIpv6Bytes rejects double ::");
        check(MasqueIdentityStore.parseIpv6Bytes("2001:db8:1:2:3:4:5:6:7") == null,
                "parseIpv6Bytes rejects 9 groups");
        check(MasqueIdentityStore.parseIpv6Bytes("2001:db8:zzzz::1") == null,
                "parseIpv6Bytes rejects non-hex");

        // extractInterfaceIpv6 parses config.interface.addresses.v6 (and strips optional /128 CIDR).
        String patchJson = "{\"config\":{\"peers\":[{\"public_key\":\"abc\",\"endpoint\":{\"v4\":\"162.159.198.2:443\",\"v6\":\"[2606:4700:103::]:443\"}}],"
                + "\"interface\":{\"addresses\":{\"v4\":\"172.16.0.2\",\"v6\":\"2606:4700:110:8a36:1111:2222:3333:4444/128\"}}}}";
        String extractedV6 = MasqueIdentityStore.extractInterfaceIpv6(patchJson);
        check("2606:4700:110:8a36:1111:2222:3333:4444".equals(extractedV6),
                "extractInterfaceIpv6 must return interface.addresses.v6, got " + extractedV6);

        // 5-arg Identity backwards compat vs 7-arg dual-stack Identity.
        MasqueIdentityStore.Identity v4Only = new MasqueIdentityStore.Identity(
                null, new byte[0], "pin", 0xAC100002, null);
        check(!v4Only.hasTunnelIpv6(), "5-arg Identity must have hasTunnelIpv6()==false");
        check(v4Only.tunnelIpv6() == null && v4Only.tunnelIpv6Str == null,
                "5-arg Identity must leave tunnelIpv6 null");

        byte[] tunV6Bytes = MasqueIdentityStore.parseIpv6Bytes(extractedV6);
        MasqueIdentityStore.Identity dual = new MasqueIdentityStore.Identity(
                null, new byte[0], "pin", 0xAC100002, null, tunV6Bytes, extractedV6);
        check(dual.hasTunnelIpv6(), "7-arg Identity must have hasTunnelIpv6()==true");
        check(Arrays.equals(dual.tunnelIpv6(), tunV6Bytes), "tunnelIpv6() must match 16B bytes");
        check(extractedV6.equals(dual.tunnelIpv6Str), "tunnelIpv6Str must be preserved");
        // Verify defensive copy
        byte[] copyCheck = dual.tunnelIpv6();
        copyCheck[0] ^= (byte) 0xFF;
        check(Arrays.equals(dual.tunnelIpv6(), tunV6Bytes), "tunnelIpv6() must return defensive copy");
    }

    private static void testCg52TelegramIpv4ToIpv6AndDomains() throws Exception {
        // Exact live-verified Telegram IPv4 -> IPv6 mappings.
        assertIpv4MapsToIpv6("149.154.167.222", "2001:67c:4e8:f002::b");
        assertIpv4MapsToIpv6("149.154.167.51", "2001:67c:4e8:f002::a");
        assertIpv4MapsToIpv6("149.154.167.43", "2001:67c:4e8:f004::b");
        assertIpv4MapsToIpv6("149.154.167.92", "2001:67c:4e8:f004::b");
        assertIpv4MapsToIpv6("149.154.165.120", "2001:67c:4e8:f004::b");
        assertIpv4MapsToIpv6("149.154.167.91", "2001:67c:4e8:f004::a");
        assertIpv4MapsToIpv6("149.154.167.99", "2001:67c:4e8:f004::9");
        assertIpv4MapsToIpv6("149.154.166.110", "2001:67c:4e8:f004::9");
        assertIpv4MapsToIpv6("149.154.175.50", "2001:b28:f23d:f001::a");
        assertIpv4MapsToIpv6("149.154.175.54", "2001:b28:f23d:f001::b");
        assertIpv4MapsToIpv6("149.154.175.100", "2001:b28:f23d:f003::a");
        assertIpv4MapsToIpv6("149.154.175.118", "2001:b28:f23d:f003::b");
        assertIpv4MapsToIpv6("149.154.171.5", "2001:b28:f23f:f005::a");
        assertIpv4MapsToIpv6("91.108.56.131", "2001:b28:f23f:f005::b");
        // Non-Telegram IPv4 must NOT be translated.
        check(MasqueUdpSession.mapTelegramIpv4ToIpv6(new byte[]{1, 1, 1, 1}) == null,
                "1.1.1.1 must not map to Telegram IPv6");
        check(MasqueUdpSession.mapTelegramIpv4ToIpv6(new byte[]{93, (byte) 184, (byte) 216, 34}) == null,
                "example.com IPv4 must not map to Telegram IPv6");

        // Telegram domain classification.
        check(MasqueUdpSession.isTelegramDomain("api.telegram.org"), "api.telegram.org is Telegram domain");
        check(MasqueUdpSession.isTelegramDomain("telegram.org"), "telegram.org is Telegram domain");
        check(MasqueUdpSession.isTelegramDomain("t.me"), "t.me is Telegram domain");
        check(MasqueUdpSession.isTelegramDomain("venus-1.web.telegram.org"), "venus-1.web.telegram.org is TG");
        check(MasqueUdpSession.isTelegramDomain("cdn4.telegram-cdn.org"), "telegram-cdn.org is TG");
        check(MasqueUdpSession.isTelegramDomain("telegra.ph"), "telegra.ph is TG");
        check(MasqueUdpSession.isTelegramDomain("telesco.pe"), "telesco.pe is TG");
        check(!MasqueUdpSession.isTelegramDomain("nottelegram.org"), "nottelegram.org is NOT TG");
        check(!MasqueUdpSession.isTelegramDomain("example.com"), "example.com is NOT TG");

        // Static IPv6 resolution for Telegram domains when tunnelV6 is present (0 DNS queries needed).
        byte[] tunV6 = MasqueIdentityStore.parseIpv6Bytes("2606:4700:110:8a36::2");
        byte[] expectedApi = MasqueIdentityStore.parseIpv6Bytes("2001:67c:4e8:f004::9");
        for (String h : new String[]{"api.telegram.org", "telegram.org", "t.me", "core.telegram.org", "web.telegram.org", "venus-1.web.telegram.org"}) {
            byte[] resolved = MasqueUdpSession.resolveIp(h, 500L, null, 0xAC100002, tunV6);
            check(resolved != null && Arrays.equals(resolved, expectedApi),
                    "resolveIp(" + h + ") with tunnelV6 must return 2001:67c:4e8:f004::9");
        }
    }

    private static void testCg52FlowKeyBulkAndIpv6TcpPacketFlow() throws Exception {
        byte[] v6a = MasqueIdentityStore.parseIpv6Bytes("2001:67c:4e8:f002::a");
        byte[] v6b = MasqueIdentityStore.parseIpv6Bytes("2001:67c:4e8:f002::b");
        byte[] v6Api = MasqueIdentityStore.parseIpv6Bytes("2001:67c:4e8:f004::9");
        byte[] v6Dc4Media = MasqueIdentityStore.parseIpv6Bytes("2001:67c:4e8:f004::b");
        byte[] v6Dc1Media = MasqueIdentityStore.parseIpv6Bytes("2001:b28:f23d:f001::b");
        byte[] v6Dc1MediaTest = MasqueIdentityStore.parseIpv6Bytes("2001:b28:f23d:f001::e");
        byte[] tunV6 = MasqueIdentityStore.parseIpv6Bytes("2606:4700:110:8a36::2");

        // FlowKey equality and collision freedom for IPv6 addresses differing in last byte.
        MasqueTcpFlow.FlowKey k1 = new MasqueTcpFlow.FlowKey(v6a, 443, 50001);
        MasqueTcpFlow.FlowKey k1Dup = new MasqueTcpFlow.FlowKey(Arrays.copyOf(v6a, 16), 443, 50001);
        MasqueTcpFlow.FlowKey k2 = new MasqueTcpFlow.FlowKey(v6b, 443, 50001);
        MasqueTcpFlow.FlowKey k3 = new MasqueTcpFlow.FlowKey(v6a, 443, 50002);
        check(k1.equals(k1Dup) && k1.hashCode() == k1Dup.hashCode(), "Equal IPv6 FlowKeys must match");
        check(!k1.equals(k2), "IPv6 FlowKeys differing in IP must not be equal");
        check(!k1.equals(k3), "IPv6 FlowKeys differing in localPort must not be equal");
        check(k1.isIpv6(), "IPv6 FlowKey must report isIpv6()==true");

        // isBulkDestination for IPv6 media vs main vs API.
        check(MasqueH2Engine.isBulkDestination(v6b, null, 443),
                "DC2 IPv6 media (f002::b) must be classified as bulk");
        check(MasqueH2Engine.isBulkDestination(v6Dc4Media, null, 443),
                "DC4 IPv6 media (f004::b) must be classified as bulk");
        check(MasqueH2Engine.isBulkDestination(v6Dc1Media, null, 443),
                "DC1 IPv6 media (f001::b) must be classified as bulk");
        check(MasqueH2Engine.isBulkDestination(v6Dc1MediaTest, null, 443),
                "DC1 IPv6 media (f001::e) must still be classified as bulk");
        check(!MasqueH2Engine.isBulkDestination(v6a, null, 443),
                "DC2 IPv6 main (f002::a) must be classified as interactive");
        check(!MasqueH2Engine.isBulkDestination(v6Api, null, 443),
                "DC4 IPv6 API (f004::9) must be classified as interactive");
        check(!MasqueH2Engine.isBulkDestination(v6Api, "api.telegram.org", 443),
                "api.telegram.org over IPv6 must be interactive");
        check(MasqueH2Engine.isBulkDestination(v6Api, "venus-1.web.telegram.org", 443),
                "venus-1.web.telegram.org over IPv6 must be bulk");

        // Direct MasqueTcpFlow IPv6 SYN / SYN-ACK / data / RFC 8200 checksum / FIN over mock carrier.
        try (MockH2Tunnel tunnel = new MockH2Tunnel()) {
            final MasqueTcpFlow[] flowRef = new MasqueTcpFlow[1];
            MasqueH2Carrier carrier = MasqueH2Carrier.openLoopbackForTest(
                    tunnel.clientSocket,
                    new MasqueH2Carrier.PacketHandler() {
                        @Override
                        public void onInboundIpPacket(MasqueH2Carrier c, byte[] pkt, int off, int len) {
                            MasqueTcpFlow f = flowRef[0];
                            if (f != null) f.onInboundPacket(pkt, off, len);
                        }
                        @Override
                        public void onCarrierClosed(MasqueH2Carrier c, String reason) {}
                    });
            MasqueTcpFlow flow = new MasqueTcpFlow(carrier, tunV6, v6a, 51234, 443, false, null);
            flowRef[0] = flow;
            check(flow.isIpv6(), "Dual-stack flow with 16B IPs must report isIpv6()==true");
            check(flow.getFlowKeyObj().isIpv6(), "IPv6 flow FlowKey must report isIpv6()==true");

            Method hs = MasqueTcpFlow.class.getDeclaredMethod("performHandshake", long.class);
            hs.setAccessible(true);
            check(Boolean.TRUE.equals(hs.invoke(flow, 3_000L)), "IPv6 TCP SYN/SYN-ACK handshake must succeed");
            checkEq(MasqueTcpFlow.ADVERTISED_MSS_V6, tunnel.lastV6SynMss,
                    "IPv6 SYN must advertise MSS=1220");

            byte[] msg = "cg52-ipv6-direct-echo".getBytes(StandardCharsets.US_ASCII);
            flow.getOutputStream().write(msg);
            byte[] echoed = readFully(flow.getInputStream(), msg.length);
            check(Arrays.equals(msg, echoed), "IPv6 MasqueTcpFlow data echo must match");
            flow.closeGraceful();
            waitFor(() -> tunnel.v6FinCount.get() >= 1, 1_000L);
            check(tunnel.v6FinCount.get() >= 1, "IPv6 closeGraceful must emit FIN packet");
            checkEq(0, tunnel.badV6ChecksumCount.get(),
                    "Every IPv6 TCP packet (SYN/ACK/DATA/FIN) must pass RFC 8200 checksum verification");
            check(carrier.getOpenedAtMs() > 0L, "Carrier openedAtMs must be > 0");
            check(carrier.getTxBytes() > 0L && carrier.getRxBytes() > 0L,
                    "Carrier txBytes and rxBytes telemetry counters must increment");
            carrier.close("direct-v6-test-done");
        }
    }

    private static void testCg52DualStackLoopbackSocks5AndAaaaDns() throws Exception {
        MasqueH2Engine.resetStateForTest();
        ColgramConfig.resetForTest();
        MasqueH2Engine.onNetworkChanged(false, false, false);
        check(MasqueH2Engine.start(null, 0), "Start engine for CG52 dual-stack loopback test");
        int socksPort = MasqueH2Engine.activePort();

        byte[] tunV6 = MasqueIdentityStore.parseIpv6Bytes("2606:4700:110:8a36::2");
        MasqueIdentityStore.Identity dualId = new MasqueIdentityStore.Identity(
                null, new byte[0], "pin", 0xAC100002, null, tunV6, "2606:4700:110:8a36::2");
        MasqueH2Engine.injectIdentityForTest(dualId);

        try (MockH2Tunnel tunnel = new MockH2Tunnel()) {
            MasqueH2Carrier carrier = MasqueH2Carrier.openLoopbackForTest(
                    tunnel.clientSocket, MasqueH2Engine.getPacketHandler());
            MasqueH2Engine.injectCarrierForTest(0, carrier);

            // 1. SOCKS5 CONNECT atyp=4 (IPv6) must be preserved NATIVELY as IPv6 (zero downgrade to IPv4!).
            byte[] dc2MainV6 = MasqueIdentityStore.parseIpv6Bytes("2001:67c:4e8:f002::a");
            byte[] v6Addr = new byte[1 + 16];
            v6Addr[0] = 4;
            System.arraycopy(dc2MainV6, 0, v6Addr, 1, 16);
            socks5EchoRoundTrip(socksPort, v6Addr, 443, "cg52-native-atyp4");
            check("2001:67c:4e8:f002::a".equals(tunnel.lastTcpV6DstIp),
                    "atyp=4 with tunnelV6 must dial native IPv6 2001:67c:4e8:f002::a, got " + tunnel.lastTcpV6DstIp);
            check("2606:4700:110:8a36::2".equals(tunnel.lastTcpV6SrcIp),
                    "atyp=4 must use tunnelV6 src IP, got " + tunnel.lastTcpV6SrcIp);

            // 2. SOCKS5 CONNECT atyp=1 (149.154.167.222 DC2 media) must auto-upgrade to 2001:67c:4e8:f002::b!
            socks5EchoRoundTrip(socksPort,
                    new byte[]{1, (byte) 149, (byte) 154, (byte) 167, (byte) 222}, 443, "cg52-v4-to-v6-media");
            check("2001:67c:4e8:f002::b".equals(tunnel.lastTcpV6DstIp),
                    "149.154.167.222 must auto-upgrade to 2001:67c:4e8:f002::b, got " + tunnel.lastTcpV6DstIp);

            // 3. SOCKS5 CONNECT atyp=3 (api.telegram.org) -> static 2001:67c:4e8:f004::9 with 0 DNS queries!
            int dnsBeforeApi = tunnel.dnsQueries.get() + tunnel.aaaaDnsQueries.get();
            byte[] apiHost = "api.telegram.org".getBytes(StandardCharsets.US_ASCII);
            byte[] apiAddr = new byte[2 + apiHost.length];
            apiAddr[0] = 3;
            apiAddr[1] = (byte) apiHost.length;
            System.arraycopy(apiHost, 0, apiAddr, 2, apiHost.length);
            socks5EchoRoundTrip(socksPort, apiAddr, 443, "cg52-api-tg-v6");
            check("2001:67c:4e8:f004::9".equals(tunnel.lastTcpV6DstIp),
                    "api.telegram.org must dial 2001:67c:4e8:f004::9, got " + tunnel.lastTcpV6DstIp);
            checkEq(dnsBeforeApi, tunnel.dnsQueries.get() + tunnel.aaaaDnsQueries.get(),
                    "api.telegram.org must hit static IPv6 map with 0 DNS queries");

            // 4. In-tunnel DNS AAAA (qtype=28) query/parse over mock loopback carrier for non-static TG host.
            int aaaaBefore = tunnel.aaaaDnsQueries.get();
            byte[] resolvedAaaa = MasqueUdpSession.resolveIp(
                    "custom.telegram.org", 2_000L, carrier, 0xAC100002, tunV6);
            check(tunnel.aaaaDnsQueries.get() == aaaaBefore + 1,
                    "Non-static Telegram domain must issue in-tunnel DNS AAAA query");
            check(resolvedAaaa != null && Arrays.equals(resolvedAaaa,
                    MasqueIdentityStore.parseIpv6Bytes("2001:67c:4e8:f004::9")),
                    "DNS AAAA response must parse to 2001:67c:4e8:f004::9");

            checkEq(0, tunnel.badV6ChecksumCount.get(),
                    "All loopback dual-stack IPv6 packets must have valid RFC 8200 checksums");
        } finally {
            MasqueH2Engine.stop();
        }
    }

    private static void testCg53FirstCloseReasonPreserved() throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> observedReason =
                new java.util.concurrent.atomic.AtomicReference<>(null);
        java.util.concurrent.CountDownLatch closedLatch = new java.util.concurrent.CountDownLatch(1);
        java.io.PipedOutputStream peerToClient = new java.io.PipedOutputStream();
        java.io.PipedInputStream clientIn = new java.io.PipedInputStream(peerToClient, 4096);
        ByteArrayOutputStream clientOut = new ByteArrayOutputStream();
        MasqueH2Carrier carrier = MasqueH2Carrier.openStreamsForTest(
                clientIn, clientOut,
                new MasqueH2Carrier.PacketHandler() {
                    @Override public void onInboundIpPacket(MasqueH2Carrier c, byte[] pkt, int off, int len) {}
                    @Override public void onCarrierClosed(MasqueH2Carrier c, String reason) {
                        observedReason.set(reason);
                        closedLatch.countDown();
                    }
                }, false, 0L);

        // First call records rx-eof; subsequent tx-loop-exit must NEVER overwrite it.
        carrier.close("rx-eof");
        carrier.close("tx-loop-exit");
        check(closedLatch.await(1_000L, java.util.concurrent.TimeUnit.MILLISECONDS),
                "onCarrierClosed must fire");
        check("rx-eof".equals(observedReason.get()),
                "firstCloseReason must preserve 'rx-eof' against 'tx-loop-exit', got " + observedReason.get());
        check("rx-eof".equals(carrier.getFirstCloseReason()),
                "getFirstCloseReason() must return 'rx-eof'");

        // Also test via real EOF from peer stream so rxLoop closes with rx-eof while txLoop exits.
        java.util.concurrent.atomic.AtomicReference<String> eofReason =
                new java.util.concurrent.atomic.AtomicReference<>(null);
        java.util.concurrent.CountDownLatch eofLatch = new java.util.concurrent.CountDownLatch(1);
        java.io.PipedOutputStream p2 = new java.io.PipedOutputStream();
        java.io.PipedInputStream in2 = new java.io.PipedInputStream(p2, 4096);
        MasqueH2Carrier c2 = MasqueH2Carrier.openStreamsForTest(
                in2, new ByteArrayOutputStream(),
                new MasqueH2Carrier.PacketHandler() {
                    @Override public void onInboundIpPacket(MasqueH2Carrier c, byte[] pkt, int off, int len) {}
                    @Override public void onCarrierClosed(MasqueH2Carrier c, String reason) {
                        eofReason.set(reason);
                        eofLatch.countDown();
                    }
                }, false, 0L);
        p2.close();
        check(eofLatch.await(1_500L, java.util.concurrent.TimeUnit.MILLISECONDS),
                "EOF carrier must close promptly");
        check("rx-eof".equals(eofReason.get()),
                "Real peer EOF must report 'rx-eof' (never 'tx-loop-exit'), got " + eofReason.get());
    }

    private static void testCg53ZeroRxWatchdogBlackholeAndIdleSafe() throws Exception {
        // 1. Idle carrier (txBytes == 0, rxBytes == 0) must NOT fire zero-rx blackhole watchdog.
        java.io.PipedOutputStream pIdle = new java.io.PipedOutputStream();
        java.io.PipedInputStream inIdle = new java.io.PipedInputStream(pIdle, 4096);
        java.util.concurrent.atomic.AtomicReference<String> idleClose =
                new java.util.concurrent.atomic.AtomicReference<>(null);
        MasqueH2Carrier idle = MasqueH2Carrier.openStreamsForTest(
                inIdle, new ByteArrayOutputStream(),
                new MasqueH2Carrier.PacketHandler() {
                    @Override public void onInboundIpPacket(MasqueH2Carrier c, byte[] pkt, int off, int len) {}
                    @Override public void onCarrierClosed(MasqueH2Carrier c, String reason) {
                        idleClose.set(reason);
                    }
                }, false, 0L);
        try {
            long t0 = idle.getOpenedAtMs();
            idle.checkWatchdog(t0 + 3_000L, true, false);
            idle.checkWatchdog(t0 + 8_000L, true, false);
            idle.checkWatchdog(t0 + 17_000L, true, false);
            check(idle.isOpen() && idleClose.get() == null,
                    "Idle carrier with txBytes==0 must NOT trigger h2-zero-rx-blackhole");
            check(!idle.hasPendingPing(), "Idle carrier must not send zero-rx ping before 18s");
        } finally {
            idle.close("test-done");
            try { pIdle.close(); } catch (Throwable ignored) {}
        }

        // 2. Carrier with txBytes > 0 && rxBytes == 0 pings at +2_500ms and closes at +3_500ms ping wait.
        java.io.PipedOutputStream pDead = new java.io.PipedOutputStream();
        java.io.PipedInputStream inDead = new java.io.PipedInputStream(pDead, 4096);
        java.util.concurrent.atomic.AtomicReference<String> deadClose =
                new java.util.concurrent.atomic.AtomicReference<>(null);
        java.util.concurrent.CountDownLatch deadLatch = new java.util.concurrent.CountDownLatch(1);
        MasqueH2Carrier dead = MasqueH2Carrier.openStreamsForTest(
                inDead, new ByteArrayOutputStream(),
                new MasqueH2Carrier.PacketHandler() {
                    @Override public void onInboundIpPacket(MasqueH2Carrier c, byte[] pkt, int off, int len) {}
                    @Override public void onCarrierClosed(MasqueH2Carrier c, String reason) {
                        deadClose.set(reason);
                        deadLatch.countDown();
                    }
                }, false, 0L);
        try {
            byte[] tinyPkt = new byte[28];
            tinyPkt[0] = 0x45;
            tinyPkt[2] = 0;
            tinyPkt[3] = 28;
            tinyPkt[9] = 17;
            check(dead.tryEnqueueIpPacket(tinyPkt, 0, tinyPkt.length, MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS),
                    "Enqueue packet on blackhole carrier");
            waitFor(() -> dead.getTxBytes() > 0L, 1_000L);
            check(dead.getTxBytes() > 0L && dead.getRxBytes() == 0L, "txBytes > 0 && rxBytes == 0");

            long base = dead.getOpenedAtMs() + 5_000L;
            Field firstTxF = MasqueH2Carrier.class.getDeclaredField("firstTxAtMs");
            firstTxF.setAccessible(true);
            ((java.util.concurrent.atomic.AtomicLong) firstTxF.get(dead)).set(base);

            dead.checkWatchdog(base + 2_499L, true, true);
            check(dead.isOpen() && !dead.hasPendingPing(), "Must not probe before ZERO_RX_PROBE_AFTER_MS");

            dead.checkWatchdog(base + 2_500L, true, true);
            check(dead.isOpen() && dead.hasPendingPing(), "Must send H2 PING at ZERO_RX_PROBE_AFTER_MS (2500ms)");

            dead.checkWatchdog(base + 2_500L + 3_499L, true, true);
            check(dead.isOpen(), "Must stay open until ZERO_RX_PING_TIMEOUT_MS (3500ms)");

            dead.checkWatchdog(base + 2_500L + 3_500L, true, true);
            check(deadLatch.await(1_000L, java.util.concurrent.TimeUnit.MILLISECONDS),
                    "Zero-RX blackhole carrier must close");
            check("h2-zero-rx-blackhole".equals(deadClose.get()),
                    "Expected close reason 'h2-zero-rx-blackhole', got " + deadClose.get());
        } finally {
            dead.close("test-done");
            try { pDead.close(); } catch (Throwable ignored) {}
        }

        // 3. Control-only healthy carrier that answers H2 PING ACK (postOpenRxFrames >= 1, rxBytes == 0)
        //    MUST stay open and NOT be falsely killed with h2-zero-rx-blackhole!
        java.io.PipedOutputStream pPingAck = new java.io.PipedOutputStream();
        java.io.PipedInputStream inPingAck = new java.io.PipedInputStream(pPingAck, 4096);
        java.util.concurrent.atomic.AtomicReference<String> pingAckClose =
                new java.util.concurrent.atomic.AtomicReference<>(null);
        MasqueH2Carrier pingAlive = MasqueH2Carrier.openStreamsForTest(
                inPingAck, new ByteArrayOutputStream(),
                new MasqueH2Carrier.PacketHandler() {
                    @Override public void onInboundIpPacket(MasqueH2Carrier c, byte[] pkt, int off, int len) {}
                    @Override public void onCarrierClosed(MasqueH2Carrier c, String reason) {
                        pingAckClose.set(reason);
                    }
                }, false, 0L);
        try {
            byte[] tinyPkt = new byte[28];
            tinyPkt[0] = 0x45;
            tinyPkt[3] = 28;
            tinyPkt[9] = 17;
            check(pingAlive.tryEnqueueIpPacket(tinyPkt, 0, tinyPkt.length, MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS),
                    "Enqueue packet on PING-ACK carrier");
            waitFor(() -> pingAlive.getTxBytes() > 0L, 1_000L);
            // Send real H2 PING ACK frame (type=0x6, flags=0x1, sid=0, 8-byte payload).
            writeFrame(pPingAck, 0x6, 0x1, 0, new byte[8]);
            pPingAck.flush();
            waitFor(() -> pingAlive.getPostOpenRxFrames() >= 1L, 1_000L);
            check(pingAlive.getPostOpenRxFrames() >= 1L && pingAlive.getRxBytes() == 0L,
                    "PING ACK carrier must have postOpenRxFrames>=1 and rxBytes==0");
            check(pingAlive.hasPostOpenRx(), "hasPostOpenRx() must be true after PING ACK");

            long base = pingAlive.getOpenedAtMs() + 5_000L;
            Field firstTxF = MasqueH2Carrier.class.getDeclaredField("firstTxAtMs");
            firstTxF.setAccessible(true);
            ((java.util.concurrent.atomic.AtomicLong) firstTxF.get(pingAlive)).set(base);
            pingAlive.checkWatchdog(base + 2_600L, true, true);
            pingAlive.checkWatchdog(base + 7_000L, true, true);
            pingAlive.checkWatchdog(base + 12_000L, true, true);
            check(pingAlive.isOpen() && pingAckClose.get() == null,
                    "Carrier with postOpenRxFrames>=1 && rxBytes==0 MUST stay open (no false blackhole kill)");
        } finally {
            pingAlive.close("test-done");
            try { pPingAck.close(); } catch (Throwable ignored) {}
        }
    }

    private static void testCg53ReconnectBackoffOnZeroRxAndResetOnRx() throws Exception {
        MasqueH2Engine.resetStateForTest();
        MasqueH2Engine eng = MasqueH2Engine.getInstance();
        Field runningF = MasqueH2Engine.class.getDeclaredField("running");
        Field onlineF = MasqueH2Engine.class.getDeclaredField("online");
        Field fgF = MasqueH2Engine.class.getDeclaredField("foreground");
        Field slot0F = MasqueH2Engine.class.getDeclaredField("slot0");
        Field stepF = MasqueH2Engine.class.getDeclaredField("reconnectStep");
        Field failMsF = MasqueH2Engine.class.getDeclaredField("lastCarrierFailMs");
        Field nextMsF = MasqueH2Engine.class.getDeclaredField("nextReconnectAtMs");
        Field lastEdgeF = MasqueH2Engine.class.getDeclaredField("lastWorkingEdgeIp");
        Field lastModeF = MasqueH2Engine.class.getDeclaredField("lastWorkingTlsMode");
        Field fastTimerF = MasqueH2Engine.class.getDeclaredField("FAST_TIMER_MS");
        for (Field f : new Field[]{runningF, onlineF, fgF, slot0F, stepF, failMsF, nextMsF, lastEdgeF, lastModeF, fastTimerF}) {
            f.setAccessible(true);
        }
        checkEq(125L, fastTimerF.getLong(null), "FAST_TIMER_MS must be 125ms");
        check(!MasqueH2Engine.isBulkDestination(new byte[]{1, 1, 1, 1}, null, 443),
                "Unknown :443 destination must default to interactive (not TX_PRIO_BULK)");
        check(!MasqueIdentityStore.hasCachedIdentity(null),
                "hasCachedIdentity(null) must be false when no identity is cached");
        Field cellularF = MasqueH2Engine.class.getDeclaredField("cellular");
        cellularF.setAccessible(true);
        MasqueH2Engine.seedInitialTransport(true);
        check(cellularF.getBoolean(eng), "seedInitialTransport(true) must set cellular=true");
        MasqueH2Engine.seedInitialTransport(false);
        check(!cellularF.getBoolean(eng), "seedInitialTransport(false) must set cellular=false");

        // Verify SNI-required edges never get NO_SNI, and preferNativeOob puts NATIVE_OOB_SPLIT ahead of NO_SNI.
        Method orderedEdgeM = MasqueH2Engine.class.getDeclaredMethod(
                "orderedTlsModesForEdge",
                String.class, MasqueTlsDialer.TlsMode.class, boolean.class, MasqueTlsDialer.TlsMode.class);
        orderedEdgeM.setAccessible(true);
        for (String sniEdge : new String[]{"162.159.198.1", "162.159.193.10", "162.159.197.4", "2606:4700:103::1"}) {
            MasqueTlsDialer.TlsMode[] m = (MasqueTlsDialer.TlsMode[]) orderedEdgeM.invoke(
                    null, sniEdge, MasqueTlsDialer.TlsMode.NO_SNI, true, null);
            for (MasqueTlsDialer.TlsMode mode : m) {
                check(mode != MasqueTlsDialer.TlsMode.NO_SNI,
                        "SNI-required edge " + sniEdge + " must never attempt NO_SNI");
            }
        }
        MasqueTlsDialer.TlsMode[] oobFirst = (MasqueTlsDialer.TlsMode[]) orderedEdgeM.invoke(
                null, "162.159.198.2", MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT, true, MasqueTlsDialer.TlsMode.NO_SNI);
        check(oobFirst[0] == MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT
                        && oobFirst[oobFirst.length - 1] == MasqueTlsDialer.TlsMode.NO_SNI,
                "When native OOB preferred and NO_SNI demoted, NATIVE_OOB_SPLIT leads and NO_SNI is last");

        Method phase1M = MasqueH2Engine.class.getDeclaredMethod("selectPhase1Edges", String[].class);
        phase1M.setAccessible(true);
        String[] p1 = (String[]) phase1M.invoke(null, (Object) MasqueTlsDialer.orderedEdges("", 0));
        checkEq(2, p1.length, "Phase 1 parallel race must be capped to 2 edges");
        check("2606:4700:103::".equals(p1[1]), "Phase 1 second edge should prefer native IPv6 2606:4700:103::");

        Method tcpErrM = MasqueH2Engine.class.getDeclaredMethod("isTcpPhaseError", Throwable.class);
        tcpErrM.setAccessible(true);
        check(Boolean.TRUE.equals(tcpErrM.invoke(null, new IOException("phase=tcp edge=1.2.3.4:443"))),
                "isTcpPhaseError detects phase=tcp");
        check(Boolean.FALSE.equals(tcpErrM.invoke(null, new IOException("phase=tls edge=1.2.3.4:443"))),
                "isTcpPhaseError rejects phase=tls");

        // Verify reconnectStep NOT reset on OPEN/inject with rxBytes == 0, incremented on rxBytes == 0 close,
        // benign close ignored, BG step>=2 >= 30s, and reset when rxBytes > 0!
        runningF.setBoolean(eng, true);
        onlineF.setBoolean(eng, true);
        fgF.setBoolean(eng, true);
        stepF.setInt(eng, 1);
        failMsF.setLong(eng, 12_345L);
        nextMsF.setLong(eng, 99_999L);

        try (MockH2Tunnel t0 = new MockH2Tunnel();
             MockH2Tunnel t1 = new MockH2Tunnel()) {
            MasqueH2Carrier cZero = MasqueH2Carrier.openLoopbackForTest(
                    t0.clientSocket, MasqueH2Engine.getPacketHandler());
            MasqueH2Engine.injectCarrierForTest(0, cZero);
            checkEq(1, stepF.getInt(eng), "Installing carrier with rxBytes==0 must NOT reset reconnectStep");
            checkEq(12_345L, failMsF.getLong(eng), "Installing carrier with rxBytes==0 must NOT clear lastCarrierFailMs");
            checkEq(99_999L, nextMsF.getLong(eng), "Installing carrier with rxBytes==0 must NOT clear nextReconnectAtMs");

            // Benign close ("replaced") must NOT increment reconnectStep.
            MasqueH2Engine.getPacketHandler().onCarrierClosed(cZero, "replaced");
            checkEq(1, stepF.getInt(eng), "Benign close 'replaced' must NOT increment reconnectStep");

            // Non-benign rxBytes==0 close increments reconnectStep and sets backoff + rotates away from NO_SNI.
            Method monoNowM = MasqueH2Carrier.class.getDeclaredMethod("monotonicMs");
            monoNowM.setAccessible(true);
            slot0F.set(eng, cZero);
            lastModeF.set(eng, cZero.getTlsMode()); // PLAIN
            MasqueH2Engine.getPacketHandler().onCarrierClosed(cZero, "h2-zero-rx-blackhole");
            checkEq(2, stepF.getInt(eng), "rxBytes==0 close must increment reconnectStep from 1 to 2");
            long now = (Long) monoNowM.invoke(null);
            check(nextMsF.getLong(eng) >= now + 3_000L,
                    "Step 1 FG backoff must schedule >= 4s (got delta=" + (nextMsF.getLong(eng) - now) + ")");
            check(lastModeF.get(eng) != cZero.getTlsMode(),
                    "rxBytes==0 close must rotate lastWorkingTlsMode away from failed mode");

            // Background step >= 2 backs off >= 30s (capped at 60s).
            fgF.setBoolean(eng, false);
            slot0F.set(eng, cZero);
            MasqueH2Engine.getPacketHandler().onCarrierClosed(cZero, "h2-zero-rx-blackhole");
            long bgDelta = nextMsF.getLong(eng) - (Long) monoNowM.invoke(null);
            check(bgDelta >= 29_000L && bgDelta <= 60_500L,
                    "BG step>=2 backoff must be 30s..60s, got " + bgDelta + "ms");

            // Carrier with rxBytes > 0 resets reconnectStep, lastCarrierFailMs, nextReconnectAtMs via verify helper.
            fgF.setBoolean(eng, true);
            MasqueH2Carrier cHealthy = MasqueH2Carrier.openLoopbackForTest(
                    t1.clientSocket, MasqueH2Engine.getPacketHandler());
            Field rxBytesF = MasqueH2Carrier.class.getDeclaredField("rxBytes");
            rxBytesF.setAccessible(true);
            ((java.util.concurrent.atomic.AtomicLong) rxBytesF.get(cHealthy)).set(128L);
            slot0F.set(eng, cHealthy);
            Method verifyM = MasqueH2Engine.class.getDeclaredMethod("markCarrierHealthyIfVerified", MasqueH2Carrier.class);
            verifyM.setAccessible(true);
            verifyM.invoke(eng, cHealthy);
            checkEq(0, stepF.getInt(eng), "rxBytes > 0 verified carrier must reset reconnectStep to 0");
            checkEq(0L, failMsF.getLong(eng), "rxBytes > 0 verified carrier must reset lastCarrierFailMs to 0");
            checkEq(0L, nextMsF.getLong(eng), "rxBytes > 0 verified carrier must reset nextReconnectAtMs to 0");
            check(cHealthy.getEdgeIp().equals(lastEdgeF.get(eng)),
                    "rxBytes > 0 verified carrier must commit lastWorkingEdgeIp");
            cZero.close("cleanup");
            cHealthy.close("cleanup");
        } finally {
            MasqueH2Engine.resetStateForTest();
        }
    }

    private static void testCg53MasqueUdpSessionIpv6Mappings() throws Exception {
        // 149.154.167.220 (shared DC2/DC4 /apiws) -> 2001:67c:4e8:f004::9
        assertIpv4MapsToIpv6("149.154.167.220", "2001:67c:4e8:f004::9");

        // Reverse IPv6 -> IPv4: ::9, ::b, ::0b, ::e, and ipv6[8..13] != 0 guard.
        byte[] apiMapped = MasqueUdpSession.mapIpv6TelegramDcToIpv4(
                MasqueIdentityStore.parseIpv6Bytes("2001:67c:4e8:f004::9"));
        check(apiMapped != null && Arrays.equals(apiMapped,
                        new byte[]{(byte) 149, (byte) 154, (byte) 167, (byte) 220}),
                "2001:67c:4e8:f004::9 (byte[]) must map to 149.154.167.220");
        byte[] apiMappedStr = MasqueUdpSession.mapIpv6TelegramDcToIpv4("2001:67c:4e8:f004::09");
        check(apiMappedStr != null && Arrays.equals(apiMappedStr,
                        new byte[]{(byte) 149, (byte) 154, (byte) 167, (byte) 220}),
                "2001:67c:4e8:f004::09 (String) must map to 149.154.167.220");

        byte[] dc2MediaShort = MasqueUdpSession.mapIpv6TelegramDcToIpv4("2001:67c:4e8:f002::0b");
        check(dc2MediaShort != null && Arrays.equals(dc2MediaShort,
                        new byte[]{(byte) 149, (byte) 154, (byte) 167, (byte) 222}),
                "2001:67c:4e8:f002::0b must map to DC2 media 149.154.167.222");
        byte[] dc1MediaE = MasqueUdpSession.mapIpv6TelegramDcToIpv4(
                MasqueIdentityStore.parseIpv6Bytes("2001:b28:f23d:f001::e"));
        check(dc1MediaE != null && Arrays.equals(dc1MediaE,
                        new byte[]{(byte) 149, (byte) 154, (byte) 175, 54}),
                "2001:b28:f23d:f001::e must map to DC1 media 149.154.175.54");

        // Non-zero middle bytes ipv6[8..13] != 0 must NOT match ::b / ::e / ::9!
        byte[] nonZeroMidB = MasqueUdpSession.mapIpv6TelegramDcToIpv4(
                MasqueIdentityStore.parseIpv6Bytes("2001:67c:4e8:f002:1::b"));
        check(nonZeroMidB != null && Arrays.equals(nonZeroMidB,
                        new byte[]{(byte) 149, (byte) 154, (byte) 167, 51}),
                "2001:67c:4e8:f002:1::b (ipv6[8..13]!=0) must map to DC2 main .51, NOT media .222");
        byte[] nonZeroMidE = MasqueUdpSession.mapIpv6TelegramDcToIpv4(
                MasqueIdentityStore.parseIpv6Bytes("2001:b28:f23d:f001:0:1::e"));
        check(nonZeroMidE != null && Arrays.equals(nonZeroMidE,
                        new byte[]{(byte) 149, (byte) 154, (byte) 175, 50}),
                "2001:b28:f23d:f001:0:1::e (ipv6[8..13]!=0) must map to DC1 main .50, NOT media .54");
        byte[] nonZeroMidApi = MasqueUdpSession.mapIpv6TelegramDcToIpv4(
                MasqueIdentityStore.parseIpv6Bytes("2001:67c:4e8:f004:1::9"));
        check(nonZeroMidApi != null && Arrays.equals(nonZeroMidApi,
                        new byte[]{(byte) 149, (byte) 154, (byte) 167, 91}),
                "2001:67c:4e8:f004:1::9 (ipv6[8..13]!=0) must map to DC4 main .91, NOT API .220");

        // Verify verified WSS/HTTPS IPv6 mappings in STATIC_TG_DOMAINS_V6 (matching ColgramTelegramWsBridge).
        byte[] tunV6 = MasqueIdentityStore.parseIpv6Bytes("2606:4700:110:8a36::2");
        String[][] expected = {
                {"pluto.web.telegram.org", "2001:b28:f23d:8005:7:0:109:337"},
                {"kws1.web.telegram.org", "2001:b28:f23d:8005:7:0:109:337"},
                {"zws1.web.telegram.org", "2001:b28:f23d:8005:7:0:109:337"},
                {"pluto-1.web.telegram.org", "2001:b28:f23d:8005:7:0:109:337"},
                {"kws1-1.web.telegram.org", "2001:b28:f23d:8005:7:0:109:337"},
                {"venus.web.telegram.org", "2001:67c:4e8:f004::9"},
                {"kws2.web.telegram.org", "2001:67c:4e8:f004::9"},
                {"zws2.web.telegram.org", "2001:67c:4e8:f004::9"},
                {"venus-1.web.telegram.org", "2001:67c:4e8:f004::9"},
                {"kws2-1.web.telegram.org", "2001:67c:4e8:f004::9"},
                {"aurora.web.telegram.org", "2001:b28:f23d:8005:7:0:109:337"},
                {"kws3.web.telegram.org", "2001:b28:f23d:8005:7:0:109:337"},
                {"zws3.web.telegram.org", "2001:b28:f23d:8005:7:0:109:337"},
                {"aurora-1.web.telegram.org", "2001:b28:f23d:8005:7:0:109:337"},
                {"kws3-1.web.telegram.org", "2001:b28:f23d:8005:7:0:109:337"},
                {"vesta.web.telegram.org", "2001:67c:4e8:f004::9"},
                {"kws4.web.telegram.org", "2001:67c:4e8:f004::9"},
                {"zws4.web.telegram.org", "2001:67c:4e8:f004::9"},
                {"vesta-1.web.telegram.org", "2001:67c:4e8:f004::9"},
                {"kws4-1.web.telegram.org", "2001:67c:4e8:f004::9"},
                {"flora.web.telegram.org", "2001:b28:f23f:9::852:437"},
                {"kws5.web.telegram.org", "2001:b28:f23f:9::852:437"},
                {"zws5.web.telegram.org", "2001:b28:f23f:9::852:437"},
                {"flora-1.web.telegram.org", "2001:b28:f23f:9::852:437"},
                {"kws5-1.web.telegram.org", "2001:b28:f23f:9::852:437"},
                {"api.telegram.org", "2001:67c:4e8:f004::9"},
                {"web.telegram.org", "2001:67c:4e8:f004::9"}
        };
        for (String[] pair : expected) {
            byte[] got = MasqueUdpSession.resolveIp(pair[0], 500L, null, 0xAC100002, tunV6);
            byte[] exp = MasqueIdentityStore.parseIpv6Bytes(pair[1]);
            check(got != null && Arrays.equals(got, exp),
                    "resolveIp(" + pair[0] + ") expected " + pair[1]
                            + " got " + (got == null ? "null" : formatIpv6(got)));
        }
    }

    private static void assertIpv4MapsToIpv6(String ipv4Str, String expectedIpv6Str) throws Exception {
        byte[] v4 = InetAddress.getByName(ipv4Str).getAddress();
        byte[] got = MasqueUdpSession.mapTelegramIpv4ToIpv6(v4);
        byte[] expected = MasqueIdentityStore.parseIpv6Bytes(expectedIpv6Str);
        check(got != null && Arrays.equals(got, expected),
                "mapTelegramIpv4ToIpv6(" + ipv4Str + ") expected " + expectedIpv6Str
                        + " got " + (got == null ? "null" : formatIpv6(got)));
    }

    private static void socks5EchoRoundTrip(int port, byte[] addrField, int dstPort, String msg)
            throws IOException {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setTcpNoDelay(true);
            s.setSoTimeout(4_000);
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();

            out.write(new byte[]{5, 1, 0});
            out.flush();
            byte[] auth = readFully(in, 2);
            check(auth[0] == 5 && auth[1] == 0, "SOCKS5 greeting OK for " + msg);

            ByteArrayOutputStream req = new ByteArrayOutputStream(32);
            req.write(new byte[]{5, 1, 0});
            req.write(addrField);
            req.write((dstPort >>> 8) & 0xFF);
            req.write(dstPort & 0xFF);
            out.write(req.toByteArray());
            out.flush();

            byte[] rep = readFully(in, 10);
            check(rep[0] == 5 && rep[1] == 0, "SOCKS5 CONNECT OK for " + msg + " rep=" + (rep[1] & 0xFF));

            byte[] payload = msg.getBytes(StandardCharsets.US_ASCII);
            out.write(payload);
            out.flush();
            byte[] echoed = readFully(in, payload.length);
            check(msg.equals(new String(echoed, StandardCharsets.US_ASCII)),
                    "SOCKS5 TCP echo matched for " + msg);
        }
    }

    private static void assertHonestStatus(String status, String ctx) {
        check(status != null && !status.trim().isEmpty(), ctx + " status must be non-empty");
        check(!status.contains("\u0440\u0435\u0437\u0435\u0440\u0432\u043d\u044b\u0439 \u043c\u0430\u0440\u0448\u0440\u0443\u0442"),
                ctx + " status must NEVER contain '\u0440\u0435\u0437\u0435\u0440\u0432\u043d\u044b\u0439 \u043c\u0430\u0440\u0448\u0440\u0443\u0442': " + status);
        check(!status.contains("\u041f\u043e\u0434\u0431\u0438\u0440\u0430\u0435\u043c"),
                ctx + " status must NEVER contain '\u041f\u043e\u0434\u0431\u0438\u0440\u0430\u0435\u043c': " + status);
    }

    private static void setState(MasqueH2Engine.State st) throws Exception {
        Field f = MasqueH2Engine.class.getDeclaredField("state");
        f.setAccessible(true);
        f.set(MasqueH2Engine.getInstance(), st);
    }

    private static int indexOf(String[] arr, String target) {
        for (int i = 0; i < arr.length; i++) {
            if (target.equals(arr[i])) return i;
        }
        return -1;
    }

    private interface Cond { boolean get(); }

    private static void waitFor(Cond c, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!c.get() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L);
        }
    }

    private static byte[] readFully(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) throw new EOFException("eof");
            off += n;
        }
        return buf;
    }

    /** Minimal loopback HTTP/2 cf-connect-ip server replying to TCP SYN/data/FIN, DNS A, and UDP echo. */
    private static final class MockH2Tunnel implements AutoCloseable {
        final ServerSocket serverSocket;
        final Socket clientSocket;
        final Thread serverThread;
        final AtomicInteger dnsQueries = new AtomicInteger(0);
        final AtomicInteger aaaaDnsQueries = new AtomicInteger(0);
        final AtomicInteger udpEchoCount = new AtomicInteger(0);
        final AtomicInteger tcpDataFrames = new AtomicInteger(0);
        final AtomicInteger v6FinCount = new AtomicInteger(0);
        final AtomicInteger badV6ChecksumCount = new AtomicInteger(0);
        volatile String lastTcpDstIp = "";
        volatile String lastTcpV6DstIp = "";
        volatile String lastTcpV6SrcIp = "";
        volatile int lastV6SynMss = 0;
        volatile boolean closed;
        private long serverSeq = 1_000L;
        private Socket accepted;

        MockH2Tunnel() throws IOException {
            this.serverSocket = new ServerSocket();
            this.serverSocket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            this.clientSocket = new Socket();
            this.clientSocket.setTcpNoDelay(true);
            this.serverThread = new Thread(this::serve, "mock-h2-srv");
            this.serverThread.setDaemon(true);
            this.serverThread.start();
            this.clientSocket.connect(
                    new InetSocketAddress(InetAddress.getByName("127.0.0.1"), serverSocket.getLocalPort()),
                    2_000);
        }

        boolean isClosed() {
            return closed;
        }

        private void serve() {
            try (Socket s = serverSocket.accept()) {
                this.accepted = s;
                s.setTcpNoDelay(true);
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();

                // Read H2 preface (24B)
                readFully(in, 24);
                // Send peer SETTINGS + Stream 1 :status 200 (HPACK static index 8 -> 0x88)
                writeFrame(out, 0x4, 0x0, 0, new byte[0]);
                writeFrame(out, 0x1, 0x4, 1, new byte[]{(byte) 0x88});
                out.flush();

                byte[] hdr = new byte[9];
                while (!closed) {
                    int n = readHeaderOrEof(in, hdr);
                    if (n < 0) break;
                    int len = ((hdr[0] & 0xFF) << 16) | ((hdr[1] & 0xFF) << 8) | (hdr[2] & 0xFF);
                    int type = hdr[3] & 0xFF;
                    int flags = hdr[4] & 0xFF;
                    int sid = ((hdr[5] & 0x7F) << 24) | ((hdr[6] & 0xFF) << 16)
                            | ((hdr[7] & 0xFF) << 8) | (hdr[8] & 0xFF);
                    byte[] payload = len > 0 ? readFully(in, len) : new byte[0];

                    if (type == 0x6 && (flags & 0x01) == 0 && len == 8) {
                        writeFrame(out, 0x6, 0x01, 0, payload);
                        out.flush();
                    } else if (type == 0x0 && sid == 1 && len > 0) {
                        handleCapsules(out, payload);
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                closed = true;
            }
        }

        private void handleCapsules(OutputStream out, byte[] buf) throws IOException {
            int pos = 0;
            while (pos < buf.length) {
                int[] capType = readVarint(buf, pos);
                pos = capType[1];
                int[] capLen = readVarint(buf, pos);
                pos = capLen[1];
                if (pos + capLen[0] > buf.length) break;
                if (capType[0] == 0 && capLen[0] >= 20) {
                    handleIpPacket(out, buf, pos, capLen[0]);
                }
                pos += capLen[0];
            }
        }

        private void handleIpPacket(OutputStream out, byte[] pkt, int off, int len) throws IOException {
            int ver = (pkt[off] >>> 4) & 0x0F;
            if (ver == 6) {
                if (len < 60) return;
                int nextHdr = pkt[off + 6] & 0xFF;
                if (nextHdr != 6) return;
                byte[] srcIp = Arrays.copyOfRange(pkt, off + 8, off + 24);
                byte[] dstIp = Arrays.copyOfRange(pkt, off + 24, off + 40);
                int tOff = off + 40;
                int tcpLen = len - 40;
                if (pseudoCsumV6(srcIp, dstIp, 6, pkt, tOff, tcpLen) != 0) {
                    badV6ChecksumCount.incrementAndGet();
                    return;
                }
                int srcPort = u16(pkt, tOff);
                int dstPort = u16(pkt, tOff + 2);
                long seq = u32(pkt, tOff + 4);
                int dataOff = ((pkt[tOff + 12] >>> 4) & 0x0F) * 4;
                int flags = pkt[tOff + 13] & 0xFF;
                int payOff = tOff + dataOff;
                int payLen = (off + len) - payOff;
                if ((flags & 0x02) != 0 && (flags & 0x10) == 0) {
                    lastTcpV6SrcIp = formatIpv6(srcIp);
                    lastTcpV6DstIp = formatIpv6(dstIp);
                    if (dataOff >= 24 && (pkt[tOff + 20] & 0xFF) == 2 && (pkt[tOff + 21] & 0xFF) == 4) {
                        lastV6SynMss = u16(pkt, tOff + 22);
                    }
                    byte[] synAck = buildIpv6Tcp(dstIp, srcIp, dstPort, srcPort,
                            serverSeq, (seq + 1L) & 0xFFFFFFFFL, 0x12, new byte[0]);
                    serverSeq = (serverSeq + 1L) & 0xFFFFFFFFL;
                    sendCapsule(out, synAck);
                } else if (payLen > 0) {
                    tcpDataFrames.incrementAndGet();
                    byte[] data = Arrays.copyOfRange(pkt, payOff, payOff + payLen);
                    byte[] echo = buildIpv6Tcp(dstIp, srcIp, dstPort, srcPort,
                            serverSeq, (seq + payLen) & 0xFFFFFFFFL, 0x18, data);
                    serverSeq = (serverSeq + payLen) & 0xFFFFFFFFL;
                    sendCapsule(out, echo);
                } else if ((flags & 0x01) != 0) {
                    v6FinCount.incrementAndGet();
                    byte[] finAck = buildIpv6Tcp(dstIp, srcIp, dstPort, srcPort,
                            serverSeq, (seq + 1L) & 0xFFFFFFFFL, 0x11, new byte[0]);
                    serverSeq = (serverSeq + 1L) & 0xFFFFFFFFL;
                    sendCapsule(out, finAck);
                }
                return;
            }

            int ihl = (pkt[off] & 0x0F) * 4;
            int proto = pkt[off + 9] & 0xFF;
            byte[] srcIp = Arrays.copyOfRange(pkt, off + 12, off + 16);
            byte[] dstIp = Arrays.copyOfRange(pkt, off + 16, off + 20);

            if (proto == 17 && len >= ihl + 8) {
                int srcPort = u16(pkt, off + ihl);
                int dstPort = u16(pkt, off + ihl + 2);
                byte[] udpPay = Arrays.copyOfRange(pkt, off + ihl + 8, off + len);
                if (dstPort == 53 && udpPay.length >= 12) {
                    int qType = readDnsQType(udpPay);
                    byte[] resp;
                    if (qType == 28) {
                        aaaaDnsQueries.incrementAndGet();
                        resp = buildDnsAaaaResponse(udpPay,
                                MasqueIdentityStore.parseIpv6Bytes("2001:67c:4e8:f004::9"));
                    } else {
                        dnsQueries.incrementAndGet();
                        resp = buildDnsAResponse(udpPay, new byte[]{(byte) 149, (byte) 154, (byte) 167, 91});
                    }
                    byte[] ip = buildIpv4Udp(dstIp, srcIp, dstPort, srcPort, resp);
                    sendCapsule(out, ip);
                } else {
                    udpEchoCount.incrementAndGet();
                    byte[] ip = buildIpv4Udp(dstIp, srcIp, dstPort, srcPort, udpPay);
                    sendCapsule(out, ip);
                }
            } else if (proto == 6 && len >= ihl + 20) {
                int tOff = off + ihl;
                int srcPort = u16(pkt, tOff);
                int dstPort = u16(pkt, tOff + 2);
                long seq = u32(pkt, tOff + 4);
                int dataOff = ((pkt[tOff + 12] >>> 4) & 0x0F) * 4;
                int flags = pkt[tOff + 13] & 0xFF;
                int payOff = tOff + dataOff;
                int payLen = (off + len) - payOff;
                if ((flags & 0x02) != 0 && (flags & 0x10) == 0) {
                    lastTcpDstIp = (dstIp[0] & 0xFF) + "." + (dstIp[1] & 0xFF) + "."
                            + (dstIp[2] & 0xFF) + "." + (dstIp[3] & 0xFF);
                    byte[] synAck = buildIpv4Tcp(dstIp, srcIp, dstPort, srcPort,
                            serverSeq, (seq + 1L) & 0xFFFFFFFFL, 0x12, new byte[0]);
                    serverSeq = (serverSeq + 1L) & 0xFFFFFFFFL;
                    sendCapsule(out, synAck);
                } else if (payLen > 0) {
                    tcpDataFrames.incrementAndGet();
                    byte[] data = Arrays.copyOfRange(pkt, payOff, payOff + payLen);
                    byte[] echo = buildIpv4Tcp(dstIp, srcIp, dstPort, srcPort,
                            serverSeq, (seq + payLen) & 0xFFFFFFFFL, 0x18, data);
                    serverSeq = (serverSeq + payLen) & 0xFFFFFFFFL;
                    sendCapsule(out, echo);
                } else if ((flags & 0x01) != 0) {
                    byte[] finAck = buildIpv4Tcp(dstIp, srcIp, dstPort, srcPort,
                            serverSeq, (seq + 1L) & 0xFFFFFFFFL, 0x11, new byte[0]);
                    serverSeq = (serverSeq + 1L) & 0xFFFFFFFFL;
                    sendCapsule(out, finAck);
                }
            }
        }

        private void sendCapsule(OutputStream out, byte[] ipPkt) throws IOException {
            ByteArrayOutputStream cap = new ByteArrayOutputStream(ipPkt.length + 4);
            cap.write(0x00);
            writeVarint(cap, ipPkt.length);
            cap.write(ipPkt);
            byte[] cb = cap.toByteArray();
            synchronized (this) {
                writeFrame(out, 0x0, 0x0, 1, cb);
                out.flush();
            }
        }

        @Override
        public void close() {
            closed = true;
            try { clientSocket.close(); } catch (Throwable ignored) {}
            try { if (accepted != null) accepted.close(); } catch (Throwable ignored) {}
            try { serverSocket.close(); } catch (Throwable ignored) {}
        }
    }

    private static int readHeaderOrEof(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) return -1;
            off += n;
        }
        return off;
    }

    private static void writeFrame(OutputStream out, int type, int flags, int sid, byte[] pay)
            throws IOException {
        byte[] h = new byte[9];
        int len = pay.length;
        h[0] = (byte) ((len >>> 16) & 0xFF);
        h[1] = (byte) ((len >>> 8) & 0xFF);
        h[2] = (byte) (len & 0xFF);
        h[3] = (byte) type;
        h[4] = (byte) flags;
        h[5] = (byte) ((sid >>> 24) & 0x7F);
        h[6] = (byte) ((sid >>> 16) & 0xFF);
        h[7] = (byte) ((sid >>> 8) & 0xFF);
        h[8] = (byte) (sid & 0xFF);
        out.write(h);
        if (len > 0) out.write(pay);
    }

    private static void writeVarint(OutputStream out, int v) throws IOException {
        if (v < 64) {
            out.write(v);
        } else {
            out.write(0x40 | ((v >>> 8) & 0x3F));
            out.write(v & 0xFF);
        }
    }

    private static int[] readVarint(byte[] b, int pos) {
        int first = b[pos] & 0xFF;
        int prefix = first >>> 6;
        if (prefix == 0) return new int[]{first & 0x3F, pos + 1};
        if (prefix == 1) return new int[]{((first & 0x3F) << 8) | (b[pos + 1] & 0xFF), pos + 2};
        int val = ((first & 0x3F) << 24) | ((b[pos + 1] & 0xFF) << 16)
                | ((b[pos + 2] & 0xFF) << 8) | (b[pos + 3] & 0xFF);
        return new int[]{val, pos + 4};
    }

    private static int readDnsQType(byte[] query) {
        int qEnd = 12;
        while (qEnd < query.length && query[qEnd] != 0) {
            qEnd += 1 + (query[qEnd] & 0xFF);
        }
        if (qEnd + 3 > query.length) return 1;
        return ((query[qEnd + 1] & 0xFF) << 8) | (query[qEnd + 2] & 0xFF);
    }

    private static byte[] buildDnsAaaaResponse(byte[] query, byte[] ipv6) {
        int qEnd = 12;
        while (qEnd < query.length && query[qEnd] != 0) {
            qEnd += 1 + (query[qEnd] & 0xFF);
        }
        qEnd = Math.min(query.length, qEnd + 5);
        ByteArrayOutputStream r = new ByteArrayOutputStream(qEnd + 28);
        r.write(query[0]); r.write(query[1]); // TXID
        r.write(0x81); r.write(0x80);         // QR=1, RD=1, RA=1
        r.write(0x00); r.write(0x01);         // QDCOUNT=1
        r.write(0x00); r.write(0x01);         // ANCOUNT=1
        r.write(0x00); r.write(0x00);         // NSCOUNT=0
        r.write(0x00); r.write(0x00);         // ARCOUNT=0
        r.write(query, 12, qEnd - 12);        // Question
        r.write(0xC0); r.write(0x0C);         // Name ptr -> offset 12
        r.write(0x00); r.write(0x1C);         // TYPE=AAAA (28)
        r.write(0x00); r.write(0x01);         // CLASS=IN
        r.write(0x00); r.write(0x00); r.write(0x01); r.write(0x2C); // TTL=300
        r.write(0x00); r.write(0x10);         // RDLENGTH=16
        r.write(ipv6, 0, 16);
        return r.toByteArray();
    }

    private static byte[] buildIpv6Tcp(byte[] srcIp, byte[] dstIp, int srcPort, int dstPort,
                                       long seq, long ack, int flags, byte[] pay) {
        int tcpLen = 20 + pay.length;
        int total = 40 + tcpLen;
        byte[] pkt = new byte[total];
        pkt[0] = 0x60;
        pkt[4] = (byte) (tcpLen >>> 8); pkt[5] = (byte) tcpLen;
        pkt[6] = 6;
        pkt[7] = 64;
        System.arraycopy(srcIp, 0, pkt, 8, 16);
        System.arraycopy(dstIp, 0, pkt, 24, 16);

        int t = 40;
        pkt[t] = (byte) (srcPort >>> 8); pkt[t + 1] = (byte) srcPort;
        pkt[t + 2] = (byte) (dstPort >>> 8); pkt[t + 3] = (byte) dstPort;
        put32(pkt, t + 4, seq);
        put32(pkt, t + 8, ack);
        pkt[t + 12] = 0x50;
        pkt[t + 13] = (byte) flags;
        pkt[t + 14] = (byte) 0xFF; pkt[t + 15] = (byte) 0xFF;
        if (pay.length > 0) System.arraycopy(pay, 0, pkt, t + 20, pay.length);
        int tSum = pseudoCsumV6(srcIp, dstIp, 6, pkt, t, tcpLen);
        pkt[t + 16] = (byte) (tSum >>> 8); pkt[t + 17] = (byte) tSum;
        return pkt;
    }

    private static int pseudoCsumV6(byte[] src, byte[] dst, int proto, byte[] buf, int off, int len) {
        long sum = 0L;
        for (int i = 0; i < 16; i += 2) {
            sum += ((src[i] & 0xFF) << 8) | (src[i + 1] & 0xFF);
        }
        for (int i = 0; i < 16; i += 2) {
            sum += ((dst[i] & 0xFF) << 8) | (dst[i + 1] & 0xFF);
        }
        sum += proto & 0xFF;
        sum += (len >>> 16) & 0xFFFF;
        sum += len & 0xFFFF;
        for (int i = 0; i + 1 < len; i += 2) {
            sum += ((buf[off + i] & 0xFF) << 8) | (buf[off + i + 1] & 0xFF);
        }
        if ((len & 1) != 0) sum += (buf[off + len - 1] & 0xFF) << 8;
        while ((sum >>> 16) != 0L) sum = (sum & 0xFFFFL) + (sum >>> 16);
        return (int) (~sum & 0xFFFFL);
    }

    private static String formatIpv6(byte[] ip) {
        int[] g = new int[8];
        for (int i = 0; i < 8; i++) {
            g[i] = ((ip[i * 2] & 0xFF) << 8) | (ip[i * 2 + 1] & 0xFF);
        }
        int bestStart = -1;
        int bestLen = 0;
        for (int i = 0; i < 8; ) {
            if (g[i] != 0) { i++; continue; }
            int j = i;
            while (j < 8 && g[j] == 0) j++;
            if (j - i >= 2 && (j - i) > bestLen) {
                bestStart = i;
                bestLen = j - i;
            }
            i = j;
        }
        StringBuilder sb = new StringBuilder(39);
        for (int i = 0; i < 8; ) {
            if (i == bestStart) {
                sb.append("::");
                i += bestLen;
                continue;
            }
            if (i > 0 && (bestStart < 0 || i != bestStart + bestLen)) sb.append(':');
            sb.append(Integer.toHexString(g[i]));
            i++;
        }
        return sb.toString();
    }

    private static byte[] buildDnsAResponse(byte[] query, byte[] ipv4) {
        int qEnd = 12;
        while (qEnd < query.length && query[qEnd] != 0) {
            qEnd += 1 + (query[qEnd] & 0xFF);
        }
        qEnd = Math.min(query.length, qEnd + 5); // zero + QTYPE(2) + QCLASS(2)
        ByteArrayOutputStream r = new ByteArrayOutputStream(qEnd + 16);
        r.write(query[0]); r.write(query[1]); // TXID
        r.write(0x81); r.write(0x80);         // QR=1, RD=1, RA=1
        r.write(0x00); r.write(0x01);         // QDCOUNT=1
        r.write(0x00); r.write(0x01);         // ANCOUNT=1
        r.write(0x00); r.write(0x00);         // NSCOUNT=0
        r.write(0x00); r.write(0x00);         // ARCOUNT=0
        r.write(query, 12, qEnd - 12);        // Question
        r.write(0xC0); r.write(0x0C);         // Name ptr -> offset 12
        r.write(0x00); r.write(0x01);         // TYPE=A
        r.write(0x00); r.write(0x01);         // CLASS=IN
        r.write(0x00); r.write(0x00); r.write(0x01); r.write(0x2C); // TTL=300
        r.write(0x00); r.write(0x04);         // RDLENGTH=4
        r.write(ipv4, 0, 4);
        return r.toByteArray();
    }

    private static byte[] buildIpv4Tcp(byte[] srcIp, byte[] dstIp, int srcPort, int dstPort,
                                       long seq, long ack, int flags, byte[] pay) {
        int tcpLen = 20 + pay.length;
        int total = 20 + tcpLen;
        byte[] pkt = new byte[total];
        pkt[0] = 0x45;
        pkt[2] = (byte) (total >>> 8); pkt[3] = (byte) total;
        pkt[6] = 0x40; pkt[8] = 64; pkt[9] = 6;
        System.arraycopy(srcIp, 0, pkt, 12, 4);
        System.arraycopy(dstIp, 0, pkt, 16, 4);
        int ipSum = csum(pkt, 0, 20);
        pkt[10] = (byte) (ipSum >>> 8); pkt[11] = (byte) ipSum;

        pkt[20] = (byte) (srcPort >>> 8); pkt[21] = (byte) srcPort;
        pkt[22] = (byte) (dstPort >>> 8); pkt[23] = (byte) dstPort;
        put32(pkt, 24, seq);
        put32(pkt, 28, ack);
        pkt[32] = 0x50; // dataOff = 5 (20B)
        pkt[33] = (byte) flags;
        pkt[34] = (byte) 0xFF; pkt[35] = (byte) 0xFF;
        if (pay.length > 0) System.arraycopy(pay, 0, pkt, 40, pay.length);
        int tSum = pseudoCsum(srcIp, dstIp, 6, pkt, 20, tcpLen);
        pkt[36] = (byte) (tSum >>> 8); pkt[37] = (byte) tSum;
        return pkt;
    }

    private static byte[] buildIpv4Udp(byte[] srcIp, byte[] dstIp, int srcPort, int dstPort, byte[] pay) {
        int udpLen = 8 + pay.length;
        int total = 20 + udpLen;
        byte[] pkt = new byte[total];
        pkt[0] = 0x45;
        pkt[2] = (byte) (total >>> 8); pkt[3] = (byte) total;
        pkt[6] = 0x40; pkt[8] = 64; pkt[9] = 17;
        System.arraycopy(srcIp, 0, pkt, 12, 4);
        System.arraycopy(dstIp, 0, pkt, 16, 4);
        int ipSum = csum(pkt, 0, 20);
        pkt[10] = (byte) (ipSum >>> 8); pkt[11] = (byte) ipSum;

        pkt[20] = (byte) (srcPort >>> 8); pkt[21] = (byte) srcPort;
        pkt[22] = (byte) (dstPort >>> 8); pkt[23] = (byte) dstPort;
        pkt[24] = (byte) (udpLen >>> 8); pkt[25] = (byte) udpLen;
        if (pay.length > 0) System.arraycopy(pay, 0, pkt, 28, pay.length);
        int uSum = pseudoCsum(srcIp, dstIp, 17, pkt, 20, udpLen);
        if (uSum == 0) uSum = 0xFFFF;
        pkt[26] = (byte) (uSum >>> 8); pkt[27] = (byte) uSum;
        return pkt;
    }

    private static int u16(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static long u32(byte[] b, int off) {
        return ((long) (b[off] & 0xFF) << 24) | ((long) (b[off + 1] & 0xFF) << 16)
                | ((long) (b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static void put32(byte[] b, int off, long v) {
        b[off] = (byte) ((v >>> 24) & 0xFF);
        b[off + 1] = (byte) ((v >>> 16) & 0xFF);
        b[off + 2] = (byte) ((v >>> 8) & 0xFF);
        b[off + 3] = (byte) (v & 0xFF);
    }

    private static int csum(byte[] buf, int off, int len) {
        long sum = 0L;
        for (int i = 0; i + 1 < len; i += 2) {
            sum += ((buf[off + i] & 0xFF) << 8) | (buf[off + i + 1] & 0xFF);
        }
        if ((len & 1) != 0) sum += (buf[off + len - 1] & 0xFF) << 8;
        while ((sum >>> 16) != 0L) sum = (sum & 0xFFFFL) + (sum >>> 16);
        return (int) (~sum & 0xFFFFL);
    }

    private static int pseudoCsum(byte[] src, byte[] dst, int proto, byte[] buf, int off, int len) {
        long sum = ((src[0] & 0xFF) << 8) | (src[1] & 0xFF);
        sum += ((src[2] & 0xFF) << 8) | (src[3] & 0xFF);
        sum += ((dst[0] & 0xFF) << 8) | (dst[1] & 0xFF);
        sum += ((dst[2] & 0xFF) << 8) | (dst[3] & 0xFF);
        sum += proto & 0xFF;
        sum += len & 0xFFFF;
        for (int i = 0; i + 1 < len; i += 2) {
            sum += ((buf[off + i] & 0xFF) << 8) | (buf[off + i + 1] & 0xFF);
        }
        if ((len & 1) != 0) sum += (buf[off + len - 1] & 0xFF) << 8;
        while ((sum >>> 16) != 0L) sum = (sum & 0xFFFFL) + (sum >>> 16);
        return (int) (~sum & 0xFFFFL);
    }
}
