#!/usr/bin/env python3
"""
CG43 Engineer 1 — Instant Wake Probes, Dead-Carrier Fast Recycle,
0-RX Main-DC Silent-Write Recovery & Long-Uptime Degradation Hygiene.
Pure-LF, Linux/Ubuntu CI-safe contract & regression suite covering:
  - ColgramWarpMasqueTunnel.java
  - ColgramProxyManager.java
  - ColgramDpiBypass.java
  - ColgramTelegramWsBridge.java
"""
from __future__ import annotations

import pathlib
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent
CORE_DIR = REPO_ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
JAVA_TESTS_DIR = REPO_ROOT / "tests" / "java" / "org" / "colgram" / "core"
SCRIPTS_DIR = REPO_ROOT / "scripts"

OWNED_LF_FILES = [
    CORE_DIR / "ColgramWarpMasqueTunnel.java",
    CORE_DIR / "ColgramProxyManager.java",
    CORE_DIR / "ColgramDpiBypass.java",
    CORE_DIR / "ColgramTelegramWsBridge.java",
    JAVA_TESTS_DIR / "ColgramCg43WakeBypassTest.java",
    SCRIPTS_DIR / "test_cg43_bg_resume_contracts.py",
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


class TestCg43BgResumeContracts(unittest.TestCase):
    def test_01_all_owned_files_pure_lf_zero_cr(self) -> None:
        for path in OWNED_LF_FILES:
            self.assertTrue(path.is_file(), f"Missing CG43 Eng 1 file: {path}")
            raw = path.read_bytes()
            self.assertEqual(
                raw.count(b"\r"),
                0,
                f"CR byte detected in pure-LF file {path.relative_to(REPO_ROOT)}",
            )

    def test_02_masque_wake_probe_tight_ping_and_long_uptime_hygiene(self) -> None:
        mt = (CORE_DIR / "ColgramWarpMasqueTunnel.java").read_text(encoding="utf-8")
        for sym in (
            "H2_CARRIER_TCP_USER_TIMEOUT_MS = 18_000;",
            "H2_PING_ACK_TIMEOUT_MS = 9_000L;",
            "H2_WAKE_PROBE_STALE_RX_MS = 5_000L;",
            "H2_WAKE_PROBE_ALWAYS_FAST_MS = 2_500L;",
            "H2_INTERACTIVE_HS_PING_DEADLINE_MS = 3_500L;",
            "H2_INTERACTIVE_HS_RX_STALE_MS = 10_000L;",
            "H2_DEGRADED_PING_RTT_MS = 2_500L;",
            "H2_DEGRADED_PING_STREAK_LIMIT = 3;",
            "H2_DNS_CACHE_MAX_ENTRIES = 256;",
            "public static void probeLocalBridgeLivenessOnWakeAsync(long fastAckTimeoutMs)",
            "boolean armWakePingDeadline(long fastAckTimeoutMs, long now)",
            "private boolean handleInboundPingAckAt(long now)",
            "private void enqueueConnWindowCredit(int delta)",
            "boolean isOrphanHandshakeAt(long now)",
            "private int pruneBridgeHygieneAt(long now)",
        ):
            self.assertIn(sym, mt, f"Missing CG43 MASQUE symbol: {sym}")

        open_fn = _extract_method(
            mt,
            "MasqueTcpFlow openTcpFlowWithRetry(byte[] dstIpv4, int dstPort, long timeoutMs, boolean interactive)",
        )
        self.assertIn("if (interactive)", open_fn)
        self.assertIn("H2_INTERACTIVE_HS_PING_DEADLINE_MS", open_fn)
        self.assertIn("boolean recentRx = c.hasRecentCarrierRxAt(now);", open_fn)
        self.assertIn("recycleCarrier(", open_fn)
        self.assertIn("c.armWakePingDeadline(", open_fn)

        read_fn = _extract_method(mt, "private void readLoop()")
        self.assertIn("enqueueConnWindowCredit(f.payload.length)", read_fn)
        self.assertIn("handleInboundPingAckAt(nowMs())", read_fn)

        tick_fn = _extract_method(mt, "private void tickTimers(long gen)")
        self.assertIn("f.isOrphanHandshakeAt(now)", tick_fn)
        self.assertIn("tcpFlows.remove(f.key, f)", tick_fn)
        self.assertIn("pruneBridgeHygieneAt(now)", tick_fn)

        close_fn = _extract_method(mt, "void close()")
        # H2Carrier.close() clears queued TX frames (verify in H2Carrier class block)
        h2_cls = mt[mt.index("static final class H2Carrier") :]
        h2_close = _extract_method(h2_cls, "void close()")
        self.assertIn("h2CtrlQueue.clear();", h2_close)
        self.assertIn("ctrlQueue.clear();", h2_close)
        self.assertIn("mainDcQueue.clear();", h2_close)
        self.assertIn("txQueue.clear();", h2_close)

    def test_03_proxy_manager_wake_probes_connected_quiet_verify_and_relay_revival(self) -> None:
        pm = (CORE_DIR / "ColgramProxyManager.java").read_text(encoding="utf-8")
        self.assertIn("CONNECTED_QUIET_WAKE_VERIFY_DELAY_MS = 3_500L;", pm)
        self.assertIn("CONNECTED_QUIET_WAKE_AWAY_MS = 15_000L;", pm)
        self.assertIn("static boolean shouldScheduleConnectedQuietWakeVerify(", pm)
        self.assertIn("static int pruneExpiredDeadRelaysAt(long nowMs)", pm)

        screen_fn = _extract_method(pm, "public static void onScreenTurnedOn()")
        self.assertIn("ColgramWarpMasqueTunnel.probeLocalBridgeLivenessOnWakeAsync(2_000L)", screen_fn)
        self.assertIn("ColgramDpiBypass.reapSilentWriteDeadSessions(", screen_fn)
        self.assertIn("shouldScheduleConnectedQuietWakeVerify(", screen_fn)
        self.assertIn("CONNECTED_QUIET_WAKE_VERIFY_DELAY_MS", screen_fn)

        fg_fn = _extract_method(pm, "public static void onAppForegrounded()")
        self.assertIn("ColgramWarpMasqueTunnel.probeLocalBridgeLivenessOnWakeAsync(2_000L)", fg_fn)
        self.assertIn("ColgramDpiBypass.reapSilentWriteDeadSessions(", fg_fn)
        self.assertIn("shouldScheduleConnectedQuietWakeVerify(", fg_fn)
        self.assertIn("CONNECTED_QUIET_WAKE_VERIFY_DELAY_MS", fg_fn)

        pw_idx = pm.index("private static final Runnable postWakeVerifyRunner = () ->")
        pw_body = _extract_method(pm[pw_idx:], "private static final Runnable postWakeVerifyRunner = () ->")
        self.assertIn("if (state == TG_STATE_CONNECTED)", pw_body)
        self.assertIn("ColgramWarpMasqueTunnel.probeLocalBridgeLivenessOnWakeAsync(1_500L)", pw_body)
        self.assertIn("ColgramDpiBypass.reapSilentWriteDeadSessions(", pw_body)

        wd_fn = _extract_method(pm, "private static void connectionWatchdogTick()")
        self.assertIn("ColgramDpiBypass.performPeriodicUptimeHygiene()", wd_fn)
        self.assertIn("ColgramTelegramWsBridge.performPeriodicUptimeHygiene()", wd_fn)
        self.assertIn("pruneExpiredDeadRelaysAt(safeClockMs())", wd_fn)

    def test_04_dpi_bypass_zero_rx_reap_thresholds_and_uptime_hygiene(self) -> None:
        dpi = (CORE_DIR / "ColgramDpiBypass.java").read_text(encoding="utf-8")
        for sym in (
            "SILENT_WRITE_MAIN_DC_DIRECT_MS = 65_000L;",
            "SILENT_WRITE_MAIN_DC_L3_MS = 90_000L;",
            "SILENT_WRITE_UNESTABLISHED_MAIN_DC_DIRECT_MS = 7_500L;",
            "SILENT_WRITE_UNESTABLISHED_MAIN_DC_L3_MS = 9_000L;",
            "SILENT_WRITE_STALLED_MAIN_DC_DIRECT_MS = 2_500L;",
            "SILENT_WRITE_STALLED_MAIN_DC_L3_MS = 3_500L;",
            "SILENT_WRITE_STALLED_UNESTABLISHED_MAIN_DC_DIRECT_MS = 4_500L;",
            "SILENT_WRITE_STALLED_UNESTABLISHED_MAIN_DC_L3_MS = 5_500L;",
            "LOOPBACK_BRIDGE_FAIL_RECYCLE_THRESHOLD = 2;",
            "public static int reapSilentWriteDeadSessions()",
            "public static int performPeriodicUptimeHygiene()",
            "STRICT_L3_DIRECT_REPROMOTE_INTERVAL_MS = 180_000L;",
            "L3_RAW_SILENT_STREAK_DECAY_MS = 120_000L;",
        ):
            self.assertIn(sym, dpi, f"Missing CG43 DPI symbol: {sym}")

        reap_fn = _extract_method(dpi, "static int reapSilentWriteDeadSessionsAt(long nowMs, boolean[] outReapedMainDc)")
        self.assertIn("if (!s.hasReceivedUpstreamRx && !s.mainDc) continue;", reap_fn)
        self.assertIn("silentWriteThresholdMs(", reap_fn)
        self.assertIn("s.mainDc, s.viaL3Relay, s.hasReceivedUpstreamRx, kernelStalled)", reap_fn)
        self.assertIn("if (s.hasReceivedUpstreamRx && s.lastRxAtMs >= unansweredSince) continue;", reap_fn)

        repl_fn = _extract_method(
            dpi, "private static void triggerAsyncHotPoolReplenishAfterSilentWriteReap(final boolean viaL3Relay)"
        )
        self.assertIn("ColgramWarpMasqueTunnel.probeLocalBridgeLivenessOnWakeAsync(1_500L)", repl_fn)

    def test_05_ws_bridge_bounded_dns_pool_and_uptime_hygiene(self) -> None:
        ws = (CORE_DIR / "ColgramTelegramWsBridge.java").read_text(encoding="utf-8")
        self.assertIn("new java.util.concurrent.LinkedBlockingQueue<>(64)", ws)
        self.assertIn("public static int performPeriodicUptimeHygiene()", ws)
        self.assertIn("private static void markEndpointDeprioritized(", ws)

        maint_fn = _extract_method(ws, "public static void maintainForegroundPrewarmIfNeeded(android.content.Context ctx)")
        self.assertLess(
            maint_fn.index("HOT_MAIN_POOL.evictExpired(now);"),
            maint_fn.index("ColgramPowerGuard.shouldThrottle(ctx)"),
            "Expired pooled WSS sockets MUST evict even when device is throttled",
        )


if __name__ == "__main__":
    unittest.main(verbosity=2)
