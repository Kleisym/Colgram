package org.colgram.core;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;

/**
 * Pure-JVM regression suite for CG55:
 * 1) WARP V2 dual-stack Phase 1 race (primary IPv4 + native IPv6 2606:4700:103::) & NO_SNI-first.
 * 2) WARP V2 edgeOnUncapturedV6 loop guard & activeRaceSockets immediate abort.
 * 3) MasqueH2Engine pre-accept post-open H2 PING verification & slot=1 backoff protection.
 * 4) ColgramDpiBypass bounded queued systemWideHandshakePool (eliminates startup burst rejections).
 * 5) ProxyListActivity short route label ("Обход DPI") & grammar fix.
 */
public final class ColgramCg55RegressionTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg55RegressionTest FAIL [" + checks + "]: " + msg);
        }
    }

    public static void main(String[] args) throws Exception {
        testWarpV2DualStackPhase1Race();
        testMasqueH2EngineProbeAndBackoff();
        testSystemWideHandshakePoolQueue();
        testUiLabelsAndGrammar();
        System.out.println("ColgramCg55RegressionTest PASSED (" + checks + " checks)");
    }

    private static void testWarpV2DualStackPhase1Race() throws Exception {
        String[] edges = new String[]{
                "162.159.198.2", "162.159.198.3", "162.159.198.4", "162.159.198.5", "2606:4700:103::"
        };
        String[] p1 = ColgramMasqueVpnService.selectV2Phase1Edges(edges, "");
        check(p1.length == 2, "dual-stack Phase 1 must select 2 edges");
        check("162.159.198.2".equals(p1[0]), "Phase 1 edge 0 must keep primary rotated IPv4");
        check("2606:4700:103::".equals(p1[1]), "Phase 1 edge 1 must select native IPv6 2606:4700:103::");

        String[] custom = ColgramMasqueVpnService.selectV2Phase1Edges(new String[]{"1.2.3.4", "2606:4700:103::"}, "1.2.3.4");
        check(custom.length == 1 && "1.2.3.4".equals(custom[0]), "custom host override must race only custom host");

        String[] v6First = ColgramMasqueVpnService.selectV2Phase1Edges(
                new String[]{"2606:4700:103::", "162.159.198.2"}, "");
        check(Arrays.equals(v6First, new String[]{"2606:4700:103::", "162.159.198.2"}),
                "IPv6-first edge list must keep IPv4 fallback as second racer");

        String vpnSvc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramMasqueVpnService.java"),
                StandardCharsets.UTF_8);
        check(vpnSvc.contains("raceV2Edges("), "bootstrapV2 must race Phase 1 edges in parallel");
        check(vpnSvc.contains("edgeOnUncapturedV6"), "bootstrapV2 must guard uncaptured IPv6 carrier sockets");
        check(vpnSvc.contains("activeRaceSockets"), "abortActiveDialSockets must cancel active race sockets");
        int noSniIdx = vpnSvc.indexOf("TlsMode.NO_SNI,");
        int nativeOobIdx = vpnSvc.indexOf("TlsMode.NATIVE_OOB_SPLIT,");
        check(noSniIdx > 0 && nativeOobIdx > noSniIdx, "bootstrapV2 must try NO_SNI before NATIVE_OOB_SPLIT");
    }

    private static void testMasqueH2EngineProbeAndBackoff() throws Exception {
        String engineSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/net/MasqueH2Engine.java"),
                StandardCharsets.UTF_8);
        check(engineSrc.contains(".verifyPostOpenPingBlocking(2_500L)") && engineSrc.contains("async-ping slot="),
                "MasqueH2Engine must verify H2 PING asynchronously after opening carrier (CG73 non-blocking cold start)");
        check(engineSrc.contains("\"zero-rx-probe-failed\""),
                "MasqueH2Engine must reject blackholed CONNECT 200 carriers");
        check(engineSrc.contains("liveSlot1.getTlsMode() != carrier.getTlsMode()"),
                "slot0 failure must not lock lastWorkingTlsMode back to the same failing mode");
    }

    private static void testSystemWideHandshakePoolQueue() throws Exception {
        String dpiSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramDpiBypass.java"),
                StandardCharsets.UTF_8);
        String compact = dpiSrc.replaceAll("\\s+", " ");
        check(compact.contains("SYSTEM_WIDE_HANDSHAKE_QUEUE_CAP = 128;"),
                "systemWideHandshakePool queue cap must be 128");
        check(compact.contains("createBoundedQueuedDaemonPool(MAX_SYSTEM_WIDE_HANDSHAKE_THREADS, SYSTEM_WIDE_HANDSHAKE_QUEUE_CAP"),
                "systemWideHandshakePool must use createBoundedQueuedDaemonPool");
    }

    private static void testUiLabelsAndGrammar() throws Exception {
        check("Обход DPI".equals(ColgramBrowserRoutePolicy.Mode.LOCAL_DPI.label),
                "ColgramBrowserRoutePolicy LOCAL_DPI label must be concise 'Обход DPI'");
        check("Обход DPI".equals(ColgramCallRoutePolicy.Mode.LOCAL_DPI.labelRu()),
                "ColgramCallRoutePolicy LOCAL_DPI labelRu must be concise 'Обход DPI'");
        String incSrc = Files.readString(
                Paths.get("scripts/templates/ProxyListWarpControls.java.inc"),
                StandardCharsets.UTF_8);
        check(incSrc.contains("поверх выбранного транспорта"),
                "ProxyListWarpControls grammar must read 'поверх выбранного транспорта'");
    }
}
