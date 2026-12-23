package org.colgram.core;

import org.colgram.core.net.MasqueH2Carrier;
import org.colgram.core.net.MasqueH2Engine;
import org.colgram.core.net.MasqueTlsDialer;

import java.io.ByteArrayOutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class ColgramCg645BeelineTest {
    private static int checks;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("ColgramCg645BeelineTest failed [" + checks + "]: " + msg);
        }
        checks++;
    }

    private static void checkEq(long expected, long actual, String msg) {
        if (expected != actual) {
            throw new AssertionError("ColgramCg645BeelineTest failed [" + checks + "]: "
                    + msg + " expected=" + expected + " actual=" + actual);
        }
        checks++;
    }

    private static void checkEqStr(String expected, String actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("ColgramCg645BeelineTest failed [" + checks + "]: "
                    + msg + " expected=" + expected + " actual=" + actual);
        }
        checks++;
    }

    public static void main(String[] args) throws Exception {
        testMasqueBgSingleLegRotationAndPhase2Avoid();
        testMasquePersistentDialFailuresAndHealthVerification();
        testProxyManagerCg645FallbackPoliciesAndContracts();
        testCg647ConnectingStallStickyPinAndTelemetry();
        System.out.println("ColgramCg645BeelineTest: " + checks + " checks PASS");
    }

    private static void testMasqueBgSingleLegRotationAndPhase2Avoid() throws Exception {
        MasqueH2Engine.resetStateForTest();
        Class<?> legCls = Class.forName("org.colgram.core.net.MasqueH2Engine$DialLeg");
        Constructor<?> legCtor = legCls.getDeclaredConstructor(
                String.class, int.class, MasqueTlsDialer.TlsMode.class, long.class, boolean.class);
        legCtor.setAccessible(true);
        Field edgeF = legCls.getDeclaredField("edge");
        Field modeF = legCls.getDeclaredField("mode");
        edgeF.setAccessible(true);
        modeF.setAccessible(true);

        Method selectBgM = MasqueH2Engine.class.getDeclaredMethod(
                "selectBgSingleLeg", List.class, int.class, legCls);
        selectBgM.setAccessible(true);

        Object legA = legCtor.newInstance("2606:4700:103::1", 443, MasqueTlsDialer.TlsMode.RECORD_SPLIT, 0L, true);
        Object legADup = legCtor.newInstance("2606:4700:103::1", 443, MasqueTlsDialer.TlsMode.RECORD_SPLIT, 100L, true);
        Object legB = legCtor.newInstance("162.159.198.2", 443, MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT, 0L, false);
        Object legC = legCtor.newInstance("162.159.198.3", 443, MasqueTlsDialer.TlsMode.RECORD_SPLIT, 0L, false);
        List<Object> legs = Arrays.asList(legA, legADup, legB, legC);

        Set<String> seenPairs = new HashSet<>();
        for (int step = 0; step <= 4; step++) {
            @SuppressWarnings("unchecked")
            List<Object> picked = (List<Object>) selectBgM.invoke(null, legs, step, null);
            checkEq(1L, picked.size(), "BG step " + step + " must select exactly 1 leg");
            Object leg = picked.get(0);
            seenPairs.add(edgeF.get(leg) + "|" + modeF.get(leg));
        }
        checkEq(3L, seenPairs.size(), "BG steps 0..4 must rotate across all 3 distinct (edge, mode) pairs");

        // Phase 2 avoid must skip Phase 1 edge when another edge exists.
        @SuppressWarnings("unchecked")
        List<Object> avoidA = (List<Object>) selectBgM.invoke(null, legs, 0, legA);
        checkEq(1L, avoidA.size(), "Phase 2 BG avoid must select 1 leg");
        check(!"2606:4700:103::1".equals(edgeF.get(avoidA.get(0))),
                "Phase 2 BG avoid must pick a different edge than Phase 1");

        // Single-edge multi-mode avoid must fall back to a distinct TLS mode.
        Object legAMode2 = legCtor.newInstance("2606:4700:103::1", 443, MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT, 0L, true);
        @SuppressWarnings("unchecked")
        List<Object> avoidMode = (List<Object>) selectBgM.invoke(null, Arrays.asList(legA, legAMode2), 0, legA);
        checkEq(1L, avoidMode.size(), "Single-edge Phase 2 avoid must select 1 leg");
        check(modeF.get(avoidMode.get(0)) == MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT,
                "Single-edge Phase 2 avoid must rotate to a distinct TLS mode");

        // selectEffectivePhase1Legs returns 1 leg in BG and uses bgDialRotationStep().
        Method phase1M = MasqueH2Engine.class.getDeclaredMethod(
                "selectEffectivePhase1Legs", int.class, boolean.class, String[].class, String.class, int.class);
        phase1M.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<Object> bgPhase1 = (List<Object>) phase1M.invoke(
                MasqueH2Engine.getInstance(), 0, true, new String[]{"162.159.198.2", "162.159.198.3"}, null, 443);
        checkEq(1L, bgPhase1.size(), "selectEffectivePhase1Legs must cap BG concurrency to 1 leg");
    }

    private static void testMasquePersistentDialFailuresAndHealthVerification() throws Exception {
        MasqueH2Engine.resetStateForTest();
        MasqueH2Engine eng = MasqueH2Engine.getInstance();
        Field dialFailsF = MasqueH2Engine.class.getDeclaredField("consecutiveDialFailures");
        Field unreachF = MasqueH2Engine.class.getDeclaredField("unreachableSinceMs");
        dialFailsF.setAccessible(true);
        unreachF.setAccessible(true);
        AtomicInteger dialFails = (AtomicInteger) dialFailsF.get(eng);
        AtomicLong unreachSince = (AtomicLong) unreachF.get(eng);

        check(!MasqueH2Engine.isPersistentFailure(), "Fresh engine is not persistentFailure");
        check(!MasqueH2Engine.isSlot0HealthVerified(), "Fresh engine slot0HealthVerified=false");
        checkEq(0L, MasqueH2Engine.getUnreachableSinceMs(), "Fresh engine unreachableSinceMs=0");

        dialFails.set(1);
        check(!MasqueH2Engine.isPersistentFailure(), "1 dial failure is below persistent threshold (2)");
        dialFails.set(2);
        Class<?> codecCls = Class.forName("org.colgram.core.net.MasqueTcpFlow$NetPacketCodec");
        Method monoNowM = codecCls.getDeclaredMethod("nowMs");
        monoNowM.setAccessible(true);
        long now = (Long) monoNowM.invoke(null);
        // MasqueTcpFlow.NetPacketCodec.nowMs() starts at ~1000L on a fresh JVM process.
        unreachSince.set(Math.max(1L, now - 500L));
        check(MasqueH2Engine.isPersistentFailure(), "2 dial failures must trip isPersistentFailure()");
        check(MasqueH2Engine.getUnreachableDurationMs() >= 450L, "getUnreachableDurationMs reflects latched timestamp");

        // PING-only open carrier (0 payload RX, brand new) MUST NOT clear failure counters or verify health.
        Field payloadRxF = MasqueH2Carrier.class.getDeclaredField("payloadRxBytes");
        payloadRxF.setAccessible(true);
        MasqueH2Carrier.PacketHandler noopHandler = new MasqueH2Carrier.PacketHandler() {
            @Override
            public void onInboundIpPacket(MasqueH2Carrier c, byte[] pkt, int off, int len) {}

            @Override
            public void onCarrierClosed(MasqueH2Carrier c, String reason) {}
        };
        try (PipedOutputStream peerOut1 = new PipedOutputStream();
             PipedInputStream in1 = new PipedInputStream(peerOut1, 4096);
             PipedOutputStream peerOut2 = new PipedOutputStream();
             PipedInputStream in2 = new PipedInputStream(peerOut2, 4096)) {
            MasqueH2Carrier pingOnly = MasqueH2Carrier.openStreamsForTest(
                    in1, new ByteArrayOutputStream(), noopHandler, false, 0L);
            MasqueH2Carrier healthy = MasqueH2Carrier.openStreamsForTest(
                    in2, new ByteArrayOutputStream(), noopHandler, false, 0L);
            try {
                MasqueH2Engine.injectCarrierForTest(0, pingOnly);
                check(!MasqueH2Engine.isSlot0HealthVerified(), "PING-only carrier must NOT verify slot0 health");
                checkEq(2L, MasqueH2Engine.getConsecutiveDialFailures(), "PING-only carrier must NOT reset consecutiveDialFailures");
                check(MasqueH2Engine.getUnreachableSinceMs() > 0L, "PING-only carrier must NOT clear unreachableSinceMs");

                // Sustained >= 64 KB payload RX (>=15s old) verifies health and clears failure counters.
                Field openedAtF = MasqueH2Carrier.class.getDeclaredField("openedAtMs");
                openedAtF.setAccessible(true);
                openedAtF.setLong(healthy, healthy.getOpenedAtMs() - 20_000L);
                ((AtomicLong) payloadRxF.get(healthy)).set(65_536L);
                MasqueH2Engine.injectCarrierForTest(0, healthy);
                check(MasqueH2Engine.isSlot0HealthVerified(), "Sustained >=64KB carrier verifies slot0 health");
                checkEq(0L, MasqueH2Engine.getConsecutiveDialFailures(), "Sustained >=64KB resets consecutiveDialFailures");
                checkEq(0L, MasqueH2Engine.getUnreachableSinceMs(), "Sustained >=64KB clears unreachableSinceMs");
                check(!MasqueH2Engine.isPersistentFailure(), "Sustained >=64KB clears isPersistentFailure()");
            } finally {
                pingOnly.close("test");
                healthy.close("test");
            }
        }

        // External-VPN suspend clears unreachable timer and dial failure counter.
        dialFails.set(3);
        unreachSince.set(now - 20_000L);
        MasqueH2Engine.setSuspendedForExternalVpn(true);
        checkEq(0L, MasqueH2Engine.getUnreachableSinceMs(), "External-VPN suspend clears unreachableSinceMs");
        checkEq(0L, MasqueH2Engine.getConsecutiveDialFailures(), "External-VPN suspend clears consecutiveDialFailures");
        MasqueH2Engine.setSuspendedForExternalVpn(false);

        // Offline transition also clears unreachable state.
        dialFails.set(3);
        unreachSince.set(now - 20_000L);
        MasqueH2Engine.onNetworkChanged(false, false, false);
        checkEq(0L, MasqueH2Engine.getUnreachableSinceMs(), "Offline transition clears unreachableSinceMs");
        checkEq(0L, MasqueH2Engine.getConsecutiveDialFailures(), "Offline transition clears consecutiveDialFailures");
    }

    private static void testProxyManagerCg645FallbackPoliciesAndContracts() throws Exception {
        // isV2FallbackEligibleTgState: 1 (CONNECTING), 4 (CONNECTING_TO_PROXY), 5 (UPDATING)
        check(ColgramProxyManager.isV2FallbackEligibleTgState(1), "CONNECTING (1) eligible for V2->V1 fallback");
        check(ColgramProxyManager.isV2FallbackEligibleTgState(4), "CONNECTING_TO_PROXY (4) eligible for V2->V1 fallback");
        check(ColgramProxyManager.isV2FallbackEligibleTgState(5), "UPDATING (5) eligible for V2->V1 fallback");
        check(!ColgramProxyManager.isV2FallbackEligibleTgState(2), "WAITING_FOR_NETWORK (2) not eligible");
        check(!ColgramProxyManager.isV2FallbackEligibleTgState(3), "CONNECTED (3) not eligible");
        check(!ColgramProxyManager.isV2FallbackEligibleTgState(-1), "Unknown (-1) not eligible");

        // shouldResetV2StallOnConnected requires BOTH recent Main-DC RX AND slot0HealthVerified.
        check(!ColgramProxyManager.shouldResetV2StallOnConnected(false, false), "Neither -> do not reset");
        check(!ColgramProxyManager.shouldResetV2StallOnConnected(true, false), "RX without verified slot0 -> do not reset");
        check(!ColgramProxyManager.shouldResetV2StallOnConnected(false, true), "Verified slot0 without RX -> do not reset");
        check(ColgramProxyManager.shouldResetV2StallOnConnected(true, true), "Both RX and verified slot0 -> reset");

        // evaluateV2PersistentFailureFallbackReason
        checkEqStr(null,
                ColgramProxyManager.evaluateV2PersistentFailureFallbackReason(3, true, true, true, 60_000L, 60_000L, 2),
                "CONNECTED never falls back");
        checkEqStr(null,
                ColgramProxyManager.evaluateV2PersistentFailureFallbackReason(4, false, true, true, 60_000L, 60_000L, 2),
                "Non-persistent failure never falls back");
        checkEqStr(null,
                ColgramProxyManager.evaluateV2PersistentFailureFallbackReason(4, true, true, false, 8_000L, 8_000L, 0),
                "Dial-unreachable < 12s waits");
        checkEqStr("masque-dial-unreachable",
                ColgramProxyManager.evaluateV2PersistentFailureFallbackReason(4, true, true, false, 12_000L, 0L, 0),
                "CONNECTING_TO_PROXY dial-unreachable >= 12s stall triggers fallback");
        checkEqStr("masque-dial-unreachable",
                ColgramProxyManager.evaluateV2PersistentFailureFallbackReason(1, true, true, false, 0L, 12_000L, 0),
                "CONNECTING unreachableDuration >= 12s triggers fallback");
        checkEqStr(null,
                ColgramProxyManager.evaluateV2PersistentFailureFallbackReason(5, true, false, true, 15_000L, 0L, 0),
                "allEdgesDegraded < 40s without rotation waits");
        checkEqStr("masque-all-edges-degraded",
                ColgramProxyManager.evaluateV2PersistentFailureFallbackReason(5, true, false, true, 40_000L, 0L, 0),
                "allEdgesDegraded >= 40s triggers fallback");
        checkEqStr("masque-all-edges-degraded",
                ColgramProxyManager.evaluateV2PersistentFailureFallbackReason(4, true, false, true, 5_000L, 0L, 1),
                "allEdgesDegraded with rotateCycles>=1 triggers fallback");

        // 9-arg CG64.6 overload: connected / receiving suppresses masque-dial-unreachable even before 64 KB.
        checkEqStr(null,
                ColgramProxyManager.evaluateV2PersistentFailureFallbackReason(5, true, true, false, 15_000L, 15_000L, 0, true, false),
                "Active Main-DC RX suppresses dial-unreachable fallback");
        checkEqStr(null,
                ColgramProxyManager.evaluateV2PersistentFailureFallbackReason(4, true, true, false, 15_000L, 15_000L, 0, false, true),
                "Open carrier suppresses dial-unreachable fallback");
        checkEqStr("masque-dial-unreachable",
                ColgramProxyManager.evaluateV2PersistentFailureFallbackReason(4, true, true, false, 12_000L, 0L, 0, false, false),
                "Offline/closed carrier with dial-unreachable >= 12s triggers fallback");
        // 5-arg CG64.6 idle TG_STATE_CONNECTED grace reset.
        check(!ColgramProxyManager.shouldResetV2StallOnConnected(false, false, true, false, 3_000L),
                "Idle CONNECTED < 6s grace does not reset");
        check(ColgramProxyManager.shouldResetV2StallOnConnected(false, false, true, false, 6_000L),
                "Idle CONNECTED >= 6s with open non-persistent carrier resets stall timer");
        check(!ColgramProxyManager.shouldResetV2StallOnConnected(false, false, true, true, 10_000L),
                "Persistent failure blocks idle CONNECTED reset");

        String pmSrc = new String(Files.readAllBytes(Paths.get(
                "colgram-core/src/main/java/org/colgram/core/ColgramProxyManager.java")), StandardCharsets.UTF_8);
        check(pmSrc.contains("ColgramUiBridge.isForegroundOrLaunching()"),
                "CG64.5 cold-start V2 watchdog must use isForegroundOrLaunching()");
        int fbStart = pmSrc.indexOf("private static void triggerV2AutoFallbackToV1(");
        int fbEnd = pmSrc.indexOf("private static void restoreV2FromRuntimeFallbackIfNeeded(", fbStart);
        check(fbStart > 0 && fbEnd > fbStart, "triggerV2AutoFallbackToV1 exists");
        String fbBody = pmSrc.substring(fbStart, fbEnd);
        check(fbBody.contains("hasSystemVpn(ctx)")
                        && fbBody.contains("isExternalRemoteProxyActive()")
                        && fbBody.contains("ColgramConfig.isWarpEnabled()")
                        && fbBody.contains("ColgramWarpTunnel.isUp()"),
                "triggerV2AutoFallbackToV1 must guard against external VPN, remote proxy, and WARP");
        check(fbBody.contains("postAttachRecovery.run()"),
                "triggerV2AutoFallbackToV1 must sequence discard/resume/getDifference AFTER ensureLocalBaseRoute(ctx)");
    }

    private static void testCg647ConnectingStallStickyPinAndTelemetry() throws Exception {
        // 1. Connecting states 4 and 1 escalate cleanly at 12s -> 20s -> 30s even with 0 Main-DC RX.
        checkEq(ColgramProxyManager.V2_UPDATING_ACTION_NONE,
                ColgramProxyManager.evaluateV2ConnectingStallAction(4, 11_000L, false, 0, 0, 0L, 0L, 20_000L),
                "State 4 < 12s -> NONE");
        checkEq(ColgramProxyManager.V2_UPDATING_ACTION_REAP_AND_RESUME,
                ColgramProxyManager.evaluateV2ConnectingStallAction(4, 12_000L, false, 0, 0, 0L, 0L, 20_000L),
                "State 4 >= 12s -> REAP_AND_RESUME");
        checkEq(ColgramProxyManager.V2_UPDATING_ACTION_ROTATE_CARRIER,
                ColgramProxyManager.evaluateV2ConnectingStallAction(1, 20_000L, false, 1, 0, 12_000L, 0L, 28_000L),
                "State 1 >= 20s -> ROTATE_CARRIER");
        checkEq(ColgramProxyManager.V2_UPDATING_ACTION_FALLBACK_V1,
                ColgramProxyManager.evaluateV2ConnectingStallAction(4, 30_000L, false, 1, 1, 12_000L, 20_000L, 38_000L),
                "State 4 >= 30s -> FALLBACK_V1");
        checkEq(ColgramProxyManager.V2_UPDATING_ACTION_NONE,
                ColgramProxyManager.evaluateV2ConnectingStallAction(4, 35_000L, true, 1, 1, 0L, 0L, 40_000L),
                "State 4 with active Main-DC RX -> NONE");

        // 2. Updating thresholds raised to 22s reap / 40s rotate.
        checkEq(22_000L, ColgramProxyManager.V2_UPDATING_REAP_STALL_MS, "V2_UPDATING_REAP_STALL_MS == 22s");
        checkEq(40_000L, ColgramProxyManager.V2_UPDATING_ROTATE_STALL_MS, "V2_UPDATING_ROTATE_STALL_MS == 40s");
        checkEq(ColgramProxyManager.V2_UPDATING_ACTION_NONE,
                ColgramProxyManager.evaluateV2UpdatingWatchdogAction(5, 18_000L, false, false, 0, 0, 0L, 0L, 30_000L),
                "State 5 at 18s waits (<22s)");
        checkEq(ColgramProxyManager.V2_UPDATING_ACTION_REAP_AND_RESUME,
                ColgramProxyManager.evaluateV2UpdatingWatchdogAction(5, 22_000L, false, false, 0, 0, 0L, 0L, 30_000L),
                "State 5 at 22s reaps");
        checkEq(ColgramProxyManager.V2_UPDATING_ACTION_ROTATE_CARRIER,
                ColgramProxyManager.evaluateV2UpdatingWatchdogAction(5, 40_000L, false, false, 2, 0, 10_000L, 0L, 40_000L),
                "State 5 at 40s rotates");

        // 3. Per-topology V2->V1 fallback exponential pins: 15m -> 1h -> 6h -> sticky.
        ColgramProxyManager.clearV2FallbackPinsForTest();
        try {
            String fpWifi = ColgramProxyManager.buildV2TopologyFingerprint(false, "wlan0", false);
            String fpCell = ColgramProxyManager.buildV2TopologyFingerprint(true, "rmnet0", false);
            check(!fpWifi.equals(fpCell), "Wi-Fi and cellular topology fingerprints must differ");
            checkEq(15L * 60_000L, ColgramProxyManager.engageV2FallbackPinForFingerprint(fpWifi, 1_000L, "r1"), "level 0 = 15m");
            checkEq(60L * 60_000L, ColgramProxyManager.engageV2FallbackPinForFingerprint(fpWifi, 2_000L, "r2"), "level 1 = 1h");
            checkEq(6L * 3_600_000L, ColgramProxyManager.engageV2FallbackPinForFingerprint(fpWifi, 3_000L, "r3"), "level 2 = 6h");
            checkEq(Long.MAX_VALUE, ColgramProxyManager.engageV2FallbackPinForFingerprint(fpWifi, 4_000L, "r4"), "level 3 = sticky");
            check(!ColgramProxyManager.shouldRestoreV2FromFallback(fpWifi, fpWifi, false, Long.MAX_VALUE / 2L),
                    "Sticky pin must NOT restore on same topology fingerprint");
            check(ColgramProxyManager.shouldRestoreV2FromFallback(fpWifi, fpCell, false, 5_000L),
                    "Real transport/interface change MUST restore V2");
            check(ColgramProxyManager.shouldRestoreV2FromFallback(fpWifi, fpWifi, true, 5_000L),
                    "Explicit user recheck MUST clear sticky pin and restore V2");
            check(ColgramProxyManager.getV2FallbackPinForTest(fpWifi) == null,
                    "Explicit user recheck removes sticky pin");
        } finally {
            ColgramProxyManager.clearV2FallbackPinsForTest();
        }

        // 4. V2 telemetry pill distinguishes АКТИВЕН (verified/recent flow RX) from ПОДКЛЮЧЕНИЕ (PING-only / persistentFailure).
        MasqueH2Engine.resetStateForTest();
        ColgramConfig.resetForTest();
        Field payloadRxF = MasqueH2Carrier.class.getDeclaredField("payloadRxBytes");
        Field openedAtF = MasqueH2Carrier.class.getDeclaredField("openedAtMs");
        Field dialFailsF = MasqueH2Engine.class.getDeclaredField("consecutiveDialFailures");
        payloadRxF.setAccessible(true);
        openedAtF.setAccessible(true);
        dialFailsF.setAccessible(true);
        MasqueH2Carrier.PacketHandler noopHandler = new MasqueH2Carrier.PacketHandler() {
            @Override public void onInboundIpPacket(MasqueH2Carrier c, byte[] pkt, int off, int len) {}
            @Override public void onCarrierClosed(MasqueH2Carrier c, String reason) {}
        };
        try (PipedOutputStream po = new PipedOutputStream();
             PipedInputStream pi = new PipedInputStream(po, 4096)) {
            MasqueH2Carrier carrier = MasqueH2Carrier.openStreamsForTest(
                    pi, new ByteArrayOutputStream(), noopHandler, false, 0L);
            try {
                MasqueH2Engine.injectCarrierForTest(0, carrier);
                checkEqStr("ПОДКЛЮЧЕНИЕ", ColgramDpiBypass.unifiedUserStatus(false, false, false, false),
                        "PING-only open V2 carrier must report ПОДКЛЮЧЕНИЕ");
                ((AtomicLong) payloadRxF.get(carrier)).set(65_536L);
                openedAtF.setLong(carrier, carrier.getOpenedAtMs() - 20_000L);
                MasqueH2Engine.injectCarrierForTest(0, carrier);
                checkEqStr("АКТИВЕН", ColgramDpiBypass.unifiedUserStatus(false, false, false, false),
                        "Verified slot0 V2 carrier must report АКТИВЕН");
                ((AtomicInteger) dialFailsF.get(MasqueH2Engine.getInstance())).set(2);
                checkEqStr("ПОДКЛЮЧЕНИЕ", ColgramDpiBypass.unifiedUserStatus(false, false, false, false),
                        "Persistent failure V2 carrier must report ПОДКЛЮЧЕНИЕ");
            } finally {
                carrier.close("test");
                MasqueH2Engine.resetStateForTest();
            }
        }

        // 5. Sticky fallback expiry check never overflows Long.MAX_VALUE.
        ColgramDpiBypass.engageV2RuntimeFallbackToV1(Long.MAX_VALUE, "sticky-test");
        try {
            check(ColgramDpiBypass.isV2RuntimeFallbackActive(), "Sticky fallback is active");
            check(!ColgramDpiBypass.isV2RuntimeFallbackExpired(), "Sticky fallback must never expire");
        } finally {
            ColgramDpiBypass.clearV2RuntimeFallbackToV1("test-cleanup");
        }

        // 6. Verified-mode parallel dial legs capped to 2; FG healthy watchdog raised to 60s; UI reads MasqueH2Engine in V2.
        checkEq(60L, ColgramProxyManager.WATCHDOG_HEALTHY_CONNECTED_PERIOD_SEC, "Healthy FG watchdog period == 60s");
        String uiSrc = new String(Files.readAllBytes(Paths.get("scripts/templates/ColgramUiKit.java")), StandardCharsets.UTF_8);
        check(uiSrc.contains("MasqueH2Engine.getLastRttMs()") && uiSrc.contains("MasqueH2Engine.getLastFlowRxAgeMs()"),
                "LiveTelemetryCardView.refreshTelemetry() must read RTT and RX age from MasqueH2Engine in V2");
        checkEqStr(ColgramForegroundService.SMART_PULSE_MODE_ADAPTIVE_WAKE,
                ColgramForegroundService.computeSmartPulsePlan(true, false, false, false, 40L * 60_000L, 0, 0, false, false).mode,
                "unexempt_stale_rx must use ADAPTIVE_WAKE so alwaysBackground recovers dead sockets");

        // 7. onV2LocalProxyError() ignores cold-start errors until bound AND (connected || persistentFailure).
        ColgramProxyManager.clearV2FallbackPinsForTest();
        MasqueH2Engine.resetStateForTest();
        Field runningF = MasqueH2Engine.class.getDeclaredField("running");
        Field boundF = MasqueH2Engine.class.getDeclaredField("bound");
        Field streakF = ColgramProxyManager.class.getDeclaredField("v2LocalProxyErrorStreak");
        runningF.setAccessible(true);
        boundF.setAccessible(true);
        streakF.setAccessible(true);
        AtomicInteger streak = (AtomicInteger) streakF.get(null);
        try {
            ColgramProxyManager.onV2LocalProxyError();
            checkEq(0L, streak.get(), "Unbound engine must NOT increment v2LocalProxyErrorStreak");
            runningF.setBoolean(MasqueH2Engine.getInstance(), true);
            boundF.setBoolean(MasqueH2Engine.getInstance(), true);
            ColgramProxyManager.onV2LocalProxyError();
            checkEq(0L, streak.get(), "Bound cold-start (not connected, not persistentFailure) must NOT increment streak");
            ((AtomicInteger) dialFailsF.get(MasqueH2Engine.getInstance())).set(2);
            ColgramProxyManager.onV2LocalProxyError();
            checkEq(1L, streak.get(), "Bound + persistentFailure MUST increment v2LocalProxyErrorStreak");
            // Explicit user recheck clears pins even outside active V1 fallback.
            String fpTest = ColgramProxyManager.buildV2TopologyFingerprint(false, "wlan0", false);
            ColgramProxyManager.engageV2FallbackPinForFingerprint(fpTest, 1_000L, "pin-test");
            ColgramProxyManager.recheckBypassListener();
            check(ColgramProxyManager.getV2FallbackPinForTest(fpTest) == null,
                    "recheckBypassListener must clear v2FallbackPins even when fallback is inactive");
            checkEq(0L, streak.get(), "recheckBypassListener must reset v2LocalProxyErrorStreak");
        } finally {
            MasqueH2Engine.resetStateForTest();
            ColgramProxyManager.clearV2FallbackPinsForTest();
        }
    }
}
