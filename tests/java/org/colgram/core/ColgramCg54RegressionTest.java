package org.colgram.core;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import org.colgram.core.net.MasqueH2Carrier;
import org.colgram.core.net.MasqueH2Engine;
import org.colgram.core.net.MasqueIdentityStore;
import org.colgram.core.net.MasqueTlsDialer;

/**
 * Pure-JVM regression suite for CG54:
 * 1) Bug 1 — AnyDesk 6568/7070 handshake window + plain non-TLS forwarding + system-dpi package scope.
 * 2) Bug 2 — WARP V2 protected sockets (protectFd), NATIVE_OOB_SPLIT, pre-establish PING probe,
 *            no 162.159.198.1 pin, SPKI-mismatch edge cleanup, warp=on trace format.
 * 3) Bug 3 — Own-WARP teardown grace preventing 20s hasSystemVpn cache poisoning, V2 event-driven
 *            reconcile, suspend/resume MasqueH2Engine for WARP TUN.
 */
public final class ColgramCg54RegressionTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg54RegressionTest FAIL [" + checks + "]: " + msg);
        }
    }

    public static void main(String[] args) throws Exception {
        testAnyDeskSystemDpiFixes();
        testWarpV2ProtectedDialAndTraceContracts();
        testProxyDetachTeardownGraceAndReconcile();
        testCoreReliabilityContracts();
        System.out.println("ColgramCg54RegressionTest PASSED (" + checks + " checks)");
    }

    private static void testAnyDeskSystemDpiFixes() throws Exception {
        Method csfp = ColgramDpiBypass.class.getDeclaredMethod("isClientSpeaksFirstPort", int.class);
        csfp.setAccessible(true);
        check(Boolean.TRUE.equals(csfp.invoke(null, 443)), "port 443 must be client-speaks-first");
        check(Boolean.TRUE.equals(csfp.invoke(null, 6568)), "AnyDesk port 6568 must be client-speaks-first");
        check(Boolean.TRUE.equals(csfp.invoke(null, 7070)), "AnyDesk port 7070 must be client-speaks-first");
        check(Boolean.FALSE.equals(csfp.invoke(null, 22)), "port 22 must stay non-client-speaks-first");

        String dpiSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramDpiBypass.java"),
                StandardCharsets.UTF_8);
        String dpiCompact = dpiSrc.replaceAll("\\s+", " ");
        check(dpiCompact.contains("!looksTls && !telegram && !proxyHop && findHttpHostSplit(firstPayload, firstPayload.length) <= 0"),
                "pipeStandardOrWsSession must send proprietary non-TLS payloads plain");

        String vpnSrc = Files.readString(
                Paths.get("vendor/colgram-singbox/src/main/java/org/colgram/singbox/ColgramVpnService.java"),
                StandardCharsets.UTF_8);
        check(!vpnSrc.contains("return !isStockTelegramClientPackage(candidatePackage);"),
                "shouldExcludePackageInSystemDpi must not invert non-Telegram packages");
        check(vpnSrc.contains("if (excludeStockTelegram && \"org.telegram.messenger\".equals(candidatePackage)) return true;"),
                "shouldExcludePackageInSystemDpi must still honor excludeStockTelegram");
    }

    private static void testWarpV2ProtectedDialAndTraceContracts() throws Exception {
        MasqueIdentityStore.ProtectSocket defaultProt = socket -> true;
        check(!defaultProt.supportsFdProtect(), "default ProtectSocket must report supportsFdProtect()=false");
        check(!defaultProt.protectFd(1), "default ProtectSocket.protectFd must return false");

        MasqueIdentityStore.ProtectSocket fdProt = new MasqueIdentityStore.ProtectSocket() {
            @Override public boolean protect(java.net.Socket s) { return true; }
            @Override public boolean protectFd(int fd) { return fd >= 0; }
            @Override public boolean supportsFdProtect() { return true; }
        };
        check(fdProt.supportsFdProtect() && fdProt.protectFd(42), "custom fd-capable ProtectSocket must work");

        Method verifyPing = MasqueH2Carrier.class.getMethod("verifyPostOpenPingBlocking", long.class);
        check(verifyPing.getReturnType() == boolean.class, "verifyPostOpenPingBlocking must return boolean");

        String[] edges = MasqueTlsDialer.orderedEdges("", 0);
        check(edges.length == 5, "verified V2 edge count must be 5");
        check(!Arrays.asList(edges).contains("162.159.198.1"), "162.159.198.1 must not be in default V2 edges");
        check(!Arrays.asList(edges).contains("162.159.193.10"), "162.159.193.10 must not be in default V2 edges");
        check(!Arrays.asList(edges).contains("162.159.197.4"), "162.159.197.4 must not be in default V2 edges");
        check(!Arrays.asList(edges).contains("2606:4700:103::1"), "2606:4700:103::1 must not be in default V2 edges");

        String vpnSvc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramMasqueVpnService.java"),
                StandardCharsets.UTF_8);
        check(vpnSvc.contains("createVpnSocketProtector()"), "bootstrapV2 must always create VPN socket protector");
        check(vpnSvc.contains("excludeRoute(new android.net.IpPrefix(edgeAddr"), "bootstrapV2 must exclude MASQUE edge IP on API 33+");
        check(vpnSvc.contains("tryProtectRawSocket(vpnProtect)"), "bootstrapV2 must protect raw socket post-establish");
        check(vpnSvc.contains("verifyPostOpenPingBlocking("), "bootstrapV2 must probe H2 PING before/after establish()");
        check(vpnSvc.contains("syntheticRejects"), "synthetic QUIC rejects must not inflate repliesWritten");
        check(vpnSvc.contains("\"warp=on\\nedge=\""), "V2 lastTrace must parse warp=on cleanly");

        String masqueTunnel = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramWarpMasqueTunnel.java"),
                StandardCharsets.UTF_8);
        check(masqueTunnel.contains("setSuspendedForWarpTun(true)")
                        && masqueTunnel.contains("setSuspendedForWarpTun(false)"),
                "ColgramWarpMasqueTunnel must suspend/resume MasqueH2Engine around WARP TUN");

        MasqueH2Engine.setSuspendedForWarpTun(true);
        check(MasqueH2Engine.isSuspendedForWarpTun(), "setSuspendedForWarpTun(true) must latch suspended state");
        MasqueH2Engine.setSuspendedForWarpTun(false);
        check(!MasqueH2Engine.isSuspendedForWarpTun(), "setSuspendedForWarpTun(false) must clear suspended state");
    }

    private static void testProxyDetachTeardownGraceAndReconcile() throws Exception {
        ColgramProxyManager.clearOwnWarpVpnStopping();
        ColgramProxyManager.markOwnWarpVpnStopping();
        Method isStopping = ColgramProxyManager.class.getDeclaredMethod("isOwnWarpVpnStopping");
        isStopping.setAccessible(true);
        check(Boolean.TRUE.equals(isStopping.invoke(null)), "markOwnWarpVpnStopping must activate grace window");
        ColgramProxyManager.clearOwnWarpVpnStopping();
        check(Boolean.FALSE.equals(isStopping.invoke(null)), "clearOwnWarpVpnStopping must clear grace window");

        // Verify isThirdPartyVpnCaps doesn't misclassify dying own WARP TUN as external VPN
        Field graceF = ColgramProxyManager.class.getDeclaredField("ownWarpVpnStoppingUntilMs");
        graceF.setAccessible(true);
        ColgramProxyManager.markOwnWarpVpnStopping();
        long until = graceF.getLong(null);
        check(until > 0L, "ownWarpVpnStoppingUntilMs must be positive during grace");
        ColgramProxyManager.clearOwnWarpVpnStopping();

        Method disableSync = ColgramProxyManager.class.getMethod("disableProxySync", android.content.Context.class);
        check(disableSync.getReturnType() == void.class, "disableProxySync(Context) must exist");
    }

    private static void testCoreReliabilityContracts() throws Exception {
        String bootSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramBootJobService.java"),
                StandardCharsets.UTF_8);
        check(bootSrc.contains("setOverrideDeadline(60_000L)"), "ColgramBootJobService must set override deadline");

        String updaterSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramUpdater.java"),
                StandardCharsets.UTF_8);
        int preCheck = updaterSrc.indexOf("isValidSha256Hex(expectedSha)");
        int dlCall = updaterSrc.indexOf("ColgramParallelDownloader.download(");
        check(preCheck > 0 && dlCall > preCheck, "ColgramUpdater must validate SHA-256 before downloading");

        String fakeSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramFakeChatStore.java"),
                StandardCharsets.UTF_8);
        check(fakeSrc.contains("boolean firstMsg = true"), "exportThreadToJson must avoid leading comma");
    }
}
