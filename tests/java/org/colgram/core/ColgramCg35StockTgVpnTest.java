package org.colgram.core;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-JVM verification suite for CG35 Track A:
 * Stock Telegram (org.telegram.messenger*, Nekogram, AyuGram, etc.) working seamlessly under
 * Colgram's System-Wide Phone Bypass ("обход на все приложения") and WARP VPN.
 */
public final class ColgramCg35StockTgVpnTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg35StockTgVpnTest FAIL [" + checks + "]: " + msg);
        }
    }

    public static void main(String[] args) throws Exception {
        testProfileBuilderTelegramCidrsDomainsAndRuleOrder();
        testAllFiveTelegramDcsAndCidrsWssBridging();
        testObfuscated2DirectHeaderDcPatchingForStockTelegram();
        testDpiBypassFakeTlsSoftProtectAndMasquePackageScope();
        testQuicRejectorNeverDropsTelegramVoipOrStunUdp();
        System.out.println("ColgramCg35StockTgVpnTest PASSED (" + checks + " checks)");
    }

    private static void testProfileBuilderTelegramCidrsDomainsAndRuleOrder() throws Exception {
        String[] v4Cidrs = ColgramProfileBuilder.telegramDcIpCidrs(false);
        Set<String> v4Set = new HashSet<>(Arrays.asList(v4Cidrs));
        String[] requiredV4 = {
                "149.154.160.0/20",
                "91.108.4.0/22",
                "91.108.8.0/22",
                "91.108.12.0/22",
                "91.108.16.0/22",
                "91.108.20.0/22",
                "91.108.56.0/22",
                "95.161.64.0/20"
        };
        for (String cidr : requiredV4) {
            check(v4Set.contains(cidr), "telegramDcIpCidrs(false) must include " + cidr);
        }

        String[] allCidrs = ColgramProfileBuilder.telegramDcIpCidrs(true);
        Set<String> allSet = new HashSet<>(Arrays.asList(allCidrs));
        for (String cidr : requiredV4) {
            check(allSet.contains(cidr), "telegramDcIpCidrs(true) must include IPv4 " + cidr);
        }
        for (String v6 : new String[]{"2001:67c:4e8::/48", "2001:b28:f23c::/47", "2001:b28:f23f::/48"}) {
            check(allSet.contains(v6), "telegramDcIpCidrs(true) must include IPv6 " + v6);
        }

        Set<String> domains = new HashSet<>(Arrays.asList(ColgramProfileBuilder.telegramDomainSuffixes()));
        for (String dom : new String[]{
                "telegram.org", "t.me", "telegra.ph", "telesco.pe", "tdesktop.com", "cdn-telegram.org"
        }) {
            check(domains.contains(dom), "telegramDomainSuffixes() must include " + dom);
        }
        check("telegram-bridge".equals(ColgramProfileBuilder.TELEGRAM_BRIDGE_OUTBOUND_TAG),
                "TELEGRAM_BRIDGE_OUTBOUND_TAG must be telegram-bridge");

        // Verify exact sing-box rule order in ColgramProfileBuilder.forSystemDpiSocks source
        String pbSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramProfileBuilder.java"),
                StandardCharsets.UTF_8);
        int fn = pbSrc.indexOf("int localDnsPort, boolean enableIpv6, int masqueTelegramPort)");
        check(fn > 0, "forSystemDpiSocks 7-arg signature present");
        String body = pbSrc.substring(fn, Math.min(pbSrc.length(), fn + 5600));
        int iDns = body.indexOf(".put(\"port\", 53).put(\"action\", \"hijack-dns\")");
        int iTgUdp = body.indexOf("appendTelegramVoipUdpRules(rules);");
        int iQuic = body.indexOf(".put(\"network\", \"udp\").put(\"port\", 443).put(\"action\", \"reject\")");
        int iNoDrop = body.indexOf(".put(\"method\", \"default\").put(\"no_drop\", true)");
        int iSniff = body.indexOf(".put(\"network\", \"tcp\")");
        int iSniffPorts = body.indexOf(".put(80).put(443).put(853).put(8443)");
        int iSniffAct = body.indexOf(".put(\"action\", \"sniff\").put(\"timeout\", \"100ms\")");
        int iPriv = body.indexOf(".put(\"ip_is_private\", true).put(\"outbound\", \"direct\")");
        int iTgTcp = body.indexOf("appendTelegramTcpBridgeRules(rules);");
        int iUdp = body.indexOf(".put(\"network\", \"udp\").put(\"outbound\", \"direct\")");
        check(iDns > 0 && iTgUdp > iDns && iQuic > iTgUdp && iNoDrop > iQuic
                        && iSniff > iNoDrop && iSniffPorts > iSniff && iSniffAct > iSniffPorts
                        && iPriv > iSniffAct && iTgTcp > iPriv && iUdp > iTgTcp,
                "forSystemDpiSocks must order DNS hijack -> TG VoIP UDP allow -> QUIC reject (no_drop) -> TCP sniff (100ms, 80/443/853/8443) -> private direct -> TG TCP bridge -> generic UDP direct");
        check(body.contains("buildTelegramBridgeOutbound("),
                "forSystemDpiSocks must construct dedicated telegram-bridge outbound on local loopback SOCKS5");
    }

    private static void testAllFiveTelegramDcsAndCidrsWssBridging() {
        ColgramTelegramDcAddresses.clearDynamicMapForTest();
        // Representative IPs from ALL 8 IPv4 CIDRs + ALL 3 IPv6 CIDRs across DC1..DC5 (main & media)
        String[] allTgIps = {
                "149.154.160.1", "149.154.161.10", "149.154.165.120", "149.154.167.51",
                "149.154.167.222", "149.154.167.91", "149.154.167.92", "149.154.168.5",
                "149.154.170.96", "149.154.171.5", "149.154.172.10", "149.154.174.100",
                "149.154.175.50", "149.154.175.54", "149.154.175.100", "149.154.175.118",
                "91.108.4.5", "91.108.8.10", "91.108.12.15", "91.108.16.20",
                "91.108.20.25", "91.108.56.130", "91.108.56.131",
                "95.161.64.10", "95.161.76.100",
                "2001:67c:4e8:f002::a", "2001:67c:4e8:f002::b",
                "2001:67c:4e8:f004::a", "2001:67c:4e8:f004::b",
                "2001:67c:4e8:8002::1",
                "2001:b28:f23c::1", "2001:b28:f23d:f001::a", "2001:b28:f23d:f003::a",
                "2001:b28:f23f:f005::a", "2001:b28:f23f:f005::b"
        };
        int[] tgPorts = {443, 80, 5222};
        for (String ip : allTgIps) {
            check(ColgramTelegramDcAddresses.isKnownAddress(ip),
                    "isKnownAddress must recognize Telegram DC IP " + ip);
            int signedDc = ColgramTelegramDcAddresses.signedDcIdFor(ip);
            check(signedDc != 0 && Math.abs(signedDc) >= 1 && Math.abs(signedDc) <= 5,
                    "signedDcIdFor(" + ip + ") must map to DC 1..5, got " + signedDc);
            for (int port : tgPorts) {
                check(ColgramTelegramWsBridge.supports(ip, port),
                        "ColgramTelegramWsBridge.supports(" + ip + ", " + port + ") must be true");
            }
            check(!ColgramTelegramWsBridge.supports(ip, 12345),
                    "Non-MTProto port 12345 must not be marked WSS-capable for " + ip);
        }

        // Verify all 5 generic DCs & all 5 media DCs map to distinct valid signed IDs
        check(ColgramTelegramDcAddresses.signedDcIdFor("149.154.175.50") == 1, "DC1 main");
        check(ColgramTelegramDcAddresses.signedDcIdFor("149.154.175.54") == -1, "DC1 media");
        check(ColgramTelegramDcAddresses.signedDcIdFor("149.154.167.51") == 2, "DC2 main");
        check(ColgramTelegramDcAddresses.signedDcIdFor("149.154.167.222") == -2, "DC2 media");
        check(ColgramTelegramDcAddresses.signedDcIdFor("149.154.175.100") == 3, "DC3 main");
        check(ColgramTelegramDcAddresses.signedDcIdFor("149.154.175.118") == -3, "DC3 media");
        check(ColgramTelegramDcAddresses.signedDcIdFor("149.154.167.91") == 4, "DC4 main");
        check(ColgramTelegramDcAddresses.signedDcIdFor("149.154.167.92") == -4, "DC4 media");
        check(ColgramTelegramDcAddresses.signedDcIdFor("91.108.56.130") == 5, "DC5 main");
        check(ColgramTelegramDcAddresses.signedDcIdFor("91.108.56.131") == -5, "DC5 media");

        // Non-Telegram public IPs must never be misclassified
        for (String other : new String[]{"8.8.8.8", "1.1.1.1", "142.250.74.46", "2a00:1450:4010:c08::65"}) {
            check(!ColgramTelegramDcAddresses.isKnownAddress(other), "Non-TG IP must not match isKnownAddress: " + other);
            check(ColgramTelegramDcAddresses.signedDcIdFor(other) == 0, "Non-TG IP must return DC 0: " + other);
            check(!ColgramTelegramWsBridge.supports(other, 443), "Non-TG IP must not match WsBridge: " + other);
        }
    }

    private static byte[] buildDirectStockTgObfuscated2Header(int protoByte) throws Exception {
        byte[] hdr = new byte[64];
        for (int i = 0; i < 64; i++) {
            hdr[i] = (byte) (0x31 + ((i * 7) & 0x7F));
        }
        hdr[56] = (byte) protoByte;
        hdr[57] = (byte) protoByte;
        hdr[58] = (byte) protoByte;
        hdr[59] = (byte) protoByte;
        // Direct stock Telegram (useSecret == 0) leaves random garbage in bytes 60..61
        hdr[60] = (byte) 0x7A;
        hdr[61] = (byte) 0x5B;
        byte[] key = Arrays.copyOfRange(hdr, 8, 40);
        byte[] iv = Arrays.copyOfRange(hdr, 40, 56);
        Cipher ctr = Cipher.getInstance("AES/CTR/NoPadding");
        ctr.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        byte[] enc = ctr.update(hdr);
        System.arraycopy(enc, 56, hdr, 56, 8);
        return hdr;
    }

    private static void testObfuscated2DirectHeaderDcPatchingForStockTelegram() throws Exception {
        int[] targetDcs = {1, -1, 2, -2, 3, -3, 4, -4, 5, -5};
        int[] protos = {0xef, 0xdd, 0xee};
        for (int dc : targetDcs) {
            for (int proto : protos) {
                byte[] init = buildDirectStockTgObfuscated2Header(proto);
                ColgramTelegramWsBridge.Obfuscated2FrameSplitter splitter =
                        ColgramTelegramWsBridge.Obfuscated2FrameSplitter.create(init, init.length, dc, true);
                check(splitter != null, "Splitter must accept stock TG Obfuscated2 proto=0x"
                        + Integer.toHexString(proto) + " dc=" + dc);
                int extracted = ColgramTelegramWsBridge.extractRawDcFromObfuscated2(init, init.length);
                check(extracted == dc, "Patched header DC must equal " + dc + ", got " + extracted);
            }
        }
    }

    private static void testDpiBypassFakeTlsSoftProtectAndMasquePackageScope() throws Exception {
        // FakeTLS (spoofed or missing SNI on Telegram DC IP) vs real Telegram web HTTPS
        check(ColgramDpiBypass.isTelegramFakeTlsHandshake(true, true, "google.com"),
                "FakeTLS ClientHello with spoofed SNI on Telegram DC must trigger byte-preserving path");
        check(ColgramDpiBypass.isTelegramFakeTlsHandshake(true, true, "1c.ru"),
                "FakeTLS ClientHello with RU decoy SNI on Telegram DC must trigger byte-preserving path");
        check(ColgramDpiBypass.isTelegramFakeTlsHandshake(true, true, null),
                "FakeTLS ClientHello with no SNI on Telegram DC must trigger byte-preserving path");
        check(!ColgramDpiBypass.isTelegramFakeTlsHandshake(true, true, "t.me"),
                "Real HTTPS to t.me must stay on normal TLS SNI desync");
        check(!ColgramDpiBypass.isTelegramFakeTlsHandshake(true, true, "telegram.org"),
                "Real HTTPS to telegram.org must stay on normal TLS SNI desync");
        check(!ColgramDpiBypass.isTelegramFakeTlsHandshake(true, true, "kws2.web.telegram.org"),
                "Real HTTPS to kws2.web.telegram.org must stay on normal TLS SNI desync");
        check(!ColgramDpiBypass.isTelegramFakeTlsHandshake(false, true, "youtube.com"),
                "Non-Telegram TLS must never be treated as Telegram FakeTLS");

        check(ColgramDpiBypass.isTelegramWebFrontendIp("149.154.167.99"),
                "149.154.167.99 must be identified as Telegram HTTPS web frontend");
        check(!ColgramDpiBypass.isTelegramWebFrontendIp("149.154.167.51"),
                "149.154.167.51 is MTProto DC2, not web frontend");

        // Telegram domains must never route to domestic ISP UDP/53 DNS
        for (String dom : new String[]{"telegram.org", "t.me", "telegra.ph", "telesco.pe", "tdesktop.com", "cdn-telegram.org"}) {
            check(!ColgramDpiBypass.isDomesticDirectHost(dom),
                    "Telegram domain must NEVER be treated as domestic direct: " + dom);
        }

        // Soft-protect fallback: true for call==null and call.systemWide==true, false for app-only call tunnel
        check(ColgramDpiBypass.shouldUseSoftProtectFallback(null),
                "Self-excluded main listener (call==null) uses soft protect fallback");
        Class<?> clClass = Class.forName("org.colgram.core.ColgramDpiBypass$CallListener");
        Field unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        Object unsafe = unsafeField.get(null);
        Method alloc = unsafe.getClass().getMethod("allocateInstance", Class.class);
        ColgramDpiBypass.CallListener sysCall = (ColgramDpiBypass.CallListener) alloc.invoke(unsafe, clClass);
        ColgramDpiBypass.CallListener voipCall = (ColgramDpiBypass.CallListener) alloc.invoke(unsafe, clClass);
        Field swField = clClass.getDeclaredField("systemWide");
        swField.setAccessible(true);
        swField.setBoolean(sysCall, true);
        swField.setBoolean(voipCall, false);
        check(ColgramDpiBypass.shouldUseSoftProtectFallback(sysCall),
                "System-wide CallListener (self-excluded UID) MUST use soft protect fallback for stock Telegram");
        check(!ColgramDpiBypass.shouldUseSoftProtectFallback(voipCall),
                "App-scoped VoIP call tunnel MUST remain fail-closed when protect() returns false");

        // CG40 Masque/WARP package scope: do NOT disallow own package (native fds use VpnService.protect) or stock TG
        check(!ColgramMasqueVpnService.shouldDisallowPackage("org.colgram.messenger", "org.colgram.messenger"),
                "CG40: WARP VPN must NOT disallow Colgram own package because native fds are protected");
        for (String stockTg : new String[]{
                "org.telegram.messenger", "org.telegram.messenger.web", "org.telegram.messenger.beta",
                "org.telegram.plus", "tw.nekomimi.nekogram", "com.radolyn.ayugram"
        }) {
            check(!ColgramMasqueVpnService.shouldDisallowPackage("org.colgram.messenger", stockTg),
                    "WARP VPN must keep stock Telegram included: " + stockTg);
        }
    }

    private static byte[] buildQuicInitialPayload() {
        byte[] dcid = {1, 2, 3, 4, 5, 6, 7, 8};
        byte[] scid = {0x11, 0x22, 0x33, 0x44};
        byte[] p = new byte[1 + 4 + 1 + dcid.length + 1 + scid.length + 16];
        p[0] = (byte) 0xC3;
        p[4] = 0x01; // QUIC v1
        p[5] = (byte) dcid.length;
        System.arraycopy(dcid, 0, p, 6, dcid.length);
        p[6 + dcid.length] = (byte) scid.length;
        System.arraycopy(scid, 0, p, 7 + dcid.length, scid.length);
        return p;
    }

    private static byte[] buildStunBindingRequest() {
        byte[] p = new byte[20];
        p[0] = 0x00; p[1] = 0x01; // Binding Request
        p[4] = 0x21; p[5] = 0x12; p[6] = (byte) 0xA4; p[7] = 0x42; // RFC 5389 Magic Cookie
        return p;
    }

    private static byte[] wrapIpv4Udp(byte[] srcIp, byte[] dstIp, int srcPort, int dstPort, byte[] payload) {
        int udpLen = 8 + payload.length;
        int totalLen = 20 + udpLen;
        byte[] pkt = new byte[totalLen];
        pkt[0] = 0x45;
        pkt[2] = (byte) ((totalLen >>> 8) & 0xFF);
        pkt[3] = (byte) (totalLen & 0xFF);
        pkt[8] = 64;
        pkt[9] = 17;
        System.arraycopy(srcIp, 0, pkt, 12, 4);
        System.arraycopy(dstIp, 0, pkt, 16, 4);
        pkt[20] = (byte) ((srcPort >>> 8) & 0xFF);
        pkt[21] = (byte) (srcPort & 0xFF);
        pkt[22] = (byte) ((dstPort >>> 8) & 0xFF);
        pkt[23] = (byte) (dstPort & 0xFF);
        pkt[24] = (byte) ((udpLen >>> 8) & 0xFF);
        pkt[25] = (byte) (udpLen & 0xFF);
        System.arraycopy(payload, 0, pkt, 28, payload.length);
        return pkt;
    }

    private static byte[] wrapIpv6Udp(byte[] srcIp, byte[] dstIp, int srcPort, int dstPort, byte[] payload) {
        int udpLen = 8 + payload.length;
        byte[] pkt = new byte[40 + udpLen];
        pkt[0] = 0x60;
        pkt[4] = (byte) ((udpLen >>> 8) & 0xFF);
        pkt[5] = (byte) (udpLen & 0xFF);
        pkt[6] = 17;
        pkt[7] = 64;
        System.arraycopy(srcIp, 0, pkt, 8, 16);
        System.arraycopy(dstIp, 0, pkt, 24, 16);
        pkt[40] = (byte) ((srcPort >>> 8) & 0xFF);
        pkt[41] = (byte) (srcPort & 0xFF);
        pkt[42] = (byte) ((dstPort >>> 8) & 0xFF);
        pkt[43] = (byte) (dstPort & 0xFF);
        pkt[44] = (byte) ((udpLen >>> 8) & 0xFF);
        pkt[45] = (byte) (udpLen & 0xFF);
        System.arraycopy(payload, 0, pkt, 48, payload.length);
        return pkt;
    }

    private static void testQuicRejectorNeverDropsTelegramVoipOrStunUdp() throws Exception {
        byte[] src4 = {10, 0, 0, 2};
        byte[] src6 = InetAddress.getByName("2001:db8::2").getAddress();
        byte[] quicLike = buildQuicInitialPayload();
        byte[] shortVoip = {0x41, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08};
        byte[] stun = buildStunBindingRequest();

        // EVERY Telegram DC IPv4 CIDR must NEVER be dropped on UDP/443 (neither long-header nor short-header!)
        String[] tgV4Destinations = {
                "149.154.160.1", "149.154.167.51", "149.154.175.50",
                "91.108.4.5", "91.108.8.5", "91.108.12.5", "91.108.16.5", "91.108.20.5", "91.108.56.130",
                "95.161.64.10", "95.161.76.100"
        };
        for (String ip : tgV4Destinations) {
            byte[] dst4 = InetAddress.getByName(ip).getAddress();
            check(ColgramQuicRejector.isTelegramDcAddress(dst4), "isTelegramDcAddress must be true for " + ip);
            byte[] pLong = wrapIpv4Udp(src4, dst4, 54000, 443, quicLike);
            byte[] pShort = wrapIpv4Udp(src4, dst4, 54000, 443, shortVoip);
            byte[] pVoip = wrapIpv4Udp(src4, dst4, 54000, 599, shortVoip);
            check(ColgramQuicRejector.buildSyntheticTunRejectPacket(pLong, pLong.length) == null,
                    "QuicRejector MUST NOT reject Telegram IPv4 UDP/443 (long-header-like) to " + ip);
            check(ColgramQuicRejector.buildSyntheticTunRejectPacket(pShort, pShort.length) == null,
                    "QuicRejector MUST NOT send ICMP Port Unreachable for Telegram IPv4 UDP/443 to " + ip);
            check(ColgramQuicRejector.buildSyntheticTunRejectPacket(pVoip, pVoip.length) == null,
                    "QuicRejector MUST NOT reject Telegram VoIP UDP/599 to " + ip);
        }

        // EVERY Telegram DC IPv6 CIDR must NEVER be dropped on UDP/443
        String[] tgV6Destinations = {
                "2001:67c:4e8:f002::a", "2001:67c:4e8:f004::a",
                "2001:b28:f23c::1", "2001:b28:f23d:f001::a", "2001:b28:f23f:f005::a"
        };
        for (String ip : tgV6Destinations) {
            byte[] dst6 = InetAddress.getByName(ip).getAddress();
            check(ColgramQuicRejector.isTelegramDcAddress(dst6), "isTelegramDcAddress must be true for " + ip);
            byte[] pLong = wrapIpv6Udp(src6, dst6, 54001, 443, quicLike);
            byte[] pShort = wrapIpv6Udp(src6, dst6, 54001, 443, shortVoip);
            check(ColgramQuicRejector.buildSyntheticTunRejectPacket(pLong, pLong.length) == null,
                    "QuicRejector MUST NOT reject Telegram IPv6 UDP/443 to " + ip);
            check(ColgramQuicRejector.buildSyntheticTunRejectPacket(pShort, pShort.length) == null,
                    "QuicRejector MUST NOT send ICMPv6 Port Unreachable for Telegram IPv6 UDP/443 to " + ip);
        }

        // STUN Binding Request on UDP/443 to ANY VoIP relay IP must NEVER be dropped
        check(ColgramQuicRejector.isStunPacket(stun, 0, stun.length), "isStunPacket must detect RFC 5389 STUN");
        byte[] nonTgIp4 = InetAddress.getByName("142.250.74.46").getAddress();
        byte[] stunPkt4 = wrapIpv4Udp(src4, nonTgIp4, 54002, 443, stun);
        check(ColgramQuicRejector.buildSyntheticTunRejectPacket(stunPkt4, stunPkt4.length) == null,
                "QuicRejector MUST NOT reject STUN UDP/443");

        // Telegram VoIP domain exemption helper
        check(ColgramQuicRejector.isTelegramVoipExemptHost("telegram.org"), "telegram.org exempt");
        check(ColgramQuicRejector.isTelegramVoipExemptHost("voip.telegram.org"), "*.telegram.org exempt");
        check(ColgramQuicRejector.isTelegramVoipExemptHost("149.154.167.51"), "DC2 IP exempt");
        check(!ColgramQuicRejector.isTelegramVoipExemptHost("www.youtube.com"), "YouTube NOT exempt");

        // Sanity: non-Telegram YouTube/Google QUIC/443 STILL gets instant synthetic VN reply!
        byte[] ytQuic4 = wrapIpv4Udp(src4, nonTgIp4, 54003, 443, quicLike);
        byte[] ytReply = ColgramQuicRejector.buildSyntheticTunRejectPacket(ytQuic4, ytQuic4.length);
        check(ytReply != null && (ytReply[9] & 0xFF) == 17,
                "Non-Telegram YouTube QUIC/443 must still receive instant QUIC Version Negotiation");
    }
}
