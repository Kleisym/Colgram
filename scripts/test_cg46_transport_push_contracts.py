#!/usr/bin/env python3
"""
CG46 Transport, Push-Keepalive & Multi-DC Speed Contract Suite.
Pure-LF, Linux/Windows CI-safe contract & AST checks across:
  - ColgramDpiBypass.java
  - ColgramTelegramWsBridge.java
  - ColgramWarpMasqueTunnel.java
  - ColgramForegroundService.java
  - ColgramProxyManager.java
"""
from __future__ import annotations

import os
import pathlib
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent
CORE_DIR = REPO_ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
JAVA_TESTS_DIR = REPO_ROOT / "tests" / "java" / "org" / "colgram" / "core"
SCRIPTS_DIR = REPO_ROOT / "scripts"

OWNED_LF_FILES = [
    CORE_DIR / "ColgramDpiBypass.java",
    CORE_DIR / "ColgramTelegramWsBridge.java",
    CORE_DIR / "ColgramWarpMasqueTunnel.java",
    CORE_DIR / "ColgramForegroundService.java",
    CORE_DIR / "ColgramProxyManager.java",
    CORE_DIR / "ColgramProfileBuilder.java",
    CORE_DIR / "ColgramWarpProfileBuilder.java",
    CORE_DIR / "ColgramConfig.java",
    CORE_DIR / "ColgramLocalReadStore.java",
    CORE_DIR / "ColgramStorageSandbox.java",
    CORE_DIR / "ColgramNotificationFilter.java",
    JAVA_TESTS_DIR / "ColgramCg46TransportSpeedTest.java",
    JAVA_TESTS_DIR / "ColgramCg46HardeningTest.java",
    SCRIPTS_DIR / "test_cg46_transport_push_contracts.py",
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


class TestCg46TransportPushContracts(unittest.TestCase):
    def test_01_all_owned_files_pure_lf_zero_cr(self) -> None:
        for path in OWNED_LF_FILES:
            self.assertTrue(path.is_file(), f"Missing CG46 file: {path}")
            raw = path.read_bytes()
            self.assertEqual(
                raw.count(b"\r"),
                0,
                f"CR byte detected in pure-LF file {path.relative_to(REPO_ROOT)}",
            )

    def test_02_dpi_bypass_idle_maindc_watchdog_peek_and_media_slots(self) -> None:
        dpi = (CORE_DIR / "ColgramDpiBypass.java").read_text(encoding="utf-8")
        for sym in (
            "IDLE_MAIN_DC_KEEPALIVE_THRESHOLD_MS = 42_000L;",
            "MAIN_DC_KEEPALIVE_CALLBACK_COOLDOWN_MS = 10_000L;",
            "AMBIGUOUS_HOST_PEEK_TIMEOUT_MS = 40;",
            "public static void setMainDcHealthCallback(Runnable callback)",
            "public static boolean hasRecentMainDcOrPushRxWithin(long windowMs)",
            "static boolean onMainDcUpstreamClosedUnexpectedly(ActiveSession tracked, boolean clientClosedFirst)",
            "static boolean checkIdleMainDcKeepaliveAt(long nowMs, boolean interactiveOrAlwaysBg)",
        ):
            self.assertIn(sym, dpi, f"Missing CG46 DPI symbol: {sym}")

        # 500ms synchronous Obfuscated2 peek block must NOT exist in handleClient
        handle_fn = _extract_method(dpi, "private static void handleClient(")
        self.assertNotIn("readInitialPacket(client, 64, 4096, 500, 200)", handle_fn)
        self.assertIn("AMBIGUOUS_HOST_PEEK_TIMEOUT_MS", handle_fn)
        self.assertIn("pipeOverWebSocketWithPrefetch(", handle_fn)

        # BULK_MEDIA_DIAL_SLOTS timeout must never send TCP-RST via abortClientSocketFast
        media_idx = handle_fn.index("if (unifiedTelegram && isMedia)")
        media_tail = handle_fn[media_idx : handle_fn.index("if (sysWideCall && !isTelegramTarget)", media_idx)]
        self.assertNotIn("abortClientSocketFast(client)", media_tail)
        self.assertNotIn("0x05, 0x04", media_tail)

        # Always-Bg/Main-DC keepalive clamps away from Doze 120s stretching
        ka_fn = _extract_method(dpi, "static int cellularKeepaliveMode(boolean systemWide)")
        self.assertIn("ColgramConfig.isAlwaysBackgroundEnabled()", ka_fn)
        self.assertIn("hasLiveMainDcSession()", ka_fn)

    def test_03_ws_bridge_all_five_dcs_and_control_rx_tracking(self) -> None:
        ws = (CORE_DIR / "ColgramTelegramWsBridge.java").read_text(encoding="utf-8")
        for sym in (
            "HOT_MAIN_TARGET_DCS = {2, 4, 1, 3, 5};",
            "HOT_MEDIA_TARGET_DCS = {-2, -4, -5, -1, -3};",
            "PREWARM_TARGET_DCS = {1, 2, 3, 4, 5, -2, -4, -5};",
            "CELLULAR_PREWARM_TARGET_DCS = {1, 2, 3, 4, 5, -2, -4};",
            "DC135_DEAD_COOLDOWN_MS = 0L;",
            "DC135_MAX_BACKOFF_MS = 0L;",
            "public static long pumpUpstreamFrames(WsSession session, OutputStream clientOut,",
            "Runnable onControlActivity",
        ):
            self.assertIn(sym, ws, f"Missing CG46 WS bridge symbol: {sym}")

        dial_dc = _extract_method(ws, "private static WsSession dialDcInternal(int normDc, boolean media,")
        self.assertNotIn("dc135DeadUntil", dial_dc)

    def test_04_warp_masque_dual_isolated_h2_carriers(self) -> None:
        mt = (CORE_DIR / "ColgramWarpMasqueTunnel.java").read_text(encoding="utf-8")
        for sym in (
            "KEY_H2_BULK_PRIV_B64",
            "private volatile MasqueIdentity bulkIdentity;",
            "private volatile H2Carrier bulkCarrier;",
            "H2_INTERACTIVE_CARRIER_MAX_PING_INTERVAL_MS = 45_000L;",
            "void recycleInteractiveCarrier(String reason)",
            "void recycleBulkCarrier(String reason)",
            "private H2Carrier ensureBulkCarrier(long timeoutMs)",
        ):
            self.assertIn(sym, mt, f"Missing CG46 MASQUE symbol: {sym}")

        sel_fn = _extract_method(mt, "H2Carrier selectCarrierForDestination(boolean interactive, long timeoutMs)")
        self.assertIn("if (interactive)", sel_fn)
        self.assertIn("ensureCarrier(timeoutMs)", sel_fn)
        self.assertIn("ensureBulkCarrier(timeoutMs)", sel_fn)

        win_fn = _extract_method(mt, "long effectiveMaxTxWindowBytes()")
        self.assertIn("if (interactive)", win_fn)
        self.assertLess(win_fn.index("if (interactive)"), win_fn.index("BULK_SMALL_CARRIER_TX_WINDOW_BYTES"))

    def test_05_service_and_proxy_manager_rx_verified_wake(self) -> None:
        fg = (CORE_DIR / "ColgramForegroundService.java").read_text(encoding="utf-8")
        self.assertIn("PUSH_RX_FRESHNESS_WAKE_MS = 120_000L;", fg)
        self.assertIn("ALWAYS_BG_KEEPALIVE_PULSE_MS = 300_000L;", fg)
        kick_fn = _extract_method(fg, "static void kickActiveHumanAccounts(")
        self.assertIn("ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(PUSH_RX_FRESHNESS_WAKE_MS)", kick_fn)
        doze_fn = _extract_method(fg, "static void handleDozeKeepalivePulse(")
        self.assertIn("hasRecentMainDcOrPushRxWithin(PUSH_RX_FRESHNESS_WAKE_MS)", doze_fn)

        pm = (CORE_DIR / "ColgramProxyManager.java").read_text(encoding="utf-8")
        self.assertIn("WAKE_MAIN_DC_PUSH_RX_FRESHNESS_MS = 120_000L;", pm)
        self.assertIn("static boolean shouldRecoverStaleConnectedOnWake(", pm)
        for fn_name in ("onScreenTurnedOn()", "onAppForegrounded()"):
            fn_body = _extract_method(pm, f"public static void {fn_name}")
            self.assertIn("shouldRecoverStaleConnectedOnWake(", fn_body)
            self.assertIn("hasRecentMainDcOrPushRxWithin(WAKE_MAIN_DC_PUSH_RX_FRESHNESS_MS)", fn_body)
            self.assertIn("triggerMessagesControllerDifferenceRecovery()", fn_body)

        if os.name == "nt":
            # Ensure native Windows hosts running this test don't inject CRLF into repo scripts
            self.assertNotIn(b"\r\n", (SCRIPTS_DIR / "test_cg46_transport_push_contracts.py").read_bytes())

    def test_06_cg46_hardening_leaks_pools_epochs_ports_and_isolation(self) -> None:
        dpi = (CORE_DIR / "ColgramDpiBypass.java").read_text(encoding="utf-8")
        for sym in (
            "AMBIGUOUS_HOST_FIRST_BYTE_TIMEOUT_MS = 150;",
            "MAIN_DC_IMMEDIATE_CALLBACK_COOLDOWN_MS = 2_500L;",
            "MAX_WORKER_POOL_THREADS = 24;",
            "MAX_OVERFLOW_WORKER_THREADS = 24;",
            "MAX_SYSTEM_WIDE_WORKER_THREADS = 128;",
            "MAX_HANDSHAKE_POOL_THREADS = 32;",
            "MAX_SYSTEM_WIDE_HANDSHAKE_THREADS = 32;",
            "MAX_DIAL_RACE_THREADS = 32;",
            "MAX_L3_PROBE_THREADS = 8;",
            "MAX_CATALOG_BYPASS_THREADS = 8;",
            "SYSTEM_WIDE_TELEGRAM_RESERVED_CLIENTS = 32;",
            "SYSTEM_WIDE_NON_TG_HANDSHAKE_CAP = 24;",
            "MAIN_DC_HEALTH_CALLBACK_EXECUTOR",
            "lastMainDcControlRxTimestampMs",
            "hasRecentMainDcAppRxWithin(",
            "looksLikeTlsPrefixOrClientHello(",
            "registerSpeculativeCancelFlag(",
        ):
            self.assertIn(sym, dpi, f"Missing hardening symbol in ColgramDpiBypass.java: {sym}")

        ws = (CORE_DIR / "ColgramTelegramWsBridge.java").read_text(encoding="utf-8")
        for sym in (
            "HOT_POOL_IDLE_TTL_MS = 54_000L;",
            "HOT_POOL_IDLE_REFRESH_MS = 45_000L;",
            "HOT_POOL_CELLULAR_REFRESH_MS = 24_000L;",
            "CELLULAR_HOT_POOL_MAX_TOTAL = 7;",
            "coldPrewarmTargetOrder(",
            "secondaryPrewarmOrder(",
            "scheduleSecondaryPrewarmStaggered(",
            "awaitLatchCancelable(",
        ):
            self.assertIn(sym, ws, f"Missing hardening symbol in ColgramTelegramWsBridge.java: {sym}")

        mt = (CORE_DIR / "ColgramWarpMasqueTunnel.java").read_text(encoding="utf-8")
        for sym in (
            "final AtomicLong expectedEpochCounter",
            "epochCheck.get() != expectedEpoch",
            "BULK_ENROL_BACKOFF_BASE_MS = 30_000L;",
            "BULK_ENROL_BACKOFF_MAX_MS = 5L * 60_000L;",
            "computeBulkEnrolBackoffMs(",
            "isBulkEnrolBackoffActiveAt(",
        ):
            self.assertIn(sym, mt, f"Missing hardening symbol in ColgramWarpMasqueTunnel.java: {sym}")

        pm = (CORE_DIR / "ColgramProxyManager.java").read_text(encoding="utf-8")
        self.assertIn("coldStartLocalBaseRouteEnsured", pm)
        self.assertIn("notifyMainDcHealthCallback(true, safeElapsedRealtime())", pm)
        self.assertNotIn("notifyMainDcHealthCallback(true, safeClockMs())", pm)

        pb = (CORE_DIR / "ColgramProfileBuilder.java").read_text(encoding="utf-8")
        wpb = (CORE_DIR / "ColgramWarpProfileBuilder.java").read_text(encoding="utf-8")
        self.assertIn("resolveLocalMixedInboundPort()", pb)
        self.assertIn("ColgramProfileBuilder.resolveLocalMixedInboundPort()", wpb)

        cfg = (CORE_DIR / "ColgramConfig.java").read_text(encoding="utf-8")
        self.assertIn("exclude_stock_tg_from_vpn", cfg)
        self.assertIn("filter_other_tg_apps", cfg)
        # CG47: exactly 1 .commit() helper (persistSync) reserved for crash-safe Ghost/Stealth toggles.
        self.assertEqual(cfg.count(".commit()"), 1)
        self.assertIn("private static void persistSync(SharedPreferences.Editor ed)", cfg)

        nf = (CORE_DIR / "ColgramNotificationFilter.java").read_text(encoding="utf-8")
        self.assertIn("OWN_PACKAGES", nf)
        self.assertIn("OTHER_TELEGRAM_PACKAGES", nf)
        self.assertIn("supportsPackage(String packageName, boolean includeOtherTelegramApps)", nf)

        lrs = (CORE_DIR / "ColgramLocalReadStore.java").read_text(encoding="utf-8")
        self.assertIn("colgram-localread-init", lrs)

        ss = (CORE_DIR / "ColgramStorageSandbox.java").read_text(encoding="utf-8")
        self.assertIn("lastWritableProbePath", ss)


if __name__ == "__main__":
    unittest.main(verbosity=2)
