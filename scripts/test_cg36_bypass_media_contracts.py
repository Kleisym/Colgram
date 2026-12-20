"""CG36 Track 1 contract tests:
- Zero client-initiated 0x89 WS Ping on live Telegram /apiws
- Separate hot prewarmed Main-DC & Media-DC WSS pools preferring .220 spoofed-SNI TLS 1.3
- 512 KB socket buffers + 64 KB pooled relay buffers + immediate TCP RST on dead upstream
- Zero BULK_MEDIA_DIAL_SLOTS starvation & hot prewarm bypass
- Non-blocking visible chat photo/video/sticker downloads under ColgramTrafficSaver & on-disk duplicate guard
- NetPulse v6.7 8-POP lowest-RTT DNS ranking & ECS+CF merge in ColgramLocalDnsProxy
- ColgramVpnService IPv6-reload crash guard & physical-loss blip debounce
- 2-pass idempotency of cg24_miniapp_traffic_patches.py on Telegram-Src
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


class Cg36BypassMediaContractsTest(unittest.TestCase):
    def test_ws_bridge_zero_live_ping_separate_hot_pools_and_512k_buffers(self) -> None:
        ws = _read(CORE / "ColgramTelegramWsBridge.java")
        # 1. Zero client-initiated 0x89 Ping on live /apiws
        self.assertIn("isClientPingDisabledOnLiveApiws()", ws)
        self.assertIn("if (!clientPingEnabledForTest)", ws)
        send_ping_body = ws.split("public void sendPing()", 1)[1].split("public void sendPong(", 1)[0]
        self.assertIn("if (!clientPingEnabledForTest)", send_ping_body)

        # 2. Spoofed-SNI TLS 1.3 primary default on 149.154.167.220
        default_frag_body = ws.split("private static int defaultFragModeForNetwork(", 1)[1].split("private static final int DC_BUCKET_COUNT", 1)[0]
        self.assertIn("return FRAG_SPOOF_SNI_TLSREC;", default_frag_body)

        # 3. Separate hot prewarm pools & executors for Main-DC and Media-DC
        self.assertIn("HOT_MAIN_POOL = new PrewarmedWsPool(true, false);", ws)
        self.assertIn("HOT_MEDIA_POOL = new PrewarmedWsPool(true, true);", ws)
        self.assertIn("PREWARM_MAIN_POOL", ws)
        self.assertIn("PREWARM_MEDIA_POOL", ws)
        self.assertIn("HOT_POOL_TTL_MS = 35_000L;", ws)
        self.assertIn("HOT_POOL_REFRESH_MS = 24_000L;", ws)
        self.assertIn("HOT_MEDIA_WIFI_CAP = 2;", ws)
        self.assertIn("HOT_MEDIA_CELLULAR_CAP = 2;", ws)
        self.assertIn("DIAL_SLOTS_PER_MEDIA_BUCKET = 24;", ws)

        # 4. System-Wide VPN self-excluded prewarm compatibility (never destroy prewarm pool!)
        self.assertIn("return dialProtected(destHost, destPort, null, null, preferMediaEdge, true, 0L);", ws)
        self.assertIn("boolean allowUnprot = selfExcludedSoftFallback || (protector == null && fdProtector == null);", ws)

        # 5. 512 KB WSS socket buffers & 64 KB streams
        self.assertIn("WS_SOCKET_BUFFER_BYTES = 524_288;", ws)
        self.assertIn("WS_STREAM_BUFFER_BYTES = 65_536;", ws)
        self.assertIn("setReceiveBufferSize(WS_SOCKET_BUFFER_BYTES)", ws)
        self.assertIn("setSendBufferSize(WS_SOCKET_BUFFER_BYTES)", ws)

    def test_dpi_bypass_zero_wait_wss_fast_path_media_slots_and_fast_rst(self) -> None:
        dpi = _read(CORE / "ColgramDpiBypass.java")
        front = _read(CORE / "ColgramLocalTcpFront.java")
        pm = _read(CORE / "ColgramProxyManager.java")

        self.assertIn("static boolean shouldPreferWssPrimaryFastPath(", dpi)
        self.assertIn("BULK_MEDIA_DIAL_BURST_CAP = BULK_MEDIA_DIAL_CAP * 2;", dpi)
        self.assertIn("hotPrewarmMediaHit = ColgramTelegramWsBridge.takePrewarmed(", dpi)
        self.assertIn("HIGH_SPEED_TCP_IO_BUFFER_BYTES = 524_288;", dpi)
        self.assertIn("HIGH_SPEED_RELAY_BUFFER_BYTES = 65536;", dpi)
        self.assertIn("static void abortClientSocketFast(Socket client)", dpi)
        self.assertIn("client.setSoLinger(true, 0);", dpi)
        self.assertIn("sysWideWave1StaggerMs = {0L, 120L, 240L};", dpi)
        self.assertIn("HIGH_SPEED_SOCKET_BUFFER_BYTES = 524288;", front)
        self.assertIn("ColgramDpiBypass.reapStalledTcpSessions(reapedMain)", pm)
        self.assertIn('tgnetSoftResume("reaped stalled main-dc");', pm)

    def test_local_dns_proxy_eight_pop_rtt_ranker_and_vpn_resilience(self) -> None:
        dns = _read(CORE / "ColgramLocalDnsProxy.java")
        vpn = _read(SINGBOX / "ColgramVpnService.java")

        # 1. NetPulse v6.7 8-POP lowest-RTT DNS ranking
        self.assertIn("MAX_POP_CANDIDATES = 8;", dns)
        self.assertIn("reorderDnsWireARecordsByRtt(", dns)
        self.assertIn("mergeUniqueCandidateIps(", dns)
        self.assertIn("buildMergedWireAReply(", dns)
        self.assertIn("triggerAsyncPopRttProbeAndMerge(", dns)
        self.assertIn("probeSinglePopTcpSynRtt(", dns)
        self.assertIn("tcpSubnetRttV4", dns)
        self.assertIn("redirector.googlevideo.com", dns)
        self.assertIn("kws2.web.telegram.org", dns)

        # 2. ColgramVpnService IPv6-reload crash guard & physical-loss blip debounce
        self.assertIn("PHYSICAL_LOSS_DEBOUNCE_MS = 1_500L;", vpn)
        self.assertIn("cancelPendingPhysicalLossLocked();", vpn)
        self.assertIn("system-dpi IPv6 reload recovered onto IPv4-only TUN", vpn)
        self.assertLess(vpn.index("platform.closeTun()"), vpn.index("serverToClose.closeService()"))

    def test_traffic_saver_and_cg24_media_patches_two_pass_idempotent(self) -> None:
        ts = _read(CORE / "ColgramTrafficSaver.java")
        self.assertIn("MEDIA_STICKER = 11;", ts)
        self.assertIn("shouldBlockVisibleUserMedia(", ts)
        self.assertIn("isDuplicateRecentTransferIfOnDisk(", ts)

        if not (TG_SRC / "TMessagesProj").is_dir():
            self.skipTest("Telegram-Src checkout not present")

        rel_files = [
            "TMessagesProj/src/main/java/org/telegram/messenger/DownloadController.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Stories/StoriesController.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/FileLoadOperation.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/FileLoader.java",
        ]
        with tempfile.TemporaryDirectory(prefix="cg36_media_") as tmp:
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
            self.assertIn("ColgramTrafficSaver.MEDIA_STICKER;", dc)
            self.assertIn("ColgramUiBridge.isForegroundOrLaunching();", dc)

            flo = snap1[rel_files[2]].decode("utf-8").replace("\r\n", "\n")
            self.assertIn("downloadChunkSizeBig = totalBytesCount >= 1024 * 1024 ? 1024 * 256 : 1024 * 128;", flo)
            self.assertIn("maxDownloadRequests = 2;", flo)
            self.assertIn("maxDownloadRequests = 6;", flo)
            self.assertNotIn("maxDownloadRequests = isSmallOrThumbOrAvatar ? 2 : 3;", flo)

            fl = snap1[rel_files[3]].decode("utf-8").replace("\r\n", "\n")
            self.assertIn("isAutoDownload && priority <= PRIORITY_LOW && !TextUtils.isEmpty(fileName)", fl)
            self.assertIn("boolean colgramOnDisk = colgramExisting != null && colgramExisting.isFile() && colgramExisting.length() > 0L;", fl)
            self.assertIn("if (!operation.isPreloadVideoOperation()\n                        && finalFile != null && finalFile.isFile() && finalFile.length() > 0L) {", fl)
            # Ensure zero duplicate onDownloadComplete blocks after upgrading CG35 -> CG36
            self.assertEqual(fl.count("getDownloadController().onDownloadComplete(messageObject);"), 1)

    def test_new_cg36_test_files_are_pure_lf(self) -> None:
        for path in (
            ROOT / "tests" / "java" / "org" / "colgram" / "core" / "ColgramCg36BypassMediaTest.java",
            SCRIPTS / "test_cg36_bypass_media_contracts.py",
        ):
            self.assertTrue(path.is_file(), f"Missing CG36 test file: {path}")
            self.assertNotIn(b"\r\n", path.read_bytes(), f"File must be pure LF: {path.name}")


if __name__ == "__main__":
    unittest.main()
