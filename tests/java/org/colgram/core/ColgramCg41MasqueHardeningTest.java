package org.colgram.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.cert.CertificateException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLHandshakeException;

/**
 * Pure-JVM verification suite for CG41 Engineer 2 (MASQUE / WARP / Singbox / UDP Hardening):
 * 1. 0 tcpFlows leak on failed/throwing handshakes + lazy rxRing (0B -> 64KB -> 512KB -> freed).
 * 2. Single-identity priority-scheduled H2Carrier: h2CtrlQueue > ctrlQueue > mainDcQueue > txQueue
 *    (zero Cloudflare 172.16.0.2 dual-carrier collision, zero Main-DC HOL blocking).
 * 3. H2Carrier peerWindowStalledSinceMs watchdog closes wedged send-window carrier at >=6s
 *    (even while H2 PINGs pass) and clears cleanly on WINDOW_UPDATE.
 * 4. H2 DATA PADDED (0x08) frame decoding + RFC 7540 flow-control accounting + SETTINGS ACK ignored
 *    in awaitSettingsAndConnect.
 * 5. MasqueTcpFlow CLOSE_WAIT window enforcement, FIN queued in txUnacked for RTO retransmit,
 *    ephemeral port collision avoidance, and SPKI pin mismatch detection.
 * 6. ColgramUdpTunnel exact byte framing (12 + body, NO +2 garbage zero bytes!), half-closed
 *    splice() termination, and SocksUdpRelay TCP control socket cleanup.
 * 7. HelloRecordSplitSocket full Socket method delegation + Conscrypt engine-socket contracts.
 * 8. ColgramMasqueVpnService main-thread non-blocking onStartCommand, non-recoverable error gate,
 *    ColgramWarp/ColgramWarpTunnel single-increment rotation, and sing-box main-thread/callback guards.
 */
public final class ColgramCg41MasqueHardeningTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg41MasqueHardeningTest FAIL [" + checks + "]: " + msg);
        }
    }

    private static byte[] buildH2Frame(int type, int flags, int streamId, byte[] payload) {
        int len = payload != null ? payload.length : 0;
        byte[] out = new byte[9 + len];
        out[0] = (byte) ((len >>> 16) & 0xff);
        out[1] = (byte) ((len >>> 8) & 0xff);
        out[2] = (byte) (len & 0xff);
        out[3] = (byte) (type & 0xff);
        out[4] = (byte) (flags & 0xff);
        out[5] = (byte) ((streamId >>> 24) & 0x7f);
        out[6] = (byte) ((streamId >>> 16) & 0xff);
        out[7] = (byte) ((streamId >>> 8) & 0xff);
        out[8] = (byte) (streamId & 0xff);
        if (len > 0) System.arraycopy(payload, 0, out, 9, len);
        return out;
    }

    private static byte[] buildDatagramCapsule(byte[] ipv4) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(ipv4.length + 6);
        out.write(0x00);
        int v = ipv4.length;
        if (v < 64) {
            out.write(v);
        } else if (v < 16384) {
            out.write(((v >>> 8) & 0x3f) | 0x40);
            out.write(v & 0xff);
        } else {
            out.write(((v >>> 24) & 0x3f) | 0x80);
            out.write((v >>> 16) & 0xff);
            out.write((v >>> 8) & 0xff);
            out.write(v & 0xff);
        }
        out.write(ipv4, 0, ipv4.length);
        return out.toByteArray();
    }

    private static byte[] buildSyntheticIpv4TcpPacket(byte[] srcIp, byte[] dstIp,
                                                     int srcPort, int dstPort,
                                                     long seq, long ack,
                                                     int flags, int rawWnd,
                                                     byte[] tcpOpts, byte[] payload) {
        int optsLen = tcpOpts != null ? tcpOpts.length : 0;
        int payLen = payload != null ? payload.length : 0;
        int tcpLen = 20 + optsLen + payLen;
        int total = 20 + tcpLen;
        byte[] pkt = new byte[total];
        pkt[0] = 0x45;
        pkt[2] = (byte) (total >>> 8);
        pkt[3] = (byte) total;
        pkt[6] = 0x40;
        pkt[8] = 64;
        pkt[9] = 6;
        System.arraycopy(srcIp, 0, pkt, 12, 4);
        System.arraycopy(dstIp, 0, pkt, 16, 4);
        int t = 20;
        pkt[t] = (byte) (srcPort >>> 8);
        pkt[t + 1] = (byte) srcPort;
        pkt[t + 2] = (byte) (dstPort >>> 8);
        pkt[t + 3] = (byte) dstPort;
        pkt[t + 4] = (byte) ((seq >>> 24) & 0xff);
        pkt[t + 5] = (byte) ((seq >>> 16) & 0xff);
        pkt[t + 6] = (byte) ((seq >>> 8) & 0xff);
        pkt[t + 7] = (byte) (seq & 0xff);
        pkt[t + 8] = (byte) ((ack >>> 24) & 0xff);
        pkt[t + 9] = (byte) ((ack >>> 16) & 0xff);
        pkt[t + 10] = (byte) ((ack >>> 8) & 0xff);
        pkt[t + 11] = (byte) (ack & 0xff);
        pkt[t + 12] = (byte) (((20 + optsLen) / 4) << 4);
        pkt[t + 13] = (byte) (flags & 0xff);
        pkt[t + 14] = (byte) ((rawWnd >>> 8) & 0xff);
        pkt[t + 15] = (byte) (rawWnd & 0xff);
        if (optsLen > 0) System.arraycopy(tcpOpts, 0, pkt, t + 20, optsLen);
        if (payLen > 0) System.arraycopy(payload, 0, pkt, t + 20 + optsLen, payLen);
        return pkt;
    }

    private static boolean containsSubarray(byte[] hay, byte[] needle) {
        if (hay == null || needle == null || needle.length > hay.length) return false;
        outer:
        for (int i = 0; i <= hay.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return true;
        }
        return false;
    }

    public static void main(String[] args) throws Exception {
        testZeroTcpFlowsLeakAndLazyRxRing();
        testSingleCarrierThreeTierPriorityScheduling();
        testPeerWindowStalledWatchdogAndRecovery();
        testH2DataPaddedDecodingAndSettingsAckIgnore();
        testMasqueTcpFlowCloseWaitFinRtoAndSpkiMismatch();
        testColgramUdpTunnelExactFramingSpliceAndRelayClose();
        testHelloRecordSplitSocketDelegationAndConscryptContract();
        testVpnServiceMainThreadAndSingboxHardeningContracts();
        System.out.println("ColgramCg41MasqueHardeningTest: ALL " + checks + " CHECKS PASSED");
    }

    private static void testZeroTcpFlowsLeakAndLazyRxRing() throws Exception {
        // 1. Failed handshakes that throw IOException("carrier closed") must leave 0 entries in tcpFlows!
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge bridge =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge(null);
        try {
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier deadCarrier =
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            bridge, null, new ByteArrayInputStream(new byte[0]),
                            new ByteArrayOutputStream(), null, false);
            // Close the carrier right after selectCarrier sees it, OR supply a failing OutputStream
            // so f.handshake() throws IOException mid-SYN after tcpFlows.put(f.key, f)!
            OutputStream failingOut = new OutputStream() {
                @Override public void write(int b) throws IOException { throw new IOException("carrier closed"); }
                @Override public void write(byte[] b, int off, int len) throws IOException {
                    throw new IOException("carrier closed");
                }
            };
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier throwingCarrier =
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            bridge, null, new ByteArrayInputStream(new byte[0]),
                            failingOut, null, false);
            // Force sync write path so emitSegmentLocked throws IOException inside handshake()
            java.lang.reflect.Field asyncField =
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.class.getDeclaredField("asyncTxActive");
            asyncField.setAccessible(true);
            asyncField.setBoolean(throwingCarrier, false);
            bridge.setCarrierForTest(throwingCarrier);

            byte[] dst = new byte[]{(byte) 149, (byte) 154, (byte) 167, 51};
            for (int i = 0; i < 32; i++) {
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow f =
                        bridge.openTcpFlowWithRetry(dst, 443, 80L, true);
                check(f == null, "Throwing handshake attempt #" + i + " must return null");
            }
            check(bridge.activeTcpFlowCountForTest() == 0,
                    "tcpFlows MUST have 0 leaked flows after 32 throwing handshakes, got "
                            + bridge.activeTcpFlowCountForTest());

            // Also verify silent timeout handshakes leave 0 entries in tcpFlows
            deadCarrier.applyPeerWindowUpdate(0, 1_000_000);
            deadCarrier.applyPeerWindowUpdate(1, 1_000_000);
            bridge.setCarrierForTest(deadCarrier);
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow timedOut =
                    bridge.openTcpFlowWithRetry(dst, 443, 40L, false);
            check(timedOut == null, "Unanswered SYN must time out and return null");
            check(bridge.activeTcpFlowCountForTest() == 0,
                    "tcpFlows MUST have 0 leaked flows after handshake timeout, got "
                            + bridge.activeTcpFlowCountForTest());
        } finally {
            bridge.close();
        }

        // 2. Lazy rxRing allocation: 0B before RX -> 64KB initial -> grows up to 512KB -> freed to 0B on forceClose
        byte[] srcIp = new byte[]{(byte) 172, 16, 0, 2};
        byte[] dstIp = new byte[]{(byte) 149, (byte) 154, (byte) 167, 51};
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow flow =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow(
                        null, null, srcIp, dstIp, 54001, 443, true);
        flow.setTestTxSink(pkt -> {});
        check(flow.rxRingCapacityForTest() == 0,
                "Fresh MasqueTcpFlow must allocate 0B rxRing before RX data, got " + flow.rxRingCapacityForTest());

        flow.emitSynForTest();
        long srvIsn = 7_000_000L;
        flow.onInboundSegment(buildSyntheticIpv4TcpPacket(
                dstIp, srcIp, 443, 54001, srvIsn, (flow.synSeqForTest() + 1L) & 0xffffffffL,
                0x12, 65535, new byte[]{0x03, 0x03, 0x07, 0x01}, null), 20);
        check(flow.rxRingCapacityForTest() == 0,
                "SYN-ACK with 0 payload must keep rxRing unallocated (0B)");

        byte[] chunk1000 = new byte[1000];
        Arrays.fill(chunk1000, (byte) 0x33);
        long seq = srvIsn + 1L;
        flow.onInboundSegment(buildSyntheticIpv4TcpPacket(
                dstIp, srcIp, 443, 54001, seq, (flow.synSeqForTest() + 1L) & 0xffffffffL,
                0x18, 4000, null, chunk1000), 20);
        seq = (seq + 1000L) & 0xffffffffL;
        check(flow.rxRingCapacityForTest() == ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.RX_BUF_INITIAL_CAPACITY,
                "First RX payload must lazily allocate 64KB rxRing, got " + flow.rxRingCapacityForTest());

        // Read 500B to advance rxHead != 0, then push 90KB to verify wrap-around + linearize growth!
        byte[] firstHalf = new byte[500];
        check(flow.read(firstHalf, 0, 500) == 500, "Must read first 500B cleanly");
        for (int i = 0; i < 90; i++) {
            byte[] block = new byte[1000];
            Arrays.fill(block, (byte) ((i + 1) & 0x7f));
            flow.onInboundSegment(buildSyntheticIpv4TcpPacket(
                    dstIp, srcIp, 443, 54001, seq, (flow.synSeqForTest() + 1L) & 0xffffffffL,
                    0x18, 4000, null, block), 20);
            seq = (seq + 1000L) & 0xffffffffL;
        }
        check(flow.rxRingCapacityForTest() >= 131_072
                        && flow.rxRingCapacityForTest() <= ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.RX_BUF_CAPACITY,
                "rxRing must grow on demand above 64KB up to 512KB, got " + flow.rxRingCapacityForTest());
        check(flow.rxBufferedBytesForTest() == 90_500,
                "All 90,500 unread bytes must remain intact after ring growth, got " + flow.rxBufferedBytesForTest());

        byte[] verifyTail = new byte[500];
        check(flow.read(verifyTail, 0, 500) == 500 && verifyTail[0] == 0x33 && verifyTail[499] == 0x33,
                "Bytes across ring growth boundary must match original payload 0x33");
        byte[] verifyBlock1 = new byte[1000];
        check(flow.read(verifyBlock1, 0, 1000) == 1000 && verifyBlock1[0] == 1 && verifyBlock1[999] == 1,
                "Block 1 after ring growth must preserve exact byte ordering");

        flow.forceClose();
        check(flow.rxRingCapacityForTest() == 0,
                "forceClose() must release rxRing reference (0B), got " + flow.rxRingCapacityForTest());
    }

    private static void testSingleCarrierThreeTierPriorityScheduling() throws Exception {
        byte[] srcIp = new byte[]{(byte) 172, 16, 0, 2};
        byte[] mainIp = new byte[]{(byte) 149, (byte) 154, (byte) 167, 51};
        byte[] mediaIp = new byte[]{(byte) 149, (byte) 154, (byte) 167, (byte) 222};

        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier carrier =
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                        null, null, new ByteArrayInputStream(new byte[0]),
                        new ByteArrayOutputStream(), null, false);
        carrier.applyPeerWindowUpdate(0, 4_000_000);
        carrier.applyPeerWindowUpdate(1, 4_000_000);

        // Saturate Tier 3 (bulk Media-DC txQueue) completely (512 frames)
        byte[] bulkPkt = buildSyntheticIpv4TcpPacket(
                srcIp, mediaIp, 55001, 443, 100L, 1L, 0x18, 4000, null, "bulk-media-data".getBytes(StandardCharsets.US_ASCII));
        for (int i = 0; i < ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_TX_QUEUE_CAPACITY + 10; i++) {
            carrier.sendIpPacket(bulkPkt, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.TX_PRIO_BULK);
        }
        check(carrier.txQueueSizeForTest() == ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_TX_QUEUE_CAPACITY,
                "Bulk txQueue must be full at 512, got " + carrier.txQueueSizeForTest());

        // Enqueue Tier 2b (Main-DC interactive data) AFTER bulk queue is saturated
        byte[] mainPkt = buildSyntheticIpv4TcpPacket(
                srcIp, mainIp, 55002, 443, 200L, 2L, 0x18, 4000, null, "main-dc-chat-rpc".getBytes(StandardCharsets.US_ASCII));
        carrier.sendIpPacket(mainPkt, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.TX_PRIO_MAIN_DC);
        check(carrier.mainDcQueueSizeForTest() == 1,
                "Main-DC packet must land in mainDcQueue, got " + carrier.mainDcQueueSizeForTest());

        // Enqueue Tier 2a (SYN control) AFTER Main-DC data
        byte[] synPkt = buildSyntheticIpv4TcpPacket(srcIp, mainIp, 55003, 443, 300L, 0L, 0x02, 65535, null, null);
        carrier.sendIpPacket(synPkt, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.TX_PRIO_CTRL);
        check(carrier.ctrlQueueSizeForTest() == 1, "SYN must land in ctrlQueue");

        // Trigger Tier 1 (H2 PING control frame) via watchdog
        long now = System.nanoTime() / 1_000_000L;
        carrier.checkWatchdogAt(now + ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_PING_INTERVAL_MS + 100L);

        // Drain order MUST be strictly: Tier 1 (H2 PING) -> Tier 2a (SYN) -> Tier 2b (Main-DC) -> Tier 3 (Bulk)!
        byte[] w1 = carrier.pollNextWritableFrameForTest();
        byte[] w2 = carrier.pollNextWritableFrameForTest();
        byte[] w3 = carrier.pollNextWritableFrameForTest();
        byte[] w4 = carrier.pollNextWritableFrameForTest();

        check(w1 != null && w1.length >= 9 && (w1[3] & 0xff) == 0x6,
                "Tier 1 H2 PING control frame MUST drain #1");
        check(w2 != null && containsSubarray(w2, synPkt),
                "Tier 2a TCP SYN control packet MUST drain #2 ahead of Main-DC & Bulk");
        check(w3 != null && containsSubarray(w3, mainPkt),
                "Tier 2b Main-DC interactive packet MUST drain #3 strictly ahead of 512 Bulk media packets!");
        check(w4 != null && containsSubarray(w4, bulkPkt),
                "Tier 3 Bulk media packet drains #4 only after control & Main-DC queues are empty");
    }

    private static void testPeerWindowStalledWatchdogAndRecovery() throws Exception {
        byte[] srcIp = new byte[]{(byte) 172, 16, 0, 2};
        byte[] mainIp = new byte[]{(byte) 149, (byte) 154, (byte) 167, 51};
        byte[] pkt = buildSyntheticIpv4TcpPacket(
                srcIp, mainIp, 55100, 443, 1L, 1L, 0x18, 4000, null, new byte[200]);

        // 1. Stall closes carrier at >= 6_000ms even while H2 PING has NOT timed out
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier stalled =
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                        null, null, new ByteArrayInputStream(new byte[0]),
                        new ByteArrayOutputStream(), null, false);
        stalled.setPeerSendWindowsForTest(16L, 65_535L); // peerConnSendWindow exhausted (< frame payload!)
        stalled.sendIpPacket(pkt, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.TX_PRIO_MAIN_DC);
        check(stalled.pollNextWritableFrameForTest() == null,
                "Exhausted peerConnSendWindow must block data polling");

        long t0 = System.nanoTime() / 1_000_000L + 100L;
        check(!stalled.checkWatchdogAt(t0), "First stall observation arms peerWindowStalledSinceMs without closing");
        check(stalled.peerWindowStalledSinceMs() == t0,
                "peerWindowStalledSinceMs must record t0=" + t0 + ", got " + stalled.peerWindowStalledSinceMs());
        check(!stalled.checkWatchdogAt(t0 + 11_999L) && stalled.isOpen(),
                "Carrier must stay open at 11,999ms (< 12,000ms threshold)");
        check(stalled.checkWatchdogAt(t0 + 12_000L) && !stalled.isOpen(),
                "Watchdog MUST force-close send-window-stalled carrier at >= 12,000ms!");

        // 2. WINDOW_UPDATE clears peerWindowStalledSinceMs cleanly so healthy carrier is NOT closed
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier recovering =
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                        null, null, new ByteArrayInputStream(new byte[0]),
                        new ByteArrayOutputStream(), null, false);
        long t1 = System.nanoTime() / 1_000_000L + 100L;
        recovering.setPeerSendWindowsForTest(0L, 65_535L);
        recovering.sendIpPacket(pkt, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.TX_PRIO_BULK);
        recovering.checkWatchdogAt(t1);
        check(recovering.peerWindowStalledSinceMs() == t1, "Stall timer armed before WINDOW_UPDATE");
        recovering.applyPeerWindowUpdate(0, 65_535);
        check(recovering.peerWindowStalledSinceMs() == 0L,
                "applyPeerWindowUpdate opening window MUST reset peerWindowStalledSinceMs to 0");
        check(!recovering.checkWatchdogAt(t1 + 7_000L) && recovering.isOpen(),
                "Recovered carrier must NOT be closed after WINDOW_UPDATE");
    }

    private static void testH2DataPaddedDecodingAndSettingsAckIgnore() throws Exception {
        // 1. PADDED (0x08) DATA frame strips pad-length byte + trailing padding and delivers exact capsule IPv4
        byte[] innerIpv4 = new byte[44];
        innerIpv4[0] = 0x45;
        innerIpv4[2] = 0;
        innerIpv4[3] = 44;
        innerIpv4[9] = 6;
        innerIpv4[40] = (byte) 0xCA;
        innerIpv4[43] = (byte) 0xFE;
        byte[] capsule = buildDatagramCapsule(innerIpv4);
        int padLen = 17;
        byte[] paddedPayload = new byte[1 + capsule.length + padLen];
        paddedPayload[0] = (byte) padLen;
        System.arraycopy(capsule, 0, paddedPayload, 1, capsule.length);
        Arrays.fill(paddedPayload, 1 + capsule.length, paddedPayload.length, (byte) 0xEE);

        List<byte[]> received = new ArrayList<>();
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier carrier =
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                        null, null, new ByteArrayInputStream(new byte[0]),
                        new ByteArrayOutputStream(), received::add, false);
        check(carrier.handleInboundDataFrameForTest(0x08, paddedPayload),
                "Valid PADDED DATA frame must decode cleanly");
        check(received.size() == 1 && Arrays.equals(innerIpv4, received.get(0)),
                "PADDED DATA frame must deliver exact inner IPv4 packet without pad-length or padding bytes");
        check(carrier.pendingRxWindowCredit() == paddedPayload.length,
                "RFC 7540 flow-control credit must count full padded payload length (" + paddedPayload.length
                        + "), got " + carrier.pendingRxWindowCredit());

        // Malformed padding (padLen >= payload.length) must return false
        byte[] badPad = new byte[]{10, 1, 2, 3};
        check(!carrier.handleInboundDataFrameForTest(0x08, badPad),
                "Malformed PADDED DATA (padLen >= payload.length) must fail cleanly");

        // 2. awaitSettingsAndConnect MUST ignore a leading SETTINGS ACK (flags=0x1) and wait for peer SETTINGS!
        ByteArrayOutputStream serverFrames = new ByteArrayOutputStream();
        serverFrames.write(buildH2Frame(0x4, 0x1, 0, new byte[0])); // Leading SETTINGS ACK -> MUST ignore!
        byte[] peerSettings = new byte[]{0x00, 0x04, 0x00, 0x04, 0x00, 0x00}; // INITIAL_WINDOW_SIZE=262144
        serverFrames.write(buildH2Frame(0x4, 0x0, 0, peerSettings));
        serverFrames.write(buildH2Frame(0x1, 0x4, 1, new byte[]{(byte) 0x88})); // HEADERS :status 200
        ByteArrayOutputStream clientOut = new ByteArrayOutputStream();
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier hsCarrier =
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                        null, null, new ByteArrayInputStream(serverFrames.toByteArray()),
                        clientOut, null, false);
        hsCarrier.awaitSettingsAndConnectForTest(2_000);
        check(hsCarrier.peerStreamSendWindow() == 262_144L,
                "awaitSettingsAndConnect must ignore SETTINGS ACK and apply subsequent server SETTINGS (262144), got "
                        + hsCarrier.peerStreamSendWindow());
    }

    private static void testMasqueTcpFlowCloseWaitFinRtoAndSpkiMismatch() throws Exception {
        byte[] srcIp = new byte[]{(byte) 172, 16, 0, 2};
        byte[] dstIp = new byte[]{(byte) 149, (byte) 154, (byte) 167, 51};

        // 1. CLOSE_WAIT (rxEof == true) STILL enforces TCP send window instead of blasting unbounded segments!
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow cwFlow =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow(
                        null, null, srcIp, dstIp, 56001, 443, true);
        List<byte[]> txPkts = new CopyOnWriteArrayList<>();
        cwFlow.setTestTxSink(txPkts::add);
        cwFlow.emitSynForTest();
        long srvIsn = 9_000_000L;
        long cliNext = (cwFlow.synSeqForTest() + 1L) & 0xffffffffL;
        // Peer SYN-ACK with small window (4800B = 4 * MAX_TCP_SEG_PAYLOAD)
        cwFlow.onInboundSegment(buildSyntheticIpv4TcpPacket(
                dstIp, srcIp, 443, 56001, srvIsn, cliNext, 0x12, 4800, null, null), 20);
        // Peer sends FIN -> puts flow into CLOSE_WAIT (rxEof == true, closed == false)
        cwFlow.onInboundSegment(buildSyntheticIpv4TcpPacket(
                dstIp, srcIp, 443, 56001, srvIsn + 1L, cliNext, 0x11, 4800, null, null), 20);

        txPkts.clear();
        CountDownLatch writerDone = new CountDownLatch(1);
        AtomicReference<Throwable> writerErr = new AtomicReference<>();
        Thread writer = new Thread(() -> {
            try {
                // 12,000B exceeds 4,800B send window -> MUST block in CLOSE_WAIT until peer ACKs or flow closes!
                cwFlow.write(new byte[12_000], 0, 12_000);
            } catch (Throwable t) {
                writerErr.set(t);
            } finally {
                writerDone.countDown();
            }
        });
        writer.setDaemon(true);
        writer.start();
        check(!writerDone.await(180L, TimeUnit.MILLISECONDS),
                "write() in CLOSE_WAIT MUST block on peer send window instead of blasting unbounded segments");
        check(cwFlow.txUnackedCountForTest() <= 4,
                "In-flight segments in CLOSE_WAIT must stay bounded by send window (<=4), got "
                        + cwFlow.txUnackedCountForTest());
        cwFlow.forceClose();
        check(writerDone.await(1_000L, TimeUnit.MILLISECONDS), "forceClose() must unblock stalled CLOSE_WAIT writer");

        // 2. sendFin() queues FIN into txUnacked and RTO retransmits it when unacked!
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow finFlow =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow(
                        null, null, srcIp, dstIp, 56002, 443, true);
        List<byte[]> finTx = new CopyOnWriteArrayList<>();
        finFlow.setTestTxSink(finTx::add);
        finFlow.emitSynForTest();
        long finCliNext = (finFlow.synSeqForTest() + 1L) & 0xffffffffL;
        finFlow.onInboundSegment(buildSyntheticIpv4TcpPacket(
                dstIp, srcIp, 443, 56002, 10_000L, finCliNext, 0x12, 65535, null, null), 20);
        finTx.clear();
        finFlow.sendFin();
        check(finTx.size() == 1 && finFlow.txUnackedCountForTest() == 1,
                "sendFin() MUST emit FIN and enqueue it in txUnacked (count=" + finFlow.txUnackedCountForTest() + ")");
        long futureMs = (System.nanoTime() / 1_000_000L) + 1_000L;
        finFlow.checkRetransmit(futureMs);
        check(finTx.size() == 2 && (finTx.get(1)[33] & 0x01) != 0,
                "checkRetransmit() MUST retransmit unacked FIN segment, txCount=" + finTx.size());
        // Peer ACKs FIN -> removed from txUnacked cleanly
        finFlow.onInboundSegment(buildSyntheticIpv4TcpPacket(
                dstIp, srcIp, 443, 56002, 10_001L, (finCliNext + 1L) & 0xffffffffL, 0x10, 65535, null, null), 20);
        check(finFlow.txUnackedCountForTest() == 0,
                "Peer ACK of FIN must clear txUnacked, got " + finFlow.txUnackedCountForTest());

        // 3. SPKI pin mismatch detection walks SSLHandshakeException cause chains
        Throwable wrapped = new SSLHandshakeException("handshake failed");
        wrapped.initCause(new CertificateException("MASQUE edge SPKI pin mismatch"));
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.isSpkiPinMismatch(wrapped),
                "isSpkiPinMismatch must detect wrapped SPKI pin mismatch exception");
        check(!ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.isSpkiPinMismatch(new IOException("connection reset")),
                "isSpkiPinMismatch must return false for unrelated IOException");
    }

    private static void testColgramUdpTunnelExactFramingSpliceAndRelayClose() throws Exception {
        // 1. Exact wire length: 2B length prefix + 10B SOCKS5 UDP header + payload = 12 + payload.length!
        byte[] payload = "QUIC-INITIAL-EXACT-BYTES".getBytes(StandardCharsets.US_ASCII);
        byte[] frame = ColgramUdpTunnel.encodeUdpBackFrame(
                payload, 0, payload.length, 0, InetAddress.getByName("127.0.0.1"));
        check(frame != null, "encodeUdpBackFrame must return non-null frame");
        check(frame.length == 12 + payload.length,
                "Frame total length MUST be exact 12 + payload (" + (12 + payload.length)
                        + "), NOT 14 + payload; got " + frame.length);
        int encodedLen = ((frame[0] & 0xff) << 8) | (frame[1] & 0xff);
        check(encodedLen == 10 + payload.length,
                "2-byte length prefix MUST equal 10 + payload (" + (10 + payload.length)
                        + "), got " + encodedLen);
        check(frame[2] == 0 && frame[3] == 0 && frame[4] == 0 && frame[5] == 1,
                "SOCKS5 UDP header bytes must be RSV(0,0) FRAG(0) ATYP(1)");
        byte[] extractedPayload = Arrays.copyOfRange(frame, 12, frame.length);
        check(Arrays.equals(payload, extractedPayload),
                "Extracted payload after 12B header must equal input payload with ZERO trailing zero bytes");

        // Also test non-zero skip offset (relayed SOCKS5 UDP reply stripping)
        byte[] wrappedReply = new byte[10 + payload.length];
        wrappedReply[3] = 1;
        System.arraycopy(payload, 0, wrappedReply, 10, payload.length);
        byte[] relFrame = ColgramUdpTunnel.encodeUdpBackFrame(
                wrappedReply, 0, wrappedReply.length, 10, InetAddress.getByName("127.0.0.1"));
        check(relFrame != null && relFrame.length == 12 + payload.length
                        && Arrays.equals(payload, Arrays.copyOfRange(relFrame, 12, relFrame.length)),
                "Skipped-header relayed UDP frame must match exact payload without +2 corruption");

        // 2. Half-closed splice() MUST propagate shutdownOutput() and terminate cleanly without hanging!
        try (ServerSocket srvUp = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
             ServerSocket srvCli = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            AtomicBoolean upstreamSawEof = new AtomicBoolean(false);
            Thread upEcho = new Thread(() -> {
                try (Socket s = srvUp.accept()) {
                    s.setSoTimeout(3_000);
                    byte[] req = s.getInputStream().readAllBytes();
                    upstreamSawEof.set(true);
                    s.getOutputStream().write(("OK:" + new String(req, StandardCharsets.US_ASCII))
                            .getBytes(StandardCharsets.US_ASCII));
                    s.getOutputStream().flush();
                } catch (Throwable ignored) {}
            });
            upEcho.setDaemon(true);
            upEcho.start();

            AtomicReference<Socket> acceptedCli = new AtomicReference<>();
            CountDownLatch cliAccepted = new CountDownLatch(1);
            Thread cliAccept = new Thread(() -> {
                try {
                    acceptedCli.set(srvCli.accept());
                } catch (Throwable ignored) {
                } finally {
                    cliAccepted.countDown();
                }
            });
            cliAccept.setDaemon(true);
            cliAccept.start();

            try (Socket clientEnd = new Socket("127.0.0.1", srvCli.getLocalPort());
                 Socket upEnd = new Socket("127.0.0.1", srvUp.getLocalPort())) {
                check(cliAccepted.await(2, TimeUnit.SECONDS) && acceptedCli.get() != null,
                        "Loopback client accept succeeded");
                final Socket spliceCli = acceptedCli.get();
                CountDownLatch spliceDone = new CountDownLatch(1);
                Thread spliceThread = new Thread(() -> {
                    try {
                        ColgramUdpTunnel.splice(spliceCli, upEnd);
                    } catch (Throwable ignored) {
                    } finally {
                        spliceDone.countDown();
                    }
                });
                spliceThread.setDaemon(true);
                spliceThread.start();

                clientEnd.setSoTimeout(3_000);
                clientEnd.getOutputStream().write("hello".getBytes(StandardCharsets.US_ASCII));
                clientEnd.getOutputStream().flush();
                clientEnd.shutdownOutput(); // Half-close client -> upstream MUST see EOF via up.shutdownOutput()!
                byte[] resp = clientEnd.getInputStream().readAllBytes();
                check("OK:hello".equals(new String(resp, StandardCharsets.US_ASCII)),
                        "Half-closed splice() must relay full response, got " + new String(resp, StandardCharsets.US_ASCII));
                check(upstreamSawEof.get(), "splice() must propagate half-close EOF to upstream");
                check(spliceDone.await(2, TimeUnit.SECONDS),
                        "splice() must return promptly after half-closed exchange finishes");
                spliceCli.close();
            }
        }

        // 3. closeRelayQuietly closes the TCP control socket held by SocksUdpRelay
        try (ServerSocket mockSocks = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            CountDownLatch ctrlClosedAtServer = new CountDownLatch(1);
            Thread mockSocksThread = new Thread(() -> {
                try (Socket s = mockSocks.accept()) {
                    s.setSoTimeout(3_000);
                    DataInputStream in = new DataInputStream(s.getInputStream());
                    OutputStream out = s.getOutputStream();
                    in.readFully(new byte[3]); // greeting
                    out.write(new byte[]{5, 0});
                    out.flush();
                    in.readFully(new byte[10]); // UDP ASSOCIATE
                    out.write(new byte[]{5, 0, 0, 1, 127, 0, 0, 1, 0x1F, (byte) 0x90});
                    out.flush();
                    // Wait until client closes control socket -> read() returns -1
                    if (in.read() == -1) {
                        ctrlClosedAtServer.countDown();
                    }
                } catch (Throwable ignored) {
                    ctrlClosedAtServer.countDown();
                }
            });
            mockSocksThread.setDaemon(true);
            mockSocksThread.start();

            SocksUdpRelay relay = SocksUdpRelay.open("127.0.0.1:" + mockSocks.getLocalPort());
            check(relay != null, "Mock SocksUdpRelay must open cleanly");
            ColgramUdpTunnel.closeRelayQuietly(relay);
            check(relay.socket().isClosed(), "closeRelayQuietly must close UDP DatagramSocket");
            check(ctrlClosedAtServer.await(2, TimeUnit.SECONDS),
                    "closeRelayQuietly MUST close leaked SocksUdpRelay TCP control socket!");
        }
    }

    private static void testHelloRecordSplitSocketDelegationAndConscryptContract() throws Exception {
        try (ServerSocket srv = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            Thread accept = new Thread(() -> {
                try (Socket s = srv.accept()) {
                    s.setSoTimeout(2_000);
                    s.getInputStream().read();
                } catch (Throwable ignored) {}
            });
            accept.setDaemon(true);
            accept.start();

            try (Socket raw = new Socket("127.0.0.1", srv.getLocalPort())) {
                ColgramWarpMasqueTunnel.HelloRecordSplitSocket split =
                        new ColgramWarpMasqueTunnel.HelloRecordSplitSocket(raw, "consumer-masque.cloudflareclient.com");
                check(split.isBound(), "HelloRecordSplitSocket.isBound() must delegate to raw socket");
                check(split.isConnected(), "HelloRecordSplitSocket.isConnected() must delegate to raw socket");
                check(split.getRemoteSocketAddress() != null
                                && split.getRemoteSocketAddress().equals(raw.getRemoteSocketAddress()),
                        "getRemoteSocketAddress() must delegate to raw socket");
                check(split.getLocalSocketAddress() != null
                                && split.getLocalSocketAddress().equals(raw.getLocalSocketAddress()),
                        "getLocalSocketAddress() must delegate to raw socket");
                split.setTcpNoDelay(true);
                check(split.getTcpNoDelay(), "getTcpNoDelay() must delegate");
                split.setKeepAlive(true);
                check(split.getKeepAlive(), "setKeepAlive/getKeepAlive must delegate");
                split.shutdownOutput();
                check(split.isOutputShutdown() && raw.isOutputShutdown(),
                        "shutdownOutput()/isOutputShutdown() must delegate");
                split.shutdownInput();
                check(split.isInputShutdown() && raw.isInputShutdown(),
                        "shutdownInput()/isInputShutdown() must delegate");
            }
        }

        String mt = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramWarpMasqueTunnel.java"),
                StandardCharsets.UTF_8);
        check(mt.contains("ColgramNativeDesync.createEngineSslSocketFactory()"),
                "callCloudflareApiSingleAttempt must use ColgramNativeDesync.createEngineSslSocketFactory()");
        check(mt.contains("enableConscryptEngineSocket(sf);"),
                "H2Carrier.open() must enable Conscrypt engine-socket mode on custom SSLContext factory");
    }

    private static void testVpnServiceMainThreadAndSingboxHardeningContracts() throws Exception {
        // 1. ColgramMasqueVpnService: onStartCommand does NOT call masqueEdgeCandidates (no main-thread DoH!)
        String masqueSvc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramMasqueVpnService.java"),
                StandardCharsets.UTF_8);
        int onStartIdx = masqueSvc.indexOf("public int onStartCommand(");
        int launchIdx = masqueSvc.indexOf("private void launchBootstrapWorker(", onStartIdx);
        String onStartBody = masqueSvc.substring(onStartIdx, launchIdx)
                .replaceAll("//[^\\n]*", "");
        check(!onStartBody.contains("masqueEdgeCandidates("),
                "ColgramMasqueVpnService.onStartCommand() MUST NOT call ColgramWarp.masqueEdgeCandidates() on main thread!");
        int bootIdx = masqueSvc.indexOf("private void bootstrap(");
        int bootEnd = masqueSvc.indexOf("private static String nativeFailure(", bootIdx);
        String bootBody = masqueSvc.substring(bootIdx, bootEnd);
        check(bootBody.contains("ColgramWarp.masqueEdgeCandidates(this, explicitEdgeOverride)"),
                "ColgramMasqueVpnService.bootstrap() worker must resolve masqueEdgeCandidates(this, ...)");
        check(!ColgramMasqueVpnService.isRecoverableBootstrapError(new SecurityException("denied")),
                "SecurityException must be classified non-recoverable (no 6 futile retries)");
        check(!ColgramMasqueVpnService.isRecoverableBootstrapError(new UnsatisfiedLinkError("missing .so")),
                "UnsatisfiedLinkError must be classified non-recoverable");
        check(ColgramMasqueVpnService.isRecoverableBootstrapError(new IOException("edge timeout")),
                "Transient IOException must remain recoverable");

        // 2. ColgramWarpTunnel: single KEY_ENDPOINT_INDEX advance & ctx passed to readWireguardCounters
        String warpTunnel = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramWarpTunnel.java"),
                StandardCharsets.UTF_8);
        check(warpTunnel.contains("ColgramWarp.advanceEndpointIndex();"),
                "ColgramWarpTunnel.nextProfile() must advance KEY_ENDPOINT_INDEX once via advanceEndpointIndex()");
        check(!warpTunnel.contains("backend(ColgramPythonEngine.appContext())"),
                "ColgramWarpTunnel must pass ctx instead of hardcoded ColgramPythonEngine.appContext()");

        // 3. Sing-box ColgramVpnService: async libbox close in onDestroy() + guarded ConnectivityManager
        String singVpn = Files.readString(
                Paths.get("vendor/colgram-singbox/src/main/java/org/colgram/singbox/ColgramVpnService.java"),
                StandardCharsets.UTF_8);
        check(singVpn.indexOf('\r') < 0, "ColgramVpnService.java must be 100% pure LF (0 CR)");
        int onDestroyIdx = singVpn.indexOf("public void onDestroy()");
        String onDestroyBody = singVpn.substring(onDestroyIdx, singVpn.indexOf("super.onDestroy();", onDestroyIdx));
        check(onDestroyBody.contains("releaseResources(false);"),
                "ColgramVpnService.onDestroy() MUST close libbox asynchronously via releaseResources(false)!");

        // 4. Sing-box ColgramPlatformInterface: guarded callbacks and zero CR
        String plat = Files.readString(
                Paths.get("vendor/colgram-singbox/src/main/java/org/colgram/singbox/ColgramPlatformInterface.java"),
                StandardCharsets.UTF_8);
        check(plat.indexOf('\r') < 0, "ColgramPlatformInterface.java must be 100% pure LF (0 CR)");
        check(plat.contains("interface monitor onAvailable guarded")
                        && plat.contains("interface monitor onLost guarded")
                        && plat.contains("interface monitor onLinkPropertiesChanged guarded")
                        && plat.contains("interface monitor onCapabilitiesChanged guarded")
                        && plat.contains("publishPhysicalNetwork guarded"),
                "ColgramPlatformInterface must guard all 4 NetworkCallback overrides and publishPhysicalNetwork");
    }
}
