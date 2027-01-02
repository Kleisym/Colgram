package org.colgram.core;

import org.colgram.core.net.MasqueH2Carrier;
import org.colgram.core.net.MasqueH2Engine;
import org.colgram.core.net.MasqueTcpFlow;
import org.colgram.core.net.MasqueTlsDialer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

public final class ColgramCg88SeenAndHomeWifiBypassTest {

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static int[] getIntArrayField(Class<?> cls, String name) throws Exception {
        Field f = cls.getDeclaredField(name);
        f.setAccessible(true);
        return (int[]) f.get(null);
    }

    private static void testDpiBypassLaddersAndFailover() throws Exception {
        int[] wifi = getIntArrayField(ColgramDpiBypass.class, "WIFI_LADDER");
        check(wifi.length >= 6, "WIFI_LADDER length");
        check(wifi[0] == ColgramDpiBypass.STRATEGY_NATIVE_DISORDER_TLSREC, "WIFI_LADDER[0] must be DISORDER_TLSREC");
        check(wifi[1] == ColgramDpiBypass.STRATEGY_NATIVE_MULTI_SPLIT_TLSREC, "WIFI_LADDER[1] must be MULTI_SPLIT_TLSREC");
        check(wifi[2] == ColgramDpiBypass.STRATEGY_SPLIT_1, "WIFI_LADDER[2] must be SPLIT_1");
        check(wifi[3] == ColgramDpiBypass.STRATEGY_NATIVE_FAKE_TTL8_TLSREC, "WIFI_LADDER[3] must be FAKE_TTL8_TLSREC");
        check(wifi[wifi.length - 1] == ColgramDpiBypass.STRATEGY_PLAIN_TLS, "WIFI_LADDER last must be PLAIN_TLS");

        int[] ytWifi = getIntArrayField(ColgramDpiBypass.class, "YOUTUBE_STREAMING_WIFI_LADDER");
        check(ytWifi.length >= 6, "YOUTUBE_STREAMING_WIFI_LADDER length");
        check(ytWifi[0] == ColgramDpiBypass.STRATEGY_NATIVE_DISORDER_TLSREC, "YT_WIFI[0] must be DISORDER_TLSREC");
        check(ytWifi[1] == ColgramDpiBypass.STRATEGY_NATIVE_FAKE_TTL3_TLSREC, "YT_WIFI[1] must be FAKE_TTL3_TLSREC");
        check(ytWifi[2] == ColgramDpiBypass.STRATEGY_NATIVE_FAKE_TTL5_TLSREC, "YT_WIFI[2] must be FAKE_TTL5_TLSREC");

        int[] ytCell = getIntArrayField(ColgramDpiBypass.class, "YOUTUBE_STREAMING_LADDER");
        check(ytCell.length >= 6, "YOUTUBE_STREAMING_LADDER length");
        check(ytCell[0] == ColgramDpiBypass.STRATEGY_NATIVE_MULTI_SPLIT_TLSREC, "YT_CELL[0] must stay MULTI_SPLIT_TLSREC");
        check(ytCell[1] == ColgramDpiBypass.STRATEGY_NATIVE_FAKE_TTL3_TLSREC, "YT_CELL[1] must stay FAKE_TTL3_TLSREC");
        check(ytCell[2] == ColgramDpiBypass.STRATEGY_NATIVE_DISORDER_TLSREC, "YT_CELL[2] must stay DISORDER_TLSREC");

        ColgramDpiBypass.resetStrategyStateForTest(false, ColgramDpiBypass.STRATEGY_NATIVE_DISORDER_TLSREC);
        try {
            int[] wifiGv = ColgramDpiBypass.buildReplayPlan("googlevideo.com", false, true, 6);
            check(wifiGv[0] == ColgramDpiBypass.STRATEGY_NATIVE_DISORDER_TLSREC
                    && wifiGv[1] == ColgramDpiBypass.STRATEGY_NATIVE_FAKE_TTL3_TLSREC
                    && wifiGv[2] == ColgramDpiBypass.STRATEGY_NATIVE_FAKE_TTL5_TLSREC,
                    "Home Wi-Fi googlevideo plan starts with DISORDER, FAKE_TTL3, FAKE_TTL5");
            int[] cellGv = ColgramDpiBypass.buildReplayPlan("googlevideo.com", true, true, 6);
            check(cellGv[0] == ColgramDpiBypass.STRATEGY_NATIVE_MULTI_SPLIT_TLSREC
                    && cellGv[1] == ColgramDpiBypass.STRATEGY_NATIVE_FAKE_TTL3_TLSREC
                    && cellGv[2] == ColgramDpiBypass.STRATEGY_NATIVE_DISORDER_TLSREC,
                    "Cellular googlevideo plan preserves CG86 MULTI_SPLIT, FAKE_TTL3, DISORDER");
        } finally {
            ColgramDpiBypass.resetStrategyStateForTest(false, ColgramDpiBypass.STRATEGY_SPLIT_1);
        }

        check(ColgramDpiBypass.SYSTEM_WIDE_PER_HOST_DIAL_CAP >= 16,
                "SYSTEM_WIDE_PER_HOST_DIAL_CAP must be >= 16");

        ColgramDpiBypass.recordMasqueL3Failover("142.250.74.46", "rr1---sn.googlevideo.com");
        check(ColgramDpiBypass.shouldProactivelyRouteViaMasque("142.250.74.46", 443),
                "Exact video IP must be cached");
        check(!ColgramDpiBypass.shouldProactivelyRouteViaMasque("142.250.74.99", 443),
                "Video failover must NOT poison sibling /24 IP");

        ColgramDpiBypass.recordMasqueL3Failover("203.0.113.42");
        check(ColgramDpiBypass.shouldProactivelyRouteViaMasque("203.0.113.99", 443),
                "1-arg recordMasqueL3Failover must keep /24 behavior");
    }

    private static void testTlsDecoyPadding() {
        byte[] decoy = ColgramTlsMimic.buildFakeWhitelistedClientHello(900, 0);
        check(decoy != null && decoy.length >= 880 && decoy.length <= 1240,
                "Decoy ClientHello must be padded near 900B, got " + (decoy == null ? -1 : decoy.length));
        check((decoy[0] & 0xFF) == 0x16 && (decoy[1] & 0xFF) == 0x03, "Decoy TLS record header");
        int recLen = ((decoy[3] & 0xFF) << 8) | (decoy[4] & 0xFF);
        check(5 + recLen == decoy.length, "Decoy TLS record length mismatch");
        check((decoy[5] & 0xFF) == 0x01, "Decoy handshake type client_hello");
        int hsLen = ((decoy[6] & 0xFF) << 16) | ((decoy[7] & 0xFF) << 8) | (decoy[8] & 0xFF);
        check(4 + hsLen == recLen, "Decoy handshake length mismatch");
    }

    private static void testPopStallFeedback() {
        ColgramLocalDnsProxy.clearPopRttCacheForTest();
        ColgramLocalDnsProxy.recordPopRttForTest("142.250.74.11", 50);
        ColgramLocalDnsProxy.recordPopStallFeedback("142.250.74.10");
        int badIp = (142 << 24) | (250 << 16) | (74 << 8) | 10;
        int goodIp = (142 << 24) | (250 << 16) | (74 << 8) | 11;
        int badRank = ColgramLocalDnsProxy.getCachedReachabilityRankV4(badIp);
        int goodRank = ColgramLocalDnsProxy.getCachedReachabilityRankV4(goodIp);
        check(badRank >= 100_000, "Stalled POP rank must be >= 100000, got " + badRank);
        check(goodRank < badRank, "Clean 50ms POP must rank ahead of stalled POP");
    }

    private static void testWarpMtuPriorityAndBulk() {
        check(ColgramMasqueVpnService.computeV2TunMtu(false, false) == 1380, "IPv4 Wi-Fi MTU must be 1380");
        check(ColgramMasqueVpnService.computeV2TunMtu(true, false) == 1280, "Metered MTU must be 1280");
        check(ColgramMasqueVpnService.computeV2TunMtu(false, true) == 1280, "IPv6 MTU must be 1280");
        check("162.159.198.2|NO_SNI".equals(
                ColgramMasqueVpnService.v2EdgeModeKey("162.159.198.2", MasqueTlsDialer.TlsMode.NO_SNI)),
                "v2EdgeModeKey format");

        // Real IPv4 pure TCP ACK (ihl=20, dataOff=20, flags=0x10, total=40)
        byte[] v4Ack = new byte[40];
        v4Ack[0] = 0x45;
        v4Ack[2] = 0;
        v4Ack[3] = 40;
        v4Ack[9] = 6;
        v4Ack[20 + 12] = 0x50;
        v4Ack[20 + 13] = 0x10;
        check(ColgramMasqueVpnService.classifyTunPacketPriority(v4Ack, v4Ack.length)
                == MasqueH2Carrier.TX_PRIO_INTERACTIVE, "IPv4 pure TCP ACK -> INTERACTIVE");

        // Real IPv4 TCP SYN (flags=0x02)
        byte[] v4Syn = new byte[40];
        v4Syn[0] = 0x45;
        v4Syn[2] = 0;
        v4Syn[3] = 40;
        v4Syn[9] = 6;
        v4Syn[20 + 12] = 0x50;
        v4Syn[20 + 13] = 0x02;
        check(ColgramMasqueVpnService.classifyTunPacketPriority(v4Syn, v4Syn.length)
                == MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS, "IPv4 SYN -> CTRL");

        // Real IPv6 pure TCP ACK (hdr=40, dataOff=20, payloadLen=20, flags=0x10)
        byte[] v6Ack = new byte[60];
        v6Ack[0] = 0x60;
        v6Ack[4] = 0;
        v6Ack[5] = 20;
        v6Ack[6] = 6;
        v6Ack[40 + 12] = 0x50;
        v6Ack[40 + 13] = 0x10;
        check(ColgramMasqueVpnService.classifyTunPacketPriority(v6Ack, v6Ack.length)
                == MasqueH2Carrier.TX_PRIO_INTERACTIVE, "IPv6 pure TCP ACK -> INTERACTIVE");

        // Synthetic zero-header small IPv6 TCP packet must stay CTRL for backward compat
        byte[] v6TcpSmall = new byte[80];
        v6TcpSmall[0] = 0x60;
        v6TcpSmall[6] = 6;
        check(ColgramMasqueVpnService.classifyTunPacketPriority(v6TcpSmall, v6TcpSmall.length)
                == MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS, "Synthetic v6TcpSmall -> CTRL");

        // IPv4 UDP stays CTRL
        byte[] v4Udp = new byte[40];
        v4Udp[0] = 0x45;
        v4Udp[9] = 17;
        check(ColgramMasqueVpnService.classifyTunPacketPriority(v4Udp, v4Udp.length)
                == MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS, "IPv4 UDP -> CTRL");

        check(MasqueH2Engine.isBulkDestination(null, "rr1---sn-test.googlevideo.com", 443),
                "googlevideo.com must be bulk");
        check(!MasqueH2Engine.isBulkDestination(null, "api.telegram.org", 443),
                "api.telegram.org must NOT be bulk");
    }

    private static boolean hasTcpOption(byte[] pkt, int tcpOff, int targetKind, int targetLen) {
        int dataOff = ((pkt[tcpOff + 12] & 0xFF) >>> 4) * 4;
        int end = Math.min(pkt.length, tcpOff + dataOff);
        for (int i = tcpOff + 20; i < end; ) {
            int kind = pkt[i] & 0xFF;
            if (kind == 0) break;
            if (kind == 1) {
                i++;
                continue;
            }
            if (i + 1 >= end) break;
            int optLen = pkt[i + 1] & 0xFF;
            if (optLen < 2 || i + optLen > end) break;
            if (kind == targetKind && (targetLen < 0 || optLen == targetLen)) {
                return true;
            }
            i += optLen;
        }
        return false;
    }

    private static void testMasqueTcpFlowSackAndBuffers() throws Exception {
        check(MasqueTcpFlow.RX_BUF_MAX == 1_048_576, "RX_BUF_MAX must be 1 MiB");
        Field slabCap = MasqueTcpFlow.class.getDeclaredField("TX_SLAB_POOL_CAP");
        slabCap.setAccessible(true);
        check(slabCap.getInt(null) == 512, "TX_SLAB_POOL_CAP must be 512");

        MasqueTcpFlow flow = new MasqueTcpFlow(
                null,
                new byte[]{10, 0, 0, 2},
                new byte[]{1, 1, 1, 1},
                50000,
                443,
                true,
                null);

        Method buildSeg = MasqueTcpFlow.class.getDeclaredMethod(
                "buildSegmentLocked", long.class, byte[].class, int.class, int.class,
                int.class, boolean.class, long.class);
        buildSeg.setAccessible(true);
        byte[] synPkt = (byte[]) buildSeg.invoke(flow, 1000L, null, 0, 0, 0x02, true, 10L);
        check(hasTcpOption(synPkt, 20, 4, 2), "SYN packet must carry SACK-Permitted option (0x04, 0x02)");

        Method parseOpts = MasqueTcpFlow.class.getDeclaredMethod(
                "parseInboundTcpOptionsLocked", byte[].class, int.class, int.class, boolean.class);
        parseOpts.setAccessible(true);
        byte[] peerOpts = new byte[]{0x04, 0x02};
        parseOpts.invoke(flow, peerOpts, 0, peerOpts.length, true);

        Field rcvNxtField = MasqueTcpFlow.class.getDeclaredField("rcvNxt");
        rcvNxtField.setAccessible(true);
        rcvNxtField.setLong(flow, 2000L);

        Method pushRx = MasqueTcpFlow.class.getDeclaredMethod(
                "pushRxDataLocked", long.class, byte[].class, int.class, int.class, boolean.class);
        pushRx.setAccessible(true);
        byte[] ooo = new byte[100];
        pushRx.invoke(flow, 2200L, ooo, 0, ooo.length, false);

        byte[] ackPkt = (byte[]) buildSeg.invoke(flow, 1001L, null, 0, 0, 0x10, false, 20L);
        check(hasTcpOption(ackPkt, 20, 5, 10), "DupACK with OOO segment must carry SACK option (0x05)");
    }

    private static void testProfileBuilderGoogleUdpDirect() throws Exception {
        try {
            String json = ColgramProfileBuilder.forSystemDpiSocks(
                    "127.0.0.1", 10808, "", "", 1053, false, 10809);
            JSONObject root = new JSONObject(json);
            JSONArray rules = root.getJSONObject("route").getJSONArray("rules");
            int googleDirectIdx = -1;
            int portRangeMasqueIdx = -1;
            for (int i = 0; i < rules.length(); i++) {
                JSONObject r = rules.getJSONObject(i);
                if (!"udp".equals(r.optString("network"))) continue;
                if ("direct".equals(r.optString("outbound")) && r.has("domain_suffix")) {
                    String ds = r.getJSONArray("domain_suffix").toString();
                    if (ds.contains("googlevideo.com") && googleDirectIdx < 0) {
                        googleDirectIdx = i;
                    }
                }
                if ("masque-udp".equals(r.optString("outbound")) && r.has("port_range")) {
                    String pr = r.getJSONArray("port_range").toString();
                    if (pr.contains("50000:65535") && portRangeMasqueIdx < 0) {
                        portRangeMasqueIdx = i;
                    }
                }
            }
            check(googleDirectIdx >= 0, "googlevideo.com UDP direct rule must exist");
            check(portRangeMasqueIdx >= 0, "50000:65535 masque-udp rule must exist");
            check(googleDirectIdx < portRangeMasqueIdx,
                    "googlevideo.com UDP direct rule must precede 50000:65535 masque-udp rule");
        } catch (RuntimeException stub) {
            if (!"Stub!".equals(stub.getMessage())) {
                throw stub;
            }
            String pb = java.nio.file.Files.readString(
                    java.nio.file.Path.of("colgram-core/src/main/java/org/colgram/core/ColgramProfileBuilder.java"));
            int fn = pb.indexOf("private static void appendMasqueUdpRules(");
            check(fn > 0, "appendMasqueUdpRules present");
            String body = pb.substring(fn, Math.min(pb.length(), fn + 2400));
            int gIdx = body.indexOf("\"googlevideo.com\"");
            int dIdx = body.indexOf("\"direct\"", gIdx);
            int pIdx = body.indexOf("\"50000:65535\"");
            check(gIdx > 0 && dIdx > gIdx, "googlevideo.com UDP direct rule must exist in appendMasqueUdpRules");
            check(pIdx > dIdx, "googlevideo.com UDP direct rule must precede 50000:65535 masque-udp rule");
        }
    }

    public static void main(String[] args) throws Exception {
        testDpiBypassLaddersAndFailover();
        testTlsDecoyPadding();
        testPopStallFeedback();
        testWarpMtuPriorityAndBulk();
        testMasqueTcpFlowSackAndBuffers();
        testProfileBuilderGoogleUdpDirect();
        System.out.println("ColgramCg88SeenAndHomeWifiBypassTest: ALL PASS");
    }
}
