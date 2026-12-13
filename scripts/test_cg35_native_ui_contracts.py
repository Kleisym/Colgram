#!/usr/bin/env python3
"""CG35 Track C Native Telegram UI Polish & Zero AI-Slop Contract Tests.

Enforces across ALL Colgram UI templates:
1. ZERO emoji-spam in headers, section titles, menu rows, buttons, status labels, or dialogs
   (strictly allowing only semantic emoji/reaction preview strings & Colemailer bot-chat prefix).
2. ZERO raw text `"✕"` close/clear buttons (must use crisp `R.drawable.msg_close` vector icons).
3. ZERO hardcoded AI-slop Tailwind slate hexes (`#1A1F2E`, `#0F172A`, `#1E293B`, `#111827`, `#0B0E16`).
4. ZERO raw Android `AlertDialog.Builder` / `CheckBox` / `Spinner` / `EditText` widgets.
5. Authentic native Telegram architecture across `ColgramAeroStyler`, `ColgramMenuChrome`,
   `ColgramUiKit`, and every Colgram `BaseFragment` Activity (dynamic `Theme.key_*`, subtle
   12-15% accent-tinted 32dp squircle icon badges, unified `createTelegramSheet`, native
   ActionBar + `setupTelegramSectionsList` + Day/Night/DarkBlue/Custom `getThemeDescriptions`).
6. 100% `R.drawable.*` and `Theme.key_*` symbol existence verified against `Telegram-Src`.
7. Strict EOL purity (CRLF preserved on Windows CRLF templates, pure LF on LF templates).
"""
from __future__ import annotations

import os
import pathlib
import re
import unittest

REPO = pathlib.Path(__file__).resolve().parents[1]
SCRIPTS = REPO / "scripts"
TEMPLATES = SCRIPTS / "templates"
TG_SRC = REPO / "Telegram-Src"

# Owned UI templates (excluding DeviceTests and sibling-owned FakeChat/NewsFeed/DpiBypass/VpnService)
EXCLUDED_PREFIXES = ("ColgramFakeChat", "ColgramNewsFeed", "ColgramDpiBypass", "ColgramVpnService")

# Semantically required emoji-preview lines (double-tap reaction picker, anti-reactions visual demo,
# single fallback emoji character, and Colemailer Saved Messages chat-bot reply recursion prefix)
ALLOWED_EMOJI_PATTERNS = {
    "ColgramPremiumActivity.java": (
        'final String[] values = {"", "❤", "👍", "🔥", "⚡", "🎉", "😢", "disabled"};',
        '"По умолчанию Telegram", "❤️ Сердце", "👍 Класс", "🔥 Огонь",',
        '"⚡ Молния", "🎉 Праздник", "😢 Грусть", "Отключить двойной тап"',
    ),
    "ColgramGuideStageView.java": (
        '"🤡 14   👎 9   💩 23"',
    ),
    "ColgramBroadcastActivity.java": (
        'String fallback = !TextUtils.isEmpty(emoticon) ? emoticon : "\\uD83D\\uDE00";',
    ),
    "ColgramPostButtonsSheet.java": (
        'String fallback = !TextUtils.isEmpty(emoticon) ? emoticon : "\\uD83D\\uDE00";',
    ),
    "ColgramNativeColemailerBridge.java": (
        "📨",
        "✅",
        "⏳",
        "⏭",
        "❌",
        "⬜",
    ),
}

EMOJI_RE = re.compile("[\U0001F300-\U0001FAFF\u2600-\u27BF\u2300-\u23FF]")
UNICODE_EMOJI_ESCAPE_RE = re.compile(
    r"\\u[Dd][89ABab][0-9A-Fa-f]{2}\\u[Dd][CDEFcdef][0-9A-Fa-f]{2}|\\u2[67][0-9A-Fa-f]{2}|\\u23[0-9A-Fa-f]{2}"
)
AI_SLOP_SLATE_RE = re.compile(
    r"0x[0-9A-Fa-f]{2}(?:1[Aa]1[Ff]2[Ee]|0[Ff]172[Aa]|1[Ee]293[Bb]|111827|0[Bb]0[Ee]16|171[Cc]2[Aa]|1[Ee]1[Ee]2[Ee])"
)
RAW_WIDGET_RE = re.compile(
    r"\bnew\s+(?:android\.widget\.)?(?:CheckBox|Spinner|EditText)\b"
    r"|\bnew\s+(?:org\.telegram\.ui\.ActionBar\.)?AlertDialog\.Builder\b"
)
TEXT_CLOSE_X_RE = re.compile(r'\.setText\(\s*"✕"\s*\)')


def _iter_owned_ui_templates() -> list[pathlib.Path]:
    result = []
    for path in sorted(TEMPLATES.glob("Colgram*.java")):
        name = path.name
        if name.endswith("DeviceTest.java") or any(name.startswith(p) for p in EXCLUDED_PREFIXES):
            continue
        src = path.read_text(encoding="utf-8", errors="replace")
        if any(k in src for k in ("BaseFragment", "BottomSheet", "TextView", "RecyclerListView")):
            result.append(path)
    return result


class TestCg35NativeUiContracts(unittest.TestCase):
    def test_01_zero_emoji_spam_and_zero_text_close_x_across_owned_ui_templates(self):
        violations: list[str] = []
        close_x_hits: list[str] = []
        for path in _iter_owned_ui_templates():
            allowed = ALLOWED_EMOJI_PATTERNS.get(path.name, ())
            lines = path.read_text(encoding="utf-8").splitlines()
            for lineno, line in enumerate(lines, 1):
                if TEXT_CLOSE_X_RE.search(line):
                    close_x_hits.append(f"{path.name}:L{lineno}: {line.strip()}")
                if EMOJI_RE.search(line) or UNICODE_EMOJI_ESCAPE_RE.search(line):
                    if any(tok in line for tok in allowed):
                        continue
                    violations.append(f"{path.name}:L{lineno}: {line.strip()[:120]}")
        self.assertEqual(violations, [], "Found AI-slop emoji in UI chrome:\n" + "\n".join(violations))
        self.assertEqual(close_x_hits, [], "Found raw text '✕' close buttons:\n" + "\n".join(close_x_hits))

    def test_02_zero_hardcoded_ai_slop_slate_cards_and_zero_raw_android_widgets(self):
        slate_hits: list[str] = []
        raw_hits: list[str] = []
        for path in _iter_owned_ui_templates():
            lines = path.read_text(encoding="utf-8").splitlines()
            for lineno, line in enumerate(lines, 1):
                if AI_SLOP_SLATE_RE.search(line):
                    slate_hits.append(f"{path.name}:L{lineno}: {line.strip()[:120]}")
                if RAW_WIDGET_RE.search(line):
                    raw_hits.append(f"{path.name}:L{lineno}: {line.strip()[:120]}")
        self.assertEqual(slate_hits, [], "Found hardcoded slate hex colors:\n" + "\n".join(slate_hits))
        self.assertEqual(raw_hits, [], "Found raw Android dialog/form widgets:\n" + "\n".join(raw_hits))

    def test_03_native_telegram_palette_chrome_and_sheet_kit_architecture(self):
        aero = (TEMPLATES / "ColgramAeroStyler.java").read_text(encoding="utf-8")
        for sym in (
            "Theme.getColor(Theme.key_featuredStickers_addButton, rp)",
            "Theme.getColor(Theme.key_divider, rp)",
            "bg.setColor(p.sheetBgTop);",
            "dp(20)",
        ):
            self.assertIn(sym, aero, f"ColgramAeroStyler.java missing native Telegram token: {sym}")
        self.assertNotIn("accentPrimary = 0xFFE11D48;", aero)
        self.assertNotIn("accentPrimary = 0xFFD81B45;", aero)

        chrome = (TEMPLATES / "ColgramMenuChrome.java").read_text(encoding="utf-8")
        for sym in (
            "public static void styleSquircleIconBadge(",
            "public static FrameLayout createIconBadge(",
            "public static ImageView makeSheetCloseButton(",
            "public static org.telegram.ui.ActionBar.BottomSheet createTelegramSheet(",
            "Theme.getColor(Theme.key_actionBarDefault)",
            "Theme.getColor(Theme.key_actionBarDefaultTitle)",
            "Theme.getColor(Theme.key_actionBarDefaultIcon)",
            "Theme.getColor(Theme.key_actionBarDefaultSelector)",
            "Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader)",
            "Theme.createRoundRectDrawable(dp(9), fillColor)",
        ):
            self.assertIn(sym, chrome, f"ColgramMenuChrome.java missing native Telegram token: {sym}")

        uikit = (TEMPLATES / "ColgramUiKit.java").read_text(encoding="utf-8")
        for sym in (
            "ColgramMenuChrome.createTelegramSheet(act, rp, needFocus, root)",
            "Theme.getColor(Theme.key_sheet_scrollUp)",
            "Theme.createSelectorDrawable(selectorColor, Theme.RIPPLE_MASK_ALL)",
            "checkIv.setImageResource(R.drawable.msg_check_s);",
            "Theme.getColor(Theme.key_undo_background)",
        ):
            self.assertIn(sym, uikit, f"ColgramUiKit.java missing native Telegram token: {sym}")

        # Every owned BaseFragment Activity uses unified Telegram ActionBar, sections list, and live theme descriptions
        for path in _iter_owned_ui_templates():
            src = path.read_text(encoding="utf-8")
            if "extends BaseFragment" not in src:
                continue
            if path.name in ("ColgramSubscriptionShareActivity.java",):
                continue
            self.assertIn("ColgramMenuChrome.styleActionBar(actionBar)", src, f"{path.name} missing styleActionBar")
            self.assertIn("getThemeDescriptions()", src, f"{path.name} missing getThemeDescriptions()")
            if "RecyclerListView" in src and path.name != "ColgramGlobalSearchView.java":
                self.assertIn("ColgramMenuChrome.setupTelegramSectionsList(", src, f"{path.name} missing setupTelegramSectionsList")

    def test_04_all_drawables_and_theme_keys_exist_in_telegram_src(self):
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
            for p in cc_res.rglob("*"):
                if p.is_file() and p.parent.name.startswith("drawable"):
                    valid_drawables.add(p.stem.split(".")[0])

        theme_src = tg_theme.read_text(encoding="utf-8", errors="ignore")
        valid_theme_keys = set(re.findall(r"\b(key_[A-Za-z0-9_]+)\b", theme_src))

        missing_drawables: dict[str, set[str]] = {}
        missing_keys: dict[str, set[str]] = {}
        for path in _iter_owned_ui_templates():
            src = path.read_text(encoding="utf-8")
            d_refs = set(re.findall(r"R\.drawable\.([A-Za-z0-9_]+)", src))
            d_miss = d_refs - valid_drawables
            if d_miss:
                missing_drawables[path.name] = d_miss
            k_refs = set(re.findall(r"Theme\.(key_[A-Za-z0-9_]+)", src))
            k_miss = k_refs - valid_theme_keys
            if k_miss:
                missing_keys[path.name] = k_miss

        self.assertEqual(missing_drawables, {}, f"Missing R.drawable.* symbols: {missing_drawables}")
        self.assertEqual(missing_keys, {}, f"Missing Theme.key_* symbols: {missing_keys}")

    def test_05_eol_purity_preserved_across_modified_templates(self):
        crlf_files = (
            "ColgramSettingsActivity.java",
            "ColgramMenuChrome.java",
            "ColgramAeroStyler.java",
            "ColgramUiKit.java",
            "ColgramAccountSwitcherHelper.java",
            "ColgramAntiSpamActivity.java",
            "ColgramBroadcastActivity.java",
            "ColgramEditHistorySheet.java",
            "ColgramGlobalSearchView.java",
            "ColgramAiSheet.java",
            "ColgramPostButtonsSheet.java",
            "ColgramPostButtonsBridge.java",
            "ColgramQRLoginBottomSheet.java",
            "ColgramQuickBarView.java",
            "ColgramBottomBarConfig.java",
        )
        lf_files = (
            TEMPLATES / "ColgramGuideSheet.java",
            TEMPLATES / "ColgramGuideStageView.java",
            TEMPLATES / "ColgramLocalProfileActivity.java",
            SCRIPTS / "test_cg35_native_ui_contracts.py",
        )
        for name in crlf_files:
            raw = (TEMPLATES / name).read_bytes()
            crlf = raw.count(b"\r\n")
            lf_only = raw.count(b"\n") - crlf
            self.assertFalse(crlf > 0 and lf_only > 0, f"Mixed EOL in {name}")
            if os.name == "nt":
                self.assertGreater(crlf, 0, f"{name} must stay pure CRLF on Windows")
                self.assertEqual(0, lf_only, f"{name} contains bare LF")
        for path in lf_files:
            raw = path.read_bytes()
            crlf = raw.count(b"\r\n")
            lf_only = raw.count(b"\n") - crlf
            self.assertEqual(0, crlf, f"{path.name} must stay pure LF (found {crlf} CRLF)")
            self.assertGreater(lf_only, 0, f"{path.name} appears empty")


if __name__ == "__main__":
    unittest.main(verbosity=2)
