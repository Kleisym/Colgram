#!/usr/bin/env python3
"""
CG41 Engineer 1 — Startup Crash Fixes + Global Chat/Channel Poisoning Elimination
Contract & Regression Suite (`ColgramProxyManager` + `ColgramDpiBypass` +
`ColgramTelegramWsBridge` + `ColgramLocalTcpFront` + `ColgramRouteEpoch` +
`ColgramCallSocksTunnel` + `ColgramForegroundService`).
"""
from __future__ import annotations

import pathlib
import re
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent
CORE_DIR = REPO_ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
JAVA_TESTS_DIR = REPO_ROOT / "tests" / "java" / "org" / "colgram" / "core"
SCRIPTS_DIR = REPO_ROOT / "scripts"

OWNED_LF_FILES = [
    CORE_DIR / "ColgramProxyManager.java",
    CORE_DIR / "ColgramDpiBypass.java",
    CORE_DIR / "ColgramTelegramWsBridge.java",
    CORE_DIR / "ColgramLocalTcpFront.java",
    CORE_DIR / "ColgramRouteEpoch.java",
    CORE_DIR / "ColgramCallSocksTunnel.java",
    CORE_DIR / "ColgramForegroundService.java",
    JAVA_TESTS_DIR / "ColgramCg41GlobalPoisonTest.java",
    SCRIPTS_DIR / "test_cg41_bypass_stability_contracts.py",
]


def _extract_method(src: str, signature_prefix: str) -> str:
    idx = src.index(signature_prefix)
    brace = src.index("{", idx)
    depth = 0
    for pos in range(brace, len(src)):
        ch = src[pos]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return src[idx : pos + 1]
    raise AssertionError(f"Unclosed brace for {signature_prefix}")


class TestCg41BypassStabilityContracts(unittest.TestCase):
    def test_01_all_owned_files_pure_lf_zero_cr(self):
        for path in OWNED_LF_FILES:
            self.assertTrue(path.is_file(), f"Missing CG41 Eng 1 file: {path}")
            raw = path.read_bytes()
            self.assertEqual(
                raw.count(b"\r"),
                0,
                f"CR byte detected in pure-LF file {path.relative_to(REPO_ROOT)}",
            )

    def test_02_route_epoch_lock_free_atomic_long(self):
        src = (CORE_DIR / "ColgramRouteEpoch.java").read_text(encoding="utf-8")
        self.assertIn("AtomicLong", src)
        self.assertNotIn("synchronized", src)

    def test_03_local_tcp_front_and_call_socks_tunnel_guards(self):
        front = (CORE_DIR / "ColgramLocalTcpFront.java").read_text(encoding="utf-8")
        self.assertIn("catch (RuntimeException rejected)", front)
        self.assertIn('throw new IOException("Local TCP front executor rejected accept loop", rejected);', front)

        call = (CORE_DIR / "ColgramCallSocksTunnel.java").read_text(encoding="utf-8")
        st_fn = _extract_method(call, "public static String systemDpiStatus(Context context)")
        self.assertIn("catch (Throwable unavailable)", st_fn)
        req_fn = _extract_method(call, "private static Context requireAvailable(Context context)")
        self.assertIn("catch (Throwable", req_fn)
        auth_fn = _extract_method(call, "static void probeAuthentication(Socket socket, String user, String password)")
        self.assertIn('(password == null ? "" : password).getBytes(StandardCharsets.UTF_8)', auth_fn)

    def test_04_foreground_service_fgs_fallback_and_peek_cm(self):
        fgs = (CORE_DIR / "ColgramForegroundService.java").read_text(encoding="utf-8")
        self.assertIn("buildMinimalFallbackNotification()", fgs)
        self.assertIn("tryStartForegroundWithNotification(", fgs)
        self.assertIn("stopSelf(startId)", fgs)
        kick_fn = _extract_method(fgs, "static void kickActiveHumanAccounts(")
        self.assertIn("ColgramProxyManager.isTelegramApplicationInited()", kick_fn)
        self.assertIn("ColgramProxyManager.peekConnectionsManagerInstance(a)", kick_fn)
        self.assertNotIn("cachedCmGetInstance.invoke", kick_fn)

    def test_05_proxy_manager_startup_crash_thread_safety_and_p1_fixes(self):
        pm = (CORE_DIR / "ColgramProxyManager.java").read_text(encoding="utf-8")

        # Thread factories install UncaughtExceptionHandler & scheduler sized to 3
        for fn_sig in (
            "private static ExecutorService newBgPool(",
            "private static ExecutorService newStartupPool(",
            "private static ScheduledExecutorService createBgScheduler()",
        ):
            body = _extract_method(pm, fn_sig)
            self.assertIn("setUncaughtExceptionHandler", body, f"Missing UEH in {fn_sig}")
        self.assertIn("SCHEDULER_CORE_THREADS = 3;", pm)

        # All 4 NetworkCallback overrides have outer try/catch (Throwable) and offload VPN transitions
        ncb = _extract_method(pm, "private static final class NetworkCallbackBridge")
        self.assertIn("dispatchThirdPartyVpnTransitionIfChanged(", ncb)
        self.assertIn("!ColgramWarpTunnel.isUp()", ncb)
        for cb in (
            "public void onAvailable(Network network)",
            "public void onCapabilitiesChanged(Network network, android.net.NetworkCapabilities caps)",
            "public void onLinkPropertiesChanged(Network network, android.net.LinkProperties lp)",
            "public void onLost(Network network)",
        ):
            cb_body = _extract_method(ncb, cb)
            self.assertIn("catch (Throwable", cb_body, f"Missing outer Throwable guard in {cb}")

        # Zero unsynchronized verifiedPool iteration / index loops
        lines = pm.splitlines()
        for i, line in enumerate(lines, 1):
            if re.search(r"for\s*\([^)]*:\s*(verifiedPool|quarantined)\b|(verifiedPool|quarantined)\.get\(", line):
                window = "\n".join(lines[max(0, i - 20) : i])
                self.assertIn(
                    "synchronized",
                    window,
                    f"Potentially unsynchronized verifiedPool/quarantined loop at line {i}: {line.strip()}",
                )

        # forceApplyProxy delegates to forceApplyProxyChecked which catches Throwable around ColgramLocalTcpFront
        force_fn = _extract_method(pm, "private static boolean forceApplyProxyChecked(ProxyItem proxy)")
        self.assertIn("catch (Throwable failed)", force_fn)

        # P1 #11 (hardened CG47): isWarpActiveOrEnabledForOverlay checks real connected/up tunnel state, never flaps on transient isReconnecting()
        warp_ov = _extract_method(pm, "private static boolean isWarpActiveOrEnabledForOverlay()")
        self.assertNotIn("ColgramConfig.isWarpEnabled()", warp_ov)
        self.assertIn("ColgramWarpTunnel.isConnected()", warp_ov)
        self.assertIn("ColgramWarpTunnel.isUp()", warp_ov)
        self.assertNotIn("return ColgramWarpTunnel.isConnected() || ColgramWarpTunnel.isReconnecting()", warp_ov)

        # P1 #12: hasSystemVpn delegates unknown-owner exclusion to hasOwnLiveNonRevokedTun() (which checks ColgramWarpTunnel.isUp())
        sys_vpn = _extract_method(pm, "private static boolean hasSystemVpn(Context context)")
        own_live = _extract_method(pm, "private static boolean hasOwnLiveNonRevokedTun(Context ctx)")
        self.assertIn("hasOwnLiveNonRevokedTun(context)", sys_vpn)
        self.assertIn("ColgramWarpTunnel.isUp()", own_live)
        ov_chg = _extract_method(pm, "public static void onOverlayTransportChanged(Context context, long routeEpoch)")
        self.assertNotIn("lastThirdPartyVpnActive = false", ov_chg)
        self.assertIn("tgCmSetNetAvail.invoke(null, account, true,", ov_chg)
        self.assertIn("peekConnectionsManagerInstance(account)", ov_chg)

        # P1 #13: self-initiated WARP stop suppresses overlay epoch bump
        self.assertIn("shouldSuppressNetworkEpochBumpForSelfWarpStop(", pm)
        sel_fn = _extract_method(pm, "private static void selectUserProxyForEpoch(")
        self.assertIn("selfInitiatedWarpStopRouteEpoch = routeEpoch;", sel_fn)

        # P1 #14: tryMimicFront runs probeTcp off main thread inside executor.execute
        mimic_fn = _extract_method(pm, "private static boolean tryMimicFront(ProxyItem item)")
        self.assertLess(
            mimic_fn.index("executor.execute("),
            mimic_fn.index("probeTcp("),
            "tryMimicFront MUST run probeTcp inside executor.execute, not on mainHandler",
        )

        # GZIPInputStream closed via try-with-resources
        self.assertIn("try (java.util.zip.GZIPInputStream gz = new java.util.zip.GZIPInputStream(in))", pm)
        self.assertIn("try (java.io.InputStream bodyIn = isGzip", pm)

    def test_06_dpi_bypass_and_ws_bridge_global_poisoner_fixes(self):
        dpi = (CORE_DIR / "ColgramDpiBypass.java").read_text(encoding="utf-8")
        # P0-1 & CG50: MAX_HANDSHAKE_POOL_THREADS = 32 (8 reserved for Main-DC/Push), UEH on acceptThread, 40ms fast peek + parallel dial, offload fallbackNonWssAfterBadHeader
        self.assertIn("MAX_HANDSHAKE_POOL_THREADS = 32;", dpi)
        self.assertIn("new java.util.concurrent.Semaphore(MAX_HANDSHAKE_POOL_THREADS)", dpi)
        self.assertIn("acceptThread.setUncaughtExceptionHandler(", dpi)
        self.assertIn("AMBIGUOUS_HOST_PEEK_TIMEOUT_MS = 40;", dpi)
        self.assertNotIn("readInitialPacket(client, 64, 4096, 500, 200)", dpi)
        self.assertIn("executeWorker(() -> fallbackNonWssAfterBadHeader(", dpi)

        # P0-2A: Main-DC (+2/+4) + !hasRecentMainDcRxWithin(6_000L) gate on carrier recycle
        self.assertIn("LOOPBACK_BRIDGE_MAIN_DC_RX_GUARD_MS = 6_000L;", dpi)
        rec_fn = _extract_method(dpi, "static boolean recordLoopbackBridgeDialFailureAt(long nowMs, boolean mainDcTarget)")
        self.assertIn("if (!mainDcTarget)", rec_fn)
        self.assertIn("hasRecentMainDcRxWithinAt(nowMs, LOOPBACK_BRIDGE_MAIN_DC_RX_GUARD_MS)", rec_fn)

        # P0-3: core production MTProto DC IPs protected at WS_C2S_BAD_HDR AND SILENT_NON_WSS_CIRCUIT_OPEN
        self.assertIn("if (!isCoreProductionMtprotoDcIp(fallbackHost))", dpi)
        self.assertNotIn("if (!(call != null && call.systemWide && isCoreProductionMtprotoDcIp(fallbackHost)))", dpi)
        sil_rec = _extract_method(dpi, "static boolean recordSilentNonWssEndpointFailureAt(String host, int port, long nowMs)")
        self.assertIn("isCoreProductionMtprotoDcIp(host)", sil_rec)
        sil_chk = _extract_method(dpi, "static boolean isSilentNonWssEndpointTrippedAt(String host, int port, long nowMs)")
        self.assertIn("isCoreProductionMtprotoDcIp(host)", sil_chk)

        # P1-1: reapWedgedUpdatingMainDcSessionsAt requires pendingReplySinceMs > 0 and allows stalled writingUpstream reap
        reap_fn = _extract_method(dpi, "static int reapWedgedUpdatingMainDcSessionsAt(long nowMs, long maxSilentRxMs)")
        self.assertIn("if (s.pendingReplySinceMs <= 0L) continue;", reap_fn)
        self.assertIn("if (pendingMs < effectiveThresholdMs) continue;", reap_fn)
        self.assertNotIn("if (s.writingUpstream) continue;", reap_fn)

        # Remaining #15 fixes
        probe_fn = _extract_method(dpi, "static boolean probeClientClosedQuick(Socket client, InputStream cin)")
        probe_code = "\n".join(line.split("//", 1)[0] for line in probe_fn.splitlines())
        self.assertNotIn("cin.read()", probe_code)
        has_masque = _extract_method(dpi, "static boolean hasActiveLocalMasqueBridgeRelay(")
        self.assertIn("ColgramWarpMasqueTunnel.isLocalSocksBridgeHealthy()", has_masque)
        self.assertIn("resolveReplayMediaDcHint(", dpi)
        ws_pipe = _extract_method(dpi, "private static void pipeOverWebSocket(")
        self.assertNotIn("!viaL3Relay && totalS2C == 0L", ws_pipe)
        self.assertNotIn("!viaL3Relay && fromTarget.get() == 0L", ws_pipe)

        # WsBridge P0-2C + P1-2
        ws = (CORE_DIR / "ColgramTelegramWsBridge.java").read_text(encoding="utf-8")
        self.assertIn("MASQUE_DIRECT_PRECONNECT_ENABLED = false;", ws)
        self.assertIn("createWsBoundedDaemonPool(", ws)
        self.assertIn("MAX_RACE_POOL_THREADS = 24;", ws)
        self.assertIn("RACE_POOL_QUEUE_CAPACITY = 64;", ws)
        self.assertIn("MAX_TCP_RACE_POOL_THREADS = 36;", ws)
        self.assertIn("TCP_RACE_POOL_QUEUE_CAPACITY = 64;", ws)
        self.assertIn("MAX_PREWARM_MEDIA_POOL_THREADS = 6;", ws)
        self.assertIn("PREWARM_MEDIA_POOL_QUEUE_CAPACITY = 32;", ws)
        self.assertIn("MAX_L3_PREWARM_POOL_THREADS = 6;", ws)
        self.assertIn("L3_PREWARM_POOL_QUEUE_CAPACITY = 16;", ws)


if __name__ == "__main__":
    unittest.main(verbosity=2)
