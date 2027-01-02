package org.colgram.core;

import org.colgram.core.net.MasqueH2Carrier;
import org.colgram.core.net.MasqueH2Engine;
import org.colgram.core.net.MasqueIdentityStore;
import org.colgram.core.net.MasqueTlsDialer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-JVM regression suite for CG58 (external-VPN coordination, NetPulse V2 / WARP V2 fast
 * failover, native socket protection, 32-bit libbox/libwg-go collision guard, and UI hardening):
 * 1) MasqueH2Engine external-VPN suspension independence, warm-hint getters, fail-fast SOCKS5 0x04.
 * 2) MasqueH2Engine buildPhase1Legs locked priority & PLAIN/RECORD_SPLIT coverage without duplicate
 *    RECORD_SPLIT, isTcpPhaseError native-oob handling, and v6UnreachableForNetwork handover reset.
 * 3) ColgramProxyManager non-synchronized telegramDirectlyReachable, <=2s hasSystemVpn TTL,
 *    prompt onLost VPN recovery, recheckBypassListener self-heal, external-VPN suspend/unsuspend,
 *    and onOverlayTransportChanged V2 branch without clearing lastThirdPartyVpnActive.
 * 4) ColgramMasqueVpnService initial retry cap, loadOrEnrol bootstrap, warm hint extras,
 *    RECONNECTING preservation, lastPhysicalHandle resets, validated physical network preference,
 *    SDK < 33 IPv6 guard, and V2 dial/ping/race timeouts.
 * 5) ColgramWarpMasqueTunnel unconditional warp-tun unsuspend, warm hints, 32s timeout & ACTION_STOP.
 * 6) ColgramWarpTunnel shouldBlockWireguardForLibboxCollision 32-bit ARM guard.
 * 7) MasqueIdentityStore .commit() durability, ColgramConfig.safeGetString, parallel API waves.
 * 8) ColgramNativeDesync / MasqueH2Carrier / colgram_desync.c / 4x libcolgramdesync.so exports.
 * 9) UI fixes across ColgramSettingsActivity, ProxyListWarpControls, cg36_warp_ui_patches.py,
 *    ColgramUiKit, and safeGet* migrations in ColgramWarp/Optimizer/CallRoutes/GuideSheet/DpiBypass.
 */
public final class ColgramCg58RegressionTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg58RegressionTest FAIL [" + checks + "]: " + msg);
        }
    }

    public static void main(String[] args) throws Exception {
        try {
            testMasqueH2EngineSuspendWarmHintsAndSocksFailFast();
            testMasqueH2EnginePhase1LegsTcpPhaseErrorAndV6Reset();
            testColgramProxyManagerVpnAndLockContracts();
            testColgramMasqueVpnServiceContracts();
            testColgramWarpMasqueTunnelContracts();
            testColgramWarpTunnelLibboxCollisionGuard();
            testMasqueIdentityStoreContracts();
            testNativeDesyncCarrierAndSoExports();
            testUiFixesAndSafeGetters();
        } finally {
            MasqueH2Engine.resetStateForTest();
            ColgramWarpMasqueTunnel.resetForTest();
            MasqueTlsDialer.setActivePhysicalNetwork(null, 0L);
        }
        System.out.println("ColgramCg58RegressionTest PASSED (" + checks + " checks)");
    }

    private static void testMasqueH2EngineSuspendWarmHintsAndSocksFailFast() throws Exception {
        MasqueH2Engine.resetStateForTest();
        Field instF = MasqueH2Engine.class.getDeclaredField("INSTANCE");
        instF.setAccessible(true);
        Object engine = instF.get(null);

        Method isSuspendedM = MasqueH2Engine.class.getDeclaredMethod("isSuspended");
        isSuspendedM.setAccessible(true);

        // 1) Independent suspendedForExternalVpn vs suspendedForWarpTun; isSuspended() ORs both.
        check(!MasqueH2Engine.isSuspendedForExternalVpn(), "external VPN suspend must default false");
        check(!MasqueH2Engine.isSuspendedForWarpTun(), "warp TUN suspend must default false");
        check(!((Boolean) isSuspendedM.invoke(engine)), "isSuspended() must default false");

        MasqueH2Engine.setSuspendedForExternalVpn(true);
        check(MasqueH2Engine.isSuspendedForExternalVpn(), "setSuspendedForExternalVpn(true) must set flag");
        check(!MasqueH2Engine.isSuspendedForWarpTun(),
                "setSuspendedForExternalVpn(true) must NOT modify suspendedForWarpTun");
        check((Boolean) isSuspendedM.invoke(engine), "isSuspended() must be true when external VPN suspended");

        MasqueH2Engine.setSuspendedForWarpTun(true);
        check(MasqueH2Engine.isSuspendedForExternalVpn() && MasqueH2Engine.isSuspendedForWarpTun(),
                "both suspend flags must coexist independently");
        check((Boolean) isSuspendedM.invoke(engine), "isSuspended() must be true when both flags set");

        MasqueH2Engine.setSuspendedForExternalVpn(false);
        check(!MasqueH2Engine.isSuspendedForExternalVpn(),
                "setSuspendedForExternalVpn(false) must clear external VPN flag");
        check(MasqueH2Engine.isSuspendedForWarpTun(),
                "clearing external VPN flag must NOT clear suspendedForWarpTun");
        check((Boolean) isSuspendedM.invoke(engine),
                "isSuspended() must stay true while suspendedForWarpTun is still true");

        MasqueH2Engine.setSuspendedForWarpTun(false);
        check(!MasqueH2Engine.isSuspendedForWarpTun() && !((Boolean) isSuspendedM.invoke(engine)),
                "clearing both flags must make isSuspended() false");

        // Reverse order: clearing warpTun while externalVpn stays true.
        MasqueH2Engine.setSuspendedForExternalVpn(true);
        MasqueH2Engine.setSuspendedForWarpTun(true);
        MasqueH2Engine.setSuspendedForWarpTun(false);
        check(MasqueH2Engine.isSuspendedForExternalVpn() && !MasqueH2Engine.isSuspendedForWarpTun(),
                "clearing suspendedForWarpTun must NOT clear suspendedForExternalVpn");
        check((Boolean) isSuspendedM.invoke(engine),
                "isSuspended() must stay true while suspendedForExternalVpn is still true");
        MasqueH2Engine.setSuspendedForExternalVpn(false);
        check(!((Boolean) isSuspendedM.invoke(engine)), "isSuspended() must return false once both cleared");

        // 2) Warm-hint getters: getLastWorkingEdgeIp() / getLastWorkingTlsMode().
        Field activeEdgeF = MasqueH2Engine.class.getDeclaredField("activeEdgeIp");
        Field lastWorkingEdgeF = MasqueH2Engine.class.getDeclaredField("lastWorkingEdgeIp");
        Field lastWorkingModeF = MasqueH2Engine.class.getDeclaredField("lastWorkingTlsMode");
        activeEdgeF.setAccessible(true);
        lastWorkingEdgeF.setAccessible(true);
        lastWorkingModeF.setAccessible(true);

        activeEdgeF.set(engine, "");
        lastWorkingEdgeF.set(engine, "162.159.198.3");
        lastWorkingModeF.set(engine, MasqueTlsDialer.TlsMode.RECORD_SPLIT);
        check("162.159.198.3".equals(MasqueH2Engine.getLastWorkingEdgeIp()),
                "getLastWorkingEdgeIp() must return lastWorkingEdgeIp when activeEdgeIp is empty");
        check(MasqueH2Engine.getLastWorkingTlsMode() == MasqueTlsDialer.TlsMode.RECORD_SPLIT,
                "getLastWorkingTlsMode() must return lastWorkingTlsMode when no carrier is open");

        activeEdgeF.set(engine, "2606:4700:103::");
        check("2606:4700:103::".equals(MasqueH2Engine.getLastWorkingEdgeIp()),
                "getLastWorkingEdgeIp() must prefer non-empty activeEdgeIp over lastWorkingEdgeIp");
        activeEdgeF.set(engine, "");
        lastWorkingEdgeF.set(engine, null);
        check("".equals(MasqueH2Engine.getLastWorkingEdgeIp()),
                "getLastWorkingEdgeIp() must return empty string (never null) when unset");

        // 3) Fail-fast SOCKS5 0x04 (<1000ms) when suspended or UNREACHABLE.
        Field unreachWaitF = MasqueH2Engine.class.getDeclaredField("UNREACHABLE_CARRIER_WAIT_MS");
        unreachWaitF.setAccessible(true);
        check(unreachWaitF.getLong(null) <= 500L,
                "UNREACHABLE_CARRIER_WAIT_MS must be <= 500ms, got " + unreachWaitF.getLong(null));

        MasqueH2Engine.resetStateForTest();
        MasqueH2Engine.setSuspendedForExternalVpn(true);
        check(MasqueH2Engine.start(null, 0), "MasqueH2Engine must bind loopback SOCKS5 for fail-fast test");
        int port = MasqueH2Engine.activePort();
        check(port > 0, "MasqueH2Engine boundPort must be > 0");
        try {
            // Case A: suspended for external VPN -> immediate 0x04 (<1000ms).
            long[] elapsed = new long[1];
            int repExt = performSocks5Connect(port, elapsed);
            check(repExt == 0x04, "SOCKS5 reply under suspendedForExternalVpn must be 0x04, got " + repExt);
            check(elapsed[0] < 1_000L,
                    "SOCKS5 fail-fast under suspendedForExternalVpn must finish <1000ms, took " + elapsed[0] + "ms");

            // Case B: suspended for WARP TUN -> immediate 0x04 (<1000ms).
            MasqueH2Engine.setSuspendedForWarpTun(true);
            MasqueH2Engine.setSuspendedForExternalVpn(false);
            int repWarp = performSocks5Connect(port, elapsed);
            check(repWarp == 0x04, "SOCKS5 reply under suspendedForWarpTun must be 0x04, got " + repWarp);
            check(elapsed[0] < 1_000L,
                    "SOCKS5 fail-fast under suspendedForWarpTun must finish <1000ms, took " + elapsed[0] + "ms");

            // Case C: UNREACHABLE without in-flight dial (nextReconnectAtMs in future) -> immediate 0x04 (<1000ms).
            Field stateF = MasqueH2Engine.class.getDeclaredField("state");
            Field nextReconnectF = MasqueH2Engine.class.getDeclaredField("nextReconnectAtMs");
            Field dialInFlightF = MasqueH2Engine.class.getDeclaredField("slot0DialInFlight");
            Field suspendedWarpF = MasqueH2Engine.class.getDeclaredField("suspendedForWarpTun");
            stateF.setAccessible(true);
            nextReconnectF.setAccessible(true);
            dialInFlightF.setAccessible(true);
            suspendedWarpF.setAccessible(true);

            long futureMs = System.currentTimeMillis() + 60_000L;
            nextReconnectF.setLong(engine, futureMs);
            dialInFlightF.setBoolean(engine, false);
            stateF.set(engine, MasqueH2Engine.State.UNREACHABLE);
            // Clear warpTun flag directly so handleWakePulse does not kick a live external dial.
            suspendedWarpF.setBoolean(engine, false);

            int repUnreachIdle = performSocks5Connect(port, elapsed);
            check(repUnreachIdle == 0x04,
                    "SOCKS5 reply in UNREACHABLE (no dial in flight) must be 0x04, got " + repUnreachIdle);
            check(elapsed[0] < 1_000L,
                    "SOCKS5 fail-fast in UNREACHABLE (idle) must finish <1000ms, took " + elapsed[0] + "ms");

            // Case D: UNREACHABLE with in-flight dial -> bounded by UNREACHABLE_CARRIER_WAIT_MS (<1000ms).
            dialInFlightF.setBoolean(engine, true);
            int repUnreachBusy = performSocks5Connect(port, elapsed);
            dialInFlightF.setBoolean(engine, false);
            check(repUnreachBusy == 0x04,
                    "SOCKS5 reply in UNREACHABLE (dial in flight) must be 0x04, got " + repUnreachBusy);
            check(elapsed[0] < 1_000L,
                    "SOCKS5 fail-fast in UNREACHABLE (dial in flight) must finish <1000ms, took " + elapsed[0] + "ms");
        } finally {
            MasqueH2Engine.stop();
            MasqueH2Engine.resetStateForTest();
        }
    }

    private static int performSocks5Connect(int port, long[] elapsedMsOut) throws IOException {
        long t0 = System.nanoTime();
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 1_000);
            s.setSoTimeout(2_000);
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();

            // Greeting: VER=5, NMETHODS=1, NO_AUTH=0
            out.write(new byte[]{0x05, 0x01, 0x00});
            out.flush();
            byte[] methodSel = readExact(in, 2);
            check(methodSel[0] == 0x05 && methodSel[1] == 0x00,
                    "SOCKS5 greeting must select NO_AUTH");

            // CONNECT 149.154.167.50:443
            out.write(new byte[]{
                    0x05, 0x01, 0x00, 0x01,
                    (byte) 149, (byte) 154, (byte) 167, 50,
                    0x01, (byte) 0xBB
            });
            out.flush();
            byte[] rep = readExact(in, 10);
            check(rep[0] == 0x05, "SOCKS5 reply must start with VER=5");
            elapsedMsOut[0] = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            return rep[1] & 0xFF;
        }
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) {
                throw new IOException("Unexpected EOF after " + off + "/" + len + " bytes");
            }
            off += n;
        }
        return buf;
    }

    private static void testMasqueH2EnginePhase1LegsTcpPhaseErrorAndV6Reset() throws Exception {
        MasqueH2Engine.resetStateForTest();
        Field instF = MasqueH2Engine.class.getDeclaredField("INSTANCE");
        Field lockedF = MasqueH2Engine.class.getDeclaredField("verifiedTlsModeLocked");
        Field lastEdgeF = MasqueH2Engine.class.getDeclaredField("lastWorkingEdgeIp");
        Field lastModeF = MasqueH2Engine.class.getDeclaredField("lastWorkingTlsMode");
        Field v6UnreachF = MasqueH2Engine.class.getDeclaredField("v6UnreachableForNetwork");
        for (Field f : new Field[]{instF, lockedF, lastEdgeF, lastModeF, v6UnreachF}) {
            f.setAccessible(true);
        }
        Object engine = instF.get(null);

        Method buildP1 = MasqueH2Engine.class.getDeclaredMethod(
                "buildPhase1Legs", String[].class, String.class, int.class);
        buildP1.setAccessible(true);

        String[] dualEdges = new String[]{"162.159.198.2", "2606:4700:103::"};

        // 1) Locked (lastWorkingEdgeIp, lastWorkingTlsMode) prioritized at t=0ms with unique (edge, mode).
        lockedF.setBoolean(engine, true);
        lastEdgeF.set(engine, "162.159.198.4");
        lastModeF.set(engine, MasqueTlsDialer.TlsMode.RECORD_SPLIT);
        v6UnreachF.setBoolean(engine, false);

        List<?> lockedLegs = (List<?>) buildP1.invoke(engine, dualEdges, "", 443);
        check(!lockedLegs.isEmpty(), "locked buildPhase1Legs must produce legs");
        check("162.159.198.4".equals(getField(lockedLegs.get(0), "edge"))
                        && getField(lockedLegs.get(0), "mode") == MasqueTlsDialer.TlsMode.RECORD_SPLIT
                        && getLongField(lockedLegs.get(0), "delayMs") == 0L,
                "locked buildPhase1Legs must put (lastWorkingEdgeIp, lastWorkingTlsMode) at t=0ms");
        Set<String> seenLockedPairs = new HashSet<>();
        for (Object leg : lockedLegs) {
            String key = getField(leg, "edge") + "|" + getField(leg, "mode");
            check(seenLockedPairs.add(key), "locked buildPhase1Legs must not duplicate leg " + key);
        }

        // Locked IPv6 edge skipped when v6UnreachableForNetwork == true.
        lastEdgeF.set(engine, "2606:4700:103::");
        lastModeF.set(engine, MasqueTlsDialer.TlsMode.NO_SNI);
        v6UnreachF.setBoolean(engine, true);
        List<?> lockedV4Fallback = (List<?>) buildP1.invoke(engine, dualEdges, "", 443);
        check(!lockedV4Fallback.isEmpty(), "locked fallback with v6Unreachable must produce IPv4 legs");
        for (Object leg : lockedV4Fallback) {
            check(Boolean.FALSE.equals(getField(leg, "ipv6")),
                    "locked buildPhase1Legs must omit IPv6 legs when v6UnreachableForNetwork=true");
        }
        check("162.159.198.2".equals(getField(lockedV4Fallback.get(0), "edge"))
                        && getLongField(lockedV4Fallback.get(0), "delayMs") == 0L,
                "v6Unreachable fallback must place IPv4 edge at t=0ms");

        // 2) Unlocked dual-stack Phase 1 includes PLAIN and RECORD_SPLIT without duplicating RECORD_SPLIT.
        lockedF.setBoolean(engine, false);
        lastEdgeF.set(engine, "");
        lastModeF.set(engine, MasqueTlsDialer.TlsMode.NO_SNI);
        v6UnreachF.setBoolean(engine, false);

        List<?> unlockedLegs = (List<?>) buildP1.invoke(engine, dualEdges, "", 443);
        check(unlockedLegs.size() == 6, "unlocked dual-stack Phase 1 must schedule 6 legs, got " + unlockedLegs.size());
        boolean hasPlain = false;
        boolean hasRecordSplit = false;
        int v4RecordSplitCount = 0;
        int v6RecordSplitCount = 0;
        for (Object leg : unlockedLegs) {
            Object edge = getField(leg, "edge");
            Object mode = getField(leg, "mode");
            if (mode == MasqueTlsDialer.TlsMode.PLAIN) hasPlain = true;
            if (mode == MasqueTlsDialer.TlsMode.RECORD_SPLIT) {
                hasRecordSplit = true;
                if ("162.159.198.2".equals(edge)) v4RecordSplitCount++;
                if ("2606:4700:103::".equals(edge)) v6RecordSplitCount++;
            }
        }
        check(hasPlain, "unlocked dual-stack Phase 1 must include PLAIN leg");
        check(hasRecordSplit, "unlocked dual-stack Phase 1 must include RECORD_SPLIT leg");
        check(v4RecordSplitCount == 1,
                "unlocked dual-stack Phase 1 must NOT duplicate RECORD_SPLIT on v4Edge (got " + v4RecordSplitCount + ")");
        check(v6RecordSplitCount <= 1,
                "unlocked dual-stack Phase 1 must NOT duplicate RECORD_SPLIT on v6Edge (got " + v6RecordSplitCount + ")");

        // Also check preferNativeOob=true source branch includes RECORD_SPLIT & PLAIN without duplicate RECORD_SPLIT.
        String h2Src = readText("colgram-core/src/main/java/org/colgram/core/net/MasqueH2Engine.java");
        String dualBranch = sliceBetween(h2Src,
                "if (!hasCustom && v6Edge != null && v4Edge != null && !v6Blocked)",
                "String edge = (!hasCustom && v6Blocked && v4Edge != null)");
        String oobEndMarker = "legs.add(new DialLeg(v4Edge, 443, MasqueTlsDialer.TlsMode.PLAIN, 650L, false));";
        String oobSub = sliceBetween(dualBranch, "if (preferNativeOob)", oobEndMarker) + oobEndMarker;
        String oobSplitFirst = sliceBetween(oobSub, "if (preferSplitOverOob)", "} else {");
        String oobElseFirst = sliceBetween(oobSub, "} else {", "legs.add(new DialLeg(v6Edge, 443, MasqueTlsDialer.TlsMode.NO_SNI, 350L, true));");
        check(oobSub.contains("MasqueTlsDialer.TlsMode.PLAIN")
                        && countOccurrences(oobSub, "MasqueTlsDialer.TlsMode.PLAIN") == 1
                        && countOccurrences(oobSplitFirst, "MasqueTlsDialer.TlsMode.RECORD_SPLIT") == 1
                        && countOccurrences(oobElseFirst, "MasqueTlsDialer.TlsMode.RECORD_SPLIT") == 1,
                "preferNativeOob Phase 1 branch must include one PLAIN and exactly one RECORD_SPLIT in each preferSplitOverOob sub-branch");

        // 3) isTcpPhaseError handles phase=native-oob (and rejects ProtectRejectedException cause).
        Method isTcpErrM = MasqueH2Engine.class.getDeclaredMethod("isTcpPhaseError", Throwable.class);
        isTcpErrM.setAccessible(true);
        check(Boolean.TRUE.equals(isTcpErrM.invoke(null, new IOException("phase=tcp edge=2606:4700:103:::443 ENETUNREACH"))),
                "isTcpPhaseError must return true for phase=tcp ");
        check(Boolean.TRUE.equals(isTcpErrM.invoke(null, new IOException("phase=native-oob edge=2606:4700:103:::443 ENETUNREACH"))),
                "isTcpPhaseError must return true for phase=native-oob ");
        check(Boolean.FALSE.equals(isTcpErrM.invoke(null,
                new IOException("phase=native-oob edge=2606:4700:103:::443",
                        new ColgramNativeDesync.ProtectRejectedException("denied")))),
                "isTcpPhaseError must return false when cause is ProtectRejectedException");
        check(Boolean.FALSE.equals(isTcpErrM.invoke(null, new IOException("phase=tls edge=2606:4700:103:::443 reset"))),
                "isTcpPhaseError must return false for phase=tls ");
        check(Boolean.FALSE.equals(isTcpErrM.invoke(null, new Object[]{null})),
                "isTcpPhaseError(null) must return false");

        // 4) v6UnreachableForNetwork resets on handover (transport change, handle change, unsuspend).
        v6UnreachF.setBoolean(engine, true);
        List<?> blockedV6Legs = (List<?>) buildP1.invoke(engine, dualEdges, "", 443);
        for (Object leg : blockedV6Legs) {
            check(Boolean.FALSE.equals(getField(leg, "ipv6")),
                    "buildPhase1Legs must skip IPv6 when v6UnreachableForNetwork=true");
        }
        MasqueH2Engine.onNetworkChanged(true, true, true);
        check(!v6UnreachF.getBoolean(engine),
                "v6UnreachableForNetwork must reset to false on Wi-Fi->cellular handover");

        v6UnreachF.setBoolean(engine, true);
        MasqueH2Engine.onNetworkChanged(true, true, true);
        check(!v6UnreachF.getBoolean(engine),
                "v6UnreachableForNetwork must reset to false on same-transport handle handover");

        v6UnreachF.setBoolean(engine, true);
        MasqueH2Engine.setSuspendedForExternalVpn(true);
        MasqueH2Engine.setSuspendedForExternalVpn(false);
        check(!v6UnreachF.getBoolean(engine),
                "v6UnreachableForNetwork must reset to false when external VPN suspension ends");
    }

    private static void testColgramProxyManagerVpnAndLockContracts() throws Exception {
        // 1) telegramDirectlyReachable() MUST NOT be synchronized on ColgramProxyManager.class monitor.
        Method tdrM = ColgramProxyManager.class.getDeclaredMethod("telegramDirectlyReachable");
        check(!Modifier.isSynchronized(tdrM.getModifiers()),
                "ColgramProxyManager.telegramDirectlyReachable() must NOT be synchronized on class monitor");

        Field probeLockF = ColgramProxyManager.class.getDeclaredField("DIRECT_ROUTE_PROBE_LOCK");
        Field refreshInFlightF = ColgramProxyManager.class.getDeclaredField("directRouteRefreshInFlight");
        probeLockF.setAccessible(true);
        refreshInFlightF.setAccessible(true);
        check(probeLockF.get(null) != null, "DIRECT_ROUTE_PROBE_LOCK must be non-null dedicated lock");
        check(refreshInFlightF.get(null) instanceof AtomicBoolean,
                "directRouteRefreshInFlight must be an AtomicBoolean");

        String pmSrc = readText("colgram-core/src/main/java/org/colgram/core/ColgramProxyManager.java");

        String directRouteBlock = sliceBetween(pmSrc,
                "private static final Object DIRECT_ROUTE_PROBE_LOCK",
                "return probeDirectRouteBlocking();");
        check(directRouteBlock.contains("synchronized (DIRECT_ROUTE_PROBE_LOCK)"),
                "probeDirectRouteBlocking must synchronize on DIRECT_ROUTE_PROBE_LOCK");
        check(directRouteBlock.contains("triggerDirectRouteProbeAsync()")
                        && directRouteBlock.contains("if (isOnMainThread())"),
                "telegramDirectlyReachable must trigger async refresh when called on main thread");

        // 2) hasSystemVpn TTL <= 2s (2_000L, NOT 20_000L).
        String hasSysVpnBlock = sliceBetween(pmSrc,
                "private static boolean hasSystemVpn(Context context)",
                "// Exclude Colgram's own whole-device local DPI TUN");
        check(hasSysVpnBlock.contains("< 2_000L") && !hasSysVpnBlock.contains("< 20_000L"),
                "hasSystemVpn cache TTL must be <= 2s (2_000L, never 20_000L)");

        // 3) onLost clears VPN state promptly without 2s stall when non-VPN active.
        String onLostBlock = sliceBetween(pmSrc,
                "public void onLost(Network network)",
                "long handle = networkHandleOf(network);");
        check(onLostBlock.contains("clearStaleThirdPartyVpnIfConfirmedOff()")
                        && onLostBlock.contains("refreshActivePhysicalNetworkForV2(manager)")
                        && onLostBlock.contains("completeV2ThirdPartyVpnOffRecovery(manager, \"lost\")"),
                "onLost must promptly clear stale VPN state & run completeV2ThirdPartyVpnOffRecovery when non-VPN active");

        // 4) recheckBypassListener clears lastSystemVpnCheckedAtMs = 0L & self-heals.
        String recheckBlock = sliceBetween(pmSrc,
                "public static void recheckBypassListener()",
                "localRouteUnavailableUntil = 0L;");
        check(recheckBlock.contains("lastSystemVpnCheckedAtMs = 0L;"),
                "recheckBypassListener must clear lastSystemVpnCheckedAtMs = 0L");
        check(countOccurrences(recheckBlock, "reconcileLiveExternalVpnState(appContext, true)") >= 2,
                "recheckBypassListener must self-heal external VPN state in both V2 and non-V2 paths");

        // 5) handleThirdPartyVpnTransitionOffCallback suspends MasqueH2Engine on VPN ON & unsuspends on VPN OFF.
        String transBlock = sliceBetween(pmSrc,
                "private static void handleThirdPartyVpnTransitionOffCallback(",
                "static Object register(final ConnectivityManager manager)");
        check(transBlock.contains("MasqueH2Engine.setSuspendedForExternalVpn(true)"),
                "handleThirdPartyVpnTransitionOffCallback must suspend MasqueH2Engine on external VPN ON");
        check(transBlock.contains("completeV2ThirdPartyVpnOffRecovery(manager, trigger)"),
                "handleThirdPartyVpnTransitionOffCallback must call completeV2ThirdPartyVpnOffRecovery on VPN OFF");

        String offRecoveryBlock = sliceBetween(pmSrc,
                "private static void completeV2ThirdPartyVpnOffRecovery(",
                "private static void scheduleThirdPartyVpnTransitionRetry(");
        check(offRecoveryBlock.contains("MasqueH2Engine.setSuspendedForExternalVpn(false)"),
                "completeV2ThirdPartyVpnOffRecovery must unsuspend MasqueH2Engine on external VPN OFF");

        // 6) onOverlayTransportChanged has V2 branch without lastThirdPartyVpnActive = false.
        String overlayBlock = sliceBetween(pmSrc,
                "public static void onOverlayTransportChanged(Context context, long routeEpoch)",
                "ConnectionsManager.onRequestNewServerIpAndPort");
        check(overlayBlock.contains("if (isNetPulseV2())"),
                "onOverlayTransportChanged must contain dedicated V2 branch");
        check(!overlayBlock.contains("lastThirdPartyVpnActive = false"),
                "onOverlayTransportChanged must NOT force lastThirdPartyVpnActive = false");
    }

    private static void testColgramMasqueVpnServiceContracts() throws Exception {
        Field maxInitRetriesF = ColgramMasqueVpnService.class.getDeclaredField("MAX_INITIAL_STARTUP_RETRIES");
        Field dialTimeoutF = ColgramMasqueVpnService.class.getDeclaredField("V2_EDGE_DIAL_TIMEOUT_MS");
        Field pingTimeoutF = ColgramMasqueVpnService.class.getDeclaredField("V2_POST_OPEN_PING_TIMEOUT_MS");
        Field p1BudgetF = ColgramMasqueVpnService.class.getDeclaredField("V2_PHASE1_RACE_BUDGET_MS");
        Field hintEdgeExtraF = ColgramMasqueVpnService.class.getDeclaredField("EXTRA_HINT_EDGE_IP");
        Field hintModeExtraF = ColgramMasqueVpnService.class.getDeclaredField("EXTRA_HINT_TLS_MODE");
        for (Field f : new Field[]{maxInitRetriesF, dialTimeoutF, pingTimeoutF, p1BudgetF,
                hintEdgeExtraF, hintModeExtraF}) {
            f.setAccessible(true);
        }

        check(maxInitRetriesF.getInt(null) == 1,
                "MAX_INITIAL_STARTUP_RETRIES must be 1, got " + maxInitRetriesF.getInt(null));
        check(dialTimeoutF.getInt(null) == 2_500,
                "V2_EDGE_DIAL_TIMEOUT_MS must be 2500, got " + dialTimeoutF.getInt(null));
        check(pingTimeoutF.getLong(null) == 1_800L,
                "V2_POST_OPEN_PING_TIMEOUT_MS must be 1800L, got " + pingTimeoutF.getLong(null));
        check(p1BudgetF.getLong(null) == 4_500L,
                "V2_PHASE1_RACE_BUDGET_MS must be 4500L, got " + p1BudgetF.getLong(null));
        check("extra_hint_edge_ip".equals(hintEdgeExtraF.get(null)),
                "EXTRA_HINT_EDGE_IP must equal 'extra_hint_edge_ip'");
        check("extra_hint_tls_mode".equals(hintModeExtraF.get(null)),
                "EXTRA_HINT_TLS_MODE must equal 'extra_hint_tls_mode'");

        // Behavioral check on ColgramMasqueVpnService.isTcpPhaseError(Throwable).
        Method vpnTcpErrM = ColgramMasqueVpnService.class.getDeclaredMethod("isTcpPhaseError", Throwable.class);
        vpnTcpErrM.setAccessible(true);
        check(Boolean.TRUE.equals(vpnTcpErrM.invoke(null, new IOException("phase=native-oob ENETUNREACH"))),
                "ColgramMasqueVpnService.isTcpPhaseError must accept phase=native-oob ");
        check(Boolean.FALSE.equals(vpnTcpErrM.invoke(null, new IOException("phase=native-oob ProtectRejected"))),
                "ColgramMasqueVpnService.isTcpPhaseError must exclude ProtectRejected");
        check(Boolean.FALSE.equals(vpnTcpErrM.invoke(null, new IOException("phase=native-oob NetworkBind"))),
                "ColgramMasqueVpnService.isTcpPhaseError must exclude NetworkBind");

        String vpnSrc = readText("colgram-core/src/main/java/org/colgram/core/ColgramMasqueVpnService.java");

        // bootstrapV2 uses loadOrEnrol (not loadOrUpgradeIpv6) and preserves RECONNECTING on retryAttempt > 0.
        String bootstrapV2Block = sliceBetween(vpnSrc,
                "private void bootstrapV2(long attempt, int retryAttempt)",
                "private static String nativeFailure()");
        check(bootstrapV2Block.contains("MasqueIdentityStore.loadOrEnrol("),
                "bootstrapV2 must call MasqueIdentityStore.loadOrEnrol");
        check(!bootstrapV2Block.contains("MasqueIdentityStore.loadOrUpgradeIpv6("),
                "bootstrapV2 must NOT block on MasqueIdentityStore.loadOrUpgradeIpv6");
        check(bootstrapV2Block.contains("scheduleAsyncV2Ipv6Upgrade("),
                "bootstrapV2 must defer IPv6 identity upgrade asynchronously");
        check(bootstrapV2Block.contains("report(retryAttempt > 0 ? ColgramWarpState.RECONNECTING : ColgramWarpState.STARTING"),
                "bootstrapV2 must preserve RECONNECTING state when retryAttempt > 0");
        check(countOccurrences(vpnSrc,
                "report(retryAttempt > 0 ? ColgramWarpState.RECONNECTING : ColgramWarpState.STARTING") >= 2,
                "both bootstrap paths must preserve RECONNECTING on retryAttempt > 0");

        // SDK < 33 IPv6 guard (unconditional on SDK < 33, regardless of TLS mode).
        check(bootstrapV2Block.contains("boolean legacyV6EdgeNeedsUncaptured = edgeIsIpv6")
                        && bootstrapV2Block.contains("android.os.Build.VERSION.SDK_INT < 33;")
                        && bootstrapV2Block.contains("if (legacyV6EdgeNeedsUncaptured)")
                        && bootstrapV2Block.contains("edgeOnUncapturedV6 = true;"),
                "bootstrapV2 must guard unexcluded IPv6 route on SDK < 33 for all TLS modes");

        // lastPhysicalHandle = -1L reset in both onStartCommand and stopTunnel.
        String onStartBlock = sliceBetween(vpnSrc,
                "public int onStartCommand(Intent intent, int flags, int startId)",
                "private synchronized void scheduleReconnect(");
        check(onStartBlock.contains("lastPhysicalHandle = -1L;"),
                "onStartCommand must reset lastPhysicalHandle = -1L");
        check(onStartBlock.contains("intent.getStringExtra(EXTRA_HINT_EDGE_IP)")
                        && onStartBlock.contains("intent.getStringExtra(EXTRA_HINT_TLS_MODE)"),
                "onStartCommand must ingest EXTRA_HINT_EDGE_IP and EXTRA_HINT_TLS_MODE");

        String stopTunnelBlock = sliceBetween(vpnSrc,
                "private synchronized void stopTunnel()",
                "private void ensureNotificationChannel()");
        check(stopTunnelBlock.contains("lastPhysicalHandle = -1L;"),
                "stopTunnel must reset lastPhysicalHandle = -1L");

        // findBestPhysicalNetwork prefers validated non-captive networks.
        String findBestBlock = sliceBetween(vpnSrc,
                "private static android.net.Network findBestPhysicalNetwork(",
                "private synchronized void stopTunnel()");
        check(findBestBlock.contains("NET_CAPABILITY_VALIDATED")
                        && findBestBlock.contains("!caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)")
                        && findBestBlock.contains("if (validated && nonCaptive)")
                        && findBestBlock.contains("score += 10_000;"),
                "findBestPhysicalNetwork must strongly prefer validated non-captive networks");
    }

    private static void testColgramWarpMasqueTunnelContracts() throws Exception {
        Field timeoutF = ColgramWarpMasqueTunnel.class.getDeclaredField("ATTEMPT_TIMEOUT_MS");
        timeoutF.setAccessible(true);
        check(timeoutF.getLong(null) == 32_000L,
                "ColgramWarpMasqueTunnel.ATTEMPT_TIMEOUT_MS must be 32000L, got " + timeoutF.getLong(null));

        // Behavioral: unconditional setSuspendedForWarpTun(false) when !isUp().
        MasqueH2Engine.resetStateForTest();
        ColgramWarpMasqueTunnel.resetForTest();
        MasqueH2Engine.setSuspendedForWarpTun(true);
        check(MasqueH2Engine.isSuspendedForWarpTun(), "precondition: suspendedForWarpTun must be true");
        check(!ColgramWarpMasqueTunnel.isUp(), "isUp() must be false after resetForTest()");
        check(!MasqueH2Engine.isSuspendedForWarpTun(),
                "ColgramWarpMasqueTunnel.isUp() must unconditionally clear suspendedForWarpTun when !isUp()");

        MasqueH2Engine.setSuspendedForWarpTun(true);
        check(!ColgramWarpMasqueTunnel.verifyLiveStateOnWake(null, false),
                "verifyLiveStateOnWake must return false when not UP");
        check(!MasqueH2Engine.isSuspendedForWarpTun(),
                "verifyLiveStateOnWake must unconditionally clear suspendedForWarpTun when !isUp()");

        // Zombie UP state (process dead + VPN down) must also clear suspendedForWarpTun.
        ColgramWarpMasqueTunnel.setTestClockAndLiveness(10_000L, false, false);
        ColgramWarpMasqueTunnel.simulateStateForTest(ColgramWarpState.UP, 9_500L, 4242, null, null);
        MasqueH2Engine.setSuspendedForWarpTun(true);
        check(!ColgramWarpMasqueTunnel.verifyLiveState(null, true),
                "verifyLiveState must return false for dead zombie UP state");
        check(!MasqueH2Engine.isSuspendedForWarpTun(),
                "verifyLiveState must clear suspendedForWarpTun when zombie UP is invalidated");
        ColgramWarpMasqueTunnel.resetForTest();

        // Source checks: warm hints passed into start(), timeout calls ColgramMasqueVpnService.stop (ACTION_STOP).
        String wmtSrc = readText("colgram-core/src/main/java/org/colgram/core/ColgramWarpMasqueTunnel.java");
        String startBlock = sliceBetween(wmtSrc,
                "public static void bringUp(Context ctx, long routeEpoch)",
                "private static boolean deviceWideRequested(");
        check(startBlock.contains("MasqueH2Engine.getLastWorkingEdgeIp()")
                        && startBlock.contains("MasqueH2Engine.getLastWorkingTlsMode()")
                        && startBlock.contains("finalHintEdge, finalHintMode"),
                "ColgramWarpMasqueTunnel.bringUp must forward MasqueH2Engine warm edge/mode hints");
        check(startBlock.contains("if (android.os.SystemClock.elapsedRealtime() >= deadline)")
                        && startBlock.contains("ColgramMasqueVpnService.stop(stopCtx)"),
                "ColgramWarpMasqueTunnel.bringUp timeout must stop ColgramMasqueVpnService");

        String vpnSrc = readText("colgram-core/src/main/java/org/colgram/core/ColgramMasqueVpnService.java");
        String stopMethodBlock = sliceBetween(vpnSrc,
                "public static void stop(Context context)",
                "@Override public void onCreate()");
        check(stopMethodBlock.contains(".setAction(ACTION_STOP)"),
                "ColgramMasqueVpnService.stop must dispatch ACTION_STOP");
    }

    private static void testColgramWarpTunnelLibboxCollisionGuard() throws Exception {
        // Blocks libwg-go after libbox on 32-bit ARM (and any ABI when libbox is already mapped).
        check(ColgramWarpTunnel.shouldBlockWireguardForLibboxCollision(false, true, true),
                "must block libwg-go after libbox on 32-bit ARM");
        check(ColgramWarpTunnel.shouldBlockWireguardForLibboxCollision(false, true, false),
                "must block libwg-go after libbox when WireGuard is not already ready");
        check(!ColgramWarpTunnel.shouldBlockWireguardForLibboxCollision(true, true, true),
                "must NOT block when wireguardAlreadyReady == true");
        check(!ColgramWarpTunnel.shouldBlockWireguardForLibboxCollision(false, false, true),
                "must NOT block when libboxLoaded == false (32-bit ARM)");
        check(!ColgramWarpTunnel.shouldBlockWireguardForLibboxCollision(false, false, false),
                "must NOT block when libboxLoaded == false (64-bit)");

        String wtSrc = readText("colgram-core/src/main/java/org/colgram/core/ColgramWarpTunnel.java");
        String wgBlock = sliceBetween(wtSrc,
                "private static void bringUpWireGuard(Context ctx)",
                "if (!ColgramWarp.isRegistered())");
        check(wgBlock.contains("shouldBlockWireguardForLibboxCollision(wireguardGoReady, isLibboxLoadedInCurrentProcess(), arm32)"),
                "bringUpWireGuard must enforce shouldBlockWireguardForLibboxCollision before loading WireGuard");
    }

    private static void testMasqueIdentityStoreContracts() throws Exception {
        Field waveSizeF = MasqueIdentityStore.class.getDeclaredField("API_RACE_WAVE_SIZE");
        Field staggerF = MasqueIdentityStore.class.getDeclaredField("API_RACE_STAGGER_MS");
        waveSizeF.setAccessible(true);
        staggerF.setAccessible(true);
        check(waveSizeF.getInt(null) == 3,
                "MasqueIdentityStore.API_RACE_WAVE_SIZE must be 3, got " + waveSizeF.getInt(null));
        long[] stagger = (long[]) staggerF.get(null);
        check(stagger != null && stagger.length == 3 && stagger[0] == 0L && stagger[1] == 0L && stagger[2] == 0L,
                "MasqueIdentityStore.API_RACE_STAGGER_MS must be {0, 0, 0} for parallel DPI-resistant enrolment");

        // Behavioral: buildApiModesForLane produces distinct lead modes per lane without duplicates.
        Method laneModesM = MasqueIdentityStore.class.getDeclaredMethod(
                "buildApiModesForLane",
                String.class,
                MasqueIdentityStore.ProtectSocket.class,
                int.class,
                String.class,
                MasqueTlsDialer.TlsMode.class);
        laneModesM.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<MasqueTlsDialer.TlsMode> lane0 = (List<MasqueTlsDialer.TlsMode>) laneModesM.invoke(null, "8.47.69.0", null, 0, null, null);
        @SuppressWarnings("unchecked")
        List<MasqueTlsDialer.TlsMode> lane1 = (List<MasqueTlsDialer.TlsMode>) laneModesM.invoke(null, "8.6.112.0", null, 1, null, null);
        check(!lane0.isEmpty() && lane0.get(0) == MasqueTlsDialer.TlsMode.PLAIN,
                "lane 0 must lead with PLAIN");
        check(!lane1.isEmpty() && lane1.get(0) == MasqueTlsDialer.TlsMode.RECORD_SPLIT,
                "lane 1 must lead with RECORD_SPLIT");
        check(new HashSet<>(lane0).size() == lane0.size() && new HashSet<>(lane1).size() == lane1.size(),
                "buildApiModesForLane must not produce duplicate TLS modes");

        // Behavioral: pre-cancelled loadOrEnrol fails fast with phase=cancelled IOException.
        MasqueIdentityStore.clearCached(null);
        boolean gotCancelled = false;
        try {
            MasqueIdentityStore.loadOrEnrol(
                    null,
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
                    null,
                    new AtomicBoolean(true),
                    null);
        } catch (IOException expected) {
            gotCancelled = expected.getMessage() != null && expected.getMessage().contains("phase=cancelled");
        }
        check(gotCancelled, "loadOrEnrol with cancelled=true must fail fast with phase=cancelled IOException");

        // Source checks: .commit() (zero .apply()), ColgramConfig.safeGetString, parallel API wave.
        String idSrc = readText("colgram-core/src/main/java/org/colgram/core/net/MasqueIdentityStore.java");
        check(!idSrc.contains(".apply()"), "MasqueIdentityStore must use .commit(), never .apply()");
        check(countOccurrences(idSrc, ".commit()") >= 2,
                "MasqueIdentityStore must call .commit() in both persistIdentity and clearPrefsKeys");

        String readPrefsBlock = sliceBetween(idSrc,
                "private static Identity readIdentityFromPrefs(",
                "private static void persistIdentity(");
        check(countOccurrences(readPrefsBlock, "ColgramConfig.safeGetString(") == 5,
                "readIdentityFromPrefs must read all 5 identity keys via ColgramConfig.safeGetString");
        check(!readPrefsBlock.contains("prefs.getString("),
                "readIdentityFromPrefs must NOT call raw prefs.getString");

        String apiBlock = sliceBetween(idSrc,
                "private static ApiCallResult callCloudflareApiWithWinner(",
                "private static String callCloudflareApiSingleAttempt(");
        check(apiBlock.contains("maxLanesPerWave = allowParallelWave ? API_RACE_WAVE_SIZE : 1")
                        && apiBlock.contains("waveStart += maxLanesPerWave")
                        && apiBlock.contains("CountDownLatch waveDone")
                        && apiBlock.contains("new Thread[laneCount]")
                        && apiBlock.contains("masque-enrol-"),
                "callCloudflareApi must race Cloudflare API IPs in parallel waves (and step by maxLanesPerWave in BG)");
    }

    private static void testNativeDesyncCarrierAndSoExports() throws Exception {
        // 1) NetworkBindException extends IOException & preserves message.
        ColgramNativeDesync.NetworkBindException nbe =
                new ColgramNativeDesync.NetworkBindException("bind-failed-42");
        check(nbe instanceof IOException && "bind-failed-42".equals(nbe.getMessage()),
                "ColgramNativeDesync.NetworkBindException must extend IOException and preserve message");

        // 2) NativeSocket.protectFd(FdProtector) & nativeProtectHandle JNI declaration.
        Method protectFdM = ColgramNativeDesync.NativeSocket.class.getMethod(
                "protectFd", ColgramNativeDesync.FdProtector.class);
        check(protectFdM.getReturnType() == boolean.class,
                "NativeSocket.protectFd(FdProtector) must return boolean");

        Method nativeProtectM = ColgramNativeDesync.class.getDeclaredMethod(
                "nativeProtectHandle", long.class, ColgramNativeDesync.FdProtector.class);
        check(Modifier.isNative(nativeProtectM.getModifiers()) && nativeProtectM.getReturnType() == boolean.class,
                "ColgramNativeDesync.nativeProtectHandle must be a native boolean method");

        // 3) MasqueH2Carrier.tryProtectRawSocket wires NativeSocket.protectFd.
        String carrierSrc = readText("colgram-core/src/main/java/org/colgram/core/net/MasqueH2Carrier.java");
        String protectBlock = sliceBetween(carrierSrc,
                "public boolean tryProtectRawSocket(",
                "return protector.protect(rawSocket);");
        check(protectBlock.contains("rawSocket instanceof org.colgram.core.ColgramNativeDesync.NativeSocket")
                        && protectBlock.contains("protector.supportsFdProtect()")
                        && protectBlock.contains(".protectFd(protector::protectFd)"),
                "MasqueH2Carrier.tryProtectRawSocket must protect NativeSocket via protectFd(protector::protectFd)");

        // 4) colgram_desync.c exports nativeProtectHandle and returns -2 on network bind rejection.
        String cSrc = readText("colgram-core/src/main/cpp/colgram_desync.c");
        check(cSrc.contains("Java_org_colgram_core_ColgramNativeDesync_nativeProtectHandle("),
                "colgram_desync.c must define Java_org_colgram_core_ColgramNativeDesync_nativeProtectHandle");
        check(cSrc.contains("try_bind_sock_network(fd, (int64_t)networkHandle) != 0")
                        && cSrc.contains("return -2;"),
                "colgram_desync.c must close fd and return -2 when try_bind_sock_network fails");

        String desyncSrc = readText("colgram-core/src/main/java/org/colgram/core/ColgramNativeDesync.java");
        check(desyncSrc.contains("if (handle == -2L)")
                        && desyncSrc.contains("throw new NetworkBindException("),
                "ColgramNativeDesync.connect must translate handle == -2L into NetworkBindException");

        // 5) All 4 prebuilt libcolgramdesync.so ABIs export nativeProtectHandle.
        byte[] exportSymbol = "Java_org_colgram_core_ColgramNativeDesync_nativeProtectHandle"
                .getBytes(StandardCharsets.US_ASCII);
        for (String abi : new String[]{"arm64-v8a", "armeabi-v7a", "x86", "x86_64"}) {
            byte[] soBytes = Files.readAllBytes(
                    Paths.get("colgram-core/src/main/jniLibs/" + abi + "/libcolgramdesync.so"));
            check(containsBytes(soBytes, exportSymbol),
                    "libcolgramdesync.so (" + abi + ") must export nativeProtectHandle");
        }
    }

    private static void testUiFixesAndSafeGetters() throws Exception {
        // 1) ColgramSettingsActivity.java
        String settingsSrc = readText("scripts/templates/ColgramSettingsActivity.java");
        String vpnActiveBlock = sliceBetween(settingsSrc,
                "private boolean isAndroidVpnActive()",
                "private void showWarpRelayDialog()");
        check(vpnActiveBlock.contains("try {")
                        && vpnActiveBlock.contains("catch (Throwable ignored)")
                        && vpnActiveBlock.contains("return false;"),
                "ColgramSettingsActivity.isAndroidVpnActive() must wrap ConnectivityManager lookup in try/catch");

        check(settingsSrc.contains("private void verifyWarpLiveStateAsync(Context ctx)"),
                "ColgramSettingsActivity must define verifyWarpLiveStateAsync");
        check(countOccurrences(settingsSrc, "verifyWarpLiveStateAsync(") >= 3,
                "ColgramSettingsActivity must call verifyWarpLiveStateAsync from buildVisibleNetworkState & toggleWarp");
        check(countOccurrences(settingsSrc, "ColgramWarpTunnel.verifyLiveState(") == 1,
                "ColgramSettingsActivity must only call ColgramWarpTunnel.verifyLiveState inside verifyWarpLiveStateAsync");
        check(!settingsSrc.contains("setHasStableIds(true)"),
                "ColgramSettingsActivity ListAdapter must NOT call setHasStableIds(true)");
        check(settingsSrc.contains("!ColgramConfig.isNetPulseMobileV2Enabled()")
                        && sliceBetween(settingsSrc,
                        "if (!org.colgram.core.ColgramMasqueNative.isAvailableForProbe()",
                        "ColgramWarp.register(").contains("!ColgramConfig.isNetPulseMobileV2Enabled()"),
                "ColgramSettingsActivity must guard ColgramWarp.register() with !ColgramConfig.isNetPulseMobileV2Enabled()");
        check(settingsSrc.contains("Внешний VPN активен · локальный обход на паузе")
                        && settingsSrc.contains("Внешний VPN активен — локальный обход на паузе"),
                "ColgramSettingsActivity must show external-VPN paused status text");

        // 2) ProxyListWarpControls.java.inc
        String plControlsSrc = readText("scripts/templates/ProxyListWarpControls.java.inc");
        check(countOccurrences(plControlsSrc, "ColgramProxyManager.hasExternalSystemVpn(") >= 2
                        && plControlsSrc.contains("Внешний VPN активен · локальный обход на паузе"),
                "ProxyListWarpControls.java.inc must show external-VPN paused status");
        check(sliceBetween(plControlsSrc,
                "if (!org.colgram.core.ColgramMasqueNative.isAvailableForProbe()",
                "ColgramWarp.register(").contains("!org.colgram.core.ColgramConfig.isNetPulseMobileV2Enabled()"),
                "ProxyListWarpControls.java.inc must skip ColgramWarp.register() when NetPulse V2 is enabled");

        // 3) cg36_warp_ui_patches.py
        String cg36Src = readText("scripts/cg36_warp_ui_patches.py");
        check(cg36Src.contains("synchronized (SharedConfig.proxyList)")
                        && cg36Src.contains("snapshot = new java.util.ArrayList<>(SharedConfig.proxyList)"),
                "cg36_warp_ui_patches.py must snapshot SharedConfig.proxyList under synchronized lock");
        check(cg36Src.contains("org.colgram.core.net.MasqueH2Engine.getState()")
                        && cg36Src.contains("MasqueH2Engine.State.UNREACHABLE")
                        && cg36Src.contains("MasqueH2Engine.State.OFFLINE"),
                "cg36_warp_ui_patches.py must drive V2 hero banner from MasqueH2Engine.getState()");

        // 4) ColgramUiKit.java omits 127.0.0.1: when detached or under external VPN.
        String uiKitSrc = readText("scripts/templates/ColgramUiKit.java");
        check(uiKitSrc.contains("localRouteDetached = route == null;")
                        && uiKitSrc.contains("bound && port > 0 && !externalVpn && !localRouteDetached ? (\" · 127.0.0.1:\" + port) : \"\""),
                "ColgramUiKit.java must omit 127.0.0.1:<port> when detached or under external VPN");

        // 5) safeGet* migrations across ColgramWarp, ColgramOptimizer, ColgramCallRoutes, ColgramGuideSheet, ColgramDpiBypass.
        check(readText("colgram-core/src/main/java/org/colgram/core/ColgramWarp.java")
                        .contains("ColgramConfig.safeGetInt(")
                        && readText("colgram-core/src/main/java/org/colgram/core/ColgramWarp.java")
                        .contains("ColgramConfig.safeGetString("),
                "ColgramWarp.java must use ColgramConfig.safeGet*");
        check(readText("colgram-core/src/main/java/org/colgram/core/ColgramOptimizer.java")
                        .contains("ColgramConfig.safeGetInt("),
                "ColgramOptimizer.java must use ColgramConfig.safeGetInt");
        check(readText("scripts/templates/ColgramCallRoutes.java")
                        .contains("ColgramConfig.safeGetString(")
                        && readText("scripts/templates/ColgramCallRoutes.java")
                        .contains("ColgramConfig.safeGetBoolean("),
                "ColgramCallRoutes.java must use ColgramConfig.safeGet*");
        check(readText("scripts/templates/ColgramGuideSheet.java")
                        .contains("ColgramConfig.safeGetBoolean("),
                "ColgramGuideSheet.java must use ColgramConfig.safeGetBoolean");
        String dpiSrc = readText("colgram-core/src/main/java/org/colgram/core/ColgramDpiBypass.java");
        check(dpiSrc.contains("ColgramConfig.safeGetInt(")
                        && dpiSrc.contains("ColgramConfig.safeGetBoolean(")
                        && dpiSrc.contains("ColgramConfig.safeGetLong("),
                "ColgramDpiBypass.java must use ColgramConfig.safeGet*");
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

    private static String readText(String relPath) throws IOException {
        return Files.readString(Paths.get(relPath), StandardCharsets.UTF_8);
    }

    private static String sliceBetween(String src, String startMarker, String endMarker) {
        int s = src.indexOf(startMarker);
        check(s >= 0, "start marker not found: " + startMarker);
        int e = src.indexOf(endMarker, s + startMarker.length());
        check(e > s, "end marker not found after '" + startMarker + "': " + endMarker);
        return src.substring(s, e);
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    private static boolean containsBytes(byte[] haystack, byte[] needle) {
        if (needle.length == 0 || haystack.length < needle.length) return false;
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return true;
        }
        return false;
    }
}
