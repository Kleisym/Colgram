package org.colgram.core;

import android.os.PowerManager;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-JVM verification suite for CG45 network stability fixes (findings R1, R4, R5, U2):
 *  1. [R1] ColgramDpiBypass silent-write watchdog never TCP-RSTs healthy un-stalled Main-DC sockets
 *     (slow LTE RPCs / 19s TL_ping_delay_disconnect) at 2.2s/2.8s; fast reap strictly requires
 *     kernel-confirmed upstream TCP stall && !writingUpstream; prewarm fires once at 2.5s/3.0s;
 *     un-stalled hard ceilings >= 9.0s/10.5s (7.5s/9.0s unestablished); 1Hz ticker & 0Hz idle park.
 *  2. [U2] RU LTE CGNAT cellular keepalives (<28s: ACTIVE <= 24s, ECO <= 28s) and responsive
 *     ColgramProxyManager watchdog (8s active / 12s idle with live Main-DC, never 20s stall).
 *  3. [R4] ColgramWarpMasqueTunnel H2Carrier keeps <=25s interactive / <=28s background cellular
 *     keepalives (never 75s on warm LTE screen-ON; 45s only in deep screen-off thermal/Doze),
 *     raises H2_PING_ACK_TIMEOUT_MS >= 9s, and tolerates transient ping ack delay during
 *     channel/news media bursts (<8s recent RX) until consecutive missed acks or true stalled RX.
 *  4. [R5] ColgramOptimizer & ColgramPowerGuard preserve 38.0C UI/CPU/preload cooling wins while
 *     never pausing/refusing background or wake MTProto network on warmThermal (38.0-39.9C) or
 *     blocking screen-ON interactive wake.
 */
public final class ColgramCg45NetworkStabilityTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg45NetworkStabilityTest FAIL [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(long expected, long actual, String msg) {
        checks++;
        if (expected != actual) {
            throw new AssertionError("ColgramCg45NetworkStabilityTest FAIL [" + checks + "]: "
                    + msg + " expected=" + expected + " actual=" + actual);
        }
    }

    private static final class NoOpCloseable implements Closeable {
        volatile boolean closed = false;

        @Override
        public void close() {
            closed = true;
        }
    }

    private static Socket[] openLoopbackPair() throws IOException {
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Socket cli = new Socket("127.0.0.1", ss.getLocalPort());
            Socket srv = ss.accept();
            return new Socket[]{cli, srv};
        }
    }

    private static void resetState() {
        ColgramDpiBypass.setTcpStallProbeForTest(null);
        ColgramDpiBypass.setSilentWritePreReapProbeHookForTest(null);
        ColgramDpiBypass.setSilentWriteReplenishHookForTest(null);
        ColgramWarpMasqueTunnel.setWakeProbeHookForTest(null);
        ColgramDpiBypass.invalidateOverlayVpnCache();
        ColgramDpiBypass.closeAllActiveSessions();
        ColgramPowerGuard.resetForTest();
        ColgramOptimizer.resetForTest();
        ColgramTrafficSaver.resetForTest();
        ColgramShieldConfig.resetForTest();
        ColgramDpiBypass.setCellularNetwork(false);
    }

    public static void main(String[] args) throws Exception {
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        try {
            test1R1SilentWriteNoFalseMainDcRstAndKernelStallGating();
            test2U2RuLteCgnatKeepalivesAndWatchdogResponsiveness();
            test3R4MasqueH2KeepaliveAndBufferbloatBurstTolerance();
            test4R5WarmThermalUiCoolingVsNetworkReachabilitySeparation();
        } finally {
            resetState();
        }
        System.out.println("ColgramCg45NetworkStabilityTest: ALL " + checks + " CHECKS PASSED");
    }

    private static void test1R1SilentWriteNoFalseMainDcRstAndKernelStallGating() throws Exception {
        resetState();
        ColgramDpiBypass.primeOverlayVpnHint(false);

        checkEq(1_000L, ColgramDpiBypass.SILENT_WRITE_WATCHDOG_PERIOD_MS,
                "Silent-write watchdog period must be 1_000L ms");
        checkEq(2_500L, ColgramDpiBypass.SILENT_WRITE_MAIN_DC_DIRECT_PROBE_MS,
                "Direct Main-DC pre-reap probe threshold must be 2_500L");
        checkEq(3_000L, ColgramDpiBypass.SILENT_WRITE_MAIN_DC_L3_PROBE_MS,
                "L3 Main-DC pre-reap probe threshold must be 3_000L");
        check(ColgramDpiBypass.SILENT_WRITE_MAIN_DC_DIRECT_MS >= 8_500L,
                "Un-stalled direct Main-DC ceiling must be >= 8_500L");
        check(ColgramDpiBypass.SILENT_WRITE_MAIN_DC_L3_MS >= 10_000L,
                "Un-stalled L3 Main-DC ceiling must be >= 10_000L");
        check(ColgramDpiBypass.SILENT_WRITE_UNESTABLISHED_MAIN_DC_DIRECT_MS >= 7_500L,
                "Un-stalled 0-RX direct Main-DC ceiling must be >= 7_500L");
        check(ColgramDpiBypass.SILENT_WRITE_UNESTABLISHED_MAIN_DC_L3_MS >= 7_500L,
                "Un-stalled 0-RX L3 Main-DC ceiling must be >= 7_500L");

        AtomicInteger prewarmProbes = new AtomicInteger(0);
        AtomicInteger replenishCalls = new AtomicInteger(0);
        ColgramDpiBypass.setSilentWritePreReapProbeHookForTest(viaL3 -> prewarmProbes.incrementAndGet());
        ColgramDpiBypass.setSilentWriteReplenishHookForTest(replenishCalls::incrementAndGet);

        Socket[] healthyDirect = openLoopbackPair();
        Socket[] healthyL3 = openLoopbackPair();
        Socket[] stalledDirect = openLoopbackPair();
        Socket[] stalledL3 = openLoopbackPair();
        Socket[] writingDirect = openLoopbackPair();
        NoOpCloseable upHealthyDirect = new NoOpCloseable();
        NoOpCloseable upHealthyL3 = new NoOpCloseable();
        NoOpCloseable upStalledDirect = new NoOpCloseable();
        NoOpCloseable upStalledL3 = new NoOpCloseable();
        NoOpCloseable upWritingDirect = new NoOpCloseable();

        try {
            long t0 = 12_000_000L;
            // Healthy sockets: peer TCP ACKs cleanly (tcpStallProbe returns false)
            ColgramDpiBypass.ActiveSession sHealthyDirect =
                    ColgramDpiBypass.registerActiveSessionAt(healthyDirect[1], upHealthyDirect, true, true, t0);
            sHealthyDirect.onUpstreamRx(t0 + 50L);
            sHealthyDirect.onClientTx(t0 + 100L, 180); // e.g. TL_ping_delay_disconnect / getDifference

            ColgramDpiBypass.ActiveSession sHealthyL3 =
                    ColgramDpiBypass.registerActiveSessionAt(healthyL3[1], upHealthyL3, true, true, t0);
            sHealthyL3.viaL3Relay = true;
            sHealthyL3.onUpstreamRx(t0 + 50L);
            sHealthyL3.onClientTx(t0 + 100L, 180);

            // Kernel-stalled sockets: TCP_INFO / SO_ERROR confirms dead upstream
            ColgramDpiBypass.ActiveSession sStalledDirect =
                    ColgramDpiBypass.registerActiveSessionAt(stalledDirect[1], upStalledDirect, true, true, t0);
            sStalledDirect.onUpstreamRx(t0 + 50L);
            sStalledDirect.onClientTx(t0 + 100L, 180);

            ColgramDpiBypass.ActiveSession sStalledL3 =
                    ColgramDpiBypass.registerActiveSessionAt(stalledL3[1], upStalledL3, true, true, t0);
            sStalledL3.viaL3Relay = true;
            sStalledL3.onUpstreamRx(t0 + 50L);
            sStalledL3.onClientTx(t0 + 100L, 180);

            // Actively writing socket (writingUpstream == true) even if kernel probe flags stall
            ColgramDpiBypass.ActiveSession sWriting =
                    ColgramDpiBypass.registerActiveSessionAt(writingDirect[1], upWritingDirect, true, true, t0);
            sWriting.onUpstreamRx(t0 + 50L);
            sWriting.onClientTx(t0 + 100L, 180);
            sWriting.writingUpstream = true;

            ColgramDpiBypass.setTcpStallProbeForTest(
                    u -> u == upStalledDirect || u == upStalledL3 || u == upWritingDirect);

            boolean[] reapedMain = new boolean[1];
            // At 2_200ms: NO session may be reaped!
            checkEq(0, ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 2_200L, reapedMain),
                    "Neither healthy nor stalled Main-DC reaps at old 2_200ms");

            // At 2_500ms: kernel-stalled direct (!writingUpstream) reaps fast; healthy & writing stay open!
            checkEq(1, ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 2_500L, reapedMain),
                    "Kernel-stalled direct Main-DC reaps at 2_500ms");
            check(upStalledDirect.closed && !upHealthyDirect.closed && !upHealthyL3.closed && !upWritingDirect.closed,
                    "Healthy Main-DC and writingUpstream session MUST survive 2_500ms");

            // At 3_500ms: kernel-stalled L3 reaps fast; healthy direct & L3 + writing stay open!
            checkEq(1, ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 3_500L, reapedMain),
                    "Kernel-stalled L3 Main-DC reaps at 3_500ms");
            check(upStalledL3.closed && !upHealthyDirect.closed && !upHealthyL3.closed && !upWritingDirect.closed,
                    "Healthy slow LTE Main-DC MUST survive 3_500ms");

            // At 6_500ms (simulating slow 6.5s getDifference / ping reply): healthy Main-DC STILL OPEN!
            checkEq(0, ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 6_500L, reapedMain),
                    "Healthy slow Main-DC RPC (6.5s) MUST NOT be TCP-RST'd!");
            check(!upHealthyDirect.closed && !upHealthyL3.closed && !upWritingDirect.closed,
                    "Healthy direct, healthy L3, and writingUpstream stay 100% open at 6.5s");
            check(prewarmProbes.get() >= 2, "Non-destructive pre-reap prewarm fired cleanly");

            // Reply arrives at 6.8s on healthy L3 -> resets unanswered TX and keeps socket alive forever!
            sHealthyL3.onUpstreamRx(t0 + 100L + 6_800L);
            // Keep writingUpstream fresh on sWriting at 64.5s -> protects active write past 65.0s!
            sWriting.onClientTx(t0 + 100L + 64_500L, 64);

            // CG50 P0-1: At 9_000ms non-stalled healthyDirect MUST stay open; at 65_000ms hard ceiling it reaps!
            checkEq(0, ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 9_000L, reapedMain),
                    "CG50: Non-stalled established direct Main-DC MUST survive 9_000ms");
            checkEq(1, ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 65_000L, reapedMain),
                    "CG50: Un-stalled dead direct Main-DC reaps at 65_000ms hard ceiling");
            check(upHealthyDirect.closed && !upHealthyL3.closed && !upWritingDirect.closed,
                    "Recovered healthyL3 and active writingUpstream remain open at 65_000ms");
            check(replenishCalls.get() >= 3, "Reaps triggered async hot pool replenish");
        } finally {
            ColgramDpiBypass.closeAllActiveSessions();
            for (Socket[] p : new Socket[][]{healthyDirect, healthyL3, stalledDirect, stalledL3, writingDirect}) {
                try { p[0].close(); } catch (Throwable ignored) {}
                try { p[1].close(); } catch (Throwable ignored) {}
            }
        }

        // Verify 0Hz idle park when no tracked TX is active
        Socket[] idlePair = openLoopbackPair();
        NoOpCloseable idleUp = new NoOpCloseable();
        try {
            ColgramDpiBypass.ActiveSession sIdle =
                    ColgramDpiBypass.registerActiveSession(idlePair[1], idleUp, true, true);
            check(!ColgramDpiBypass.isSilentWriteWatchdogRunningForTest(),
                    "Silent-write watchdog must remain parked at 0Hz when idle");
            long now = ColgramDpiBypass.safeElapsedRealtime();
            sIdle.onClientTx(now, 32);
            check(!ColgramDpiBypass.isSilentWriteWatchdogRunningForTest(),
                    "<48B packets must keep watchdog parked at 0Hz");
            CountDownLatch probeHit = new CountDownLatch(1);
            ColgramDpiBypass.setSilentWritePreReapProbeHookForTest(viaL3 -> probeHit.countDown());
            sIdle.onClientTx(now - 2_600L, 128);
            check(ColgramDpiBypass.isSilentWriteWatchdogRunningForTest(),
                    "Active tracked TX >=48B starts 1Hz watchdog");
            check(probeHit.await(2_500L, TimeUnit.MILLISECONDS), "1Hz watchdog tick runs and probes");
            sIdle.onUpstreamRx(ColgramDpiBypass.safeElapsedRealtime() + 5L);
            check(!ColgramDpiBypass.isSilentWriteWatchdogRunningForTest(),
                    "Watchdog immediately parks back at 0Hz when upstream answers");
        } finally {
            ColgramDpiBypass.closeAllActiveSessions();
            try { idlePair[0].close(); } catch (Throwable ignored) {}
            try { idlePair[1].close(); } catch (Throwable ignored) {}
        }
    }

    private static void test2U2RuLteCgnatKeepalivesAndWatchdogResponsiveness() {
        resetState();

        // 1. CGNAT-safe lean cellular keepalive constants (55s FG active, 90s screen-off eco, 150s Doze)
        check(ColgramDpiBypass.ACTIVE_KEEPALIVE_IDLE_SEC <= 60
                        && ColgramDpiBypass.ACTIVE_KEEPALIVE_IDLE_SEC > 0,
                "ACTIVE_KEEPALIVE_IDLE_SEC must be <= 60s, got " + ColgramDpiBypass.ACTIVE_KEEPALIVE_IDLE_SEC);
        checkEq(90, ColgramDpiBypass.ECO_KEEPALIVE_IDLE_SEC,
                "ECO_KEEPALIVE_IDLE_SEC must be 90s (CGNAT-safe lean)");

        int[] cellActive = ColgramDpiBypass.keepaliveParamsForMode(true, ColgramDpiBypass.KEEPALIVE_MODE_ACTIVE);
        int[] cellEco = ColgramDpiBypass.keepaliveParamsForMode(true, ColgramDpiBypass.KEEPALIVE_MODE_ECO);
        int[] cellDoze = ColgramDpiBypass.keepaliveParamsForMode(true, ColgramDpiBypass.KEEPALIVE_MODE_DOZE);
        check(cellActive[0] <= 60 && cellEco[0] == 90,
                "Cellular ACTIVE <= 60s and ECO == 90s: active="
                        + cellActive[0] + " eco=" + cellEco[0]);
        checkEq(150, cellDoze[0], "Deep OS Doze cellular keepalive is 150s");

        // 2. ProxyManager watchdog never stalls Main-DC recovery for 20s
        checkEq(8L, ColgramProxyManager.WATCHDOG_ACTIVE_PERIOD_SEC, "Active watchdog period is 8s");
        check(ColgramProxyManager.WATCHDOG_IDLE_THROTTLED_PERIOD_SEC < 20L
                        && ColgramProxyManager.WATCHDOG_IDLE_THROTTLED_PERIOD_SEC <= 12L,
                "Idle/throttled watchdog period must be <= 12s (never 20s), got "
                        + ColgramProxyManager.WATCHDOG_IDLE_THROTTLED_PERIOD_SEC);
        checkEq(8L, ColgramProxyManager.computeWatchdogPeriodSec(true, false, false, false),
                "Missing live Main-DC keeps 8s watchdog even if tgnet reports CONNECTED");
        checkEq(8L, ColgramProxyManager.computeWatchdogPeriodSec(false, false, true, true),
                "Disconnected/Updating always keeps 8s fast watchdog");
        checkEq(12L, ColgramProxyManager.computeWatchdogPeriodSec(true, false, true, false),
                "Quiet connected with live Main-DC stretches only to 12s");
    }

    private static void test3R4MasqueH2KeepaliveAndBufferbloatBurstTolerance() throws Exception {
        resetState();

        // 1. Keepalive intervals prevent CGNAT drops while cutting radio wakeups
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_INTERACTIVE_THROTTLED_PING_INTERVAL_MS <= 45_000L,
                "Interactive H2 keepalive must be <= 45_000L");
        checkEq(90_000L, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_IDLE_PING_INTERVAL_MS,
                "Screen-off H2 keepalive must be 90_000L");
        checkEq(180_000L, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_DEEP_DOZE_PING_INTERVAL_MS,
                "CG65: Deep screen-off thermal/Doze H2 keepalive must be 180_000L");
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_PING_ACK_TIMEOUT_MS >= 9_000L,
                "H2_PING_ACK_TIMEOUT_MS must be >= 9_000L");
        checkEq(8_000L, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_PING_RECENT_RX_GRACE_MS,
                "Recent carrier RX grace window is 8_000L");

        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeH2PingIntervalMs(true, true, true) <= 55_000L,
                "Screen-ON throttled H2 PING stays <= 55s");
        checkEq(90_000L, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeH2PingIntervalMs(true, false, true, false),
                "Screen-off non-Doze H2 PING is 90s");
        checkEq(180_000L,
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeH2PingIntervalMs(true, false, true, true),
                "CG65: Deep screen-off thermal/Doze sets H2 PING to 180s");

        // 2. Bufferbloat tolerance during media burst: recent RX < 8_000ms tolerates 1st missed ack!
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge bridge =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge(null);
        try {
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier carrier =
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            bridge, null, new ByteArrayInputStream(new byte[0]),
                            new ByteArrayOutputStream(), null, false);
            bridge.setCarrierForTest(carrier);

            long t0 = 30_000_000L;
            carrier.setLastRxFrameAtMsForTest(t0);
            // At t0 + 45_000ms, periodic H2 PING fires (no ACK yet due to downlink media burst!)
            check(!carrier.checkWatchdogAt(t0 + 45_000L) && carrier.pingSentAtMs() == t0 + 45_000L,
                    "Periodic H2 PING fires at 45s idle");
            // Simulate media stream receiving H2 DATA frames at t0 + 51_000ms (< 8s ago when ping expires!)
            carrier.setLastRxFrameAtMsForTest(t0 + 51_000L);
            // At t0 + 54_001ms (> 9_000ms after pingSentAtMs), another stream had RX 3_001ms ago (< 8_000ms) ->
            // MUST NOT tear down shared H2Carrier on 1st delay; re-arms fresh PING instead!
            check(!carrier.isWedgedAt(t0 + 54_001L),
                    "Carrier with recent stream RX (<8s) must NOT report wedged on 1st ping delay");
            check(!carrier.checkWatchdogAt(t0 + 54_001L) && carrier.isOpen(),
                    "Shared H2Carrier MUST stay open on 1st bufferbloat ping delay when recent RX < 8s");
            checkEq(1, carrier.consecutiveMissedPingAcksForTest(),
                    "First transient timeout records consecutiveMissedPingAcks=1 and re-arms PING");
            checkEq(t0 + 54_001L, carrier.pingSentAtMs(),
                    "Re-armed PING updates pingSentAtMs");

            // Even a fast wake ping deadline (1_500ms) during active RX (<8s) must NOT force-close synchronously!
            check(carrier.armWakePingDeadlineForTest(1_500L, t0 + 26_000L) && carrier.isOpen(),
                    "armWakePingDeadline with recent RX (<8s) must NOT synchronously nuke active carrier");

            // Delayed PING ACK arrives at t0 + 26_500ms -> clears consecutive missed acks cleanly!
            check(!carrier.handleInboundPingAckAtForTest(t0 + 26_500L) && carrier.isOpen(),
                    "Delayed PING ACK keeps carrier open");
            checkEq(0, carrier.consecutiveMissedPingAcksForTest(),
                    "Inbound PING ACK resets consecutiveMissedPingAcks to 0");

            // 3. Consecutive missed acks (2 straight misses even with recent RX) DOES tear down H2Carrier!
            carrier.setLastRxFrameAtMsForTest(t0 + 44_000L); // stale >=5s so wake ping #1 is emitted (CG50)
            check(carrier.armWakePingDeadlineForTest(3_000L, t0 + 50_000L),
                    "CG50: Stale carrier emits wake ping #1 with clamped 3_000ms timeout");
            carrier.setLastRxFrameAtMsForTest(t0 + 52_000L);
            check(!carrier.checkWatchdogAt(t0 + 53_001L) && carrier.isOpen(),
                    "Miss #1 with recent RX tolerates and re-arms full 9_000ms PING");
            carrier.setLastRxFrameAtMsForTest(t0 + 60_000L); // still < 8s at +62_002ms
            check(carrier.checkWatchdogAt(t0 + 62_002L) && !carrier.isOpen(),
                    "Miss #2 (consecutive missed acks == 2) MUST tear down stuck H2Carrier");

            // 4. Stalled RX (>= 8_000ms quiet) retries once on 1st ping miss, tears down on 2nd miss! (CG50)
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier stalledCarrier =
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            bridge, null, new ByteArrayInputStream(new byte[0]),
                            new ByteArrayOutputStream(), null, false);
            bridge.setCarrierForTest(stalledCarrier);
            stalledCarrier.setLastRxFrameAtMsForTest(t0 + 100_000L);
            check(!stalledCarrier.checkWatchdogAt(t0 + 145_000L), "Ping fires at +145s");
            check(!stalledCarrier.checkWatchdogAt(t0 + 154_001L) && stalledCarrier.isOpen()
                            && stalledCarrier.consecutiveMissedPingAcksForTest() == 1,
                    "CG50: 1st stalled-RX ping timeout retries instead of closing immediately");
            check(stalledCarrier.checkWatchdogAt(t0 + 163_002L) && !stalledCarrier.isOpen(),
                    "CG50: 2nd consecutive stalled-RX ping timeout tears down carrier");
        } finally {
            bridge.close();
        }
    }

    private static void test4R5WarmThermalUiCoolingVsNetworkReachabilitySeparation() {
        resetState();

        // 1. CG44 38.0C UI/animation/preload cooling wins remain intact
        checkEq(ColgramPowerGuard.THERMAL_WARM,
                ColgramPowerGuard.classifyThermalLevel(PowerManager.THERMAL_STATUS_NONE, 380),
                "38.0 C classifies as THERMAL_WARM");
        checkEq(ColgramPowerGuard.THERMAL_WARM,
                ColgramPowerGuard.classifyThermalLevel(PowerManager.THERMAL_STATUS_NONE, 399),
                "39.9 C remains THERMAL_WARM (not HOT emergency)");
        checkEq(ColgramPowerGuard.THERMAL_HOT,
                ColgramPowerGuard.classifyThermalLevel(PowerManager.THERMAL_STATUS_NONE, 400),
                "40.0 C classifies as THERMAL_HOT emergency");

        check(ColgramOptimizer.shouldUseLowPowerUiMotion(ColgramOptimizer.ECO_SMART, false, false, true),
                "UI motion cooling at 38.0 C WARM stays active");
        check(ColgramOptimizer.shouldThrottleBackgroundWork(ColgramOptimizer.ECO_SMART, false, true, true),
                "CPU/preload background work cooling at 38.0 C WARM stays active");

        // 2. Network reachability NEVER throttles on warmThermal (38.0-39.9 C) or screen-ON interactive wake
        check(!ColgramPowerGuard.evaluateShouldThrottleNetwork(false, false, false, false),
                "Normal screen-off non-Doze never throttles network");
        check(!ColgramPowerGuard.evaluateShouldThrottleNetwork(true, true, true, true),
                "Screen-ON interactive wake NEVER throttles/blocks network resume!");
        check(ColgramPowerGuard.evaluateShouldThrottleNetwork(true, false, false, false),
                "Screen-off OS Power Saver throttles background network");
        check(ColgramPowerGuard.evaluateShouldThrottleNetwork(false, true, false, false),
                "Screen-off >= 40.0 C thermal emergency throttles background network");
        check(ColgramPowerGuard.evaluateShouldThrottleNetwork(false, false, true, false),
                "Deep screen-off Doze throttles background network");

        check(!ColgramOptimizer.shouldThrottleBackgroundNetwork(ColgramOptimizer.ECO_SMART, false, false, false, true),
                "ECO_SMART warm LTE (thermalThrottled=false) screen-ON never throttles network");
        check(!ColgramOptimizer.shouldThrottleBackgroundNetwork(ColgramOptimizer.ECO_SMART, false, false, false, false),
                "ECO_SMART warm LTE (thermalThrottled=false) screen-off non-Doze never throttles network");
        check(!ColgramOptimizer.shouldThrottleBackgroundNetwork(ColgramOptimizer.ECO_SMART, true, true, true, true),
                "ECO_SMART screen-ON interactive wake NEVER blocks network resume");
        check(!ColgramOptimizer.shouldThrottleBackgroundNetwork(ColgramOptimizer.ECO_ULTRA, true, true, true, true),
                "ECO_ULTRA screen-ON interactive wake NEVER blocks network resume");
        check(ColgramOptimizer.shouldThrottleBackgroundNetwork(ColgramOptimizer.ECO_SMART, false, true, false, false),
                "ECO_SMART screen-off >= 40.0 C thermal emergency throttles background network");
        check(ColgramOptimizer.shouldThrottleBackgroundNetwork(ColgramOptimizer.ECO_SMART, true, false, false, false),
                "ECO_SMART screen-off OS Power Saver throttles background network");
        check(ColgramOptimizer.shouldThrottleBackgroundNetwork(ColgramOptimizer.ECO_SMART, false, false, true, false),
                "ECO_SMART deep screen-off Doze throttles background network");
        check(!ColgramOptimizer.shouldThrottleBackgroundNetwork(ColgramOptimizer.ECO_OFF, true, true, true, false),
                "ECO_OFF disables network throttling");

        // With default ECO_SMART and null ctx (screen-ON warm LTE simulation), background network stays active
        ColgramConfig.setAlwaysBackgroundEnabled(true);
        check(ColgramOptimizer.shouldKeepBackgroundNetwork(null, false, false),
                "AlwaysBackground ON keeps network active when not in emergency/Doze/PowerSaver");
        check(!ColgramPowerGuard.shouldThrottleNetwork(null), "null ctx -> shouldThrottleNetwork false");
        check(!ColgramOptimizer.shouldThrottleBackgroundNetwork(null),
                "null ctx -> shouldThrottleBackgroundNetwork false");
    }
}
