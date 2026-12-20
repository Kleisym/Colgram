"""CG40 Engineer 4 contract tests:
1. WARP TUN direct routing (no addDisallowedApplication(getPackageName()), shouldDisallowPackage -> false)
   and clean overlay detach coordination in ColgramWarpTunnel + cg36_warp_ui_patches.py.
2. Live-verified Cloudflare API enrolment IPs (8.47.69.0/24, 8.6.112.0/24), plain-TLS-first with
   HelloRecordSplitSocket fallback, and interface.addresses.v4 JSON extraction ignoring endpoint.v4.
3. LocalMasqueH2Bridge zero-deadlock split txWorkers/rxWorkers (128+128), dual Interactive vs Bulk
   H2Carriers, delayed/coalesced ACKs, zero-copy capsuleBuf cursor, adaptive Jacobson/Karels RTO
   (min 200ms, init 450ms, max 3500ms, <=50ms tick), 1200B seg / 256KB TX / 512KB RX windows,
   priority ctrlQueue for SYN/ACK/FIN/RST, and loopback fast-path in ColgramSocks5Codec.
4. 100% pure LF (0 CR bytes) on all CG40 Engineer 4 files and 2-pass idempotency of cg36_warp_ui_patches.py.
"""
from __future__ import annotations

import contextlib
import hashlib
import importlib.util
import io
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
TESTS_JAVA = ROOT / "tests" / "java" / "org" / "colgram" / "core"
TG_SRC = ROOT / "Telegram-Src"
PROXY_REL = "TMessagesProj/src/main/java/org/telegram/ui/ProxyListActivity.java"

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import cg36_warp_ui_patches  # noqa: E402

OWNED_LF_FILES = [
    CORE / "ColgramWarpMasqueTunnel.java",
    CORE / "ColgramMasqueVpnService.java",
    CORE / "ColgramWarp.java",
    CORE / "ColgramWarpTunnel.java",
    CORE / "ColgramSocks5Codec.java",
    SCRIPTS / "cg36_warp_ui_patches.py",
    TESTS_JAVA / "ColgramCg40MasqueWarpTest.java",
    Path(__file__).resolve(),
    SCRIPTS / "test_cg35_stock_tg_vpn_contracts.py",
    TESTS_JAVA / "ColgramCg33SysVpnDnsTest.java",
    TESTS_JAVA / "ColgramCg35StockTgVpnTest.java",
]


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


def _sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _make_eol_recorder(misses: list[str], rewrites: list[str]):
    def _patch_eol(path: str, old: str, new: str, label: str) -> bool:
        raw = Path(path).read_bytes()
        eol = "\r\n" if b"\r\n" in raw else "\n"
        norm = raw.decode("utf-8", errors="ignore").replace("\r\n", "\n")
        old_n = old.replace("\r\n", "\n")
        new_n = new.replace("\r\n", "\n")
        if new_n in norm:
            return False
        if old_n not in norm:
            misses.append(label)
            return False
        updated = norm.replace(old_n, new_n, 1).replace("\n", eol)
        Path(path).write_bytes(updated.encode("utf-8"))
        rewrites.append(label)
        return True

    return _patch_eol


class Cg40MasqueWarpContractsTest(unittest.TestCase):
    def test_01_all_owned_files_strict_pure_lf_zero_cr(self) -> None:
        for path in OWNED_LF_FILES:
            self.assertTrue(path.is_file(), f"Missing owned file: {path}")
            raw = path.read_bytes()
            self.assertEqual(
                raw.count(b"\r"),
                0,
                f"CR byte detected in pure-LF file {path.relative_to(ROOT)}",
            )
        if os.name == "nt":
            # Windows-only sanity check that Telegram-Src template files remain clean if present
            live_proxy = TG_SRC / PROXY_REL
            if live_proxy.is_file():
                raw = live_proxy.read_bytes()
                crlf = raw.count(b"\r\n")
                bare = raw.count(b"\n") - crlf
                self.assertTrue(crlf == 0 or bare == 0, "Mixed EOL in Telegram-Src ProxyListActivity.java")

    def test_02_warp_self_exclusion_removed_and_overlay_coordination(self) -> None:
        svc = _read(CORE / "ColgramMasqueVpnService.java")
        self.assertNotIn("builder.addDisallowedApplication(getPackageName())", svc)
        self.assertIn("static boolean shouldDisallowPackage(String ownPackage, String candidatePackage)", svc)
        fn_idx = svc.index("static boolean shouldDisallowPackage(")
        fn_body = svc[fn_idx : svc.index("}", fn_idx) + 1]
        self.assertIn("return shouldDisallowPackage(ownPackage, candidatePackage, false);", fn_body)
        fn3_sig = "static boolean shouldDisallowPackage(String ownPackage, String candidatePackage,\n                                         boolean excludeStockTelegram)"
        fn3_idx = svc.index(fn3_sig)
        fn3_body = svc[fn3_idx : svc.index("}", fn3_idx) + 1]
        self.assertIn("return excludeStockTelegram && STOCK_TELEGRAM_PACKAGE.equals(candidatePackage);", fn3_body)
        self.assertIn("ColgramMasqueNative.setVpnService(this);", svc)

        wt = _read(CORE / "ColgramWarpTunnel.java")
        self.assertIn("ColgramProxyManager.onOverlayTransportChanged(ctx, routeEpoch);", wt)
        self.assertIn("ColgramProxyManager.onOverlayTransportChanged(ctx, bringDownEpoch);", wt)
        self.assertIn("ColgramProxyManager.onOverlayTransportChanged(app, ColgramRouteEpoch.snapshot());", wt)
        self.assertIn("ColgramWarpMasqueTunnel.isStartingOrReconnecting()", wt)

    def test_03_cloudflare_api_enrolment_ips_plain_tls_and_json_parser(self) -> None:
        warp = _read(CORE / "ColgramWarp.java")
        self.assertIn("o[0] == 8 && o[1] == 6 && o[2] == 112", warp)
        self.assertIn("o[0] == 8 && o[1] == 47 && o[2] == 69", warp)
        self.assertIn('"8.47.69.0"', warp)
        self.assertIn('"8.6.112.0"', warp)
        self.assertIn("public static String[] fallbackCloudflareApiIps()", warp)

        mt = _read(CORE / "ColgramWarpMasqueTunnel.java")
        self.assertIn("String v4 = extractInterfaceIpv4(patchResp);", mt)
        self.assertIn("static String extractInterfaceIpv4(String json)", mt)
        self.assertIn("static String extractJsonObject(String json, String key)", mt)
        self.assertIn("ColgramWarp.fallbackCloudflareApiIps()", mt)
        self.assertIn("splitHello ? new HelloRecordSplitSocket(raw, host) : raw", mt)

    def test_04_local_masque_h2_bridge_zero_deadlock_dual_carrier_and_fast_tcp(self) -> None:
        mt = _read(CORE / "ColgramWarpMasqueTunnel.java")
        for sym in (
            "MAX_TCP_SEG_PAYLOAD = 1200",
            "MAX_TX_WINDOW_BYTES = 524_288L",
            "RX_BUF_CAPACITY = 524_288",
            "MAX_BRIDGE_WORKERS = 64",
            "MAX_BRIDGE_TX_WORKERS = 128",
            "MAX_BRIDGE_RX_WORKERS = 128",
            "BRIDGE_TIMER_TICK_MS = 25L",
            "DELAYED_ACK_SEG_THRESHOLD = 4",
            "DELAYED_ACK_TIMEOUT_MS = 25L",
            "INITIAL_RTO_MS = 450L",
            "MIN_RTO_MS = 200L",
            "MAX_RTO_MS = 3_500L",
            "txWorkers",
            "rxWorkers",
            "interactiveCarrier",
            "mainDcQueue",
            "TX_PRIO_MAIN_DC",
            "peerWindowStalledSinceMs",
            "static boolean isInteractiveDestination(byte[] dstIpv4, int dstPort)",
            "private int capsuleReadOff = 0;",
            "private int capsuleWriteOff = 0;",
            "private final ConcurrentLinkedQueue<TxItem> h2CtrlQueue",
            "private final ConcurrentLinkedQueue<TxItem> ctrlQueue",
            "sendIpPacket(byte[] ipv4, boolean highPriority)",
            "updateRttSampleLocked(",
            "inFastRecovery",
            "pendingAckSegs",
        ):
            self.assertIn(sym, mt, f"Missing CG40/CG41 LocalMasqueH2Bridge symbol: {sym}")

        # CG46: Dual isolated H2 carriers — priority Main-DC (interactiveCarrier) + isolated bulkCarrier
        self.assertIn("private volatile H2Carrier interactiveCarrier;", mt)
        self.assertIn("private volatile H2Carrier bulkCarrier;", mt)
        self.assertIn("private volatile MasqueIdentity bulkIdentity;", mt)

        # Zero-copy capsuleBuf must NOT do O(N^2) Arrays.copyOfRange(buf, total, buf.length)
        drain_idx = mt.index("private void drainCapsules()")
        drain_body = mt[drain_idx : mt.index("private static boolean looksLikeBareIpv4Packet(", drain_idx)]
        self.assertNotIn("Arrays.copyOfRange(buf, total, buf.length)", drain_body)

    def test_05_socks5_codec_loopback_fast_path_and_zero_thread_sleep(self) -> None:
        codec = _read(CORE / "ColgramSocks5Codec.java")
        self.assertNotIn("Thread.sleep", codec, "ColgramSocks5Codec must have zero Thread.sleep references")
        for sym in (
            "static boolean isLoopbackHost(String host)",
            "static boolean isLoopbackAddress(InetAddress addr)",
            "static boolean isLoopbackSocket(Socket socket)",
            "static boolean isLoopbackOutputStream(OutputStream output)",
            "static void writeSegmented(OutputStream output, byte[] data, int headChunkBytes, long gapMs,",
            "static boolean requestConnect(Socket socket, byte[] target, int port)",
            "static boolean requestConnectHost(Socket socket, String host, int port,",
        ):
            self.assertIn(sym, codec, f"Missing ColgramSocks5Codec loopback fast-path symbol: {sym}")

    def test_06_cg36_warp_ui_patches_cg40_direct_tun_two_pass_idempotent(self) -> None:
        if not TG_SRC.is_dir():
            self.skipTest("Telegram-Src workspace not present")
        live_proxy = TG_SRC / PROXY_REL
        self.assertTrue(live_proxy.is_file(), "Missing live ProxyListActivity.java")

        # 1. Pinned 12.10.6 temp-copy dry-run
        with tempfile.TemporaryDirectory(prefix="cg40-warp-pinned-") as tmp:
            tmp_root = Path(tmp)
            dst = tmp_root / PROXY_REL
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(live_proxy, dst)
            misses1: list[str] = []
            rewrites1: list[str] = []
            cg36_warp_ui_patches.apply(str(tmp_root), eol_patch_fn=_make_eol_recorder(misses1, rewrites1))
            self.assertEqual(misses1, [], f"Pinned Pass 1 misses: {misses1}")
            text1 = _read(dst)
            self.assertIn("// COLGRAM_CG40_WARP_DIRECT_TUN = 1", text1)
            self.assertIn("ColgramProxyManager.onOverlayTransportChanged(context, routeEpoch);", text1)
            sha1 = _sha256(dst)

            misses2: list[str] = []
            rewrites2: list[str] = []
            changed2 = cg36_warp_ui_patches.apply(str(tmp_root), eol_patch_fn=_make_eol_recorder(misses2, rewrites2))
            self.assertFalse(changed2, "Pinned Pass 2 must be strictly idempotent")
            self.assertEqual(misses2, [])
            self.assertEqual(rewrites2, [])
            self.assertEqual(_sha256(dst), sha1)

        # 2. Legacy pristine HEAD ProxyListActivity.java -> patch_proxylist_warp -> cg36_warp_ui_patches
        spec = importlib.util.spec_from_file_location("patch_proxylist_warp_cg40", SCRIPTS / "patch_proxylist_warp.py")
        ppw = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(ppw)
        pristine = subprocess.check_output(
            ["git", "-C", str(TG_SRC), "show", "HEAD:" + PROXY_REL]
        ).decode("utf-8")
        pristine_voip = subprocess.check_output(
            ["git", "-C", str(TG_SRC), "show", "HEAD:TMessagesProj/src/main/java/org/telegram/messenger/voip/VoIPService.java"]
        ).decode("utf-8")
        with tempfile.TemporaryDirectory(prefix="cg40-warp-legacy-") as tmp:
            tmp_root = Path(tmp)
            p_proxy = tmp_root / PROXY_REL
            p_voip = tmp_root / "TMessagesProj/src/main/java/org/telegram/messenger/voip/VoIPService.java"
            p_proxy.parent.mkdir(parents=True, exist_ok=True)
            p_voip.parent.mkdir(parents=True, exist_ok=True)
            p_proxy.write_text(pristine, encoding="utf-8", newline="\n")
            p_voip.write_text(pristine_voip, encoding="utf-8", newline="\n")
            with contextlib.redirect_stdout(io.StringIO()):
                ppw.apply(str(tmp_root))
            misses_l1: list[str] = []
            rewrites_l1: list[str] = []
            cg36_warp_ui_patches.apply(str(tmp_root), eol_patch_fn=_make_eol_recorder(misses_l1, rewrites_l1))
            self.assertEqual(misses_l1, [], f"Legacy Pass 1 misses: {misses_l1}")
            self.assertIn("// COLGRAM_CG40_WARP_DIRECT_TUN = 1", _read(p_proxy))
            sha_l1 = _sha256(p_proxy)

            misses_l2: list[str] = []
            rewrites_l2: list[str] = []
            changed_l2 = cg36_warp_ui_patches.apply(str(tmp_root), eol_patch_fn=_make_eol_recorder(misses_l2, rewrites_l2))
            self.assertFalse(changed_l2, "Legacy Pass 2 must be strictly idempotent")
            self.assertEqual(misses_l2, [])
            self.assertEqual(rewrites_l2, [])
            self.assertEqual(_sha256(p_proxy), sha_l1)


if __name__ == "__main__":
    unittest.main()
