package org.colgram.core;

import org.colgram.core.net.MasqueH2Carrier;
import org.colgram.core.net.MasqueH2Engine;
import org.colgram.core.net.MasqueTlsDialer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-JVM regression suite for CG56:
 * 1) MasqueH2Engine parallel multi-leg Happy Eyeballs (Phase 1/2), DualSocketSet,
 *    epoch-scoped dial cancellation, t=0ms Wi-Fi<->LTE handover, slot1->slot0 promotion,
 *    and off-lock onConnectedListener notifications.
 * 2) MasqueTlsDialer physical network handle binding/stale clearing, TLS session cache,
 *    ColgramNativeDesync ProtectRejectedException & nativeConnectBound JNI/C99 wiring,
 *    and zero blind retry on dead IPs in SocketConnectRace / WsBridge / DohResolver.
 * 3) ColgramMasqueVpnService parallel V2 Happy Eyeballs race, activeRaceCancelled abort,
 *    tightened timeouts, and mid-bootstrap handover reconnect.
 * 4) ColgramProxyManager V2 handover recovery (onLost alternateUpV2, onCapabilitiesChanged,
 *    onLinkPropertiesChanged, feed-storm guard) & ColgramDpiBypass CallListener V2 handover reset.
 */
public final class ColgramCg56RegressionTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg56RegressionTest FAIL [" + checks + "]: " + msg);
        }
    }

    public static void main(String[] args) throws Exception {
        try {
            testMasqueH2EnginePhaseLegsAndDualSocketSet();
            testMasqueH2EngineEpochCancelHandoverAndPromotion();
            testMasqueTlsDialerAndNativeDesyncContracts();
            testWarpV2ParallelRaceAndHandoverContracts();
            testProxyManagerAndDpiBypassHandoverContracts();
        } finally {
            MasqueH2Engine.setOnConnectedListener(null);
            MasqueH2Engine.resetStateForTest();
            MasqueTlsDialer.setActivePhysicalNetwork(null, 0L);
        }
        System.out.println("ColgramCg56RegressionTest PASSED (" + checks + " checks)");
    }

    private static void testMasqueH2EnginePhaseLegsAndDualSocketSet() throws Exception {
        MasqueH2Engine.resetStateForTest();
        Field instF = MasqueH2Engine.class.getDeclaredField("INSTANCE");
        instF.setAccessible(true);
        Object engine = instF.get(null);

        Method buildP1 = MasqueH2Engine.class.getDeclaredMethod(
                "buildPhase1Legs", String[].class, String.class, int.class);
        buildP1.setAccessible(true);

        // Dual-stack Phase 1: 6 parallel legs at 0/40/80/160/350/650ms with IPv6 NO_SNI first.
        String[] p1Edges = new String[]{"162.159.198.2", "2606:4700:103::"};
        List<?> legs = (List<?>) buildP1.invoke(engine, p1Edges, "", 443);
        check(legs.size() == 6, "dual-stack Phase 1 must schedule 6 parallel legs, got " + legs.size());
        long[] expectedDelays = new long[]{0L, 40L, 80L, 160L, 350L, 650L};
        for (int i = 0; i < expectedDelays.length; i++) {
            Object leg = legs.get(i);
            check(getLongField(leg, "delayMs") == expectedDelays[i],
                    "Phase 1 leg " + i + " delayMs must be " + expectedDelays[i]);
        }
        check("2606:4700:103::".equals(getField(legs.get(0), "edge"))
                        && getField(legs.get(0), "mode") == MasqueTlsDialer.TlsMode.NO_SNI
                        && Boolean.TRUE.equals(getField(legs.get(0), "ipv6")),
                "Phase 1 leg 0 must be (2606:4700:103::, NO_SNI)");
        check("162.159.198.2".equals(getField(legs.get(1), "edge"))
                        && getField(legs.get(1), "mode") == MasqueTlsDialer.TlsMode.NO_SNI
                        && Boolean.FALSE.equals(getField(legs.get(1), "ipv6")),
                "Phase 1 leg 1 must be (primaryIPv4, NO_SNI)");
        check("2606:4700:103::".equals(getField(legs.get(4), "edge"))
                        && getField(legs.get(4), "mode") == MasqueTlsDialer.TlsMode.NO_SNI,
                "Phase 1 leg 4 must retry fresh IPv6 NO_SNI port at 350ms");

        // SNI-required custom edge must NEVER emit NO_SNI.
        List<?> sniLegs = (List<?>) buildP1.invoke(
                engine, new String[]{"162.159.198.1"}, "162.159.198.1", 8443);
        check(!sniLegs.isEmpty(), "SNI-required custom edge must schedule fallback legs");
        for (Object leg : sniLegs) {
            check(getField(leg, "mode") != MasqueTlsDialer.TlsMode.NO_SNI,
                    "SNI-required edge 162.159.198.1 must never emit NO_SNI leg");
            check(((Integer) getField(leg, "port")).intValue() == 8443,
                    "custom edge leg must preserve custom port 8443");
        }

        // Phase 2: respects v6TcpUnreachable flag.
        Method buildP2 = MasqueH2Engine.class.getDeclaredMethod(
                "buildPhase2Legs", String[].class, String[].class, String.class, int.class, AtomicBoolean.class);
        buildP2.setAccessible(true);
        String[] allEdges = new String[]{
                "162.159.198.2", "162.159.198.3", "162.159.198.4", "162.159.198.5", "2606:4700:103::"
        };
        List<?> p2WithV6 = (List<?>) buildP2.invoke(
                engine, allEdges, p1Edges, "", 443, new AtomicBoolean(false));
        boolean hasV6Leg = false;
        for (Object leg : p2WithV6) {
            if (Boolean.TRUE.equals(getField(leg, "ipv6"))) hasV6Leg = true;
        }
        check(hasV6Leg && p2WithV6.size() == 6,
                "Phase 2 with reachable IPv6 must include IPv6 + IPv4 fallback legs (6 total)");

        List<?> p2NoV6 = (List<?>) buildP2.invoke(
                engine, allEdges, p1Edges, "", 443, new AtomicBoolean(true));
        for (Object leg : p2NoV6) {
            check(Boolean.FALSE.equals(getField(leg, "ipv6")),
                    "Phase 2 must omit IPv6 legs when v6TcpUnreachable=true");
        }
        check(p2NoV6.size() == 4, "Phase 2 without IPv6 must keep 4 IPv4 fallback legs");

        // DualSocketSet tracks adds/removes across both primary and secondary sets.
        Class<?> dualCls = Class.forName("org.colgram.core.net.MasqueH2Engine$DualSocketSet");
        Constructor<?> dualCtor = dualCls.getDeclaredConstructor(Set.class, Set.class);
        dualCtor.setAccessible(true);
        Set<Socket> raceSet = ConcurrentHashMap.newKeySet();
        Set<Socket> epochSet = ConcurrentHashMap.newKeySet();
        @SuppressWarnings("unchecked")
        Set<Socket> dual = (Set<Socket>) dualCtor.newInstance(raceSet, epochSet);
        Socket dummy = new Socket();
        check(!dual.add(null), "DualSocketSet.add(null) must return false");
        check(dual.add(dummy) && raceSet.contains(dummy) && epochSet.contains(dummy),
                "DualSocketSet.add must insert into both sets");
        check(dual.remove(dummy) && !raceSet.contains(dummy) && !epochSet.contains(dummy),
                "DualSocketSet.remove must remove from both sets");
        dummy.close();
    }

    private static void testMasqueH2EngineEpochCancelHandoverAndPromotion() throws Exception {
        MasqueH2Engine.resetStateForTest();
        Field instF = MasqueH2Engine.class.getDeclaredField("INSTANCE");
        instF.setAccessible(true);
        Object engine = instF.get(null);

        Field epochF = MasqueH2Engine.class.getDeclaredField("dialEpoch");
        Field cancelF = MasqueH2Engine.class.getDeclaredField("dialEpochCancel");
        Field socketsF = MasqueH2Engine.class.getDeclaredField("dialEpochSockets");
        Field hooksF = MasqueH2Engine.class.getDeclaredField("dialEpochAbortHooks");
        Field s0InFlightF = MasqueH2Engine.class.getDeclaredField("slot0DialInFlight");
        Field s1InFlightF = MasqueH2Engine.class.getDeclaredField("slot1DialInFlight");
        Field slot0F = MasqueH2Engine.class.getDeclaredField("slot0");
        Field slot1F = MasqueH2Engine.class.getDeclaredField("slot1");
        Field lastWorkingEdgeF = MasqueH2Engine.class.getDeclaredField("lastWorkingEdgeIp");
        Field reconnectStepF = MasqueH2Engine.class.getDeclaredField("reconnectStep");
        for (Field f : new Field[]{epochF, cancelF, socketsF, hooksF, s0InFlightF, s1InFlightF,
                slot0F, slot1F, lastWorkingEdgeF, reconnectStepF}) {
            f.setAccessible(true);
        }

        // Verify bumpDialEpochAndDetachLocked + abortDetachedDialEpoch on offline transition.
        long epochBefore = epochF.getLong(engine);
        AtomicBoolean oldCancel = (AtomicBoolean) cancelF.get(engine);
        @SuppressWarnings("unchecked")
        Set<Socket> oldSockets = (Set<Socket>) socketsF.get(engine);
        @SuppressWarnings("unchecked")
        Set<Runnable> oldHooks = (Set<Runnable>) hooksF.get(engine);
        AtomicBoolean hookRan = new AtomicBoolean(false);
        Socket sockToAbort = new Socket();
        oldSockets.add(sockToAbort);
        oldHooks.add(() -> hookRan.set(true));
        s0InFlightF.setBoolean(engine, true);
        s1InFlightF.setBoolean(engine, true);

        MasqueH2Engine.onNetworkChanged(false, false, true);

        check(epochF.getLong(engine) == epochBefore + 1L, "offline transition must increment dialEpoch");
        check(oldCancel.get(), "old dialEpochCancel must flip to true on epoch bump");
        check(!((AtomicBoolean) cancelF.get(engine)).get(), "new dialEpochCancel must start false");
        check(hookRan.get(), "detached dialEpochAbortHooks must run off-lock");
        check(sockToAbort.isClosed(), "detached dialEpochSockets must be closed off-lock");
        check(!s0InFlightF.getBoolean(engine) && !s1InFlightF.getBoolean(engine),
                "epoch bump must clear stale slot0DialInFlight and slot1DialInFlight");

        // Verify slot1->slot0 immediate promotion + onConnectedListener + hard Wi-Fi->LTE handover drop.
        MasqueH2Engine.resetStateForTest();
        MasqueH2Engine.onNetworkChanged(false, false, false);
        check(MasqueH2Engine.start(null, 0), "Start MasqueH2Engine for CG56 promotion/handover test");
        AtomicInteger connectedEvents = new AtomicInteger(0);
        CountDownLatch promotedLatch = new CountDownLatch(1);
        MasqueH2Engine.setOnConnectedListener(() -> {
            connectedEvents.incrementAndGet();
            promotedLatch.countDown();
        });

        try (PingOnlyH2Server srv0 = new PingOnlyH2Server();
             PingOnlyH2Server srv1 = new PingOnlyH2Server()) {
            MasqueH2Carrier c0 = MasqueH2Carrier.openLoopbackForTest(
                    srv0.clientSocket, MasqueH2Engine.getPacketHandler());
            MasqueH2Carrier c1 = MasqueH2Carrier.openLoopbackForTest(
                    srv1.clientSocket, MasqueH2Engine.getPacketHandler());
            // Verify c1 with real H2 PING ACK so c1.hasPostOpenRx() == true.
            check(c1.verifyPostOpenPingBlocking(1_200L) && c1.hasPostOpenRx(),
                    "c1 loopback H2 PING verification must set hasPostOpenRx()");

            // Mark online on Wi-Fi without kicking an external dial (c0 already open).
            MasqueH2Engine.injectCarrierForTest(0, c0);
            MasqueH2Engine.injectCarrierForTest(1, c1);
            Field onlineF = MasqueH2Engine.class.getDeclaredField("online");
            onlineF.setAccessible(true);
            onlineF.setBoolean(engine, true);
            lastWorkingEdgeF.set(engine, "162.159.198.2");
            reconnectStepF.setInt(engine, 3);

            // Drop slot0: verified open slot1 must promote immediately into slot0 & fire listener.
            c0.close("simulated-drop");
            check(promotedLatch.await(2_000L, TimeUnit.MILLISECONDS),
                    "slot1->slot0 promotion must invoke onConnectedListener");
            check(slot0F.get(engine) == c1, "verified slot1 must be promoted to slot0");
            check(slot1F.get(engine) == null, "slot1 must be cleared after promotion to slot0");
            check(MasqueH2Engine.getState() == MasqueH2Engine.State.CONNECTED,
                    "state must remain CONNECTED after promotion");
            check(reconnectStepF.getInt(engine) == 0, "promotion must reset reconnectStep to 0");
            check(connectedEvents.get() >= 1, "onConnectedListener must fire at least once");

            // Hard Wi-Fi -> LTE transport switch (wasCellular=false -> isCellular=true):
            // must immediately drop stale Wi-Fi slot0, clear lastWorkingEdgeIp, and switch to CONNECTING.
            lastWorkingEdgeF.set(engine, "162.159.198.2");
            MasqueH2Engine.onNetworkChanged(true, true, true);
            waitFor(() -> !c1.isOpen(), 1_500L);
            check(!c1.isOpen(), "hard Wi-Fi->LTE transport switch must close stale Wi-Fi carrier immediately");
            check(slot0F.get(engine) == null && slot1F.get(engine) == null,
                    "hard transport switch must clear slot0 and slot1 immediately");
            check("".equals(lastWorkingEdgeF.get(engine)),
                    "hard transport switch must clear lastWorkingEdgeIp");
            check(reconnectStepF.getInt(engine) == 0, "hard transport switch must reset reconnectStep");
        } finally {
            MasqueH2Engine.setOnConnectedListener(null);
            MasqueH2Engine.stop();
        }
    }

    private static void testMasqueTlsDialerAndNativeDesyncContracts() throws Exception {
        Field netF = MasqueTlsDialer.class.getDeclaredField("activePhysicalNetwork");
        Field handleF = MasqueTlsDialer.class.getDeclaredField("activePhysicalNetworkHandle");
        netF.setAccessible(true);
        handleF.setAccessible(true);

        // setActivePhysicalNetwork(null, nonZero) must zero handle.
        MasqueTlsDialer.setActivePhysicalNetwork(null, 999_999L);
        check(netF.get(null) == null && handleF.getLong(null) == 0L,
                "setActivePhysicalNetwork(null, x) must clear both network and handle");

        // Simulate active handle and verify clearActivePhysicalNetworkIfHandle matching semantics.
        handleF.setLong(null, 0x12345678L);
        MasqueTlsDialer.clearActivePhysicalNetworkIfHandle(0L);
        check(handleF.getLong(null) == 0x12345678L,
                "clearActivePhysicalNetworkIfHandle(0L) must be a no-op");
        MasqueTlsDialer.clearActivePhysicalNetworkIfHandle(0x99999999L);
        check(handleF.getLong(null) == 0x12345678L,
                "clearActivePhysicalNetworkIfHandle with different handle must not clear active handle");
        MasqueTlsDialer.clearActivePhysicalNetworkIfHandle(0x12345678L);
        check(netF.get(null) == null && handleF.getLong(null) == 0L,
                "clearActivePhysicalNetworkIfHandle with matching handle must clear both");

        // ProtectRejectedException must be an IOException preserving message.
        ColgramNativeDesync.ProtectRejectedException pre =
                new ColgramNativeDesync.ProtectRejectedException("rejected-fd");
        check(pre instanceof IOException && "rejected-fd".equals(pre.getMessage()),
                "ProtectRejectedException must extend IOException and preserve message");

        // Behavioral check: ColgramSocketConnectRace.connectNativeWithFallback must NOT invoke
        // sockProtector / Java fallback on plain IOException (non-ProtectRejectedException).
        AtomicBoolean sockProtectorCalled = new AtomicBoolean(false);
        Socket res = ColgramSocketConnectRace.connectNativeWithFallback(
                "127.0.0.1",
                new InetSocketAddress("127.0.0.1", 1),
                400,
                0,
                0,
                s -> {
                    sockProtectorCalled.set(true);
                    return true;
                },
                fd -> true,
                true);
        check(res == null, "connectNativeWithFallback on unloaded native must return null");
        check(!sockProtectorCalled.get(),
                "connectNativeWithFallback must NOT retry Java fallback on non-ProtectRejectedException");

        // Source contracts for MasqueTlsDialer, ColgramNativeDesync, colgram_desync.c, and 3 retry sites.
        String dialerSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/net/MasqueTlsDialer.java"),
                StandardCharsets.UTF_8);
        check(dialerSrc.contains("ACTIVE_NETWORK_LOCK"), "MasqueTlsDialer must synchronize active physical network");
        check(dialerSrc.contains("net.bindSocket(raw)"), "MasqueTlsDialer Java path must bind raw socket to active Network");
        check(dialerSrc.contains("clearActivePhysicalNetworkIfHandle(handle)"),
                "MasqueTlsDialer must clear stale active physical network if bindSocket throws");
        check(dialerSrc.contains("sessCtx.setSessionCacheSize(32)")
                        && dialerSrc.contains("sessCtx.setSessionTimeout(3600)"),
                "MasqueTlsDialer must configure TLS client session cache (32 / 3600)");
        check(dialerSrc.contains("net.getByName(host)"),
                "MasqueTlsDialer resolveIpLiteralOrNull must prefer active Network DNS");

        String nativeJava = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramNativeDesync.java"),
                StandardCharsets.UTF_8);
        check(nativeJava.contains("nativeConnectBound("),
                "ColgramNativeDesync must declare nativeConnectBound JNI method");
        check(nativeJava.contains("throw new ProtectRejectedException("),
                "ColgramNativeDesync must throw ProtectRejectedException when fd protector rejects");

        String nativeC = Files.readString(
                Paths.get("colgram-core/src/main/cpp/colgram_desync.c"),
                StandardCharsets.UTF_8);
        check(nativeC.contains("#include <dlfcn.h>"), "colgram_desync.c must include <dlfcn.h>");
        check(nativeC.contains("pthread_once(&g_setsocknet_once"), "colgram_desync.c must init dlsym via pthread_once");
        check(nativeC.contains("android_setsocknetwork"), "colgram_desync.c must resolve android_setsocknetwork");
        check(nativeC.contains("Java_org_colgram_core_ColgramNativeDesync_nativeConnectBound("),
                "colgram_desync.c must export Java_org_colgram_core_ColgramNativeDesync_nativeConnectBound");

        for (String path : new String[]{
                "colgram-core/src/main/java/org/colgram/core/ColgramSocketConnectRace.java",
                "colgram-core/src/main/java/org/colgram/core/ColgramTelegramWsBridge.java",
                "colgram-core/src/main/java/org/colgram/core/ColgramDohResolver.java"
        }) {
            String src = Files.readString(Paths.get(path), StandardCharsets.UTF_8);
            check(src.contains("instanceof ColgramNativeDesync.ProtectRejectedException"),
                    path + " must gate unprotected fallback on ProtectRejectedException");
        }
    }

    private static void testWarpV2ParallelRaceAndHandoverContracts() throws Exception {
        Field dialTimeoutF = ColgramMasqueVpnService.class.getDeclaredField("V2_EDGE_DIAL_TIMEOUT_MS");
        Field pingTimeoutF = ColgramMasqueVpnService.class.getDeclaredField("V2_POST_OPEN_PING_TIMEOUT_MS");
        Field p1BudgetF = ColgramMasqueVpnService.class.getDeclaredField("V2_PHASE1_RACE_BUDGET_MS");
        Field p2BudgetF = ColgramMasqueVpnService.class.getDeclaredField("V2_PHASE2_RACE_BUDGET_MS");
        dialTimeoutF.setAccessible(true);
        pingTimeoutF.setAccessible(true);
        p1BudgetF.setAccessible(true);
        p2BudgetF.setAccessible(true);

        check(dialTimeoutF.getInt(null) == 2_500, "V2_EDGE_DIAL_TIMEOUT_MS must be 2500");
        check(pingTimeoutF.getLong(null) == 1_800L, "V2_POST_OPEN_PING_TIMEOUT_MS must be 1800L");
        check(p1BudgetF.getLong(null) == 4_500L, "V2_PHASE1_RACE_BUDGET_MS must be 4500L");
        check(p2BudgetF.getLong(null) == 3_600L, "V2_PHASE2_RACE_BUDGET_MS must be 3600L");

        Method isSniReq = ColgramMasqueVpnService.class.getDeclaredMethod("isSniRequiredV2Edge", String.class);
        isSniReq.setAccessible(true);
        check(Boolean.TRUE.equals(isSniReq.invoke(null, "162.159.198.1")),
                "162.159.198.1 must be flagged as SNI-required");
        check(Boolean.FALSE.equals(isSniReq.invoke(null, "2606:4700:103::")),
                "2606:4700:103:: must allow NO_SNI");

        String vpnSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramMasqueVpnService.java"),
                StandardCharsets.UTF_8);
        check(vpnSrc.contains("activeRaceCancelled"), "ColgramMasqueVpnService must track activeRaceCancelled");
        check(vpnSrc.contains("runV2LegRace("), "ColgramMasqueVpnService must run parallel V2 leg race");
        check(vpnSrc.contains("tryV2SingleLeg("), "ColgramMasqueVpnService must extract tryV2SingleLeg");
        check(vpnSrc.contains("raceV2FallbackLegs("), "ColgramMasqueVpnService must parallelize Phase 2 fallback");
        check(vpnSrc.contains("MasqueTlsDialer.setActivePhysicalNetwork("),
                "bootstrapV2 must bind active physical network");
        check(vpnSrc.contains("scheduleReconnect(\"bootstrap-network-changed\", 0L);")
                        || vpnSrc.contains("scheduleReconnect(\"network-changed\", 0L);"),
                "onPhysicalTopologyEvent must trigger 0ms reconnect on mid-bootstrap handover");
    }

    private static void testProxyManagerAndDpiBypassHandoverContracts() throws Exception {
        String pmSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramProxyManager.java"),
                StandardCharsets.UTF_8);
        check(pmSrc.contains("ensureMasqueConnectedListenerRegistered()"),
                "ColgramProxyManager must register MasqueH2Engine.setOnConnectedListener");
        check(pmSrc.contains("triggerV2HandoverRecovery("),
                "ColgramProxyManager must trigger debounced V2 handover recovery");
        check(pmSrc.contains("scheduleV2TgnetSoftResume("),
                "ColgramProxyManager must schedule debounced V2 tgnetSoftResume");
        int altCheckIdx = pmSrc.indexOf("if (alternateUpV2)");
        int v2OfflineIdx = pmSrc.indexOf("org.colgram.core.net.MasqueTlsDialer.clearActivePhysicalNetworkIfHandle(handle);", altCheckIdx);
        check(altCheckIdx > 0 && v2OfflineIdx > altCheckIdx,
                "onLost V2 must handle alternateUpV2 handover before clearing offline state");
        check(pmSrc.contains("MasqueH2Engine.getState()\n                    != org.colgram.core.net.MasqueH2Engine.State.CONNECTED")
                        || pmSrc.replaceAll("\\s+", " ").contains(
                        "MasqueH2Engine.getState() != org.colgram.core.net.MasqueH2Engine.State.CONNECTED"),
                "fetchAndVerifyAllSources must skip V2 feed batch while engine is not CONNECTED");

        String dpiSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramDpiBypass.java"),
                StandardCharsets.UTF_8);
        check(dpiSrc.contains("activeCallListenerCount"),
                "ColgramDpiBypass must track activeCallListenerCount");
        check(dpiSrc.contains("hasActiveCallOrSystemDpiListener()"),
                "ColgramDpiBypass must gate V2 early returns on !hasActiveCallOrSystemDpiListener()");
        check(dpiSrc.contains("DIAL_FAIL_LOG_INTERVAL_MS") && dpiSrc.contains("dialFailLastLogAt"),
                "ColgramDpiBypass must rate-limit direct TCP dial failed logs");
    }

    private static Object getField(Object obj, String name) throws Exception {
        Field f = obj.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(obj);
    }

    private static long getLongField(Object obj, String name) throws Exception {
        Field f = obj.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.getLong(obj);
    }

    private static void waitFor(BooleanSupplierEx cond, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) return;
            Thread.sleep(15L);
        }
    }

    @FunctionalInterface
    private interface BooleanSupplierEx {
        boolean getAsBoolean() throws Exception;
    }

    /** Minimal loopback H2 server supporting cf-connect-ip handshake and PING ACK echo. */
    private static final class PingOnlyH2Server implements AutoCloseable {
        final ServerSocket serverSocket;
        final Socket clientSocket;
        volatile boolean closed;
        private Socket accepted;

        PingOnlyH2Server() throws IOException {
            this.serverSocket = new ServerSocket();
            this.serverSocket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            this.clientSocket = new Socket();
            this.clientSocket.setTcpNoDelay(true);
            Thread t = new Thread(this::serve, "cg56-mock-h2");
            t.setDaemon(true);
            t.start();
            this.clientSocket.connect(
                    new InetSocketAddress(InetAddress.getByName("127.0.0.1"), serverSocket.getLocalPort()),
                    2_000);
        }

        private void serve() {
            try (Socket s = serverSocket.accept()) {
                this.accepted = s;
                s.setTcpNoDelay(true);
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                readFully(in, 24); // client preface
                writeFrame(out, 0x4, 0x0, 0, new byte[0]); // server SETTINGS
                writeFrame(out, 0x1, 0x4, 1, new byte[]{(byte) 0x88}); // :status 200 END_HEADERS
                out.flush();
                byte[] hdr = new byte[9];
                while (!closed) {
                    if (!readHeaderOrEof(in, hdr)) break;
                    int len = ((hdr[0] & 0xFF) << 16) | ((hdr[1] & 0xFF) << 8) | (hdr[2] & 0xFF);
                    int type = hdr[3] & 0xFF;
                    int flags = hdr[4] & 0xFF;
                    byte[] payload = len > 0 ? readFully(in, len) : new byte[0];
                    if (type == 0x6 && (flags & 0x01) == 0 && len == 8) {
                        writeFrame(out, 0x6, 0x01, 0, payload); // PING ACK
                        out.flush();
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                closed = true;
            }
        }

        private static boolean readHeaderOrEof(InputStream in, byte[] hdr) throws IOException {
            int off = 0;
            while (off < hdr.length) {
                int r = in.read(hdr, off, hdr.length - off);
                if (r < 0) return false;
                off += r;
            }
            return true;
        }

        private static byte[] readFully(InputStream in, int len) throws IOException {
            byte[] buf = new byte[len];
            int off = 0;
            while (off < len) {
                int r = in.read(buf, off, len - off);
                if (r < 0) throw new IOException("eof");
                off += r;
            }
            return buf;
        }

        private static void writeFrame(OutputStream out, int type, int flags, int sid, byte[] payload)
                throws IOException {
            int len = payload.length;
            byte[] hdr = new byte[]{
                    (byte) ((len >>> 16) & 0xFF), (byte) ((len >>> 8) & 0xFF), (byte) (len & 0xFF),
                    (byte) (type & 0xFF), (byte) (flags & 0xFF),
                    (byte) ((sid >>> 24) & 0x7F), (byte) ((sid >>> 16) & 0xFF),
                    (byte) ((sid >>> 8) & 0xFF), (byte) (sid & 0xFF)
            };
            out.write(hdr);
            if (len > 0) out.write(payload);
        }

        @Override
        public void close() {
            closed = true;
            try { clientSocket.close(); } catch (Throwable ignored) {}
            if (accepted != null) try { accepted.close(); } catch (Throwable ignored) {}
            try { serverSocket.close(); } catch (Throwable ignored) {}
        }
    }
}
