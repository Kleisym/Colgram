#!/usr/bin/env python3
"""
Contract & idempotency tests for Colgram CG36 Track 3:
Flagship Native Telegram 12.x Menu & Popup Craftsmanship
+ Authentic Telegram «Просмотрено» (MessageSeenView + ColgramMessageSeenSheet)
+ Elevated Colgram UI across Settings, EditHistory, GuideSheet, Broadcast,
  DesignStudio, Premium, LocalProfile, AccountSwitcher, and AiSheet.
"""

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
TEMPLATES = SCRIPTS / "templates"
TG_SRC = REPO / "Telegram-Src"

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import cg36_tg_menus_patches  # noqa: E402


CG36_CRLF_TEMPLATES = (
    "ColgramMessageSeenSheet.java",
    "ColgramMenuChrome.java",
    "ColgramAeroStyler.java",
    "ColgramUiKit.java",
    "ColgramSettingsActivity.java",
    "ColgramEditHistorySheet.java",
    "ColgramBroadcastActivity.java",
    "ColgramDesignStudioActivity.java",
    "ColgramPremiumActivity.java",
    "ColgramAccountSwitcherHelper.java",
    "ColgramAiSheet.java",
)

CG36_LF_TEMPLATES = (
    "ColgramGuideSheet.java",
    "ColgramLocalProfileActivity.java",
)

CG36_LF_SCRIPTS = (
    "cg35_ui_theme_patches.py",
    "cg36_tg_menus_patches.py",
    "test_cg35_native_ui_contracts.py",
    "test_cg36_flagship_tg_menus_contracts.py",
)


def _sha256(path: pathlib.Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


class Cg36FlagshipTgMenusContractsTest(unittest.TestCase):

    def test_01_cg36_tg_menus_patch_idempotency_and_syntax(self):
        rel_targets = [
            "TMessagesProj/src/main/java/org/telegram/ui/MessageSeenView.java",
            "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Cells/TextSettingsCell.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Cells/TextCheckCell.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Cells/TextDetailSettingsCell.java",
        ]
        for rel in rel_targets:
            if not (TG_SRC / rel).is_file():
                self.skipTest(f"Missing Telegram-Src target: {rel}")

        with tempfile.TemporaryDirectory(prefix="cg36_tg_menus_") as td:
            tmp_root = pathlib.Path(td)
            copied = []
            for rel in rel_targets:
                dst = tmp_root / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(TG_SRC / rel, dst)
                copied.append(dst)

            already_applied = "COLGRAM_CG36_SEEN_VIEW_THEME" in (tmp_root / rel_targets[0]).read_text(encoding="utf-8")

            # Pass 1 applies cleanly (or is an exact no-op when Telegram-Src is already patched)
            changed_1 = cg36_tg_menus_patches.apply(tmp_root)
            if already_applied:
                self.assertFalse(changed_1, "CG36 patch pass 1 must be an exact no-op on already-patched Telegram-Src")
            else:
                self.assertTrue(changed_1, "CG36 patch pass 1 must apply cleanly on pre-CG36 Telegram-Src")

            seen_src = (tmp_root / rel_targets[0]).read_text(encoding="utf-8")
            for marker in (
                "COLGRAM_CG36_SEEN_VIEW_THEME",
                "COLGRAM_CG36_SEEN_RADIUS",
                "COLGRAM_CG36_SEEN_UPDATE",
                "COLGRAM_CG36_SEEN_LIST_ROWS",
                "COLGRAM_CG36_USERCELL_THEME",
                "COLGRAM_CG36_USERCELL_ACCOUNT",
                "COLGRAM_CG36_USERCELL_BADGE",
                "AndroidUtilities.dp(12)",
                "Theme.key_dialogButtonSelector",
            ):
                self.assertIn(marker, seen_src, f"MessageSeenView.java missing {marker}")

            chat_src = (tmp_root / rel_targets[1]).read_text(encoding="utf-8")
            for marker in (
                "COLGRAM_CG36_SEEN_SWIPEBACK",
                "COLGRAM_CG36_NATIVE_MSG_MENU_ORDER",
                "new MessageSeenView(contentView.getContext(), currentAccount, message, currentChat, themeDelegate)",
                "ActionBarPopupWindow.GapView",
                "Theme.key_text_RedRegular",
            ):
                self.assertIn(marker, chat_src, f"ChatActivity.java missing {marker}")

            ts_src = (tmp_root / rel_targets[2]).read_text(encoding="utf-8")
            tc_src = (tmp_root / rel_targets[3]).read_text(encoding="utf-8")
            td_src = (tmp_root / rel_targets[4]).read_text(encoding="utf-8")
            self.assertIn("COLGRAM_CG36_SETTINGS_CELL_ALIGN", ts_src)
            self.assertIn("COLGRAM_CG36_COLORFUL_MARGIN", ts_src)
            self.assertIn("COLGRAM_CG36_DIVIDER_ALIGN", ts_src)
            self.assertIn("COLGRAM_CG36_CHECK_MARGIN", tc_src)
            self.assertIn("COLGRAM_CG36_CHECK_DIVIDER", tc_src)
            self.assertIn("COLGRAM_CG36_DETAIL_DIVIDER", td_src)

            hashes_after_1 = {p.name: _sha256(p) for p in copied}

            # Pass 2 is strictly idempotent
            changed_2 = cg36_tg_menus_patches.apply(tmp_root)
            self.assertFalse(changed_2, "CG36 patch pass 2 must be an exact no-op")
            hashes_after_2 = {p.name: _sha256(p) for p in copied}
            self.assertEqual(hashes_after_1, hashes_after_2)

            # Fast javac syntax check on all 5 patched Telegram-Src Java files
            proc = subprocess.run(
                [sys.executable, "-B", str(SCRIPTS / "colgram-check.py"), "--syntax", *(str(p) for p in copied)],
                capture_output=True,
                text=True,
                cwd=str(REPO),
            )
            self.assertEqual(
                proc.returncode,
                0,
                f"Syntax check failed on patched Telegram-Src files:\n{proc.stdout}\n{proc.stderr}",
            )

        # Ensure cg35_ui_theme_patches invokes cg36_tg_menus_patches
        cg35_src = (SCRIPTS / "cg35_ui_theme_patches.py").read_text(encoding="utf-8")
        self.assertIn("cg36_tg_menus_patches", cg35_src)
        self.assertIn("apply_cg36_tg_menus_patches(repo_path", cg35_src)

    def test_02_authentic_telegram_message_seen_sheet(self):
        src = (TEMPLATES / "ColgramMessageSeenSheet.java").read_text(encoding="utf-8")
        for sym in (
            "ColgramMenuChrome.createTelegramSheet(",
            "ColgramMenuChrome.makeSheetCloseButton(",
            "FlickerLoadingView",
            "FlickerLoadingView.REACTED_TYPE",
            "FlickerLoadingView.MESSAGE_SEEN_TYPE",
            "AvatarsImageView",
            "AvatarsDrawable.STYLE_MESSAGE_SEEN",
            "MessageSeenView.UserCell",
            "row.setCurrentAccount(",
            "BackupImageView",
            "AvatarDrawable",
            "R.string.MessageSeenTooltipMessage",
            "R.string.PmReadShowWhen",
            "ColgramReadReceiptsHelper.loadGroupReadParticipants(",
            "ColgramReadReceiptsHelper.loadPrivateReadDate(",
        ):
            self.assertIn(sym, src, f"ColgramMessageSeenSheet.java missing authentic TG symbol: {sym}")
        self.assertNotIn("ProgressBar", src, "ColgramMessageSeenSheet must use native FlickerLoadingView, not ProgressBar")

    def test_03_telegram12x_squircle_chrome_alignment_and_chevrons(self):
        chrome = (TEMPLATES / "ColgramMenuChrome.java").read_text(encoding="utf-8")
        for sym in (
            "class TelegramSquircleDrawable",
            "public static android.graphics.drawable.Drawable createTelegramSquircleDrawable(",
            "public static int[] resolveSquircleGradient(",
            "public static void attachTrailingChevron(",
            "R.drawable.msg_arrowright",
            "boolean showChevron",
            "triggerOneShotSheen(",
            "lp.width = dp(29);",
            "lp.leftMargin = dp(18);",
        ):
            self.assertIn(sym, chrome, f"ColgramMenuChrome.java missing CG36 flagship chrome symbol: {sym}")

        aero = (TEMPLATES / "ColgramAeroStyler.java").read_text(encoding="utf-8")
        self.assertIn("dp(24)", aero)

        uikit = (TEMPLATES / "ColgramUiKit.java").read_text(encoding="utf-8")
        for sym in (
            "SHEET_TOP_RADIUS_DP = 24f",
            "ColgramMenuChrome.createTelegramSquircleDrawable(",
            "Runnable onClose",
            "ColgramMenuChrome.makeSheetCloseButton(",
            "org.telegram.ui.Components.RadialProgressView",
        ):
            self.assertIn(sym, uikit, f"ColgramUiKit.java missing CG36 upgrade: {sym}")
        self.assertNotIn("new android.widget.ProgressBar(", uikit)

    def test_04_polished_colgram_screens_and_sheets(self):
        settings = (TEMPLATES / "ColgramSettingsActivity.java").read_text(encoding="utf-8")
        self.assertIn("ColgramMenuChrome.COLOR_BLUE", settings)
        self.assertRegex(settings, r"applyDetailIcon\([^;]+,\s*true\s*\);", "Settings Hub rows must show Telegram chevrons")

        edit_hist = (TEMPLATES / "ColgramEditHistorySheet.java").read_text(encoding="utf-8")
        for sym in (
            "FlickerLoadingView",
            "FlickerLoadingView.DIALOG_CELL_TYPE",
            "R.drawable.msg_round_play_m",
            "R.drawable.msg_edit",
            "ColgramMenuChrome.createIconBadge(",
            "Theme.key_chat_outBubble",
            "setCornerRadii(",
        ):
            self.assertIn(sym, edit_hist, f"ColgramEditHistorySheet.java missing CG36 polish: {sym}")
        self.assertNotIn("ProgressBar", edit_hist, "ColgramEditHistorySheet must use FlickerLoadingView")
        self.assertNotIn('"▶"', edit_hist, "ColgramEditHistorySheet must use vector play icon, not Unicode triangle")

        guide = (TEMPLATES / "ColgramGuideSheet.java").read_text(encoding="utf-8")
        for sym in (
            "sheet::dismiss",
            "R.drawable.msg_arrowright",
            "pal.cardSurface",
        ):
            self.assertIn(sym, guide, f"ColgramGuideSheet.java missing CG36 polish: {sym}")

        broadcast = (TEMPLATES / "ColgramBroadcastActivity.java").read_text(encoding="utf-8")
        for sym in (
            "private final TextView statusPill;",
            "ColgramMenuChrome.createIconBadge(ctx, R.drawable.msg_send",
            "ColgramMenuChrome.createTelegramSquircleDrawable(lastAccent, 10f)",
            "row.actionId != ACT_NONE",
        ):
            self.assertIn(sym, broadcast, f"ColgramBroadcastActivity.java missing CG36 polish: {sym}")

        studio = (TEMPLATES / "ColgramDesignStudioActivity.java").read_text(encoding="utf-8")
        self.assertIn("Theme.key_chat_outBubble", studio)
        self.assertRegex(studio, r"applyDetailIcon\([^;]+,\s*true,\s*true\s*\);")

        premium = (TEMPLATES / "ColgramPremiumActivity.java").read_text(encoding="utf-8")
        self.assertRegex(premium, r"applyDetailIcon\([^;]+,\s*divider,\s*true\s*\);")

        local_prof = (TEMPLATES / "ColgramLocalProfileActivity.java").read_text(encoding="utf-8")
        self.assertRegex(local_prof, r"applyDetailIcon\([^;]+,\s*true\s*\);")

        acc_sw = (TEMPLATES / "ColgramAccountSwitcherHelper.java").read_text(encoding="utf-8")
        self.assertGreaterEqual(acc_sw.count("ColgramUiKit.makeSheetHeader("), 2)

        ai_sheet = (TEMPLATES / "ColgramAiSheet.java").read_text(encoding="utf-8")
        self.assertIn("org.telegram.ui.Components.RadialProgressView", ai_sheet)
        self.assertIn("R.drawable.msg_round_play_m", ai_sheet)
        self.assertNotIn('"▶"', ai_sheet, "ColgramAiSheet must use vector play icon, not Unicode triangle")

    def test_05_all_drawables_and_theme_keys_exist_in_telegram_src(self):
        tg_res = TG_SRC / "TMessagesProj/src/main/res"
        tg_theme = TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ActionBar/Theme.java"
        if not tg_res.is_dir() or not tg_theme.is_file():
            self.skipTest("Telegram-Src required for symbol verification")

        valid_drawables = {
            p.stem.split(".")[0]
            for p in tg_res.rglob("*")
            if p.is_file() and p.parent.name.startswith("drawable")
        }
        cc_res = REPO / "colgram-core/src/main/res"
        if cc_res.is_dir():
            valid_drawables |= {
                p.stem.split(".")[0]
                for p in cc_res.rglob("*")
                if p.is_file() and p.parent.name.startswith("drawable")
            }

        theme_src = tg_theme.read_text(encoding="utf-8", errors="ignore")
        valid_keys = set(re.findall(r"public\s+static\s+final\s+int\s+(key_[A-Za-z0-9_]+)\s*=", theme_src))

        files_to_scan = [TEMPLATES / n for n in (CG36_CRLF_TEMPLATES + CG36_LF_TEMPLATES)]
        files_to_scan.append(SCRIPTS / "cg36_tg_menus_patches.py")

        missing_drawables = []
        missing_keys = []
        for path in files_to_scan:
            text = path.read_text(encoding="utf-8")
            for dr in sorted(set(re.findall(r"R\.drawable\.([A-Za-z0-9_]+)", text))):
                if dr not in valid_drawables:
                    missing_drawables.append(f"{path.name}: R.drawable.{dr}")
            for k in sorted(set(re.findall(r"Theme\.(key_[A-Za-z0-9_]+)", text))):
                if k not in valid_keys:
                    missing_keys.append(f"{path.name}: Theme.{k}")

        self.assertEqual(missing_drawables, [], f"Missing drawables: {missing_drawables}")
        self.assertEqual(missing_keys, [], f"Missing Theme keys: {missing_keys}")

    def test_06_strict_eol_purity_for_all_cg36_files(self):
        for name in CG36_CRLF_TEMPLATES:
            raw = (TEMPLATES / name).read_bytes()
            crlf = raw.count(b"\r\n")
            bare_lf = raw.count(b"\n") - crlf
            self.assertFalse(crlf > 0 and bare_lf > 0, f"{name} must not mix CRLF and LF")
            if os.name == "nt":
                self.assertEqual(bare_lf, 0, f"{name} must be pure CRLF on Windows (found {bare_lf} bare LF)")

        for name in CG36_LF_TEMPLATES:
            raw = (TEMPLATES / name).read_bytes()
            self.assertNotIn(b"\r", raw, f"{name} must be pure LF")

        for name in CG36_LF_SCRIPTS:
            raw = (SCRIPTS / name).read_bytes()
            self.assertNotIn(b"\r", raw, f"{name} must be pure LF")


if __name__ == "__main__":
    unittest.main()
