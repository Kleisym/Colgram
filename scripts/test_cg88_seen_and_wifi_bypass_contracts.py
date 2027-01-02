#!/usr/bin/env python3
"""CG88 Contract Tests: Seen-By User Names + Home Wi-Fi DPI Bypass + WARP/MASQUE Throughput."""

import hashlib
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parent
REPO = SCRIPTS.parent
TEMPLATES = SCRIPTS / "templates"
TG_SRC = REPO / "Telegram-Src"

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import cg36_tg_menus_patches  # noqa: E402


def _sha256(path: pathlib.Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


class Cg88SeenAndHomeWifiBypassContractsTest(unittest.TestCase):

    def test_01_seen_by_patch_markers_idempotency_and_syntax(self):
        rel_targets = [
            "TMessagesProj/src/main/java/org/telegram/ui/MessageSeenView.java",
            "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
            "TMessagesProj/src/main/java/org/telegram/ui/PollItemMenu.java",
            "TMessagesProj/src/main/java/org/telegram/ui/TodoItemMenu.java",
        ]
        for rel in rel_targets:
            if not (TG_SRC / rel).is_file():
                self.skipTest(f"Missing Telegram-Src target: {rel}")

        with tempfile.TemporaryDirectory(prefix="cg88_seen_") as td:
            tmp_root = pathlib.Path(td)
            copied = []
            for rel in rel_targets:
                dst = tmp_root / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(TG_SRC / rel, dst)
                copied.append(dst)

            cg36_tg_menus_patches.apply(tmp_root)
            hashes_1 = {p.name: _sha256(p) for p in copied}

            changed_2 = cg36_tg_menus_patches.apply(tmp_root)
            self.assertFalse(changed_2, "CG36+CG88 patch pass 2 must be an exact no-op")
            hashes_2 = {p.name: _sha256(p) for p in copied}
            self.assertEqual(hashes_1, hashes_2)

            seen_src = (tmp_root / rel_targets[0]).read_text(encoding="utf-8")
            for marker in (
                "import org.telegram.messenger.UserObject;",
                "COLGRAM_CG88_SEEN_TITLE_FIX",
                "COLGRAM_CG88_SEEN_SINGLE_NAME",
                "COLGRAM_CG88_SEEN_LIST_MINW",
                "COLGRAM_CG88_SEEN_NAMES_FIX",
                "COLGRAM_CG88_USERCELL_SETUSER_FIX",
                "setEllipsizeByGradient(false)",
                "setRightDrawableOutside(true)",
            ):
                self.assertIn(marker, seen_src, f"MessageSeenView.java missing {marker}")

            chat_src = (tmp_root / rel_targets[1]).read_text(encoding="utf-8")
            self.assertIn("COLGRAM_CG88_SEEN_SWIPEBACK_MINW", chat_src)

            for idx in (2, 3):
                menu_src = (tmp_root / rel_targets[idx]).read_text(encoding="utf-8")
                self.assertIn("COLGRAM_CG88_ITEMMENU_SEEN_FIX", menu_src)
                self.assertIn("COLGRAM_CG88_ITEMMENU_SEEN_MINW", menu_src)

            proc = subprocess.run(
                [sys.executable, "-B", str(SCRIPTS / "colgram-check.py"), "--syntax", *(str(p) for p in copied)],
                capture_output=True,
                text=True,
                cwd=str(REPO),
            )
            self.assertEqual(proc.returncode, 0, f"Syntax check failed:\n{proc.stdout}\n{proc.stderr}")

        sheet_src = (TEMPLATES / "ColgramMessageSeenSheet.java").read_text(encoding="utf-8")
        self.assertIn("setEllipsizeByGradient(false)", sheet_src)
        self.assertIn("listContainer.setAlpha(1f)", sheet_src)
        rr_src = (TEMPLATES / "ColgramReadReceiptsHelper.java").read_text(encoding="utf-8")
        self.assertIn("cachedHasName", rr_src)
        self.assertIn("TL_users_getUsers", rr_src)
        self.assertIn("finishWithUsersBatch", rr_src)

    def test_02_track2a_native_desync_and_home_wifi_bypass(self):
        c_src = (REPO / "colgram-core/src/main/cpp/colgram_desync.c").read_text(encoding="utf-8")
        for sym in (
            "send_tail_3seg",
            "nativeSetBufferSizes",
            "size_t orig_cut = fake_len;",
            "usleep(cellular ? 2500 : 3500);",
        ):
            self.assertIn(sym, c_src, f"colgram_desync.c missing {sym}")

        for abi in ("arm64-v8a", "armeabi-v7a", "x86", "x86_64"):
            so = REPO / "colgram-core/src/main/jniLibs" / abi / "libcolgramdesync.so"
            self.assertTrue(so.is_file(), f"Missing {so}")
            self.assertIn(b"nativeSetBufferSizes", so.read_bytes(), f"{abi} libcolgramdesync.so is stale")

        pi_src = (REPO / "vendor/colgram-singbox/src/main/java/org/colgram/singbox/ColgramPlatformInterface.java").read_text(encoding="utf-8")
        self.assertIn('String[] targets = {"77.88.8.8", "1.1.1.1"};', pi_src)
        self.assertNotIn("long deadlineNs = System.nanoTime() + WIFI_PROBE_TIMEOUT_MS", pi_src)
        self.assertNotIn("long deadlineNs = System.nanoTime() + IPV6_PROBE_TIMEOUT_MS", pi_src)

        vpn_src = (REPO / "vendor/colgram-singbox/src/main/java/org/colgram/singbox/ColgramVpnService.java").read_text(encoding="utf-8")
        self.assertIn("hasGlobalRoutableIpv6(lp)", vpn_src)
        self.assertIn("currentSystemDpiConfig", vpn_src)

        doh_src = (REPO / "colgram-core/src/main/java/org/colgram/core/ColgramDohResolver.java").read_text(encoding="utf-8")
        self.assertIn("boolean useGoogleEcs = (googleVideo || preferGoogleEcs) && !isGoogleEcsBackedOff(now);", doh_src)
        self.assertIn("if (googleVideo && useGoogleEcs)", doh_src)
        self.assertIn("isObservedHighRtt()", doh_src)
        self.assertIn("1_500L", doh_src)

    def test_03_track2b_warp_masque_throughput(self):
        go_src = (REPO / "tools/warpgo/native/main.go").read_text(encoding="utf-8")
        self.assertIn("4194304-65535", go_src)
        self.assertIn("const h2WindowUpdateThreshold uint32 = 256 << 10", go_src)

        masque_src = (REPO / "colgram-core/src/main/java/org/colgram/core/ColgramMasqueVpnService.java").read_text(encoding="utf-8")
        for sym in (
            "colgram-warp-tun-tx",
            "V2_STALLED_EDGE_MODE_TTL_MS",
            "V2_PIN_CONFIRM_PAYLOAD_BYTES",
            "computeV2TunMtu",
            "c.nextWatchdogDelayMs(",
            "nativeUsesQuic",
        ):
            self.assertIn(sym, masque_src, f"ColgramMasqueVpnService.java missing {sym}")
        self.assertNotIn("curPayloadRx < 32_768L", masque_src)

        wt_src = (REPO / "colgram-core/src/main/java/org/colgram/core/ColgramWarpTunnel.java").read_text(encoding="utf-8")
        self.assertIn('sb.append("DNS = 1.1.1.1\\n");', wt_src)

        wpb_src = (REPO / "colgram-core/src/main/java/org/colgram/core/ColgramWarpProfileBuilder.java").read_text(encoding="utf-8")
        self.assertIn('"192.168.0.0/16"', wpb_src)

        dialer_src = (REPO / "colgram-core/src/main/java/org/colgram/core/net/MasqueTlsDialer.java").read_text(encoding="utf-8")
        self.assertIn("MODE_DISORDER_BYTE1", dialer_src)
        self.assertIn("ns.setReceiveBufferSize(1_048_576);", dialer_src)

    def test_04_eol_cleanliness(self):
        lf_files = (
            "scripts/cg36_tg_menus_patches.py",
            "scripts/test_cg88_seen_and_wifi_bypass_contracts.py",
            "tests/java/org/colgram/core/ColgramCg88SeenAndHomeWifiBypassTest.java",
            "colgram-core/src/main/cpp/colgram_desync.c",
            "colgram-core/src/main/java/org/colgram/core/ColgramDpiBypass.java",
            "colgram-core/src/main/java/org/colgram/core/ColgramDohResolver.java",
            "colgram-core/src/main/java/org/colgram/core/ColgramLocalDnsProxy.java",
            "colgram-core/src/main/java/org/colgram/core/ColgramNativeDesync.java",
            "colgram-core/src/main/java/org/colgram/core/ColgramTlsMimic.java",
            "colgram-core/src/main/java/org/colgram/core/ColgramProfileBuilder.java",
            "colgram-core/src/main/java/org/colgram/core/ColgramMasqueVpnService.java",
            "colgram-core/src/main/java/org/colgram/core/ColgramWarpTunnel.java",
            "colgram-core/src/main/java/org/colgram/core/ColgramWarpProfileBuilder.java",
            "colgram-core/src/main/java/org/colgram/core/net/MasqueH2Carrier.java",
            "colgram-core/src/main/java/org/colgram/core/net/MasqueH2Engine.java",
            "colgram-core/src/main/java/org/colgram/core/net/MasqueTcpFlow.java",
            "colgram-core/src/main/java/org/colgram/core/net/MasqueTlsDialer.java",
            "vendor/colgram-singbox/src/main/java/org/colgram/singbox/ColgramPlatformInterface.java",
            "vendor/colgram-singbox/src/main/java/org/colgram/singbox/ColgramVpnService.java",
            "tools/warpgo/native/main.go",
        )
        for rel in lf_files:
            raw = (REPO / rel).read_bytes()
            self.assertNotIn(b"\r", raw, f"Expected pure LF in {rel}")

        for rel in (
            "scripts/templates/ColgramMessageSeenSheet.java",
            "scripts/templates/ColgramReadReceiptsHelper.java",
        ):
            raw = (REPO / rel).read_bytes()
            has_crlf = b"\r\n" in raw
            has_bare_lf = b"\n" in raw.replace(b"\r\n", b"")
            self.assertFalse(has_crlf and has_bare_lf, f"Mixed CRLF/LF in {rel}")


if __name__ == "__main__":
    unittest.main()
