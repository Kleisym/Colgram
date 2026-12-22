"""CG20 Workstream A contract, mirror, privacy, EOL, and 2-pass patcher verification."""
from __future__ import annotations

import contextlib
import importlib.util
import io
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
TG_SRC = ROOT / "Telegram-Src"

WSA_MIRRORS = (
    ("colgram-core/src/main/java/org/colgram/core/ColgramProxyManager.java",
     "Telegram-Src/colgram-core/src/main/java/org/colgram/core/ColgramProxyManager.java"),
    ("colgram-core/src/main/java/org/colgram/core/ColgramDpiBypass.java",
     "Telegram-Src/colgram-core/src/main/java/org/colgram/core/ColgramDpiBypass.java"),
    ("colgram-core/src/main/java/org/colgram/core/ColgramLocalTcpFront.java",
     "Telegram-Src/colgram-core/src/main/java/org/colgram/core/ColgramLocalTcpFront.java"),
    ("colgram-core/src/main/java/org/colgram/core/ColgramGuestProxyProbe.java",
     "Telegram-Src/colgram-core/src/main/java/org/colgram/core/ColgramGuestProxyProbe.java"),
    ("colgram-core/src/main/java/org/colgram/core/ColgramDohResolver.java",
     "Telegram-Src/colgram-core/src/main/java/org/colgram/core/ColgramDohResolver.java"),
    ("vendor/colgram-singbox/src/main/java/org/colgram/singbox/ColgramVpnService.java",
     "Telegram-Src/colgram-singbox/src/main/java/org/colgram/singbox/ColgramVpnService.java"),
)


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8").replace("\r\n", "\n")


def _extract_method(source: str, signature: str) -> str:
    idx = source.index(signature)
    brace = source.index("{", idx)
    depth = 0
    for pos in range(brace, len(source)):
        ch = source[pos]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return source[idx : pos + 1]
    raise AssertionError(f"Unclosed method: {signature}")


class Cg20ProxyVpnContractsTest(unittest.TestCase):
    def test_wsa_mirrors_are_byte_identical_and_eol_clean(self):
        if (TG_SRC / "TMessagesProj").is_dir():
            for src_rel, dst_rel in WSA_MIRRORS:
                src = ROOT / src_rel
                dst = ROOT / dst_rel
                self.assertTrue(src.is_file(), f"Missing {src_rel}")
                self.assertTrue(dst.is_file(), f"Missing mirror {dst_rel}")
                self.assertEqual(src.read_bytes(), dst.read_bytes(), f"Mirror mismatch: {src_rel} != {dst_rel}")

        eol = subprocess.run([sys.executable, str(SCRIPTS / "eol-check.py")], cwd=ROOT, capture_output=True, text=True)
        self.assertEqual(eol.returncode, 0, eol.stdout + eol.stderr)
        for target in ("colgram-core", "scripts"):
            priv = subprocess.run(
                [sys.executable, str(SCRIPTS / "verify-privacy.py"), "--strict", target],
                cwd=ROOT, capture_output=True, text=True,
            )
            self.assertEqual(priv.returncode, 0, priv.stdout + priv.stderr)

    def test_deliverable1_bypass_routed_feed_fetching_and_doh_atyp3(self):
        pm = _read(ROOT / "colgram-core/src/main/java/org/colgram/core/ColgramProxyManager.java")
        self.assertIn("SOURCE_BATCH_TIMEOUT_MS = 18_000L;", pm)

        http_bridge = _extract_method(pm, "private static String httpGetViaDpiBypassBridge(")
        self.assertIn("ColgramDpiBypass.activePort()", http_bridge)
        self.assertIn("ColgramDohResolver.createProtectedConnectProxy(", http_bridge)

        http_get = _extract_method(pm, "private static String httpGet(String sourceUrl)")
        self.assertIn("ColgramDpiBypass.isBound() && !hasSystemVpn(appContext)", http_get)
        self.assertLess(http_get.index("httpGetViaDpiBypassBridge(url, dpiBypassFeedBudgetMs())"),
                        http_get.index("httpGetViaNativeMultiSplit(url,"))
        self.assertIn("httpGetOnce(url, java.net.Proxy.NO_PROXY", http_get)

        http_l3 = _extract_method(pm, "private static String httpGetL3Fast(String sourceUrl, int budgetMs)")
        self.assertIn("ColgramDpiBypass.isBound() && !hasSystemVpn(appContext)", http_l3)
        self.assertLess(http_l3.index("httpGetViaDpiBypassBridge(url, Math.min(bounded, dpiBypassFeedBudgetMs()))"),
                        http_l3.index("httpGetViaNativeMultiSplit(url, bounded)"))

        http_once = _extract_method(pm, "private static String httpGetOnce(")
        self.assertIn("boolean isSocksProxy = proxy != null && proxy.type() == java.net.Proxy.Type.SOCKS;", http_once)
        self.assertIn("if (!isSocksProxy && ColgramConfig.isDohEnabled()", http_once)
        self.assertIn("!hasNonDirectProxy", http_once)
        self.assertIn("catch (IOException socksOrDnsFailure)", http_once)
        self.assertIn("ColgramDohResolver.createSniOverrideFactory(host, proxy)", http_once)
        self.assertIn("openConnection(proxy)", http_once)
        self.assertIn("setInstanceFollowRedirects(false)", http_once)
        self.assertNotIn("ColgramHttp.getFast", http_once)

        fetch_feeds = _extract_method(pm, "private static void fetchSourceFeedsConcurrently()")
        self.assertIn("sourceRound", fetch_feeds)
        self.assertIn("% PROXY_SOURCES_MTPROTO_LINKS.length", fetch_feeds)
        self.assertIn("% PROXY_SOURCES_SOCKS.length", fetch_feeds)
        self.assertIn("% PROXY_SOURCES_MTPROTO_JSON.length", fetch_feeds)
        self.assertIn("selectFeedWindow(", pm)

        doh = _read(ROOT / "colgram-core/src/main/java/org/colgram/core/ColgramDohResolver.java")
        splice = _extract_method(doh, "private static void spliceBridge(")
        self.assertIn("CountDownLatch", splice)
        self.assertIn("await(", splice)
        sni_fac = _extract_method(doh, "public static javax.net.ssl.SSLSocketFactory createSniOverrideFactory(\n"
                                       "            final String sniHost, final java.net.Proxy proxy)")
        self.assertIn("ColgramSocks5Codec.requestConnectHost(", sni_fac)
        self.assertIn("effectiveHost(host.getHostName())", sni_fac)

    def test_deliverable2_proxy_hop_desync_and_local_tcp_front(self):
        dpi = _read(ROOT / "colgram-core/src/main/java/org/colgram/core/ColgramDpiBypass.java")
        self.assertIn("PROXY_HOP_FIRST_REPLY_TIMEOUT_MS = 3500;", dpi)
        self.assertIn("PROXY_HOP_BYPASS_METHOD = (byte) 0x81;", dpi)

        hop_desync = _extract_method(dpi, "static void sendProxyHopDesynced(")
        self.assertNotIn("writeTlsRecordSplitAt", hop_desync)
        self.assertNotIn("executeParallelReplayPlan", hop_desync)

        pipe_adv = _extract_method(dpi, "private static void pipeWithAdvancedDesync(final Socket client, final Socket dest, final CallListener call,\n"
                                        "                                               final long generation, final boolean telegram,\n"
                                        "                                               final String destHost, final int destPort,\n"
                                        "                                               final boolean isMedia, final long startEpoch,\n"
                                        "                                               final boolean proxyHop)")
        self.assertIn("if (!proxyHop && !overlayActive && firstPayload.length > 1 && (looksTls || looksHttp))", pipe_adv)

        l3_elig_2 = _extract_method(dpi, "static boolean isEligibleForL3RelayCascade(String targetHost, int targetPort)")
        self.assertIn("if (ColgramSessionHygiene.isBotApiHost(trimmed)) return false;", l3_elig_2)
        l3_elig_3 = _extract_method(dpi, "static boolean isEligibleForL3RelayCascade(String targetHost, int targetPort, boolean isProxyHop)")
        self.assertIn("isProxyHop", l3_elig_3)

        l3_cascade = _extract_method(dpi, "static Socket connectViaL3RelayCascade(String targetHost, int targetPort, int timeoutMs,\n"
                                          "                                           ColgramDohResolver.SocketProtector protector,\n"
                                          "                                           java.util.List<ColgramProxyChain.Relay> relays,\n"
                                          "                                           boolean isProxyHop,\n"
                                          "                                           long wallDeadlineMs)")
        self.assertIn("if (isProxyHop) {", l3_cascade)
        self.assertIn("for (ColgramProxyChain.Relay relay : top)", l3_cascade)

        front = _read(ROOT / "colgram-core/src/main/java/org/colgram/core/ColgramLocalTcpFront.java")
        self.assertIn("public ColgramLocalTcpFront(String host, int port) throws IOException", front)
        self.assertIn("public ColgramLocalTcpFront(String host, int port, boolean viaLocalBypass) throws IOException", front)
        self.assertIn("isActiveFrontPort(", front)
        self.assertIn("ColgramDpiBypass.PROXY_HOP_BYPASS_METHOD", front)
        self.assertIn("ColgramSocks5Codec.requestDomainConnectAfterAuth(", front)

    def test_deliverable3_unified_reachability_and_probe_fallback(self):
        pm = _read(ROOT / "colgram-core/src/main/java/org/colgram/core/ColgramProxyManager.java")
        self.assertIn("public enum Reachability { UNKNOWN, DIRECT, VIA_LOCAL_BYPASS, DEAD }", pm)
        self.assertIn("probePublicCandidateTcpViaBypass(", pm)
        self.assertIn("testProxyViaLocalBypass(", pm)
        self.assertIn("new ColgramLocalTcpFront(item.address, item.port, true)", pm)
        self.assertIn("new ColgramLocalTcpFront(proxy.address, proxy.port, useBypass)", pm)
        self.assertIn("proxy.reachability != ProxyItem.Reachability.DEAD",
                      _extract_method(pm, "private static boolean isPubliclySelectable(ProxyItem proxy)"))

        probe = _read(ROOT / "colgram-core/src/main/java/org/colgram/core/ColgramGuestProxyProbe.java")
        self.assertIn("public interface RouteResult", probe)
        self.assertIn("new ColgramLocalTcpFront(host, port, true)", probe)
        self.assertIn("!ColgramProxyManager.hasExternalSystemVpn(context)", probe)

    def test_deliverable4_hotspot_and_third_party_vpn_regression_locks(self):
        dpi = _read(ROOT / "colgram-core/src/main/java/org/colgram/core/ColgramDpiBypass.java")
        self.assertIn("public static void setActiveSystemDpiVpn(android.net.VpnService vpn)", dpi)
        self.assertIn("public static void invalidateOverlayVpnCache()", dpi)
        self.assertIn("public static boolean clearStaleL3WhitelistIfRecovered()", dpi)
        self.assertIn("strictL3ShortCircuited", dpi)

        wl = _extract_method(dpi, "public static boolean probeStrictL3WhitelistStatus()")
        self.assertIn("entryEpoch = currentNetworkEpoch()", wl)
        self.assertIn("if (isOverlayVpnActive())", wl)
        self.assertIn("strictL3WhitelistDetected = false;", wl)

        skip_ws = _extract_method(dpi, "static boolean shouldSkipRawForWs(")
        self.assertNotIn("overlayActive || wsWorked", skip_ws)

        est = _extract_method(dpi, "private static Socket establishConnection(String host, int port, InetSocketAddress primary)")
        self.assertIn("boolean overlayPassthrough = !isProtected && isOverlayVpnActive();", est)
        self.assertIn("ColgramSocketConnectRace.connectPreferred(", est)

        vpn = _read(ROOT / "vendor/colgram-singbox/src/main/java/org/colgram/singbox/ColgramVpnService.java")
        on_rev = _extract_method(vpn, "public void onRevoke()")
        self.assertIn("setActiveSystemDpiVpn", on_rev)
        self.assertLess(on_rev.index("setActiveSystemDpiVpn"), on_rev.index("stop(this);"))

        pm = _read(ROOT / "colgram-core/src/main/java/org/colgram/core/ColgramProxyManager.java")
        # L4: no literal resetL3WhitelistCache() inside if (isStrictL3WhitelistDetected()) branch of refreshBypassAfterLocalStall
        stall = _extract_method(pm, "private static void refreshBypassAfterLocalStall()")
        self.assertIn("ColgramDpiBypass.clearStaleL3WhitelistIfRecovered();", stall)
        if_part = stall.split("if (ColgramDpiBypass.isStrictL3WhitelistDetected()) {", 1)[1].split("} else {", 1)[0]
        self.assertNotIn("resetL3WhitelistCache()", if_part)
        # L6: hotspot check stays delegated to isMeteredWifiHotspot(caps); NOT_METERED only feeds mask dedup
        self.assertIn("isMeteredWifiHotspot(", pm)
        ncb_tail = pm.split("private static final class NetworkCallbackBridge", 1)[1]
        self.assertIn("boolean meteredHotspot = isMeteredWifiHotspot(caps);", ncb_tail)
        self.assertNotIn("!caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)", ncb_tail)
        self.assertIn("lastThirdPartyVpnActive", ncb_tail)
        # L7: onLost checks
        self.assertIn("ColgramDpiBypass.closeAllActiveSessions();", pm)
        self.assertIn("ColgramDpiBypass.closeAllSystemWideSessions();", pm)
        # L8 checks
        has_vpn_fn = _extract_method(pm, "private static boolean hasSystemVpn(Context context)")
        self.assertNotIn("return true;", has_vpn_fn)
        self.assertNotIn("tgnetForceReconnect(", _extract_method(pm, "public static void onScreenTurnedOn()"))
        self.assertNotIn("tgnetForceReconnect(", _extract_method(pm, "public static void onAppForegrounded()"))
        self.assertNotIn("ColgramDpiBypass.stop()", pm)

    def test_guest_and_bypass_patchers_two_pass_isolated_idempotency(self):
        if not (TG_SRC / "TMessagesProj").is_dir():
            self.skipTest("Telegram-Src not cloned")
        sys.path.insert(0, str(SCRIPTS))
        import bypass_bg_patches
        import test_bypass_bg_contracts as tbb
        import guest_proxy_patches

        ap_spec = importlib.util.spec_from_file_location("apply_patches_cg20_test", SCRIPTS / "apply-patches.py")
        ap = importlib.util.module_from_spec(ap_spec)
        ap_spec.loader.exec_module(ap)

        rels = list(tbb.TRACK_A_TELEGRAM_RELS) + [
            "TMessagesProj/src/main/AndroidManifest.xml",
            "TMessagesProj/src/main/java/org/telegram/messenger/NativeLoader.java",
            "TMessagesProj/src/main/java/org/telegram/tgnet/ColgramGuestProxyService.java",
        ]
        with tempfile.TemporaryDirectory() as tmpdir:
            tmp = Path(tmpdir)
            for rel in dict.fromkeys(rels):
                src = TG_SRC / rel
                if src.is_file():
                    dst = tmp / rel
                    dst.parent.mkdir(parents=True, exist_ok=True)
                    shutil.copy2(src, dst)

            svc_dst = tmp / "TMessagesProj/src/main/java/org/telegram/tgnet/ColgramGuestProxyService.java"
            ap.PATCH_MISSES.clear()
            with contextlib.redirect_stdout(io.StringIO()):
                guest_proxy_patches.apply(str(tmp))
                bypass_bg_patches.apply(str(tmp), ap.patch_file, ap._patch_file_eol)
            self.assertEqual(ap.PATCH_MISSES, [], f"pass 1 misses: {ap.PATCH_MISSES}")
            mtime1 = svc_dst.stat().st_mtime_ns
            snap1 = {rel: (tmp / rel).read_bytes() for rel in rels if (tmp / rel).is_file()}

            ap.PATCH_MISSES.clear()
            with contextlib.redirect_stdout(io.StringIO()):
                guest_proxy_patches.apply(str(tmp))
                bypass_bg_patches.apply(str(tmp), ap.patch_file, ap._patch_file_eol)
            self.assertEqual(ap.PATCH_MISSES, [], f"pass 2 misses: {ap.PATCH_MISSES}")
            self.assertEqual(svc_dst.stat().st_mtime_ns, mtime1, "guest_proxy_patches must preserve ColgramGuestProxyService mtime")
            for rel, b1 in snap1.items():
                self.assertEqual((tmp / rel).read_bytes(), b1, f"Pass 2 drift in {rel}")


if __name__ == "__main__":
    unittest.main()
