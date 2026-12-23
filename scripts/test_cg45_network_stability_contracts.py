import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent
CORE = ROOT / "colgram-core/src/main/java/org/colgram/core"
TESTS = ROOT / "tests/java/org/colgram/core"


def _read(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8")


def _extract_method(src: str, signature_prefix: str) -> str:
    start = src.index(signature_prefix)
    brace = src.index("{", start)
    depth = 0
    for idx in range(brace, len(src)):
        ch = src[idx]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return src[start : idx + 1]
    raise AssertionError(f"Unbalanced braces for {signature_prefix}")


class Cg45NetworkStabilityContractsTest(unittest.TestCase):
    """Source contracts for CG45 R1, U2, R4, and R5 fixes + pure LF EOL purity."""

    def test_r1_silent_write_no_false_main_dc_rst_and_kernel_stall_gating(self):
        dpi = _read(CORE / "ColgramDpiBypass.java")
        for sym in (
            "SILENT_WRITE_WATCHDOG_PERIOD_MS = 1_000L;",
            "SILENT_WRITE_MAIN_DC_DIRECT_PROBE_MS = 2_500L;",
            "SILENT_WRITE_MAIN_DC_L3_PROBE_MS = 3_000L;",
            "SILENT_WRITE_STALLED_MAIN_DC_DIRECT_MS = 2_500L;",
            "SILENT_WRITE_STALLED_MAIN_DC_L3_MS = 3_500L;",
            "SILENT_WRITE_STALLED_UNESTABLISHED_MAIN_DC_DIRECT_MS = 4_500L;",
            "SILENT_WRITE_STALLED_UNESTABLISHED_MAIN_DC_L3_MS = 5_500L;",
            "SILENT_WRITE_MAIN_DC_DIRECT_MS = 65_000L;",
            "SILENT_WRITE_MAIN_DC_L3_MS = 90_000L;",
            "SILENT_WRITE_UNESTABLISHED_MAIN_DC_DIRECT_MS = 7_500L;",
            "SILENT_WRITE_UNESTABLISHED_MAIN_DC_L3_MS = 9_000L;",
            "volatile boolean writingUpstream;",
            "silentWriteThresholdMs(boolean mainDc, boolean viaL3Relay,\n                                       boolean established, boolean kernelStalled)",
        ):
            self.assertIn(sym, dpi, sym)

        reap_fn = _extract_method(
            dpi, "static int reapSilentWriteDeadSessionsAt(long nowMs, boolean[] outReapedMainDc)"
        )
        self.assertIn("boolean kernelStalled = !s.writingUpstream && isSessionUpstreamTcpStalled(s);", reap_fn)
        self.assertIn(
            "silentWriteThresholdMs(\n                    s.mainDc, s.viaL3Relay, s.hasReceivedUpstreamRx, kernelStalled)",
            reap_fn,
        )
        self.assertIn("if (s.writingUpstream && (nowMs - s.lastTxAtMs) < thresholdMs)", reap_fn)
        self.assertIn("silentWritePreReapProbeThresholdMs(s.viaL3Relay)", reap_fn)

    def test_u2_ru_lte_cgnat_keepalives_and_watchdog_responsiveness(self):
        dpi = _read(CORE / "ColgramDpiBypass.java")
        for sym in (
            "ACTIVE_KEEPALIVE_IDLE_SEC = 55;",
            "ACTIVE_KEEPALIVE_INTVL_SEC = 10;",
            "ACTIVE_KEEPALIVE_CNT = 3;",
            "ACTIVE_KEEPALIVE_USER_TIMEOUT_MS = 45_000;",
            "ECO_KEEPALIVE_IDLE_SEC = 90;",
            "ECO_KEEPALIVE_INTVL_SEC = 15;",
            "ECO_KEEPALIVE_CNT = 3;",
            "ECO_KEEPALIVE_USER_TIMEOUT_MS = 45_000;",
        ):
            self.assertIn(sym, dpi, sym)

        pm = _read(CORE / "ColgramProxyManager.java")
        self.assertIn("WATCHDOG_IDLE_THROTTLED_PERIOD_SEC = 12L;", pm)
        self.assertNotIn("WATCHDOG_IDLE_THROTTLED_PERIOD_SEC = 20L;", pm)
        self.assertIn(
            "static long computeWatchdogPeriodSec(boolean connected, boolean hasRecentRx,\n                                         boolean liveMainDc, boolean throttleNetWork)",
            pm,
        )
        self.assertIn("ColgramOptimizer.shouldThrottleBackgroundNetwork(", pm)

    def test_r4_masque_h2_keepalive_and_bufferbloat_burst_tolerance(self):
        masque = _read(CORE / "ColgramWarpMasqueTunnel.java")
        for sym in (
            "H2_INTERACTIVE_THROTTLED_PING_INTERVAL_MS = 45_000L;",
            "H2_IDLE_PING_INTERVAL_MS = 90_000L;",
            "H2_DEEP_DOZE_PING_INTERVAL_MS = 180_000L;",
            "H2_PING_ACK_TIMEOUT_MS = 9_000L;",
            "H2_PING_RECENT_RX_GRACE_MS = 8_000L;",
            "H2_PING_MISS_STREAK_LIMIT = 2;",
            "hasRecentCarrierRxAt(long now)",
            "consecutiveMissedPingAcks",
        ):
            self.assertIn(sym, masque, sym)
        self.assertNotIn("H2_IDLE_PING_INTERVAL_MS = 75_000L;", masque)
        self.assertNotIn("H2_PING_ACK_TIMEOUT_MS = 4_500L;", masque)

    def test_r5_warm_thermal_ui_cooling_separated_from_network_reachability(self):
        opt = _read(CORE / "ColgramOptimizer.java")
        pg = _read(CORE / "ColgramPowerGuard.java")
        for sym in (
            "static boolean evaluateShouldThrottleNetwork(",
            "public static boolean shouldThrottleNetwork(Context context)",
        ):
            self.assertIn(sym, pg, sym)
        for sym in (
            "static boolean shouldThrottleBackgroundNetwork(int mode, boolean powerSaveMode,",
            "public static boolean shouldThrottleBackgroundNetwork(Context ctx)",
            "public static boolean shouldUseLowPowerUiMotion(",
            "public static boolean shouldThrottleBackgroundWork(",
        ):
            self.assertIn(sym, opt, sym)

        keep_bg = _extract_method(
            opt,
            "public static boolean shouldKeepBackgroundNetwork(Context ctx, boolean hasBots, boolean activeBroadcast)",
        )
        self.assertIn("shouldThrottleBackgroundNetwork(ctx)", keep_bg)
        self.assertNotIn("shouldThrottleBackgroundWork(ctx)", keep_bg)

        net_eval = _extract_method(
            opt,
            "static boolean shouldThrottleBackgroundNetwork(int mode, boolean powerSaveMode,",
        )
        self.assertIn("if (mode == ECO_OFF || screenInteractive) {", net_eval)
        self.assertIn("return powerSaveMode || thermalThrottled || deviceIdle;", net_eval)

        for core_file, method_sig in (
            ("ColgramWarpTunnel.java", "static int resolveAdaptiveKeepaliveSec(Context ctx)"),
            ("ColgramMasqueVpnService.java", "private long nextHeartbeatDelayMs()"),
            ("ColgramForegroundService.java", "private void ensureHumanAccountBackgroundSync()"),
            ("ColgramForegroundService.java", "public static void handleDozeKeepalivePulse(Context context)"),
        ):
            fn = _extract_method(_read(CORE / core_file), method_sig)
            self.assertNotIn("isWarmOrHotThermal(", fn, f"{core_file}: {method_sig}")

    def test_cg45_test_suite_and_pure_lf_eol(self):
        test_file = TESTS / "ColgramCg45NetworkStabilityTest.java"
        self.assertTrue(test_file.is_file(), "ColgramCg45NetworkStabilityTest.java must exist")
        java_src = _read(test_file)
        for sym in (
            "test1R1SilentWriteNoFalseMainDcRstAndKernelStallGating",
            "test2U2RuLteCgnatKeepalivesAndWatchdogResponsiveness",
            "test3R4MasqueH2KeepaliveAndBufferbloatBurstTolerance",
            "test4R5WarmThermalUiCoolingVsNetworkReachabilitySeparation",
        ):
            self.assertIn(sym, java_src, sym)

        for path in (
            CORE / "ColgramDpiBypass.java",
            CORE / "ColgramProxyManager.java",
            CORE / "ColgramWarpMasqueTunnel.java",
            CORE / "ColgramPowerGuard.java",
            CORE / "ColgramOptimizer.java",
            CORE / "ColgramWarpTunnel.java",
            CORE / "ColgramMasqueVpnService.java",
            CORE / "ColgramForegroundService.java",
            TESTS / "ColgramCg43WakeBypassTest.java",
            TESTS / "ColgramCg45NetworkStabilityTest.java",
            pathlib.Path(__file__),
        ):
            raw = path.read_bytes()
            self.assertEqual(0, raw.count(b"\r"), f"CR byte found in {path}")


if __name__ == "__main__":
    unittest.main()
