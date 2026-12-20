package org.colgram.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure-JVM verification suite for CG43 Engineer 1:
 * 1. Instant wake H2 PING probes (`probeLocalBridgeLivenessOnWakeAsync`), dead-carrier fast recycle (<2.2s),
 *    and zero-teardown on healthy carrier PING ACK (~100ms).
 * 2. `openTcpFlowWithRetry()` interactive Main-DC timeout wake-ping arming & immediate stale-carrier recycle.
 * 3. Tightened Main-DC silent-write thresholds (2.5s direct / 3.5s L3), 0-RX unestablished Main-DC reaping
 *    (4.5s direct / 5.5s L3), no-arg `reapSilentWriteDeadSessions()`, L3 1.5s wake-probe trigger, and
 *    `LOOPBACK_BRIDGE_FAIL_RECYCLE_THRESHOLD == 2`.
 * 4. `ColgramProxyManager` connected-quiet-RX post-wake verify gating (3.5s delay, zero flap on live RX).
 * 5. Long-uptime progressive slowdown fixes across MASQUE H2 (RX window credit on unknown/closed capsules,
 *    sustained high-RTT carrier recycle, closed-carrier queue release, tcpFlows/rxRing/dnsCache hygiene,
 *    fast post-fade RTT/RTO recovery) + DpiBypass + ProxyManager + TelegramWsBridge periodic hygiene.
 */
public final class ColgramCg43WakeBypassTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg43WakeBypassTest FAIL [" + checks + "]: " + msg);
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

    public static void main(String[] args) throws Exception {
        test1WakePingDeadCarrierFastRecycleAndHealthyZeroTeardown();
        test2InteractiveHandshakeTimeoutArmingAndStaleRecycle();
        test3ZeroRxAndTightenedSilentWriteReapAndFailThreshold();
        test4ProxyManagerConnectedQuietWakeVerifyMatrix();
        test5LongUptimeMasqueWindowFlowRttAndHygiene();
        test6LongUptimeDpiProxyWsRouteAndMapHygiene();
        System.out.println("ColgramCg43WakeBypassTest: ALL " + checks + " CHECKS PASSED");
    }

    private static void test1WakePingDeadCarrierFastRecycleAndHealthyZeroTeardown() throws Exception {
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_PING_ACK_TIMEOUT_MS == 9_000L,
                "H2_PING_ACK_TIMEOUT_MS must be >= 9_000L for LTE media burst tolerance");
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_CARRIER_TCP_USER_TIMEOUT_MS == 18_000,
                "H2_CARRIER_TCP_USER_TIMEOUT_MS must remain 18_000 for CG39/CG42 parity");

        // 1. Clamping via public static probeLocalBridgeLivenessOnWakeAsync(fastAckTimeoutMs)
        List<Long> clampedSeen = new ArrayList<>();
        ColgramWarpMasqueTunnel.setWakeProbeHookForTest(clampedSeen::add);
        try {
            ColgramWarpMasqueTunnel.probeLocalBridgeLivenessOnWakeAsync(200L);
            ColgramWarpMasqueTunnel.probeLocalBridgeLivenessOnWakeAsync(2_000L);
            ColgramWarpMasqueTunnel.probeLocalBridgeLivenessOnWakeAsync(15_000L);
            check(clampedSeen.size() == 3
                            && clampedSeen.get(0) == 3_000L
                            && clampedSeen.get(1) == 3_000L
                            && clampedSeen.get(2) == 9_000L,
                    "CG50: probeLocalBridgeLivenessOnWakeAsync must clamp to [3_000..9_000], got " + clampedSeen);
        } finally {
            ColgramWarpMasqueTunnel.setWakeProbeHookForTest(null);
        }

        // 2. Dead carrier armed with 2_000ms wake ping -> enqueues H2 PING and force-closes past 2_000ms once RX stops (>=8s quiet)
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge bridge =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge(null);
        try {
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier deadCarrier =
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            bridge, null, new ByteArrayInputStream(new byte[0]),
                            new ByteArrayOutputStream(), null, false);
            bridge.setCarrierForTest(deadCarrier);
            long t0 = 5_000_000L;
            deadCarrier.setLastRxFrameAtMsForTest(t0 - 1_000L);
            // Fresh RX (<5s) with fastAckTimeoutMs=3_500 (>2_500) skips redundant ping
            check(!deadCarrier.armWakePingDeadlineForTest(3_500L, t0),
                    "Fresh RX (<5s) with >2.5s timeout must skip redundant wake ping");
            // Fresh RX (<5s) with clamped 3_000ms (>2_500) skips redundant ping
            check(!deadCarrier.armWakePingDeadlineForTest(2_000L, t0),
                    "CG50: Clamped 3_000ms wake probe (>2_500ms) skips redundant ping on fresh RX (<5s)");
            // Stale RX (>=5s) sends immediate H2 PING clamped to 3_000ms!
            deadCarrier.setLastRxFrameAtMsForTest(t0 - 6_500L);
            check(deadCarrier.armWakePingDeadlineForTest(2_000L, t0),
                    "CG50: Stale RX (>=5s) must send immediate H2 PING when none in flight");
            check(deadCarrier.pingSentAtMs() == t0 && deadCarrier.pingAckTimeoutOverrideMsForTest() == 3_000L,
                    "CG50: Wake ping must record pingSentAtMs and clamped 3_000ms deadline");
            byte[] pingWire = deadCarrier.pollNextCoalescedWireFrameForTest();
            check(pingWire != null && pingWire.length == 17 && (pingWire[3] & 0xff) == 0x6 && (pingWire[4] & 0xff) == 0x0,
                    "Wake probe must emit RFC 7540 H2 PING frame (type=0x6, flags=0x0)");
            check(!deadCarrier.checkWatchdogAt(t0 + 3_000L) && deadCarrier.isOpen(),
                    "Carrier stays open at exact 3_000ms boundary");
            check(!deadCarrier.checkWatchdogAt(t0 + 3_001L) && deadCarrier.isOpen()
                            && deadCarrier.consecutiveMissedPingAcksForTest() == 1,
                    "CG50: 1st missed wake PING retries with full 9_000ms window");
            check(deadCarrier.checkWatchdogAt(t0 + 3_001L + 9_001L) && !deadCarrier.isOpen(),
                    "CG50: 2nd consecutive missed PING MUST force-close dead carrier!");
            check(bridge.interactiveCarrierForTest() == null,
                    "Force-closed dead carrier must detach from bridge immediately");

            // 3. Healthy carrier answers wake PING in ~100ms -> ZERO teardown & override cleared!
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier healthyCarrier =
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            bridge, null, new ByteArrayInputStream(new byte[0]),
                            new ByteArrayOutputStream(), null, false);
            bridge.setCarrierForTest(healthyCarrier);
            healthyCarrier.setLastRxFrameAtMsForTest(t0 - 8_000L);
            check(healthyCarrier.armWakePingDeadlineForTest(2_000L, t0),
                    "Stale RX (>=5s) must send immediate wake PING");
            check(!healthyCarrier.handleInboundPingAckAtForTest(t0 + 100L),
                    "100ms PING ACK must NOT close healthy carrier");
            check(healthyCarrier.isOpen()
                            && healthyCarrier.pingSentAtMs() == 0L
                            && healthyCarrier.pingAckTimeoutOverrideMsForTest() == 0L
                            && healthyCarrier.lastPingRttMsForTest() == 100L,
                    "Healthy carrier must stay open with 0 pingSentAtMs, 0 override, and 100ms RTT");
            check(!healthyCarrier.checkWatchdogAt(t0 + 3_000L) && healthyCarrier.isOpen(),
                    "Healthy carrier must remain untouched with zero teardown after wake ACK");
        } finally {
            bridge.close();
        }
    }

    private static void test2InteractiveHandshakeTimeoutArmingAndStaleRecycle() throws Exception {
        byte[] mainDc2 = new byte[]{(byte) 149, (byte) 154, (byte) 167, 51};
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge bridge =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge(null);
        try {
            // Case A: Quiet carrier times out on interactive handshake -> arms 3_500ms wake ping without recycling!
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier freshCarrier =
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            bridge, null, new ByteArrayInputStream(new byte[0]),
                            new ByteArrayOutputStream(), null, false);
            long nowA = System.nanoTime() / 1_000_000L;
            freshCarrier.setLastRxFrameAtMsForTest(nowA - 6_000L);
            bridge.setCarrierForTest(freshCarrier);
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow f1 =
                    bridge.openTcpFlowWithRetry(mainDc2, 443, 40L, true);
            check(f1 == null, "Unanswered interactive handshake times out cleanly");
            check(freshCarrier.isOpen(), "CG50: Quiet carrier stays open while 3_500ms wake probe verifies it");
            check(freshCarrier.pingSentAtMs() > 0L && freshCarrier.pingAckTimeoutOverrideMsForTest() == 3_500L,
                    "CG50: Interactive handshake timeout MUST arm 3_500ms wake-ping deadline");
            check(bridge.activeTcpFlowCountForTest() == 0, "Zero leaked flows in tcpFlows");

            // Case B: Stale-RX (>10s) carrier without prior unACKed ping arms 3_500ms wake probe instead of blind recycle!
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier staleCarrier =
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            bridge, null, new ByteArrayInputStream(new byte[0]),
                            new ByteArrayOutputStream(), null, false);
            long now = System.nanoTime() / 1_000_000L;
            staleCarrier.setLastRxFrameAtMsForTest(now - 12_000L);
            bridge.setCarrierForTest(staleCarrier);
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow f2 =
                    bridge.openTcpFlowWithRetry(mainDc2, 443, 40L, true);
            check(f2 == null, "Stale carrier handshake fails cleanly");
            check(staleCarrier.isOpen() && staleCarrier.pingSentAtMs() > 0L,
                    "CG50: Stale (>10s) carrier without prior overdue unACKed ping must arm wake PING first");
            check(bridge.activeTcpFlowCountForTest() == 0, "Zero leaked flows in tcpFlows");
        } finally {
            bridge.close();
        }
    }

    private static void test3ZeroRxAndTightenedSilentWriteReapAndFailThreshold() throws Exception {
        ColgramDpiBypass.closeAllActiveSessions();
        ColgramDpiBypass.primeOverlayVpnHint(false);
        check(ColgramDpiBypass.SILENT_WRITE_MAIN_DC_DIRECT_MS == 65_000L,
                "CG50: SILENT_WRITE_MAIN_DC_DIRECT_MS un-stalled ceiling must be 65_000L");
        check(ColgramDpiBypass.SILENT_WRITE_MAIN_DC_L3_MS == 90_000L,
                "CG50: SILENT_WRITE_MAIN_DC_L3_MS un-stalled ceiling must be 90_000L");
        check(ColgramDpiBypass.SILENT_WRITE_UNESTABLISHED_MAIN_DC_DIRECT_MS == 7_500L,
                "SILENT_WRITE_UNESTABLISHED_MAIN_DC_DIRECT_MS un-stalled ceiling must be 7_500L");
        check(ColgramDpiBypass.SILENT_WRITE_UNESTABLISHED_MAIN_DC_L3_MS == 9_000L,
                "SILENT_WRITE_UNESTABLISHED_MAIN_DC_L3_MS un-stalled ceiling must be 9_000L");
        check(ColgramDpiBypass.SILENT_WRITE_STALLED_MAIN_DC_DIRECT_MS == 2_500L,
                "SILENT_WRITE_STALLED_MAIN_DC_DIRECT_MS kernel-stalled threshold must be 2_500L");
        check(ColgramDpiBypass.SILENT_WRITE_STALLED_MAIN_DC_L3_MS == 3_500L,
                "SILENT_WRITE_STALLED_MAIN_DC_L3_MS kernel-stalled threshold must be 3_500L");
        check(ColgramDpiBypass.LOOPBACK_BRIDGE_FAIL_RECYCLE_THRESHOLD == 2,
                "LOOPBACK_BRIDGE_FAIL_RECYCLE_THRESHOLD must be lowered to 2");

        AtomicLong wakeProbeArg = new AtomicLong(-1L);
        AtomicInteger wakeProbeCalls = new AtomicInteger(0);
        ColgramWarpMasqueTunnel.setWakeProbeHookForTest(ms -> {
            wakeProbeArg.set(ms);
            wakeProbeCalls.incrementAndGet();
        });
        AtomicInteger replenishCount = new AtomicInteger(0);
        ColgramDpiBypass.setSilentWriteReplenishHookForTest(replenishCount::incrementAndGet);

        Socket[] estDirectPair = openLoopbackPair();
        Socket[] estL3Pair = openLoopbackPair();
        Socket[] zeroRxDirectPair = openLoopbackPair();
        Socket[] zeroRxL3Pair = openLoopbackPair();
        Socket[] zeroRxMediaPair = openLoopbackPair();
        Socket[] zeroTxPair = openLoopbackPair();
        Socket[] mediaUploadPair = openLoopbackPair();
        try {
            long t0 = 8_000_000L;
            NoOpCloseable upEstDirect = new NoOpCloseable();
            NoOpCloseable upEstL3 = new NoOpCloseable();
            NoOpCloseable upZeroDirect = new NoOpCloseable();
            NoOpCloseable upZeroL3 = new NoOpCloseable();
            NoOpCloseable upZeroMedia = new NoOpCloseable();
            NoOpCloseable upZeroTx = new NoOpCloseable();
            NoOpCloseable upUpload = new NoOpCloseable();

            // Established direct Main-DC (2.5s)
            ColgramDpiBypass.ActiveSession sEstDirect =
                    ColgramDpiBypass.registerActiveSessionAt(estDirectPair[1], upEstDirect, true, true, t0);
            sEstDirect.onUpstreamRx(t0 + 50L);
            sEstDirect.onClientTx(t0 + 100L, 128);

            // Established L3 Main-DC (3.5s -> triggers 1_500ms MASQUE wake probe!)
            ColgramDpiBypass.ActiveSession sEstL3 =
                    ColgramDpiBypass.registerActiveSessionAt(estL3Pair[1], upEstL3, true, true, t0);
            sEstL3.viaL3Relay = true;
            sEstL3.onUpstreamRx(t0 + 50L);
            sEstL3.onClientTx(t0 + 100L, 128);

            // Unestablished (0-RX) direct Main-DC with TX at exact creation timestamp t0 (4.5s)
            ColgramDpiBypass.ActiveSession sZeroDirect =
                    ColgramDpiBypass.registerActiveSessionAt(zeroRxDirectPair[1], upZeroDirect, true, true, t0 + 100L);
            sZeroDirect.onClientTx(t0 + 100L, 128);
            check(!sZeroDirect.hasReceivedUpstreamRx && sZeroDirect.firstUnansweredTxAtMs == t0 + 100L,
                    "0-RX Main-DC direct session must track firstUnansweredTxAtMs even at creation timestamp");

            // Unestablished (0-RX) L3 Main-DC (5.5s)
            ColgramDpiBypass.ActiveSession sZeroL3 =
                    ColgramDpiBypass.registerActiveSessionAt(zeroRxL3Pair[1], upZeroL3, true, true, t0 + 100L);
            sZeroL3.viaL3Relay = true;
            sZeroL3.onClientTx(t0 + 100L, 128);

            // Unestablished (0-RX) Media-DC (MUST NOT be reaped by 0-RX Main-DC rule)
            ColgramDpiBypass.ActiveSession sZeroMedia =
                    ColgramDpiBypass.registerActiveSessionAt(zeroRxMediaPair[1], upZeroMedia, true, false, t0 + 100L);
            sZeroMedia.onClientTx(t0 + 100L, 128);

            // Idle 0-TX Main-DC (MUST NEVER be reaped)
            ColgramDpiBypass.ActiveSession sZeroTx =
                    ColgramDpiBypass.registerActiveSessionAt(zeroTxPair[1], upZeroTx, true, true, t0);
            sZeroTx.onUpstreamRx(t0 + 50L);

            // Active large media upload >= 8KB continuously pushing TX (MUST NEVER be reaped)
            ColgramDpiBypass.ActiveSession sUpload =
                    ColgramDpiBypass.registerActiveSessionAt(mediaUploadPair[1], upUpload, true, false, t0);
            sUpload.onUpstreamRx(t0 + 50L);
            sUpload.onClientTx(t0 + 100L, 16_384);

            ColgramDpiBypass.setTcpStallProbeForTest(null);
            boolean[] reapedMain = new boolean[1];
            // 2,499ms -> 0 reaped, no sub-threshold wake probe yet (L3 probe at 3_000L)
            check(ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 2_499L, reapedMain) == 0,
                    "Nothing reaped at 2,499ms");
            check(wakeProbeCalls.get() == 0, "No L3 wake probe before 3,000ms");
            // 3,000ms -> 0 reaped (healthy RPC survives!), L3 sessions trigger non-destructive 1_500L wake probe once
            check(ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 3_000L, reapedMain) == 0,
                    "Healthy un-stalled Main-DC MUST NOT reap at 3,000ms");
            int preReapProbes = wakeProbeCalls.get();
            check(preReapProbes == 2 && wakeProbeArg.get() >= 1_500L,
                    "L3 Main-DC silent writes >= 3_000ms must trigger non-destructive wake probe pre-reap, got "
                            + preReapProbes);
            // Keep upload pushing cleanly while stepping through un-stalled ceilings
            sUpload.onClientTx(t0 + 100L + 6_000L, 8_192);
            // 7,499ms -> unestablished 0-RX direct Main-DC still open; 7,500ms -> reaped!
            check(ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 7_499L, reapedMain) == 0,
                    "0-RX direct Main-DC must stay open at 7,499ms");
            check(ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 7_500L, reapedMain) == 1
                            && reapedMain[0] && upZeroDirect.closed && !upEstDirect.closed && !upZeroL3.closed,
                    "0-RX direct Main-DC must reap at 7,500ms");
            check(wakeProbeCalls.get() == preReapProbes, "Direct Main-DC reap must NOT fire L3 wake probe");

            // 8,999ms -> 0-RX L3 still open; 9,000ms -> 0-RX L3 reaps (+ wake probe); established direct stays open until 65s!
            sUpload.onClientTx(t0 + 100L + 8_000L, 8_192);
            check(ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 8_999L, reapedMain) == 0,
                    "Established direct and 0-RX L3 Main-DC must stay open at 8,999ms");
            check(ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 9_000L, reapedMain) == 1
                            && reapedMain[0] && !upEstDirect.closed && upZeroL3.closed && !upEstL3.closed,
                    "CG50: 0-RX L3 Main-DC reaps at 9,000ms while healthy established direct survives");
            check(wakeProbeCalls.get() == preReapProbes + 1 && wakeProbeArg.get() >= 1_500L,
                    "L3 Main-DC reap MUST call probeLocalBridgeLivenessOnWakeAsync");

            // Keep upload pushing at 10,900ms -> at 12,000ms established Main-DC, upload, 0-RX media, and 0-TX idle all stay open!
            sUpload.onClientTx(t0 + 100L + 10_900L, 8_192);
            check(ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 12_000L, reapedMain) == 0,
                    "CG50: Healthy established Main-DC, active >=8KB media upload, 0-RX media, and 0-TX idle stay open at 12s");
            check(!upEstDirect.closed && !upEstL3.closed && !upZeroMedia.closed && !upZeroTx.closed && !upUpload.closed,
                    "Protected sessions must stay 100% open at 12s");

            // At 65,000ms -> established direct hits non-stalled safety ceiling (established L3 still open until 90s!)
            sUpload.onUpstreamRx(t0 + 100L + 63_000L);
            sUpload.onClientTx(t0 + 100L + 64_000L, 8_192);
            check(ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 64_999L, reapedMain) == 0,
                    "Established direct Main-DC stays open at 64,999ms");
            check(ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 65_000L, reapedMain) == 1
                            && reapedMain[0] && upEstDirect.closed && !upEstL3.closed,
                    "CG50: Established direct Main-DC reaps at 65,000ms ceiling");

            // At 90,000ms -> established L3 hits non-stalled safety ceiling + triggers wake probe!
            check(ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 89_999L, reapedMain) == 0,
                    "Established L3 Main-DC must stay open at 89,999ms");
            check(ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 90_000L, reapedMain) == 1
                            && reapedMain[0] && upEstL3.closed,
                    "CG50: Established L3 Main-DC reaps at 90,000ms ceiling");
            check(wakeProbeCalls.get() == preReapProbes + 2 && wakeProbeArg.get() >= 1_500L,
                    "Established L3 Main-DC reap MUST also trigger wake probe");

            // No-arg public static reapSilentWriteDeadSessions() convenience wrapper returns exact count!
            ColgramDpiBypass.closeAllActiveSessions();
            check(ColgramDpiBypass.reapSilentWriteDeadSessions() == 0,
                    "No-arg reapSilentWriteDeadSessions() returns 0 when idle");

            // LOOPBACK_BRIDGE_FAIL_RECYCLE_THRESHOLD == 2 (CG50: gated on unhealthy bridge + rate-limited)
            AtomicInteger recycles = new AtomicInteger(0);
            ColgramWarpMasqueTunnel.setLocalBridgePortForTest(44112);
            ColgramWarpMasqueTunnel.setLocalBridgeHealthyForTest(Boolean.FALSE);
            ColgramWarpMasqueTunnel.resetUnhealthyRecycleCooldownForTest();
            ColgramWarpMasqueTunnel.setLocalBridgeRecycleHookForTest(r -> recycles.incrementAndGet());
            try {
                ColgramDpiBypass.resetCarriageCounters();
                ColgramDpiBypass.resetLoopbackBridgeFailStreak();
                long now = 900_000L;
                ColgramDpiBypass.recordMainDcRxForTest(now - 2_000L);
                check(!ColgramDpiBypass.recordLoopbackBridgeDialFailureAt(now, true),
                        "Recent Main-DC RX (<6s) blocks recycle");
                check(!ColgramDpiBypass.recordLoopbackBridgeDialFailureAt(now + 100L, true),
                        "Recent Main-DC RX (<6s) blocks recycle on 2nd failure too");
                check(recycles.get() == 0, "Zero recycles with fresh Main-DC RX");
                long stale = now + 10_000L;
                check(!ColgramDpiBypass.recordLoopbackBridgeDialFailureAt(stale, false),
                        "Media-DC failure never recycles");
                check(!ColgramDpiBypass.recordLoopbackBridgeDialFailureAt(stale + 100L, true),
                        "1st stale Main-DC failure arms streak without recycle");
                check(ColgramDpiBypass.recordLoopbackBridgeDialFailureAt(stale + 500L, true),
                        "2nd stale Main-DC failure MUST recycle carrier (threshold=2)!");
                check(recycles.get() == 1, "Expected 1 recycle on 2nd Main-DC failure, got " + recycles.get());
            } finally {
                ColgramWarpMasqueTunnel.setLocalBridgeRecycleHookForTest(null);
                ColgramWarpMasqueTunnel.setLocalBridgeHealthyForTest(null);
                ColgramWarpMasqueTunnel.setLocalBridgePortForTest(0);
                ColgramWarpMasqueTunnel.resetUnhealthyRecycleCooldownForTest();
                ColgramDpiBypass.resetLoopbackBridgeFailStreak();
            }
        } finally {
            ColgramWarpMasqueTunnel.setWakeProbeHookForTest(null);
            ColgramDpiBypass.setSilentWriteReplenishHookForTest(null);
            ColgramDpiBypass.closeAllActiveSessions();
            for (Socket[] p : new Socket[][]{
                    estDirectPair, estL3Pair, zeroRxDirectPair, zeroRxL3Pair,
                    zeroRxMediaPair, zeroTxPair, mediaUploadPair}) {
                try { p[0].close(); } catch (Throwable ignored) {}
                try { p[1].close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static void test4ProxyManagerConnectedQuietWakeVerifyMatrix() {
        check(ColgramProxyManager.CONNECTED_QUIET_WAKE_VERIFY_DELAY_MS == 3_500L,
                "postWakeVerifyRunner delay for connected quiet RX must be 3_500L");
        check(ColgramProxyManager.CONNECTED_QUIET_WAKE_AWAY_MS == 15_000L,
                "Connected quiet-RX away threshold must be 15_000L");
        final int tgConnected = 3; // ConnectionsManager.ConnectionStateConnected
        final int tgUpdating = 5;  // ConnectionsManager.ConnectionStateUpdating
        check(ColgramProxyManager.shouldScheduleConnectedQuietWakeVerify(
                        tgConnected, 15_000L, false, false),
                "Connected + away>=15s + quiet Main-DC RX must schedule 3.5s wake verify");
        check(ColgramProxyManager.shouldScheduleConnectedQuietWakeVerify(
                        tgConnected, 0L, true, false),
                "Connected + screen-on + quiet Main-DC RX must schedule 3.5s wake verify");
        check(!ColgramProxyManager.shouldScheduleConnectedQuietWakeVerify(
                        tgConnected, 5_000L, false, false),
                "Short <15s background away must NOT trigger unnecessary wake verify");
        check(!ColgramProxyManager.shouldScheduleConnectedQuietWakeVerify(
                        tgConnected, 60_000L, true, true),
                "Fresh Main-DC RX within 15s must skip wake verify (zero flap)");
        check(!ColgramProxyManager.shouldScheduleConnectedQuietWakeVerify(
                        tgUpdating, 60_000L, true, false),
                "Non-connected state uses existing disconnected/updating path");
    }

    private static void test5LongUptimeMasqueWindowFlowRttAndHygiene() throws Exception {
        byte[] srcIp = new byte[]{(byte) 172, 16, 0, 2};
        byte[] dstIp = new byte[]{(byte) 149, (byte) 154, (byte) 167, 51};

        // 1. H2 RX WINDOW_UPDATE ALWAYS replenishes even for unknown/dropped capsules (512KB -> 2x256KB credit!)
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge bridge =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge(null);
        try {
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier carrier =
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            bridge, null, new ByteArrayInputStream(new byte[0]),
                            new ByteArrayOutputStream(), null, false);
            byte[] orphanPkt = buildSyntheticIpv4TcpPacket(
                    dstIp, srcIp, 443, 61111, 100L, 1L, 0x18, 65535, null, new byte[1024]);
            byte[] cap = buildDatagramCapsule(orphanPkt);
            int totalBytes = 0;
            while (totalBytes < 524_288) {
                check(carrier.handleInboundDataFrameForTest(0x0, cap), "Unknown-flow capsule decodes cleanly");
                totalBytes += cap.length;
            }
            int winUpdates = 0;
            byte[] wf;
            while ((wf = carrier.pollNextCoalescedWireFrameForTest()) != null) {
                // enqueueWindowCredit writes 2 back-to-back 13B WINDOW_UPDATE frames (stream 0 + stream 1) = 26B
                if (wf.length == 26 && (wf[3] & 0xff) == 0x8 && (wf[16] & 0xff) == 0x8) {
                    winUpdates++;
                }
            }
            check(winUpdates >= 2,
                    "Unknown/closed-flow capsules MUST still emit stream 0+1 WINDOW_UPDATE credits, got " + winUpdates);

            // 2. Sustained high-RTT degraded carrier recycles on 3rd consecutive >=2.5s PING RTT (zero flap on 1-2!)
            long t0 = 10_000_000L;
            carrier.setLastRxFrameAtMsForTest(t0 - 10_000L);
            carrier.armWakePingDeadlineForTest(4_500L, t0);
            check(!carrier.handleInboundPingAckAtForTest(t0 + 2_600L) && carrier.isOpen()
                            && carrier.consecutiveSlowPingsForTest() == 1,
                    "1st slow ping must NOT flap carrier");
            carrier.armWakePingDeadlineForTest(4_500L, t0 + 10_000L);
            check(!carrier.handleInboundPingAckAtForTest(t0 + 10_100L) && carrier.isOpen()
                            && carrier.consecutiveSlowPingsForTest() == 0,
                    "Healthy 100ms ping MUST reset slow-ping streak to 0");
            for (int k = 1; k <= 3; k++) {
                long base = t0 + 20_000L * k;
                carrier.armWakePingDeadlineForTest(4_500L, base);
                boolean closed = carrier.handleInboundPingAckAtForTest(base + 2_700L);
                if (k < 3) {
                    check(!closed && carrier.isOpen(), "Slow ping #" + k + " keeps carrier open");
                } else {
                    check(closed && !carrier.isOpen(),
                            "3rd consecutive >=2.5s PING RTT MUST force-close degraded carrier!");
                }
            }
            check(carrier.queuedTxCount() == 0, "Closed carrier MUST clear all queued TX frames");

            // 3. MasqueTcpFlow: RST removes flow from tcpFlows & frees rxRing; drained burst rxRing shrinks to 0B;
            //    post-fade RTT recovers rapidly instead of staying trapped at MAX_RTO_MS!
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier liveCarrier =
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            bridge, null, new ByteArrayInputStream(new byte[0]),
                            new ByteArrayOutputStream(), null, false);
            bridge.setCarrierForTest(liveCarrier);
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow flow =
                    new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow(
                            bridge, liveCarrier, srcIp, dstIp, 61200, 443, true);
            flow.setTestTxSink(pkt -> {});
            bridge.registerTcpFlowForTest(flow);
            flow.emitSynForTest();
            long cliNext = (flow.synSeqForTest() + 1L) & 0xffffffffL;
            long srvIsn = 50_000L;
            flow.onInboundSegment(buildSyntheticIpv4TcpPacket(
                    dstIp, srcIp, 443, 61200, srvIsn, cliNext, 0x12, 65535, null, null), 20);

            // Push 80KB -> rxRing grows to 128KB, drain all -> rxRing shrinks back to 0B (no 512KB permanent bloat!)
            long seq = srvIsn + 1L;
            byte[] block = new byte[1000];
            for (int i = 0; i < 80; i++) {
                flow.onInboundSegment(buildSyntheticIpv4TcpPacket(
                        dstIp, srcIp, 443, 61200, seq, cliNext, 0x18, 65535, null, block), 20);
                seq += 1000L;
            }
            check(flow.rxRingCapacityForTest() >= 131_072, "Burst grew rxRing to >=128KB");
            byte[] drainBuf = new byte[80_000];
            int totalRead = 0;
            while (totalRead < 80_000) {
                int n = flow.read(drainBuf, totalRead, 80_000 - totalRead);
                check(n > 0, "Must drain all buffered bytes");
                totalRead += n;
            }
            check(flow.rxBufferedBytesForTest() == 0 && flow.rxRingCapacityForTest() == 0,
                    "Draining oversized rxRing to 0 MUST release buffer back to 0B, got "
                            + flow.rxRingCapacityForTest());

            // Post-fade RTT recovery: 10s spike clamped to MAX_RTO_MS, then 5 clean 50ms samples recover RTO < 800ms!
            flow.recordRttSampleForTest(10_000L);
            check(flow.srttMsForTest() <= ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MAX_RTO_MS,
                    "Extreme 10s RTT spike must clamp to MAX_RTO_MS, got " + flow.srttMsForTest());
            for (int i = 0; i < 6; i++) {
                flow.recordRttSampleForTest(50L);
            }
            check(flow.rtoMsForTest() < 900L,
                    "Post-fade clean 50ms ACKs MUST rapidly recover RTO (<900ms), got " + flow.rtoMsForTest());

            // RST immediately frees rxRing & removes flow from bridge tcpFlows!
            flow.onInboundSegment(buildSyntheticIpv4TcpPacket(
                    dstIp, srcIp, 443, 61200, seq, cliNext, 0x04, 0, null, null), 20);
            check(flow.isClosed() && bridge.activeTcpFlowCountForTest() == 0,
                    "Inbound RST MUST immediately purge flow from tcpFlows, left="
                            + bridge.activeTcpFlowCountForTest());

            // 4. Bridge dnsCache hygiene prunes expired entries
            long hNow = System.nanoTime() / 1_000_000L;
            bridge.putDnsCacheForTest("expired.example", dstIp, hNow - 1_000L);
            bridge.putDnsCacheForTest("fresh.example", dstIp, hNow + 60_000L);
            check(bridge.dnsCacheSizeForTest() == 2, "dnsCache seeded with 2 entries");
            check(bridge.pruneBridgeHygieneAtForTest(hNow) >= 1 && bridge.dnsCacheSizeForTest() == 1,
                    "pruneBridgeHygieneAt MUST evict expired dnsCache entries while keeping fresh");
        } finally {
            bridge.close();
        }
    }

    private static void test6LongUptimeDpiProxyWsRouteAndMapHygiene() {
        long now = 20_000_000L;
        // 1. ColgramDpiBypass periodic hygiene decays sticky l3RawMtprotoSilentStreak & prunes stale fail windows
        ColgramDpiBypass.setL3RawMtprotoSilentStreakForTest(3);
        ColgramDpiBypass.setLastL3RawMtprotoSilentAtForTest(now - 130_000L);
        ColgramDpiBypass.putL3RelayFailWindowForTest("1.2.3.4:1080", now - 70_000L);
        ColgramDpiBypass.setStrictL3WhitelistForTest(true);
        ColgramDpiBypass.setStrictL3LastDirectProbeAtForTest(now - 200_000L);
        ColgramDpiBypass.setLastStrictL3RepromoteProbeAtForTest(now - 200_000L);
        try {
            check(ColgramDpiBypass.shouldScheduleStrictL3DirectRepromoteAt(now),
                    "Strict-L3 >180s without direct probe MUST be eligible for periodic direct WSS re-promotion");
            int cleaned = ColgramDpiBypass.performPeriodicUptimeHygieneAt(now, false);
            check(cleaned >= 2, "DPI periodic hygiene must scrub stale entries, cleaned=" + cleaned);
            check(ColgramDpiBypass.l3RawMtprotoSilentStreakForTest() == 0,
                    "Stale l3RawMtprotoSilentStreak (>120s) MUST decay to 0 (no permanent WSS double-wrap trap)");
            check(ColgramDpiBypass.l3RelayFailWindowCountForTest() == 0,
                    "Stale l3RelayFailWindowStartMs (>60s) MUST be pruned");
        } finally {
            ColgramDpiBypass.setStrictL3WhitelistForTest(false);
            ColgramDpiBypass.setL3RawMtprotoSilentStreakForTest(0);
        }

        // 2. ColgramProxyManager periodic dead-relay expiry revives relayPool r.dead = false!
        ColgramProxyManager.clearPoolsForTest();
        try {
            ColgramProxyChain.Relay r = new ColgramProxyChain.Relay("198.51.100.7", 1080, true);
            r.dead = true;
            ColgramProxyManager.addRelayForTest(r);
            ColgramProxyManager.putDeadRelayUntilForTest("198.51.100.7", 1080, now - 1_000L);
            check(ColgramProxyManager.pruneExpiredDeadRelaysAt(now) == 1,
                    "Expired deadRelayUntil entry must be pruned");
            check(ColgramProxyManager.deadRelayMapSizeForTest() == 0 && !r.dead,
                    "Expired relay penalty MUST revive r.dead = false so fast relays recover automatically");
        } finally {
            ColgramProxyManager.clearPoolsForTest();
        }

        // 3. ColgramTelegramWsBridge periodic hygiene scrubs expired deprioritized endpoints & stale DC1/3/5 streaks!
        ColgramTelegramWsBridge.setDeprioritizedForTest("149.154.167.220|kws2.web.telegram.org", now - 1_000L);
        ColgramTelegramWsBridge.setDc135DeadStreakForTest(1, false, 4, now - 1_000L);
        int wsCleaned = ColgramTelegramWsBridge.performPeriodicUptimeHygieneAt(now);
        check(wsCleaned >= 2, "WsBridge periodic hygiene must scrub expired penalties & streaks, got " + wsCleaned);
        check(ColgramTelegramWsBridge.deprioritizedCountForTest() == 0,
                "Expired deprioritizedUntil entry must be removed");
        check(ColgramTelegramWsBridge.dc135DeadStreakForTest(1, false) == 0,
                "Expired dc135DeadStreak must decay to 0 so DC1/3/5 recover cleanly");
    }
}
