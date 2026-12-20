package org.colgram.core;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-JVM verification suite for Colgram CG35 Track 1:
 * - Universal Polymorphic Bypass & Per-Network Sticky Winner Cache
 * - NetPulse-Parity Post-Quantum ML-KEM Segment-1+2 TLS Split & <0.2ms Synthetic QUIC Rejection
 * - Main-DC Messaging Priority, Buffer Pooling, Zero-Spin Thermal/Battery Guards & Zero-Reconnect Stability
 * - Ultra-Low Traffic Saver + Non-Negotiable Anti-Delete Media Exemption
 * - Infinite Storage + Anti-Delete Pin/Eviction Lock + Bulk Dialog Unpin + Unlimited Cloud Vault
 */
public final class ColgramCg35NetThermalTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg35NetThermalTest failed [" + checks + "]: " + msg);
        }
    }

    private static final class DummySocket extends Socket {
        private final AtomicBoolean closedFlag = new AtomicBoolean(false);

        @Override
        public synchronized void close() {
            closedFlag.set(true);
        }

        @Override
        public boolean isClosed() {
            return closedFlag.get();
        }
    }

    private static final class DummyCloseable implements Closeable {
        @Override
        public void close() {}
    }

    public static void main(String[] args) throws Exception {
        testNetworkWinnerCacheStickyAndInstantDemotion();
        testPostQuantumMlKemSegment1And2TlsSplit();
        testQuicZeroLagRejectionIpv4AndIpv6();
        testMainDcPriorityEvictionAndThermalPools();
        testZeroReconnectLoopAndOfflineWatchdogGuard();
        testTrafficSaverWithNonNegotiableAntiDeleteExemption();
        testInfiniteStorageAntiDeletePinLockBulkUnpinAndCloudVault();
        System.out.println("ColgramCg35NetThermalTest: ALL " + checks + " CHECKS PASSED");
    }

    private static void testNetworkWinnerCacheStickyAndInstantDemotion() {
        ColgramNetworkWinnerCache.resetForTest();
        try {
            String fpWifi = ColgramNetworkWinnerCache.buildFingerprint(false, false, "wlan0", "gw-home");
            String fpLte = ColgramNetworkWinnerCache.buildFingerprint(true, false, "rmnet_data0", "cell-mts");
            String fpVpn = ColgramNetworkWinnerCache.buildFingerprint(false, true, "tun0", "wg");
            check(fpWifi.startsWith("wifi:wlan0:"), "Wi-Fi fingerprint format: " + fpWifi);
            check(fpLte.startsWith("cell:rmnet_data0:"), "Cell fingerprint format: " + fpLte);
            check(fpVpn.startsWith("vpn:tun0:"), "VPN fingerprint format: " + fpVpn);
            check(!fpWifi.equals(fpLte) && !fpLte.equals(fpVpn), "Fingerprints must be distinct");

            // Record distinct sticky winners per network
            ColgramNetworkWinnerCache.setActiveFingerprint(fpWifi);
            ColgramNetworkWinnerCache.recordWssWin(fpWifi, 12, 2, "149.154.167.220", 42);
            ColgramNetworkWinnerCache.recordDesyncWin(fpWifi, ColgramDpiBypass.STRATEGY_SPLIT_1, 35);

            ColgramNetworkWinnerCache.setActiveFingerprint(fpLte);
            ColgramNetworkWinnerCache.recordWssWin(fpLte, 13, 1, "149.154.170.100", 88);
            ColgramNetworkWinnerCache.recordDesyncWin(fpLte, ColgramDpiBypass.STRATEGY_NATIVE_MULTI_SPLIT_TLSREC, 90);

            // Returning to Wi-Fi restores exact Wi-Fi sticky winner without probing
            ColgramNetworkWinnerCache.Winner restoredWifi = ColgramNetworkWinnerCache.setActiveFingerprint(fpWifi);
            check(restoredWifi != null && restoredWifi.hasWssWin(), "Wi-Fi sticky winner restored");
            check(restoredWifi.wsFragMode == 12 && "149.154.167.220".equals(restoredWifi.wsEdgeIp),
                    "Wi-Fi WSS mode & edge preserved");
            check(restoredWifi.desyncStrategy == ColgramDpiBypass.STRATEGY_SPLIT_1,
                    "Wi-Fi desync strategy preserved");

            // Instant demotion on RST clears failing mode immediately while keeping desync strategy intact
            ColgramNetworkWinnerCache.demoteActiveWssFragMode(12);
            ColgramNetworkWinnerCache.Winner afterDemote = ColgramNetworkWinnerCache.getActiveWinner();
            check(afterDemote != null && !afterDemote.hasWssWin() && afterDemote.wsFragMode == -1,
                    "demoteActiveWssFragMode must immediately clear failed mode");
            check(afterDemote.desyncStrategy == ColgramDpiBypass.STRATEGY_SPLIT_1,
                    "demoteActiveWssFragMode must preserve unaffected desync strategy");

            ColgramNetworkWinnerCache.demoteActiveDesyncStrategy(ColgramDpiBypass.STRATEGY_SPLIT_1);
            check(ColgramNetworkWinnerCache.getActiveWinner().desyncStrategy == -1,
                    "demoteActiveDesyncStrategy must clear failed strategy");

            // LTE winner remains completely untouched
            ColgramNetworkWinnerCache.Winner lteStillGood = ColgramNetworkWinnerCache.getWinner(fpLte);
            check(lteStillGood != null && lteStillGood.wsFragMode == 13
                    && lteStillGood.desyncStrategy == ColgramDpiBypass.STRATEGY_NATIVE_MULTI_SPLIT_TLSREC,
                    "LTE sticky winner must be isolated from Wi-Fi demotion");

            // Bounded LRU (32 max entries)
            for (int i = 0; i < 45; i++) {
                String fp = "wifi:wlan0:net" + i;
                ColgramNetworkWinnerCache.recordWssWin(fp, 2, 0, "149.154.167.220", 30);
            }
            check(ColgramNetworkWinnerCache.size() <= 32,
                    "Winner cache must stay strictly bounded <= 32 entries");
        } finally {
            ColgramNetworkWinnerCache.resetForTest();
        }
    }

    /** Builds a synthetic RFC 8446 TLS 1.3 Post-Quantum X25519MLKEM768 ClientHello (~1620 bytes) with SNI after keyshare. */
    private static byte[] buildPostQuantumClientHello(String host) {
        ByteArrayOutputStream ext = new ByteArrayOutputStream();
        // 1. KeyShare extension (0x0033) with X25519MLKEM768 (0x11EC) + 1216-byte keyshare
        int keyShareBytes = 1216;
        int ksEntryLen = 4 + keyShareBytes;
        int ksListLen = 2 + ksEntryLen;
        writeU16(ext, 0x0033);
        writeU16(ext, ksListLen);
        writeU16(ext, ksEntryLen);
        writeU16(ext, 0x11EC); // X25519MLKEM768
        writeU16(ext, keyShareBytes);
        for (int i = 0; i < keyShareBytes; i++) {
            ext.write((byte) (i * 31 + 7));
        }
        // 2. SNI extension (0x0000) placed AFTER ML-KEM keyshare (past offset 1250!)
        byte[] hostBytes = host.getBytes(StandardCharsets.US_ASCII);
        int sniListLen = 1 + 2 + hostBytes.length;
        writeU16(ext, 0x0000);
        writeU16(ext, 2 + sniListLen);
        writeU16(ext, sniListLen);
        ext.write(0x00); // host_name
        writeU16(ext, hostBytes.length);
        ext.write(hostBytes, 0, hostBytes.length);

        byte[] extBytes = ext.toByteArray();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeU16(body, 0x0303); // legacy_version TLS 1.2
        for (int i = 0; i < 32; i++) body.write((byte) (0xA0 + i)); // random
        body.write(0); // session_id_len = 0
        writeU16(body, 4); // cipher_suites len
        writeU16(body, 0x1301);
        writeU16(body, 0x1302);
        body.write(1); // compression methods len
        body.write(0); // null compression
        writeU16(body, extBytes.length);
        body.write(extBytes, 0, extBytes.length);

        byte[] bodyBytes = body.toByteArray();
        int hsLen = 4 + bodyBytes.length;
        ByteArrayOutputStream rec = new ByteArrayOutputStream();
        rec.write(0x16); // Handshake
        rec.write(0x03);
        rec.write(0x01); // TLS 1.0 record header
        writeU16(rec, hsLen);
        rec.write(0x01); // ClientHello
        rec.write((bodyBytes.length >>> 16) & 0xFF);
        rec.write((bodyBytes.length >>> 8) & 0xFF);
        rec.write(bodyBytes.length & 0xFF);
        rec.write(bodyBytes, 0, bodyBytes.length);
        return rec.toByteArray();
    }

    private static void writeU16(ByteArrayOutputStream out, int v) {
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void testPostQuantumMlKemSegment1And2TlsSplit() throws Exception {
        String host = "rr1---sn-4g5e6nzz.googlevideo.com";
        byte[] pqHello = buildPostQuantumClientHello(host);
        check(pqHello.length > 1280, "Synthetic PQ ClientHello must exceed 1280B MTU: " + pqHello.length);
        check(ColgramTlsMimic.isPostQuantumClientHello(pqHello, pqHello.length),
                "isPostQuantumClientHello must detect X25519MLKEM768 ClientHello");

        int[] sniSpan = ColgramTlsMimic.findTlsSniSpan(pqHello, pqHello.length);
        check(sniSpan != null && sniSpan[0] > 1200,
                "SNI must be parsed accurately even after 1216B ML-KEM keyshare");

        byte[][] recs = ColgramTlsMimic.splitPostQuantumTlsRecords(pqHello, pqHello.length);
        check(recs != null && recs.length >= 2,
                "splitPostQuantumTlsRecords must emit >= 2 RFC 8446 records");

        ByteArrayOutputStream reassembled = new ByteArrayOutputStream();
        for (int i = 0; i < recs.length; i++) {
            byte[] r = recs[i];
            check(r.length >= 6 && r.length <= 1280,
                    "Every PQ TLS record must fit inside 1280B TUN MTU (rec " + i + " len=" + r.length + ")");
            check(r[0] == 0x16 && r[1] == 0x03, "Valid TLS Handshake record header");
            int declared = ((r[3] & 0xFF) << 8) | (r[4] & 0xFF);
            check(declared == r.length - 5, "Record length header must match exact payload");
            String asAscii = new String(r, 5, declared, StandardCharsets.ISO_8859_1);
            check(!asAscii.contains(host),
                    "Full SNI hostname must NEVER appear intact inside any single split record");
            reassembled.write(r, 5, declared);
        }
        byte[] origPayload = Arrays.copyOfRange(pqHello, 5, pqHello.length);
        check(Arrays.equals(origPayload, reassembled.toByteArray()),
                "Reassembled PQ TLS record payloads must match original ClientHello byte-for-byte");

        ByteArrayOutputStream wireOut = new ByteArrayOutputStream();
        check(ColgramDpiBypass.writePostQuantumTlsSplit(wireOut, pqHello, pqHello.length),
                "ColgramDpiBypass.writePostQuantumTlsSplit must succeed on PQ ClientHello");
        check(wireOut.size() > pqHello.length,
                "PQ TLS split output must carry extra 5-byte TLS record headers");
    }

    private static byte[] buildQuicInitialPayload(byte[] dcid, byte[] scid) {
        byte[] out = new byte[1 + 4 + 1 + dcid.length + 1 + scid.length + 12];
        out[0] = (byte) 0xC3; // Long Header Initial
        out[1] = 0x00; out[2] = 0x00; out[3] = 0x00; out[4] = 0x01; // QUIC v1
        out[5] = (byte) dcid.length;
        System.arraycopy(dcid, 0, out, 6, dcid.length);
        int p = 6 + dcid.length;
        out[p++] = (byte) scid.length;
        System.arraycopy(scid, 0, out, p, scid.length);
        return out;
    }

    private static byte[] wrapIpv4UdpPacket(byte[] srcIp, byte[] dstIp, int srcPort, int dstPort, byte[] payload) {
        int udpLen = 8 + payload.length;
        int totalLen = 20 + udpLen;
        byte[] pkt = new byte[totalLen];
        pkt[0] = 0x45;
        pkt[2] = (byte) ((totalLen >>> 8) & 0xFF);
        pkt[3] = (byte) (totalLen & 0xFF);
        pkt[8] = 64;
        pkt[9] = 17; // UDP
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

    private static byte[] wrapIpv6UdpPacket(byte[] srcIp, byte[] dstIp, int srcPort, int dstPort, byte[] payload) {
        int udpLen = 8 + payload.length;
        byte[] pkt = new byte[40 + udpLen];
        pkt[0] = 0x60;
        pkt[4] = (byte) ((udpLen >>> 8) & 0xFF);
        pkt[5] = (byte) (udpLen & 0xFF);
        pkt[6] = 17; // UDP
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

    private static void testQuicZeroLagRejectionIpv4AndIpv6() {
        byte[] dcid = new byte[]{1, 2, 3, 4, 5, 6, 7, 8};
        byte[] scid = new byte[]{0x11, 0x22, 0x33, 0x44};
        byte[] quicInit = buildQuicInitialPayload(dcid, scid);

        check(ColgramQuicRejector.isQuicLongHeader(quicInit, 0, quicInit.length),
                "Must detect QUIC v1 Long Header");
        byte[] vn = ColgramQuicRejector.buildQuicVersionNegotiationPayload(quicInit, 0, quicInit.length);
        check(vn != null && vn.length == 1 + 4 + 1 + scid.length + 1 + dcid.length + 4,
                "QUIC Version Negotiation exact RFC 9000 length");
        check((vn[0] & 0x80) != 0, "VN must have Long Header bit set");
        check(vn[1] == 0 && vn[2] == 0 && vn[3] == 0 && vn[4] == 0,
                "VN Version field must be 0x00000000");
        check((vn[5] & 0xFF) == scid.length, "VN DCID must equal client SCID");
        check(Arrays.equals(Arrays.copyOfRange(vn, 6, 6 + scid.length), scid),
                "VN DCID bytes must swap client SCID");
        int sOff = 6 + scid.length;
        check((vn[sOff] & 0xFF) == dcid.length, "VN SCID must equal client DCID");
        check(Arrays.equals(Arrays.copyOfRange(vn, sOff + 1, sOff + 1 + dcid.length), dcid),
                "VN SCID bytes must swap client DCID");

        // IPv4 TUN QUIC/443 synthetic reply
        byte[] src4 = new byte[]{10, 0, 0, 2};
        byte[] dst4 = new byte[]{(byte) 142, (byte) 250, 74, 46};
        byte[] ip4Req = wrapIpv4UdpPacket(src4, dst4, 54321, 443, quicInit);
        byte[] ip4Reply = ColgramQuicRejector.buildSyntheticTunRejectPacket(ip4Req, ip4Req.length);
        check(ip4Reply != null && ip4Reply.length > 28, "IPv4 QUIC/443 must synthesize inbound TUN reply");
        check((ip4Reply[0] & 0xF0) == 0x40 && (ip4Reply[9] & 0xFF) == 17, "IPv4 UDP reply header");
        check(Arrays.equals(Arrays.copyOfRange(ip4Reply, 12, 16), dst4), "Reply src IP must equal original dst IP");
        check(Arrays.equals(Arrays.copyOfRange(ip4Reply, 16, 20), src4), "Reply dst IP must equal original src IP");
        int rSrcPort = ((ip4Reply[20] & 0xFF) << 8) | (ip4Reply[21] & 0xFF);
        int rDstPort = ((ip4Reply[22] & 0xFF) << 8) | (ip4Reply[23] & 0xFF);
        check(rSrcPort == 443 && rDstPort == 54321, "Reply ports must swap 443 -> clientPort");

        // IPv4 ICMP Port Unreachable fallback for non-long-header UDP/443
        byte[] shortHdr = new byte[]{0x40, 1, 2, 3, 4, 5, 6, 7};
        byte[] ip4Short = wrapIpv4UdpPacket(src4, dst4, 54321, 443, shortHdr);
        byte[] icmp4 = ColgramQuicRejector.buildSyntheticTunRejectPacket(ip4Short, ip4Short.length);
        check(icmp4 != null && (icmp4[9] & 0xFF) == 1 && (icmp4[20] & 0xFF) == 3 && (icmp4[21] & 0xFF) == 3,
                "Short-header UDP/443 must synthesize ICMPv4 Type 3 Code 3 Port Unreachable");

        // Non-443 UDP (e.g. Discord Voice / Game UDP) must NEVER be touched!
        byte[] voiceReq = wrapIpv4UdpPacket(src4, dst4, 54321, 50002, quicInit);
        check(ColgramQuicRejector.buildSyntheticTunRejectPacket(voiceReq, voiceReq.length) == null,
                "Non-443 UDP (Discord Voice / Calls / Games) must NEVER be rejected");

        // IPv6 TUN QUIC/443 synthetic reply
        byte[] src6 = new byte[]{0x20, 0x01, 0x0d, (byte) 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2};
        byte[] dst6 = new byte[]{0x2a, 0x00, 0x14, 0x50, 0x40, 0x10, 0x0c, 0x08, 0, 0, 0, 0, 0, 0, 0, 0x65};
        byte[] ip6Req = wrapIpv6UdpPacket(src6, dst6, 51111, 443, quicInit);
        byte[] ip6Reply = ColgramQuicRejector.buildSyntheticTunRejectPacket(ip6Req, ip6Req.length);
        check(ip6Reply != null && (ip6Reply[0] & 0xF0) == 0x60 && (ip6Reply[6] & 0xFF) == 17,
                "IPv6 QUIC/443 must synthesize inbound IPv6 UDP Version Negotiation");
        check(Arrays.equals(Arrays.copyOfRange(ip6Reply, 8, 24), dst6), "IPv6 reply src == original dst");
        check(Arrays.equals(Arrays.copyOfRange(ip6Reply, 24, 40), src6), "IPv6 reply dst == original src");

        byte[] ip6Short = wrapIpv6UdpPacket(src6, dst6, 51111, 443, shortHdr);
        byte[] icmp6 = ColgramQuicRejector.buildSyntheticTunRejectPacket(ip6Short, ip6Short.length);
        check(icmp6 != null && (icmp6[6] & 0xFF) == 58 && (icmp6[40] & 0xFF) == 1 && (icmp6[41] & 0xFF) == 4,
                "Short-header IPv6 UDP/443 must synthesize ICMPv6 Type 1 Code 4 Port Unreachable");
    }

    private static void testMainDcPriorityEvictionAndThermalPools() throws Exception {
        ColgramDpiBypass.closeAllActiveSessions();
        DummySocket mainCli = new DummySocket();
        DummySocket mediaCli = new DummySocket();
        DummySocket nonTgCli = new DummySocket();
        DummyCloseable up = new DummyCloseable();
        long now = 100_000L;
        try {
            ColgramDpiBypass.ActiveSession mainSess = ColgramDpiBypass.registerActiveSessionAt(mainCli, up, true, true, now);
            ColgramDpiBypass.ActiveSession mediaSess = ColgramDpiBypass.registerActiveSessionAt(mediaCli, up, true, false, now);
            ColgramDpiBypass.ActiveSession nonTgSess = ColgramDpiBypass.registerActiveSessionAt(nonTgCli, up, false, false, now);

            int mainTier = ColgramDpiBypass.sessionEvictTierForTest(mainSess, now + 1000L);
            int mediaTier = ColgramDpiBypass.sessionEvictTierForTest(mediaSess, now + 1000L);
            int nonTgTier = ColgramDpiBypass.sessionEvictTierForTest(nonTgSess, now + 1000L);
            check(mainTier < mediaTier, "Main DC must ALWAYS have strictly lower eviction tier than bulk Media DC ("
                    + mainTier + " vs " + mediaTier + ")");
            check(mediaTier < nonTgTier, "Telegram Media DC must have lower eviction tier than non-Telegram ("
                    + mediaTier + " vs " + nonTgTier + ")");
        } finally {
            ColgramDpiBypass.closeAllActiveSessions();
        }

        check(ColgramDpiBypass.BULK_MEDIA_DIAL_CAP == 24, "BULK_MEDIA_DIAL_CAP must bound media bursts cleanly to 24 (burst 48)");
        check(ColgramDpiBypass.TCP_IO_BUFFER_BYTES == 262_144, "Socket buffers must be tuned to 256 KB");

        // Pooled 16KB first-reply buffer reuse
        byte[] b1 = ColgramDpiBypass.borrowFirstReplyBuffer();
        check(b1 != null && b1.length == 16384, "borrowFirstReplyBuffer must return 16KB array");
        ColgramDpiBypass.recycleFirstReplyBuffer(b1);
        byte[] b2 = ColgramDpiBypass.borrowFirstReplyBuffer();
        check(b1 == b2, "borrowFirstReplyBuffer must reuse recycled array (zero GC churn)");
        ColgramDpiBypass.recycleFirstReplyBuffer(b2);

        // Catalog bypass wait/notify wakes immediately on release (no 15ms busy-poll spin!)
        check(ColgramDpiBypass.acquireCatalogBypassSlot(true, 200L), "Passive slot 1 acquired");
        check(ColgramDpiBypass.acquireCatalogBypassSlot(true, 200L), "Passive slot 2 acquired");
        CountDownLatch acquired3 = new CountDownLatch(1);
        Thread waiter = new Thread(() -> {
            if (ColgramDpiBypass.acquireCatalogBypassSlot(true, 1000L)) {
                acquired3.countDown();
                ColgramDpiBypass.releaseCatalogBypassSlot();
            }
        });
        waiter.start();
        Thread.sleep(20L);
        ColgramDpiBypass.releaseCatalogBypassSlot();
        check(acquired3.await(500L, TimeUnit.MILLISECONDS),
                "Waiting catalog bypass caller must wake immediately on notifyAll");
        ColgramDpiBypass.releaseCatalogBypassSlot();

        // Anti-spin backoff in ColgramMasqueVpnService
        check(ColgramMasqueVpnService.computeReceiveEmptyBackoffMs(0) == 0L, "Active traffic backoff == 0ms");
        check(ColgramMasqueVpnService.computeReceiveEmptyBackoffMs(1) == 0L, "First empty poll backoff == 0ms");
        check(ColgramMasqueVpnService.computeReceiveEmptyBackoffMs(2) == 2L, "Short idle backoff == 2ms");
        check(ColgramMasqueVpnService.computeReceiveEmptyBackoffMs(4) == 8L, "Medium idle backoff == 8ms");
        check(ColgramMasqueVpnService.computeReceiveEmptyBackoffMs(8) == 20L, "Deep idle backoff == 20ms");
        check(ColgramMasqueVpnService.computeReceiveEmptyBackoffMs(12) == 50L, "Sleep idle backoff == 50ms");
    }

    private static void testZeroReconnectLoopAndOfflineWatchdogGuard() {
        check(ColgramProxyManager.MIN_WATCHDOG_FORCE_RECONNECT_COOLDOWN_MS == 35_000L,
                "Watchdog force-reconnect cooldown must be 35s");

        // Offline / background / screen-off / WARP must skip watchdog ticks completely
        check(ColgramProxyManager.shouldSkipWatchdogTick(false, true, true, true),
                "Offline network must skip watchdog tick");
        check(ColgramProxyManager.shouldSkipWatchdogTick(false, false, false, true),
                "Background app must skip watchdog tick");
        check(ColgramProxyManager.shouldSkipWatchdogTick(false, true, false, false),
                "Screen-off must skip watchdog tick");
        check(ColgramProxyManager.shouldSkipWatchdogTick(true, true, false, true),
                "WARP active must skip watchdog tick");
        check(!ColgramProxyManager.shouldSkipWatchdogTick(false, true, false, true),
                "Foreground online screen-on non-WARP allows watchdog tick");

        // Live Main DC or recent RX or within 35s cooldown suppresses destructive reconnect loop
        check(ColgramProxyManager.shouldSuppressWatchdogForceReconnect(true, false, 0L, 100_000L),
                "Live Main-DC session must suppress destructive force reconnect");
        check(ColgramProxyManager.shouldSuppressWatchdogForceReconnect(false, true, 0L, 100_000L),
                "Recent RX traffic must suppress destructive force reconnect");
        check(ColgramProxyManager.shouldSuppressWatchdogForceReconnect(false, false, 80_000L, 100_000L),
                "Within 35s cooldown must suppress destructive force reconnect");
        check(!ColgramProxyManager.shouldSuppressWatchdogForceReconnect(false, false, 50_000L, 100_000L),
                "Genuine dead stall after >=35s cooldown allows recovery");

        // Network offline flag getter/setter
        try {
            ColgramProxyManager.setNetworkOfflineForTest(true);
            check(ColgramProxyManager.isNetworkOffline(), "isNetworkOffline() reflects offline state");
        } finally {
            ColgramProxyManager.setNetworkOfflineForTest(false);
        }
    }

    private static void testTrafficSaverWithNonNegotiableAntiDeleteExemption() {
        ColgramTrafficSaver.resetForTest();
        try {
            ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_SMART);
            check(ColgramTrafficSaver.isPreserveAntiDeleteMedia(),
                    "preserveAntiDeleteMedia must default to true");

            // 1. Wasteful background traffic in channels/stories/GIFs MUST be blocked and metered
            check(ColgramTrafficSaver.shouldBlockAutoDownload(
                    ColgramTrafficSaver.MEDIA_VIDEO, 15L * 1024L * 1024L, false, true, false, false, true),
                    "SMART mode must block 15MB channel video auto-download");
            check(ColgramTrafficSaver.shouldBlockStoryPreload(true, 6L * 1024L * 1024L, false),
                    "SMART mode must block story video preload");
            check(ColgramTrafficSaver.shouldBlockAutoDownload(
                    ColgramTrafficSaver.MEDIA_GIF, 2L * 1024L * 1024L, true, true, false, false, true),
                    "SMART mode must block 2MB large GIF auto-download");
            check(ColgramTrafficSaver.shouldBlockAutoDownload(
                    ColgramTrafficSaver.MEDIA_PROFILE_VIDEO, 3L * 1024L * 1024L, true, true, false, false, true),
                    "SMART mode must block profile video auto-download");
            check(ColgramTrafficSaver.getSavedBytesTotal(null) >= 20L * 1024L * 1024L,
                    "Saved traffic bytes must be accurately accumulated");
            check(ColgramTrafficSaver.formatSavedSummary(null).contains("МБ"),
                    "formatSavedSummary must render human MB label");

            // 2. Visible chat avatars and News thumbnails MUST NEVER be blocked even in ULTRA mode!
            ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_ULTRA);
            check(!ColgramTrafficSaver.shouldBlockAutoDownload(
                    ColgramTrafficSaver.MEDIA_AVATAR, 64L * 1024L, false, true, false, false, true),
                    "Avatars must NEVER be blocked even in ULTRA mode");
            check(!ColgramTrafficSaver.shouldBlockAutoDownload(
                    ColgramTrafficSaver.MEDIA_NEWS_THUMB, 128L * 1024L, false, true, false, false, true),
                    "Opened News thumbnails must NEVER be blocked even in ULTRA mode");

            // 3. NON-NEGOTIABLE #1149: Anti-Delete Media Exemption in ULTRA mode on cellular!
            check(!ColgramTrafficSaver.shouldBlockAutoDownload(
                    ColgramTrafficSaver.MEDIA_PHOTO, 1_500_000L, false, false, true, false, true),
                    "Incoming PM photo MUST be exempt when Anti-Delete + preserveAntiDeleteMedia ON");
            check(!ColgramTrafficSaver.shouldBlockAutoDownload(
                    ColgramTrafficSaver.MEDIA_VOICE_AUDIO, 400_000L, false, false, true, false, true),
                    "Incoming PM voice note MUST be exempt for Anti-Delete");
            check(!ColgramTrafficSaver.shouldBlockAutoDownload(
                    ColgramTrafficSaver.MEDIA_ROUND_VIDEO, 3_000_000L, false, false, true, false, true),
                    "Incoming PM round video note (кружок) MUST be exempt for Anti-Delete");
            check(!ColgramTrafficSaver.shouldBlockAutoDownload(
                    ColgramTrafficSaver.MEDIA_VIDEO, 18L * 1024L * 1024L, false, false, true, false, true),
                    "Incoming PM video <= 20MB MUST be exempt for Anti-Delete");
            check(!ColgramTrafficSaver.shouldBlockAutoDownload(
                    ColgramTrafficSaver.MEDIA_PHOTO, 900_000L, false, false, false, true, true),
                    "TTL/view-once media MUST be exempt for Anti-Delete");

            // 45MB PM video is exempt under the lifted 50MB default Anti-Delete cap; >50MB stays blocked
            check(!ColgramTrafficSaver.shouldBlockAutoDownload(
                    ColgramTrafficSaver.MEDIA_VIDEO, 45L * 1024L * 1024L, false, false, true, false, true),
                    "PM video <= 50MB default cap MUST be exempt for Anti-Delete");
            check(ColgramTrafficSaver.shouldBlockAutoDownload(
                    ColgramTrafficSaver.MEDIA_VIDEO, 55L * 1024L * 1024L, false, false, true, false, true),
                    "PM video > 50MB default cap must still be blocked by Traffic Saver");

            // Toggling preserveAntiDeleteMedia OFF disables the exemption cleanly
            ColgramTrafficSaver.setPreserveAntiDeleteMedia(null, false);
            check(ColgramTrafficSaver.shouldBlockAutoDownload(
                    ColgramTrafficSaver.MEDIA_VIDEO, 5L * 1024L * 1024L, false, false, true, false, true),
                    "With preserveAntiDeleteMedia OFF, ULTRA blocks 5MB PM video");

            // Duplicate recent transfer dedup
            long t0 = 500_000L;
            ColgramTrafficSaver.markTransferCompleted("photo_12345.jpg", t0);
            check(ColgramTrafficSaver.isDuplicateRecentTransfer("photo_12345.jpg", 200_000L, t0 + 5_000L),
                    "Duplicate retry within 25s window must be skipped");
            check(!ColgramTrafficSaver.isDuplicateRecentTransfer("photo_12345.jpg", 200_000L, t0 + 30_000L),
                    "Retry after 25s window must be allowed");
        } finally {
            ColgramTrafficSaver.resetForTest();
        }
    }

    private static File writeFileBytes(File f, byte[] data) throws Exception {
        File p = f.getParentFile();
        if (p != null && !p.exists()) p.mkdirs();
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(data);
        }
        return f;
    }

    private static void testInfiniteStorageAntiDeletePinLockBulkUnpinAndCloudVault() throws Exception {
        File tmpRoot = Files.createTempDirectory("cg35_storage_test_").toFile();
        try {
            // 1. Cap presets (including 0 = unlimited) & .tmp purge respecting Anti-Delete pins
            check(Arrays.equals(ColgramInfiniteStorage.getCapPresetsMb(), new int[]{128, 256, 512, 1024, 1536, 2048, 0}),
                    "CAP_PRESETS_MB must be {128, 256, 512, 1024, 1536, 2048, 0}");
            File vaultDir = new File(tmpRoot, "colgram_vault");
            File cacheDir = new File(tmpRoot, "cache");
            ColgramInfiniteStorage.resetForTest();
            ColgramInfiniteStorage.initPinsForDirectory(vaultDir);

            File strayTmp = writeFileBytes(new File(cacheDir, "video_partial.tmp"), new byte[4096]);
            File strayPreload = writeFileBytes(new File(cacheDir, "clip.preload"), new byte[2048]);
            File dialogAFile1 = writeFileBytes(new File(cacheDir, "pm_a_photo.jpg"), new byte[8192]);
            File dialogAArchive = writeFileBytes(new File(tmpRoot, "media_history/pm_a_voice.ogg"), new byte[4096]);
            File dialogBFile = writeFileBytes(new File(cacheDir, "pm_b_round.mp4"), new byte[12288]);

            // Pin Anti-Delete media for Dialog A (1001L, msgs 10 & 11) and Dialog B (2002L, msg 20)
            ColgramInfiniteStorage.pinAntiDeleteMedia(null, 1001L, 10, dialogAFile1);
            ColgramInfiniteStorage.pinAntiDeleteMedia(null, 1001L, 11, dialogAArchive);
            ColgramInfiniteStorage.pinAntiDeleteMedia(null, 2002L, 20, dialogBFile);

            long oldNow = System.currentTimeMillis() + 3600_000L;
            check(ColgramInfiniteStorage.isAntiDeletePinned(dialogAFile1), "Dialog A photo must be pinned");
            check(ColgramStorageCapEnforcer.isProtectedFile(dialogAFile1, Collections.emptySet(), oldNow, false),
                    "ColgramStorageCapEnforcer must protect pinned Anti-Delete file from LRU trim");
            check(ColgramHookHandler.shouldPreventMediaDeletion(dialogAFile1),
                    "ColgramHookHandler must prevent deletion of pinned Anti-Delete file");
            check(ColgramStorageOptimizer.isExcludedFromOptimization(dialogAFile1, Collections.emptySet(), oldNow),
                    "ColgramStorageOptimizer must exclude pinned Anti-Delete file");

            // Partial temp purge removes .tmp/.preload without touching pinned files
            long reclaimedTmp = ColgramInfiniteStorage.purgePartialTempFiles(Collections.singletonList(cacheDir));
            check(reclaimedTmp == 6144L, "purgePartialTempFiles must reclaim exact 6144B .tmp/.preload bytes");
            check(!strayTmp.exists() && !strayPreload.exists(), "Stray temp files deleted");
            check(dialogAFile1.exists() && dialogBFile.exists(), "Pinned Anti-Delete files untouched");

            // Selective unpin of message 10 in Dialog A leaves message 11 and Dialog B pinned
            int releasedOne = ColgramInfiniteStorage.unpinAntiDeleteMessages(null, 1001L, Collections.singleton(10));
            check(releasedOne == 1, "unpinAntiDeleteMessages must release exactly 1 pin");
            check(!ColgramInfiniteStorage.isAntiDeletePinned(dialogAFile1), "Dialog A msg 10 unpinned");
            check(ColgramInfiniteStorage.isAntiDeletePinned(dialogAArchive), "Dialog A msg 11 still pinned");
            check(ColgramInfiniteStorage.isAntiDeletePinned(dialogBFile), "Dialog B still pinned");

            // Bulk dialog unpin for Dialog A releases remaining pin & deletes dedicated /media_history/ copy ONLY
            int releasedRest = ColgramInfiniteStorage.unpinAntiDeleteDialog(null, 1001L);
            check(releasedRest == 1, "unpinAntiDeleteDialog must release remaining Dialog A pin");
            check(!ColgramInfiniteStorage.isAntiDeletePinned(dialogAArchive), "Dialog A msg 11 unpinned");
            check(!dialogAArchive.exists(), "Dedicated /media_history/ copy for Dialog A cleanly deleted");
            check(ColgramInfiniteStorage.isAntiDeletePinned(dialogBFile) && dialogBFile.exists(),
                    "Dialog B pin and file MUST remain 100% untouched");

            // Persistence reload check for Dialog B pin
            ColgramInfiniteStorage.resetForTest();
            ColgramInfiniteStorage.initPinsForDirectory(vaultDir);
            check(ColgramInfiniteStorage.isAntiDeletePinned(dialogBFile),
                    "Pinned Anti-Delete registry must survive restart via GZIP TSV persistence");

            // 2. Unlimited Cloud Vault: SHA-256 dedup, search/filter, automatic local eviction
            ColgramCloudVault.resetForTest();
            ColgramCloudVault.initForDirectory(vaultDir);
            AtomicInteger uploadCalls = new AtomicInteger(0);
            ColgramCloudVault.CloudUploadDelegate mockUploader = (targetDid, file, cat, cap) -> 9000 + uploadCalls.incrementAndGet();

            byte[] videoContent = new byte[16384];
            Arrays.fill(videoContent, (byte) 0x5A);
            File upload1 = writeFileBytes(new File(tmpRoot, "vacation_clip.mp4"), videoContent);
            File upload1Dup = writeFileBytes(new File(tmpRoot, "vacation_clip_copy.mp4"), videoContent);
            File upload2 = writeFileBytes(new File(tmpRoot, "invoice_2026.pdf"), "PDF-TEST-DATA".getBytes(StandardCharsets.UTF_8));

            ColgramCloudVault.VaultItem v1 = ColgramCloudVault.uploadAndEvictLocalSync(
                    null, upload1, ColgramCloudVault.CAT_VIDEO, "vacation summer", mockUploader);
            check(v1 != null && v1.cloudMsgId == 9001 && v1.evictedLocally,
                    "Cloud Vault upload must succeed and auto-evict local copy");
            check(!upload1.exists(), "Local copy must be evicted after cloud upload (0 MB phone bloat)");
            check(uploadCalls.get() == 1, "Exactly 1 cloud upload invoked");

            // Identical content deduplicates via SHA-256 without second cloud upload and evicts duplicate
            ColgramCloudVault.VaultItem v1Dup = ColgramCloudVault.uploadAndEvictLocalSync(
                    null, upload1Dup, ColgramCloudVault.CAT_VIDEO, "dup", mockUploader);
            check(v1Dup != null && v1Dup.cloudMsgId == 9001, "Duplicate content must dedup to existing cloudMsgId");
            check(uploadCalls.get() == 1, "SHA-256 dedup must NOT upload identical file twice");
            check(!upload1Dup.exists(), "Duplicate local copy also evicted cleanly");

            ColgramCloudVault.VaultItem v2 = ColgramCloudVault.uploadAndEvictLocalSync(
                    null, upload2, ColgramCloudVault.CAT_FILE, "work finance", mockUploader);
            check(v2 != null && v2.cloudMsgId == 9002 && !upload2.exists(),
                    "Second file uploaded & evicted cleanly");

            List<ColgramCloudVault.VaultItem> videos = ColgramCloudVault.search(null, "vacation", ColgramCloudVault.CAT_VIDEO);
            check(videos.size() == 1 && "vacation_clip.mp4".equals(videos.get(0).fileName),
                    "Cloud Vault search + category filter must match video");
            List<ColgramCloudVault.VaultItem> pdfs = ColgramCloudVault.search(null, "finance", ColgramCloudVault.CAT_FILE);
            check(pdfs.size() == 1 && "invoice_2026.pdf".equals(pdfs.get(0).fileName),
                    "Cloud Vault tag search must match PDF");

            ColgramCloudVault.VaultStats stats = ColgramCloudVault.getStats(null);
            check(stats.itemCount == 2 && stats.totalCloudBytes == 16384L + 13L && stats.localFootprintBytes == 0L,
                    "Cloud Vault stats must show 2 cloud items and 0B local footprint");

            // Reload persistence check
            ColgramCloudVault.resetForTest();
            ColgramCloudVault.initForDirectory(vaultDir);
            check(ColgramCloudVault.getStats(null).itemCount == 2,
                    "Cloud Vault GZIP index must persist across restarts");
        } finally {
            ColgramInfiniteStorage.resetForTest();
            ColgramCloudVault.resetForTest();
            deleteRec(tmpRoot);
        }
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) deleteRec(k);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
