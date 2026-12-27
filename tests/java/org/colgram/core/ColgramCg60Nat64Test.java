package org.colgram.core;

import org.colgram.core.net.MasqueH2Engine;
import org.colgram.core.net.MasqueTelegramNat64;
import org.colgram.core.net.MasqueUdpSession;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure-JVM round-trip packet &amp; contract tests for CG60 Telegram DC NAT64
 * ({@link MasqueTelegramNat64}, {@link ColgramMasqueVpnService}, {@link MasqueH2Engine}).
 */
public final class ColgramCg60Nat64Test {

    private static final int FLAG_FIN = 0x01;
    private static final int FLAG_SYN = 0x02;
    private static final int FLAG_RST = 0x04;
    private static final int FLAG_PSH = 0x08;
    private static final int FLAG_ACK = 0x10;

    private static final byte[] LOCAL_V4 = ipv4("172.16.0.2");
    private static final byte[] TUNNEL_V6 = ipv6("2606:4700:110:8a36:1234:5678:9abc:def0");
    private static final byte[] DC1_V6 = ipv6("2001:b28:f23d:f001::a");
    private static final byte[] DC2_V6 = ipv6("2001:67c:4e8:f002::a");
    private static final byte[] DC3_V6 = ipv6("2001:b28:f23d:f003::a");
    private static final byte[] DC4_V6 = ipv6("2001:67c:4e8:f004::a");
    private static final byte[] DC4_MEDIA_V6 = ipv6("2001:67c:4e8:f004::b");
    private static final byte[] DC4_API_V6 = ipv6("2001:67c:4e8:f004::9");
    private static final byte[] DC5_V6 = ipv6("2001:b28:f23f:f005::a");

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg60Nat64Test FAIL [" + checks + "]: " + msg);
        }
    }

    public static void main(String[] args) throws Exception {
        testTelegramDcAddressMappings();
        testIpv4ToIpv6SynTranslationAndMssClamp();
        testRoundTripSynAckAndDataPackets();
        testPortCollisionHandling();
        testIpv6Port5222RewriteAndRestore();
        testNonTelegramAndEdgeCaseRejections();
        testIpv4OptionsStripping();
        testClosingEvictionBoundedCapAndClear();
        testMasqueH2EngineAndVpnServiceContracts();
        System.out.println("ColgramCg60Nat64Test PASSED (" + checks + " checks)");
    }

    private static void testTelegramDcAddressMappings() {
        check(ColgramTelegramDcAddresses.signedDcIdFor("149.154.167.50") == 2,
                "149.154.167.50 must map to DC2 (+2)");
        check(ColgramTelegramDcAddresses.signedDcIdFor("149.154.167.41") == 2,
                "149.154.167.41 must map to DC2 (+2)");
        check(ColgramTelegramDcAddresses.signedDcIdFor("149.154.167.91") == 4,
                "149.154.167.91 must map to DC4 (+4)");
        check(ColgramTelegramDcAddresses.signedDcIdFor("149.154.167.92") == -4,
                "149.154.167.92 must map to DC4 media (-4)");
        check(ColgramTelegramDcAddresses.signedDcIdFor("149.154.167.99") == 4,
                "149.154.167.99 signedDcIdFor must be DC4");
        check(ColgramTelegramDcAddresses.signedDcIdFor("149.154.167.220") == 2,
                "149.154.167.220 signedDcIdFor must be DC2");
        check(Arrays.equals(DC4_API_V6, MasqueUdpSession.mapTelegramIpv4ToIpv6(ipv4("149.154.167.99"))),
                "149.154.167.99 must map to DC4 API IPv6 (2001:67c:4e8:f004::9)");
        check(Arrays.equals(DC4_API_V6, MasqueUdpSession.mapTelegramIpv4ToIpv6(ipv4("149.154.167.220"))),
                "149.154.167.220 must map to DC4 API IPv6 (2001:67c:4e8:f004::9)");
        check(Arrays.equals(DC2_V6, MasqueUdpSession.mapTelegramIpv4ToIpv6(ipv4("149.154.167.50"))),
                "149.154.167.50 must map to DC2 IPv6");
        check(Arrays.equals(DC4_MEDIA_V6, MasqueUdpSession.mapTelegramIpv4ToIpv6(ipv4("149.154.167.92"))),
                "149.154.167.92 must map to DC4 media IPv6");
        check(Arrays.equals(DC5_V6, MasqueUdpSession.mapTelegramIpv4ToIpv6(ipv4("91.108.56.161"))),
                "91.108.56.161 must map to DC5 IPv6");
        check(Arrays.equals(DC1_V6, MasqueUdpSession.mapTelegramIpv4ToIpv6(ipv4("149.154.175.59"))),
                "149.154.175.59 must map to DC1 IPv6");

        check(MasqueTelegramNat64.isDc2OrDc4Ipv6(DC2_V6), "DC2 IPv6 must match isDc2OrDc4Ipv6");
        check(MasqueTelegramNat64.isDc2OrDc4Ipv6(DC4_V6), "DC4 IPv6 must match isDc2OrDc4Ipv6");
        check(MasqueTelegramNat64.isDc2OrDc4Ipv6(DC4_MEDIA_V6), "DC4 media IPv6 must match isDc2OrDc4Ipv6");
        check(MasqueTelegramNat64.isDc2OrDc4Ipv6(DC4_API_V6), "DC4 API IPv6 must match isDc2OrDc4Ipv6");
        check(!MasqueTelegramNat64.isDc2OrDc4Ipv6(DC1_V6), "DC1 IPv6 must NOT match isDc2OrDc4Ipv6");
        check(!MasqueTelegramNat64.isDc2OrDc4Ipv6(DC3_V6), "DC3 IPv6 must NOT match isDc2OrDc4Ipv6");
        check(!MasqueTelegramNat64.isDc2OrDc4Ipv6(DC5_V6), "DC5 IPv6 must NOT match isDc2OrDc4Ipv6");
        check(!MasqueTelegramNat64.isDc2OrDc4Ipv6(TUNNEL_V6), "WARP tunnel IPv6 must NOT match isDc2OrDc4Ipv6");
    }

    private static void testIpv4ToIpv6SynTranslationAndMssClamp() {
        MasqueTelegramNat64 nat = new MasqueTelegramNat64();
        byte[] v6Copy = Arrays.copyOf(TUNNEL_V6, 16);
        nat.setTunnelIpv6(v6Copy);
        // Mutating caller's array after setTunnelIpv6 must not affect stored tunnel IPv6.
        v6Copy[15] ^= (byte) 0xFF;

        Object[][] cases = {
                {"149.154.167.50", 443, DC2_V6, 443, 1460, 1220},
                {"149.154.167.92", 443, DC4_MEDIA_V6, 443, 1240, 1220},
                {"149.154.167.41", 443, DC2_V6, 443, 1400, 1220},
                {"149.154.167.91", 443, DC4_V6, 443, 1380, 1220},
                {"149.154.167.50", 5222, DC2_V6, 443, 1460, 1220},
                {"149.154.167.91", 5222, DC4_V6, 443, 1460, 1220},
                {"149.154.167.99", 443, DC4_API_V6, 443, 1220, 1220},
                {"149.154.167.220", 443, DC4_API_V6, 443, 536, 536},
                {"91.108.56.161", 443, DC5_V6, 443, 1460, 1220},
                {"91.108.56.161", 5222, DC5_V6, 443, 1460, 1220},
                {"149.154.175.59", 443, DC1_V6, 443, 1460, 1220},
                {"149.154.175.59", 5222, DC1_V6, 443, 1460, 1220},
        };

        int sport = 42_000;
        for (Object[] tc : cases) {
            String dstStr = (String) tc[0];
            int origDstPort = (Integer) tc[1];
            byte[] expectedV6 = (byte[]) tc[2];
            int expectedDstPort = (Integer) tc[3];
            int origMss = (Integer) tc[4];
            int expectedMss = (Integer) tc[5];

            byte[] synV4 = buildIpv4TcpPacket(
                    LOCAL_V4, ipv4(dstStr), sport++, origDstPort,
                    0x10203040L, 0L, FLAG_SYN, buildSynTcpOptions(origMss), null, null);
            // Place at non-zero offset to verify offset handling & immutability.
            byte[] padded = new byte[synV4.length + 17];
            System.arraycopy(synV4, 0, padded, 9, synV4.length);
            byte[] beforeSnapshot = Arrays.copyOf(padded, padded.length);

            byte[] out = nat.translateOutbound(padded, 9, synV4.length);
            check(out != null, "SYN to " + dstStr + ":" + origDstPort + " must translate");
            check(Arrays.equals(beforeSnapshot, padded), "translateOutbound must never mutate caller buffer");
            check(((out[0] >>> 4) & 0x0F) == 6, "translated packet must be IPv6");
            int tcpLen = synV4.length - 20;
            check(out.length == 40 + tcpLen, "IPv6 length must equal 40 + tcpLen");
            check(readU16(out, 4) == tcpLen, "IPv6 payloadLen must equal tcpLen");
            check((out[6] & 0xFF) == 6, "IPv6 nextHdr must be TCP (6)");
            check((out[7] & 0xFF) == 64, "IPv6 hopLimit must be 64");
            check(Arrays.equals(TUNNEL_V6, Arrays.copyOfRange(out, 8, 24)),
                    "IPv6 src must match stored tunnelV6");
            check(Arrays.equals(expectedV6, Arrays.copyOfRange(out, 24, 40)),
                    "IPv6 dst for " + dstStr + " must match expected DC IPv6");
            check(readU16(out, 42) == expectedDstPort,
                    "dstPort for " + dstStr + ":" + origDstPort + " expected " + expectedDstPort
                            + ", got " + readU16(out, 42));
            check(readTcpMss(out, 40) == expectedMss,
                    "MSS for " + dstStr + " expected " + expectedMss + ", got " + readTcpMss(out, 40));
            check(verifyIpv6TcpChecksum(out),
                    "RFC 8200 IPv6 TCP checksum must verify for " + dstStr + ":" + origDstPort);
            check(MasqueTelegramNat64.isTcpSyn(out, 0, out.length),
                    "isTcpSyn must detect translated IPv6 SYN");
            String desc = MasqueTelegramNat64.describeTranslation(padded, 9, synV4.length, out);
            check(desc.contains(dstStr + ":" + origDstPort) && desc.contains(":" + expectedDstPort),
                    "describeTranslation must summarize endpoints: " + desc);
        }
    }

    private static void testRoundTripSynAckAndDataPackets() {
        MasqueTelegramNat64 nat = new MasqueTelegramNat64();
        nat.setTunnelIpv6(TUNNEL_V6);

        // 1) Round-trip for 149.154.167.50:5222 -> DC2 IPv6:443 -> back to 149.154.167.50:5222.
        byte[] origDst = ipv4("149.154.167.50");
        int origSrcPort = 48_765;
        byte[] synV4 = buildIpv4TcpPacket(
                LOCAL_V4, origDst, origSrcPort, 5222,
                1000L, 0L, FLAG_SYN, buildSynTcpOptions(1460), null, null);
        byte[] synV6 = nat.translateOutbound(synV4, 0, synV4.length);
        check(synV6 != null, "DC2 :5222 SYN must translate");
        int mappedSrcPort = readU16(synV6, 40);
        check(readU16(synV6, 42) == 443, "DC2 :5222 SYN dstPort must rewrite to 443");

        // SYN retransmission on same 4-tuple must reuse identical mappedSrcPort.
        byte[] synV6Retry = nat.translateOutbound(synV4, 0, synV4.length);
        check(synV6Retry != null && readU16(synV6Retry, 40) == mappedSrcPort,
                "SYN retransmission must reuse same mappedSrcPort");

        // Inbound SYN-ACK from DC2 IPv6:443 with large server MSS=1440 -> clamped to 1220!
        byte[] synAckV6 = buildIpv6TcpPacket(
                DC2_V6, TUNNEL_V6, 443, mappedSrcPort,
                5000L, 1001L, FLAG_SYN | FLAG_ACK, buildSynTcpOptions(1440), null);
        byte[] synAckV4 = nat.translateInbound(synAckV6, 0, synAckV6.length);
        check(synAckV4 != null, "Inbound SYN-ACK from DC2 IPv6:443 must translate back to IPv4");
        check(((synAckV4[0] >>> 4) & 0x0F) == 4 && (synAckV4[0] & 0x0F) == 5,
                "Translated inbound packet must be IPv4 IHL=5");
        check(readU16(synAckV4, 2) == synAckV4.length, "IPv4 totalLen must match buffer length");
        check(readU16(synAckV4, 6) == 0x4000, "IPv4 DF flag must be set");
        check((synAckV4[8] & 0xFF) == 64 && (synAckV4[9] & 0xFF) == 6, "IPv4 TTL=64 proto=6");
        check(Arrays.equals(origDst, Arrays.copyOfRange(synAckV4, 12, 16)),
                "Inbound IPv4 src must restore 149.154.167.50");
        check(Arrays.equals(LOCAL_V4, Arrays.copyOfRange(synAckV4, 16, 20)),
                "Inbound IPv4 dst must restore local TUN IPv4");
        check(readU16(synAckV4, 20) == 5222, "Inbound TCP srcPort must restore original 5222");
        check(readU16(synAckV4, 22) == origSrcPort, "Inbound TCP dstPort must restore origSrcPort");
        check(readTcpMss(synAckV4, 20) == 1220,
                "Inbound SYN-ACK MSS must be clamped to <=1220, got " + readTcpMss(synAckV4, 20));
        check(verifyIpv4HeaderChecksum(synAckV4), "Inbound IPv4 header checksum must be valid");
        check(verifyIpv4TcpChecksum(synAckV4), "Inbound IPv4 TCP checksum must be valid");

        // Bidirectional odd-length PSH|ACK payloads (checks odd-byte checksum padding).
        byte[] txOddPayload = "Hello-DC2-Odd15".getBytes(StandardCharsets.US_ASCII);
        check((txOddPayload.length & 1) == 1, "test payload must have odd length");
        byte[] dataOutV4 = buildIpv4TcpPacket(
                LOCAL_V4, origDst, origSrcPort, 5222,
                1001L, 5001L, FLAG_PSH | FLAG_ACK, null, txOddPayload, null);
        byte[] dataOutV6 = nat.translateOutbound(dataOutV4, 0, dataOutV4.length);
        check(dataOutV6 != null && verifyIpv6TcpChecksum(dataOutV6),
                "Outbound odd-length PSH|ACK must translate with valid IPv6 TCP checksum");
        check(Arrays.equals(txOddPayload, Arrays.copyOfRange(dataOutV6, 60, dataOutV6.length)),
                "Outbound odd-length TCP payload must be preserved verbatim");

        byte[] rxOddPayload = "DC2-Reply-17Bytes".getBytes(StandardCharsets.US_ASCII);
        check((rxOddPayload.length & 1) == 1, "reply payload must have odd length");
        byte[] dataInV6 = buildIpv6TcpPacket(
                DC2_V6, TUNNEL_V6, 443, mappedSrcPort,
                5001L, 1016L, FLAG_PSH | FLAG_ACK, null, rxOddPayload);
        byte[] dataInV4 = nat.translateInbound(dataInV6, 0, dataInV6.length);
        check(dataInV4 != null && verifyIpv4HeaderChecksum(dataInV4) && verifyIpv4TcpChecksum(dataInV4),
                "Inbound odd-length PSH|ACK must translate with valid IPv4 & TCP checksums");
        check(Arrays.equals(rxOddPayload, Arrays.copyOfRange(dataInV4, 40, dataInV4.length)),
                "Inbound odd-length TCP payload must be preserved verbatim");
    }

    private static void testPortCollisionHandling() {
        MasqueTelegramNat64 nat = new MasqueTelegramNat64();
        nat.setTunnelIpv6(TUNNEL_V6);

        int sharedOrigSport = 45_123;
        byte[] ip50 = ipv4("149.154.167.50"); // DC2 main -> 2001:67c:4e8:f002::a
        byte[] ip92 = ipv4("149.154.167.92"); // DC4 media -> 2001:67c:4e8:f004::b
        byte[] ip41 = ipv4("149.154.167.41"); // DC2 main -> 2001:67c:4e8:f002::a (same mappedDstV6 as .50!)

        byte[] syn50 = buildIpv4TcpPacket(LOCAL_V4, ip50, sharedOrigSport, 443, 1L, 0L, FLAG_SYN, buildSynTcpOptions(1460), null, null);
        byte[] syn92 = buildIpv4TcpPacket(LOCAL_V4, ip92, sharedOrigSport, 443, 2L, 0L, FLAG_SYN, buildSynTcpOptions(1460), null, null);
        byte[] syn41 = buildIpv4TcpPacket(LOCAL_V4, ip41, sharedOrigSport, 443, 3L, 0L, FLAG_SYN, buildSynTcpOptions(1460), null, null);

        byte[] out50 = nat.translateOutbound(syn50, 0, syn50.length);
        byte[] out92 = nat.translateOutbound(syn92, 0, syn92.length);
        byte[] out41 = nat.translateOutbound(syn41, 0, syn41.length);
        check(out50 != null && out92 != null && out41 != null, "All three colliding flows must translate");

        int port50 = readU16(out50, 40);
        int port92 = readU16(out92, 40);
        int port41 = readU16(out41, 40);
        check(port50 != port92 && port50 != port41 && port92 != port41,
                "Colliding flows from same origSrcPort must get distinct mappedSrcPorts: "
                        + port50 + ", " + port92 + ", " + port41);

        // Verify each inbound reply restores its exact original IPv4 destination.
        byte[] in50 = buildIpv6TcpPacket(DC2_V6, TUNNEL_V6, 443, port50, 10L, 2L, FLAG_SYN | FLAG_ACK, buildSynTcpOptions(1400), null);
        byte[] in92 = buildIpv6TcpPacket(DC4_MEDIA_V6, TUNNEL_V6, 443, port92, 20L, 3L, FLAG_SYN | FLAG_ACK, buildSynTcpOptions(1400), null);
        byte[] in41 = buildIpv6TcpPacket(DC2_V6, TUNNEL_V6, 443, port41, 30L, 4L, FLAG_SYN | FLAG_ACK, buildSynTcpOptions(1400), null);
        byte[] rep50 = nat.translateInbound(in50, 0, in50.length);
        byte[] rep92 = nat.translateInbound(in92, 0, in92.length);
        byte[] rep41 = nat.translateInbound(in41, 0, in41.length);

        check(rep50 != null && Arrays.equals(ip50, Arrays.copyOfRange(rep50, 12, 16)) && readU16(rep50, 22) == sharedOrigSport,
                "Reply for .50 must restore src=149.154.167.50 and dstPort=" + sharedOrigSport);
        check(rep92 != null && Arrays.equals(ip92, Arrays.copyOfRange(rep92, 12, 16)) && readU16(rep92, 22) == sharedOrigSport,
                "Reply for .92 must restore src=149.154.167.92 and dstPort=" + sharedOrigSport);
        check(rep41 != null && Arrays.equals(ip41, Arrays.copyOfRange(rep41, 12, 16)) && readU16(rep41, 22) == sharedOrigSport,
                "Reply for .41 must restore src=149.154.167.41 and dstPort=" + sharedOrigSport);
        check(verifyIpv4TcpChecksum(rep50) && verifyIpv4TcpChecksum(rep92) && verifyIpv4TcpChecksum(rep41),
                "All collision-demuxed IPv4 replies must have valid TCP checksums");
    }

    private static void testIpv6Port5222RewriteAndRestore() {
        MasqueTelegramNat64 nat = new MasqueTelegramNat64();
        // IPv6 :5222 -> :443 works even without setTunnelIpv6().
        int origSport = 49_321;

        byte[] dc2Out = buildIpv6TcpPacket(TUNNEL_V6, DC2_V6, origSport, 5222, 100L, 0L, FLAG_SYN, buildSynTcpOptions(1220), null);
        byte[] dc2Rewritten = nat.translateOutbound(dc2Out, 0, dc2Out.length);
        check(dc2Rewritten != null, "DC2 IPv6 :5222 must be rewritten");
        int mappedPort = readU16(dc2Rewritten, 40);
        check(mappedPort != origSport, "IPv6 :5222 rewrite must allocate disjoint mappedSrcPort to avoid native :443 collision");
        check(readU16(dc2Rewritten, 42) == 443, "DC2 IPv6 :5222 must rewrite dstPort to 443");
        check(verifyIpv6TcpChecksum(dc2Rewritten), "Rewritten IPv6 :5222->:443 packet must have valid RFC 8200 checksum");

        // Native IPv6 :443 using same origSport must pass through untouched in BOTH directions!
        byte[] native443Out = buildIpv6TcpPacket(TUNNEL_V6, DC2_V6, origSport, 443, 200L, 0L, FLAG_SYN, buildSynTcpOptions(1220), null);
        check(nat.translateOutbound(native443Out, 0, native443Out.length) == null,
                "Native IPv6 :443 outbound must pass through untouched");
        byte[] native443In = buildIpv6TcpPacket(DC2_V6, TUNNEL_V6, 443, origSport, 300L, 201L, FLAG_SYN | FLAG_ACK, buildSynTcpOptions(1220), null);
        check(nat.translateInbound(native443In, 0, native443In.length) == null,
                "Native IPv6 :443 inbound on origSport must pass through untouched");

        // Inbound reply for rewritten :5222 flow must restore srcPort=5222 and dstPort=origSport.
        byte[] dc2In = buildIpv6TcpPacket(DC2_V6, TUNNEL_V6, 443, mappedPort, 400L, 101L, FLAG_SYN | FLAG_ACK, buildSynTcpOptions(1220), null);
        byte[] dc2Restored = nat.translateInbound(dc2In, 0, dc2In.length);
        check(dc2Restored != null, "Inbound reply for DC2 IPv6 :5222 rewrite must restore");
        check(((dc2Restored[0] >>> 4) & 0x0F) == 6, "Restored packet must remain IPv6");
        check(readU16(dc2Restored, 40) == 5222, "Restored IPv6 srcPort must be 5222");
        check(readU16(dc2Restored, 42) == origSport, "Restored IPv6 dstPort must be origSport");
        check(verifyIpv6TcpChecksum(dc2Restored), "Restored IPv6 :443->:5222 packet must have valid RFC 8200 checksum");

        // DC1, DC4 & DC5 IPv6 :5222 all rewrite to :443; non-Telegram IPv6 :5222 stays untouched.
        byte[] dc4Out = buildIpv6TcpPacket(TUNNEL_V6, DC4_V6, origSport + 1, 5222, 1L, 0L, FLAG_SYN, null, null);
        byte[] dc4Rewritten = nat.translateOutbound(dc4Out, 0, dc4Out.length);
        check(dc4Rewritten != null && readU16(dc4Rewritten, 42) == 443 && verifyIpv6TcpChecksum(dc4Rewritten),
                "DC4 IPv6 :5222 must rewrite to :443 with valid checksum");

        byte[] dc1Out5222 = buildIpv6TcpPacket(TUNNEL_V6, DC1_V6, origSport + 2, 5222, 1L, 0L, FLAG_SYN, null, null);
        byte[] dc1Rewritten = nat.translateOutbound(dc1Out5222, 0, dc1Out5222.length);
        check(dc1Rewritten != null && readU16(dc1Rewritten, 42) == 443 && verifyIpv6TcpChecksum(dc1Rewritten),
                "DC1 IPv6 :5222 must rewrite to :443 with valid checksum");

        byte[] dc5Out5222 = buildIpv6TcpPacket(TUNNEL_V6, DC5_V6, origSport + 3, 5222, 1L, 0L, FLAG_SYN, null, null);
        byte[] dc5Rewritten = nat.translateOutbound(dc5Out5222, 0, dc5Out5222.length);
        check(dc5Rewritten != null && readU16(dc5Rewritten, 42) == 443 && verifyIpv6TcpChecksum(dc5Rewritten),
                "DC5 IPv6 :5222 must rewrite to :443 with valid checksum");

        byte[] nonTgV6 = ipv6("2606:4700:4700::1111");
        byte[] nonTgOut5222 = buildIpv6TcpPacket(TUNNEL_V6, nonTgV6, origSport + 4, 5222, 1L, 0L, FLAG_SYN, null, null);
        check(nat.translateOutbound(nonTgOut5222, 0, nonTgOut5222.length) == null,
                "Non-Telegram IPv6 :5222 must remain untouched");
    }

    private static void testNonTelegramAndEdgeCaseRejections() {
        MasqueTelegramNat64 nat = new MasqueTelegramNat64();
        nat.setTunnelIpv6(TUNNEL_V6);

        // Non-Telegram TCP destinations must return null.
        for (String ip : new String[]{"1.1.1.1", "8.8.4.4", "94.140.14.14", "142.250.74.14"}) {
            byte[] p = buildIpv4TcpPacket(LOCAL_V4, ipv4(ip), 41_000, 443, 1L, 0L, FLAG_SYN, buildSynTcpOptions(1460), null, null);
            check(nat.translateOutbound(p, 0, p.length) == null,
                    "Non-Telegram IPv4 " + ip + ":443 must return null");
        }
        // UDP (DNS 53 and Telegram UDP 443) must return null.
        byte[] udpDns = buildIpv4UdpPacket(LOCAL_V4, ipv4("1.1.1.1"), 53_000, 53, new byte[]{1, 2, 3, 4});
        byte[] udpTg = buildIpv4UdpPacket(LOCAL_V4, ipv4("149.154.167.50"), 53_001, 443, new byte[]{1, 2, 3, 4});
        check(nat.translateOutbound(udpDns, 0, udpDns.length) == null, "UDP DNS 53 must return null");
        check(nat.translateOutbound(udpTg, 0, udpTg.length) == null, "UDP to Telegram DC must return null");

        // Fragmented IPv4 (MF=1 or non-zero fragment offset) must return null.
        byte[] fragMf = buildIpv4TcpPacket(LOCAL_V4, ipv4("149.154.167.50"), 41_001, 443, 1L, 0L, FLAG_SYN, null, null, null);
        fragMf[6] = 0x20; // MF=1
        check(nat.translateOutbound(fragMf, 0, fragMf.length) == null, "IPv4 MF fragment must return null");

        byte[] fragOff = buildIpv4TcpPacket(LOCAL_V4, ipv4("149.154.167.50"), 41_002, 443, 1L, 0L, FLAG_SYN, null, null, null);
        fragOff[7] = 0x08; // frag offset = 8
        check(nat.translateOutbound(fragOff, 0, fragOff.length) == null, "IPv4 non-zero frag offset must return null");

        // IPv6 fragmented extension header (nextHdr=44) must return null.
        byte[] v6Frag = buildIpv6TcpPacket(TUNNEL_V6, DC2_V6, 41_003, 5222, 1L, 0L, FLAG_SYN, null, null);
        v6Frag[6] = 44;
        check(nat.translateOutbound(v6Frag, 0, v6Frag.length) == null, "IPv6 fragment ext header must return null");

        // Oversized IPv4 segment (40 + tcpLen > 1280) must return null (pass through untouched); exact 1280 must translate.
        byte[] exact1220 = new byte[1220]; // 20B TCP hdr + 1220B payload = 1240B tcpLen -> 40 + 1240 == 1280
        byte[] pktExact = buildIpv4TcpPacket(LOCAL_V4, ipv4("149.154.167.50"), 41_010, 443, 1L, 1L, FLAG_ACK, null, exact1220, null);
        byte[] outExact = nat.translateOutbound(pktExact, 0, pktExact.length);
        check(outExact != null && outExact.length == 1280 && verifyIpv6TcpChecksum(outExact),
                "Exact 1280B translated IPv6 packet must succeed");

        byte[] tooBig1221 = new byte[1221]; // 20B TCP hdr + 1221B payload = 1241B tcpLen -> 40 + 1241 == 1281 > 1280
        byte[] pktTooBig = buildIpv4TcpPacket(LOCAL_V4, ipv4("149.154.167.50"), 41_011, 443, 1L, 1L, FLAG_ACK, null, tooBig1221, null);
        check(nat.translateOutbound(pktTooBig, 0, pktTooBig.length) == null,
                "Oversized >1280B translated packet must return null (pass through untouched)");

        // Orphan outbound RST must not allocate an entry.
        nat.clear();
        byte[] orphanRst = buildIpv4TcpPacket(LOCAL_V4, ipv4("149.154.167.50"), 41_012, 443, 1L, 0L, FLAG_RST, null, null, null);
        check(nat.translateOutbound(orphanRst, 0, orphanRst.length) == null && nat.activeEntryCount() == 0,
                "Orphan outbound RST must return null and allocate zero entries");

        // Missing tunnelV6 disables IPv4->IPv6 translation.
        nat.setTunnelIpv6(null);
        check(!nat.hasTunnelIpv6(), "setTunnelIpv6(null) must clear tunnelV6");
        byte[] synNoV6 = buildIpv4TcpPacket(LOCAL_V4, ipv4("149.154.167.50"), 41_013, 443, 1L, 0L, FLAG_SYN, null, null, null);
        check(nat.translateOutbound(synNoV6, 0, synNoV6.length) == null,
                "Missing tunnelV6 must return null for IPv4->IPv6");

        // Malformed / short buffers must never throw.
        check(nat.translateOutbound(null, 0, 0) == null, "null outbound packet must return null");
        check(nat.translateOutbound(new byte[10], 0, 10) == null, "short outbound packet must return null");
        check(nat.translateInbound(null, 0, 0) == null, "null inbound packet must return null");
        check(nat.translateInbound(new byte[20], 0, 20) == null, "short inbound packet must return null");

        // Inbound packet from non-Telegram IPv6 or mismatched local IPv6 must return null.
        nat.setTunnelIpv6(TUNNEL_V6);
        byte[] syn = buildIpv4TcpPacket(LOCAL_V4, ipv4("149.154.167.50"), 41_020, 443, 1L, 0L, FLAG_SYN, null, null, null);
        byte[] outSyn = nat.translateOutbound(syn, 0, syn.length);
        int mappedPort = readU16(outSyn, 40);
        byte[] spoofSrc = buildIpv6TcpPacket(ipv6("2606:4700:4700::1111"), TUNNEL_V6, 443, mappedPort, 1L, 2L, FLAG_SYN | FLAG_ACK, null, null);
        check(nat.translateInbound(spoofSrc, 0, spoofSrc.length) == null,
                "Inbound from non-Telegram IPv6 must return null");
        byte[] wrongDst = buildIpv6TcpPacket(DC2_V6, ipv6("2606:4700:110::9999"), 443, mappedPort, 1L, 2L, FLAG_SYN | FLAG_ACK, null, null);
        check(nat.translateInbound(wrongDst, 0, wrongDst.length) == null,
                "Inbound to mismatched local IPv6 must return null");
    }

    private static void testIpv4OptionsStripping() {
        MasqueTelegramNat64 nat = new MasqueTelegramNat64();
        nat.setTunnelIpv6(TUNNEL_V6);

        // 4 bytes of IPv4 options (NOPs) -> IHL = 6 (24 bytes), plus TCP options + odd-length payload.
        byte[] ipOptions = new byte[]{0x01, 0x01, 0x01, 0x00};
        byte[] payload = "OptionsStripTest!".getBytes(StandardCharsets.US_ASCII); // 17 bytes
        byte[] pkt = buildIpv4TcpPacket(
                LOCAL_V4, ipv4("149.154.167.50"), 44_444, 443,
                777L, 888L, FLAG_PSH | FLAG_ACK, buildSynTcpOptions(1400), payload, ipOptions);
        check((pkt[0] & 0x0F) == 6, "Test packet must have IHL=6 (24B IPv4 header)");
        int origTcpLen = pkt.length - 24;

        byte[] out = nat.translateOutbound(pkt, 0, pkt.length);
        check(out != null, "IPv4 packet with IHL=6 options must translate");
        check(out.length == 40 + origTcpLen, "IPv4 options must be stripped cleanly (len=" + out.length + ")");
        check(readU16(out, 4) == origTcpLen, "IPv6 payloadLen must equal TCP segment length");
        check(verifyIpv6TcpChecksum(out), "Translated IHL=6 packet must have valid RFC 8200 checksum");
        int tcpHdrLen = ((out[40 + 12] >>> 4) & 0x0F) * 4;
        check(Arrays.equals(payload, Arrays.copyOfRange(out, 40 + tcpHdrLen, out.length)),
                "TCP payload after stripping IPv4 options must match verbatim");
    }

    private static void testClosingEvictionBoundedCapAndClear() {
        AtomicLong fakeClock = new AtomicLong(1_000L);
        MasqueTelegramNat64 nat = new MasqueTelegramNat64(fakeClock::get);
        nat.setTunnelIpv6(TUNNEL_V6);

        // 1) FIN marks entry closing -> evicted after CLOSING_TIMEOUT_MS (20s), while active flow stays until 180s.
        byte[] synClosing = buildIpv4TcpPacket(LOCAL_V4, ipv4("149.154.167.50"), 40_001, 443, 1L, 0L, FLAG_SYN, null, null, null);
        byte[] synActive = buildIpv4TcpPacket(LOCAL_V4, ipv4("149.154.167.91"), 40_002, 443, 1L, 0L, FLAG_SYN, null, null, null);
        byte[] outClosing = nat.translateOutbound(synClosing, 0, synClosing.length);
        byte[] outActive = nat.translateOutbound(synActive, 0, synActive.length);
        int closingMappedPort = readU16(outClosing, 40);
        int activeMappedPort = readU16(outActive, 40);
        check(nat.activeEntryCount() == 2, "Expected 2 active entries");

        // Send FIN on flow 1.
        byte[] fin1 = buildIpv4TcpPacket(LOCAL_V4, ipv4("149.154.167.50"), 40_001, 443, 2L, 1L, FLAG_FIN | FLAG_ACK, null, null, null);
        byte[] outFin1 = nat.translateOutbound(fin1, 0, fin1.length);
        check(outFin1 != null && readU16(outFin1, 40) == closingMappedPort,
                "FIN must translate on existing mappedSrcPort");

        // Fresh SYN on closed 4-tuple immediately rotates to a new mappedSrcPort.
        byte[] outReopen = nat.translateOutbound(synClosing, 0, synClosing.length);
        int reopenedPort = readU16(outReopen, 40);
        check(outReopen != null && reopenedPort != closingMappedPort,
                "Fresh SYN after FIN must allocate fresh mappedSrcPort to avoid TIME_WAIT reuse");

        // Mark reopened flow closing via inbound RST, advance 21s, trigger lazy sweep with a new flow.
        byte[] inRst = buildIpv6TcpPacket(DC2_V6, TUNNEL_V6, 443, reopenedPort, 10L, 2L, FLAG_RST | FLAG_ACK, null, null);
        check(nat.translateInbound(inRst, 0, inRst.length) != null, "Inbound RST must translate and mark closing");
        fakeClock.addAndGet(MasqueTelegramNat64.CLOSING_TIMEOUT_MS + 1_000L);
        byte[] synTrigger = buildIpv4TcpPacket(LOCAL_V4, ipv4("149.154.175.59"), 40_003, 443, 1L, 0L, FLAG_SYN, null, null, null);
        check(nat.translateOutbound(synTrigger, 0, synTrigger.length) != null, "Trigger flow must translate");
        check(nat.activeEntryCount() == 2,
                "Closed flow must be evicted after 20s while active flow + trigger remain (count=" + nat.activeEntryCount() + ")");
        // Active flow is still reachable at 21s; evicted closed flow is gone.
        byte[] checkClosed = buildIpv6TcpPacket(DC2_V6, TUNNEL_V6, 443, reopenedPort, 11L, 2L, FLAG_ACK, null, null);
        check(nat.translateInbound(checkClosed, 0, checkClosed.length) == null,
                "Evicted closing flow must return null on inbound");
        byte[] checkActive = buildIpv6TcpPacket(DC4_V6, TUNNEL_V6, 443, activeMappedPort, 11L, 2L, FLAG_ACK, null, null);
        check(nat.translateInbound(checkActive, 0, checkActive.length) != null,
                "Active flow must still match at 21s");

        // Advance past IDLE_TIMEOUT_MS (180s) -> old active & trigger flows expire on next insert.
        fakeClock.addAndGet(MasqueTelegramNat64.IDLE_TIMEOUT_MS + 1_000L);
        byte[] synAfterIdle = buildIpv4TcpPacket(LOCAL_V4, ipv4("91.108.56.161"), 40_004, 443, 1L, 0L, FLAG_SYN, null, null, null);
        check(nat.translateOutbound(synAfterIdle, 0, synAfterIdle.length) != null, "Post-idle flow must translate");
        check(nat.activeEntryCount() == 1,
                "Idle entries >180s must be evicted, leaving only the new entry (count=" + nat.activeEntryCount() + ")");

        // 2) Bounded cap MAX_ENTRIES = 512 eviction test.
        nat.clear();
        check(nat.activeEntryCount() == 0, "clear() must empty NAT table");
        int firstPort = -1;
        for (int i = 0; i < MasqueTelegramNat64.MAX_ENTRIES + 40; i++) {
            fakeClock.addAndGet(5L);
            byte[] p = buildIpv4TcpPacket(LOCAL_V4, ipv4("149.154.167.50"), 33_000 + i, 443, 1L, 0L, FLAG_SYN, null, null, null);
            byte[] o = nat.translateOutbound(p, 0, p.length);
            check(o != null, "Flow " + i + " must translate under cap");
            if (i == 0) {
                firstPort = readU16(o, 40);
            }
            check(nat.activeEntryCount() <= MasqueTelegramNat64.MAX_ENTRIES,
                    "activeEntryCount must never exceed MAX_ENTRIES=" + MasqueTelegramNat64.MAX_ENTRIES);
        }
        check(nat.activeEntryCount() == MasqueTelegramNat64.MAX_ENTRIES,
                "Table must stay capped at MAX_ENTRIES=" + MasqueTelegramNat64.MAX_ENTRIES);
        byte[] evictedOldest = buildIpv6TcpPacket(DC2_V6, TUNNEL_V6, 443, firstPort, 1L, 2L, FLAG_ACK, null, null);
        check(nat.translateInbound(evictedOldest, 0, evictedOldest.length) == null,
                "Oldest entry must have been evicted once cap exceeded");

        // 3) clear() resets everything cleanly and preserves tunnelV6.
        nat.clear();
        check(nat.activeEntryCount() == 0 && nat.hasTunnelIpv6(),
                "clear() must empty entries while keeping tunnelV6 ready");
    }

    private static void testMasqueH2EngineAndVpnServiceContracts() throws IOException {
        // Behavioral check for MasqueH2Engine :5222 -> :443 defensive hook.
        check(MasqueH2Engine.normalizeSocksTargetPort(DC2_V6, 5222) == 443,
                "MasqueH2Engine must rewrite DC2 IPv6 :5222 -> 443");
        check(MasqueH2Engine.normalizeSocksTargetPort(DC4_V6, 5222) == 443,
                "MasqueH2Engine must rewrite DC4 IPv6 :5222 -> 443");
        check(MasqueH2Engine.normalizeSocksTargetPort(DC4_MEDIA_V6, 5222) == 443,
                "MasqueH2Engine must rewrite DC4 media IPv6 :5222 -> 443");
        check(MasqueH2Engine.normalizeSocksTargetPort(DC2_V6, 443) == 443,
                "MasqueH2Engine must keep DC2 IPv6 :443");
        check(MasqueH2Engine.normalizeSocksTargetPort(DC2_V6, 80) == 80,
                "MasqueH2Engine must keep DC2 IPv6 :80");
        check(MasqueH2Engine.normalizeSocksTargetPort(DC1_V6, 5222) == 443,
                "MasqueH2Engine must rewrite DC1 IPv6 :5222 -> 443");
        check(MasqueH2Engine.normalizeSocksTargetPort(DC3_V6, 5222) == 443,
                "MasqueH2Engine must rewrite DC3 IPv6 :5222 -> 443");
        check(MasqueH2Engine.normalizeSocksTargetPort(DC5_V6, 5222) == 443,
                "MasqueH2Engine must rewrite DC5 IPv6 :5222 -> 443");
        check(MasqueH2Engine.normalizeSocksTargetPort(ipv6("2606:4700:4700::1111"), 5222) == 5222,
                "MasqueH2Engine must keep non-Telegram IPv6 :5222");
        check(MasqueH2Engine.normalizeSocksTargetPort(ipv4("149.154.167.50"), 5222) == 5222,
                "MasqueH2Engine normalizeSocksTargetPort must leave IPv4 untouched");

        // Source-level contracts.
        String natSrc = readText("colgram-core/src/main/java/org/colgram/core/net/MasqueTelegramNat64.java");
        check(!natSrc.contains("import android."), "MasqueTelegramNat64 must have zero android.* imports");

        String h2Src = readText("colgram-core/src/main/java/org/colgram/core/net/MasqueH2Engine.java");
        check(h2Src.contains("dstPort = normalizeSocksTargetPort(dstIp, dstPort);")
                        && h2Src.contains("MasqueTelegramNat64.isTelegramDcIpv6(dstIp)"),
                "MasqueH2Engine must wire all-DC Telegram IPv6 :5222 -> :443 normalization");

        String vpnSrc = readText("colgram-core/src/main/java/org/colgram/core/ColgramMasqueVpnService.java");
        check(vpnSrc.contains("private final org.colgram.core.net.MasqueTelegramNat64 v2TelegramNat"),
                "ColgramMasqueVpnService must declare v2TelegramNat field");
        check(vpnSrc.contains("v2TelegramNat.setTunnelIpv6(v6Bytes);")
                        && vpnSrc.contains("v2TelegramNat.setTunnelIpv6(upgraded.tunnelIpv6());"),
                "ColgramMasqueVpnService must set v2TelegramNat tunnel IPv6 at bootstrap and async v6 upgrade");
        check(vpnSrc.contains("v2TelegramNat.translateOutboundInto(buffer, 0, read, natOutBuf)")
                        && vpnSrc.contains("v2TelegramNat.translateInboundInto(pkt, offset, length, natInScratch)"),
                "ColgramMasqueVpnService must wire zero-alloc outbound & inbound NAT64 in WARP V2 data path");
        check(vpnSrc.contains("WARP V2 NAT64 Telegram DC:"),
                "ColgramMasqueVpnService must emit rate-limited NAT64 Telegram DC SYN log");
        int clearCalls = countOccurrences(vpnSrc, "v2TelegramNat.clear();");
        check(clearCalls >= 3,
                "ColgramMasqueVpnService must clear v2TelegramNat in bootstrap, finally, and stopTunnel (found " + clearCalls + ")");
    }

    // --- Packet builders & independent RFC checksum verifiers ---

    private static byte[] buildSynTcpOptions(int mss) {
        return new byte[]{
                0x02, 0x04, (byte) ((mss >>> 8) & 0xFF), (byte) (mss & 0xFF),
                0x04, 0x02, // SACK Permitted
                0x01, 0x03, 0x03, 0x07, // NOP + Window Scale
                0x01, 0x01 // NOP padding to 12 bytes
        };
    }

    private static byte[] buildIpv4TcpPacket(byte[] src, byte[] dst, int srcPort, int dstPort,
                                             long seq, long ack, int flags,
                                             byte[] tcpOpts, byte[] payload, byte[] ipOpts) {
        int ipOptLen = (ipOpts != null) ? ipOpts.length : 0;
        int ipHdrLen = 20 + ipOptLen;
        int tcpOptLen = (tcpOpts != null) ? tcpOpts.length : 0;
        int tcpHdrLen = 20 + tcpOptLen;
        int payLen = (payload != null) ? payload.length : 0;
        int tcpLen = tcpHdrLen + payLen;
        int totalLen = ipHdrLen + tcpLen;
        byte[] pkt = new byte[totalLen];

        pkt[0] = (byte) (0x40 | ((ipHdrLen / 4) & 0x0F));
        writeU16(pkt, 2, totalLen);
        writeU16(pkt, 4, 0x1234);
        pkt[6] = 0x40; // DF
        pkt[8] = 64;
        pkt[9] = 6;
        System.arraycopy(src, 0, pkt, 12, 4);
        System.arraycopy(dst, 0, pkt, 16, 4);
        if (ipOptLen > 0) {
            System.arraycopy(ipOpts, 0, pkt, 20, ipOptLen);
        }
        writeU16(pkt, 10, MasqueTelegramNat64.ipv4HeaderChecksum(pkt, 0, ipHdrLen));

        int t = ipHdrLen;
        writeU16(pkt, t, srcPort);
        writeU16(pkt, t + 2, dstPort);
        writeU32(pkt, t + 4, seq);
        writeU32(pkt, t + 8, ack);
        pkt[t + 12] = (byte) (((tcpHdrLen / 4) << 4) & 0xF0);
        pkt[t + 13] = (byte) (flags & 0xFF);
        writeU16(pkt, t + 14, 65_535);
        if (tcpOptLen > 0) {
            System.arraycopy(tcpOpts, 0, pkt, t + 20, tcpOptLen);
        }
        if (payLen > 0) {
            System.arraycopy(payload, 0, pkt, t + tcpHdrLen, payLen);
        }
        writeU16(pkt, t + 16, MasqueTelegramNat64.tcpChecksum(src, 0, dst, 0, 4, pkt, t, tcpLen));
        return pkt;
    }

    private static byte[] buildIpv4UdpPacket(byte[] src, byte[] dst, int srcPort, int dstPort, byte[] payload) {
        int udpLen = 8 + payload.length;
        int totalLen = 20 + udpLen;
        byte[] pkt = new byte[totalLen];
        pkt[0] = 0x45;
        writeU16(pkt, 2, totalLen);
        pkt[6] = 0x40;
        pkt[8] = 64;
        pkt[9] = 17;
        System.arraycopy(src, 0, pkt, 12, 4);
        System.arraycopy(dst, 0, pkt, 16, 4);
        writeU16(pkt, 10, MasqueTelegramNat64.ipv4HeaderChecksum(pkt, 0, 20));
        writeU16(pkt, 20, srcPort);
        writeU16(pkt, 22, dstPort);
        writeU16(pkt, 24, udpLen);
        System.arraycopy(payload, 0, pkt, 28, payload.length);
        return pkt;
    }

    private static byte[] buildIpv6TcpPacket(byte[] src, byte[] dst, int srcPort, int dstPort,
                                             long seq, long ack, int flags,
                                             byte[] tcpOpts, byte[] payload) {
        int tcpOptLen = (tcpOpts != null) ? tcpOpts.length : 0;
        int tcpHdrLen = 20 + tcpOptLen;
        int payLen = (payload != null) ? payload.length : 0;
        int tcpLen = tcpHdrLen + payLen;
        byte[] pkt = new byte[40 + tcpLen];

        pkt[0] = 0x60;
        writeU16(pkt, 4, tcpLen);
        pkt[6] = 6;
        pkt[7] = 64;
        System.arraycopy(src, 0, pkt, 8, 16);
        System.arraycopy(dst, 0, pkt, 24, 16);

        int t = 40;
        writeU16(pkt, t, srcPort);
        writeU16(pkt, t + 2, dstPort);
        writeU32(pkt, t + 4, seq);
        writeU32(pkt, t + 8, ack);
        pkt[t + 12] = (byte) (((tcpHdrLen / 4) << 4) & 0xF0);
        pkt[t + 13] = (byte) (flags & 0xFF);
        writeU16(pkt, t + 14, 65_535);
        if (tcpOptLen > 0) {
            System.arraycopy(tcpOpts, 0, pkt, t + 20, tcpOptLen);
        }
        if (payLen > 0) {
            System.arraycopy(payload, 0, pkt, t + tcpHdrLen, payLen);
        }
        writeU16(pkt, t + 16, MasqueTelegramNat64.tcpChecksum(src, 0, dst, 0, 16, pkt, t, tcpLen));
        return pkt;
    }

    /** Independent RFC 791 header checksum verification: ones-complement sum over header including checksum == 0. */
    private static boolean verifyIpv4HeaderChecksum(byte[] pkt) {
        int ihl = (pkt[0] & 0x0F) * 4;
        if (ihl < 20 || pkt.length < ihl) return false;
        long sum = 0L;
        for (int i = 0; i < ihl; i += 2) {
            sum += ((pkt[i] & 0xFF) << 8) | (pkt[i + 1] & 0xFF);
        }
        while ((sum >>> 16) != 0L) {
            sum = (sum & 0xFFFFL) + (sum >>> 16);
        }
        return (~sum & 0xFFFFL) == 0L;
    }

    /** Independent RFC 793 IPv4 TCP checksum verification: pseudo-header + segment including checksum == 0. */
    private static boolean verifyIpv4TcpChecksum(byte[] pkt) {
        int ihl = (pkt[0] & 0x0F) * 4;
        int totalLen = readU16(pkt, 2);
        int tcpLen = totalLen - ihl;
        if (ihl < 20 || tcpLen < 20 || totalLen > pkt.length) return false;
        long sum = 0L;
        for (int i = 12; i < 20; i += 2) {
            sum += ((pkt[i] & 0xFF) << 8) | (pkt[i + 1] & 0xFF);
        }
        sum += 6L;
        sum += tcpLen & 0xFFFFL;
        for (int i = 0; i + 1 < tcpLen; i += 2) {
            sum += ((pkt[ihl + i] & 0xFF) << 8) | (pkt[ihl + i + 1] & 0xFF);
        }
        if ((tcpLen & 1) != 0) {
            sum += (pkt[ihl + tcpLen - 1] & 0xFF) << 8;
        }
        while ((sum >>> 16) != 0L) {
            sum = (sum & 0xFFFFL) + (sum >>> 16);
        }
        return (~sum & 0xFFFFL) == 0L;
    }

    /** Independent RFC 8200 IPv6 TCP checksum verification: pseudo-header + segment including checksum == 0. */
    private static boolean verifyIpv6TcpChecksum(byte[] pkt) {
        if (pkt.length < 60) return false;
        int tcpLen = readU16(pkt, 4);
        if (40 + tcpLen != pkt.length) return false;
        long sum = 0L;
        for (int i = 8; i < 40; i += 2) {
            sum += ((pkt[i] & 0xFF) << 8) | (pkt[i + 1] & 0xFF);
        }
        sum += (tcpLen >>> 16) & 0xFFFFL;
        sum += tcpLen & 0xFFFFL;
        sum += 6L;
        for (int i = 0; i + 1 < tcpLen; i += 2) {
            sum += ((pkt[40 + i] & 0xFF) << 8) | (pkt[40 + i + 1] & 0xFF);
        }
        if ((tcpLen & 1) != 0) {
            sum += (pkt[40 + tcpLen - 1] & 0xFF) << 8;
        }
        while ((sum >>> 16) != 0L) {
            sum = (sum & 0xFFFFL) + (sum >>> 16);
        }
        return (~sum & 0xFFFFL) == 0L;
    }

    private static int readTcpMss(byte[] pkt, int tcpOff) {
        int hdrLen = ((pkt[tcpOff + 12] >>> 4) & 0x0F) * 4;
        int end = tcpOff + hdrLen;
        for (int i = tcpOff + 20; i < end; ) {
            int kind = pkt[i] & 0xFF;
            if (kind == 0) break;
            if (kind == 1) {
                i++;
                continue;
            }
            if (i + 1 >= end) break;
            int len = pkt[i + 1] & 0xFF;
            if (len < 2 || i + len > end) break;
            if (kind == 2 && len == 4) {
                return readU16(pkt, i + 2);
            }
            i += len;
        }
        return -1;
    }

    private static byte[] ipv4(String lit) {
        try {
            byte[] b = InetAddress.getByName(lit).getAddress();
            if (b.length != 4) throw new IllegalArgumentException(lit);
            return b;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static byte[] ipv6(String lit) {
        try {
            byte[] b = InetAddress.getByName(lit).getAddress();
            if (b.length != 16) throw new IllegalArgumentException(lit);
            return b;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static int readU16(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static void writeU16(byte[] b, int off, int v) {
        b[off] = (byte) ((v >>> 8) & 0xFF);
        b[off + 1] = (byte) (v & 0xFF);
    }

    private static void writeU32(byte[] b, int off, long v) {
        b[off] = (byte) ((v >>> 24) & 0xFFL);
        b[off + 1] = (byte) ((v >>> 16) & 0xFFL);
        b[off + 2] = (byte) ((v >>> 8) & 0xFFL);
        b[off + 3] = (byte) (v & 0xFFL);
    }

    private static String readText(String relPath) throws IOException {
        return Files.readString(Paths.get(relPath), StandardCharsets.UTF_8);
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }
}
