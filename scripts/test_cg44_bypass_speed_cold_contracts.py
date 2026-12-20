"""CG44 Engineer 3 contract tests:
Bypass speed + cold-phone idle optimization across:
  - ColgramDpiBypass.java (0Hz idle silent-write park, 500ms active ticker, 1.2s/1.5s pre-reap probe,
    2.2s/2.8s Main-DC reap, pipeViaL3Relay SO_LINGER=0 RST close, single 512KB socket buffer tune)
  - ColgramWarpMasqueTunnel.java (0-spin txWakeLock.wait()/lock.wait(), 25ms rtoTimer idle park /
    1000ms sweep, 15s->75s adaptive H2 PING, RST handleSocksClient, Main-DC IPv4 fallback priority)
  - ColgramTelegramWsBridge.java (1-slot primary Main-DC prewarm under MODE_SMART, strict-only gate,
    0 cellular media prewarm, 15s cellular activity window, warmMainDc())
  - ColgramProxyManager.java (8s->20s watchdogTask stretch, localRouteWatchTask intervalFactor)
"""
from __future__ import annotations

import os
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
TESTS_JAVA = ROOT / "tests" / "java" / "org" / "colgram" / "core"
SCRIPTS = ROOT / "scripts"


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


def _extract_method(source: str, signature: str) -> str:
    start = source.index(signature)
    open_brace = source.index("{", start)
    depth = 0
    for i in range(open_brace, len(source)):
        if source[i] == "{":
            depth += 1
        elif source[i] == "}":
            depth -= 1
            if depth == 0:
                return source[start : i + 1]
    raise AssertionError(f"Unclosed block for {signature}")


class Cg44BypassSpeedColdContractsTest(unittest.TestCase):
    def test_01_all_locked_and_new_files_pure_lf_zero_cr(self) -> None:
        pure_lf_files = [
            CORE / "ColgramDpiBypass.java",
            CORE / "ColgramWarpMasqueTunnel.java",
            CORE / "ColgramTelegramWsBridge.java",
            CORE / "ColgramProxyManager.java",
            TESTS_JAVA / "ColgramCg44BypassSpeedColdTest.java",
            TESTS_JAVA / "ColgramCg43WakeBypassTest.java",
            TESTS_JAVA / "ColgramCg42ZeroLagBypassTest.java",
            Path(__file__).resolve(),
        ]
        for path in pure_lf_files:
            self.assertTrue(path.is_file(), f"Missing file: {path}")
            raw = path.read_bytes()
            self.assertEqual(
                raw.count(b"\r"),
                0,
                f"CR byte detected in pure-LF file {path.relative_to(ROOT)}",
            )
        if os.name == "nt":
            apply_patches = SCRIPTS / "apply-patches.py"
            if apply_patches.is_file():
                raw_ap = apply_patches.read_bytes()
                crlf = raw_ap.count(b"\r\n")
                bare_lf = raw_ap.count(b"\n") - crlf
                self.assertEqual(0, bare_lf, "apply-patches.py must remain pure CRLF on Windows")

    def test_02_dpi_bypass_0hz_idle_500ms_ticker_prereap_probe_and_rst(self) -> None:
        dpi = _read(CORE / "ColgramDpiBypass.java")
        for sym in (
            "SILENT_WRITE_WATCHDOG_PERIOD_MS = 1_000L;",
            "SILENT_WRITE_MAIN_DC_DIRECT_PROBE_MS = 2_500L;",
            "SILENT_WRITE_MAIN_DC_L3_PROBE_MS = 3_000L;",
            "SILENT_WRITE_STALLED_MAIN_DC_DIRECT_MS = 2_500L;",
            "SILENT_WRITE_STALLED_MAIN_DC_L3_MS = 3_500L;",
            "SILENT_WRITE_MAIN_DC_DIRECT_MS = 65_000L;",
            "SILENT_WRITE_MAIN_DC_L3_MS = 90_000L;",
            "static boolean hasPendingSilentWriteSession()",
            "static void scheduleSilentWriteWatchdogIfNeeded()",
            "public static int reapSilentWriteDeadSessions()",
            "private static void triggerSubThresholdMainDcPrewarm(",
        ):
            self.assertIn(sym, dpi, f"Missing CG44 ColgramDpiBypass symbol: {sym}")

        sched_fn = _extract_method(dpi, "static void scheduleSilentWriteWatchdogIfNeeded()")
        self.assertIn("computeNextSilentWriteCheckDelayMs(", sched_fn)
        self.assertIn("maybeStopSilentWriteWatchdogIfIdle()", sched_fn)

        stop_fn = _extract_method(dpi, "private static void maybeStopSilentWriteWatchdogIfIdle()")
        self.assertIn("hasPendingSilentWriteSession()", stop_fn)

        reap_fn = _extract_method(dpi, "static int reapSilentWriteDeadSessionsAt(long nowMs, boolean[] outReapedMainDc)")
        self.assertIn("silentWritePreReapProbeThresholdMs(s.viaL3Relay)", reap_fn)
        self.assertIn("silentProbeFiredForTxAtMs != unansweredSince", reap_fn)
        self.assertIn("triggerSubThresholdMainDcPrewarm(s.viaL3Relay)", reap_fn)

        prewarm_fn = _extract_method(dpi, "private static void triggerSubThresholdMainDcPrewarm(final boolean viaL3Relay)")
        self.assertIn("ColgramWarpMasqueTunnel.probeLocalBridgeLivenessOnWakeAsync(1_500L)", prewarm_fn)
        self.assertIn("ColgramTelegramWsBridge.warmMainDc()", prewarm_fn)

        pipe_l3 = _extract_method(
            dpi,
            "private static void pipeViaL3Relay(final Socket client, final Socket relayDest,\n"
            "                                       final CallListener call, final long generation,\n"
            "                                       final byte[] initialPayload, final int initialLen,\n"
            "                                       final boolean telegramTarget, final boolean mainDc,\n"
            "                                       final String targetHost, final int targetPort)",
        )
        self.assertIn("abortClientSocketFast(client);", pipe_l3)

        tune_fn = _extract_method(dpi, "private static void tuneSocketBuffers(Socket s)")
        self.assertNotIn("(TCP_IO_BUFFER_BYTES)", tune_fn)
        self.assertIn("HIGH_SPEED_TCP_IO_BUFFER_BYTES", tune_fn)

    def test_03_masque_0spin_timer_park_adaptive_ping_rst_and_maindc_priority(self) -> None:
        mt = _read(CORE / "ColgramWarpMasqueTunnel.java")
        for sym in (
            "BRIDGE_TIMER_TICK_MS = 25L;",
            "BRIDGE_TIMER_IDLE_SWEEP_MS = 1_000L;",
            "H2_PING_INTERVAL_MS = 15_000L;",
            "H2_IDLE_PING_INTERVAL_MS = 45_000L;",
            "static long computeH2PingIntervalMs(",
            "static boolean isInteractiveDestination(byte[] dstIpv4, int dstPort, boolean mainDcHint)",
        ):
            self.assertIn(sym, mt, f"Missing CG44 ColgramWarpMasqueTunnel symbol: {sym}")

        tx_fn = _extract_method(mt, "private void txLoop()")
        self.assertIn("txWakeLock.wait();", tx_fn)
        self.assertNotIn("txWakeLock.wait(250L)", tx_fn)

        read_fn = _extract_method(mt, "int read(byte[] dst, int off, int len)")
        self.assertIn("lock.wait();", read_fn)
        self.assertNotIn("lock.wait(250L)", read_fn)

        self.assertNotIn(
            "rtoTimer.scheduleWithFixedDelay(this::tickTimers, BRIDGE_TIMER_TICK_MS, BRIDGE_TIMER_TICK_MS",
            mt,
        )

        ping_fn = _extract_method(mt, "static long computeH2PingIntervalMs(")
        self.assertIn("H2_IDLE_PING_INTERVAL_MS", ping_fn)
        wd_fn = _extract_method(mt, "boolean checkWatchdogAt(long now)")
        self.assertIn("effectiveH2PingIntervalMs()", wd_fn)

        socks_fn = _extract_method(mt, "private void handleSocksClient(Socket client)")
        self.assertIn("abortSocksClientFast(client);", socks_fn)
        abort_fn = _extract_method(mt, "private static void abortSocksClientFast(Socket client)")
        self.assertIn("client.setSoLinger(true, 0);", abort_fn)

        dest_fn = _extract_method(mt, "static boolean isInteractiveDestination(byte[] dstIpv4, int dstPort, boolean mainDcHint)")
        self.assertIn("ColgramTelegramWsBridge.isVerifiedMainDcWssFallbackEdgeIp(ipStr)", dest_fn)

    def test_04_ws_bridge_and_proxy_manager_smart_saver_and_watchdog_contracts(self) -> None:
        ws = _read(CORE / "ColgramTelegramWsBridge.java")
        for sym in (
            "CELLULAR_PREWARM_ACTIVITY_WINDOW_MS = 15_000L;",
            "public static boolean isVerifiedMainDcWssFallbackEdgeIp(String ip)",
            "public static void warmMainDc()",
            "static int hotMediaCellularCap(android.content.Context ctx)",
        ):
            self.assertIn(sym, ws, f"Missing CG44 ColgramTelegramWsBridge symbol: {sym}")

        hot_cap = _extract_method(ws, "static int hotPoolCapFor(int normDc, boolean media, boolean cellular)")
        self.assertIn("ColgramTrafficSaver.isStrictDataSaverActive(ctx)", hot_cap)
        self.assertIn("ColgramPowerGuard.isThermalThrottled(ctx)", hot_cap)
        self.assertIn("ColgramTrafficSaver.isSmartOrUltraSaverActive(ctx)", hot_cap)
        self.assertNotIn("ColgramShieldConfig.isDataSaverModeEnabled()", hot_cap)

        maint_fn = _extract_method(ws, "public static void maintainForegroundPrewarmIfNeeded(android.content.Context ctx)")
        self.assertIn("ColgramTrafficSaver.isStrictDataSaverActive(ctx)", maint_fn)
        self.assertIn("ColgramPowerGuard.isThermalThrottled(ctx)", maint_fn)
        self.assertNotIn("ColgramShieldConfig.isDataSaverModeEnabled()", maint_fn)

        l3_maint = _extract_method(ws, "public static void maintainL3HotPrewarmIfNeeded(android.content.Context ctx)")
        self.assertIn("ColgramTrafficSaver.isStrictDataSaverActive(ctx)", l3_maint)
        self.assertNotIn("ColgramShieldConfig.isDataSaverModeEnabled()", l3_maint)

        pm = _read(CORE / "ColgramProxyManager.java")
        for sym in (
            "WATCHDOG_ACTIVE_PERIOD_SEC = 8L;",
            "WATCHDOG_IDLE_THROTTLED_PERIOD_SEC = 12L;",
            "static long computeWatchdogPeriodSec(",
            "static long computeLocalWatchEffectivePeriodSec(",
        ):
            self.assertIn(sym, pm, f"Missing CG44 ColgramProxyManager symbol: {sym}")
        self.assertIn("ColgramPowerGuard.intervalFactor(ctx)", pm)
        self.assertIn("ColgramOptimizer.shouldThrottleBackgroundNetwork(", pm)


if __name__ == "__main__":
    unittest.main(verbosity=2)
