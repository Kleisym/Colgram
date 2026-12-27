"""CG23 contract & mirror-parity tests for API 33+ TUN DNS, System-DPI app exclusion,
1500ms TLS initial-packet capture, ATYP=3 feed fetching, independent bypass budgets,
and byte-preserving proxy-hop native kernel desync.
"""
from __future__ import annotations

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CORE = ROOT / "colgram-core/src/main/java/org/colgram/core"
VENDOR = ROOT / "vendor/colgram-singbox/src/main/java/org/colgram/singbox"
TEMPLATES = ROOT / "scripts/templates"
TG_SRC = ROOT / "Telegram-Src"


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


def _extract_method(source: str, signature_prefix: str) -> str:
    idx = source.find(signature_prefix)
    if idx < 0:
        raise AssertionError(f"Method not found: {signature_prefix}")
    brace = source.find("{", idx)
    if brace < 0:
        raise AssertionError(f"Opening brace not found: {signature_prefix}")
    depth = 0
    for pos in range(brace, len(source)):
        ch = source[pos]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return source[idx : pos + 1]
    raise AssertionError(f"Unclosed method: {signature_prefix}")


class Cg23VpnProxyContractsTest(unittest.TestCase):
    def test_failure1_api33_tun_dns_routes_exclusion_and_voip_handoff(self):
        vpn = _read(VENDOR / "ColgramVpnService.java")
        open_fn = _extract_method(vpn, "public ParcelFileDescriptor open(TunOptions options)")
        self.assertNotIn("Build.VERSION.SDK_INT < 33 && !v4Excludes.isEmpty()", open_fn)
        self.assertNotIn("computeComplementaryIpv4RoutesViaCore(", open_fn)
        self.assertIn('builder.addRoute("0.0.0.0", 0);', open_fn)
        self.assertIn("subtractIpv4CidrsViaCore(", open_fn)
        self.assertIn("subtractIpv6CidrsViaCore(", open_fn)
        self.assertIn("excludeCidrRoute(builder, cidr)", open_fn)
        self.assertIn("v4TunCidrs", open_fn)
        self.assertIn("v6TunCidrs", open_fn)
        self.assertIn("v6DnsIps", open_fn)
        self.assertIn("builder.addRoute(dnsIp, 32);", open_fn)
        self.assertIn("builder.addRoute(dnsIp, 128);", open_fn)
        self.assertIn("if (systemDpi) {\n                applyPackage(builder, getPackageName(), false);", open_fn.replace("    applyPackage", "applyPackage"))
        self.assertIn("applyPackage(builder, getPackageName(), false);", open_fn)
        self.assertIn("builder.addAllowedApplication(getPackageName());", open_fn)

        start_fn = _extract_method(vpn, "private void startProfile(int startId)")
        self.assertIn("sanitizeThrowableSummary(t)", start_fn)
        self.assertNotIn("t.getMessage()", vpn)
        ipv6_sync = _extract_method(vpn, "private void syncSystemDpiIpv6State()")
        self.assertIn("SYSTEM_DPI_IPV6_DEBOUNCE_MS", ipv6_sync)
        self.assertIn("applyDebouncedSystemDpiIpv6(", ipv6_sync)

        pb = _read(CORE / "ColgramProfileBuilder.java")
        sys_fn = _extract_method(
            pb,
            "public static String forSystemDpiSocks(String host, int port, String username, String password,\n"
            "                                           int localDnsPort, boolean enableIpv6, int masqueTelegramPort)",
        )
        self.assertIn('.put("stack", "gvisor")', sys_fn)
        self.assertIn('.put("ip_is_private", true).put("outbound", "direct")', sys_fn)
        self.assertIn("directOutbound()", sys_fn)
        self.assertIn('.put("log", new JSONObject().put("level", "warn").put("timestamp", true))', sys_fn)
        self.assertNotIn('.put("disabled", true)', sys_fn)
        excl_fn = _extract_method(pb, "static String[] systemDpiRouteExcludeCidrs(boolean enableIpv6)")
        for cidr in ("100.64.0.0/10", "0.0.0.0/8", "240.0.0.0/4", "255.255.255.255/32", "ff00::/8"):
            self.assertIn(f'"{cidr}"', excl_fn)
        self.assertIn("public static java.util.List<String> subtractIpv4Cidrs(", pb)
        self.assertIn("public static java.util.List<String> subtractIpv6Cidrs(", pb)

        tun = _read(CORE / "ColgramCallSocksTunnel.java")
        tun_status = _extract_method(tun, "public static String status(Context context, boolean localDpi)")
        self.assertNotIn("systemDpiStatus", tun_status)
        tun_start = _extract_method(tun, "public static long startLocalDpi(Context context)")
        self.assertIn("stopSystemDpi(app);", tun_start)
        self.assertIn("awaitStopped(app, 3_500L)", tun_start)

        routes = _read(TEMPLATES / "ColgramCallRoutes.java")
        self.assertIn("wasSystemDpiRunning", routes)
        routes_start = _extract_method(routes, "private static void start(Pending work)")
        self.assertIn("ColgramCallSocksTunnel.stopSystemDpi(work.app);", routes_start)
        routes_stop = _extract_method(routes, "private static void stopOwned(Pending work)")
        self.assertIn("ColgramCallSocksTunnel.startSystemDpi(work.app);", routes_stop)

        pm = _read(CORE / "ColgramProxyManager.java")
        net_tr = _extract_method(pm, "public static void onSystemNetworkTransition(")
        self.assertIn("ColgramCallSocksTunnel.isSystemDpiStartingOrRunning(ctx)", net_tr)
        dpi_tr = _extract_method(pm, "public static void onSystemDpiTransition(final boolean active)")
        self.assertIn("shouldSkipSystemDpiTeardown(active, tgConnected", dpi_tr)

    def test_failure1_1500ms_initial_packet_and_late_clienthello_desync(self):
        dpi = _read(CORE / "ColgramDpiBypass.java")
        wait_fn = _extract_method(dpi, "static int initialPacketWaitMs(int destPort)")
        self.assertIn("1500 : 80", wait_fn)
        ports_fn = _extract_method(dpi, "static boolean isClientSpeaksFirstPort(int destPort)")
        for port in ("443", "80", "8443", "8080"):
            self.assertIn(f"destPort == {port}", ports_fn)
        pipe_adv = _extract_method(
            dpi,
            "private static void pipeWithAdvancedDesync(final Socket client, final Socket dest, final CallListener call,\n"
            "                                               final long generation, final boolean telegram,\n"
            "                                               final String destHost, final int destPort,\n"
            "                                               final boolean isMedia, final long startEpoch,\n"
            "                                               final boolean proxyHop)",
        )
        self.assertIn("initialPacketWaitMs(destPort)", pipe_adv)
        self.assertNotIn(", 80, 220)", pipe_adv)
        pipe_std = _extract_method(
            dpi,
            "private static void pipeStandardOrWsSession(final Socket client, final Socket dest, final CallListener call,\n"
            "                                                final long generation, final boolean telegram,\n"
            "                                                final String destHost, final int destPort,\n"
            "                                                final boolean overlayActive, final byte[] firstPayload,\n"
            "                                                final boolean looksTls, final String hostKey,\n"
            "                                                final boolean isMedia, final long startEpoch,\n"
            "                                                final boolean proxyHop)",
        )
        self.assertIn("extractLateInitialDesyncPayload(", pipe_std)
        self.assertIn("sendDesynced(dest, dout, lateInitPayload", pipe_std)

    def test_failure2_atyp3_feed_fetch_independent_budgets_and_proxy_hop_desync(self):
        pm = _read(CORE / "ColgramProxyManager.java")
        self.assertIn("newBgPool(14, \"colgram-feed\")", pm)
        self.assertIn("SOURCE_BATCH_TIMEOUT_MS = 18_000L;", pm)
        self.assertIn("BYPASS_SELECTION_TCP_TIMEOUT_MS = 2_800;", pm)
        self.assertIn("CELLULAR_BYPASS_SELECTION_TCP_TIMEOUT_MS = 3_500;", pm)
        self.assertIn("DIRECT_BYPASS_RETRY_DELAY_MS = 5_000L;", pm)

        http_budget = _extract_method(pm, "private static int dpiBypassFeedBudgetMs()")
        self.assertIn("10_000 : 8_500", http_budget)
        http_bridge = _extract_method(pm, "private static String httpGetViaDpiBypassBridge(")
        self.assertIn("ColgramDohResolver.createProtectedConnectProxy(", http_bridge)
        self.assertIn("Math.max(1_200, Math.min(10_000, budgetMs))", http_bridge)
        http_get = _extract_method(pm, "private static String httpGet(String sourceUrl)")
        self.assertIn("14_000L", http_get)
        self.assertIn("shouldAllowLocalBypassForCatalogProbe(", http_get)
        self.assertIn("httpGetViaDpiBypassBridge(url, dpiBypassFeedBudgetMs())", http_get)
        self.assertIn("httpGetOnce(url, java.net.Proxy.NO_PROXY", http_get)
        http_l3 = _extract_method(pm, "private static String httpGetL3Fast(String sourceUrl, int budgetMs)")
        self.assertIn("httpGetViaDpiBypassBridge(url, Math.min(bounded, dpiBypassFeedBudgetMs()))", http_l3)
        multi = _extract_method(pm, "private static String httpGetViaNativeMultiSplit(")
        self.assertNotIn('"vk.com"', multi)

        bypass_probe = _extract_method(pm, "private static SelectionTcpResult probePublicCandidateTcpViaBypass(")
        self.assertNotIn("long started)", bypass_probe.splitlines()[1])
        self.assertIn("bypassSelectionTcpBudgetMs()", bypass_probe)

        chk = _extract_method(pm, "private static boolean checkOneInternal(")
        self.assertIn("mainHandler.postDelayed(timeout, NATIVE_CHECK_TIMEOUT_MS);", chk)
        self.assertIn("mainHandler.postDelayed(directBypassCutoff, DIRECT_BYPASS_RETRY_DELAY_MS);", chk)

        gp = _read(CORE / "ColgramGuestProxyProbe.java")
        self.assertIn("DIRECT_FIRST_PROBE_TIMEOUT_MS = 3_500L;", gp)
        self.assertIn("long directTimeoutMs = bypassEligible ? DIRECT_FIRST_PROBE_TIMEOUT_MS : CHECK_TIMEOUT_MS;", gp)
        bg_guest = _extract_method(pm, "private static boolean startBackgroundGuestProbe(")
        self.assertIn("shouldPreferBypassForBackgroundProbe(candidate, selection.network)", bg_guest)
        self.assertIn("allowLocalBypassInCurrentCatalogScan()", bg_guest)
        self.assertIn("recordDirectMtprotoProbeOutcome(", bg_guest)

        nd = _read(CORE / "ColgramNativeDesync.java")
        self.assertIn("public void sendProxyHopDesync(", nd)
        dpi = _read(CORE / "ColgramDpiBypass.java")
        hop = _extract_method(dpi, "static void sendProxyHopDesynced(")
        self.assertIn("dest instanceof ColgramNativeDesync.NativeSocket", hop)
        self.assertIn("sendProxyHopDesync(", hop)
        self.assertNotIn("writeTlsRecordSplitAt", hop)
        self.assertNotIn("executeParallelReplayPlan", hop)
        self.assertIn("runReplayableProxyHopSession(", dpi)
        self.assertIn("buildProxyHopFallbackModes(", dpi)

    def test_cg24_dns_truncation_udp_api32_jni_and_passive_catalog_discovery_locks(self):
        dns = _read(CORE / "ColgramLocalDnsProxy.java")
        empty_fn = _extract_method(dns, "static byte[] buildEmptyNoErrorReply(byte[] query)")
        servfail_fn = _extract_method(dns, "static byte[] buildServFailReply(byte[] query)")
        self.assertIn("questionSectionEndOffset(query)", empty_fn)
        self.assertIn("Arrays.copyOf(query, end)", empty_fn)
        self.assertNotIn("query.clone()", empty_fn)
        self.assertIn("questionSectionEndOffset(query)", servfail_fn)
        self.assertIn("Arrays.copyOf(query, end)", servfail_fn)
        self.assertNotIn("query.clone()", servfail_fn)

        udp = _read(CORE / "ColgramUdpTunnel.java")
        self.assertNotIn(".transferTo(", udp)
        self.assertIn("COPY_BUF_SIZE = 16 * 1024", udp)
        self.assertIn("new byte[COPY_BUF_SIZE]", udp)
        self.assertIn("borrowCopyBuf()", udp)

        desync_c = _read(ROOT / "colgram-core/src/main/cpp/colgram_desync.c")
        fd_prot = _extract_method(desync_c, "static int invoke_fd_protector(")
        self.assertIn("GetMethodID", fd_prot)
        self.assertGreaterEqual(fd_prot.count("ExceptionClear"), 2)

        jni_bridge = _read(ROOT / "tools/warpgo/native/jni_bridge.c")
        set_vpn = _extract_method(jni_bridge, "Java_org_colgram_core_ColgramMasqueNative_colgram_1masque_1set_1vpn(")
        self.assertIn("vpn_vm = NULL;", set_vpn)
        prot_fd = _extract_method(jni_bridge, "int colgram_masque_protect_fd(int fd)")
        self.assertIn("if (vm == NULL || active_service == NULL) return 1;", prot_fd)

        pm = _read(CORE / "ColgramProxyManager.java")
        self.assertIn("static boolean catalogDiscoveryNeeded()", pm)
        self.assertIn("catalogDiscoveryNeeded()", _extract_method(pm, "private static boolean backgroundRelayOrProxyWorkNeeded(boolean manual)"))
        self.assertIn("catalogDiscoveryNeeded()", _extract_method(pm, "private static boolean catalogChecksAllowed()"))
        self.assertIn("if (!ColgramConfig.isAutoProxyEnabled()) return;", _extract_method(pm, "private static void autoConnectIfBlocked()"))
        self.assertIn("if (!ColgramConfig.isAutoProxyEnabled()) return;", _extract_method(pm, "private static void applyEmergencyVerifiedProxyIfL3Blocked()"))
        bj = _read(CORE / "ColgramBootJobService.java")
        self.assertIn("ColgramProxyManager.catalogDiscoveryNeeded()", bj)

    def test_cg23_mirrors_byte_identical_with_telegram_src(self):
        if not (TG_SRC / "TMessagesProj").is_dir():
            return
        pairs = [
            (VENDOR / "ColgramVpnService.java", TG_SRC / "colgram-singbox/src/main/java/org/colgram/singbox/ColgramVpnService.java"),
            (CORE / "ColgramCallSocksTunnel.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramCallSocksTunnel.java"),
            (CORE / "ColgramProfileBuilder.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramProfileBuilder.java"),
            (CORE / "ColgramDpiBypass.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramDpiBypass.java"),
            (CORE / "ColgramNativeDesync.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramNativeDesync.java"),
            (CORE / "ColgramProxyManager.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramProxyManager.java"),
            (CORE / "ColgramGuestProxyProbe.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramGuestProxyProbe.java"),
            (CORE / "ColgramDohResolver.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramDohResolver.java"),
            (TEMPLATES / "ColgramCallRoutes.java", TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ColgramCallRoutes.java"),
        ]
        for src, dst in pairs:
            self.assertTrue(dst.is_file(), f"Missing mirror: {dst}")
            self.assertEqual(src.read_bytes(), dst.read_bytes(), f"Mirror drift: {src} != {dst}")


if __name__ == "__main__":
    unittest.main()
