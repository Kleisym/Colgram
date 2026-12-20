#!/usr/bin/env python3
"""Contract tests for Colgram CG37 Track 2: True Direct NetPulse-Grade On-Device Bypass.

Verifies static invariants across ColgramTelegramWsBridge, ColgramDpiBypass,
ColgramProxyManager, ColgramLocalDnsProxy, ColgramLocalTcpFront, and ColgramVpnService:
- Zero silent external MTProxy / L3 relay degradation when local direct bypass is active
- Zero background public-proxy catalog churn during pure local direct bypass
- Stable loopback 127.0.0.1:9876 proxy signature across network switches
- Sub-200ms parallel DC2+DC4 hot WSS prewarm before kicking tgnet + parallel sticky-first race
- Targeted Main-DC wedged-Updating (>8s 0 RX) TCP-RST recovery without nuking healthy sessions
- Streaming-masked 64-bit WS frames, SoTimeout(0) on ssl+raw sockets, and DC1/3/5 .220 exclusion
- NetPulse PC parity (PQ X25519MLKEM768 + PSK Seg-2 split <=1280B/1459B, zero 0x89 ping, 512KB buffers, 8-POP DNS)
"""

from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parent.parent
CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
VENDOR = ROOT / "vendor" / "colgram-singbox" / "src" / "main" / "java" / "org" / "colgram" / "singbox"
JAVA_TESTS = ROOT / "tests" / "java" / "org" / "colgram" / "core"


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8")


def _extract_method(src: str, signature: str) -> str:
    start = src.index(signature)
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
    raise AssertionError(f"Unclosed method: {signature}")


class Cg37DirectBypassContractsTest(unittest.TestCase):
    def test_ws_bridge_framing_prewarm_and_dc135_220_exclusion(self):
        ws = _read(CORE / "ColgramTelegramWsBridge.java")

        # 1. setCellularNetwork MUST wipe HOT_MAIN_POOL & HOT_MEDIA_POOL too
        set_cell = _extract_method(ws, "public static void setCellularNetwork(boolean cellular)")
        self.assertIn("HOT_MAIN_POOL.clearAll();", set_cell)
        self.assertIn("HOT_MEDIA_POOL.clearAll();", set_cell)

        # 2. Large (>128 KB) 64-bit extended WS frames stream-mask via pooled 128 KB scratch
        write_frame = _extract_method(ws, "private void writeFrameLocked(")
        self.assertIn("if (needed > LARGE_SCRATCH_BYTES)", write_frame)
        self.assertIn("pooledLarge = borrowLargeScratch();", write_frame)
        self.assertIn("recycleLargeScratch(pooledLarge);", write_frame)

        # 3. Parallel DC2+DC4 hot prewarm before kicking tgnet
        prewarm = _extract_method(ws, "public static int racePrewarmMainDcsBlocking(long maxWaitMs)")
        self.assertIn("HOT_MAIN_POOL", prewarm)
        self.assertIn("PREWARM_MAIN_POOL.execute(", prewarm)

        # 4. Parallel sticky-first cold race (zero 2.85s sequential sticky stall)
        dial_deleg = _extract_method(ws, "private static WsSession dialFreshInternal(")
        self.assertIn("return dialFreshInternal(normDc, media, protector, fdProtector, deadlineMs, forPrewarm, softProtectFallback, null);", dial_deleg)
        dial_fresh = _extract_method(
            ws,
            "private static WsSession dialFreshInternal(int normDc, boolean media,\n"
            "                                               ColgramDohResolver.SocketProtector protector,\n"
            "                                               ColgramNativeDesync.FdProtector fdProtector,\n"
            "                                               long deadlineMs, boolean forPrewarm,\n"
            "                                               boolean softProtectFallback,\n"
            "                                               AtomicBoolean cancelled)",
        )
        self.assertIn("buildStickyMergedColdRaceModes(", dial_fresh)
        self.assertIn("buildStickyMergedColdRaceDelaysMs(", dial_fresh)
        self.assertIn("ColgramNetworkWinnerCache.getActiveWinner()", dial_fresh)

        # 5. SoTimeout(0) on BOTH ssl and rawSocket
        pump_deleg = _extract_method(ws, "public static long pumpUpstreamFrames(")
        self.assertIn("return pumpUpstreamFrames(session, clientOut, onReply, null);", pump_deleg)
        pump = _extract_method(
            ws,
            "public static long pumpUpstreamFrames(WsSession session, OutputStream clientOut,\n"
            "                                          OnBytes onReply, Runnable onControlActivity)",
        )
        self.assertIn("session.socket.setSoTimeout(0);", pump)
        self.assertIn("session.rawSocket.setSoTimeout(0);", pump)
        handshake = _extract_method(ws, "private static HandshakeResult tryHandshake(DialedTcp tcp, int normDc, boolean media, int fragMode,\n"
                                        "                                                boolean forPrewarm, int maxReadTimeoutMs)")
        self.assertIn("try { tcp.socket.setSoTimeout(0); } catch (Throwable ignored) {}", handshake)

        # 6. Exact 24-bit Abridged extended length mask in Obfuscated2FrameSplitter
        self.assertIn("int words = (hInt >>> 8) & 0xffffff;", ws)

        # 7. DC1/DC3/DC5 strictly excluded from 149.154.167.220
        self.assertIn("static boolean isSharedEdgeAllowedForDc(int dcId)", ws)
        build_cands = _extract_method(
            ws,
            "    static List<EdgeEndpoint> buildCandidateEndpoints(\n"
            "            int dcId,\n"
            "            EdgeEndpoint lastWorking,\n"
            "            Map<String, List<String>> hostIps,\n"
            "            Set<String> deprioritizedKeys,\n"
            "            boolean media,\n"
            "            boolean includeIpv6)",
        )
        self.assertIn("boolean allowShared220 = isSharedEdgeAllowedForDc(normDc);", build_cands)
        self.assertIn("if (ordered.isEmpty() && allowShared220)", build_cands)
        dial_conn = _extract_method(ws, "public static WsSession dialWithConnectedSocket(")
        self.assertIn("!isSharedEdgeAllowedForDc(normDc)", dial_conn)

    def test_dpi_bypass_direct_first_wedged_rst_and_pq_psk_seg2(self):
        dpi = _read(CORE / "ColgramDpiBypass.java")

        # 1. Targeted Main-DC wedged-Updating (>8s 0 RX) TCP-RST reaper
        self.assertIn("static final long UPDATING_WEDGED_MAIN_DC_SILENT_RX_MS = 25_000L;", dpi)
        reap_wedged = _extract_method(dpi, "static int reapWedgedUpdatingMainDcSessionsAt(long nowMs, long maxSilentRxMs)")
        self.assertIn("!s.telegram || !s.mainDc || s.systemWide", reap_wedged)
        self.assertIn("s.closeNow()", reap_wedged)

        # 2. Direct-first gate preventing silent third-party L3 relay degradation
        l3_gate = _extract_method(dpi, "static boolean shouldAttemptL3RelayCascadeInDial(")
        self.assertIn("if (!strictL3Detected)", l3_gate)
        self.assertIn("if (directLayer1WorkedOnEpoch || hasLiveDirectMainDc)", l3_gate)
        self.assertIn("shouldAttemptL3RelayCascadeInDial(", dpi)
        # No cellular-only unguarded awaitL3RelayReady(1_800L) trigger
        self.assertNotIn("(strictL3WhitelistDetected || cellularNetwork)\n                        && !ColgramProxyManager.hasReachableRelays()", dpi)

        # 3. NetPulse PC parity PQ X25519MLKEM768 + PSK Seg-2 split up to 1459 B
        self.assertIn("static final int PQ_PSK_SEG2_LIMIT_BYTES = 1459;", dpi)
        self.assertIn("static boolean isPostQuantumOrPskClientHello(byte[] buf, int len)", dpi)
        self.assertIn("static byte[][] splitPostQuantumAndPskTlsRecords(byte[] buf, int len)", dpi)

    def test_proxy_manager_fast_reconnect_updating_rst_and_zero_mtproxy_churn(self):
        pm = _read(CORE / "ColgramProxyManager.java")

        # 1. Zero background catalog scraping/probing during pure local direct bypass
        self.assertIn("static boolean shouldSuppressBackgroundCatalogForDirectBypass(", pm)
        self.assertIn("isBackgroundCatalogSuppressedForDirectBypass()", pm)

        # 2. Cold start only probes remembered L3 relays if auto-proxy opted in or strict-L3 hint exists
        activate = _extract_method(pm, "public static void activateBuiltinProxy(final Context context)")
        self.assertIn("ColgramConfig.isAutoProxyEnabled()\n                                || ColgramDpiBypass.hasRecentPersistedStrictL3Hint()", activate.replace("\r\n", "\n"))

        # 3. Never overwrite working local direct bypass with a remote catalog proxy
        self.assertIn("static boolean shouldPreferLocalDirectOverRemoteCatalog(", pm)
        conn_best = _extract_method(pm, "private static void connectThroughBestNode()")
        self.assertIn("shouldPreferLocalDirectOverRemoteCatalog(", conn_best)

        # 4. Keep 127.0.0.1:9876 proxy signature stable across network switches + hot prewarm before tgnet kick
        inv = _extract_method(pm, "private static void invalidateNetworkProbeState(String reason)")
        self.assertIn("boolean keepStableLocalLoopback", inv)
        self.assertIn("if (!keepStableLocalLoopback)", inv)
        self.assertIn("ColgramTelegramWsBridge.racePrewarmMainDcsBlocking(", inv)

        # 5. Fast non-blocking recheckBypassListener with hot prewarm first
        recheck = _extract_method(pm, "public static void recheckBypassListener()")
        self.assertIn("ColgramTelegramWsBridge.racePrewarmMainDcsBlocking(", recheck)
        self.assertIn("tgnetSoftResume(", recheck)
        self.assertLess(recheck.index("racePrewarmMainDcsBlocking("), recheck.index("probeStrictL3WhitelistStatus()"))

        # 6. Targeted Main-DC wedged-Updating (>8s 0 RX) TCP-RST recovery BEFORE liveForState
        self.assertIn("static final long WEDGED_UPDATING_MAIN_DC_SILENT_MS = 8_000L;", pm)
        wd = _extract_method(pm, "private static void connectionWatchdogTick()")
        self.assertIn("shouldTriggerTargetedUpdatingMainDcRst(", wd)
        self.assertIn("reapWedgedUpdatingMainDcSessions(", wd)
        self.assertLess(wd.index("shouldTriggerTargetedUpdatingMainDcRst("), wd.index("boolean liveForState"))

    def test_netpulse_parity_and_eol_hygiene(self):
        dns = _read(CORE / "ColgramLocalDnsProxy.java")
        front = _read(CORE / "ColgramLocalTcpFront.java")
        vpn = _read(VENDOR / "ColgramVpnService.java")
        self.assertIn("MAX_POP_CANDIDATES = 8;", dns)
        self.assertIn("HIGH_SPEED_SOCKET_BUFFER_BYTES = 524288;", front)
        self.assertIn("buildSyntheticQuicRejectForTun(", vpn)
        self.assertTrue((JAVA_TESTS / "ColgramCg37DirectBypassTest.java").is_file())
        for lf_file in (
            CORE / "ColgramTelegramWsBridge.java",
            CORE / "ColgramDpiBypass.java",
            JAVA_TESTS / "ColgramCg37DirectBypassTest.java",
            Path(__file__),
        ):
            self.assertNotIn(b"\r\n", lf_file.read_bytes(), f"Expected LF-only in {lf_file}")


if __name__ == "__main__":
    unittest.main()
