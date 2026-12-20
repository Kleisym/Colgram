package org.colgram.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-JVM regression suite for Colgram CG39 Engineer 4 (24/7 Unbreakable Bypass, Zero 15-Min
 * Freeze, 4MB H2 Window, Zero 300ms Storm, 0ms L3 Hot WSS Pool & Strict-L3 +4/-4 Routing).
 */
public final class ColgramCg39BypassHardeningTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg39BypassHardeningTest FAIL [" + checks + "]: " + msg);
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

    private static byte[] buildTlsClientHelloWithSni(String sniHost) {
        byte[] hostBytes = sniHost.getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream ext = new ByteArrayOutputStream();
        int listLen = 3 + hostBytes.length;
        int sniExtLen = 2 + listLen;
        // SNI extension (0x0000)
        ext.write(0x00); ext.write(0x00);
        ext.write((sniExtLen >>> 8) & 0xff); ext.write(sniExtLen & 0xff);
        ext.write((listLen >>> 8) & 0xff); ext.write(listLen & 0xff);
        ext.write(0x00); // host_name
        ext.write((hostBytes.length >>> 8) & 0xff); ext.write(hostBytes.length & 0xff);
        ext.write(hostBytes, 0, hostBytes.length);
        byte[] extBytes = ext.toByteArray();

        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(0x03); body.write(0x03); // TLS 1.2
        byte[] rand = new byte[32];
        new Random(3901L).nextBytes(rand);
        body.write(rand, 0, 32);
        body.write(0x00); // session_id len
        body.write(0x00); body.write(0x02); body.write(0x13); body.write(0x01); // 1 cipher
        body.write(0x01); body.write(0x00); // compression null
        body.write((extBytes.length >>> 8) & 0xff); body.write(extBytes.length & 0xff);
        body.write(extBytes, 0, extBytes.length);
        byte[] bodyBytes = body.toByteArray();

        int hsLen = bodyBytes.length;
        int recLen = 4 + hsLen;
        ByteArrayOutputStream rec = new ByteArrayOutputStream(5 + recLen);
        rec.write(0x16); rec.write(0x03); rec.write(0x01);
        rec.write((recLen >>> 8) & 0xff); rec.write(recLen & 0xff);
        rec.write(0x01); // ClientHello
        rec.write((hsLen >>> 16) & 0xff); rec.write((hsLen >>> 8) & 0xff); rec.write(hsLen & 0xff);
        rec.write(bodyBytes, 0, bodyBytes.length);
        return rec.toByteArray();
    }

    private static byte[] buildObfuscated2HeaderWithDc(long seed, int rawDc) throws Exception {
        byte[] hdr = new byte[64];
        new Random(seed).nextBytes(hdr);
        hdr[0] = 0x17;
        byte[] key = Arrays.copyOfRange(hdr, 8, 40);
        byte[] iv = Arrays.copyOfRange(hdr, 40, 56);
        Cipher ctr = Cipher.getInstance("AES/CTR/NoPadding");
        ctr.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        byte[] ks = ctr.update(new byte[64]);
        for (int i = 56; i < 60; i++) {
            hdr[i] = (byte) (0xef ^ (ks[i] & 0xff));
        }
        hdr[60] = (byte) ((rawDc & 0xff) ^ (ks[60] & 0xff));
        hdr[61] = (byte) (((rawDc >> 8) & 0xff) ^ (ks[61] & 0xff));
        return hdr;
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

    private static Socket[] openLoopbackPair() throws IOException {
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Socket client = new Socket("127.0.0.1", ss.getLocalPort());
            Socket server = ss.accept();
            return new Socket[]{client, server};
        }
    }

    public static void main(String[] args) throws Exception {
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        try {
            testH2Preface4MbWindowAndPeerFlowControl();
            testH2AsyncTxDecouplingAndStallWatchdog();
            testDrainCapsules2ByteQuicVarintSafety();
            testMasqueTcpFlowRingBufferUnscaledSynAckAndNoSack();
            testDc4TempIpRemovedAndWriteFirstPayloadPreservation();
            testSilentNonWssCircuitBreakerAndLoopbackRecycle();
            testStrictL3AmbiguousDc4RoutingAndWatchdogHealth();
            testL3HotPool35sTtlAndZeroMsCheckout();
            System.out.println("ColgramCg39BypassHardeningTest: ALL " + checks + " CHECKS PASSED");
        } finally {
            ColgramTelegramWsBridge.resetNetworkState(false);
            ColgramWarpMasqueTunnel.resetForTest();
            ColgramDpiBypass.stop();
            ColgramDpiBypass.closeAllActiveSessions();
            ColgramDpiBypass.clearNonWssEndpointsForTest();
            ColgramDpiBypass.resetL3WhitelistCache();
            ColgramDpiBypass.setCellularNetwork(false);
            ColgramProxyManager.clearPoolsForTest();
            ColgramProxyManager.setNetworkOfflineForTest(false);
            ColgramConfig.resetForTest();
            ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        }
    }

    private static void testH2Preface4MbWindowAndPeerFlowControl() throws Exception {
        // 1. Verify initial H2 preface + SETTINGS (4MB) + connection WINDOW_UPDATE(stream=0, 4MB-65535)
        byte[] init = ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.buildClientPrefaceAndInitialFrames();
        byte[] preface = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        check(init.length > preface.length + 18, "Preface + SETTINGS + WINDOW_UPDATE must be emitted");
        for (int i = 0; i < preface.length; i++) {
            check(init[i] == preface[i], "H2 preface byte " + i + " mismatch");
        }
        int off = preface.length;
        int settingsLen = ((init[off] & 0xff) << 16) | ((init[off + 1] & 0xff) << 8) | (init[off + 2] & 0xff);
        int settingsType = init[off + 3] & 0xff;
        check(settingsType == 0x4 && settingsLen == 30,
                "First H2 frame must be 30-byte SETTINGS, got type=" + settingsType + " len=" + settingsLen);
        boolean found4MbStreamWindow = false;
        for (int p = off + 9; p + 6 <= off + 9 + settingsLen; p += 6) {
            int id = ((init[p] & 0xff) << 8) | (init[p + 1] & 0xff);
            int val = ((init[p + 2] & 0xff) << 24) | ((init[p + 3] & 0xff) << 16)
                    | ((init[p + 4] & 0xff) << 8) | (init[p + 5] & 0xff);
            if (id == 0x4 && val == 4_194_304) found4MbStreamWindow = true;
        }
        check(found4MbStreamWindow, "SETTINGS must advertise INITIAL_WINDOW_SIZE=4_194_304");

        int wuOff = off + 9 + settingsLen;
        int wuLen = ((init[wuOff] & 0xff) << 16) | ((init[wuOff + 1] & 0xff) << 8) | (init[wuOff + 2] & 0xff);
        int wuType = init[wuOff + 3] & 0xff;
        int wuSid = ((init[wuOff + 5] & 0x7f) << 24) | ((init[wuOff + 6] & 0xff) << 16)
                | ((init[wuOff + 7] & 0xff) << 8) | (init[wuOff + 8] & 0xff);
        int wuInc = ((init[wuOff + 9] & 0x7f) << 24) | ((init[wuOff + 10] & 0xff) << 16)
                | ((init[wuOff + 11] & 0xff) << 8) | (init[wuOff + 12] & 0xff);
        check(wuType == 0x8 && wuLen == 4 && wuSid == 0,
                "Initial connection WINDOW_UPDATE must follow SETTINGS on stream 0");
        check(wuInc == (4_194_304 - 65_535),
                "Initial connection WINDOW_UPDATE increment must be 4_194_304 - 65_535, got " + wuInc);

        // 2. Peer WINDOW_UPDATE (0x8) & SETTINGS (0x4 INITIAL_WINDOW_SIZE) + batched RX WINDOW_UPDATE
        PipedOutputStream peerToClient = new PipedOutputStream();
        PipedInputStream clientIn = new PipedInputStream(peerToClient, 512_000);
        ByteArrayOutputStream clientOut = new ByteArrayOutputStream();
        List<byte[]> receivedPkts = new CopyOnWriteArrayList<>();
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier carrier =
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                        null, null, clientIn, clientOut, receivedPkts::add, true);
        try {
            // Peer SETTINGS: INITIAL_WINDOW_SIZE = 1_048_576, MAX_FRAME_SIZE = 32_768
            byte[] peerSettings = new byte[]{
                    0x00, 0x04, 0x00, 0x10, 0x00, 0x00,
                    0x00, 0x05, 0x00, 0x00, (byte) 0x80, 0x00
            };
            peerToClient.write(buildH2Frame(0x4, 0x0, 0, peerSettings));
            // Peer WINDOW_UPDATE stream 0 (+2_000_000) and stream 1 (+500_000)
            peerToClient.write(buildH2Frame(0x8, 0x0, 0, new byte[]{0x00, 0x1e, (byte) 0x84, (byte) 0x80}));
            peerToClient.write(buildH2Frame(0x8, 0x0, 1, new byte[]{0x00, 0x07, (byte) 0xa1, 0x20}));
            peerToClient.flush();

            long deadline = System.currentTimeMillis() + 2_000L;
            while (carrier.peerConnSendWindow() != (65_535L + 2_000_000L)
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L);
            }
            check(carrier.peerConnSendWindow() == 65_535L + 2_000_000L,
                    "Peer stream-0 WINDOW_UPDATE must raise peerConnSendWindow, got " + carrier.peerConnSendWindow());
            check(carrier.peerStreamSendWindow() == 1_048_576L + 500_000L,
                    "Peer SETTINGS 0x4 + stream-1 WINDOW_UPDATE must raise peerStreamSendWindow, got "
                            + carrier.peerStreamSendWindow());
            check(carrier.peerMaxFrameSize() == 32_768,
                    "Peer SETTINGS 0x5 must update peerMaxFrameSize, got " + carrier.peerMaxFrameSize());

            // Inbound DATA batching: 10 x 16KB = 160KB (< 262_144) must NOT emit WINDOW_UPDATE yet
            byte[] dummyCapPayload = new byte[16_384];
            dummyCapPayload[0] = 0x01; // non-zero capsule type
            dummyCapPayload[1] = 0x7f; // 2-byte varint length 16381
            dummyCapPayload[1] = (byte) ((16_381 >>> 8) | 0x40);
            dummyCapPayload[2] = (byte) (16_381 & 0xff);
            for (int i = 0; i < 10; i++) {
                peerToClient.write(buildH2Frame(0x0, 0x0, 1, dummyCapPayload));
            }
            peerToClient.flush();
            Thread.sleep(100L);
            check(carrier.pendingRxWindowCredit() == 163_840,
                    "Under 262_144 threshold, inbound credit must batch instead of flushing every frame, got "
                            + carrier.pendingRxWindowCredit());
            int wuCountBefore = countH2FramesOfType(clientOut.toByteArray(), 0x8);
            check(wuCountBefore == 0, "Expected 0 WINDOW_UPDATE frames before 262_144B threshold, got " + wuCountBefore);

            // Push 6 more 16KB frames (total 16 * 16_384 = 262_144 exact) -> triggers ONE batched pair (stream 0 + stream 1)
            for (int i = 0; i < 6; i++) {
                peerToClient.write(buildH2Frame(0x0, 0x0, 1, dummyCapPayload));
            }
            peerToClient.flush();
            long wuDeadline = System.currentTimeMillis() + 2_000L;
            while (countH2FramesOfType(clientOut.toByteArray(), 0x8) < 2
                    && System.currentTimeMillis() < wuDeadline) {
                Thread.sleep(10L);
            }
            int wuCountAfter = countH2FramesOfType(clientOut.toByteArray(), 0x8);
            check(wuCountAfter == 2,
                    "Crossing 262_144B must emit exactly 1 batched stream-0 + stream-1 WINDOW_UPDATE pair, got "
                            + wuCountAfter);
            check(carrier.pendingRxWindowCredit() == 0,
                    "pendingRxWindowCredit must reset to 0 after batched flush");
        } finally {
            carrier.close();
            try { peerToClient.close(); } catch (Throwable ignored) {}
        }
    }

    private static int countH2FramesOfType(byte[] wire, int targetType) {
        int count = 0;
        int i = 0;
        while (i + 9 <= wire.length) {
            int len = ((wire[i] & 0xff) << 16) | ((wire[i + 1] & 0xff) << 8) | (wire[i + 2] & 0xff);
            int type = wire[i + 3] & 0xff;
            if (i + 9 + len > wire.length) break;
            if (type == targetType) count++;
            i += 9 + len;
        }
        return count;
    }

    private static void testH2AsyncTxDecouplingAndStallWatchdog() throws Exception {
        // 1. Block OutputStream.write() on colgram-masque-h2-tx and prove readLoop() NEVER blocks!
        PipedOutputStream peerToClient = new PipedOutputStream();
        PipedInputStream clientIn = new PipedInputStream(peerToClient, 65_536);
        CountDownLatch txEnteredWrite = new CountDownLatch(1);
        CountDownLatch releaseTxWrite = new CountDownLatch(1);
        AtomicBoolean rawSocketClosed = new AtomicBoolean(false);
        Socket mockRawSock = new Socket() {
            @Override public void close() {
                rawSocketClosed.set(true);
                releaseTxWrite.countDown();
            }
            @Override public boolean isClosed() { return rawSocketClosed.get(); }
        };
        OutputStream blockingOut = new OutputStream() {
            @Override public void write(int b) throws IOException { write(new byte[]{(byte) b}, 0, 1); }
            @Override public void write(byte[] b, int off, int len) throws IOException {
                txEnteredWrite.countDown();
                try {
                    releaseTxWrite.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    throw new IOException("interrupted");
                }
                if (rawSocketClosed.get()) throw new IOException("force closed");
            }
        };
        List<byte[]> rxPackets = new CopyOnWriteArrayList<>();
        CountDownLatch rxPacketArrived = new CountDownLatch(1);
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier carrier =
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                        null, mockRawSock, clientIn, blockingOut, pkt -> {
                            rxPackets.add(pkt);
                            rxPacketArrived.countDown();
                        }, true);
        try {
            // Trigger a blocking write on colgram-masque-h2-tx
            carrier.sendIpPacket(new byte[]{0x45, 0, 0, 20, 0, 0, 0, 0, 64, 6, 0, 0, 10, 0, 0, 1, 1, 1, 1, 1});
            check(txEnteredWrite.await(2, TimeUnit.SECONDS),
                    "colgram-masque-h2-tx must pick up queued IP packet asynchronously");
            long stallStart = carrier.writeInFlightSinceMs();
            check(stallStart > 0L, "writeInFlightSinceMs must be non-zero while TX write is blocked");

            // While TX is completely wedged in blockingOut.write(), send an inbound PING + DATA capsule!
            peerToClient.write(buildH2Frame(0x6, 0x0, 0, "12345678".getBytes(StandardCharsets.US_ASCII)));
            byte[] ipv4 = new byte[]{0x45, 0, 0, 20, 0, 1, 0x40, 0, 64, 6, 0, 0, 1, 1, 1, 1, 10, 0, 0, 1};
            byte[] cap = new byte[2 + ipv4.length];
            cap[0] = 0x00;
            cap[1] = (byte) ipv4.length;
            System.arraycopy(ipv4, 0, cap, 2, ipv4.length);
            peerToClient.write(buildH2Frame(0x0, 0x0, 1, cap));
            peerToClient.flush();

            check(rxPacketArrived.await(2, TimeUnit.SECONDS),
                    "readLoop() MUST deliver inbound DATA packets even while TX out.write() is wedged!");
            check(rxPackets.size() == 1 && Arrays.equals(ipv4, rxPackets.get(0)),
                    "Delivered IPv4 packet must match exact bytes");

            // LocalMasqueH2Bridge health check detects wedged carrier > 8s & fail streak >= 4
            try (ServerSocket dummySs = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge bridge =
                        new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge(null);
                try {
                    bridge.setBoundForTest(dummySs);
                    bridge.setCarrierForTest(carrier);
                    check(bridge.maxWorkerThreadsForTest() >= 64,
                            "LocalMasqueH2Bridge workers pool must support >= 64 threads");
                    check(bridge.isHealthyAt(stallStart + 2_000L),
                            "Bridge must report healthy while write stall is < 8s");
                    check(!bridge.isHealthyAt(stallStart + 8_500L),
                            "Bridge must report UNHEALTHY when carrier write stall exceeds 8s");
                    bridge.setCarrierForTest(null);
                    bridge.setConsecutiveCarrierFailStreakForTest(4);
                    check(!bridge.isHealthyAt(stallStart + 1_000L),
                            "Bridge must report UNHEALTHY when consecutive fail streak >= 4");
                } finally {
                    bridge.setCarrierForTest(null);
                    bridge.close();
                }
            }

            // Watchdog force-closes stalled TX carrier after 6_000ms
            check(!carrier.checkWatchdogAt(stallStart + 5_000L),
                    "Watchdog must not kill TX write before 6000ms");
            check(carrier.checkWatchdogAt(stallStart + 6_500L),
                    "Watchdog MUST force-close carrier when single TX write exceeds 6000ms");
            check(!carrier.isOpen() && rawSocketClosed.get(),
                    "Force-closed carrier must close rawSock and mark carrier closed");
        } finally {
            releaseTxWrite.countDown();
            carrier.close();
            try { peerToClient.close(); } catch (Throwable ignored) {}
        }

        // 2. Verify periodic H2 PING (15s interval) + 6s PING ACK timeout auto-close
        ByteArrayOutputStream pingOut = new ByteArrayOutputStream();
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier pingCarrier =
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                        null, null, new ByteArrayInputStream(new byte[0]), pingOut, null, false);
        long base = System.nanoTime() / 1_000_000L;
        check(!pingCarrier.checkWatchdogAt(base + 14_000L), "No PING before 15s idle");
        check(pingCarrier.pingSentAtMs() == 0L, "pingSentAtMs must stay 0 before 15s idle");
        check(!pingCarrier.checkWatchdogAt(base + 15_500L), "At 15.5s idle, enqueue PING without closing yet");
        check(pingCarrier.pingSentAtMs() == base + 15_500L && pingCarrier.queuedTxCount() >= 1,
                "Watchdog must enqueue H2 PING at >= 15s idle");
        check(!pingCarrier.checkWatchdogAt(base + 15_500L + 8_500L), "No timeout before 9.0s PING ACK window");
        check(!pingCarrier.checkWatchdogAt(base + 15_500L + 9_100L) && pingCarrier.isOpen(),
                "CG50: 1st missed idle H2 PING ACK retries instead of force-closing immediately");
        check(pingCarrier.consecutiveMissedPingAcksForTest() == 1
                        && pingCarrier.pingSentAtMs() == base + 15_500L + 9_100L,
                "CG50: 1st missed idle PING re-arms retry PING");
        check(pingCarrier.checkWatchdogAt(base + 15_500L + 9_100L + 9_100L),
                "CG50: 2 consecutive missed H2 PING ACKs (>9.0s each) MUST force-close carrier");
        check(!pingCarrier.isOpen(), "Carrier must be closed after 2 missed H2 PING ACKs");
    }

    private static void testDrainCapsules2ByteQuicVarintSafety() throws Exception {
        List<byte[]> delivered = new ArrayList<>();
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier carrier =
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                        null, null, new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(),
                        delivered::add, false);

        // 1. Unknown 2-byte QUIC varint capsule type 0x45 0x01 (starts with 0x45, top nibble 4!)
        //    with 24-byte non-IPv4 payload, followed immediately by a 0x00 DATAGRAM capsule
        //    whose length is a 2-byte QUIC varint (0x40 0x50 = 80 bytes).
        byte[] unknownPayload = new byte[24];
        Arrays.fill(unknownPayload, (byte) 0xAB);
        byte[] realIpv4 = new byte[80];
        realIpv4[0] = 0x45;
        realIpv4[2] = 0x00;
        realIpv4[3] = 80;
        realIpv4[9] = 6;
        for (int i = 20; i < 80; i++) realIpv4[i] = (byte) (i & 0xff);

        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        // Capsule 1: 2-byte varint type 0x45 0x01, 1-byte len 24, 24 bytes
        stream.write(0x45); stream.write(0x01);
        stream.write(24);
        stream.write(unknownPayload);
        // Capsule 2: type 0x00, 2-byte varint len (80 -> 0x40 0x50), 80-byte IPv4 packet
        stream.write(0x00);
        stream.write(0x40); stream.write(80);
        stream.write(realIpv4);

        byte[] combined = stream.toByteArray();
        // Feed split right in the middle of the 2-byte varint capsule to test reassembly too!
        carrier.feedCapsuleBytesForTest(Arrays.copyOfRange(combined, 0, 35));
        check(delivered.isEmpty(), "Partial capsule must wait for trailing bytes without misparsing 0x45 as IPv4");
        carrier.feedCapsuleBytesForTest(Arrays.copyOfRange(combined, 35, combined.length));
        check(delivered.size() == 1,
                "Must skip 2-byte QUIC varint capsule 0x45 0x01 and deliver exactly 1 DATAGRAM packet, got "
                        + delivered.size());
        check(Arrays.equals(realIpv4, delivered.get(0)),
                "Delivered DATAGRAM IPv4 packet after 2-byte varint length must match byte-for-byte");
    }

    private static void testMasqueTcpFlowRingBufferUnscaledSynAckAndNoSack() throws Exception {
        byte[] srcIp = new byte[]{(byte) 172, 16, 0, 2};
        byte[] dstIp = new byte[]{(byte) 149, (byte) 154, (byte) 167, (byte) 220};
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow flow =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow(
                        null, null, srcIp, dstIp, 51234, 443);
        List<byte[]> emitted = new CopyOnWriteArrayList<>();
        flow.setTestTxSink(emitted::add);

        // 1. Outgoing SYN must NOT contain SACK-permitted option (0x04, 0x02)
        flow.emitSynForTest();
        check(emitted.size() == 1, "SYN must emit 1 IPv4/TCP packet");
        byte[] synPkt = emitted.get(0);
        int synDoff = ((synPkt[32] >>> 4) & 0xf) * 4;
        boolean foundSackPerm = false;
        for (int i = 20 + 20; i < 20 + synDoff; ) {
            int kind = synPkt[i] & 0xff;
            if (kind == 0) break;
            if (kind == 1) { i++; continue; }
            int optLen = synPkt[i + 1] & 0xff;
            if (kind == 4 && optLen == 2) foundSackPerm = true;
            i += Math.max(1, optLen);
        }
        check(!foundSackPerm, "Outgoing SYN must omit SACK-permitted (0x04 0x02) option");

        // 2. RFC 7323: SYN+ACK rawWnd MUST NOT be multiplied by peerWndScale; normal ACK MUST be scaled
        long serverIsn = 1_000_000L;
        byte[] synAckOpts = new byte[]{0x03, 0x03, 0x07, 0x01}; // WScale 7 -> 128x
        byte[] synAck = buildSyntheticIpv4TcpPacket(
                dstIp, srcIp, 443, 51234, serverIsn, (flow.synSeqForTest() + 1L) & 0xffffffffL,
                0x12, 29200, synAckOpts, null);
        flow.onInboundSegment(synAck, 20);
        check(flow.peerWndScaleForTest() == 128, "SYN+ACK WScale=7 must set peerWndScale=128");
        check(flow.peerAdvWndForTest() == 29200L,
                "RFC 7323: SYN+ACK rawWnd 29200 must stay unscaled, got " + flow.peerAdvWndForTest());

        byte[] dataAck = buildSyntheticIpv4TcpPacket(
                dstIp, srcIp, 443, 51234, serverIsn + 1L, (flow.synSeqForTest() + 1L) & 0xffffffffL,
                0x10, 500, null, null);
        flow.onInboundSegment(dataAck, 20);
        check(flow.peerAdvWndForTest() == 500L * 128L,
                "Post-SYN ACK rawWnd 500 must scale by 128 -> 64000, got " + flow.peerAdvWndForTest());

        // 3. Ring-buffer read() across wrap-around (> 262_144B total) + window-update ACK on low-water drain
        int totalChunks = 360; // 360 * 1000B = 360KB > 262_144B capacity (exercises wrap-around!)
        int chunkSize = 1000;
        long nextSeq = serverIsn + 1L;
        // First fill 210KB so free space (52KB) drops below RX_BUF_CAPACITY/4 (65_536B)
        ByteArrayOutputStream expected = new ByteArrayOutputStream(totalChunks * chunkSize);
        for (int c = 0; c < 210; c++) {
            byte[] payload = new byte[chunkSize];
            for (int j = 0; j < chunkSize; j++) payload[j] = (byte) ((c * 31 + j) & 0xff);
            expected.write(payload);
            byte[] seg = buildSyntheticIpv4TcpPacket(
                    dstIp, srcIp, 443, 51234, nextSeq, (flow.synSeqForTest() + 1L) & 0xffffffffL,
                    0x18, 500, null, payload);
            flow.onInboundSegment(seg, 20);
            nextSeq = (nextSeq + chunkSize) & 0xffffffffL;
        }
        int emittedBeforeDrain = emitted.size();
        ByteArrayOutputStream actual = new ByteArrayOutputStream(totalChunks * chunkSize);
        byte[] readBuf = new byte[8192];
        int drained = 0;
        while (drained < 100_000) {
            int n = flow.read(readBuf, 0, readBuf.length);
            check(n > 0, "Ring-buffer read must return positive byte count");
            actual.write(readBuf, 0, n);
            drained += n;
        }
        check(emitted.size() > emittedBeforeDrain,
                "Draining rxRing past low-water mark MUST emit a TCP window-update ACK");

        // Now push remaining 150KB (wrapping around rxRing[262_144]) and drain all remaining bytes
        for (int c = 210; c < totalChunks; c++) {
            byte[] payload = new byte[chunkSize];
            for (int j = 0; j < chunkSize; j++) payload[j] = (byte) ((c * 31 + j) & 0xff);
            expected.write(payload);
            byte[] seg = buildSyntheticIpv4TcpPacket(
                    dstIp, srcIp, 443, 51234, nextSeq, (flow.synSeqForTest() + 1L) & 0xffffffffL,
                    0x18, 500, null, payload);
            flow.onInboundSegment(seg, 20);
            nextSeq = (nextSeq + chunkSize) & 0xffffffffL;
        }
        while (actual.size() < expected.size()) {
            int n = flow.read(readBuf, 0, readBuf.length);
            check(n > 0, "Wrap-around ring-buffer read must return positive byte count");
            actual.write(readBuf, 0, n);
        }
        check(flow.rxBufferedBytesForTest() == 0, "rxRing must be completely empty after full drain");
        check(Arrays.equals(expected.toByteArray(), actual.toByteArray()),
                "360KB ring-buffer stream across wrap-around must match bit-for-bit");
    }

    private static void testDc4TempIpRemovedAndWriteFirstPayloadPreservation() throws Exception {
        // 1. 194.221.250.50 removed from generic DC4 candidates while dcIdFor("194.221.250.50") stays 4
        ColgramTelegramDcAddresses.clearDynamicMapForTest();
        String[] dc4Cands = ColgramTelegramDcAddresses.candidatesFor("149.154.167.91");
        boolean foundTempIp = false;
        for (String c : dc4Cands) {
            if ("194.221.250.50".equals(c)) foundTempIp = true;
        }
        check(!foundTempIp, "194.221.250.50 MUST NOT be in generic DC4 candidatesFor(149.154.167.91)");
        check(ColgramTelegramDcAddresses.dcIdFor("194.221.250.50") == 4,
                "dcIdFor(194.221.250.50) must still classify as DC4");

        // 2. writeFirstPayloadForL3Relay NEVER splits TLS over encrypted loopback OR FakeTLS
        byte[] fakeTlsCh = buildTlsClientHelloWithSni("www.google.com");
        ByteArrayOutputStream fakeOut = new ByteArrayOutputStream();
        ColgramDpiBypass.writeFirstPayloadForL3Relay(fakeOut, fakeTlsCh, fakeTlsCh.length, false, true);
        check(Arrays.equals(fakeTlsCh, fakeOut.toByteArray()),
                "FakeTLS ClientHello (telegramTarget=true, non-telegram SNI) MUST be forwarded verbatim (HMAC intact)");

        byte[] normalCh = buildTlsClientHelloWithSni("kws4.web.telegram.org");
        ByteArrayOutputStream loopbackOut = new ByteArrayOutputStream();
        ColgramDpiBypass.writeFirstPayloadForL3Relay(loopbackOut, normalCh, normalCh.length, true, true);
        check(Arrays.equals(normalCh, loopbackOut.toByteArray()),
                "Encrypted loopback relay (LocalMasqueH2Bridge) MUST forward TLS ClientHello verbatim without splitting");

        ByteArrayOutputStream plainExternalOut = new ByteArrayOutputStream();
        ColgramDpiBypass.writeFirstPayloadForL3Relay(plainExternalOut, normalCh, normalCh.length, false, false);
        check(plainExternalOut.toByteArray().length == normalCh.length + 5,
                "Plaintext external L3 relay must still split standard TLS ClientHello into 2 RFC records");
    }

    private static void testSilentNonWssCircuitBreakerAndLoopbackRecycle() throws Exception {
        ColgramDpiBypass.clearNonWssEndpointsForTest();
        // 1. Deterministic 3-strike / 15s window / 120s TTL circuit-breaker unit checks
        long t0 = 500_000L;
        check(!ColgramDpiBypass.recordSilentNonWssEndpointFailureAt("194.221.250.50", 443, t0),
                "Strike 1 must not trip circuit");
        check(!ColgramDpiBypass.recordSilentNonWssEndpointFailureAt("194.221.250.50", 443, t0 + 3_000L),
                "Strike 2 must not trip circuit");
        check(!ColgramDpiBypass.isSilentNonWssEndpointTrippedAt("194.221.250.50", 443, t0 + 3_000L),
                "Not tripped after 2 strikes");
        check(ColgramDpiBypass.recordSilentNonWssEndpointFailureAt("194.221.250.50", 443, t0 + 6_000L),
                "Strike 3 within 15s MUST trip silentNonWssEndpoints circuit-breaker");
        check(ColgramDpiBypass.isSilentNonWssEndpointTrippedAt("194.221.250.50", 443, t0 + 125_999L),
                "Circuit-breaker must remain open for full 120s");
        check(!ColgramDpiBypass.isSilentNonWssEndpointTrippedAt("194.221.250.50", 443, t0 + 126_000L),
                "Circuit-breaker must expire cleanly after 120s");
        check(!ColgramDpiBypass.isSilentNonWssEndpointTrippedAt("149.154.167.91", 443, t0 + 10_000L),
                "Tripping 194.221.250.50:443 must NEVER affect healthy 149.154.167.91:443");

        // 2. End-to-end SOCKS5 fast-reject (05 04) with ZERO MASQUE dial
        ColgramDpiBypass.clearNonWssEndpointsForTest();
        ColgramProxyManager.clearPoolsForTest();
        ColgramProxyManager.setNetworkOfflineForTest(false);
        ColgramDpiBypass.setStrictL3WhitelistForTest(true);
        AtomicInteger mockMasqueAccepts = new AtomicInteger(0);
        try (ServerSocket mockMasque = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            int mockPort = mockMasque.getLocalPort();
            ColgramWarpMasqueTunnel.setLocalBridgePortForTest(mockPort);
            Thread acceptSpy = new Thread(() -> {
                while (!mockMasque.isClosed()) {
                    try (Socket s = mockMasque.accept()) {
                        mockMasqueAccepts.incrementAndGet();
                    } catch (Throwable ignored) {
                        return;
                    }
                }
            }, "cg39-masque-spy");
            acceptSpy.setDaemon(true);
            acceptSpy.start();

            ColgramDpiBypass.startImmediately();
            long deadline = System.currentTimeMillis() + 2_000L;
            while (!ColgramDpiBypass.isBound() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L);
            }
            int dpiPort = ColgramDpiBypass.activePort();
            check(dpiPort > 0, "DPI listener must bind");

            // Trip 194.221.250.50:443 with 3 consecutive silent failures
            ColgramDpiBypass.markNonWssEndpoint("194.221.250.50", 443);
            ColgramDpiBypass.recordSilentNonWssEndpointFailure("194.221.250.50", 443);
            ColgramDpiBypass.recordSilentNonWssEndpointFailure("194.221.250.50", 443);
            ColgramDpiBypass.recordSilentNonWssEndpointFailure("194.221.250.50", 443);

            long tStart = System.currentTimeMillis();
            try (Socket c = new Socket("127.0.0.1", dpiPort)) {
                c.setSoTimeout(3_000);
                c.getOutputStream().write(new byte[]{0x05, 0x01, 0x00});
                c.getOutputStream().flush();
                byte[] greet = new byte[2];
                check(c.getInputStream().read(greet) == 2 && greet[0] == 5 && greet[1] == 0, "SOCKS5 greet ok");
                c.getOutputStream().write(new byte[]{
                        0x05, 0x01, 0x00, 0x01,
                        (byte) 194, (byte) 221, (byte) 250, 50,
                        0x01, (byte) 0xBB
                });
                c.getOutputStream().flush();
                byte[] rep = new byte[10];
                int n = c.getInputStream().read(rep);
                long elapsed = System.currentTimeMillis() - tStart;
                check(n >= 2 && rep[0] == 0x05 && rep[1] == 0x04,
                        "Tripped silent non-WSS endpoint must fast-reject with SOCKS5 05 04");
                check(elapsed >= 400L, "Tripped silent non-WSS reject must pace ~500ms, got " + elapsed + "ms");
            }
            check(mockMasqueAccepts.get() == 0,
                    "Tripped silent non-WSS endpoint MUST launch ZERO MASQUE dials, got " + mockMasqueAccepts.get());
        } finally {
            ColgramDpiBypass.stop();
            ColgramWarpMasqueTunnel.setLocalBridgePortForTest(0);
            ColgramDpiBypass.clearNonWssEndpointsForTest();
        }

        // 3. markRelayFailed() on active loopback MASQUE port recycles after 2 fails within 10s when unhealthy (CG50)
        AtomicReference<String> recycleReason = new AtomicReference<>(null);
        AtomicInteger recycleCount = new AtomicInteger(0);
        ColgramWarpMasqueTunnel.setLocalBridgePortForTest(43999);
        ColgramWarpMasqueTunnel.setLocalBridgeHealthyForTest(Boolean.FALSE);
        ColgramWarpMasqueTunnel.resetUnhealthyRecycleCooldownForTest();
        ColgramWarpMasqueTunnel.setLocalBridgeRecycleHookForTest(r -> {
            recycleReason.set(r);
            recycleCount.incrementAndGet();
        });
        try {
            ColgramDpiBypass.resetLoopbackBridgeFailStreak();
            ColgramDpiBypass.markRelayFailed("127.0.0.1", 43999);
            check(recycleCount.get() == 0, "1 loopback dial fail must not trigger carrier recycle yet");
            ColgramDpiBypass.markRelayFailed("127.0.0.1", 43999);
            check(recycleCount.get() == 1 && "dpi-fail-streak".equals(recycleReason.get()),
                    "2nd loopback dial fail within 10s MUST trigger recycleLocalBridgeCarrier(\"dpi-fail-streak\")");
        } finally {
            ColgramWarpMasqueTunnel.setLocalBridgeRecycleHookForTest(null);
            ColgramWarpMasqueTunnel.setLocalBridgeHealthyForTest(null);
            ColgramWarpMasqueTunnel.setLocalBridgePortForTest(0);
            ColgramWarpMasqueTunnel.resetUnhealthyRecycleCooldownForTest();
            ColgramDpiBypass.resetLoopbackBridgeFailStreak();
        }
    }

    private static void testStrictL3AmbiguousDc4RoutingAndWatchdogHealth() throws Exception {
        // 1. CG40: Over LocalMasqueH2Bridge, strict-L3 ambiguous IP 149.154.167.92:443 dials DIRECT
        //    raw MTProto TCP (no double TLS+WSS!); when WSS-over-relay fallback IS explicitly invoked,
        //    +4 routes to kws4.web.telegram.org and -4 routes to kws4-1.web.telegram.org!
        ColgramDpiBypass.clearNonWssEndpointsForTest();
        ColgramProxyManager.clearPoolsForTest();
        ColgramProxyManager.setNetworkOfflineForTest(false);
        ColgramConfig.resetForTest();
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        ColgramDpiBypass.setCellularNetwork(true);
        ColgramDpiBypass.setStrictL3WhitelistForTest(true);

        // Case A: LocalMasqueH2Bridge dials direct raw MTProto 149.154.167.92:443 FIRST (no double TLS+WSS)
        List<String> requestedTargets = new CopyOnWriteArrayList<>();
        try (ServerSocket mockMasque = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            int mockPort = mockMasque.getLocalPort();
            ColgramWarpMasqueTunnel.setLocalBridgePortForTest(mockPort);
            Thread socksSpy = new Thread(() -> {
                while (!mockMasque.isClosed()) {
                    try (Socket s = mockMasque.accept()) {
                        s.setSoTimeout(1_500);
                        InputStream in = s.getInputStream();
                        OutputStream out = s.getOutputStream();
                        int v = in.read();
                        int nm = in.read();
                        if (v != 5 || nm <= 0) continue;
                        ColgramSocks5Codec.readFully(in, nm);
                        out.write(new byte[]{5, 0});
                        out.flush();
                        byte[] hdr = ColgramSocks5Codec.readFully(in, 4);
                        int atyp = hdr[3] & 0xff;
                        if (atyp == 3) {
                            int hl = ColgramSocks5Codec.readByte(in);
                            String host = new String(ColgramSocks5Codec.readFully(in, hl), StandardCharsets.UTF_8);
                            ColgramSocks5Codec.readFully(in, 2);
                            requestedTargets.add(host);
                        } else if (atyp == 1) {
                            byte[] ip = ColgramSocks5Codec.readFully(in, 4);
                            byte[] pt = ColgramSocks5Codec.readFully(in, 2);
                            int port = ((pt[0] & 0xff) << 8) | (pt[1] & 0xff);
                            requestedTargets.add((ip[0] & 0xff) + "." + (ip[1] & 0xff) + "."
                                    + (ip[2] & 0xff) + "." + (ip[3] & 0xff) + ":" + port);
                        }
                        // Reject CONNECT cleanly so test finishes fast after capturing exact requested target
                        out.write(new byte[]{5, 4, 0, 1, 0, 0, 0, 0, 0, 0});
                        out.flush();
                    } catch (Throwable ignored) {
                    }
                }
            }, "cg39-ambig-socks-spy");
            socksSpy.setDaemon(true);
            socksSpy.start();

            ColgramDpiBypass.startImmediately();
            long bindDeadline = System.currentTimeMillis() + 2_000L;
            while (!ColgramDpiBypass.isBound() && System.currentTimeMillis() < bindDeadline) {
                Thread.sleep(10L);
            }
            int dpiPort = ColgramDpiBypass.activePort();
            check(dpiPort > 0, "DPI listener must bind for strict-L3 ambiguous IP test");

            try (Socket c = new Socket("127.0.0.1", dpiPort)) {
                c.setSoTimeout(3_000);
                c.getOutputStream().write(new byte[]{0x05, 0x01, 0x00});
                c.getOutputStream().flush();
                ColgramSocks5Codec.readFully(c.getInputStream(), 2);
                c.getOutputStream().write(new byte[]{
                        0x05, 0x01, 0x00, 0x01,
                        (byte) 149, (byte) 154, (byte) 167, (byte) 92,
                        0x01, (byte) 0xBB
                });
                c.getOutputStream().flush();
                long wait = System.currentTimeMillis() + 2_500L;
                while (requestedTargets.isEmpty() && System.currentTimeMillis() < wait) {
                    Thread.sleep(20L);
                }
            }
            check(!requestedTargets.isEmpty() && "149.154.167.92:443".equals(requestedTargets.get(0)),
                    "CG40: LocalMasqueH2Bridge MUST dial raw MTProto 149.154.167.92:443 first (not double WSS), got "
                            + requestedTargets);
        } finally {
            ColgramDpiBypass.stop();
            ColgramDpiBypass.closeAllActiveSessions();
            ColgramWarpMasqueTunnel.setLocalBridgePortForTest(0);
        }

        // Case B: Isolated mock SOCKS spy so late async fallback from Case A cannot pollute Case B targets;
        // explicit WSS-over-relay fallback preserves +4 -> kws4 and -4 -> kws4-1.
        List<String> wssTargets = new CopyOnWriteArrayList<>();
        try (ServerSocket mockWssMasque = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            int mockWssPort = mockWssMasque.getLocalPort();
            ColgramWarpMasqueTunnel.setLocalBridgePortForTest(mockWssPort);
            Thread wssSpy = new Thread(() -> {
                while (!mockWssMasque.isClosed()) {
                    try (Socket s = mockWssMasque.accept()) {
                        s.setSoTimeout(1_500);
                        InputStream in = s.getInputStream();
                        OutputStream out = s.getOutputStream();
                        int v = in.read();
                        int nm = in.read();
                        if (v != 5 || nm <= 0) continue;
                        ColgramSocks5Codec.readFully(in, nm);
                        out.write(new byte[]{5, 0});
                        out.flush();
                        byte[] hdr = ColgramSocks5Codec.readFully(in, 4);
                        int atyp = hdr[3] & 0xff;
                        if (atyp == 3) {
                            int hl = ColgramSocks5Codec.readByte(in);
                            String host = new String(ColgramSocks5Codec.readFully(in, hl), StandardCharsets.UTF_8);
                            ColgramSocks5Codec.readFully(in, 2);
                            wssTargets.add(host);
                        } else if (atyp == 1) {
                            byte[] ip = ColgramSocks5Codec.readFully(in, 4);
                            byte[] pt = ColgramSocks5Codec.readFully(in, 2);
                            int port = ((pt[0] & 0xff) << 8) | (pt[1] & 0xff);
                            wssTargets.add((ip[0] & 0xff) + "." + (ip[1] & 0xff) + "."
                                    + (ip[2] & 0xff) + "." + (ip[3] & 0xff) + ":" + port);
                        }
                        out.write(new byte[]{5, 4, 0, 1, 0, 0, 0, 0, 0, 0});
                        out.flush();
                    } catch (Throwable ignored) {
                    }
                }
            }, "cg39-ambig-wss-spy");
            wssSpy.setDaemon(true);
            wssSpy.start();

            ColgramProxyChain.Relay relay = new ColgramProxyChain.Relay("127.0.0.1", mockWssPort, true);
            ColgramDpiBypass.dialWssViaL3RelayCascade(
                    "149.154.167.92", 443, false, null, Collections.singletonList(relay));
            check(wssTargets.contains("kws4.web.telegram.org")
                            && !wssTargets.contains("kws4-1.web.telegram.org"),
                    "WSS-over-relay fallback for Main-DC +4 on .92 MUST target kws4.web.telegram.org, got "
                            + wssTargets);
            wssTargets.clear();
            ColgramDpiBypass.dialWssViaL3RelayCascade(
                    "149.154.167.92", 443, true, null, Collections.singletonList(relay));
            check(wssTargets.contains("kws4-1.web.telegram.org"),
                    "WSS-over-relay fallback for Media-DC -4 on .92 MUST target kws4-1.web.telegram.org, got "
                            + wssTargets);
        } finally {
            ColgramWarpMasqueTunnel.setLocalBridgePortForTest(0);
        }

        // 2. ColgramProxyManager: activeWarpMasqueLocalRelay checks isLocalSocksBridgeHealthy(),
        //    and refreshBypassAfterLocalStall recycles active bridge under strictL3
        ColgramDpiBypass.setStrictL3WhitelistForTest(true);
        ColgramWarpMasqueTunnel.setLocalBridgePortForTest(43998);
        ColgramWarpMasqueTunnel.setLocalBridgeHealthyForTest(Boolean.FALSE);
        try {
            List<ColgramProxyChain.Relay> relaysUnhealthy = ColgramProxyManager.getReachableRelays();
            for (ColgramProxyChain.Relay r : relaysUnhealthy) {
                check(!("127.0.0.1".equals(r.host) && r.port == 43998),
                        "Unhealthy local WARP MASQUE bridge must NOT be pinned at slot 0");
            }
            ColgramWarpMasqueTunnel.setLocalBridgeHealthyForTest(Boolean.TRUE);
            List<ColgramProxyChain.Relay> relaysHealthy = ColgramProxyManager.getReachableRelays();
            check(!relaysHealthy.isEmpty() && "127.0.0.1".equals(relaysHealthy.get(0).host)
                            && relaysHealthy.get(0).port == 43998,
                    "Healthy local WARP MASQUE bridge must sit at slot 0");

            AtomicReference<String> stallRecycle = new AtomicReference<>(null);
            ColgramWarpMasqueTunnel.setLocalBridgeRecycleHookForTest(stallRecycle::set);
            // CG50: Healthy bridge is NOT torn down on local stall; only unhealthy (!healthy && !openAndUnwedged) recycles.
            ColgramProxyManager.invokeRefreshBypassAfterLocalStallForTest();
            check(stallRecycle.get() == null,
                    "CG50: refreshBypassAfterLocalStall() must NOT recycle healthy local bridge");
            ColgramWarpMasqueTunnel.setLocalBridgeHealthyForTest(Boolean.FALSE);
            ColgramProxyManager.invokeRefreshBypassAfterLocalStallForTest();
            check("local-stall".equals(stallRecycle.get()),
                    "CG50: refreshBypassAfterLocalStall() under strictL3 must recycle unhealthy bridge (\"local-stall\")");
        } finally {
            ColgramWarpMasqueTunnel.setLocalBridgeRecycleHookForTest(null);
            ColgramWarpMasqueTunnel.setLocalBridgeHealthyForTest(null);
            ColgramWarpMasqueTunnel.setLocalBridgePortForTest(0);
            ColgramDpiBypass.resetL3WhitelistCache();
            ColgramDpiBypass.setCellularNetwork(false);
        }
    }

    private static void testL3HotPool35sTtlAndZeroMsCheckout() throws Exception {
        ColgramTelegramWsBridge.resetNetworkState(false);
        int masquePort = 44123;
        Socket[] p1 = openLoopbackPair();
        Socket[] p2 = openLoopbackPair();
        Socket[] p3 = openLoopbackPair();
        Socket[] p4 = openLoopbackPair();
        try {
            long t0 = 1_000_000L;
            ColgramTelegramWsBridge.WsSession sKws2 = new ColgramTelegramWsBridge.WsSession(
                    2, 2, "127.0.0.1:" + masquePort, "kws2.web.telegram.org",
                    p1[0], p1[0], p1[0].getInputStream(), p1[0].getOutputStream());
            ColgramTelegramWsBridge.WsSession sKws4 = new ColgramTelegramWsBridge.WsSession(
                    4, 4, "127.0.0.1:" + masquePort, "kws4.web.telegram.org",
                    p2[0], p2[0], p2[0].getInputStream(), p2[0].getOutputStream());
            ColgramTelegramWsBridge.WsSession sKws2m = new ColgramTelegramWsBridge.WsSession(
                    2, -2, "127.0.0.1:" + masquePort, "kws2-1.web.telegram.org",
                    p3[0], p3[0], p3[0].getInputStream(), p3[0].getOutputStream());
            ColgramTelegramWsBridge.WsSession sKws4m = new ColgramTelegramWsBridge.WsSession(
                    4, -4, "127.0.0.1:" + masquePort, "kws4-1.web.telegram.org",
                    p4[0], p4[0], p4[0].getInputStream(), p4[0].getOutputStream());

            check(ColgramTelegramWsBridge.L3_HOT_POOL_TTL_MS == 35_000L,
                    "L3_HOT_POOL TTL must be 35_000ms (always refreshed before /apiws 57s cutoff)");
            check(ColgramTelegramWsBridge.offerL3HotForTest(2, masquePort, sKws2, t0), "Offer kws2");
            check(ColgramTelegramWsBridge.offerL3HotForTest(4, masquePort, sKws4, t0), "Offer kws4");
            check(ColgramTelegramWsBridge.offerL3HotForTest(-2, masquePort, sKws2m, t0), "Offer kws2-1");
            check(ColgramTelegramWsBridge.l3HotPoolSizeForTest() == 3,
                    "L3_HOT_POOL should hold 3 hot sockets (kws2, kws4, kws2-1)");

            // Offering kws4-1 replaces kws2-1 so total stays <= 3 (max 1 media socket)
            check(ColgramTelegramWsBridge.offerL3HotForTest(-4, masquePort, sKws4m, t0), "Offer kws4-1");
            check(ColgramTelegramWsBridge.l3HotPoolSizeForTest() == 3 && sKws2m.isClosed(),
                    "L3_HOT_POOL must cap media sockets at 1 across kws2-1/kws4-1");

            // Wrong masquePort never checks out stale socket
            check(ColgramTelegramWsBridge.takeL3HotPrewarmedAt(2, masquePort + 1, t0 + 1_000L, false) == null,
                    "Mismatched masquePort must return null");

            // Valid checkout within 35s TTL returns immediately in 0ms
            ColgramTelegramWsBridge.WsSession hit2 =
                    ColgramTelegramWsBridge.takeL3HotPrewarmedAt(2, masquePort, t0 + 34_999L, false);
            check(hit2 == sKws2 && hit2.fromPrewarm,
                    "L3_HOT_POOL checkout within 35s TTL must return hot socket with fromPrewarm=true");

            // Expired checkout (> 35s TTL) must return null and close expired session
            ColgramTelegramWsBridge.WsSession expired4 =
                    ColgramTelegramWsBridge.takeL3HotPrewarmedAt(4, masquePort, t0 + 35_001L, false);
            check(expired4 == null && sKws4.isClosed(),
                    "L3_HOT_POOL socket older than 35s MUST be rejected & closed");

            // Direct Layer-1 dialWssViaL3RelayCascade 0ms checkout from L3_HOT_POOL without touching TCP port!
            Socket[] p5 = openLoopbackPair();
            try {
                ColgramTelegramWsBridge.WsSession liveKws2 = new ColgramTelegramWsBridge.WsSession(
                        2, 2, "127.0.0.1:" + masquePort, "kws2.web.telegram.org",
                        p5[0], p5[0], p5[0].getInputStream(), p5[0].getOutputStream());
                ColgramWarpMasqueTunnel.setLocalBridgePortForTest(masquePort);
                ColgramTelegramWsBridge.offerL3HotForTest(2, masquePort, liveKws2, System.currentTimeMillis());
                ColgramProxyChain.Relay relay = new ColgramProxyChain.Relay("127.0.0.1", masquePort, true);
                long tDial = System.nanoTime();
                ColgramTelegramWsBridge.WsSession popped = ColgramDpiBypass.dialWssViaL3RelayCascade(
                        "149.154.167.51", 443, false, null, Collections.singletonList(relay));
                long dialMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - tDial);
                check(popped == liveKws2 && popped.fromPrewarm,
                        "dialWssViaL3RelayCascade MUST pop 0ms hot socket from L3_HOT_POOL for active MASQUE port");
                check(dialMs < 200L, "L3_HOT_POOL checkout must complete near-0ms, took " + dialMs + "ms");
            } finally {
                ColgramWarpMasqueTunnel.setLocalBridgePortForTest(0);
                try { p5[0].close(); } catch (Throwable ignored) {}
                try { p5[1].close(); } catch (Throwable ignored) {}
            }
        } finally {
            ColgramTelegramWsBridge.drainL3HotPool();
            for (Socket[] pair : new Socket[][]{p1, p2, p3, p4}) {
                try { pair[0].close(); } catch (Throwable ignored) {}
                try { pair[1].close(); } catch (Throwable ignored) {}
            }
        }
    }
}
