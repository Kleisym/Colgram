#!/usr/bin/env python3
"""CG35 Track 4 Contract Tests:
1. P0 Green Message Selection Circle Fix (`ThemeColors.java`, `Theme.java`, `ColgramThemePolicy`, `ColgramDesignConfig`)
2. Multi-Category 9-Sub-Screen Settings Architecture (`ColgramSettingsActivity.java`) with ZERO duplicates
   + live News (`ColgramNewsConfig`), Traffic Saver (`ColgramTrafficSaver` + anti-delete media toggle),
   Infinite Storage (`ColgramInfiniteStorage`), and Cloud Vault (`ColgramCloudVault`) wiring
3. Expanded 9-Guide / 36-Scene Interactive Walkthroughs (`ColgramGuideSheet.java`, `ColgramGuideStageView.java`)
   including 1-line `ColgramGuideSheet.show(Context, String)` launcher & WCAG AA contrast
4. One-Tap Bulk Cleanup of Locally Preserved Deleted Messages (`ChatActivity` 3-dot `Очистить удалённые`)
5. Broad UI Polish (`ColgramMenuChrome` nav inset guard, `ColgramAntiSpamActivity` CheckBox tint,
   contextual `?` guide icons across Colgram screens, 100% R.drawable existence against Telegram-Src)
6. `apply-patches.py` wiring + 2-pass idempotency + EOL purity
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

REPO = pathlib.Path(__file__).resolve().parents[1]
SCRIPTS = REPO / "scripts"
TEMPLATES = SCRIPTS / "templates"
CORE = REPO / "colgram-core/src/main/java/org/colgram/core"
TG_SRC = REPO / "Telegram-Src"

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import cg35_ui_theme_patches  # noqa: E402


def _sha256(path: pathlib.Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _check_uniform_eol(path: pathlib.Path, require_lf: bool = False, require_crlf_on_nt: bool = False):
    raw = path.read_bytes()
    crlf = raw.count(b"\r\n")
    lf = raw.count(b"\n") - crlf
    if crlf and lf:
        raise AssertionError(f"Mixed EOL in {path.name}: crlf={crlf} lf={lf}")
    if require_lf and crlf != 0:
        raise AssertionError(f"{path.name} must be pure LF (found {crlf} CRLF)")
    if require_crlf_on_nt and os.name == "nt" and (crlf == 0 or lf != 0):
        raise AssertionError(f"{path.name} must be pure CRLF on Windows (crlf={crlf} lf={lf})")


class TestCg35UiSettingsContracts(unittest.TestCase):
    def test_01_green_checkbox_patch_2pass_idempotent_and_syntax(self):
        if not (TG_SRC / "TMessagesProj").is_dir():
            self.skipTest("Telegram-Src required for CG35 patcher idempotency test")
        with tempfile.TemporaryDirectory(prefix="cg35_theme_patch_") as tmp:
            ab_dir = pathlib.Path(tmp) / "TMessagesProj/src/main/java/org/telegram/ui/ActionBar"
            ui_dir = pathlib.Path(tmp) / "TMessagesProj/src/main/java/org/telegram/ui"
            ab_dir.mkdir(parents=True, exist_ok=True)
            ui_dir.mkdir(parents=True, exist_ok=True)

            tg_ab = TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ActionBar"
            tg_ui = TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui"
            copied = []
            for src_dir, dst_dir, name in (
                (tg_ab, ab_dir, "ThemeColors.java"),
                (tg_ab, ab_dir, "Theme.java"),
                (tg_ui, ui_dir, "ChatActivity.java"),
            ):
                src = src_dir / name
                if src.is_file():
                    shutil.copy2(src, dst_dir / name)
                    copied.append(dst_dir / name)

            self.assertEqual(len(copied), 3, "Expected ThemeColors.java, Theme.java, ChatActivity.java in Telegram-Src")

            # Strip existing CG35 blocks in temp copy so Pass 1 always exercises real patching
            # even when live Telegram-Src already has CG35 patches applied (e.g. CI post-patch run).
            def _strip_if_present(path: pathlib.Path, replacements: list[tuple[str, str]]) -> None:
                raw = path.read_bytes()
                eol = "\r\n" if b"\r\n" in raw else "\n"
                norm = raw.decode("utf-8").replace("\r\n", "\n")
                for patched_blk, orig_blk in replacements:
                    if patched_blk in norm:
                        norm = norm.replace(patched_blk, orig_blk, 1)
                path.write_bytes(norm.replace("\n", eol).encode("utf-8"))

            _strip_if_present(
                ab_dir / "ThemeColors.java",
                [(
                    "        // COLGRAM_CG35_CHECKBOX_ACCENT = 1\n"
                    "        defaultColors[key_checkbox] = TELEGRAM_COLOR;",
                    "        defaultColors[key_checkbox] = 0xff5ec245;",
                )],
            )
            _strip_if_present(
                ab_dir / "Theme.java",
                [
                    (
                        "        // Accents (COLGRAM_CG35_CYBER_CHECKBOX = 1)\n"
                        "        if (key == key_windowBackgroundWhiteInputFieldActivated\n"
                        "                || key == key_dialogInputFieldActivated\n"
                        "                || key == key_chats_actionBackground\n"
                        "                || key == key_dialogFloatingButton\n"
                        "                || key == key_chat_messagePanelSend\n"
                        "                || key == key_switchTrackChecked\n"
                        "                || key == key_checkbox\n"
                        "                || key == key_featuredStickers_addButton\n"
                        "                || key == key_featuredStickers_addButton2) {\n"
                        "            return COLGRAM_CYBER_ACCENT;\n"
                        "        }\n"
                        "        if (key == key_featuredStickers_addButtonPressed\n"
                        "                || key == key_chats_actionPressedBackground) {\n"
                        "            return COLGRAM_CYBER_ACCENT_DARK;\n"
                        "        }\n"
                        "        if (key == key_featuredStickers_buttonText\n"
                        "                || key == key_chats_actionIcon\n"
                        "                || key == key_dialogFloatingIcon\n"
                        "                || key == key_chats_unreadCounterText\n"
                        "                || key == key_checkboxCheck) {\n"
                        "            return 0xffffffff;\n"
                        "        }",
                        "        // Accents\n"
                        "        if (key == key_windowBackgroundWhiteInputFieldActivated\n"
                        "                || key == key_dialogInputFieldActivated\n"
                        "                || key == key_chats_actionBackground\n"
                        "                || key == key_dialogFloatingButton\n"
                        "                || key == key_chat_messagePanelSend\n"
                        "                || key == key_switchTrackChecked\n"
                        "                || key == key_checkboxCheck\n"
                        "                || key == key_featuredStickers_addButton\n"
                        "                || key == key_featuredStickers_addButton2) {\n"
                        "            return COLGRAM_CYBER_ACCENT;\n"
                        "        }\n"
                        "        if (key == key_featuredStickers_addButtonPressed\n"
                        "                || key == key_chats_actionPressedBackground) {\n"
                        "            return COLGRAM_CYBER_ACCENT_DARK;\n"
                        "        }\n"
                        "        if (key == key_featuredStickers_buttonText\n"
                        "                || key == key_chats_actionIcon\n"
                        "                || key == key_dialogFloatingIcon\n"
                        "                || key == key_chats_unreadCounterText) {\n"
                        "            return 0xffffffff;\n"
                        "        }",
                    ),
                    (
                        "        // COLGRAM_CG35_CHECKBOX_GUARD = 1\n"
                        "        if (key == key_checkbox) {\n"
                        "            return colgramResolveSelectionCircle(color, colgramCyber, colgramDarkSurface, customAccent, provider);\n"
                        "        }\n"
                        "        if (key == key_checkboxCheck) {\n"
                        "            int rawCircle = colgramEffectiveColor(key_checkbox, colgramCyber, provider);\n"
                        "            int circleFill = colgramResolveSelectionCircle(rawCircle, colgramCyber, colgramDarkSurface, customAccent, provider);\n"
                        "            return org.colgram.core.ColgramThemePolicy.resolveSelectionCheckmarkInk(color, circleFill);\n"
                        "        }\n",
                        "",
                    ),
                ],
            )
            # Strip COLGRAM_CG39_PRESSED_HUE_GUARD & COLGRAM_CG35_SELECTION_HELPER blocks in Theme.java if already present
            th_copy = ab_dir / "Theme.java"
            th_raw = th_copy.read_bytes()
            th_eol = "\r\n" if b"\r\n" in th_raw else "\n"
            th_norm = th_raw.decode("utf-8").replace("\r\n", "\n")
            th_changed = False
            if "        // COLGRAM_CG39_PRESSED_HUE_GUARD = 1\n" in th_norm:
                th_norm = re.sub(
                    r"        // COLGRAM_CG39_PRESSED_HUE_GUARD = 1\n.*?        boolean colgramSmartContrast = ",
                    "        boolean colgramSmartContrast = ",
                    th_norm,
                    count=1,
                    flags=re.DOTALL,
                )
                th_changed = True
            if "    // COLGRAM_CG35_SELECTION_HELPER = 1\n" in th_norm:
                th_norm = re.sub(
                    r"    // COLGRAM_CG35_SELECTION_HELPER = 1\n.*?    public static void colgramEnforceSmartContrast\(SparseIntArray colors, boolean isDark\) \{\n"
                    r"        if \(colors == null\) return;\n"
                    r"        int customSurface = org\.colgram\.core\.ColgramDesignConfig\.resolveCustomBaseSurfaceColor\(\);\n"
                    r"        boolean cyber = org\.colgram\.core\.ColgramConfig\.isCyberThemeEnabled\(\)\n"
                    r"                && \(customSurface == 0 \|\| org\.colgram\.core\.ColgramThemePolicy\.isDarkColor\(customSurface\)\);\n"
                    r".*?        if \(!org\.colgram\.core\.ColgramDesignConfig\.isSmartColorContrastEnabled\(\) && !cyber\) \{",
                    "    public static void colgramEnforceSmartContrast(SparseIntArray colors, boolean isDark) {\n"
                    "        if (colors == null) return;\n"
                    "        int customSurface = org.colgram.core.ColgramDesignConfig.resolveCustomBaseSurfaceColor();\n"
                    "        boolean cyber = org.colgram.core.ColgramConfig.isCyberThemeEnabled()\n"
                    "                && (customSurface == 0 || org.colgram.core.ColgramThemePolicy.isDarkColor(customSurface));\n"
                    "        if (!org.colgram.core.ColgramDesignConfig.isSmartColorContrastEnabled() && !cyber) {",
                    th_norm,
                    count=1,
                    flags=re.DOTALL,
                )
                th_changed = True
            if th_changed:
                th_copy.write_bytes(th_norm.replace("\n", th_eol).encode("utf-8"))

            ca_copy = ui_dir / "ChatActivity.java"
            ca_raw = ca_copy.read_bytes()
            ca_eol = "\r\n" if b"\r\n" in ca_raw else "\n"
            ca_norm = ca_raw.decode("utf-8").replace("\r\n", "\n")
            if "COLGRAM_CG35_CLEAR_DELETED_FIELD = 1" in ca_norm:
                ca_norm = ca_norm.replace(
                    "    // COLGRAM_CG35_CLEAR_DELETED_FIELD = 1\n"
                    "    private final static int colgram_clear_deleted_messages = 200;\n"
                    "    private ActionBarMenuItem.Item colgramClearDeletedItem;\n",
                    "",
                    1,
                )
                ca_norm = ca_norm.replace(
                    "                } else if (id == colgram_clear_deleted_messages) {\n"
                    "                    // COLGRAM_CG35_CLEAR_DELETED_CLICK = 1\n"
                    "                    colgramPromptClearSavedDeletedMessages();\n",
                    "",
                    1,
                )
                ca_norm = ca_norm.replace(
                    "                    // COLGRAM_CG35_CLEAR_DELETED_REFRESH = 1\n"
                    "                    colgramUpdateClearDeletedHeaderItem();\n",
                    "",
                    1,
                )
                ca_norm = ca_norm.replace(
                    "            // COLGRAM_CG35_CLEAR_DELETED_ITEM = 1\n"
                    "            colgramClearDeletedItem = headerItem.lazilyAddSubItem(\n"
                    "                    colgram_clear_deleted_messages,\n"
                    "                    R.drawable.msg_delete,\n"
                    "                    \"Очистить удалённые\");\n"
                    "            colgramUpdateClearDeletedHeaderItem();\n",
                    "",
                    1,
                )
                ca_norm = re.sub(
                    r"    // COLGRAM_CG35_CLEAR_DELETED_HELPERS = 1\n.*?\n    private void colgramPurgeLiveSponsoredMessages\(\) \{",
                    "    private void colgramPurgeLiveSponsoredMessages() {",
                    ca_norm,
                    count=1,
                    flags=re.DOTALL,
                )
                ca_copy.write_bytes(ca_norm.replace("\n", ca_eol).encode("utf-8"))

            # Pass 1
            changed1 = cg35_ui_theme_patches.apply(tmp)
            self.assertTrue(changed1, "Pass 1 must apply CG35 patches")

            tc_txt = (ab_dir / "ThemeColors.java").read_text(encoding="utf-8")
            self.assertNotIn("defaultColors[key_checkbox] = 0xff5ec245;", tc_txt)
            self.assertIn("defaultColors[key_checkbox] = TELEGRAM_COLOR;", tc_txt)

            th_txt = (ab_dir / "Theme.java").read_text(encoding="utf-8")
            for marker in (
                "COLGRAM_CG35_CYBER_CHECKBOX = 1",
                "COLGRAM_CG35_CHECKBOX_GUARD = 1",
                "COLGRAM_CG35_SELECTION_HELPER = 1",
                "resolveSelectionCheckboxColor(",
                "resolveSelectionCheckmarkInk(",
                "|| key == key_checkbox\n",
                "|| key == key_checkboxCheck) {\n            return 0xffffffff;",
            ):
                self.assertIn(marker, th_txt.replace("\r\n", "\n"), f"Theme.java missing {marker}")

            ca_txt = (ui_dir / "ChatActivity.java").read_text(encoding="utf-8")
            for marker in (
                "COLGRAM_CG35_CLEAR_DELETED_FIELD = 1",
                "colgram_clear_deleted_messages = 200",
                "COLGRAM_CG35_CLEAR_DELETED_CLICK = 1",
                "COLGRAM_CG35_CLEAR_DELETED_REFRESH = 1",
                "COLGRAM_CG35_CLEAR_DELETED_ITEM = 1",
                "COLGRAM_CG35_CLEAR_DELETED_HELPERS = 1",
                '"Очистить удалённые"',
                "collectSavedDeletedMessageIdsForCleanup(",
                "purgeSavedDeletedMessagesBatch(",
                "ColgramInfiniteStorage.unpinAntiDeleteDialog(",
                "markMessagesAsDeletedLocal(",
            ):
                self.assertIn(marker, ca_txt, f"ChatActivity.java missing {marker}")

            hashes1 = {p.name: _sha256(p) for p in copied}
            for p in copied:
                _check_uniform_eol(p)

            # Pass 2: strictly idempotent
            changed2 = cg35_ui_theme_patches.apply(tmp)
            self.assertFalse(changed2, "Pass 2 must be strictly idempotent no-op")
            hashes2 = {p.name: _sha256(p) for p in copied}
            self.assertEqual(hashes1, hashes2, "Pass 2 altered patched files")

            # javac syntax check on all 3 patched Telegram files
            proc = subprocess.run(
                [sys.executable, "-B", str(SCRIPTS / "colgram-check.py"), "--syntax", *[str(p) for p in copied]],
                cwd=str(REPO),
                capture_output=True,
                text=True,
                timeout=120,
            )
            self.assertEqual(proc.returncode, 0, f"Patched Telegram syntax failed:\n{proc.stdout}\n{proc.stderr}")

    def test_02_multi_category_9_subscreen_settings_architecture_and_zero_duplicates(self):
        settings_path = TEMPLATES / "ColgramSettingsActivity.java"
        _check_uniform_eol(settings_path, require_crlf_on_nt=True)
        src = settings_path.read_text(encoding="utf-8").replace("\r\n", "\n")

        # 9 distinct category constants + factory
        for sym in (
            "public static final int CATEGORY_HUB = 0;",
            "public static final int CATEGORY_NETWORK = 1;",
            "public static final int CATEGORY_PRIVACY = 2;",
            "public static final int CATEGORY_CHATS = 3;",
            "public static final int CATEGORY_NEWS = 4;",
            "public static final int CATEGORY_APPEARANCE = 5;",
            "public static final int CATEGORY_TOOLS = 6;",
            "public static final int CATEGORY_BROADCAST = 7;",
            "public static final int CATEGORY_GUIDES = 8;",
            "public static final int CATEGORY_ABOUT = 9;",
            "public static ColgramSettingsActivity forCategory(int category)",
            '"Обход и сеть"',
            '"Приватность и антиудаление"',
            '"Чаты и сообщения"',
            '"Новости и лента"',
            '"Интерфейс и внешний вид"',
            '"Фейк-чаты и инструменты"',
            '"Рассылка и автоматизация"',
            '"Гайды и обучение"',
            '"О Colgram"',
            # New CG35 feature wirings
            "ColgramNewsConfig.isCompactMode(",
            "ColgramNewsConfig.getDefaultTab(",
            "ColgramNewsConfig.isAutoTranslateEnabled(",
            "ColgramNewsConfig.bumpCacheEpoch()",
            "ColgramDesignConfig.getSelectionCircleMode(",
            "ColgramDesignConfig.setSelectionCircleMode(",
            "ColgramTrafficSaver.getModeLabel(",
            "ColgramTrafficSaver.isPreserveAntiDeleteMedia(",
            '"Сохранять медиа для антиудаления"',
            "ColgramInfiniteStorage.formatSettingsSubtitle(",
            "ColgramInfiniteStorage.purgeTempAndTrimNowAsync(",
            "ColgramCloudVault.formatSummary(",
            "ColgramCloudVault.evictAllUploadedLocalCopies(",
            "getCategoryGuideId()",
        ):
            self.assertIn(sym, src, f"ColgramSettingsActivity missing {sym}")

        # Verify zero duplicate row assignments inside updateRows() across all 9 categories!
        upd_start = src.index("private void updateRows()")
        upd_open = src.index("{", upd_start)
        depth = 0
        upd_end = upd_open
        for i in range(upd_open, len(src)):
            if src[i] == "{":
                depth += 1
            elif src[i] == "}":
                depth -= 1
                if depth == 0:
                    upd_end = i
                    break
        upd_body = src[upd_open:upd_end]
        row_assigns = re.findall(r"\b([a-zA-Z0-9_]+Row)\s*=\s*rowCount\+\+;", upd_body)
        counts: dict[str, int] = {}
        for r in row_assigns:
            counts[r] = counts.get(r, 0) + 1
        # Only `categoryGuideRow` (shared contextual help header slot per sub-screen) is intentionally assigned once per sub-screen
        dups = {r: c for r, c in counts.items() if c > 1 and r != "categoryGuideRow"}
        self.assertEqual(dups, {}, f"Duplicate settings row assignments across categories: {dups}")

    def test_03_expanded_9_guides_36_scenes_and_one_line_launcher(self):
        sheet_path = TEMPLATES / "ColgramGuideSheet.java"
        stage_path = TEMPLATES / "ColgramGuideStageView.java"
        _check_uniform_eol(sheet_path, require_lf=True)
        _check_uniform_eol(stage_path, require_lf=True)

        sheet = sheet_path.read_text(encoding="utf-8")
        stage = stage_path.read_text(encoding="utf-8")

        for sym in (
            'public static final String GUIDE_NEWS = "news";',
            'public static final String GUIDE_CHATS_FILTERS = "chats_filters";',
            'public static final String GUIDE_BATTERY_BACKUP = "battery_backup";',
            "public static BottomSheet show(Context context, String guideId)",
            "public static BottomSheet show(BaseFragment fragment, String guideId)",
            "ColgramThemePolicy.ensureAccentReadable(",
            "formatStepCountRu(",
        ):
            self.assertIn(sym, sheet, f"ColgramGuideSheet missing {sym}")

        guide_defs = re.findall(r"new GuideSpec\(", sheet)
        self.assertGreaterEqual(len(guide_defs), 9, f"Expected at least 9 interactive guides, found {len(guide_defs)}")

        new_scenes = (
            "SCENE_NEWS_TABS", "SCENE_NEWS_COMPACT", "SCENE_NEWS_TRANSLATE", "SCENE_NEWS_FILTER",
            "SCENE_CHATS_ANTIPING", "SCENE_CHATS_ANTIREACTIONS", "SCENE_CHATS_ADBLOCK", "SCENE_CHATS_SELECTION_ACCENT",
            "SCENE_BATTERY_OPTIMIZE", "SCENE_TRAFFIC_SAVER", "SCENE_INFINITE_STORAGE", "SCENE_SETTINGS_BACKUP",
        )
        for s in new_scenes:
            self.assertIn(f"public static final int {s} =", stage)
            self.assertIn(f"case {s}:", stage)

    def test_04_ui_polish_insets_checkbox_tint_guides_and_drawables(self):
        mc = (TEMPLATES / "ColgramMenuChrome.java").read_text(encoding="utf-8")
        self.assertIn("listView.setClipToPadding(false);", mc)
        self.assertIn("AndroidUtilities.navigationBarHeight", mc)

        antispam = (TEMPLATES / "ColgramAntiSpamActivity.java").read_text(encoding="utf-8")
        self.assertIn("final TextCheckCell noPreviewCell = new TextCheckCell(", antispam)
        self.assertNotIn("new CheckBox(", antispam)

        for fname in (
            "ColgramAntiSpamActivity.java",
            "ColgramDesignStudioActivity.java",
            "ColgramPremiumActivity.java",
            "ColgramFilesActivity.java",
            "ColgramDefenderActivity.java",
            "ColgramNotificationsActivity.java",
            "ColgramAutoReplyActivity.java",
        ):
            txt = (TEMPLATES / fname).read_text(encoding="utf-8")
            self.assertTrue(
                "ColgramGuideSheet.showGuide(" in txt or "ColgramGuideSheet.show(" in txt,
                f"{fname} missing contextual guide launcher",
            )
            self.assertIn("R.drawable.msg_info", txt, f"{fname} missing '?' guide icon")

        # Verify every referenced R.drawable.* in our touched UI templates exists in Telegram-Src or colgram-core
        tg_res = TG_SRC / "TMessagesProj/src/main/res"
        if tg_res.is_dir():
            valid_drawables = {
                p.stem.split(".")[0]
                for p in tg_res.rglob("*")
                if p.is_file() and p.parent.name.startswith("drawable")
            }
            cc_res = REPO / "colgram-core/src/main/res"
            if cc_res.is_dir():
                for p in cc_res.rglob("*"):
                    if p.is_file() and p.parent.name.startswith("drawable"):
                        valid_drawables.add(p.stem.split(".")[0])

            for fname in (
                "ColgramSettingsActivity.java",
                "ColgramGuideSheet.java",
                "ColgramMenuChrome.java",
                "ColgramAntiSpamActivity.java",
                "ColgramDesignStudioActivity.java",
                "ColgramPremiumActivity.java",
                "ColgramFilesActivity.java",
                "ColgramDefenderActivity.java",
                "ColgramNotificationsActivity.java",
                "ColgramAutoReplyActivity.java",
            ):
                txt = (TEMPLATES / fname).read_text(encoding="utf-8")
                refs = set(re.findall(r"R\.drawable\.([A-Za-z0-9_]+)", txt))
                missing = refs - valid_drawables
                self.assertEqual(missing, set(), f"{fname} references missing drawables: {missing}")

    def test_05_apply_patches_wiring_and_eol_purity(self):
        ap_path = SCRIPTS / "apply-patches.py"
        _check_uniform_eol(ap_path, require_crlf_on_nt=True)
        ap_txt = ap_path.read_text(encoding="utf-8")
        self.assertIn("from cg35_ui_theme_patches import apply as inject_cg35_ui_theme_patches", ap_txt)
        self.assertIn("inject_cg35_ui_theme_patches(target_repo, eol_patch_fn=_patch_file_eol)", ap_txt)

        _check_uniform_eol(SCRIPTS / "cg35_ui_theme_patches.py", require_lf=True)
        _check_uniform_eol(CORE / "ColgramThemePolicy.java", require_lf=True)
        _check_uniform_eol(CORE / "ColgramDesignConfig.java", require_lf=True)
        _check_uniform_eol(CORE / "ColgramHookHandler.java", require_lf=True)


if __name__ == "__main__":
    unittest.main(verbosity=2)
