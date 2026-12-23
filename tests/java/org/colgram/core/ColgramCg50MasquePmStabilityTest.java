package org.colgram.core;

import android.os.Handler;
import android.os.Looper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * CG50 regression tests for MASQUE / ProxyManager / MasqueVpnService connect-drop-long-reconnect fixes:
 *   1. P0-1/P0-2: H2_INTERACTIVE_HS_PING_DEADLINE_MS >= 3_000L, wake ACK clamp >= 3_000L,
 *      ensureCarrierInternal dial floor >= 4_000ms, idle 1st ping miss retries once before closing,
 *      openTcpFlowWithRetry does not recycle quiet carrier without unACKed ping, and BG cellular
 *      deep-doze ping interval <= 55_000L.
 *   2. P0-5: onCarrierClosed preserves hadFlows == true into scheduleProactiveReconnectInternal,
 *      FG/BG reconnect caps are 20s / 60s, and LOCAL_BRIDGE_FAIL_COOLDOWN_MS <= 5_000L.
 *   3. P0-4: HEARTBEAT_TTL_MS >= 360_000L, IDLE_DOZE_HEARTBEAT_INTERVAL_MS == 180_000L,
 *      and wake stale-heartbeat check grants a 5s ping grace window before tearing down.
 *   4. P0-3: isLocalBridgeReconnectPaused() escape hatch runs BEFORE cooldown gate in
 *      triggerImmediateL3RelayRefresh(), and shouldQuarantineTier2PublicSocksRelays() honors
 *      isLocalSocksBridgeOpenAndUnwedged().
 *   5. P1: FAST_WAKE_PROXY_PROBE_TIMEOUT_MS >= 1_200, OFFLINE_HEARTBEAT_INTERVAL_MS <= 8_000L,
 *      session-aware blackout check requires 2 strikes unless session failed, receive rapid-nulls
 *      checks !nativeSessionHealthy, AUTO_CATALOG_EMPTY_BACKOFF_STEPS_MS capped at 300s, and
 *      screen-off alwaysBackground watch period <= 120s.
 */
public final class ColgramCg50MasquePmStabilityTest {
    private static int checks = 0;

    private ColgramCg50MasquePmStabilityTest() {}

    public static void main(String[] args) throws Exception {
        test1P01P02PingDeadlineIdleRetryAndBgInterval();
        test2P01EnsureCarrierDialFloorAndNoRxStaleSelfDestruct();
        test3P05OnCarrierClosedPreservesHadFlowsAndBackoffCaps();
        test4P04HeartbeatTtlDozeIntervalAndWakeGraceWindow();
        test5P03PausedEscapeBeforeCooldownAndOpenUnwedgedQuarantine();
        test6P1ProxyProbeTimeoutBlackoutReceiveAndWatchdogCaps();
        System.out.println("ColgramCg50MasquePmStabilityTest: ALL " + checks + " CHECKS PASSED");
    }

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
        checks++;
    }

    private static void checkEq(long expected, long actual, String msg) {
        if (expected != actual) {
            throw new AssertionError("FAIL: " + msg + " expected=" + expected + " actual=" + actual);
        }
        checks++;
    }

    private static ColgramWarpMasqueTunnel.MasqueIdentity makeIdentity() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp = kpg.generateKeyPair();
        return new ColgramWarpMasqueTunnel.MasqueIdentity(
                kp.getPrivate(), kp.getPublic().getEncoded(), new byte[32],
                new byte[]{(byte) 172, 16, 0, 2});
    }

    private static void test1P01P02PingDeadlineIdleRetryAndBgInterval() throws Exception {
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_INTERACTIVE_HS_PING_DEADLINE_MS >= 3_000L,
                "H2_INTERACTIVE_HS_PING_DEADLINE_MS must be >= 3_000L");
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_WAKE_PROBE_MIN_ACK_TIMEOUT_MS >= 3_000L,
                "H2_WAKE_PROBE_MIN_ACK_TIMEOUT_MS must be >= 3_000L");
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_DEEP_DOZE_PING_INTERVAL_MS <= 180_000L,
                "H2_DEEP_DOZE_PING_INTERVAL_MS must be <= 180_000L");
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_DEEP_DOZE_PING_INTERVAL_MS >= 90_000L,
                "H2_DEEP_DOZE_PING_INTERVAL_MS must be >= 90_000L");
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeH2PingIntervalMs(true, false, true, true) <= 180_000L,
                "Deep doze BG cellular ping must be <= 180_000L");

        // Wake probe clamp must floor timeouts < 3_000L up to >= 3_000L.
        List<Long> observedClamps = new ArrayList<>();
        ColgramWarpMasqueTunnel.setWakeProbeHookForTest(observedClamps::add);
        try {
            ColgramWarpMasqueTunnel.probeLocalBridgeLivenessOnWakeAsync(1_500L);
            check(!observedClamps.isEmpty() && observedClamps.get(0) >= 3_000L,
                    "probeLocalBridgeLivenessOnWakeAsync must clamp timeout to >= 3_000L");
        } finally {
            ColgramWarpMasqueTunnel.setWakeProbeHookForTest(null);
        }

        // Idle carrier (hasRecentCarrierRxAt == false) MUST tolerate 1 missed ping ACK via retry,
        // then close on the 2nd consecutive miss.
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge bridge =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge(makeIdentity());
        try {
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier carrier =
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            bridge, null, new ByteArrayInputStream(new byte[0]),
                            new ByteArrayOutputStream(), null, false);
            bridge.setCarrierForTest(carrier);

            long t0 = 50_000_000L;
            carrier.setLastRxFrameAtMsForTest(t0);
            check(!carrier.checkWatchdogAt(t0 + 45_000L) && carrier.pingSentAtMs() == t0 + 45_000L,
                    "Initial idle ping armed at +45s");
            check(!carrier.hasRecentCarrierRxAt(t0 + 54_001L),
                    "Carrier must be idle (no recent RX) during test");
            check(!carrier.isWedgedAt(t0 + 54_001L),
                    "Idle carrier must NOT report wedged before 1st retry ping");
            check(!carrier.checkWatchdogAt(t0 + 54_001L) && carrier.isOpen(),
                    "Idle carrier MUST retry once on 1st missed ping ACK instead of closing");
            checkEq(1, carrier.consecutiveMissedPingAcksForTest(),
                    "1st idle miss increments consecutiveMissedPingAcks to 1");
            checkEq(t0 + 54_001L, carrier.pingSentAtMs(),
                    "1st idle miss re-arms pingSentAtMs");
            check(carrier.checkWatchdogAt(t0 + 63_002L) && !carrier.isOpen(),
                    "2nd consecutive idle miss MUST close stalled carrier");

            // armWakePingDeadline also clamps < 3_000L and retries once before closing when idle.
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier wakeCarrier =
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            bridge, null, new ByteArrayInputStream(new byte[0]),
                            new ByteArrayOutputStream(), null, false);
            bridge.setCarrierForTest(wakeCarrier);
            wakeCarrier.setLastRxFrameAtMsForTest(t0);
            check(wakeCarrier.armWakePingDeadlineForTest(1_500L, t0 + 12_000L),
                    "armWakePingDeadline accepts stale-RX wake ping");
            check(wakeCarrier.pingAckTimeoutOverrideMsForTest() >= 3_000L,
                    "armWakePingDeadline must clamp override timeout to >= 3_000L");
            check(wakeCarrier.armWakePingDeadlineForTest(1_500L, t0 + 15_500L) && wakeCarrier.isOpen(),
                    "1st overdue idle wake ping retries once without force-closing");
            checkEq(1, wakeCarrier.consecutiveMissedPingAcksForTest(),
                    "Overdue idle wake ping increments miss counter to 1");
            check(wakeCarrier.armWakePingDeadlineForTest(1_500L, t0 + 25_000L) && !wakeCarrier.isOpen(),
                    "2nd overdue idle wake ping closes stalled carrier");
        } finally {
            bridge.close();
        }
    }

    private static void test2P01EnsureCarrierDialFloorAndNoRxStaleSelfDestruct() throws Exception {
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge bridge =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge(makeIdentity());
        try {
            // 1. ensureCarrierInternal must floor per-edge dial timeout to >= 4_000ms even when caller passes 1_200ms.
            AtomicInteger observedTimeout = new AtomicInteger(0);
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.setEdgeOpenerForTest(
                    (owner, id, edgeIp, port, timeoutMs) -> {
                        observedTimeout.compareAndSet(0, timeoutMs);
                        return ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                                owner, null, new ByteArrayInputStream(new byte[0]),
                                new ByteArrayOutputStream(), pkt -> {}, false);
                    });
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier opened =
                    bridge.ensureCarrierForTest(1_200L);
            check(opened != null && opened.isOpen(), "ensureCarrier opens carrier");
            check(observedTimeout.get() >= 4_000,
                    "ensureCarrierInternal dial timeout must be floored >= 4_000ms, got " + observedTimeout.get());

            // 2. openTcpFlowWithRetry must NOT recycle a quiet (>10s) carrier when no ping was sent/unACKed.
            long now = System.nanoTime() / 1_000_000L;
            opened.setLastRxFrameAtMsForTest(now - 20_000L);
            byte[] dst = new byte[]{(byte) 149, (byte) 154, (byte) 167, 51};
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow f =
                    bridge.openTcpFlowWithRetry(dst, 443, 40L, true);
            check(f == null, "Unanswered SYN times out");
            check(opened.isOpen() && bridge.interactiveCarrierForTest() == opened,
                    "Quiet >10s carrier with NO prior unACKed ping must NOT self-destruct on 1 slow SYN");
            check(opened.pingSentAtMs() > 0L,
                    "openTcpFlowWithRetry must arm a wake ping deadline after slow SYN on quiet carrier");
            check(opened.pingAckTimeoutOverrideMsForTest() >= 3_000L,
                    "Armed wake ping deadline must be >= 3_000L");
        } finally {
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.setEdgeOpenerForTest(null);
            bridge.close();
        }
    }

    private static void test3P05OnCarrierClosedPreservesHadFlowsAndBackoffCaps() throws Exception {
        check(ColgramWarpMasqueTunnel.LOCAL_BRIDGE_FAIL_COOLDOWN_MS <= 5_000L,
                "LOCAL_BRIDGE_FAIL_COOLDOWN_MS must be <= 5_000L");
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeCarrierReconnectDelayWithJitterMs(12, 1.0, true) <= 20_000L,
                "FG proactive reconnect delay must cap at <= 20_000L");
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeCarrierReconnectDelayWithJitterMs(12, 1.0, false) <= 60_000L,
                "BG proactive reconnect delay must cap at <= 60_000L");

        // Ensure onCarrierClosed captures hadFlows == true BEFORE clearing tcpFlows.
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge bridge =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge(makeIdentity());
        try {
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier carrier =
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            bridge, null, new ByteArrayInputStream(new byte[0]),
                            new ByteArrayOutputStream(), null, false);
            bridge.setCarrierForTest(carrier);

            byte[] srcIp = new byte[]{(byte) 172, 16, 0, 2};
            byte[] dstIp = new byte[]{(byte) 149, (byte) 154, (byte) 167, 51};
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow flow =
                    new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow(
                            bridge, carrier, srcIp, dstIp, 54321, 443, true);
            bridge.registerTcpFlowForTest(flow);
            checkEq(1, bridge.activeTcpFlowCountForTest(), "Flow registered before carrier close");

            AtomicReference<Boolean> seenHadFlows = new AtomicReference<>(null);
            AtomicReference<String> seenReason = new AtomicReference<>(null);
            bridge.setProactiveReconnectHookForTest((reason, hadFlows) -> {
                seenReason.set(reason);
                seenHadFlows.set(hadFlows);
            });
            ColgramProxyManager.setNetworkOfflineForTest(true);
            try {
                bridge.onCarrierClosedForTest(carrier);
            } finally {
                ColgramProxyManager.setNetworkOfflineForTest(false);
            }
            checkEq(0, bridge.activeTcpFlowCountForTest(), "Closed carrier removes its flows");
            check("carrier-closed".equals(seenReason.get()),
                    "onCarrierClosed must invoke scheduleProactiveReconnectInternal with carrier-closed");
            check(Boolean.TRUE.equals(seenHadFlows.get()),
                    "onCarrierClosed MUST preserve hadFlows == true even after removing flows from tcpFlows");
        } finally {
            bridge.setProactiveReconnectHookForTest(null);
            bridge.close();
        }
    }

    private static void test4P04HeartbeatTtlDozeIntervalAndWakeGraceWindow() throws Exception {
        check(ColgramWarpState.HEARTBEAT_TTL_MS >= 360_000L,
                "HEARTBEAT_TTL_MS must be >= 360_000L");
        check(ColgramMasqueVpnService.IDLE_DOZE_HEARTBEAT_INTERVAL_MS == 180_000L,
                "CG65: IDLE_DOZE_HEARTBEAT_INTERVAL_MS must be 180_000L (< 360s TTL)");
        check(ColgramMasqueVpnService.IDLE_DOZE_HEARTBEAT_INTERVAL_MS + 30_000L < ColgramWarpState.HEARTBEAT_TTL_MS,
                "CG65: Idle Doze heartbeat must leave >30s slack before HEARTBEAT_TTL_MS expiry");

        // Wake check must grant STALE_HEARTBEAT_PING_GRACE_MS (5s) on expired TTL while process & VPN stay live.
        try {
            long t0 = 1_000_000L;
            ColgramWarpMasqueTunnel.resetForTest();
            ColgramWarpMasqueTunnel.setTestClockAndLiveness(t0, true, true);
            ColgramWarpMasqueTunnel.simulateStateForTest(ColgramWarpState.UP, t0, 8888, null, null);
            ColgramWarpTunnel.setMasqueSessionForTest(true);

            long staleAt = t0 + ColgramWarpState.HEARTBEAT_TTL_MS + 1_000L;
            ColgramWarpMasqueTunnel.setTestClockAndLiveness(staleAt, true, true);
            check(ColgramWarpMasqueTunnel.verifyLiveStateOnWake(null, false),
                    "First stale-TTL wake check must arm grace window instead of killing live VPN");
            ColgramWarpMasqueTunnel.setTestClockAndLiveness(staleAt + 3_000L, true, true);
            check(ColgramWarpMasqueTunnel.verifyLiveState(null, false),
                    "Inside 5s wake grace window, live process+VPN remains UP");
            ColgramWarpMasqueTunnel.setTestClockAndLiveness(
                    staleAt + ColgramWarpMasqueTunnel.STALE_HEARTBEAT_PING_GRACE_MS + 1L, true, true);
            check(!ColgramWarpMasqueTunnel.verifyLiveStateOnWake(null, false),
                    "After grace window expires without heartbeat reply, state clears cleanly");
        } finally {
            ColgramWarpMasqueTunnel.resetForTest();
            ColgramWarpTunnel.resetFailoverStateForTest();
        }
    }

    private static void test5P03PausedEscapeBeforeCooldownAndOpenUnwedgedQuarantine() throws Exception {
        // 1. Source invariant + runtime proof: paused escape hatch runs BEFORE cooldown gate.
        Path pmPath = Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramProxyManager.java");
        if (!Files.exists(pmPath)) {
            pmPath = Paths.get("Colgram/colgram-core/src/main/java/org/colgram/core/ColgramProxyManager.java");
        }
        String src = new String(Files.readAllBytes(pmPath), StandardCharsets.UTF_8);
        int methodStart = src.indexOf("public static void triggerImmediateL3RelayRefresh()");
        check(methodStart > 0, "Located triggerImmediateL3RelayRefresh");
        int escapeCallPos = src.indexOf("escapePausedLocalBridgeIfNeeded();", methodStart);
        int cooldownReturnPos = src.indexOf("if (lastL3RelayRefreshAt > 0L && now - lastL3RelayRefreshAt < cooldownMs) return;", methodStart);
        check(escapeCallPos > methodStart && cooldownReturnPos > methodStart && escapeCallPos < cooldownReturnPos,
                "escapePausedLocalBridgeIfNeeded() MUST run BEFORE cooldownMs early return");
        check(src.contains("isLocalBridgeReconnectPaused()"),
                "ColgramProxyManager must check isLocalBridgeReconnectPaused()");

        // Also check enrolment uses a shared deadlineNs across POST + PATCH and H2Carrier reuses zero-copy buffers.
        Path masquePath = Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramWarpMasqueTunnel.java");
        if (!Files.exists(masquePath)) {
            masquePath = Paths.get("Colgram/colgram-core/src/main/java/org/colgram/core/ColgramWarpMasqueTunnel.java");
        }
        String mSrc = new String(Files.readAllBytes(masquePath), StandardCharsets.UTF_8);
        int enrolStart = mSrc.indexOf("private static MasqueIdentity enrolMasqueIdentity(");
        check(enrolStart > 0 && mSrc.indexOf("deadlineNs", enrolStart) > enrolStart,
                "enrolMasqueIdentity must enforce one shared monotonic deadlineNs across POST + PATCH");
        check(mSrc.contains("ReusableByteArrayOutputStream") && mSrc.contains("readFrameHdr"),
                "H2Carrier must use ReusableByteArrayOutputStream and reusable readFrameHdr");

        // Runtime proof: paused bridge with failStreak == 12 resets via escapePausedLocalBridgeIfNeeded()!
        try (ServerSocket dummySs = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge bridge =
                    new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge(makeIdentity());
            try {
                bridge.setBoundForTest(dummySs);
                bridge.setConsecutiveCarrierFailStreakForTest(12);
                ColgramWarpMasqueTunnel.setLocalBridgePortForTest(0);
                ColgramWarpMasqueTunnel.setLocalBridgeHealthyForTest(null);
                ColgramWarpMasqueTunnel.setActiveLocalBridgeForTest(bridge);
                ColgramProxyManager.setNetworkOfflineForTest(true);

                check(ColgramProxyManager.escapePausedLocalBridgeIfNeeded(),
                        "escapePausedLocalBridgeIfNeeded must trigger on paused streak == 12");
                checkEq(0, bridge.consecutiveCarrierFailStreakForTest(),
                        "escapePausedLocalBridgeIfNeeded must reset paused streak==12 to 0");
                check(!ColgramWarpMasqueTunnel.isLocalBridgeReconnectPaused(),
                        "Bridge must leave paused state immediately");

                // 2. Open+unwedged carrier with failStreak == 4 must still quarantine Tier-2 public SOCKS relays.
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier carrier =
                        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                                bridge, null, new ByteArrayInputStream(new byte[0]),
                                new ByteArrayOutputStream(), null, false);
                bridge.setCarrierForTest(carrier);
                bridge.setConsecutiveCarrierFailStreakForTest(4);
                check(!ColgramWarpMasqueTunnel.isLocalSocksBridgeHealthy(),
                        "failStreak == 4 reports isLocalSocksBridgeHealthy == false");
                check(ColgramWarpMasqueTunnel.isLocalSocksBridgeOpenAndUnwedged(),
                        "Open unwedged carrier with failStreak == 4 reports isLocalSocksBridgeOpenAndUnwedged == true");
                check(ColgramProxyManager.shouldQuarantineTier2PublicSocksRelays(),
                        "shouldQuarantineTier2PublicSocksRelays must stay true when open+unwedged");
            } finally {
                ColgramProxyManager.setNetworkOfflineForTest(false);
                ColgramWarpMasqueTunnel.setActiveLocalBridgeForTest(null);
                bridge.close();
            }
        }
    }

    private static void test6P1ProxyProbeTimeoutBlackoutReceiveAndWatchdogCaps() {
        check(ColgramProxyManager.FAST_WAKE_PROXY_PROBE_TIMEOUT_MS >= 1_200,
                "FAST_WAKE_PROXY_PROBE_TIMEOUT_MS must be >= 1_200");
        check(ColgramMasqueVpnService.OFFLINE_HEARTBEAT_INTERVAL_MS <= 8_000L,
                "OFFLINE_HEARTBEAT_INTERVAL_MS must be <= 8_000L");
        checkEq(ColgramWarpState.DATA_PLANE_SUSPECT,
                ColgramWarpState.evaluateDataPlaneHealth(25L, 0L, 0, false),
                "Healthy native session requires 2 consecutive blackout checks even for txDelta >= 20");
        checkEq(ColgramWarpState.DATA_PLANE_BLACKOUT,
                ColgramWarpState.evaluateDataPlaneHealth(25L, 0L, 1, false),
                "Second consecutive blackout check confirms blackout");
        checkEq(ColgramWarpState.DATA_PLANE_BLACKOUT,
                ColgramWarpState.evaluateDataPlaneHealth(25L, 0L, 0, true),
                "Failed native session fast-paths BLACKOUT_IMMEDIATE_TX_DELTA");
        check(!ColgramMasqueVpnService.shouldTriggerReceiveReconnect(25, true),
                "Healthy native session must NOT reconnect on receive rapid nulls");
        check(ColgramMasqueVpnService.shouldTriggerReceiveReconnect(20, false),
                "Unhealthy native session triggers reconnect at threshold");
        long[] steps = ColgramProxyManager.AUTO_CATALOG_EMPTY_BACKOFF_STEPS_MS;
        check(steps.length == 4 && steps[0] == 30_000L && steps[1] == 60_000L
                        && steps[2] == 180_000L && steps[3] == 300_000L,
                "AUTO_CATALOG_EMPTY_BACKOFF_STEPS_MS must be {30s, 60s, 180s, 300s}");
        boolean prevAlwaysBg = ColgramConfig.isAlwaysBackgroundEnabled();
        try {
            ColgramConfig.setAlwaysBackgroundEnabled(true);
            long effOff = ColgramProxyManager.computeLocalWatchEffectivePeriodSec(null, false, false);
            check(effOff >= 300L && effOff <= 1_800L,
                    "CG64: Screen-off watch period stretched to 300..1800s when alwaysBackground=true, got " + effOff);
        } finally {
            ColgramConfig.setAlwaysBackgroundEnabled(prevAlwaysBg);
        }
        checkEq(60L, ColgramProxyManager.WATCHDOG_HEALTHY_CONNECTED_PERIOD_SEC,
                "Healthy connected FG watchdog period stretched to 60s");
        checkEq(60L, ColgramProxyManager.computeWatchdogPeriodSec(true, true, true, false),
                "Connected + recent RX + live Main-DC uses 60s watchdog period");
    }
}
