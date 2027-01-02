#!/usr/bin/env python3
"""CG71 Contract Tests: VIP Presence Watchlist, Zero-Loss Power/WAL, and 0-Click CI Auto-Update."""
from __future__ import annotations

import hashlib
import json
import os
import pathlib
import struct
import subprocess
import sys
import tempfile
import unittest
import zipfile

REPO = pathlib.Path(__file__).resolve().parents[1]
SCRIPTS = REPO / "scripts"
TEMPLATES = SCRIPTS / "templates"
CORE = REPO / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
WORKFLOWS = REPO / ".github" / "workflows"

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import native_bootstrap
import release_publish
import tg_feature_unlocker
import update_upstream


def _read(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore")


def _make_fake_elf(e_machine: int, marker: bytes = b"") -> bytes:
    hdr = bytearray(64)
    hdr[0:4] = b"\x7fELF"
    hdr[4] = 2  # ELFCLASS64
    hdr[5] = 1  # ELFDATA2LSB
    struct.pack_into("<H", hdr, 18, e_machine)
    return bytes(hdr) + marker


class TestCg71PresencePowerCiContracts(unittest.TestCase):
    def test_01_presence_watchlist_and_template_eol_and_wiring(self):
        for rel in (
            CORE / "ColgramPresenceWatchlistStore.java",
            CORE / "ColgramObservedPresenceStore.java",
            CORE / "ColgramNotificationPrefs.java",
            CORE / "ColgramNotificationCenter.java",
            SCRIPTS / "cg71_presence_power_patches.py",
            SCRIPTS / "cg30_presence_antiping_patches.py",
            SCRIPTS / "native_bootstrap.py",
            SCRIPTS / "release_publish.py",
            SCRIPTS / "tg_feature_unlocker.py",
            SCRIPTS / "update_upstream.py",
            WORKFLOWS / "build-colgram.yml",
            WORKFLOWS / "upstream-check.yml",
        ):
            raw = rel.read_bytes()
            self.assertEqual(0, raw.count(b"\r"), f"Expected pure LF in {rel}")

        if os.name == "nt":
            for tmpl in (
                TEMPLATES / "ColgramPresenceMonitorEngine.java",
                TEMPLATES / "ColgramPresenceMonitorSheet.java",
            ):
                raw = tmpl.read_bytes()
                crlf = raw.count(b"\r\n")
                lf_only = raw.count(b"\n") - crlf
                self.assertGreater(crlf, 0, f"Expected CRLF in {tmpl}")
                self.assertEqual(0, lf_only, f"Expected no bare LF in {tmpl}")

        ap = _read(SCRIPTS / "apply-patches.py")
        self.assertEqual(ap.count('"ColgramPresenceMonitorEngine.java"'), 2)
        self.assertEqual(ap.count('"ColgramPresenceMonitorSheet.java"'), 2)
        self.assertIn("from cg71_presence_power_patches import apply as inject_cg71_presence_power_patches", ap)

        cg30 = _read(SCRIPTS / "cg30_presence_antiping_patches.py")
        self.assertIn('marker="// colgram-cg30-newmsg-obs-status"', cg30)
        self.assertIn('superseded_marker="// COLGRAM_CG71_EDITMSG_DISPATCH = 1"', cg30)

        cg71 = _read(SCRIPTS / "cg71_presence_power_patches.py")
        for marker in (
            "COLGRAM_CG71_RECENTLY_FRESHNESS = 1",
            "COLGRAM_CG71_REACTIONS_DISPATCH = 1",
            "COLGRAM_CG71_MESSAGE_DISPATCH = 1",
            "COLGRAM_CG71_TIMER_60S_FIX = 1",
            "COLGRAM_CG71_VIP_TIMER_TICK = 1",
            "COLGRAM_CG71_READ_OUTBOX_GUARD = 1",
            "COLGRAM_CG71_EMOJI_INTERACTION_OBS = 1",
            "COLGRAM_CG71_DM_REACTION_FALLBACK = 1",
            "COLGRAM_CG71_USER_STATUS_DISPATCH = 1",
            "COLGRAM_CG71_GROUP_CALL_OBS = 1",
            "COLGRAM_CG71_PHONE_CALL_OBS = 1",
            "COLGRAM_CG71_READ_CONTENT_OBS = 1",
            "COLGRAM_CG71_SQLITE_BACKFILL = 1",
            "COLGRAM_CG71_ALL_STORIES_OBS = 1",
            "COLGRAM_CG71_CONTACTS_STATUS_OBS = 1",
            "COLGRAM_CG71_PA_MENU_ID = 1",
            "COLGRAM_CG71_PA_ROW_FIELD = 1",
            "COLGRAM_CG71_STATUS_TAP_SHEET = 1",
            "COLGRAM_CG71_UNPLUGGED_SCREENOFF_GRACE = 1",
            "COLGRAM_CG71_CHAT_BLUR_FLING_PACE = 1",
            "COLGRAM_CG71_DIALOGS_BLUR_FLING_PACE = 1",
            "COLGRAM_CG71_AFD_PAUSE_TICKS = 1",
            "COLGRAM_CG71_PARALLAX_SENSOR_ECO = 1",
            "COLGRAM_CG71_PARALLAX_DEADZONE = 1",
        ):
            self.assertIn(marker, cg71, marker)

    def test_02_power_wal_and_zero_alloc_contracts(self):
        att = _read(SCRIPTS / "attach_del_perf_patches.py")
        self.assertIn("PRAGMA synchronous = NORMAL", att)
        self.assertIn("PRAGMA wal_autocheckpoint = 2000", att)
        self.assertIn("PRAGMA mmap_size = 0", att)
        self.assertIn("COLGRAM_CG70_DB_OPEN_SENTINEL_V2 = 1", att)

        tun = _read(CORE / "ColgramWarpMasqueTunnel.java")
        self.assertIn("long rem = Math.max(BRIDGE_TIMER_TICK_MS, dl - now);", tun)
        self.assertIn("idle-bulk-teardown", tun)

        h2 = _read(CORE / "net" / "MasqueH2Carrier.java")
        self.assertIn("maybePiggybackKeepalivePing(", h2)
        self.assertIn("PING_INTERVAL_FG_MS = 25_000L;", h2)
        self.assertIn("PING_INTERVAL_BG_MS = 55_000L;", h2)
        self.assertIn("PING_INTERVAL_SCREEN_OFF_MS = 90_000L;", h2)
        self.assertIn("ACTIVE_RX_SILENCE_PING_MS = 3_500L;", h2)
        self.assertIn("PING_TIMEOUT_MS = 3_500L;", h2)

        eng = _read(CORE / "net" / "MasqueH2Engine.java")
        self.assertIn("seedInitialTransport(", eng)
        self.assertIn("safeIsAppInForeground()", eng)
        self.assertNotIn("return dstPort == 80 || dstPort == 443;", eng)
        self.assertIn("FAST_TIMER_MS = 125L;", eng)

        cpm = _read(CORE / "ColgramProxyManager.java")
        self.assertIn("&& !isNetPulseV2()", cpm)

        import json as _json
        _pinned_ver = _json.loads((REPO / "config" / "telegram-native.json").read_text(encoding="utf-8"))["telegram_version"]
        patch010_path = REPO / "patches" / f"010-colgram-{_pinned_ver}-consolidated.patch"
        patch010 = _read(patch010_path)
        self.assertEqual(0, patch010_path.read_bytes().count(b"\r"))
        if "public static void onProxyError()" in patch010:
            self.assertIn("colgram-cg647-v2-proxy-err-escalate", patch010)
            self.assertIn("onV2LocalProxyError()", patch010)

        bbp = _read(SCRIPTS / "bypass_bg_patches.py")
        self.assertIn("colgram-cg647-v2-proxy-err-escalate", bbp)
        self.assertIn("onV2LocalProxyError()", bbp)

        cg71 = _read(SCRIPTS / "cg71_presence_power_patches.py")
        self.assertIn("? 20_000L : 50_000L;", cg71)

        tcp = _read(CORE / "net" / "MasqueTcpFlow.java")
        self.assertIn("IDLE_REAP_MS = 600_000L;", tcp)
        self.assertIn("TELEGRAM_PUSH_IDLE_REAP_MS = 1_800_000L;", tcp)

        nat = _read(CORE / "net" / "MasqueTelegramNat64.java")
        self.assertIn("public int translateOutboundInto(", nat)
        self.assertIn("public int translateInboundInto(", nat)

        qr = _read(CORE / "ColgramQuicRejector.java")
        self.assertIn("public static int buildSyntheticTunRejectPacketInto(", qr)

        dns = _read(CORE / "ColgramLocalDnsProxy.java")
        self.assertIn("tryReplyFastInPlace(", dns)
        self.assertIn("parseQuestion(buf, len)", dns)

        prefs = _read(CORE / "ColgramNotificationPrefs.java")
        self.assertIn("TOTAL_CATEGORIES = 7;", prefs)
        self.assertIn("CAT_VIP_PRESENCE = 8;", prefs)

    def test_03_native_bootstrap_multilib_elf_repack_and_manifest(self):
        desc = "(IJIIIZII)V"
        src_java = "public static native void native_sendRequest(int a, long b, int c, int d, int e, boolean f, int g, int h);"
        self.assertEqual(native_bootstrap.send_request_descriptor(src_java), desc)

        src_obj = "public static native void native_receivedCaptchaResult(int a, int[] b, String c);"
        self.assertEqual(native_bootstrap._parse_native_descriptor(src_obj, "native_receivedCaptchaResult"), "(I[ILjava/lang/String;)V")

        with tempfile.TemporaryDirectory() as tmp:
            t = pathlib.Path(tmp)
            apk = t / "tg.apk"
            bundle = t / "bundle.zip"
            manifest_out = t / "manifest.json"
            with zipfile.ZipFile(apk, "w") as z:
                for abi, mach in native_bootstrap.ELF_MACHINE_BY_ABI.items():
                    z.writestr(f"lib/{abi}/libtmessages.49.so", _make_fake_elf(mach, desc.encode() + b"\x00"))
                    z.writestr(f"lib/{abi}/libtwidget.so", _make_fake_elf(mach, b"twidget\x00"))
                z.writestr("classes.dex", b"ignored")

            repack_res = native_bootstrap.repack_bundle(apk, bundle)
            self.assertTrue(repack_res["ok"])
            self.assertEqual(len(repack_res["entries"]), 8)

            with zipfile.ZipFile(bundle, "r") as bz:
                self.assertNotIn("classes.dex", bz.namelist())
                self.assertEqual(len(bz.namelist()), 8)

            man = native_bootstrap.generate_manifest(
                bundle,
                version="13.4.6",
                commit="4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7",
                apk_url="https://example.invalid/bundle.zip",
                jni_descriptor=desc,
                out_path=manifest_out,
            )
            self.assertEqual(man["telegram_version"], "13.4.6")
            self.assertEqual(man["apk_sha256"], hashlib.sha256(bundle.read_bytes()).hexdigest())
            self.assertEqual(len(man["entries"]), 8)

            # Wrong e_machine rejected in strict mode
            bad_apk = t / "bad.apk"
            with zipfile.ZipFile(bad_apk, "w") as z:
                for abi, mach in native_bootstrap.ELF_MACHINE_BY_ABI.items():
                    wrong = 3 if mach != 3 else 183
                    z.writestr(f"lib/{abi}/libtmessages.49.so", _make_fake_elf(wrong, desc.encode() + b"\x00"))
            with self.assertRaisesRegex(ValueError, "e_machine mismatch"):
                native_bootstrap.verify_archive(bad_apk, jni_descriptor=desc, require_strict_elf=True)

    def test_04_release_publish_feature_unlocker_submodules_and_workflows(self):
        self.assertEqual(release_publish.DEFAULT_NATIVE_BUNDLES_TAG, "telegram-native-bundles")
        rp_src = _read(SCRIPTS / "release_publish.py")
        self.assertIn("DEFAULT_NATIVE_BUNDLES_TAG", rp_src)

        sample_134 = (
            'public final ConfigBoolean needAge = ConfigBoolean.builder().name("need_age_video_verification").build(registry);\n'
            'public final ConfigInt maxAmt = ConfigInt.builder().name("stars_max_amt").defaultValue(100).build(registry);\n'
        )
        matches = list(tg_feature_unlocker.APP_GLOBAL_BUILDER_RE.finditer(sample_134))
        self.assertEqual(len(matches), 2)
        self.assertEqual(matches[0].group(3), "need_age_video_verification")
        self.assertEqual(matches[1].group(3), "stars_max_amt")

        with tempfile.TemporaryDirectory() as tmp:
            gm = pathlib.Path(tmp) / ".gitmodules"
            gm.write_text(
                '[submodule "media"]\n\tpath = TMessagesProj_Modules/media\n'
                '[submodule "jlatexmath"]\n\tpath = TMessagesProj_Modules/jlatexmath\n'
                '[submodule "evil"]\n\tpath = ../escape\n',
                encoding="utf-8",
            )
            self.assertEqual(
                update_upstream.parse_gitmodules_submodules(tmp),
                ["TMessagesProj_Modules/media", "TMessagesProj_Modules/jlatexmath"],
            )

        bc = _read(WORKFLOWS / "build-colgram.yml")
        self.assertIn("workflow_call:", bc)
        self.assertIn("paths-ignore:", bc)
        self.assertNotIn("- 'config/telegram-native.json'", bc)
        self.assertIn("test_cg71_presence_power_ci_contracts.py", bc)
        self.assertIn("TMessagesProj_Modules/jlatexmath", bc)

        up = _read(WORKFLOWS / "upstream-check.yml")
        for token in (
            "concurrency:",
            "auto_promote:",
            "force_recheck:",
            "allow_ndk_fallback:",
            "upstream-state:",
            "acquire-native-bundle:",
            "validate-candidate:",
            "promote-manifest:",
            "auto-release:",
            "uses: ./.github/workflows/build-colgram.yml",
            "secrets: inherit",
            "telegram-native-bundles",
            "49c1522548ebacd46ce322b6fd47f6092bb745d0f88082145caf35e14dcc38e1",
        ):
            self.assertIn(token, up, token)


if __name__ == "__main__":
    unittest.main(verbosity=2)
