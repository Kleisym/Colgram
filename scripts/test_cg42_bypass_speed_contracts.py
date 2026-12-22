#!/usr/bin/env python3
"""
CG42 Engineer 1 — Sub-200ms Zero-Reconnect Bypass & MASQUE H2 Overhaul
Source-level contract & regression suite covering:
  - ColgramDpiBypass.java
  - ColgramProxyManager.java
  - ColgramWarpMasqueTunnel.java
  - ColgramForegroundService.java
"""
from __future__ import annotations

import pathlib
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent
CORE_DIR = REPO_ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
JAVA_TESTS_DIR = REPO_ROOT / "tests" / "java" / "org" / "colgram" / "core"
SCRIPTS_DIR = REPO_ROOT / "scripts"

OWNED_LF_FILES = [
    CORE_DIR / "ColgramDpiBypass.java",
    CORE_DIR / "ColgramProxyManager.java",
    CORE_DIR / "ColgramWarpMasqueTunnel.java",
    CORE_DIR / "ColgramForegroundService.java",
    JAVA_TESTS_DIR / "ColgramCg42ZeroLagBypassTest.java",
    SCRIPTS_DIR / "test_cg42_bypass_speed_contracts.py",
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


class TestCg42BypassSpeedContracts(unittest.TestCase):
    def test_01_all_owned_files_pure_lf_zero_cr(self):
        for path in OWNED_LF_FILES:
            self.assertTrue(path.is_file(), f"Missing CG42 Eng 1 file: {path}")
            raw = path.read_bytes()
            self.assertEqual(
                raw.count(b"\r"),
                0,
                f"CR byte detected in pure-LF file {path.relative_to(REPO_ROOT)}",
            )

    def test_02_dpi_bypass_active_silent_write_watchdog_and_thresholds(self):
        dpi = (CORE_DIR / "ColgramDpiBypass.java").read_text(encoding="utf-8")
        for sym in (
            "MIN_ESTABLISHED_REPLY_EXPECTING_TX_BYTES = 48L;",
            "MIN_ESTABLISHED_PENDING_REAP_MS = 8_000L;",
            "SILENT_WRITE_WATCHDOG_PERIOD_MS = 1_000L;",
            "SILENT_WRITE_MIN_TX_BYTES = 48L;",
            "SILENT_WRITE_MAIN_DC_DIRECT_MS = 65_000L;",
            "SILENT_WRITE_MAIN_DC_L3_MS = 90_000L;",
            "SILENT_WRITE_STALLED_MAIN_DC_DIRECT_MS = 2_500L;",
            "SILENT_WRITE_STALLED_MAIN_DC_L3_MS = 3_500L;",
            "SILENT_WRITE_MEDIA_DC_MS = 65_000L;",
            "L3_PUBLIC_RELAY_FIRST_READ_TIMEOUT_MS = 2_200;",
            "L3_MASQUE_LOOPBACK_FIRST_READ_TIMEOUT_MS = 4_000;",
            "volatile long firstUnansweredTxAtMs;",
            "ensureSilentWriteWatchdogStarted(",
            "maybeStopSilentWriteWatchdogIfIdle()",
            "triggerAsyncHotPoolReplenishAfterSilentWriteReap(",
        ):
            self.assertIn(sym, dpi, f"Missing CG42 DPI symbol: {sym}")

        rx_fn = _extract_method(dpi, "void onUpstreamRx(long nowMs)")
        self.assertIn("firstUnansweredTxAtMs = 0L;", rx_fn)

        tx_fn = _extract_method(dpi, "void onClientTx(long nowMs, int txBytes)")
        self.assertIn("firstUnansweredTxAtMs == 0L", tx_fn)
        self.assertIn("SILENT_WRITE_MIN_TX_BYTES", tx_fn)

        wd_start = _extract_method(dpi, "private static void ensureSilentWriteWatchdogStarted(long nowMs, long delayMs)")
        self.assertIn("if (ACTIVE_SESSIONS.isEmpty()) return;", wd_start)

        wd_reap = _extract_method(dpi, "static int reapSilentWriteDeadSessionsAt(long nowMs, boolean[] outReapedMainDc)")
        self.assertIn("s.firstUnansweredTxAtMs", wd_reap)
        self.assertIn("silentWriteThresholdMs(", wd_reap)
        self.assertIn("s.mainDc, s.viaL3Relay, s.hasReceivedUpstreamRx, kernelStalled)", wd_reap)
        self.assertIn("s.closeNow()", wd_reap)
        self.assertIn("triggerAsyncHotPoolReplenishAfterSilentWriteReap(", wd_reap)

        wedged_fn = _extract_method(dpi, "static int reapWedgedUpdatingMainDcSessionsAt(long nowMs, long maxSilentRxMs)")
        self.assertIn("s.txBytesSinceReply < MIN_ESTABLISHED_REPLY_EXPECTING_TX_BYTES", wedged_fn)

        pipe_l3 = _extract_method(dpi, "private static void pipeViaL3Relay(final Socket client, final Socket relayDest,\n"
                                       "                                       final CallListener call, final long generation,\n"
                                       "                                       final byte[] initialPayload, final int initialLen,\n"
                                       "                                       final boolean telegramTarget, final boolean mainDc,\n"
                                       "                                       final String targetHost, final int targetPort)")
        self.assertIn("l3RelayFirstReadTimeoutMs(encryptedLoopbackRelay)", pipe_l3)
        self.assertNotIn("cellularNetwork ? 6000 : 4000", pipe_l3)

        sel_l3 = _extract_method(
            dpi,
            "static java.util.List<ColgramProxyChain.Relay> selectL3RelayTopCandidatesExcluding(\n"
            "            java.util.List<ColgramProxyChain.Relay> relays, String excludedKey, boolean mainDcTarget)",
        )
        self.assertIn("ColgramWarpMasqueTunnel.isLocalSocksBridgeStarting()", sel_l3)
        self.assertIn("ColgramWarpMasqueTunnel.isLocalSocksBridgeHealthy()", sel_l3)
        self.assertIn("ColgramProxyManager.isTier2PublicSocksRelayHostPort(", sel_l3)

    def test_03_masque_h2_sub200ms_and_cellular_hardening(self):
        masque = (CORE_DIR / "ColgramWarpMasqueTunnel.java").read_text(encoding="utf-8")
        for sym in (
            "BULK_SMALL_CARRIER_TX_WINDOW_BYTES = 65_536L;",
            "BULK_CARRIER_WINDOW_CAP_THRESHOLD_BYTES = 131_072L;",
            "H2_HIGH_PRIO_WINDOW_RESERVE_BYTES = 8_192L;",
            "H2_MAX_COALESCED_DATA_FRAME_BYTES = 16_384;",
            "MAX_TCP_RTO_RETRIES = 8;",
            "H2_CARRIER_TCP_USER_TIMEOUT_MS = 18_000;",
            "H2_SEND_WINDOW_STALL_TIMEOUT_MS = 12_000L;",
            "H2_PING_ACK_TIMEOUT_MS = 9_000L;",
            "H2_EDGE_CONNECT_CAP_MS = 4_000;",
            "H2_EDGE_RACE_STAGGER_MS = {0L, 150L, 300L, 450L};",
            "int initIdleSec = computeAdaptiveTcpKeepIdleSec(initPingMs);",
            "ColgramNativeDesync.applySocketKeepalive(raw, initIdleSec, initIntvlSec, 3, initUserTimeoutMs)",
            "public static boolean probeLocalBridgeLivenessAsync()",
        ):
            self.assertIn(sym, masque, f"Missing CG42 MASQUE symbol: {sym}")

        drain_fn = _extract_method(masque, "private void drainCapsules()")
        self.assertIn("flushPendingAck()", drain_fn)

        tx_fn = _extract_method(masque, "private void txLoop()")
        self.assertIn("pollNextCoalescedDataFrameInto(", tx_fn)

        reserve_fn = _extract_method(masque, "private boolean canBulkConsumeWindowLocked(int dataLen)")
        self.assertIn("H2_HIGH_PRIO_WINDOW_RESERVE_BYTES", reserve_fn)

        rto_fn = _extract_method(masque, "void checkRetransmit(long now)")
        self.assertIn("carrier.peerWindowStalledSinceMs() > 0L", rto_fn)
        self.assertIn("head.retries >= MAX_TCP_RTO_RETRIES", rto_fn)

        win_fn = _extract_method(masque, "long effectiveMaxTxWindowBytes()")
        self.assertIn("BULK_CARRIER_WINDOW_CAP_THRESHOLD_BYTES", win_fn)
        self.assertIn("BULK_SMALL_CARRIER_TX_WINDOW_BYTES", win_fn)

        ensure_fn = _extract_method(masque, "private H2Carrier ensureCarrierInternal(boolean bulk, long timeoutMs)")
        self.assertIn("raceEdgeIpsParallel(", ensure_fn)

    def test_04_proxy_manager_zero_reconnect_and_tier2_quarantine(self):
        pm = (CORE_DIR / "ColgramProxyManager.java").read_text(encoding="utf-8")

        wd_fn = _extract_method(pm, "private static void connectionWatchdogTick()")
        connected_idx = wd_fn.index("lastWedgedUpdatingRstAtMs = 0L;")
        return_idx = wd_fn.index("return;", connected_idx)
        connected_block = wd_fn[connected_idx:return_idx]
        self.assertIn("ColgramDpiBypass.reapSilentWriteDeadSessions(", connected_block)

        watch_fn = _extract_method(pm, "private static void ensureLocalWatchSchedulerRunning()")
        self.assertIn("shouldRecycleLocalBridgeOnWatchStall(", watch_fn)
        self.assertIn("ColgramWarpMasqueTunnel.isLocalSocksBridgeHealthy()", watch_fn)
        self.assertIn("ColgramDpiBypass.hasRecentMainDcRxWithin(20_000L)", watch_fn)

        inv_fn = _extract_method(pm, "private static void invalidateNetworkProbeState(String reason)")
        self.assertIn("shouldPreserveHealthyCellularSessionOnFlap(", inv_fn)
        self.assertIn("ColgramWarpMasqueTunnel.probeLocalBridgeLivenessAsync()", inv_fn)
        self.assertLess(
            inv_fn.index("shouldPreserveHealthyCellularSessionOnFlap("),
            inv_fn.index("ColgramDpiBypass.onTransportSwitch("),
            "Healthy cellular flap preservation MUST short-circuit before onTransportSwitch teardown!",
        )
        self.assertLess(
            inv_fn.index("shouldPreserveHealthyCellularSessionOnFlap("),
            inv_fn.index("ColgramWarpMasqueTunnel::stopLocalSocksBridge"),
            "Healthy cellular flap preservation MUST short-circuit before stopLocalSocksBridge!",
        )

        # Cold-start parallel MASQUE start on persisted strict-L3 hint
        self.assertIn("maybeStartAutoWarpMasqueH2LocalBridge(appContext)", pm)
        start_masque_fn = _extract_method(pm, "static boolean maybeStartAutoWarpMasqueH2LocalBridge(Context ctx)")
        self.assertIn("ColgramDpiBypass.hasRecentPersistedStrictL3Hint()", start_masque_fn)

        # Tier-2 public SOCKS5 quarantine when MASQUE is starting or healthy
        rel_fn = _extract_method(pm, "public static List<ColgramProxyChain.Relay> getReachableRelays()")
        self.assertIn("if (!shouldQuarantineTier2PublicSocksRelays())", rel_fn)

    def test_05_foreground_service_skips_redundant_kicks_when_connected(self):
        fgs = (CORE_DIR / "ColgramForegroundService.java").read_text(encoding="utf-8")
        self.assertIn("cachedCmGetConnectionState", fgs)
        self.assertIn("ConnectionStateConnected", fgs)
        kick_fn = _extract_method(fgs, "static void kickActiveHumanAccounts(")
        self.assertIn("shouldSkipRedundantAccountKick(", kick_fn)
        self.assertLess(
            kick_fn.index("if (alreadyConnected)"),
            kick_fn.index("cachedCmSetPushConnectionEnabled"),
            "Connected accounts MUST skip setPushConnectionEnabled(true)",
        )
        self.assertLess(
            kick_fn.index("if (alreadyConnected)"),
            kick_fn.index("cachedMcGetDifference"),
            "Connected accounts MUST skip getDifference()",
        )


if __name__ == "__main__":
    unittest.main(verbosity=2)
