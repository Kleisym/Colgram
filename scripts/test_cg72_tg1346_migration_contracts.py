#!/usr/bin/env python3
"""CG72 contract checks for the DrKLO/Telegram 13.4.6 migration."""
from __future__ import annotations

import json
import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]


def _semver_tuple(ver: str) -> tuple[int, ...]:
    m = re.search(r"(\d+(?:\.\d+)+)", ver or "")
    if not m:
        return ()
    return tuple(int(part) for part in m.group(1).split("."))


class TestCg72Tg1346MigrationContracts(unittest.TestCase):
    def test_native_manifest_pinned_to_1346_multi_lib(self) -> None:
        manifest_path = ROOT / "config" / "telegram-native.json"
        raw = manifest_path.read_bytes()
        self.assertNotIn(b"\r", raw, "config/telegram-native.json must use LF")
        data = json.loads(raw.decode("utf-8"))
        ver_tuple = _semver_tuple(data["telegram_version"])
        self.assertGreaterEqual(ver_tuple, (13, 4, 6), f"telegram_version must be >= 13.4.6: {data['telegram_version']}")
        self.assertRegex(data["telegram_commit"], r"^[0-9a-f]{40}$")
        self.assertRegex(
            data["required_jni_descriptor"],
            r"^\([^)]*\)(?:[ZBCSIJFDV]|L[^;]+;|\[.+)$",
        )
        entries = data["entries"]
        self.assertEqual(len(entries), 8)
        for abi in ("arm64-v8a", "armeabi-v7a", "x86", "x86_64"):
            tmsg_keys = [
                k for k in entries
                if re.fullmatch(rf"lib/{re.escape(abi)}/libtmessages\.\d+\.so", k)
            ]
            self.assertEqual(len(tmsg_keys), 1, f"Expected 1 libtmessages.<N>.so for {abi}, got {tmsg_keys}")
            widget_key = f"lib/{abi}/libtwidget.so"
            self.assertIn(widget_key, entries)
            for key in (tmsg_keys[0], widget_key):
                meta = entries[key]
                self.assertRegex(meta["sha256"], r"^[0-9a-f]{64}$")
                self.assertGreater(meta["bytes"], 1_000_000)

    def test_consolidated_patch_1346_clean_lf(self) -> None:
        manifest = json.loads((ROOT / "config" / "telegram-native.json").read_text(encoding="utf-8"))
        pinned_ver = manifest["telegram_version"]
        patch_path = ROOT / "patches" / f"010-colgram-{pinned_ver}-consolidated.patch"
        old_patch = ROOT / "patches" / "010-colgram-12.10.6-consolidated.patch"
        self.assertTrue(patch_path.is_file(), f"{patch_path.name} missing")
        self.assertFalse(old_patch.exists(), "old 12.10.6 consolidated patch must live only on legacy/12.10.6")
        raw = patch_path.read_bytes()
        self.assertNotIn(b"\r", raw, f"{patch_path.name} must use LF")
        text = raw.decode("utf-8", errors="ignore")
        self.assertNotIn("<<<<<<<", text)
        self.assertNotIn(">>>>>>>", text)
        self.assertGreater(len(raw), 500_000)

    def test_agp9_dsl_and_chaquopy_1720(self) -> None:
        gradle_files = [
            ROOT / "colgram-core" / "build.gradle",
            ROOT / "vendor" / "colgram-llama" / "build.gradle",
            ROOT / "vendor" / "colgram-singbox" / "build.gradle",
            ROOT / "vendor" / "libbox-binding" / "build.gradle",
            ROOT / "vendor" / "colgram-wireguard" / "build.gradle",
        ]
        for gf in gradle_files:
            txt = gf.read_text(encoding="utf-8")
            self.assertNotIn("compileSdkVersion", txt, f"{gf} still uses compileSdkVersion")
            self.assertNotIn("minSdkVersion", txt, f"{gf} still uses minSdkVersion")
            self.assertNotIn("targetSdkVersion", txt, f"{gf} still uses targetSdkVersion")
            self.assertNotIn("packagingOptions", txt, f"{gf} still uses packagingOptions")
            self.assertNotIn("lintOptions", txt, f"{gf} still uses lintOptions")
            self.assertIn("compileSdk 36", txt, f"{gf} missing compileSdk 36")

        ap = (ROOT / "scripts" / "apply-patches.py").read_text(encoding="utf-8")
        self.assertIn("com.chaquo.python:gradle:17.2.0", ap)
        self.assertNotIn("com.chaquo.python:gradle:15.0.1", ap)
        self.assertIn("TMessagesProj_AppStandalone", ap)
        self.assertIn("core.longpaths", ap)
        self.assertIn("010-colgram-{pinned_version}-consolidated.patch", ap)

    def test_rust_mtproto_disabled_and_templates_migrated(self) -> None:
        bypass = (ROOT / "scripts" / "bypass_bg_patches.py").read_text(encoding="utf-8")
        self.assertIn("COLGRAM_CG72_DISABLE_RUST_MTPROTO = 1", bypass)
        self.assertIn("native_setRustEngine(currentAccount, false)", bypass)
        self.assertIn("TMessagesProj_Modules", bypass)
        self.assertIn("NetworkMonitorAutoDetect.java", bypass)
        self.assertIn("downloadSize", bypass)

        bridge = (ROOT / "scripts" / "templates" / "ColgramNativeColemailerBridge.java").read_text(encoding="utf-8")
        self.assertIn("DispatchQueue2 storageQueue = ms.getStorageQueue();", bridge)

        rr = (ROOT / "scripts" / "templates" / "ColgramReadReceiptsHelper.java").read_text(encoding="utf-8")
        self.assertIn("mc.config.chatReadMarkExpirePeriod.get()", rr)
        self.assertIn("mc.config.chatReadMarkSizeThreshold.get()", rr)
        self.assertIn("mc.config.pmReadDateExpirePeriod.get()", rr)

        orb = (ROOT / "scripts" / "templates" / "ColgramGlobalOrbController.java").read_text(encoding="utf-8")
        self.assertNotIn("instanceof QrActivity", orb)
        self.assertIn("QrShareActivity", orb)
        self.assertIn("getSimpleActionBar()", orb)
        self.assertIn("getSimpleMenuOverlay()", orb)
        self.assertIn("isDictationListening()", orb)
        self.assertIn("NewsActivity", orb)

        spot = (ROOT / "scripts" / "templates" / "ColgramSpotlightOverlay.java").read_text(encoding="utf-8")
        self.assertIn("SimpleActionBar", spot)
        self.assertIn("simpleActionBarRef", spot)

        for name in ("ColgramNewsFeedActivity.java", "ColgramFakeChatActivity.java"):
            txt = (ROOT / "scripts" / "templates" / name).read_text(encoding="utf-8")
            self.assertNotIn("blur3.source", txt, f"{name} still imports blur3.source")
            self.assertNotIn("BlurredBackgroundSource", txt, f"{name} still uses BlurredBackgroundSource*")
            self.assertIn("org.telegram.utils.glass.source.GlassSource", txt, f"{name} missing GlassSource*")

    def test_feature_gates_and_ci_audits_for_1346(self) -> None:
        manifest = json.loads((ROOT / "config" / "telegram-native.json").read_text(encoding="utf-8"))
        fg = json.loads((ROOT / "config" / "tg_feature_gates.json").read_text(encoding="utf-8"))
        baseline = fg["baseline_version"]
        self.assertTrue(
            baseline == manifest["telegram_version"] or _semver_tuple(baseline) >= (13, 4, 6),
            f"baseline_version {baseline} must match telegram_version {manifest['telegram_version']} or be >= 13.4.6",
        )
        rules = {r["id"]: r for r in fg["auto_unlock_rules"]}
        self.assertIn("ConfigBoolean.builder()", rules["app_config_display_passkeys"]["target"])
        self.assertIn("ConfigBoolean.builder()", rules["app_config_primary_edited_date"]["target"])

        yml = (ROOT / ".github" / "workflows" / "build-colgram.yml").read_text(encoding="utf-8")
        self.assertIn("telegram-src-${{ needs.host-verify.outputs.cache_ref }}-v2", yml)
        self.assertIn("config/telegram-native.json", yml)
        self.assertIn("lib/arm64-v8a/", yml)
        self.assertIn("lib/x86_64/", yml)
        self.assertIn("scripts/test_cg72_tg1346_migration_contracts.py", yml)

    def test_pin_limits_and_redesigned_reorder_handle(self) -> None:
        cg30 = (ROOT / "scripts" / "cg30_archive_pin_patches.py").read_text(encoding="utf-8")
        self.assertIn("COLGRAM_CG72_UNLIMITED_PINS_DEFAULT = 1", cg30)
        self.assertIn("COLGRAM_CG72_UNLIMITED_FILTER_PINS_DEFAULT = 1", cg30)

        styler = (ROOT / "scripts" / "templates" / "ColgramAeroStyler.java").read_text(encoding="utf-8")
        self.assertIn("drawPinnedReorderHandle(", styler)
        self.assertIn("buildPinnedDragRowBackground(", styler)
        self.assertNotIn("0xF5FCE7F3", styler)

        pin_ui = (ROOT / "scripts" / "cg72_pin_reorder_ui_patches.py").read_text(encoding="utf-8")
        self.assertIn("COLGRAM_CG72_PIN_REORDER_PILL = 1", pin_ui)
        self.assertIn("COLGRAM_CG72_PIN_REORDER_ANIM = 1", pin_ui)
        self.assertIn("COLGRAM_CG72_PIN_REORDER_LIFT = 1", pin_ui)
        self.assertIn("COLGRAM_CG72_PIN_REORDER_HAPTIC = 1", pin_ui)
        self.assertNotIn(b"\r", (ROOT / "scripts" / "cg72_pin_reorder_ui_patches.py").read_bytes())

    def test_no_unicode_character_class_in_templates_or_core(self) -> None:
        for sub in ("colgram-core/src/main/java", "scripts/templates"):
            for p in (ROOT / sub).rglob("*.java"):
                txt = p.read_text(encoding="utf-8", errors="ignore")
                self.assertIsNone(
                    re.search(r"UNICODE_CHARACTER_CLASS|\(\?U\)", txt),
                    f"Forbidden UNICODE_CHARACTER_CLASS/(?U) in {p}",
                )


if __name__ == "__main__":
    unittest.main()
