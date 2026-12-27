#!/usr/bin/env python3
"""CG39 Contract, 2-Pass Idempotency, EOL, Symbol, and Syntax Tests:
Bot Red->Blue Press Bug Fix & Full Stock-Blue Theme Leak Elimination.
"""
from __future__ import annotations

import hashlib
import os
import pathlib
import re
import shutil
import subprocess
import sys
import tempfile
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parent
REPO = SCRIPTS.parent
TG_SRC = REPO / "Telegram-Src"
TEMPLATES = SCRIPTS / "templates"
CORE_POLICY = REPO / "colgram-core/src/main/java/org/colgram/core/ColgramThemePolicy.java"
PATCHER_FILE = SCRIPTS / "cg39_theme_bot_patches.py"
CHAIN_FILE = SCRIPTS / "cg35_ui_theme_patches.py"
AERO_FILE = TEMPLATES / "ColgramAeroStyler.java"
BOTTOMBAR_FILE = TEMPLATES / "ColgramBottomBarController.java"
JVM_TEST_FILE = REPO / "tests/java/org/colgram/core/ColgramCg39ThemePolicyTest.java"
SELF_FILE = pathlib.Path(__file__).resolve()

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import cg39_theme_bot_patches  # noqa: E402

TARGET_REL_FILES = (
    "TMessagesProj/src/main/java/org/telegram/ui/bots/BotCommandsMenuView.java",
    "TMessagesProj/src/main/java/org/telegram/ui/bots/ChatActivityBotWebViewButton.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Components/ChatActivityEnterView.java",
    "TMessagesProj/src/main/java/org/telegram/ui/ActionBar/Theme.java",
)


def _sha256(path: pathlib.Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _assert_pure_lf(tc: unittest.TestCase, path: pathlib.Path) -> None:
    tc.assertTrue(path.is_file(), f"Missing file: {path}")
    raw = path.read_bytes()
    crlf = raw.count(b"\r\n")
    lf_only = raw.count(b"\n") - crlf
    tc.assertEqual(0, crlf, f"{path.name} must be pure LF (found {crlf} CRLF)")
    tc.assertGreater(lf_only, 0, f"{path.name} appears empty")


def _assert_pure_crlf_on_nt(tc: unittest.TestCase, path: pathlib.Path) -> None:
    tc.assertTrue(path.is_file(), f"Missing file: {path}")
    raw = path.read_bytes()
    crlf = raw.count(b"\r\n")
    lf_only = raw.count(b"\n") - crlf
    tc.assertFalse(crlf > 0 and lf_only > 0, f"Mixed EOL in {path.name}: crlf={crlf} lf={lf_only}")
    if os.name == "nt":
        tc.assertGreater(crlf, 0, f"{path.name} must remain pure CRLF on Windows")
        tc.assertEqual(0, lf_only, f"{path.name} contains bare LF lines")


class TestCg39ThemeBotContracts(unittest.TestCase):

    def test_01_owned_files_exact_eol_purity_core_api_and_chain_wiring(self):
        for p in (PATCHER_FILE, CHAIN_FILE, CORE_POLICY, JVM_TEST_FILE, SELF_FILE):
            _assert_pure_lf(self, p)
        for p in (AERO_FILE, BOTTOMBAR_FILE):
            _assert_pure_crlf_on_nt(self, p)

        policy_src = CORE_POLICY.read_text(encoding="utf-8")
        self.assertNotIn("org.telegram.", policy_src, "colgram-core class must not reference org.telegram.*")
        for sym in (
            "public static boolean isStockTelegramBlue(int argb)",
            "public static int darkenAccentForPressed(int baseColor)",
            "public static int resolvePressedAccent(int baseColor, int rawPressed)",
        ):
            self.assertIn(sym, policy_src, f"ColgramThemePolicy.java missing {sym}")

        chain_src = CHAIN_FILE.read_text(encoding="utf-8")
        self.assertIn("import cg39_theme_bot_patches", chain_src)
        self.assertIn("cg39_theme_bot_patches.apply(repo_p, eol_patch_fn=eol_patch_fn)", chain_src)
        self.assertIn("import cg39_premium_emoji_patches", chain_src)
        self.assertIn("cg39_premium_emoji_patches.apply(repo_p, eol_patch_fn=eol_patch_fn)", chain_src)

        patcher_src = PATCHER_FILE.read_text(encoding="utf-8")
        self.assertIn("def apply(repo_path: pathlib.Path, eol_patch_fn=None) -> bool:", patcher_src)

    def test_02_templates_eliminate_hardcoded_stock_blue_fallbacks(self):
        aero_src = AERO_FILE.read_text(encoding="utf-8")
        for forbidden in ("0xFF7EC8FF", "0xFF9CD6FF", "0xFF1565C0", "0xFF52A8FF", "0xFF2481CC", "0xFF3390EC"):
            self.assertNotIn(forbidden, aero_src, f"ColgramAeroStyler.java still leaks hardcoded stock blue {forbidden}")
        for required in (
            "resolveThemeAccent(",
            "Theme.getColor(Theme.key_featuredStickers_addButton, rp)",
            "ColgramThemePolicy.darkenAccentForPressed(",
        ):
            self.assertIn(required, aero_src, f"ColgramAeroStyler.java missing {required}")

        bb_src = BOTTOMBAR_FILE.read_text(encoding="utf-8")
        for forbidden in ("0xFF3390EC", "0xFF7EC8FF", "0xFF1565C0"):
            self.assertNotIn(forbidden, bb_src, f"ColgramBottomBarController.java still leaks hardcoded stock blue {forbidden}")
        for required in (
            "resolveActiveDockAccent(",
            "ColgramDesignConfig.getAccentColor()",
            "ColgramConfig.isCyberThemeEnabled()",
            "Theme.key_featuredStickers_addButton",
        ):
            self.assertIn(required, bb_src, f"ColgramBottomBarController.java missing {required}")

    def test_03_two_pass_idempotency_eol_and_javac_syntax_on_temp_copies(self):
        for rel in TARGET_REL_FILES:
            if not (TG_SRC / rel).is_file():
                self.skipTest(f"Missing Telegram-Src target: {rel}")

        with tempfile.TemporaryDirectory(prefix="cg39_theme_bot_") as td:
            tmp_root = pathlib.Path(td)
            copied = []
            orig_eols = {}
            for rel in TARGET_REL_FILES:
                src = TG_SRC / rel
                dst = tmp_root / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(src, dst)
                copied.append(dst)
                orig_eols[rel] = b"\r\n" in src.read_bytes()

            bot_before = (tmp_root / TARGET_REL_FILES[0]).read_text(encoding="utf-8", errors="ignore")
            already_applied = "COLGRAM_CG39_BOT_MENU_COLORS = 1" in bot_before

            # Pass 1: apply cleanly using pathlib.Path contract
            changed_1 = cg39_theme_bot_patches.apply(tmp_root)
            if already_applied:
                self.assertFalse(changed_1, "Pass 1 must be no-op if markers already exist")
            else:
                self.assertTrue(changed_1, "Pass 1 must apply cleanly on unpatched Telegram-Src copies")

            bot_src = (tmp_root / TARGET_REL_FILES[0]).read_text(encoding="utf-8", errors="ignore")
            for req in (
                "COLGRAM_CG39_BOT_MENU_COLORS = 1",
                "COLGRAM_CG39_BOT_MENU_DRAWABLE_GUARD = 1",
                "public void updateColors()",
                "public void setResourcesProvider(Theme.ResourcesProvider resourcesProvider)",
                "ColgramThemePolicy.resolvePressedAccent(bgColor, rawPressed)",
                "Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(16), Color.TRANSPARENT, backgroundRippleColor = pressedColor)",
                "protected void onAttachedToWindow()",
            ):
                self.assertIn(req, bot_src, f"BotCommandsMenuView.java missing {req}")
            self.assertNotIn("private void updateColors()", bot_src)

            wv_src = (tmp_root / TARGET_REL_FILES[1]).read_text(encoding="utf-8", errors="ignore")
            for req in (
                "COLGRAM_CG39_BOT_WEBVIEW_COLORS = 1",
                "COLGRAM_CG39_BOT_WEBVIEW_PROGRESS_COLOR = 1",
                "public void updateColors()",
                "public void setResourcesProvider(Theme.ResourcesProvider resourcesProvider)",
                "menuButton.updateColors();",
                "ColgramThemePolicy.resolvePressedAccent(",
            ):
                self.assertIn(req, wv_src, f"ChatActivityBotWebViewButton.java missing {req}")

            ev_src = (tmp_root / TARGET_REL_FILES[2]).read_text(encoding="utf-8", errors="ignore")
            for req in (
                "COLGRAM_CG39_BOT_MENU_PROVIDER = 1",
                "COLGRAM_CG39_BOT_WEBVIEW_PROVIDER = 1",
                "COLGRAM_CG39_ENTER_BOT_UPDATE_COLORS = 1",
                "botCommandsMenuButton.setResourcesProvider(resourcesProvider);",
                "botWebViewButton.setResourcesProvider(resourcesProvider);",
                "botCommandsMenuButton.updateColors();",
                "botWebViewButton.updateColors();",
            ):
                self.assertIn(req, ev_src, f"ChatActivityEnterView.java missing {req}")

            th_src = (tmp_root / TARGET_REL_FILES[3]).read_text(encoding="utf-8", errors="ignore")
            for req in (
                "COLGRAM_CG39_CUSTOM_ACCENT_COMPLETE = 1",
                "COLGRAM_CG39_PRESSED_HUE_GUARD = 1",
                "COLGRAM_CG39_EFFECTIVE_ACCENT = 1",
                "COLGRAM_CG39_DELEGATE_PRESSED_GUARD = 1",
                "COLGRAM_CG39_CYBER_BLUE_LEAKS = 1",
                # Preserved CG35 markers
                "COLGRAM_CG35_CYBER_CHECKBOX = 1",
                "COLGRAM_CG35_CHECKBOX_GUARD = 1",
                "COLGRAM_CG35_SELECTION_HELPER = 1",
                # Key pressed / voice / bot / Cyber leak closures
                "ColgramThemePolicy.resolvePressedAccent(",
                "ColgramThemePolicy.darkenAccentForPressed(",
                "key_featuredStickers_addButtonPressed",
                "key_chats_actionPressedBackground",
                "key_chat_messagePanelVoiceBackground",
                "key_botKeyboard_button_primary",
                "key_chat_recordedVoiceBackground",
                "key_chat_recordedVoiceDarkerBackground",
                "key_chat_recordVoiceCancel",
                "key_featuredStickers_addButton2",
                "key_telegram_color_dialogsLogo",
                "key_glass_tabSelected",
                "key_chat_emojiPanelIconSelected",
                "key_chat_replyPanelName",
                "key_chat_replyPanelLine",
                "key_chat_topPanelTitle",
                "key_chat_topPanelLine",
                "key_dialogButton",
                "key_dialogTextBlue4",
                "key_dialogTextLink",
                "key_radioBackgroundChecked",
                "key_checkboxSquareBackground",
                "key_dialogRoundCheckBox",
                "key_chat_attachCheckBoxBackground",
                "key_chat_attachActiveTab",
                "key_featuredStickers_addedIcon",
                "key_featuredStickers_removeButtonText",
                "key_windowBackgroundChecked",
                "key_windowBackgroundWhiteBlueButton",
                "key_progressCircle",
                "key_chat_inQuote",
                "key_chat_msgIvButtonPrimaryInPressed",
                "key_chat_msgIvButtonPrimaryOutPressed",
            ):
                self.assertIn(req, th_src, f"Theme.java missing {req}")

            # Verify uniform EOL preservation on all 4 patched temp files
            for rel in TARGET_REL_FILES:
                raw = (tmp_root / rel).read_bytes()
                has_crlf = b"\r\n" in raw
                has_bare_lf = raw.replace(b"\r\n", b"").count(b"\n") > 0
                if orig_eols[rel]:
                    self.assertTrue(has_crlf and not has_bare_lf, f"Mixed/broken CRLF in {rel}")
                else:
                    self.assertFalse(has_crlf, f"Unexpected CRLF introduced in LF file {rel}")

            hashes_p1 = {rel: _sha256(tmp_root / rel) for rel in TARGET_REL_FILES}

            # Pass 2: strictly idempotent no-op
            changed_2 = cg39_theme_bot_patches.apply(tmp_root)
            self.assertFalse(changed_2, "Pass 2 must return False (idempotent no-op)")
            for rel in TARGET_REL_FILES:
                self.assertEqual(hashes_p1[rel], _sha256(tmp_root / rel), f"Byte drift on Pass 2 in {rel}")

            # Real javac syntax check on all 4 patched temp copies
            cmd = [sys.executable, "-B", str(SCRIPTS / "colgram-check.py"), "--syntax", *[str(p) for p in copied]]
            res = subprocess.run(cmd, cwd=str(REPO), capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=120)
            self.assertEqual(
                0,
                res.returncode,
                f"colgram-check.py --syntax failed on CG39 patched temp copies:\n{res.stdout}\n{res.stderr}",
            )

    def test_04_all_referenced_theme_keys_exist_in_telegram_src(self):
        tg_theme = TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ActionBar/Theme.java"
        if not tg_theme.is_file():
            self.skipTest("Telegram-Src Theme.java required for key verification")
        theme_src = tg_theme.read_text(encoding="utf-8", errors="ignore")
        defined_keys = set(re.findall(r"public static final int (key_[A-Za-z0-9_]+)\b", theme_src))

        for path in (PATCHER_FILE, AERO_FILE, BOTTOMBAR_FILE):
            src = path.read_text(encoding="utf-8")
            refs = set(re.findall(r"\b(key_[A-Za-z0-9_]+)\b", src))
            missing = refs - defined_keys
            self.assertEqual(set(), missing, f"{path.name} references undefined Theme key(s): {missing}")


if __name__ == "__main__":
    unittest.main(verbosity=2)
