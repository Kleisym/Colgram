"""CG35 Track 1 contract tests: Universal Polymorphic Bypass, NetPulse VPN Parity,
Zero-Reconnect Stability, Thermal/Battery Fixes, Traffic Saver + Anti-Delete Exemption,
and Infinite Storage + Bulk Dialog Unpin + Cloud Vault.
"""
from __future__ import annotations

import os
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SCRIPTS = ROOT / "scripts"
CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
SINGBOX = ROOT / "vendor" / "colgram-singbox" / "src" / "main" / "java" / "org" / "colgram" / "singbox"
TG_SRC = ROOT / "Telegram-Src"

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import cg24_miniapp_traffic_patches


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


def _make_eol_patcher(misses: list[str], rewrites: list[str]):
    def _patch(filepath: str, anchor: str, replacement: str, label: str) -> bool:
        raw = Path(filepath).read_text(encoding="utf-8", errors="ignore")
        eol = "\r\n" if "\r\n" in raw else "\n"
        norm = raw.replace("\r\n", "\n")
        a_norm = anchor.replace("\r\n", "\n")
        r_norm = replacement.replace("\r\n", "\n")
        if r_norm in norm:
            return False
        if (
            label == "DownloadController.isColgramStoryTrafficBlocked wire CG35 ColgramTrafficSaver story gate"
            and "// colgram-cg47-readonly-story-poll" in norm
        ):
            return False
        if (
            label == "StoriesController.preloadStory block and meter story preloads via ColgramTrafficSaver"
            and "// colgram-cg47-dedupe-story-blocked" in norm
        ):
            return False
        if a_norm not in norm:
            misses.append(f"{os.path.basename(filepath)}: {label}")
            return False
        updated = norm.replace(a_norm, r_norm, 1).replace("\n", eol)
        Path(filepath).write_text(updated, encoding="utf-8", newline="")
        rewrites.append(f"{os.path.basename(filepath)}: {label}")
        return True

    return _patch


class Cg35NetThermalContractsTest(unittest.TestCase):
    def test_new_cg35_core_classes_exist_and_are_pure_lf(self) -> None:
        new_files = [
            CORE / "ColgramTrafficSaver.java",
            CORE / "ColgramCloudVault.java",
            CORE / "ColgramInfiniteStorage.java",
            CORE / "ColgramNetworkWinnerCache.java",
            CORE / "ColgramQuicRejector.java",
        ]
        for path in new_files:
            self.assertTrue(path.is_file(), f"Missing CG35 core class: {path}")
            raw = path.read_bytes()
            self.assertNotIn(b"\r\n", raw, f"CG35 core class must be pure LF: {path.name}")

    def test_polymorphic_bypass_main_dc_priority_and_thermal_guards(self) -> None:
        dpi = _read(CORE / "ColgramDpiBypass.java")
        ws = _read(CORE / "ColgramTelegramWsBridge.java")
        pm = _read(CORE / "ColgramProxyManager.java")
        bot = _read(CORE / "ColgramBotSync.java")
        masque = _read(CORE / "ColgramMasqueVpnService.java")
        udp_tun = _read(CORE / "ColgramUdpTunnel.java")
        tcp_front = _read(CORE / "ColgramLocalTcpFront.java")
        dns_proxy = _read(CORE / "ColgramLocalDnsProxy.java")
        call_udp = _read(CORE / "ColgramCallUdpRelay.java")
        vpn = _read(SINGBOX / "ColgramVpnService.java")

        # 1. Sticky winner cache & PQ ML-KEM split & QUIC rejector
        self.assertIn("ColgramNetworkWinnerCache.getActiveWinner()", dpi)
        self.assertIn("ColgramNetworkWinnerCache.recordDesyncWin(", dpi)
        self.assertIn("ColgramNetworkWinnerCache.demoteActiveDesyncStrategy(", dpi)
        self.assertIn("writePostQuantumTlsSplit(", dpi)
        self.assertIn("ColgramQuicRejector.buildQuicVersionNegotiationPayload(", dpi)
        self.assertIn("BULK_MEDIA_DIAL_SLOTS", dpi)
        self.assertIn("TCP_IO_BUFFER_BYTES = 262_144", dpi)
        self.assertIn("borrowFirstReplyBuffer()", dpi)
        self.assertNotIn("Thread.sleep(15L);", dpi)

        # 2. WS bridge sticky winner + instant failover + bounded fan-out + GC reduction
        self.assertIn("ColgramNetworkWinnerCache.getActiveWinner()", ws)
        self.assertIn("ColgramNetworkWinnerCache.recordWssWin(", ws)
        self.assertIn("ColgramNetworkWinnerCache.demoteActiveWssFragMode(", ws)
        self.assertIn("WS_LARGE_SCRATCH_POOL", ws)
        self.assertIn("DRAIN_SCRATCH", ws)
        self.assertIn("ColgramProxyManager.isNetworkOffline()", ws)

        # 3. ProxyManager zero-reconnect stability + offline/screen-off skip
        self.assertIn("MIN_WATCHDOG_FORCE_RECONNECT_COOLDOWN_MS = 35_000L", pm)
        self.assertIn("shouldSkipWatchdogTick(", pm)
        self.assertIn("shouldSuppressWatchdogForceReconnect(", pm)
        self.assertIn("publishNetworkWinnerFingerprint(", pm)
        self.assertIn("public static boolean isNetworkOffline()", pm)

        # 4. Thermal/battery fixes across BotSync, MasqueVPN, UdpTunnel, LocalTcpFront, LocalDnsProxy
        self.assertIn("emptyZeroOffsetStreak", bot)
        self.assertIn("ColgramProxyManager.isNetworkOffline()", bot)
        self.assertIn("computeReceiveEmptyBackoffMs(", masque)
        self.assertIn("ColgramQuicRejector.buildSyntheticTunRejectPacket(", masque)
        self.assertIn("TUNNEL_POOL", udp_tun)
        self.assertIn("borrowCopyBuffer()", tcp_front)
        self.assertIn("sendCachedReplyZeroAlloc(", dns_proxy)
        self.assertIn("ColgramQuicRejector.buildQuicVersionNegotiationPayload(", call_udp)

        # 5. System-wide VPN NetPulse parity + lifecycle lock preserved
        self.assertIn("updateNetworkWinnerFingerprintViaCore(", vpn)
        self.assertIn("isNetPulseZeroLagActive()", vpn)
        self.assertIn("buildSyntheticQuicRejectForTun(", vpn)
        self.assertLess(vpn.index("platform.closeTun()"), vpn.index("serverToClose.closeService()"))

    def test_anti_delete_pin_locks_wired_in_storage_and_hooks(self) -> None:
        cap = _read(CORE / "ColgramStorageCapEnforcer.java")
        hook = _read(CORE / "ColgramHookHandler.java")
        opt = _read(CORE / "ColgramStorageOptimizer.java")
        inf = _read(CORE / "ColgramInfiniteStorage.java")

        self.assertIn("ColgramInfiniteStorage.isAntiDeletePinned(", cap)
        self.assertIn("ColgramInfiniteStorage.isAntiDeletePinned(", hook)
        self.assertIn("ColgramInfiniteStorage.isAntiDeletePinned(", opt)
        self.assertIn("public static int unpinAntiDeleteDialog(Context ctx, long dialogId)", inf)
        self.assertIn("public static int unpinAntiDeleteMessages(", inf)

    def test_cg24_traffic_saver_and_antidelete_hooks_two_pass_idempotent(self) -> None:
        if not (TG_SRC / "TMessagesProj").is_dir():
            self.skipTest("Telegram-Src checkout not present")
        rel_files = [
            "TMessagesProj/src/main/java/org/telegram/messenger/DownloadController.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Stories/StoriesController.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/FileLoadOperation.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/FileLoader.java",
        ]
        with tempfile.TemporaryDirectory(prefix="cg35_traffic_") as tmp:
            for rel in rel_files:
                dst = Path(tmp) / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(TG_SRC / rel, dst)

            misses1: list[str] = []
            rewrites1: list[str] = []
            p1 = _make_eol_patcher(misses1, rewrites1)
            cg24_miniapp_traffic_patches.apply(tmp, p1, p1)
            self.assertEqual(misses1, [], f"Pass 1 misses: {misses1}")

            snap1 = {rel: (Path(tmp) / rel).read_bytes() for rel in rel_files}

            misses2: list[str] = []
            rewrites2: list[str] = []
            p2 = _make_eol_patcher(misses2, rewrites2)
            cg24_miniapp_traffic_patches.apply(tmp, p2, p2)
            self.assertEqual(misses2, [], f"Pass 2 misses: {misses2}")
            self.assertEqual(rewrites2, [], f"Pass 2 rewrote files: {rewrites2}")
            for rel in rel_files:
                self.assertEqual((Path(tmp) / rel).read_bytes(), snap1[rel], f"Pass 2 drift in {rel}")

            dc = snap1[rel_files[0]].decode("utf-8").replace("\r\n", "\n")
            self.assertTrue(
                "ColgramTrafficSaver.shouldBlockAutoDownload(" in dc
                or "ColgramTrafficSaver.canBlockAutoDownload(" in dc,
            )
            self.assertIn("ColgramTrafficSaver.isExemptForAntiDelete(", dc)
            self.assertTrue(
                "ColgramTrafficSaver.shouldBlockStoryPreload(" in dc
                or "ColgramTrafficSaver.canBlockStoryPreload(" in dc,
            )
            blocked_slice = dc.split("private boolean isColgramAutoDownloadBlocked(", 1)[1].split(
                "public boolean canDownloadMedia(", 1
            )[0]
            self.assertNotIn("TYPE_STORY", blocked_slice)
            self.assertNotIn("TL_messageMediaStory", blocked_slice)

            sc = snap1[rel_files[1]].decode("utf-8").replace("\r\n", "\n")
            self.assertTrue(
                "ColgramTrafficSaver.shouldBlockStoryPreload(" in sc
                or "ColgramTrafficSaver.canBlockStoryPreload(" in sc,
            )

            flo = snap1[rel_files[2]].decode("utf-8").replace("\r\n", "\n")
            self.assertIn("ColgramTrafficSaver.shouldSuppressSpeedBoost(", flo)
            self.assertIn("// COLGRAM_CG34_CDN_WSS_GATE = 1", flo)

            fl = snap1[rel_files[3]].decode("utf-8").replace("\r\n", "\n")
            self.assertIn("ColgramTrafficSaver.isDuplicateRecentTransferIfOnDisk(", fl)
            self.assertIn("ColgramTrafficSaver.markTransferCompleted(", fl)
            self.assertIn("ColgramInfiniteStorage.pinAntiDeleteMedia(", fl)


if __name__ == "__main__":
    unittest.main()
