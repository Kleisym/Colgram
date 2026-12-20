package org.colgram.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure-JVM verification suite for CG42 Engineer 1 — Sub-200ms Zero-Reconnect Bypass & MASQUE H2 Overhaul:
 * 1. Active per-session silent-write dead-peer watchdog: 180B half-open Main-DC sendMessage reaped at >=3.5s
 *    (5s via L3, 6s media), while idle established Main-DC with 0 TX or <48B ack is NEVER reaped;
 *    reapStaleSessionsAt lowered to 48B / 8s; reapWedgedUpdatingMainDcSessionsAt requires >=48B;
 *    1Hz scheduler active ONLY while ACTIVE_SESSIONS non-empty (zero idle battery).
 * 2. MASQUE H2 zero-delay batch-end synchronous ACK (0ms instead of 30-47ms timer lag).
 * 3. MASQUE H2 8,192B reserved send-window headroom prevents bulk media from HOL-blocking a 350B Main-DC
 *    sendMessage (0ms block), caps bulk TX window to 32KB when carrier window <= 128KB, and pauses RTO
 *    while locally window-blocked (0 spurious RTO duplicates).
 * 4. MASQUE H2 coalesced multi-capsule H2 DATA frame packs 10 capsules into 1 DATA frame (15 into 2 frames).
 * 5. MASQUE LTE RF fade survives 8 retries (>10s), raised 18s/12s/12s tolerances, parallel staggered
 *    H2_EDGE_IPS race, and cellular->cellular flap preserves healthy MASQUE/Main-DC sessions non-destructively.
 * 6. Tier-2 public SOCKS5 quarantined while MASQUE is starting/healthy, cold-start MASQUE pre-start on
 *    persisted strict-L3 hint, public SOCKS5 firstReadTimeoutMs=2200ms (4000ms MASQUE), and FGS skips
 *    redundant kicks when ConnectionStateConnected.
 */
public final class ColgramCg42ZeroLagBypassTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg42ZeroLagBypassTest FAIL [" + checks + "]: " + msg);
        }
    }

    private static final class NoOpCloseable implements Closeable {
        volatile boolean closed = false;
        @Override public void close() { closed = true; }
    }

    private static Socket[] openLoopbackPair() throws IOException {
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Socket cli = new Socket("127.0.0.1", ss.getLocalPort());
            Socket srv = ss.accept();
            return new Socket[]{cli, srv};
        }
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

    private static long readUint32(byte[] buf, int off) {
        return ((long) (buf[off] & 0xff) << 24)
                | ((long) (buf[off + 1] & 0xff) << 16)
                | ((long) (buf[off + 2] & 0xff) << 8)
                | (buf[off + 3] & 0xffL);
    }

    public static void main(String[] args) throws Exception {
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        test1SilentWriteDeadPeerWatchdogAndThresholds();
        test2BatchEndSynchronousZeroMsAck();
        test3ReservedHeadroomBulkCapAndZeroSpuriousRto();
        test4CoalescedMultiCapsuleH2DataFrames();
        test5LteFade8RetriesParallelEdgeRaceAndCellularFlapPreservation();
        test6Tier2QuarantineColdStartMasqueAndFgsSkip();
        System.out.println("ColgramCg42ZeroLagBypassTest: ALL " + checks + " CHECKS PASSED");
    }

    private static void test1SilentWriteDeadPeerWatchdogAndThresholds() throws Exception {
        ColgramDpiBypass.closeAllActiveSessions();
        ColgramDpiBypass.primeOverlayVpnHint(false);
        check(ColgramDpiBypass.MIN_ESTABLISHED_REPLY_EXPECTING_TX_BYTES == 48L,
                "MIN_ESTABLISHED_REPLY_EXPECTING_TX_BYTES must be 48L");
        check(ColgramDpiBypass.MIN_ESTABLISHED_PENDING_REAP_MS == 8_000L,
                "MIN_ESTABLISHED_PENDING_REAP_MS must be 8_000L");
        check(ColgramDpiBypass.l3RelayFirstReadTimeoutMs(false) == 2_200,
                "Public SOCKS5 firstReadTimeoutMs must be 2200ms");
        check(ColgramDpiBypass.l3RelayFirstReadTimeoutMs(true) == 4_000,
                "Local MASQUE loopback firstReadTimeoutMs must remain 4000ms");
        check(!ColgramDpiBypass.isSilentWriteWatchdogRunningForTest(),
                "1Hz silent-write watchdog MUST NOT run while ACTIVE_SESSIONS is empty (zero idle battery)");

        AtomicInteger replenishCount = new AtomicInteger(0);
        ColgramDpiBypass.setSilentWriteReplenishHookForTest(replenishCount::incrementAndGet);

        Socket[] mainDirectPair = openLoopbackPair();
        Socket[] mainL3Pair = openLoopbackPair();
        Socket[] mediaPair = openLoopbackPair();
        Socket[] idleMainPair = openLoopbackPair();
        Socket[] tinyAckPair = openLoopbackPair();
        try {
            long t0 = 2_000_000L;
            NoOpCloseable upDirect = new NoOpCloseable();
            NoOpCloseable upL3 = new NoOpCloseable();
            NoOpCloseable upMedia = new NoOpCloseable();
            NoOpCloseable upIdle = new NoOpCloseable();
            NoOpCloseable upTinyAck = new NoOpCloseable();

            // 1. Established Main-DC direct session sending 180B sendMessage into dead peer
            ColgramDpiBypass.ActiveSession sDirect =
                    ColgramDpiBypass.registerActiveSessionAt(mainDirectPair[1], upDirect, true, true, t0);
            sDirect.onUpstreamRx(t0 + 100L);
            sDirect.onClientTx(t0 + 500L, 180); // 180B sendMessage!
            check(sDirect.firstUnansweredTxAtMs == t0 + 500L,
                    "180B TX must anchor firstUnansweredTxAtMs");

            // 2. Established Main-DC via L3/MASQUE sending 180B sendMessage
            ColgramDpiBypass.ActiveSession sL3 =
                    ColgramDpiBypass.registerActiveSessionAt(mainL3Pair[1], upL3, true, true, t0);
            sL3.viaL3Relay = true;
            sL3.onUpstreamRx(t0 + 100L);
            sL3.onClientTx(t0 + 500L, 180);

            // 3. Established Media-DC sending 200B getFile request
            ColgramDpiBypass.ActiveSession sMedia =
                    ColgramDpiBypass.registerActiveSessionAt(mediaPair[1], upMedia, true, false, t0);
            sMedia.onUpstreamRx(t0 + 100L);
            sMedia.onClientTx(t0 + 500L, 200);

            // 4. Healthy idle established Main-DC with 0 unanswered TX
            ColgramDpiBypass.ActiveSession sIdle =
                    ColgramDpiBypass.registerActiveSessionAt(idleMainPair[1], upIdle, true, true, t0);
            sIdle.onUpstreamRx(t0 + 100L);

            // 5. Established Main-DC with tiny 24B transport ack (< 48B)
            ColgramDpiBypass.ActiveSession sTiny =
                    ColgramDpiBypass.registerActiveSessionAt(tinyAckPair[1], upTinyAck, true, true, t0);
            sTiny.onUpstreamRx(t0 + 100L);
            sTiny.onClientTx(t0 + 500L, 24);
            check(sTiny.firstUnansweredTxAtMs == 0L,
                    "Tiny 24B transport ack (<48B) must NOT arm firstUnansweredTxAtMs");

            // CG50 P0-1: Un-stalled healthy established sessions survive 6s/9s/10.5s (msgs_ack >= 88B!);
            // fast reaps require kernelStalled or hitting the 65s/90s non-stalled safety ceiling.
            boolean[] reapedMain = new boolean[1];
            check(ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 500L + 2_200L, reapedMain) == 0,
                    "Un-stalled direct Main-DC must stay open past 2,200ms");
            check(ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 500L + 10_500L, reapedMain) == 0,
                    "Healthy established Direct/L3/Media must stay open at 10,500ms when !kernelStalled");
            check(!reapedMain[0] && replenishCount.get() == 0, "No replenish before Main-DC reap");

            // At 65.0s -> Media-DC and direct Main-DC hit non-stalled safety ceiling (L3 Main-DC stays open until 90s!)
            check(ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 500L + 64_999L, reapedMain) == 0,
                    "Un-stalled direct Main-DC & Media-DC must stay open at 64,999ms");
            long rstStartNs = System.nanoTime();
            int rDirectAndMedia = ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 500L + 65_000L, reapedMain);
            check(rDirectAndMedia == 2 && reapedMain[0] && upMedia.closed && upDirect.closed && !upL3.closed,
                    "Un-stalled direct Main-DC + Media-DC MUST reap at 65,000ms ceiling while L3 stays open, got " + rDirectAndMedia);
            check(mainDirectPair[1].isClosed(), "Direct Main-DC socket must be closed");
            check(replenishCount.get() == 1, "Reaping dead Main-DC MUST trigger async hot-pool replenish");
            // Client peer wakes up immediately (<200ms) via TCP RST / EOF
            mainDirectPair[0].setSoTimeout(300);
            boolean peerWoke = false;
            try {
                peerWoke = (mainDirectPair[0].getInputStream().read() == -1);
            } catch (IOException rst) {
                peerWoke = true;
            }
            long rstMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - rstStartNs);
            check(peerWoke && rstMs < 200L, "TCP-RST must wake local client peer in <200ms, took " + rstMs + "ms");

            // At 89.999s -> L3 Main-DC still open; at 90.0s -> L3 Main-DC reaped!
            check(ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 500L + 89_999L, reapedMain) == 0,
                    "Un-stalled L3 Main-DC must stay open at 89,999ms");
            int rL3 = ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 500L + 90_000L, reapedMain);
            check(rL3 == 1 && reapedMain[0] && upL3.closed,
                    "L3/MASQUE Main-DC 180B sendMessage MUST reap at 90,000ms ceiling");
            check(replenishCount.get() == 2, "Reaping dead L3 Main-DC MUST trigger replenish");

            // Idle Main-DC (0 TX) and tiny-ack Main-DC (24B < 48B) MUST NEVER be reaped even at +120s!
            check(ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 120_000L, reapedMain) == 0,
                    "Idle established Main-DC and <48B ack MUST NEVER be reaped by silent-write watchdog");
            check(ColgramDpiBypass.reapStaleSessionsAt(t0 + 120_000L, 8_000L, 0L) == 0,
                    "Idle established Main-DC and <48B ack MUST NEVER be reaped by reapStaleSessionsAt");
            check(ColgramDpiBypass.reapWedgedUpdatingMainDcSessionsAt(t0 + 120_000L, 8_000L) == 0,
                    "Idle Main-DC and <48B tiny ack MUST NEVER be reaped by reapWedgedUpdatingMainDcSessionsAt");
            check(!upIdle.closed && !idleMainPair[1].isClosed(), "Idle Main-DC must remain 100% open");
            check(!upTinyAck.closed && !tinyAckPair[1].isClosed(), "Tiny-ack Main-DC must remain 100% open");

            // CG50 P0-1: reapStaleSessionsAt protects non-stalled established 180B sessions until 65s ceiling!
            sTiny.onClientTx(t0 + 121_000L, 180); // now total >= 48B
            check(ColgramDpiBypass.reapStaleSessionsAt(t0 + 121_000L + 10_000L, 8_000L, 0L) == 0,
                    "CG50: Non-stalled 180B established session must NOT reap at 10s in reapStaleSessionsAt");
            check(ColgramDpiBypass.reapStaleSessionsAt(t0 + 121_000L + 65_000L, 8_000L, 0L) == 1
                            && upTinyAck.closed,
                    "CG50: Non-stalled 180B established session reaps at 65,000ms ceiling");

            // Live 500ms watchdog stays 0Hz when idle (0 unanswered TX), starts on unanswered TX,
            // and stops immediately once answered or unregistered!
            ColgramDpiBypass.closeAllActiveSessions();
            check(!ColgramDpiBypass.isSilentWriteWatchdogRunningForTest(),
                    "Watchdog must stop when ACTIVE_SESSIONS becomes empty");
            Socket[] livePair = openLoopbackPair();
            NoOpCloseable liveUp = new NoOpCloseable();
            try {
                ColgramDpiBypass.ActiveSession live =
                        ColgramDpiBypass.registerActiveSession(livePair[1], liveUp, true, true);
                check(!ColgramDpiBypass.isSilentWriteWatchdogRunningForTest(),
                        "Idle session with 0 unanswered TX MUST keep watchdog parked at 0Hz");
                long liveNow = ColgramDpiBypass.safeElapsedRealtime();
                live.onClientTx(liveNow, 180);
                check(ColgramDpiBypass.isSilentWriteWatchdogRunningForTest(),
                        "500ms silent-write watchdog MUST start when unanswered TX is in flight");
                live.onUpstreamRx(liveNow + 5L);
                check(!ColgramDpiBypass.isSilentWriteWatchdogRunningForTest(),
                        "Watchdog MUST stop immediately once upstream answers");
                live.onClientTx(liveNow + 10L, 180);
                check(ColgramDpiBypass.isSilentWriteWatchdogRunningForTest(),
                        "Watchdog MUST re-arm on next unanswered TX");
                ColgramDpiBypass.unregisterActiveSession(live);
                check(!ColgramDpiBypass.isSilentWriteWatchdogRunningForTest(),
                        "Silent-write watchdog MUST cancel immediately when ACTIVE_SESSIONS empties");
            } finally {
                try { livePair[0].close(); } catch (Throwable ignored) {}
                try { livePair[1].close(); } catch (Throwable ignored) {}
            }
        } finally {
            ColgramDpiBypass.setSilentWriteReplenishHookForTest(null);
            ColgramDpiBypass.invalidateOverlayVpnCache();
            ColgramDpiBypass.closeAllActiveSessions();
            for (Socket[] p : new Socket[][]{mainDirectPair, mainL3Pair, mediaPair, idleMainPair, tinyAckPair}) {
                try { p[0].close(); } catch (Throwable ignored) {}
                try { p[1].close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static void test2BatchEndSynchronousZeroMsAck() throws Exception {
        byte[] srcIp = new byte[]{(byte) 172, 16, 0, 2};
        byte[] dstIp = new byte[]{(byte) 149, (byte) 154, (byte) 167, 51};
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge bridge =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge(null);
        try {
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier carrier =
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            bridge, null, new ByteArrayInputStream(new byte[0]),
                            new ByteArrayOutputStream(), null, false);
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow flow =
                    new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow(
                            bridge, carrier, srcIp, dstIp, 57100, 443, true);
            List<byte[]> emittedPkts = new CopyOnWriteArrayList<>();
            AtomicLong lastAckEmitNs = new AtomicLong(0L);
            flow.setTestTxSink(pkt -> {
                lastAckEmitNs.set(System.nanoTime());
                emittedPkts.add(pkt);
            });
            bridge.registerTcpFlowForTest(flow);

            // Establish TCP flow via SYN -> SYN-ACK
            flow.emitSynForTest();
            long srvIsn = 4_200_000L;
            long cliNext = (flow.synSeqForTest() + 1L) & 0xffffffffL;
            flow.onInboundSegment(buildSyntheticIpv4TcpPacket(
                    dstIp, srcIp, 443, 57100, srvIsn, cliNext, 0x12, 65535, null, null), 20);
            emittedPkts.clear();

            // Deliver ONE 200B server reply inside an H2 DATA frame via handleInboundDataFrameForTest
            // (exact same drainCapsules() path as H2Carrier.readLoop() — NO timer thread running!)
            byte[] reply200 = new byte[200];
            Arrays.fill(reply200, (byte) 0x42);
            long seq = (srvIsn + 1L) & 0xffffffffL;
            byte[] replyPkt = buildSyntheticIpv4TcpPacket(
                    dstIp, srcIp, 443, 57100, seq, cliNext, 0x18, 65535, null, reply200);
            long tStartNs = System.nanoTime();
            check(carrier.handleInboundDataFrameForTest(0x0, buildDatagramCapsule(replyPkt)),
                    "Inbound H2 DATA frame must decode cleanly");
            long ackDelayMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, lastAckEmitNs.get() - tStartNs));

            check(emittedPkts.size() == 1,
                    "Batch-end flushPendingAck MUST synchronously emit ACK for single 200B reply (0ms wait), got "
                            + emittedPkts.size());
            check(flow.pendingAckSegsForTest() == 0,
                    "pendingAckSegs MUST be 0 after synchronous batch-end ACK flush");
            check(ackDelayMs < 15L,
                    "Synchronous batch-end ACK MUST complete in ~0ms (down from 30-47ms!), took " + ackDelayMs + "ms");
            byte[] ackPkt = emittedPkts.get(0);
            int tcpFlags = ackPkt[33] & 0xff;
            long ackNum = readUint32(ackPkt, 28);
            check((tcpFlags & 0x10) != 0 && ackNum == ((seq + 200L) & 0xffffffffL),
                    "Emitted synchronous ACK must acknowledge exact seq+200");

            // Multi-segment batch (6 segments in 1 H2 DATA frame): coalesces at seg #4 + flushes trailing 2 at batch end!
            emittedPkts.clear();
            seq = (seq + 200L) & 0xffffffffL;
            ByteArrayOutputStream multiBatch = new ByteArrayOutputStream(8192);
            for (int i = 0; i < 6; i++) {
                byte[] segPkt = buildSyntheticIpv4TcpPacket(
                        dstIp, srcIp, 443, 57100, seq, cliNext, 0x18, 65535, null, reply200);
                multiBatch.write(buildDatagramCapsule(segPkt));
                seq = (seq + 200L) & 0xffffffffL;
            }
            check(carrier.handleInboundDataFrameForTest(0x0, multiBatch.toByteArray()),
                    "6-segment H2 DATA batch must decode cleanly");
            check(emittedPkts.size() == 2 && flow.pendingAckSegsForTest() == 0,
                    "6-segment batch must emit 2 coalesced ACKs (seg #4 + batch-end #6) with 0 pending, got "
                            + emittedPkts.size());
        } finally {
            bridge.close();
        }
    }

    private static void test3ReservedHeadroomBulkCapAndZeroSpuriousRto() throws Exception {
        byte[] srcIp = new byte[]{(byte) 172, 16, 0, 2};
        byte[] mainIp = new byte[]{(byte) 149, (byte) 154, (byte) 167, 51};
        byte[] mediaIp = new byte[]{(byte) 149, (byte) 154, (byte) 167, (byte) 222};

        // 1. 8,192B reserved H2 send-window headroom prevents bulk Media-DC from blocking a 350B Main-DC sendMessage!
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier carrier =
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                        null, null, new ByteArrayInputStream(new byte[0]),
                        new ByteArrayOutputStream(), null, false);
        check(carrier.peerConnSendWindow() == 65_535L && carrier.peerStreamSendWindow() == 65_535L,
                "Initial RFC 7540 send window must be 65,535B");

        byte[] bulkPayload = new byte[1100];
        Arrays.fill(bulkPayload, (byte) 0x77);
        byte[] bulkPkt = buildSyntheticIpv4TcpPacket(
                srcIp, mediaIp, 58001, 443, 1000L, 1L, 0x18, 65535, null, bulkPayload);
        for (int i = 0; i < 65; i++) {
            carrier.sendIpPacket(bulkPkt, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.TX_PRIO_BULK);
        }
        int bulkFrames = 0;
        while (carrier.pollNextCoalescedWireFrameForTest() != null) {
            bulkFrames++;
            check(bulkFrames < 100, "Bulk drain must terminate cleanly");
        }
        check(carrier.txQueueSizeForTest() > 0, "Remaining bulk packets must pause at 8KB reserve");
        check(carrier.peerConnSendWindow() >= ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_HIGH_PRIO_WINDOW_RESERVE_BYTES,
                "Bulk MUST NOT consume last 8,192B of peerConnSendWindow! remaining=" + carrier.peerConnSendWindow());
        check(carrier.peerStreamSendWindow() >= ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_HIGH_PRIO_WINDOW_RESERVE_BYTES,
                "Bulk MUST NOT consume last 8,192B of peerStreamSendWindow! remaining=" + carrier.peerStreamSendWindow());

        // Now enqueue a realistic 350B Main-DC sendMessage -> MUST transmit IMMEDIATELY (0ms HOL block)!
        byte[] msg350 = new byte[350];
        Arrays.fill(msg350, (byte) 0x5A);
        byte[] mainMsgPkt = buildSyntheticIpv4TcpPacket(
                srcIp, mainIp, 58002, 443, 2000L, 2L, 0x18, 65535, null, msg350);
        carrier.sendIpPacket(mainMsgPkt, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.TX_PRIO_MAIN_DC);
        byte[] immediateFrame = carrier.pollNextCoalescedWireFrameForTest();
        check(immediateFrame != null && containsSubarray(immediateFrame, mainMsgPkt),
                "350B Main-DC sendMessage MUST drain immediately from reserved 8KB headroom with 0ms HOL block!");

        // 2. Bulk flow TX window cap to BULK_SMALL_CARRIER_TX_WINDOW_BYTES (65,536B) when peerConnSendWindow <= 131,072B
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow bulkFlow =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow(
                        null, carrier, srcIp, mediaIp, 58003, 443, false);
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow mainFlow =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow(
                        null, carrier, srcIp, mainIp, 58004, 443, true);
        carrier.setPeerSendWindowsForTest(65_535L, 65_535L);
        check(bulkFlow.effectiveMaxTxWindowBytes() == ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.BULK_SMALL_CARRIER_TX_WINDOW_BYTES,
                "Bulk flow TX window MUST cap at 65,536B when peerConnSendWindow <= 131,072B, got "
                        + bulkFlow.effectiveMaxTxWindowBytes());
        check(mainFlow.effectiveMaxTxWindowBytes() == ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MAX_TX_WINDOW_BYTES,
                "Interactive Main-DC flow retains full 256KB TX window");
        carrier.setPeerSendWindowsForTest(262_144L, 262_144L);
        check(bulkFlow.effectiveMaxTxWindowBytes() == ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MAX_TX_WINDOW_BYTES,
                "Bulk flow expands to full 256KB TX window once peerConnSendWindow > 131,072B");

        // 3. Zero spurious RTO duplicates while carrier is locally window-blocked (peerWindowStalledSinceMs > 0)!
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier blockedCarrier =
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                        null, null, new ByteArrayInputStream(new byte[0]),
                        new ByteArrayOutputStream(), null, false);
        blockedCarrier.setPeerSendWindowsForTest(0L, 0L);
        blockedCarrier.sendIpPacket(mainMsgPkt, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.TX_PRIO_MAIN_DC);
        long t0 = System.nanoTime() / 1_000_000L;
        blockedCarrier.checkWatchdogAt(t0);
        check(blockedCarrier.peerWindowStalledSinceMs() == t0,
                "Blocked carrier must arm peerWindowStalledSinceMs");

        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow pausedFlow =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow(
                        null, blockedCarrier, srcIp, mainIp, 58005, 443, true);
        List<byte[]> txPkts = new CopyOnWriteArrayList<>();
        pausedFlow.setTestTxSink(txPkts::add);
        pausedFlow.emitSynForTest();
        long cliNext = (pausedFlow.synSeqForTest() + 1L) & 0xffffffffL;
        pausedFlow.onInboundSegment(buildSyntheticIpv4TcpPacket(
                mainIp, srcIp, 443, 58005, 50_000L, cliNext, 0x12, 65535, null, null), 20);
        pausedFlow.recordRttSampleForTest(40L); // rtoMs = 200ms
        txPkts.clear();
        pausedFlow.write(msg350, 0, msg350.length);
        check(txPkts.size() == 1, "Initial write emits 1 packet");

        for (int i = 1; i <= 20; i++) {
            pausedFlow.checkRetransmit(t0 + i * 250L);
        }
        check(txPkts.size() == 1 && pausedFlow.headRetriesForTest() == 0 && !pausedFlow.isClosed(),
                "Locally H2-window-blocked flow MUST emit 0 spurious RTO duplicates & keep retries=0, tx="
                        + txPkts.size() + " retries=" + pausedFlow.headRetriesForTest());
    }

    private static void test4CoalescedMultiCapsuleH2DataFrames() throws Exception {
        byte[] srcIp = new byte[]{(byte) 172, 16, 0, 2};
        byte[] mainIp = new byte[]{(byte) 149, (byte) 154, (byte) 167, 51};

        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier txCarrier =
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                        null, null, new ByteArrayInputStream(new byte[0]),
                        new ByteArrayOutputStream(), null, false);
        txCarrier.applyPeerWindowUpdate(0, 1_000_000);
        txCarrier.applyPeerWindowUpdate(1, 1_000_000);

        // 1. Enqueue 10 x 1,200B IPv4 capsules (~12.4KB < 16KB) -> MUST coalesce into ONE single H2 DATA frame!
        List<byte[]> sent10 = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            byte[] pay = new byte[1160];
            Arrays.fill(pay, (byte) (0x20 + i));
            byte[] pkt = buildSyntheticIpv4TcpPacket(
                    srcIp, mainIp, 59001, 443, 1000L + i * 1160L, 1L, 0x18, 65535, null, pay);
            sent10.add(pkt);
            txCarrier.sendIpPacket(pkt, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.TX_PRIO_MAIN_DC);
        }
        List<byte[]> coalescedFrames10 = new ArrayList<>();
        byte[] frame;
        while ((frame = txCarrier.pollNextCoalescedWireFrameForTest()) != null) {
            coalescedFrames10.add(frame);
        }
        check(coalescedFrames10.size() == 1,
                "10 ready capsules (~12.4KB) MUST coalesce into 1 single H2 DATA frame, got " + coalescedFrames10.size());
        byte[] f0 = coalescedFrames10.get(0);
        int f0Len = ((f0[0] & 0xff) << 16) | ((f0[1] & 0xff) << 8) | (f0[2] & 0xff);
        int f0Type = f0[3] & 0xff;
        check(f0Type == 0x0 && f0Len == f0.length - 9 && f0Len <= 16_384,
                "Coalesced frame must be valid H2 DATA <= 16,384B, type=" + f0Type + " len=" + f0Len);

        // Decode coalesced H2 DATA payload through receiver H2Carrier -> all 10 IPv4 packets intact!
        List<byte[]> decoded10 = new ArrayList<>();
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier rxCarrier =
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                        null, null, new ByteArrayInputStream(new byte[0]),
                        new ByteArrayOutputStream(), decoded10::add, false);
        check(rxCarrier.handleInboundDataFrameForTest(0x0, Arrays.copyOfRange(f0, 9, f0.length)),
                "Receiver H2Carrier must decode coalesced H2 DATA frame cleanly");
        check(decoded10.size() == 10, "All 10 coalesced IPv4 packets must decode intact, got " + decoded10.size());
        for (int i = 0; i < 10; i++) {
            check(Arrays.equals(sent10.get(i), decoded10.get(i)), "Packet #" + i + " must match verbatim");
        }

        // 2. Enqueue 15 x 1,200B capsules (~18.6KB > 16KB) -> MUST coalesce into exactly 2 H2 DATA frames <= 16KB!
        List<byte[]> sent15 = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            byte[] pay = new byte[1160];
            Arrays.fill(pay, (byte) (0x40 + i));
            byte[] pkt = buildSyntheticIpv4TcpPacket(
                    srcIp, mainIp, 59002, 443, 5000L + i * 1160L, 1L, 0x18, 65535, null, pay);
            sent15.add(pkt);
            txCarrier.sendIpPacket(pkt, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.TX_PRIO_MAIN_DC);
        }
        List<byte[]> coalescedFrames15 = new ArrayList<>();
        while ((frame = txCarrier.pollNextCoalescedWireFrameForTest()) != null) {
            coalescedFrames15.add(frame);
        }
        check(coalescedFrames15.size() == 2,
                "15 ready capsules (~18.6KB) MUST coalesce into 2 H2 DATA frames (not 15!), got "
                        + coalescedFrames15.size());
        List<byte[]> decoded15 = new ArrayList<>();
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier rxCarrier15 =
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                        null, null, new ByteArrayInputStream(new byte[0]),
                        new ByteArrayOutputStream(), decoded15::add, false);
        for (byte[] cf : coalescedFrames15) {
            int payloadLen = cf.length - 9;
            check(payloadLen <= 16_384, "Each coalesced H2 DATA frame payload must be <= 16,384B, got " + payloadLen);
            rxCarrier15.handleInboundDataFrameForTest(0x0, Arrays.copyOfRange(cf, 9, cf.length));
        }
        check(decoded15.size() == 15, "All 15 coalesced packets across 2 frames must decode intact, got " + decoded15.size());
    }

    private static void test5LteFade8RetriesParallelEdgeRaceAndCellularFlapPreservation() throws Exception {
        // 1. Raised LTE carrier timeouts
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_CARRIER_TCP_USER_TIMEOUT_MS == 18_000,
                "H2Carrier TCP_USER_TIMEOUT must be 18_000ms");
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_PING_ACK_TIMEOUT_MS == 9_000L,
                "H2_PING_ACK_TIMEOUT_MS must be 9_000ms");
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_SEND_WINDOW_STALL_TIMEOUT_MS == 12_000L,
                "H2_SEND_WINDOW_STALL_TIMEOUT_MS must be 12_000ms");
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MAX_TCP_RTO_RETRIES == 8,
                "MAX_TCP_RTO_RETRIES must be 8");

        // 2. MasqueTcpFlow survives 8 retries (>10s, ~15s+ LTE RF fade) at 40ms base RTT (rtoMs=200ms)!
        byte[] srcIp = new byte[]{(byte) 172, 16, 0, 2};
        byte[] mainIp = new byte[]{(byte) 149, (byte) 154, (byte) 167, 51};
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow fadeFlow =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow(
                        null, null, srcIp, mainIp, 60100, 443, true);
        List<byte[]> fadeTx = new CopyOnWriteArrayList<>();
        fadeFlow.setTestTxSink(fadeTx::add);
        fadeFlow.emitSynForTest();
        long cliNext = (fadeFlow.synSeqForTest() + 1L) & 0xffffffffL;
        fadeFlow.onInboundSegment(buildSyntheticIpv4TcpPacket(
                mainIp, srcIp, 443, 60100, 80_000L, cliNext, 0x12, 65535, null, null), 20);
        fadeFlow.recordRttSampleForTest(40L);
        fadeTx.clear();

        long startMs = System.nanoTime() / 1_000_000L;
        fadeFlow.write(new byte[200], 0, 200);
        long diedAtElapsedMs = -1L;
        for (long elapsed = 25L; elapsed <= 25_000L; elapsed += 25L) {
            fadeFlow.checkRetransmit(startMs + elapsed);
            if (fadeFlow.isClosed()) {
                diedAtElapsedMs = elapsed;
                break;
            }
        }
        check(diedAtElapsedMs >= 15_000L,
                "MasqueTcpFlow MUST survive >10s (~15s+) LTE RF fade across 8 retries (not 4.6-6.3s!), diedAt="
                        + diedAtElapsedMs + "ms");
        check(fadeTx.size() == 9,
                "1 initial TX + 8 RTO retransmits = 9 packets before close, got " + fadeTx.size());

        // 3. Parallel staggered H2_EDGE_IPS race: edge[0] blackholed (sleeps 5s), edge[1] succeeds -> connects < 1s!
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp = kpg.generateKeyPair();
        ColgramWarpMasqueTunnel.MasqueIdentity fakeId = new ColgramWarpMasqueTunnel.MasqueIdentity(
                kp.getPrivate(), kp.getPublic().getEncoded(), new byte[32], new byte[]{(byte) 172, 16, 0, 2});
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge raceBridge =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge(fakeId);
        AtomicInteger closedLosers = new AtomicInteger(0);
        try {
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.setEdgeOpenerForTest((owner, id, edgeIp, port, timeoutMs) -> {
                if (edgeIp.equals(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_EDGE_IPS[0])) {
                    Thread.sleep(5_000L);
                    throw new IOException("blackholed edge[0]");
                }
                if (edgeIp.equals(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_EDGE_IPS[1])) {
                    Thread.sleep(15L);
                    return ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            owner, null, new ByteArrayInputStream(new byte[0]),
                            new ByteArrayOutputStream(), null, false);
                }
                Thread.sleep(600L);
                closedLosers.incrementAndGet();
                return ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                        owner, null, new ByteArrayInputStream(new byte[0]),
                        new ByteArrayOutputStream(), null, false);
            });
            long tRaceNs = System.nanoTime();
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier won = raceBridge.ensureCarrierForTest(4_000L);
            long raceMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - tRaceNs);
            check(won != null && won.isOpen(), "Parallel staggered edge race MUST return live winner carrier");
            check(raceMs < 1_000L,
                    "Parallel staggered H2_EDGE_IPS race must win on edge[1] in <1s (not 4s serial!), took "
                            + raceMs + "ms");
        } finally {
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.setEdgeOpenerForTest(null);
            raceBridge.close();
        }

        // 4. Cellular->cellular flap preserves healthy MASQUE bridge & live established Main-DC without teardown!
        ColgramDpiBypass.closeAllActiveSessions();
        ColgramDpiBypass.setCellularNetwork(true);
        ColgramDpiBypass.setStrictL3WhitelistForTest(true);
        ColgramWarpMasqueTunnel.setLocalBridgePortForTest(44991);
        ColgramWarpMasqueTunnel.setLocalBridgeHealthyForTest(Boolean.TRUE);
        Socket[] livePair = openLoopbackPair();
        NoOpCloseable liveUp = new NoOpCloseable();
        try {
            ColgramDpiBypass.ActiveSession liveMain =
                    ColgramDpiBypass.registerActiveSession(livePair[1], liveUp, true, true);
            liveMain.onUpstreamRx(liveMain.createdAtMs);
            check(ColgramDpiBypass.hasLiveEstablishedMainDcSession(), "Precondition: live Main-DC active");

            ColgramProxyManager.invalidateNetworkProbeStateForTest("network available");
            check(ColgramWarpMasqueTunnel.isLocalSocksBridgeActive()
                            && ColgramWarpMasqueTunnel.activeLocalSocksPort() == 44991,
                    "Cellular->cellular flap MUST NOT call stopLocalSocksBridge() when healthy!");
            check(ColgramDpiBypass.activeSessionCountForTest() == 1 && !liveUp.closed && !livePair[1].isClosed(),
                    "Cellular->cellular flap MUST NOT call closeAllActiveSessions() when live Main-DC healthy!");
            check(ColgramDpiBypass.isStrictL3WhitelistDetected(),
                    "Cellular->cellular flap MUST NOT call resetL3WhitelistCache()!");

            // Real cross-transport / manual recheck predicates MUST NOT preserve
            check(!ColgramProxyManager.shouldPreserveHealthyCellularSessionOnFlap(
                            "cellular transport changed", true, true, true),
                    "Cross-transport Wi-Fi<->Cellular MUST still perform full switch");
            check(!ColgramProxyManager.shouldPreserveHealthyCellularSessionOnFlap(
                            "manual recheck", true, true, true),
                    "Manual recheck MUST NOT be suppressed");
            check(!ColgramProxyManager.shouldPreserveHealthyCellularSessionOnFlap(
                            "network available", false, true, true),
                    "Non-cellular Wi-Fi does not trigger cellular->cellular preserve");

            // 5. Background watch stall recycle gate
            check(!ColgramProxyManager.shouldRecycleLocalBridgeOnWatchStall(true, true, true, false),
                    "Healthy bridge MUST NEVER be recycled unconditionally");
            check(!ColgramProxyManager.shouldRecycleLocalBridgeOnWatchStall(true, true, false, true),
                    "Bridge with recent Main-DC RX (<20s) MUST NOT be recycled");
            check(ColgramProxyManager.shouldRecycleLocalBridgeOnWatchStall(true, true, false, false),
                    "Unhealthy bridge with stale Main-DC RX (>=20s) under strict-L3 SHOULD recycle");
        } finally {
            ColgramWarpMasqueTunnel.stopLocalSocksBridge();
            ColgramDpiBypass.resetL3WhitelistCache();
            ColgramDpiBypass.setCellularNetwork(false);
            ColgramDpiBypass.closeAllActiveSessions();
            try { livePair[0].close(); } catch (Throwable ignored) {}
            try { livePair[1].close(); } catch (Throwable ignored) {}
        }
    }

    private static void test6Tier2QuarantineColdStartMasqueAndFgsSkip() throws Exception {
        // 1. Tier-2 public SOCKS5 proxies quarantined while MASQUE is starting OR healthy!
        ColgramProxyManager.clearPoolsForTest();
        ColgramWarpMasqueTunnel.stopLocalSocksBridge();
        ColgramDpiBypass.resetL3WhitelistCache();
        try {
            ColgramProxyManager.ProxyItem tier2 = new ColgramProxyManager.ProxyItem("203.0.113.77", 1080, "", 0);
            tier2.socksGreetedOk = true;
            tier2.socksConnectOk = false;
            tier2.isAvailable = false;
            tier2.tcpMs = 55;
            ColgramProxyManager.addPoolItemForTest(tier2);

            // Baseline (MASQUE neither starting nor healthy): Tier-2 visible
            List<ColgramProxyChain.Relay> baseline = ColgramProxyManager.getReachableRelays();
            check(baseline.size() == 1 && "203.0.113.77".equals(baseline.get(0).host),
                    "Baseline without MASQUE exposes Tier-2 greeted SOCKS5, got " + baseline);

            // While MASQUE is STARTING: Tier-2 quarantined in BOTH getReachableRelays() and ColgramDpiBypass Main-DC!
            ColgramWarpMasqueTunnel.setLocalBridgeStartingForTest(Boolean.TRUE);
            List<ColgramProxyChain.Relay> whileStarting = ColgramProxyManager.getReachableRelays();
            check(whileStarting.isEmpty(),
                    "Tier-2 public SOCKS5 MUST be excluded from getReachableRelays() while MASQUE is starting, got "
                            + whileStarting);
            ColgramProxyChain.Relay tier2Relay = new ColgramProxyChain.Relay("203.0.113.77", 1080, true);
            tier2Relay.rttMs = 655;
            List<ColgramProxyChain.Relay> dpiMainCandidates = ColgramDpiBypass.selectL3RelayTopCandidatesExcluding(
                    Collections.singletonList(tier2Relay), null, true);
            check(dpiMainCandidates.isEmpty(),
                    "ColgramDpiBypass MUST quarantine Tier-2 public SOCKS5 for Main-DC while MASQUE is starting");

            // While MASQUE is HEALTHY: Tier-2 quarantined, ONLY MASQUE at slot 0!
            ColgramWarpMasqueTunnel.setLocalBridgeStartingForTest(Boolean.FALSE);
            ColgramDpiBypass.setStrictL3WhitelistForTest(true);
            ColgramWarpMasqueTunnel.setLocalBridgePortForTest(44771);
            ColgramWarpMasqueTunnel.setLocalBridgeHealthyForTest(Boolean.TRUE);
            List<ColgramProxyChain.Relay> whileHealthy = ColgramProxyManager.getReachableRelays();
            check(whileHealthy.size() == 1
                            && "127.0.0.1".equals(whileHealthy.get(0).host)
                            && whileHealthy.get(0).port == 44771,
                    "Healthy MASQUE must return ONLY MASQUE loopback (0 Tier-2 public proxies!), got " + whileHealthy);
            List<ColgramProxyChain.Relay> dpiMainWithHealthy = ColgramDpiBypass.selectL3RelayTopCandidatesExcluding(
                    Arrays.asList(whileHealthy.get(0), tier2Relay), null, true);
            check(dpiMainWithHealthy.size() == 1 && "127.0.0.1".equals(dpiMainWithHealthy.get(0).host),
                    "ColgramDpiBypass Main-DC MUST exclude Tier-2 public SOCKS5 while MASQUE is healthy");
        } finally {
            ColgramWarpMasqueTunnel.stopLocalSocksBridge();
            ColgramDpiBypass.resetL3WhitelistCache();
            ColgramProxyManager.clearPoolsForTest();
        }

        // 2. Cold-start persisted strict-L3 hint immediately boots LocalMasqueH2Bridge in parallel!
        ColgramConfig.resetForTest();
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        ColgramWarpMasqueTunnel.stopLocalSocksBridge();
        ColgramDpiBypass.resetL3WhitelistCache();
        ColgramDpiBypass.setCellularNetwork(true);
        ColgramDpiBypass.setCellularStrictL3HintAtForTest(System.currentTimeMillis());
        AtomicInteger masqueStartCalls = new AtomicInteger(0);
        ColgramWarpMasqueTunnel.setLocalBridgeStarterForTest((ctx, timeoutMs) -> {
            masqueStartCalls.incrementAndGet();
            return 44779;
        });
        try {
            check(!ColgramDpiBypass.isStrictL3WhitelistDetected(),
                    "Precondition: live strict-L3 probe not finished yet on cold start");
            check(ColgramDpiBypass.hasRecentPersistedStrictL3Hint(),
                    "Precondition: persisted strict-L3 hint present");
            boolean started = ColgramProxyManager.maybeStartAutoWarpMasqueH2LocalBridge(null);
            check(started, "maybeStartAutoWarpMasqueH2LocalBridge MUST trigger immediately on persisted strict-L3 hint");
            long deadline = System.currentTimeMillis() + 1_500L;
            while (masqueStartCalls.get() == 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L);
            }
            check(masqueStartCalls.get() == 1 && ColgramWarpMasqueTunnel.activeLocalSocksPort() == 44779,
                    "Cold-start persisted strict-L3 hint MUST boot MASQUE bridge immediately, calls="
                            + masqueStartCalls.get() + " port=" + ColgramWarpMasqueTunnel.activeLocalSocksPort());
        } finally {
            ColgramWarpMasqueTunnel.setLocalBridgeStarterForTest(null);
            ColgramWarpMasqueTunnel.stopLocalSocksBridge();
            ColgramDpiBypass.setCellularStrictL3HintAtForTest(0L);
            ColgramDpiBypass.setCellularNetwork(false);
            ColgramDpiBypass.resetL3WhitelistCache();
            ColgramConfig.resetForTest();
            ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        }

        // 3. ColgramForegroundService skips redundant kicks when already ConnectionStateConnected (3)
        check(ColgramForegroundService.shouldSkipRedundantAccountKick(3, 3),
                "ConnectionStateConnected MUST skip redundant setPushConnectionEnabled(true) / getDifference() kicks");
        check(!ColgramForegroundService.shouldSkipRedundantAccountKick(1, 3),
                "Connecting state (1) must allow account kick");
        check(!ColgramForegroundService.shouldSkipRedundantAccountKick(2, 3),
                "WaitingForNetwork state (2) must allow account kick");
        check(!ColgramForegroundService.shouldSkipRedundantAccountKick(5, 3),
                "Updating state (5) must allow account kick");
        check(!ColgramForegroundService.shouldSkipRedundantAccountKick(-1, 3),
                "Unknown state (-1) must allow account kick");
    }
}
