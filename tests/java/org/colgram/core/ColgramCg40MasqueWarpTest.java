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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-JVM verification suite for CG40 Engineer 4:
 * 1. 64 concurrent simultaneous flows through LocalMasqueH2Bridge without deadlock (split txWorkers/rxWorkers).
 * 2. Dual-carrier routing: Main-DCs (+1..+5, .92, DNS :53) -> Interactive carrier;
 *    Media-DCs (-1..-5) & CDN/HTTP -> Bulk carrier, with clean fallback to Interactive when Bulk is down.
 * 3. Delayed/coalesced ACKs: 1,000 inbound 1,200B segments emit <= 260 ACKs (exact 250), plus <=25ms flush
 *    and immediate ACK on FIN/out-of-order.
 * 4. Zero-copy capsuleBuf cursor + adaptive Jacobson/Karels RTO (min 200ms, init 450ms, max 3500ms)
 *    + fast retransmit (dupAck==3) & NewReno partial-ACK recovery + ctrlQueue SYN/ACK priority over full txQueue.
 * 5. ColgramMasqueVpnService.shouldDisallowPackage(own, own) == false (direct tgnet through WARP TUN).
 * 6. ColgramWarp.isPlausibleCloudflareWarpIp allows 8.47.69.0 & 8.6.112.0 while rejecting 8.8.8.8/sinkholes,
 *    and ColgramWarpMasqueTunnel.extractInterfaceIpv4 parses interface.addresses.v4 ignoring endpoint.v4.
 * 7. ColgramSocks5Codec skips 2-byte segmentation and 2ms delay on loopback (127.0.0.1 / ::1).
 */
public final class ColgramCg40MasqueWarpTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg40MasqueWarpTest FAIL [" + checks + "]: " + msg);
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
        out.write(0x00); // capsule type 0x00 = DATAGRAM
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

    private static long readUint32(byte[] b, int off) {
        return ((long) (b[off] & 0xff) << 24)
                | ((long) (b[off + 1] & 0xff) << 16)
                | ((long) (b[off + 2] & 0xff) << 8)
                | ((long) (b[off + 3] & 0xff));
    }

    /** In-memory mock H2/TCP echo peer wired to a real LocalMasqueH2Bridge.H2Carrier. */
    private static final class MockH2EchoCarrier implements AutoCloseable {
        final PipedOutputStream peerToClient;
        final PipedInputStream clientIn;
        final PipedOutputStream clientOut;
        final PipedInputStream peerIn;
        final ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier carrier;
        final AtomicInteger synCount = new AtomicInteger(0);
        final AtomicInteger dataPacketsSeen = new AtomicInteger(0);
        final List<String> dstIpsSeen = new CopyOnWriteArrayList<>();
        final Thread peerThread;
        volatile boolean stopped;

        MockH2EchoCarrier(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge bridge, String name) throws IOException {
            this.peerToClient = new PipedOutputStream();
            this.clientIn = new PipedInputStream(peerToClient, 524_288);
            this.clientOut = new PipedOutputStream();
            this.peerIn = new PipedInputStream(clientOut, 524_288);
            this.carrier = ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                    bridge, null, clientIn, clientOut, null, true);
            // Grant 4MB peer send windows immediately so 64 concurrent flows never hit 64KB H2 stall
            byte[] wu4m = new byte[]{0x00, 0x40, 0x00, 0x00};
            peerToClient.write(buildH2Frame(0x8, 0x0, 0, wu4m));
            peerToClient.write(buildH2Frame(0x8, 0x0, 1, wu4m));
            peerToClient.flush();

            this.peerThread = new Thread(this::runPeerLoop, "cg40-mock-h2-" + name);
            this.peerThread.setDaemon(true);
            this.peerThread.start();
        }

        private void runPeerLoop() {
            DataInputStream dis = new DataInputStream(peerIn);
            java.util.HashMap<Long, Long> serverSeqMap = new java.util.HashMap<>();
            try {
                byte[] hdr = new byte[9];
                while (!stopped) {
                    dis.readFully(hdr);
                    int len = ((hdr[0] & 0xff) << 16) | ((hdr[1] & 0xff) << 8) | (hdr[2] & 0xff);
                    int type = hdr[3] & 0xff;
                    int sid = ((hdr[5] & 0x7f) << 24) | ((hdr[6] & 0xff) << 16)
                            | ((hdr[7] & 0xff) << 8) | (hdr[8] & 0xff);
                    byte[] payload = len > 0 ? new byte[len] : new byte[0];
                    if (len > 0) dis.readFully(payload);
                    if (type != 0x0 || sid != 1 || payload.length < 2) continue;
                    // Parse RFC 9297 capsule type 0x00 + varint length
                    int pos = 0;
                    while (pos + 2 <= payload.length) {
                        int capType = payload[pos++] & 0xff;
                        int firstLen = payload[pos] & 0xff;
                        int prefix = firstLen >>> 6;
                        int lenBytes = 1 << prefix;
                        if (pos + lenBytes > payload.length) break;
                        int capLen = firstLen & 0x3f;
                        for (int k = 1; k < lenBytes; k++) {
                            capLen = (capLen << 8) | (payload[pos + k] & 0xff);
                        }
                        pos += lenBytes;
                        if (pos + capLen > payload.length) break;
                        if (capType == 0 && capLen >= 40) {
                            handleClientIpv4(Arrays.copyOfRange(payload, pos, pos + capLen), serverSeqMap);
                        }
                        pos += capLen;
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        private void handleClientIpv4(byte[] ip, java.util.HashMap<Long, Long> serverSeqMap) throws IOException {
            int ihl = (ip[0] & 0x0f) * 4;
            if (ihl < 20 || ip.length < ihl + 20 || (ip[9] & 0xff) != 6) return;
            byte[] cliIp = Arrays.copyOfRange(ip, 12, 16);
            byte[] srvIp = Arrays.copyOfRange(ip, 16, 20);
            int cliPort = ((ip[ihl] & 0xff) << 8) | (ip[ihl + 1] & 0xff);
            int srvPort = ((ip[ihl + 2] & 0xff) << 8) | (ip[ihl + 3] & 0xff);
            long cliSeq = readUint32(ip, ihl + 4);
            int doff = ((ip[ihl + 12] >>> 4) & 0x0f) * 4;
            int flags = ip[ihl + 13] & 0xff;
            int payLen = Math.max(0, ip.length - (ihl + doff));
            long flowId = (((long) cliPort) << 16) | (srvPort & 0xffffL);

            if ((flags & 0x02) != 0) { // SYN
                synCount.incrementAndGet();
                dstIpsSeen.add((srvIp[0] & 0xff) + "." + (srvIp[1] & 0xff) + "."
                        + (srvIp[2] & 0xff) + "." + (srvIp[3] & 0xff));
                long srvIsn = 500_000L + cliPort;
                serverSeqMap.put(flowId, (srvIsn + 1L) & 0xffffffffL);
                byte[] synAck = buildSyntheticIpv4TcpPacket(
                        srvIp, cliIp, srvPort, cliPort,
                        srvIsn, (cliSeq + 1L) & 0xffffffffL,
                        0x12, 29200, new byte[]{0x03, 0x03, 0x07, 0x01}, null);
                sendReply(synAck);
            } else if (payLen > 0) {
                dataPacketsSeen.incrementAndGet();
                byte[] data = Arrays.copyOfRange(ip, ihl + doff, ihl + doff + payLen);
                long srvSeq = serverSeqMap.getOrDefault(flowId, 500_001L);
                serverSeqMap.put(flowId, (srvSeq + data.length) & 0xffffffffL);
                byte[] echoPkt = buildSyntheticIpv4TcpPacket(
                        srvIp, cliIp, srvPort, cliPort,
                        srvSeq, (cliSeq + payLen) & 0xffffffffL,
                        0x18, 4000, null, data);
                sendReply(echoPkt);
            } else if ((flags & 0x01) != 0) { // FIN
                long srvSeq = serverSeqMap.getOrDefault(flowId, 500_001L);
                byte[] finAck = buildSyntheticIpv4TcpPacket(
                        srvIp, cliIp, srvPort, cliPort,
                        srvSeq, (cliSeq + 1L) & 0xffffffffL,
                        0x11, 4000, null, null);
                sendReply(finAck);
            }
        }

        private synchronized void sendReply(byte[] ipv4) throws IOException {
            byte[] cap = buildDatagramCapsule(ipv4);
            peerToClient.write(buildH2Frame(0x0, 0x0, 1, cap));
            peerToClient.flush();
        }

        @Override
        public void close() {
            stopped = true;
            carrier.close();
            try { peerToClient.close(); } catch (Throwable ignored) {}
            try { clientOut.close(); } catch (Throwable ignored) {}
            try { peerIn.close(); } catch (Throwable ignored) {}
            try { clientIn.close(); } catch (Throwable ignored) {}
        }
    }

    public static void main(String[] args) throws Exception {
        try {
            test64ConcurrentFlowsZeroDeadlock();
            testDualCarrierRoutingAndFallback();
            testDelayedCoalescedAcks1000Segments();
            testZeroCopyCapsuleBufAdaptiveRtoFastRetransmitAndCtrlQueuePriority();
            testWarpSelfExclusionRemoved();
            testCloudflareApiEnrolmentIpsAndInterfaceV4JsonParsing();
            testSocks5CodecSkipsSegmentedSleepOnLoopback();
            System.out.println("ColgramCg40MasqueWarpTest: ALL " + checks + " CHECKS PASSED");
        } finally {
            ColgramTelegramDcAddresses.clearDynamicMapForTest();
        }
    }

    private static void test64ConcurrentFlowsZeroDeadlock() throws Exception {
        final int flowCount = 64;
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge bridge =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge(null);
        try (MockH2EchoCarrier interactive = new MockH2EchoCarrier(bridge, "64-int")) {
            bridge.setCarriersForTest(interactive.carrier, null);
            bridge.startAcceptAndTimersForTest();
            int port = bridge.localPort();
            check(port > 0, "LocalMasqueH2Bridge must bind loopback port");
            check(bridge.maxTxWorkerThreadsForTest() >= 128,
                    "txWorkers max must be >= 128, got " + bridge.maxTxWorkerThreadsForTest());
            check(bridge.maxRxWorkerThreadsForTest() >= 128,
                    "rxWorkers max must be >= 128, got " + bridge.maxRxWorkerThreadsForTest());

            // Open 64 simultaneous sockets and hold ALL 64 open together before closing any
            // (proves zero TX->RX worker pool starvation; old 64-worker single pool deadlocked at #33!).
            CountDownLatch allConnected = new CountDownLatch(flowCount);
            CountDownLatch allEchoed = new CountDownLatch(flowCount);
            CountDownLatch releaseClose = new CountDownLatch(1);
            AtomicInteger succeeded = new AtomicInteger(0);
            AtomicReference<Throwable> firstError = new AtomicReference<>(null);
            ExecutorService clients = Executors.newFixedThreadPool(flowCount);
            try {
                for (int i = 0; i < flowCount; i++) {
                    final int idx = i;
                    clients.execute(() -> {
                        try (Socket s = new Socket()) {
                            s.setTcpNoDelay(true);
                            s.connect(new InetSocketAddress("127.0.0.1", port), 3_000);
                            s.setSoTimeout(5_000);
                            boolean ok = ColgramSocks5Codec.requestConnectHost(
                                    s, "149.154.167.51", 443, null, null);
                            if (!ok) throw new IOException("SOCKS5 connect failed for flow " + idx);
                            allConnected.countDown();
                            // Wait until all 64 flows are simultaneously active in the bridge!
                            if (!allConnected.await(8, TimeUnit.SECONDS)) {
                                throw new IOException("Deadlock waiting for 64 concurrent opens (flow " + idx + ")");
                            }
                            byte[] msg = ("cg40-flow-" + idx + "-echo-payload").getBytes(StandardCharsets.US_ASCII);
                            s.getOutputStream().write(msg);
                            s.getOutputStream().flush();
                            byte[] resp = ColgramSocks5Codec.readFully(s.getInputStream(), msg.length);
                            if (!Arrays.equals(msg, resp)) {
                                throw new IOException("Echo mismatch on flow " + idx);
                            }
                            succeeded.incrementAndGet();
                            allEchoed.countDown();
                            releaseClose.await(5, TimeUnit.SECONDS);
                        } catch (Throwable t) {
                            firstError.compareAndSet(null, t);
                            allConnected.countDown();
                            allEchoed.countDown();
                        }
                    });
                }
                boolean finished = allEchoed.await(10, TimeUnit.SECONDS);
                releaseClose.countDown();
                check(finished, "All 64 concurrent flows MUST echo without deadlock (succeeded="
                        + succeeded.get() + ", err=" + firstError.get() + ")");
                check(firstError.get() == null && succeeded.get() == flowCount,
                        "Expected 64/64 concurrent echoed flows, got " + succeeded.get()
                                + " err=" + firstError.get());
            } finally {
                releaseClose.countDown();
                clients.shutdownNow();
            }
        } finally {
            bridge.close();
        }
    }

    private static void testDualCarrierRoutingAndFallback() throws Exception {
        // 1. Unit classification checks across Main-DCs, ambiguous .92, DNS, Media-DCs, and CDN/HTTP
        String[] interactiveIps = {
                "149.154.175.50", "149.154.175.53", "149.154.167.51",
                "149.154.175.100", "149.154.167.91", "149.154.167.92",
                "91.108.56.130"
        };
        for (String ip : interactiveIps) {
            byte[] raw = InetAddress.getByName(ip).getAddress();
            check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.isInteractiveDestination(raw, 443),
                    "Main-DC / ambiguous .92 must route to Interactive carrier: " + ip);
        }
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.isInteractiveDestination(
                new byte[]{1, 1, 1, 1}, 53), "DNS port 53 must route to Interactive carrier");
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.isInteractiveHostOrDest(
                "kws4.web.telegram.org", new byte[]{(byte) 149, (byte) 154, (byte) 167, (byte) 220}, 443),
                "Main WSS host kws4.web.telegram.org must route Interactive");
        check(!ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.isInteractiveHostOrDest(
                "kws4-1.web.telegram.org", new byte[]{(byte) 149, (byte) 154, (byte) 167, (byte) 220}, 443),
                "Media WSS host kws4-1.web.telegram.org must route Bulk");

        String[] bulkIps = {
                "149.154.175.54", "149.154.167.222", "149.154.175.118",
                "149.154.167.43", "149.154.165.120", "91.108.56.131",
                "149.154.167.99", "93.184.216.34", "142.250.74.46"
        };
        for (String ip : bulkIps) {
            byte[] raw = InetAddress.getByName(ip).getAddress();
            check(!ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.isInteractiveDestination(raw, 443),
                    "Media-DC / CDN / non-Main IP must route to Bulk carrier: " + ip);
        }

        // 2. End-to-end live SOCKS5 verification through Dual Carriers + Bulk->Interactive fallback
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge bridge =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge(null);
        try (MockH2EchoCarrier interactive = new MockH2EchoCarrier(bridge, "dual-int");
             MockH2EchoCarrier bulk = new MockH2EchoCarrier(bridge, "dual-bulk")) {
            bridge.setCarriersForTest(interactive.carrier, bulk.carrier);
            bridge.startAcceptAndTimersForTest();
            int port = bridge.localPort();

            // Main-DC (+2, +4, ambiguous .92, +5) -> Interactive carrier ONLY
            for (String mainIp : new String[]{"149.154.167.51", "149.154.167.91", "149.154.167.92", "91.108.56.130"}) {
                try (Socket s = new Socket("127.0.0.1", port)) {
                    s.setSoTimeout(3_000);
                    check(ColgramSocks5Codec.requestConnectHost(s, mainIp, 443, null, null),
                            "SOCKS5 connect to Main-DC " + mainIp + " must succeed");
                    byte[] ping = "main-rpc".getBytes(StandardCharsets.US_ASCII);
                    s.getOutputStream().write(ping);
                    s.getOutputStream().flush();
                    check(Arrays.equals(ping, ColgramSocks5Codec.readFully(s.getInputStream(), ping.length)),
                            "Main-DC echo mismatch for " + mainIp);
                }
            }
            check(interactive.synCount.get() == 4,
                    "All 4 Main-DC flows must use Interactive carrier, got " + interactive.synCount.get());
            check(bulk.synCount.get() == 0,
                    "Bulk carrier must see 0 Main-DC flows, got " + bulk.synCount.get());

            // Media-DC (-2, -5) and CDN -> Bulk carrier ONLY
            for (String mediaIp : new String[]{"149.154.167.222", "91.108.56.131", "93.184.216.34"}) {
                try (Socket s = new Socket("127.0.0.1", port)) {
                    s.setSoTimeout(3_000);
                    check(ColgramSocks5Codec.requestConnectHost(s, mediaIp, 443, null, null),
                            "SOCKS5 connect to Media/CDN " + mediaIp + " must succeed");
                    byte[] dl = "media-chunk".getBytes(StandardCharsets.US_ASCII);
                    s.getOutputStream().write(dl);
                    s.getOutputStream().flush();
                    check(Arrays.equals(dl, ColgramSocks5Codec.readFully(s.getInputStream(), dl.length)),
                            "Media/CDN echo mismatch for " + mediaIp);
                }
            }
            check(bulk.synCount.get() == 3,
                    "All 3 Media/CDN flows must use Bulk carrier, got " + bulk.synCount.get());
            check(interactive.synCount.get() == 4,
                    "Interactive carrier must see 0 Media/CDN flows while Bulk is open, got " + interactive.synCount.get());

            // Close Bulk carrier -> Media flow MUST fall back transparently to Interactive carrier!
            bulk.carrier.close();
            try (Socket s = new Socket("127.0.0.1", port)) {
                s.setSoTimeout(3_000);
                check(ColgramSocks5Codec.requestConnectHost(s, "149.154.167.222", 443, null, null),
                        "Media flow must transparently fall back to Interactive carrier when Bulk is down");
                byte[] fb = "fallback-ok".getBytes(StandardCharsets.US_ASCII);
                s.getOutputStream().write(fb);
                s.getOutputStream().flush();
                check(Arrays.equals(fb, ColgramSocks5Codec.readFully(s.getInputStream(), fb.length)),
                        "Fallback echo mismatch");
            }
            check(interactive.synCount.get() == 5,
                    "Fallback Media flow must increment Interactive carrier SYN count to 5, got "
                            + interactive.synCount.get());
        } finally {
            bridge.close();
        }
    }

    private static void testDelayedCoalescedAcks1000Segments() throws Exception {
        byte[] srcIp = new byte[]{(byte) 172, 16, 0, 2};
        byte[] dstIp = new byte[]{(byte) 149, (byte) 154, (byte) 167, 51};
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow flow =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow(
                        null, null, srcIp, dstIp, 52000, 443);
        List<byte[]> emitted = new CopyOnWriteArrayList<>();
        flow.setTestTxSink(emitted::add);

        flow.emitSynForTest();
        long srvIsn = 2_000_000L;
        byte[] synAck = buildSyntheticIpv4TcpPacket(
                dstIp, srcIp, 443, 52000, srvIsn, (flow.synSeqForTest() + 1L) & 0xffffffffL,
                0x12, 29200, new byte[]{0x03, 0x03, 0x07, 0x01}, null);
        flow.onInboundSegment(synAck, 20);
        emitted.clear(); // Count ONLY ACKs emitted during the 1,000-segment inbound burst

        long nextSeq = srvIsn + 1L;
        byte[] payload = new byte[1200];
        Arrays.fill(payload, (byte) 0x5A);
        byte[] drainBuf = new byte[32_768];
        long totalRead = 0L;
        for (int i = 0; i < 1_000; i++) {
            byte[] seg = buildSyntheticIpv4TcpPacket(
                    dstIp, srcIp, 443, 52000, nextSeq, (flow.synSeqForTest() + 1L) & 0xffffffffL,
                    0x18, 4000, null, payload);
            flow.onInboundSegment(seg, 20);
            nextSeq = (nextSeq + payload.length) & 0xffffffffL;
            // Drain periodically like rxWorkers does so rxRing never fills during 1.2MB stream
            if (flow.rxBufferedBytesForTest() >= 32_768) {
                while (flow.rxBufferedBytesForTest() > 0) {
                    int n = flow.read(drainBuf, 0, drainBuf.length);
                    if (n <= 0) break;
                    totalRead += n;
                }
            }
        }
        while (flow.rxBufferedBytesForTest() > 0) {
            int n = flow.read(drainBuf, 0, drainBuf.length);
            if (n <= 0) break;
            totalRead += n;
        }
        int ackCount = emitted.size();
        check(totalRead == 1_200_000L, "All 1,200,000B must be delivered intact, got " + totalRead);
        check(ackCount <= 260,
                "Delayed/coalesced ACKs for 1,000 x 1200B segments MUST be <= 260 (down from 1,000!), got " + ackCount);
        check(ackCount == 250,
                "Expected exact 1-per-4 coalesced ACK count (250) on 1,000 in-order segments, got " + ackCount);

        // Single trailing segment -> delayed ACK flushes promptly after <= 25ms timer tick
        emitted.clear();
        byte[] single = buildSyntheticIpv4TcpPacket(
                dstIp, srcIp, 443, 52000, nextSeq, (flow.synSeqForTest() + 1L) & 0xffffffffL,
                0x18, 4000, null, payload);
        flow.onInboundSegment(single, 20);
        nextSeq = (nextSeq + payload.length) & 0xffffffffL;
        check(emitted.isEmpty() && flow.pendingAckSegsForTest() == 1,
                "Single in-order segment must defer ACK until threshold or <=25ms timer");
        long now = System.nanoTime() / 1_000_000L;
        flow.checkRetransmit(now + ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.DELAYED_ACK_TIMEOUT_MS + 1L);
        check(emitted.size() == 1 && flow.pendingAckSegsForTest() == 0,
                "Delayed ACK MUST flush on <=25ms timer tick, emitted=" + emitted.size());

        // Out-of-order segment -> immediate dup-ACK
        emitted.clear();
        byte[] ooo = buildSyntheticIpv4TcpPacket(
                dstIp, srcIp, 443, 52000, nextSeq + 1200L, (flow.synSeqForTest() + 1L) & 0xffffffffL,
                0x18, 4000, null, payload);
        flow.onInboundSegment(ooo, 20);
        check(emitted.size() == 1, "Out-of-order segment MUST trigger immediate dup-ACK");

        // FIN segment -> immediate ACK
        emitted.clear();
        byte[] finSeg = buildSyntheticIpv4TcpPacket(
                dstIp, srcIp, 443, 52000, nextSeq, (flow.synSeqForTest() + 1L) & 0xffffffffL,
                0x11, 4000, null, null);
        flow.onInboundSegment(finSeg, 20);
        check(emitted.size() == 1, "FIN segment MUST trigger immediate ACK");
    }

    private static void testZeroCopyCapsuleBufAdaptiveRtoFastRetransmitAndCtrlQueuePriority() throws Exception {
        // 1. Constants check: 1200B seg payload, 256KB TX window, 512KB RX ring, <=50ms timer tick
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MAX_TCP_SEG_PAYLOAD == 1200,
                "MAX_TCP_SEG_PAYLOAD must be raised to 1200");
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MAX_TX_WINDOW_BYTES == 262_144L,
                "MAX_TX_WINDOW_BYTES must be raised to 262_144 (256KB)");
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.RX_BUF_CAPACITY == 524_288,
                "RX_BUF_CAPACITY must be raised to 524_288 (512KB)");
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.BRIDGE_TIMER_TICK_MS <= 50L,
                "Timer tick must be <= 50ms, got " + ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.BRIDGE_TIMER_TICK_MS);
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MIN_RTO_MS == 200L
                        && ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.INITIAL_RTO_MS == 450L
                        && ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MAX_RTO_MS == 3_500L,
                "Adaptive RTO bounds must be min=200ms, init=450ms, max=3500ms");

        // 2. Zero-copy capsuleBuf cursor: 100 capsules in a single chunk -> 0 compactions!
        List<byte[]> delivered = new ArrayList<>();
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier capCarrier =
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                        null, null, new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(),
                        delivered::add, false);
        ByteArrayOutputStream packed = new ByteArrayOutputStream(16_384);
        for (int i = 0; i < 100; i++) {
            byte[] pkt = new byte[120];
            pkt[0] = 0x45;
            pkt[2] = 0;
            pkt[3] = 120;
            pkt[9] = 6;
            pkt[20] = (byte) i;
            packed.write(buildDatagramCapsule(pkt));
        }
        capCarrier.feedCapsuleBytesForTest(packed.toByteArray());
        check(delivered.size() == 100, "All 100 packed capsules must deliver, got " + delivered.size());
        check(capCarrier.capsuleCompactionsForTest() == 0,
                "Zero-copy capsuleBuf cursor must perform 0 compactions on 100 capsules in 16KB chunk, got "
                        + capCarrier.capsuleCompactionsForTest());
        check(capCarrier.capsuleReadOffForTest() == 0 && capCarrier.capsuleWriteOffForTest() == 0,
                "Cursor must reset cleanly to 0 after draining all capsules");

        // 3. Adaptive Jacobson/Karels RTO + dupAck>=3 Fast Retransmit + NewReno Partial-ACK Recovery
        byte[] srcIp = new byte[]{(byte) 172, 16, 0, 2};
        byte[] dstIp = new byte[]{(byte) 149, (byte) 154, (byte) 167, 91};
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow flow =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow(
                        null, null, srcIp, dstIp, 53000, 443);
        List<byte[]> txPkts = new CopyOnWriteArrayList<>();
        flow.setTestTxSink(txPkts::add);
        check(flow.rtoMsForTest() == 450L, "Initial RTO must be 450ms, got " + flow.rtoMsForTest());

        flow.emitSynForTest();
        long srvIsn = 3_000_000L;
        long cliNext = (flow.synSeqForTest() + 1L) & 0xffffffffL;
        flow.onInboundSegment(buildSyntheticIpv4TcpPacket(
                dstIp, srcIp, 443, 53000, srvIsn, cliNext,
                0x12, 65535, new byte[]{0x03, 0x03, 0x07, 0x01}, null), 20);

        // Low RTT samples converge RTO down to MIN_RTO_MS (200ms)
        for (int i = 0; i < 8; i++) flow.recordRttSampleForTest(25L);
        check(flow.rtoMsForTest() == 200L, "Low RTT samples must clamp RTO to MIN_RTO_MS=200ms, got " + flow.rtoMsForTest());

        // High jittery RTT samples adapt RTO upward and clamp at MAX_RTO_MS (3500ms)
        flow.recordRttSampleForTest(2_000L);
        check(flow.rtoMsForTest() > 600L && flow.rtoMsForTest() <= 3_500L,
                "High jittery RTT must adapt RTO upward within [600, 3500], got " + flow.rtoMsForTest());
        for (int i = 0; i < 8; i++) flow.recordRttSampleForTest(4_000L);
        check(flow.rtoMsForTest() == 3_500L, "Extreme RTT must clamp to MAX_RTO_MS=3500ms, got " + flow.rtoMsForTest());

        // Send 3 x 1200B segments (3600B -> 3 exact MAX_TCP_SEG_PAYLOAD=1200 segments)
        txPkts.clear();
        byte[] bulk3600 = new byte[3_600];
        Arrays.fill(bulk3600, (byte) 0x77);
        flow.write(bulk3600, 0, bulk3600.length);
        check(txPkts.size() == 3, "3600B write must emit exactly 3 x 1200B segments, got " + txPkts.size());
        long seg1Seq = readUint32(txPkts.get(0), 24);
        long seg2Seq = readUint32(txPkts.get(1), 24);
        long seg3End = (readUint32(txPkts.get(2), 24) + 1200L) & 0xffffffffL;
        check(seg2Seq == ((seg1Seq + 1200L) & 0xffffffffL), "Segment 1 payload length must be 1200B");

        // 3 duplicate ACKs for seg1Seq -> immediate Fast Retransmit of seg1 + enter fast recovery
        txPkts.clear();
        byte[] dupAck = buildSyntheticIpv4TcpPacket(
                dstIp, srcIp, 443, 53000, srvIsn + 1L, seg1Seq, 0x10, 4000, null, null);
        flow.onInboundSegment(dupAck, 20);
        flow.onInboundSegment(dupAck, 20);
        check(txPkts.isEmpty(), "2 dupACKs must not fast-retransmit yet");
        flow.onInboundSegment(dupAck, 20);
        check(txPkts.size() == 1 && readUint32(txPkts.get(0), 24) == seg1Seq && flow.inFastRecoveryForTest(),
                "3rd dupACK MUST fast-retransmit seg1 immediately and enter fast recovery");

        // Partial ACK advancing only to seg2Seq (seg2 was ALSO lost!) -> immediate NewReno retransmit of seg2!
        txPkts.clear();
        byte[] partialAck = buildSyntheticIpv4TcpPacket(
                dstIp, srcIp, 443, 53000, srvIsn + 1L, seg2Seq, 0x10, 4000, null, null);
        flow.onInboundSegment(partialAck, 20);
        check(txPkts.size() == 1 && readUint32(txPkts.get(0), 24) == seg2Seq && flow.inFastRecoveryForTest(),
                "Partial ACK during fast recovery MUST immediately retransmit seg2 without waiting for RTO");

        // Full recovery ACK covering seg3End -> exits fast recovery cleanly
        txPkts.clear();
        byte[] fullAck = buildSyntheticIpv4TcpPacket(
                dstIp, srcIp, 443, 53000, srvIsn + 1L, seg3End, 0x10, 4000, null, null);
        flow.onInboundSegment(fullAck, 20);
        check(!flow.inFastRecoveryForTest(), "Full recovery ACK must exit fast recovery");

        // 4. Priority ctrlQueue: fill txQueue completely (512 bulk frames), then enqueue SYN & ACK ->
        //    ZERO drops AND SYN/ACK drain STRICTLY BEFORE all 512 bulk frames!
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier prioCarrier =
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                        null, null, new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(),
                        null, false);
        prioCarrier.applyPeerWindowUpdate(0, 4_000_000);
        prioCarrier.applyPeerWindowUpdate(1, 4_000_000);

        byte[] bulkPkt = buildSyntheticIpv4TcpPacket(
                srcIp, dstIp, 53001, 443, 100L, 1L, 0x18, 4000, null, new byte[100]);
        for (int i = 0; i < ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_TX_QUEUE_CAPACITY + 20; i++) {
            prioCarrier.sendIpPacket(bulkPkt, false);
        }
        check(prioCarrier.txQueueSizeForTest() == ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_TX_QUEUE_CAPACITY,
                "Bulk txQueue must be completely saturated at capacity 512, got " + prioCarrier.txQueueSizeForTest());

        byte[] synPkt = buildSyntheticIpv4TcpPacket(srcIp, dstIp, 53002, 443, 777L, 0L, 0x02, 65535, null, null);
        byte[] ackPkt = buildSyntheticIpv4TcpPacket(srcIp, dstIp, 53002, 443, 778L, 888L, 0x10, 4000, null, null);
        prioCarrier.sendIpPacket(synPkt, true);
        prioCarrier.sendIpPacket(ackPkt, true);
        check(prioCarrier.ctrlQueueSizeForTest() == 2,
                "SYN and ACK MUST NEVER be dropped when bulk txQueue is full; ctrlQueueSize="
                        + prioCarrier.ctrlQueueSizeForTest());

        byte[] firstWire = prioCarrier.pollNextWritableFrameForTest();
        byte[] secondWire = prioCarrier.pollNextWritableFrameForTest();
        byte[] thirdWire = prioCarrier.pollNextWritableFrameForTest();
        check(firstWire != null && containsSubarray(firstWire, synPkt),
                "Priority SYN frame MUST drain #1 ahead of saturated bulk txQueue");
        check(secondWire != null && containsSubarray(secondWire, ackPkt),
                "Priority ACK frame MUST drain #2 ahead of saturated bulk txQueue");
        check(thirdWire != null && containsSubarray(thirdWire, bulkPkt),
                "Bulk data frame drains #3 after priority ctrlQueue empties");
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

    private static void testWarpSelfExclusionRemoved() throws Exception {
        check(!ColgramMasqueVpnService.shouldDisallowPackage("org.colgram.messenger", "org.colgram.messenger"),
                "shouldDisallowPackage(own, own) MUST return false so tgnet routes directly through WARP TUN");
        check(!ColgramMasqueVpnService.shouldDisallowPackage("org.colgram.messenger", "org.telegram.messenger"),
                "shouldDisallowPackage(own, stockTG) must remain false");
        check(!ColgramMasqueVpnService.shouldDisallowPackage("com.example.app", "com.example.app"),
                "shouldDisallowPackage must return false for any package");

        String svcSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramMasqueVpnService.java"),
                StandardCharsets.UTF_8);
        check(!svcSrc.contains("builder.addDisallowedApplication(getPackageName())"),
                "ColgramMasqueVpnService must NOT call builder.addDisallowedApplication(getPackageName())");
    }

    private static void testCloudflareApiEnrolmentIpsAndInterfaceV4JsonParsing() {
        // 1. Cloudflare real api.cloudflareclient.com ranges 8.47.69.0/24 & 8.6.112.0/24 accepted;
        //    8.8.8.8, private, loopback, CGNAT, and ISP sinkholes STILL rejected!
        check(ColgramWarp.isPlausibleCloudflareWarpIp("8.47.69.0"), "8.47.69.0 must be accepted");
        check(ColgramWarp.isPlausibleCloudflareWarpIp("8.47.69.42"), "8.47.69.42 must be accepted");
        check(ColgramWarp.isPlausibleCloudflareWarpIp("8.6.112.0"), "8.6.112.0 must be accepted");
        check(ColgramWarp.isPlausibleCloudflareWarpIp("8.6.112.9"), "8.6.112.9 must be accepted");
        check(!ColgramWarp.isPlausibleCloudflareWarpIp("8.8.8.8"), "8.8.8.8 MUST stay rejected");
        check(!ColgramWarp.isPlausibleCloudflareWarpIp("8.8.4.4"), "8.8.4.4 MUST stay rejected");
        check(!ColgramWarp.isPlausibleCloudflareWarpIp("127.0.0.1"), "127.0.0.1 MUST stay rejected");
        check(!ColgramWarp.isPlausibleCloudflareWarpIp("10.0.0.1"), "10.0.0.1 MUST stay rejected");
        check(!ColgramWarp.isPlausibleCloudflareWarpIp("192.168.1.1"), "192.168.1.1 MUST stay rejected");
        check(!ColgramWarp.isPlausibleCloudflareWarpIp("100.64.0.1"), "100.64.0.1 MUST stay rejected");
        check(!ColgramWarp.isPlausibleCloudflareWarpIp("195.208.131.1"), "ISP sinkhole MUST stay rejected");

        // 2. Fallback Cloudflare API IP list includes 8.47.69.0 and 8.6.112.0 alongside 104.16.*
        List<String> fallbacks = Arrays.asList(ColgramWarp.fallbackCloudflareApiIps());
        check(fallbacks.contains("8.47.69.0") && fallbacks.contains("8.6.112.0")
                        && fallbacks.contains("104.16.192.82") && fallbacks.contains("104.16.24.84"),
                "fallbackCloudflareApiIps must contain 8.47.69.0, 8.6.112.0, 104.16.192.82, 104.16.24.84: "
                        + fallbacks);
        check("8.47.69.0".equals(fallbacks.get(0)),
                "8.47.69.0 should be primary fallback ahead of slow 104.16.*, got " + fallbacks);

        // Candidate builder filters poisoned DNS and preserves live 8.6.112.0 / 8.47.69.0
        List<String> cands = ColgramWarpMasqueTunnel.buildCloudflareApiIpCandidates(
                null, new String[]{"127.0.0.1", "8.8.8.8", "8.6.112.0", "8.47.69.0"});
        check(!cands.contains("127.0.0.1") && !cands.contains("8.8.8.8"),
                "Poisoned/non-CF DNS IPs must be filtered: " + cands);
        check("8.6.112.0".equals(cands.get(0)) && "8.47.69.0".equals(cands.get(1)),
                "Live DNS 8.6.112.0 & 8.47.69.0 must lead API candidates: " + cands);

        // 3. JSON extraction of interface.addresses.v4 MUST ignore endpoint.v4 appearing earlier!
        String realCfPatchJson = "{"
                + "\"id\":\"acc-123\","
                + "\"config\":{"
                + "\"peers\":[{"
                + "\"public_key\":\"MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEtest\","
                + "\"endpoint\":{\"v4\":\"162.159.198.2:0\",\"v6\":\"[2606:4700:d0::a29f:c602]:0\",\"host\":\"engage.cloudflareclient.com:2408\"}"
                + "}],"
                + "\"interface\":{\"addresses\":{\"v4\":\"172.16.0.2\",\"v6\":\"2606:4700:110:8a36::2\"}}"
                + "}}";
        String extracted = ColgramWarpMasqueTunnel.extractInterfaceIpv4(realCfPatchJson);
        check("172.16.0.2".equals(extracted),
                "extractInterfaceIpv4 MUST extract interface.addresses.v4=172.16.0.2 ignoring endpoint.v4, got "
                        + extracted);

        // Even if endpoint.v4 has no :port suffix, interface.addresses.v4 still wins
        String endpointNoPortJson = "{\"config\":{\"peers\":[{\"endpoint\":{\"v4\":\"162.159.198.2\"}}],"
                + "\"interface\":{\"addresses\":{\"v4\":\"172.16.0.9\"}}}}";
        check("172.16.0.9".equals(ColgramWarpMasqueTunnel.extractInterfaceIpv4(endpointNoPortJson)),
                "extractInterfaceIpv4 must prefer interface.addresses.v4=172.16.0.9 over bare endpoint.v4");

        // If interface block is absent, endpoint.v4 must NOT be returned
        String onlyEndpointJson = "{\"config\":{\"peers\":[{\"endpoint\":{\"v4\":\"162.159.198.2\"}}]}}";
        check(ColgramWarpMasqueTunnel.extractInterfaceIpv4(onlyEndpointJson) == null,
                "extractInterfaceIpv4 must return null when interface.addresses.v4 is absent");
    }

    private static void testSocks5CodecSkipsSegmentedSleepOnLoopback() throws Exception {
        // 1. Loopback host detection
        check(ColgramSocks5Codec.isLoopbackHost("127.0.0.1"), "127.0.0.1 is loopback");
        check(ColgramSocks5Codec.isLoopbackHost("::1"), "::1 is loopback");
        check(ColgramSocks5Codec.isLoopbackHost("[::1]"), "[::1] is loopback");
        check(ColgramSocks5Codec.isLoopbackHost("localhost"), "localhost is loopback");
        check(!ColgramSocks5Codec.isLoopbackHost("149.154.167.51"), "Telegram DC is NOT loopback");

        // 2. Write-call counting: loopback emits ENTIRE buffer in ONE single write(), non-loopback segments!
        AtomicInteger writeCallsLoopback = new AtomicInteger(0);
        ByteArrayOutputStream lbRaw = new ByteArrayOutputStream();
        OutputStream lbCounting = new OutputStream() {
            @Override public void write(int b) { writeCallsLoopback.incrementAndGet(); lbRaw.write(b); }
            @Override public void write(byte[] b, int off, int len) {
                writeCallsLoopback.incrementAndGet();
                lbRaw.write(b, off, len);
            }
        };
        byte[] sampleReq = new byte[]{5, 1, 0, 1, (byte) 149, (byte) 154, (byte) 167, 51, 1, (byte) 0xBB};
        ColgramSocks5Codec.writeSegmented(lbCounting, sampleReq, 2, 2L, true);
        check(writeCallsLoopback.get() == 1 && Arrays.equals(sampleReq, lbRaw.toByteArray()),
                "Loopback writeSegmented MUST emit full buffer in 1 single write(), got " + writeCallsLoopback.get());

        // Wrapped LoopbackFastOutputStream also triggers single write even via 4-arg overload!
        writeCallsLoopback.set(0);
        lbRaw.reset();
        ColgramSocks5Codec.writeSegmented(ColgramSocks5Codec.wrapLoopback(lbCounting), sampleReq, 2, 2L);
        check(writeCallsLoopback.get() == 1 && Arrays.equals(sampleReq, lbRaw.toByteArray()),
                "Wrapped loopback OutputStream must emit 1 single write(), got " + writeCallsLoopback.get());

        // Non-loopback STILL segments into 2-byte chunks for TSPU DPI evasion
        AtomicInteger writeCallsExt = new AtomicInteger(0);
        ByteArrayOutputStream extRaw = new ByteArrayOutputStream();
        OutputStream extCounting = new OutputStream() {
            @Override public void write(int b) { writeCallsExt.incrementAndGet(); extRaw.write(b); }
            @Override public void write(byte[] b, int off, int len) {
                writeCallsExt.incrementAndGet();
                extRaw.write(b, off, len);
            }
        };
        ColgramSocks5Codec.writeSegmented(extCounting, sampleReq, 2, 0L, false);
        check(writeCallsExt.get() >= 4 && Arrays.equals(sampleReq, extRaw.toByteArray()),
                "Non-loopback writeSegmented must keep 2-byte chunking, got writes=" + writeCallsExt.get());

        // 3. Real 127.0.0.1 Socket timing proof: 20 x IPv4 SOCKS5 CONNECT handshakes complete with ZERO 2ms sleeps!
        final int runs = 20;
        try (ServerSocket srv = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))) {
            Thread mockSocks = new Thread(() -> {
                for (int r = 0; r < runs + 1; r++) {
                    try (Socket s = srv.accept()) {
                        InputStream in = s.getInputStream();
                        OutputStream out = s.getOutputStream();
                        byte[] g = ColgramSocks5Codec.readFully(in, 3);
                        if (g[0] == 5) {
                            out.write(new byte[]{5, 0});
                            out.flush();
                        }
                        ColgramSocks5Codec.readFully(in, 10);
                        out.write(new byte[]{5, 0, 0, 1, 127, 0, 0, 1, 0, 80});
                        out.flush();
                    } catch (Throwable ignored) {}
                }
            }, "cg40-socks5-loopback-timing");
            mockSocks.setDaemon(true);
            mockSocks.start();

            // 1 warmup run
            try (Socket warm = new Socket("127.0.0.1", srv.getLocalPort())) {
                warm.setTcpNoDelay(true);
                check(ColgramSocks5Codec.requestConnectHost(warm, "149.154.167.51", 443, null, null),
                        "Warmup loopback SOCKS5 connect must succeed");
            }
            // 20 measured runs: old 2x2ms sleep = >=80ms guaranteed; zero-sleep loopback finishes in <40ms!
            long t0 = System.nanoTime();
            for (int r = 0; r < runs; r++) {
                try (Socket cli = new Socket("127.0.0.1", srv.getLocalPort())) {
                    cli.setTcpNoDelay(true);
                    check(ColgramSocks5Codec.requestConnectHost(cli, "149.154.167.51", 443, null, null),
                            "Loopback IPv4 SOCKS5 connect #" + r + " must succeed");
                }
            }
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            check(elapsedMs < 60L,
                    "20 loopback IPv4 SOCKS5 CONNECT handshakes must skip 2ms sleep (<60ms), took " + elapsedMs + "ms");
        }
    }
}
