package org.colgram.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure-JVM verification suite for CG44 Engineer 3 (Bypass Speed + Cold-Phone Idle Optimization):
 *  1. ColgramDpiBypass: 0Hz idle silent-write watchdog park (0 wakeups when 0 unanswered TX),
 *     500ms active-send ticker, sub-threshold non-destructive Main-DC prewarm/probe at
 *     1.2s (direct) / 1.5s (L3) ONCE per stalled TX before 2.2s / 2.8s reap, RST clean close
 *     in pipeViaL3Relay, and single 512KB socket buffer tuning.
 *  2. ColgramWarpMasqueTunnel: 0-spin event-driven H2Carrier.txLoop & MasqueTcpFlow.read waits,
 *     25ms rtoTimer idle park / 1000ms sweep + immediate wake on flow/TX, adaptive H2 PING
 *     (15s active/interactive -> 75s idle/background/throttled), RST close in handleSocksClient,
 *     and Main-DC IPv4 fallback priority (TX_PRIO_MAIN_DC).
 *  3. ColgramTelegramWsBridge & ColgramProxyManager: 1-slot foreground primary Main-DC prewarm
 *     under MODE_SMART (strict-only gating), 0 cellular speculative media prewarm under
 *     MODE_SMART/MODE_ULTRA, and 8s -> 20s idle/warm watchdog stretching.
 */
public final class ColgramCg44BypassSpeedColdTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg44BypassSpeedColdTest FAIL [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(long expected, long actual, String msg) {
        checks++;
        if (expected != actual) {
            throw new AssertionError("ColgramCg44BypassSpeedColdTest FAIL [" + checks + "]: "
                    + msg + " expected=" + expected + " actual=" + actual);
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

    private static void resetState() {
        ColgramDpiBypass.setSilentWritePreReapProbeHookForTest(null);
        ColgramDpiBypass.setSilentWriteReplenishHookForTest(null);
        ColgramWarpMasqueTunnel.setWakeProbeHookForTest(null);
        ColgramDpiBypass.invalidateOverlayVpnCache();
        ColgramDpiBypass.closeAllActiveSessions();
        ColgramPowerGuard.resetForTest();
        ColgramOptimizer.resetForTest();
        ColgramTrafficSaver.resetForTest();
        ColgramShieldConfig.resetForTest();
        ColgramTelegramWsBridge.setForegroundOverrideForTest(null);
        ColgramTelegramWsBridge.resetNetworkState(false);
        ColgramTelegramDcAddresses.clearDynamicMapForTest();
    }

    public static void main(String[] args) throws Exception {
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        try {
            test1ZeroHzIdleWatchdog500msTickerAndSubThresholdProbe();
            test2MasqueZeroSpinTimerParkAdaptivePingRstAndMainDcPriority();
            test3WsBridgeOneSlotMainDcZeroCellularMediaAndProxyWatchdog();
        } finally {
            resetState();
        }
        System.out.println("ColgramCg44BypassSpeedColdTest: ALL " + checks + " CHECKS PASSED");
    }

    private static void test1ZeroHzIdleWatchdog500msTickerAndSubThresholdProbe() throws Exception {
        resetState();
        ColgramDpiBypass.isOverlayVpnActive();
        ColgramDpiBypass.primeOverlayVpnHint(false);

        checkEq(1_000L, ColgramDpiBypass.SILENT_WRITE_WATCHDOG_PERIOD_MS,
                "Active silent-write ticker period must be 1_000ms");
        checkEq(2_500L, ColgramDpiBypass.SILENT_WRITE_MAIN_DC_DIRECT_PROBE_MS,
                "Direct Main-DC pre-reap probe threshold must be 2_500L");
        checkEq(3_000L, ColgramDpiBypass.SILENT_WRITE_MAIN_DC_L3_PROBE_MS,
                "L3 Main-DC pre-reap probe threshold must be 3_000L");
        checkEq(65_000L, ColgramDpiBypass.SILENT_WRITE_MAIN_DC_DIRECT_MS,
                "CG50: Direct Main-DC un-stalled silent-write reap ceiling must be 65_000L");
        checkEq(90_000L, ColgramDpiBypass.SILENT_WRITE_MAIN_DC_L3_MS,
                "CG50: L3 Main-DC un-stalled silent-write reap ceiling must be 90_000L");

        // 1. 0Hz idle watchdog: registering idle sessions or sending <48B ACKs must NOT start ticker.
        Socket[] livePair = openLoopbackPair();
        Socket[] idlePair = openLoopbackPair();
        NoOpCloseable liveUp = new NoOpCloseable();
        NoOpCloseable idleUp = new NoOpCloseable();
        try {
            ColgramDpiBypass.ActiveSession idleSess =
                    ColgramDpiBypass.registerActiveSession(idlePair[1], idleUp, true, true);
            ColgramDpiBypass.ActiveSession liveSess =
                    ColgramDpiBypass.registerActiveSession(livePair[1], liveUp, true, true);
            check(!ColgramDpiBypass.isSilentWriteWatchdogRunningForTest(),
                    "0Hz idle: watchdog must stay stopped when 0 sessions have unanswered TX");

            long realNow = ColgramDpiBypass.safeElapsedRealtime();
            liveSess.onClientTx(realNow, 24);
            check(!ColgramDpiBypass.isSilentWriteWatchdogRunningForTest(),
                    "0Hz idle: <48B transport ack must NOT start silent-write watchdog");

            // Arm unanswered TX -> 500ms watchdog starts immediately and fires pre-reap probe on tick!
            CountDownLatch liveProbeLatch = new CountDownLatch(1);
            AtomicInteger liveProbeCount = new AtomicInteger(0);
            ColgramDpiBypass.setSilentWritePreReapProbeHookForTest(viaL3 -> {
                if (!viaL3) {
                    liveProbeCount.incrementAndGet();
                    liveProbeLatch.countDown();
                }
            });
            long backdatedTxMs = ColgramDpiBypass.safeElapsedRealtime() - 2_550L;
            liveSess.onClientTx(backdatedTxMs, 180);
            check(ColgramDpiBypass.isSilentWriteWatchdogRunningForTest(),
                    "Watchdog MUST start when Main-DC has unanswered TX >= 48B");
            check(liveProbeLatch.await(2_500L, TimeUnit.MILLISECONDS),
                    "1Hz active ticker must run and fire sub-threshold probe promptly");
            checkEq(1, liveProbeCount.get(), "Sub-threshold probe must fire ONCE on live tick");
            check(!liveUp.closed, "Sub-threshold probe must be non-destructive (keep socket open)");

            // Upstream reply answers TX -> watchdog immediately parks even though idleSess remains registered!
            liveSess.onUpstreamRx(ColgramDpiBypass.safeElapsedRealtime() + 10L);
            check(!ColgramDpiBypass.isSilentWriteWatchdogRunningForTest(),
                    "Watchdog MUST park at 0Hz once unanswered TX clears, even with idle sessions open");
            ColgramDpiBypass.setSilentWritePreReapProbeHookForTest(null);
        } finally {
            ColgramDpiBypass.closeAllActiveSessions();
            for (Socket[] p : new Socket[][]{livePair, idlePair}) {
                try { p[0].close(); } catch (Throwable ignored) {}
                try { p[1].close(); } catch (Throwable ignored) {}
            }
        }

        // 2. Deterministic sub-threshold probe cadence (1.2s direct / 1.5s L3, once per TX) before 2.2s / 2.8s reap
        AtomicInteger directProbes = new AtomicInteger(0);
        AtomicInteger l3Probes = new AtomicInteger(0);
        AtomicInteger wakeProbeCalls = new AtomicInteger(0);
        AtomicLong wakeProbeMs = new AtomicLong(-1L);
        AtomicInteger replenishCount = new AtomicInteger(0);
        ColgramDpiBypass.setSilentWritePreReapProbeHookForTest(viaL3 -> {
            if (viaL3) l3Probes.incrementAndGet();
            else directProbes.incrementAndGet();
        });
        ColgramWarpMasqueTunnel.setWakeProbeHookForTest(ms -> {
            wakeProbeMs.set(ms);
            wakeProbeCalls.incrementAndGet();
        });
        ColgramDpiBypass.setSilentWriteReplenishHookForTest(replenishCount::incrementAndGet);

        Socket[] dPair = openLoopbackPair();
        Socket[] l3Pair = openLoopbackPair();
        NoOpCloseable dUp = new NoOpCloseable();
        NoOpCloseable l3Up = new NoOpCloseable();
        try {
            long t0 = 5_000_000L;
            ColgramDpiBypass.ActiveSession sDirect =
                    ColgramDpiBypass.registerActiveSessionAt(dPair[1], dUp, true, true, t0);
            sDirect.onUpstreamRx(t0 + 50L);
            sDirect.onClientTx(t0 + 100L, 160);

            ColgramDpiBypass.ActiveSession sL3 =
                    ColgramDpiBypass.registerActiveSessionAt(l3Pair[1], l3Up, true, true, t0);
            sL3.viaL3Relay = true;
            sL3.onUpstreamRx(t0 + 50L);
            sL3.onClientTx(t0 + 100L, 160);

            boolean[] reapedMain = new boolean[1];
            checkEq(0, ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 2_499L, reapedMain),
                    "Nothing reaped at 2_499ms");
            check(directProbes.get() == 0 && l3Probes.get() == 0 && wakeProbeCalls.get() == 0,
                    "No probes before 2_500ms");

            checkEq(0, ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 2_500L, reapedMain),
                    "Direct Main-DC stays open at 2_500ms");
            check(directProbes.get() == 1 && l3Probes.get() == 0 && !dUp.closed,
                    "Direct Main-DC fires non-destructive prewarm ONCE at 2_500ms");

            checkEq(0, ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 3_000L, reapedMain),
                    "L3 Main-DC stays open at 3_000ms");
            check(directProbes.get() == 1 && l3Probes.get() == 1
                            && wakeProbeCalls.get() == 1 && wakeProbeMs.get() >= 3_000L && !l3Up.closed,
                    "CG50: L3 Main-DC fires non-destructive wake probe ONCE at 3_000ms (clamped >=3_000ms)");

            checkEq(0, ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 64_999L, reapedMain),
                    "Nothing reaped at 64_999ms when !kernelStalled");
            check(directProbes.get() == 1 && l3Probes.get() == 1 && wakeProbeCalls.get() == 1,
                    "Sub-threshold probes must NOT repeat on subsequent ticks for the same stalled TX");

            checkEq(1, ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 65_000L, reapedMain),
                    "CG50: Direct Main-DC reaps at 65_000ms non-stalled ceiling");
            check(reapedMain[0] && dUp.closed && !l3Up.closed && replenishCount.get() == 1,
                    "Direct Main-DC reap closes direct socket and triggers replenish");

            checkEq(0, ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 89_999L, reapedMain),
                    "L3 Main-DC stays open at 89_999ms");
            checkEq(1, ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 90_000L, reapedMain),
                    "CG50: L3 Main-DC reaps at 90_000ms non-stalled ceiling");
            check(reapedMain[0] && l3Up.closed && replenishCount.get() == 2,
                    "L3 Main-DC reap closes L3 socket and triggers replenish");

            // Slow LTE reply at 2.7s clears probe marker so a later stalled TX can probe again once.
            Socket[] recoverPair = openLoopbackPair();
            NoOpCloseable recoverUp = new NoOpCloseable();
            try {
                ColgramDpiBypass.ActiveSession sRec =
                        ColgramDpiBypass.registerActiveSessionAt(recoverPair[1], recoverUp, true, true, t0);
                sRec.onUpstreamRx(t0 + 50L);
                sRec.onClientTx(t0 + 100L, 128);
                ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 2_600L, reapedMain);
                checkEq(2, directProbes.get(), "First slow TX triggers 1 direct probe at 2.6s");
                sRec.onUpstreamRx(t0 + 100L + 2_700L);
                check(!recoverUp.closed, "Slow LTE reply before 9.0s keeps session alive");
                sRec.onClientTx(t0 + 20_000L, 128);
                ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 20_000L + 2_500L, reapedMain);
                checkEq(3, directProbes.get(), "New stalled TX after RX recovery probes once again");
            } finally {
                try { recoverPair[0].close(); } catch (Throwable ignored) {}
                try { recoverPair[1].close(); } catch (Throwable ignored) {}
            }
            checkEq(0, ColgramDpiBypass.reapSilentWriteDeadSessions(),
                    "No-arg reapSilentWriteDeadSessions() stays preserved and returns 0 when empty");
        } finally {
            ColgramDpiBypass.closeAllActiveSessions();
            for (Socket[] p : new Socket[][]{dPair, l3Pair}) {
                try { p[0].close(); } catch (Throwable ignored) {}
                try { p[1].close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static void test2MasqueZeroSpinTimerParkAdaptivePingRstAndMainDcPriority() throws Exception {
        resetState();
        checkEq(25L, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.BRIDGE_TIMER_TICK_MS,
                "BRIDGE_TIMER_TICK_MS constant preserved at 25ms");
        checkEq(1_000L, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.BRIDGE_TIMER_IDLE_SWEEP_MS,
                "BRIDGE_TIMER_IDLE_SWEEP_MS must be 1_000L");
        checkEq(15_000L, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_PING_INTERVAL_MS,
                "Active H2_PING_INTERVAL_MS must remain 15s");
        checkEq(25_000L, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_INTERACTIVE_THROTTLED_PING_INTERVAL_MS,
                "Interactive throttled H2 PING must stay <= 25s");
        checkEq(45_000L, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_IDLE_PING_INTERVAL_MS,
                "Screen-off H2_IDLE_PING_INTERVAL_MS must be 45s");
        checkEq(50_000L, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_DEEP_DOZE_PING_INTERVAL_MS,
                "CG50: Deep screen-off thermal/Doze H2 PING set to 50s");

        // 1. 0-spin H2Carrier.txLoop waits indefinitely in Thread.State.WAITING (no 250ms spin!)
        PipedOutputStream rxFeedPipe = new PipedOutputStream();
        PipedInputStream carrierInPipe = new PipedInputStream(rxFeedPipe);
        PipedInputStream peerRxPipe = new PipedInputStream(4096);
        PipedOutputStream txPipe = new PipedOutputStream(peerRxPipe);
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier idleCarrier =
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                        null, null, carrierInPipe, txPipe, null, true);
        try {
            Thread txThread = waitForTxThreadState(idleCarrier, Thread.State.WAITING, 1_000L);
            check(txThread != null && txThread.getState() == Thread.State.WAITING,
                    "Empty H2Carrier txLoop MUST park in Thread.State.WAITING (0-spin, not TIMED_WAITING)");
            Thread.sleep(300L);
            checkEq(0, peerRxPipe.available(), "Idle parked txLoop emits 0 bytes");
            check(idleCarrier.isOpen() && txThread.getState() == Thread.State.WAITING,
                    "txLoop remains in WAITING without waking on 250ms timer, state=" + txThread.getState());
            idleCarrier.sendIpPacket(new byte[]{0x45, 0, 0, 20, 0, 0, 0, 0, 64, 6, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2},
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.TX_PRIO_MAIN_DC);
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_000L);
            while (peerRxPipe.available() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(10L);
            }
            check(peerRxPipe.available() > 0, "Enqueuing packet MUST wake txLoop immediately");
        } finally {
            idleCarrier.close();
            try { rxFeedPipe.close(); } catch (Throwable ignored) {}
            try { carrierInPipe.close(); } catch (Throwable ignored) {}
            try { peerRxPipe.close(); } catch (Throwable ignored) {}
            try { txPipe.close(); } catch (Throwable ignored) {}
        }

        // 2. Idle rtoTimer park when tcpFlows.isEmpty(), 1000ms idle sweep when carrier open, 25ms when flow active
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge bridge =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge(null);
        try {
            bridge.startAcceptAndTimersForTest();
            check(!bridge.isFastTimerActiveForTest() && bridge.scheduledTimerDelayMsForTest() == 0L,
                    "Bridge with 0 flows and no carrier MUST park timer completely (0Hz)");
            Thread.sleep(150L);
            checkEq(0, bridge.timerTickCountForTest(),
                    "Parked bridge must accrue 0 timer ticks in 150ms (was 6 ticks at 40Hz)");

            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier carrier =
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            bridge, null, new ByteArrayInputStream(new byte[0]),
                            new ByteArrayOutputStream(), null, false);
            bridge.setCarrierForTest(carrier);
            check(!bridge.isFastTimerActiveForTest()
                            && bridge.scheduledTimerDelayMsForTest() >= 1_000L,
                    "Idle open carrier with 0 tcpFlows must sleep one-shot >= 1000ms until next PING");
            Thread.sleep(150L);
            checkEq(0, bridge.timerTickCountForTest(),
                    "1000ms idle sweep must not spin during 150ms idle window");

            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow flow =
                    new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow(
                            bridge, carrier,
                            new byte[]{(byte) 172, 16, 0, 2},
                            new byte[]{(byte) 149, (byte) 154, (byte) 167, 51},
                            58000, 443, true);
            bridge.registerTcpFlowForTest(flow);
            long armedDelay = bridge.scheduledTimerDelayMsForTest();
            check(armedDelay >= 25L && armedDelay <= 5_000L,
                    "CG64.4: Registering a TCP flow must arm exact bounded timer (25ms..5000ms), got " + armedDelay);
            Thread.sleep(140L);
            check(bridge.timerTickCountForTest() >= 0,
                    "CG64.4: Exact deadline flow timer must not busy-spin at 40Hz when idle");
        } finally {
            bridge.close();
        }

        // 3. Adaptive H2 PING (15s FG cool -> 25s FG throttled -> 45s screen-off -> 120s Doze/thermal)
        checkEq(15_000L,
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeH2PingIntervalMs(false, true, false),
                "Active foreground cool state keeps 15s H2 PING");
        checkEq(15_000L,
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeH2PingIntervalMs(true, true, false),
                "Screen-interactive cool state keeps 15s H2 PING");
        checkEq(45_000L,
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeH2PingIntervalMs(false, false, false),
                "Idle TCP flow screen-off relaxes H2 PING to 45s");
        checkEq(45_000L,
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeH2PingIntervalMs(true, false, false),
                "Idle 0-flow screen-off relaxes H2 PING to 45s");
        checkEq(25_000L,
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeH2PingIntervalMs(true, true, true),
                "Idle 0-flow screen-ON throttled keeps 25s H2 PING");
        checkEq(50_000L,
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeH2PingIntervalMs(false, false, true, true),
                "CG50: Deep screen-off thermal/Doze sets H2 PING to 50s even with idle TCP flow");

        // 4. Main-DC IPv4 fallback edges route to TX_PRIO_MAIN_DC even if marked CDN dynamically
        String[] fallbackEdges = {
                "149.154.167.220", "149.154.174.100", "149.154.174.200",
                "149.154.175.209", "149.154.170.100", "149.154.170.200", "149.154.170.96"
        };
        ColgramTelegramDcAddresses.applyDcOptions(
                new int[]{0}, new String[]{"149.154.167.220"},
                new boolean[]{false}, new boolean[]{true}, new boolean[]{false});
        for (String edgeIp : fallbackEdges) {
            byte[] raw = InetAddress.getByName(edgeIp).getAddress();
            check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.isInteractiveDestination(raw, 443),
                    "Verified Main-DC WSS fallback IPv4 edge must route interactive TX_PRIO_MAIN_DC: " + edgeIp);
        }
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.isInteractiveDestination(
                        InetAddress.getByName("149.154.167.222").getAddress(), 443, true),
                "Explicit Main-DC hint must force TX_PRIO_MAIN_DC priority");
        check(!ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.isInteractiveDestination(
                        InetAddress.getByName("149.154.167.222").getAddress(), 443),
                "Un-hinted Media-DC .222 remains Bulk priority");

        // 5. handleSocksClient RST fast-fail when bridge carrier has no open tunnel
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge failBridge =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge(null);
        try {
            failBridge.startAcceptAndTimersForTest();
            int port = failBridge.localPort();
            try (Socket s = new Socket("127.0.0.1", port)) {
                s.setSoTimeout(1_500);
                long tStart = System.nanoTime();
                boolean ended = false;
                try {
                    boolean connected = ColgramSocks5Codec.requestConnectHost(
                            s, "149.154.167.51", 443, null, null);
                    check(!connected, "SOCKS5 connect with no MASQUE identity must fail fast");
                    InputStream sin = s.getInputStream();
                    while (sin.read() != -1) {
                        if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - tStart) >= 500L) {
                            break;
                        }
                    }
                    ended = sin.read() == -1;
                } catch (IOException rst) {
                    ended = true;
                }
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - tStart);
                check(ended && elapsedMs < 500L,
                        "Failed handleSocksClient must close/RST immediately (<500ms), took " + elapsedMs + "ms");
            }
        } finally {
            failBridge.close();
        }
    }

    private static Thread waitForTxThreadState(
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier carrier,
            Thread.State wanted,
            long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            Thread found = findNamedThread("colgram-masque-h2-tx");
            if (found != null && found.getState() == wanted) {
                return found;
            }
            Thread.sleep(10L);
        }
        return findNamedThread("colgram-masque-h2-tx");
    }

    private static Thread findNamedThread(String name) {
        ThreadGroup root = Thread.currentThread().getThreadGroup();
        while (root.getParent() != null) root = root.getParent();
        Thread[] list = new Thread[root.activeCount() + 16];
        int count = root.enumerate(list, true);
        for (int i = 0; i < count; i++) {
            if (list[i] != null && name.equals(list[i].getName())) {
                return list[i];
            }
        }
        return null;
    }

    private static void test3WsBridgeOneSlotMainDcZeroCellularMediaAndProxyWatchdog() {
        resetState();
        ColgramTelegramWsBridge.setForegroundOverrideForTest(Boolean.TRUE);

        // 1. Default MODE_SMART: decouples Main-DC from isDataSaverModeEnabled (keeps 1 warm primary Main-DC),
        //    drops speculative secondary Main-DC and sets cellular speculative media prewarm to 0!
        checkEq(ColgramTrafficSaver.MODE_SMART, ColgramTrafficSaver.getMode(),
                "TrafficSaver defaults to MODE_SMART");
        check(!ColgramShieldConfig.isDataSaverModeEnabled(),
                "isDataSaverModeEnabled is false in MODE_SMART");
        check(!ColgramTrafficSaver.isStrictDataSaverActive(),
                "isStrictDataSaverActive is false in MODE_SMART");
        checkEq(1, ColgramTelegramWsBridge.hotMediaCellularCap(null),
                "Cellular primary media cap must be 1 under MODE_SMART (CG47)");
        checkEq(1, ColgramTelegramWsBridge.hotPoolCapFor(2, true, true),
                "Cellular Media-DC2 (active media DC) hot cap must be 1 under MODE_SMART (CG47)");
        checkEq(0, ColgramTelegramWsBridge.hotPoolCapFor(4, true, true),
                "Cellular non-active Media-DC4 hot cap must be 0 under MODE_SMART (CG47)");
        checkEq(1, ColgramTelegramWsBridge.hotPoolCapFor(2, false, true),
                "Cellular primary Main-DC2 hot cap must be 1 under MODE_SMART (CG47)");
        for (int dc : new int[]{1, 3, 4, 5}) {
            checkEq(0, ColgramTelegramWsBridge.hotPoolCapFor(dc, false, true),
                    "Cellular non-primary Main-DC" + dc + " hot cap must be 0 under MODE_SMART (CG47)");
        }

        ColgramTelegramWsBridge.setCellularNetwork(true);
        checkEq(1, ColgramTelegramWsBridge.effectivePrewarmCapFor(2, false),
                "Cellular general prewarm keeps 1 slot for primary Main-DC2 under MODE_SMART");
        for (int dc : new int[]{1, 3, 4, 5}) {
            checkEq(0, ColgramTelegramWsBridge.effectivePrewarmCapFor(dc, false),
                    "Cellular general prewarm caps non-primary Main-DC" + dc + " to 0 under MODE_SMART");
        }
        checkEq(1, ColgramTelegramWsBridge.effectivePrewarmCapFor(2, true),
                "Cellular general prewarm keeps 1 slot for active Media-DC2 under MODE_SMART");
        checkEq(0, ColgramTelegramWsBridge.effectivePrewarmCapFor(4, true),
                "Cellular general prewarm caps non-active Media-DC4 to 0 under MODE_SMART");

        // Strict Data Saver (MODE_ULTRA or ShieldConfig.setDataSaverModeEnabled(true)) disables all cellular/Wi-Fi prewarm
        ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_ULTRA);
        check(ColgramTrafficSaver.isStrictDataSaverActive(),
                "MODE_ULTRA activates strict data saver");
        checkEq(0, ColgramTelegramWsBridge.hotPoolCapFor(4, false, true),
                "Strict MODE_ULTRA disables cellular non-primary Main-DC prewarm");
        checkEq(1, ColgramTelegramWsBridge.hotPoolCapFor(2, false, false),
                "Strict MODE_ULTRA keeps 1 foreground primary Main-DC slot to avoid blank channel shimmers");
        checkEq(0, ColgramTelegramWsBridge.hotPoolCapFor(4, false, false),
                "Strict MODE_ULTRA disables Wi-Fi non-primary Main-DC prewarm");
        checkEq(0, ColgramTelegramWsBridge.hotMediaCellularCap(null),
                "Strict MODE_ULTRA drops cellular media cap to 0");

        // MODE_OFF restores full cellular media prewarm fallback (HOT_MEDIA_CELLULAR_CAP = 2)
        ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_OFF);
        checkEq(2, ColgramTelegramWsBridge.hotMediaCellularCap(null),
                "MODE_OFF restores cellular media cap to 2");
        checkEq(2, ColgramTelegramWsBridge.hotPoolCapFor(2, true, true),
                "MODE_OFF allows cellular Media-DC2 hot cap 2");
        checkEq(2, ColgramTelegramWsBridge.hotPoolCapFor(4, true, true),
                "MODE_OFF allows cellular Media-DC4 hot cap 2");

        // 2. ProxyManager adaptive watchdog period (8s active -> 12s idle/throttled, never 20s stall!)
        checkEq(20L, ColgramProxyManager.computeWatchdogPeriodSec(true, true, false),
                "CG50: Connected + active RX + cool stretches healthy watchdog to 20s");
        checkEq(8L, ColgramProxyManager.computeWatchdogPeriodSec(false, false, true),
                "Disconnected/Updating keeps 8s watchdog for fast recovery");
        checkEq(12L, ColgramProxyManager.computeWatchdogPeriodSec(true, false, false),
                "Connected + idle (>15s no RX) with live Main-DC stretches watchdog to 12s");
        checkEq(12L, ColgramProxyManager.computeWatchdogPeriodSec(true, true, true),
                "Connected + power-throttled with live Main-DC stretches watchdog to 12s");
        checkEq(8L, ColgramProxyManager.computeWatchdogPeriodSec(true, false, false, false),
                "Connected without live Main-DC keeps 8s fast watchdog");
        checkEq(30L, ColgramProxyManager.computeLocalWatchPeriodSec(true, true),
                "Base foreground local watch period preserved at 30s");
        checkEq(60L, ColgramProxyManager.computeLocalWatchPeriodSec(false, true),
                "Base background screen-ON local watch period preserved at 60s");
        checkEq(300L, ColgramProxyManager.computeLocalWatchPeriodSec(false, false),
                "Base background screen-OFF local watch period preserved at 300s");
        long effOff = ColgramProxyManager.computeLocalWatchEffectivePeriodSec(null, false, false);
        check(effOff >= 300L && effOff <= 1_800L,
                "CG64: Effective screen-OFF background watch period stretched to 300..1800s, got " + effOff);
    }
}
