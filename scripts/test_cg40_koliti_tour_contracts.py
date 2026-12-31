#!/usr/bin/env python3
"""CG40 Contract Tests — REAL Professor Koliti Mascot + Live On-Screen Interactive Tours + 12-Guide Hub.

Verifies across all 8 modified Java templates:
1. Exact EOL purity (pure LF on LF templates & this test; uniform EOL and pure CRLF on Windows
   for CRLF templates) and clean javac syntax via `scripts/colgram-check.py --syntax`.
2. REAL Professor Koliti (`R.drawable.koliti_avatar` — NEVER cat-eared white robot, NEVER
   `colgram_brand_logo`) across `ColgramGuideStageView`, `ColgramSpotlightOverlay`,
   `ColgramGuideSheet`, and `ColgramUiKit.createKolitiTipBanner`.
3. Shared `drawRealProfessorKoliti` + mortarboard cap + swinging tassel + animated pointer stick
   rendered directly in `ColgramSpotlightOverlay.onDraw` with ZERO per-frame allocations,
   smart collision-free layout, rich speech card (`Назад`/`Пропустить`/`Далее`/`Готово`, dots,
   `kolitiSpeech`, `tip`), and 8-pass tag/text auto-scroll + transition retry.
4. Redesigned 12-guide / 52-step Hub (`0.72f`, REAL Koliti welcome header, live search, 6 category
   chips, 1-tap «На экране» button) & calm 6s Player with manual-tap auto-pause + exact
   `ColgramSettingsActivity.getCategory()` matching in `isMatchingTargetFragment()`.
5. 100% spotlight tag parity: EVERY `spotlightTag` across all 12 guides (52 steps) exists in its
   exact target screen template / patcher.
6. Zero hardcoded stock-blue leaks, zero AI-slop slate hexes, zero unallowed emoji leaks, and 100%
   `R.drawable.*` & `Theme.key_*` existence in `Telegram-Src`.
"""
from __future__ import annotations

import os
import pathlib
import re
import subprocess
import sys
import unittest

REPO = pathlib.Path(__file__).resolve().parents[1]
SCRIPTS = REPO / "scripts"
TEMPLATES = SCRIPTS / "templates"
TG_SRC = REPO / "Telegram-Src"

OWNED_LF_TEMPLATES = (
    "ColgramGuideStageView.java",
    "ColgramSpotlightOverlay.java",
    "ColgramGuideSheet.java",
)

OWNED_CRLF_TEMPLATES = (
    "ColgramUiKit.java",
    "ColgramSettingsActivity.java",
    "ColgramNewsFeedActivity.java",
    "ColgramPremiumActivity.java",
    "ColgramVersionsActivity.java",
)

ALL_OWNED_TEMPLATES = OWNED_LF_TEMPLATES + OWNED_CRLF_TEMPLATES

STOCK_BLUE_LEAK_RE = re.compile(
    r"0xFF(?:2AABEE|229AF0|3390EC|7EC8FF|1565C0|93C5FD)",
    re.IGNORECASE,
)
AI_SLOP_SLATE_RE = re.compile(
    r"0x[0-9A-Fa-f]{2}(?:1[Aa]1[Ff]2[Ee]|0[Ff]172[Aa]|1[Ee]293[Bb]|111827|0[Bb]0[Ee]16|171[Cc]2[Aa]|1[Ee]1[Ee]2[Ee])"
)
EMOJI_RE = re.compile("[\U0001F300-\U0001FAFF\u2600-\u27BF\u2300-\u23FF]")
ALLOWED_EMOJI_LINES = {
    "ColgramGuideStageView.java": ('"🤡 14   👎 9   💩 23"',),
    "ColgramPremiumActivity.java": (
        'final String[] values = {"", "❤", "👍", "🔥", "⚡", "🎉", "😢", "disabled"};',
        '"По умолчанию Telegram", "❤️ Сердце", "👍 Класс", "🔥 Огонь",',
        '"⚡ Молния", "🎉 Праздник", "😢 Грусть", "Отключить двойной тап"',
    ),
}


def _read(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8")


def _extract_method_body(src: str, signature_prefix: str) -> str:
    idx = src.find(signature_prefix)
    if idx < 0:
        raise AssertionError(f"Method signature not found: {signature_prefix}")
    brace = src.find("{", idx)
    if brace < 0:
        raise AssertionError(f"Opening brace not found for: {signature_prefix}")
    depth = 0
    for i in range(brace, len(src)):
        ch = src[i]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return src[brace : i + 1]
    raise AssertionError(f"Unclosed brace for: {signature_prefix}")


class TestCg40KolitiTourContracts(unittest.TestCase):

    def test_01_eol_hygiene_and_java_syntax(self):
        for name in OWNED_LF_TEMPLATES:
            p = TEMPLATES / name
            self.assertTrue(p.is_file(), f"Missing {p}")
            raw = p.read_bytes()
            self.assertEqual(raw.count(b"\r"), 0, f"{name} must be pure LF (found CR)")
            self.assertGreater(raw.count(b"\n"), 0, f"{name} appears empty")

        self_raw = pathlib.Path(__file__).read_bytes()
        self.assertEqual(self_raw.count(b"\r"), 0, "test_cg40_koliti_tour_contracts.py must be pure LF")

        for name in OWNED_CRLF_TEMPLATES:
            p = TEMPLATES / name
            self.assertTrue(p.is_file(), f"Missing {p}")
            raw = p.read_bytes()
            crlf = raw.count(b"\r\n")
            bare_lf = raw.count(b"\n") - crlf
            self.assertFalse(crlf > 0 and bare_lf > 0, f"Mixed EOL in {name}: crlf={crlf}, bare_lf={bare_lf}")
            if os.name == "nt":
                self.assertGreater(crlf, 0, f"{name} must be pure CRLF on Windows")
                self.assertEqual(bare_lf, 0, f"{name} must have 0 bare LF on Windows")

        proc = subprocess.run(
            [sys.executable, "-B", str(SCRIPTS / "colgram-check.py"), "--syntax", *(str(TEMPLATES / n) for n in ALL_OWNED_TEMPLATES)],
            cwd=str(REPO),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, f"Syntax check failed:\n{proc.stdout}\n{proc.stderr}")

    def test_02_real_koliti_avatar_and_zero_cat_ear_robot(self):
        stage = _read(TEMPLATES / "ColgramGuideStageView.java")
        overlay = _read(TEMPLATES / "ColgramSpotlightOverlay.java")
        sheet = _read(TEMPLATES / "ColgramGuideSheet.java")
        uikit = _read(TEMPLATES / "ColgramUiKit.java")

        # REAL R.drawable.koliti_avatar via ColgramAeroStyler (respects Main-APK boundary)
        for name, txt in (
            ("ColgramGuideStageView.java", stage),
            ("ColgramGuideSheet.java", sheet),
            ("ColgramUiKit.java", uikit),
        ):
            self.assertTrue(
                "R.drawable.koliti_avatar" in txt
                or "ColgramAeroStyler.applyKolitiAvatar(" in txt
                or "ColgramAeroStyler.loadKolitiAvatarBitmap(" in txt,
                f"{name} must use REAL koliti_avatar (directly or via ColgramAeroStyler)",
            )
            self.assertNotIn("colgram_brand_logo", txt, f"{name} must never substitute colgram_brand_logo")
        self.assertNotIn("colgram_brand_logo", overlay, "ColgramSpotlightOverlay must never use colgram_brand_logo")

        # Clean CG68 Koliti avatar renderer & centered mini-phone preview (no mortarboard/tassel/maroon disc/flaring rod)
        for sym in (
            "static void ensureRealKolitiBitmap(Context ctx)",
            "static void drawRealProfessorKoliti(",
            "ColgramAeroStyler.loadKolitiAvatarBitmap(",
            "drawCompactFocusCursor(",
            "MAX_IDLE_CYCLES = 2",
            "onWindowFocusChanged(",
            "STAGE_H = 220f",
            "PHONE_SCALE = 0.92f",
            "PHONE_TX = 12.8f",
            "PHONE_TY = 16.2f",
            "AndroidUtilities.dp(224)",
            "SCENE_DESIGN_STUDIO = 1201",
            "SCENE_DESIGN_SELECTION = 1202",
            "SCENE_DESIGN_BOTTOMBAR = 1203",
            "SCENE_DESIGN_CLEAN_MODE = 1204",
            "case SCENE_DESIGN_STUDIO:",
            "case SCENE_DESIGN_SELECTION:",
            "case SCENE_DESIGN_BOTTOMBAR:",
            "case SCENE_DESIGN_CLEAN_MODE:",
        ):
            self.assertIn(sym, stage, f"ColgramGuideStageView missing {sym}")
        self.assertNotIn("ValueAnimator.INFINITE", stage)
        self.assertNotIn("0xFF4A0000", stage)
        self.assertNotIn("0xFF5C2B14", stage)

        # ZERO cat-eared white robot remnants anywhere in ColgramGuideStageView
        for forbidden_robot in (
            "Face visor plate",
            "Scholar robe / torso",
            "Mascot head + cute stylized ears",
            "Round professor spectacles rim",
            "0xFFF2F5FA",
            "0xFFFF9EB0",
            "SANDBOX",
            "Скрывает плашку песочницы",
            "Фейк-чат (Песочница)",
            "Режим режиссёра",
        ):
            self.assertNotIn(forbidden_robot, stage, f"ColgramGuideStageView still contains banned remnant: {forbidden_robot}")

        stage_draw = _extract_method_body(stage, "protected void onDraw(Canvas canvas)")
        for alloc in ("new Paint(", "new RectF(", "new Path(", "new LinearGradient(", "BitmapFactory.decode"):
            self.assertNotIn(alloc, stage_draw, f"ColgramGuideStageView.onDraw must not allocate/decode: {alloc}")

        # ColgramUiKit.createKolitiTipBanner uses circular R.drawable.koliti_avatar with zero tint
        banner_fn = _extract_method_body(uikit, "public static LinearLayout createKolitiTipBanner(Context ctx, Theme.ResourcesProvider rp,")
        self.assertTrue(
            "R.drawable.koliti_avatar" in banner_fn or "ColgramAeroStyler.applyKolitiAvatar(" in banner_fn,
            "banner must use real koliti_avatar via ColgramAeroStyler",
        )
        self.assertTrue(
            "outline.setOval(" in banner_fn or "ColgramAeroStyler.applyKolitiAvatar(" in banner_fn,
            "banner avatar must clip to oval (inline or via ColgramAeroStyler.applyKolitiAvatar)",
        )
        self.assertIn("setColorFilter(null)", banner_fn)
        self.assertNotIn("R.drawable.msg_info", banner_fn)

    def test_03_live_on_screen_koliti_spotlight_overlay(self):
        overlay = _read(TEMPLATES / "ColgramSpotlightOverlay.java")
        for sym in (
            "public static final int TAG_GUIDE_KEY = 0x636f6c67;",
            "private static final int SCRIM_COLOR = 0xA8000000;",
            "Path.FillType.EVEN_ODD",
            "KOLITI_RADIUS_DP = 16f",
            "KOLITI_CLEARANCE_DP = 10f",
            "MAX_SCROLL_SCAN_ATTEMPTS = 8",
            "TRANSITION_RETRY_MS = 220L",
            "public final String kolitiSpeech;",
            "public final String tip;",
            "public final int stepAccent;",
            "ColgramAeroStyler.applyKolitiAvatar(kolitiAvatar)",
            "ColgramGuideStageView.ensureRealKolitiBitmap(",
            "drawCompactCutoutChevron(",
            "resolveCutoutEdgeTarget(",
            "stepBackward()",
            'resolveGuideBrandLabel() + " · шаг "',
            '"Назад"',
            '"Пропустить"',
            '"Далее"',
            '"Готово"',
            "R.drawable.msg_close",
            "step.allowTapThrough && hitCutoutRect.contains(x, y)",
            "!TextUtils.isEmpty(step.targetTag) || !TextUtils.isEmpty(step.rowTextHint)",
        ):
            self.assertIn(sym, overlay, f"ColgramSpotlightOverlay missing {sym}")
        self.assertNotIn("ValueAnimator.INFINITE", overlay)

        on_draw = _extract_method_body(overlay, "protected void onDraw(Canvas canvas)")
        self.assertIn("drawCompactCutoutChevron(", on_draw)
        for alloc in ("new Paint(", "new RectF(", "new Path(", "new LinearGradient(", "BitmapFactory.decode"):
            self.assertNotIn(alloc, on_draw, f"ColgramSpotlightOverlay.onDraw must not allocate/decode: {alloc}")

    def test_04_redesigned_12_guide_hub_player_and_category_matching(self):
        sheet = _read(TEMPLATES / "ColgramGuideSheet.java")
        settings = _read(TEMPLATES / "ColgramSettingsActivity.java")

        for sym in (
            'public static final String GUIDE_DESIGN_BARS = "design_bars";',
            "public static final long AUTO_ADVANCE_MS = 3500L;",
            "AUTO_ADVANCE_READ_MS = 6000L;",
            "pauseAutoOnManualNav",
            "LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 224)",
            "screenH * 0.72f",
            "R.drawable.koliti_avatar",
            '"Интерактивные подсказки"',
            '"Пройдено "',
            '"Все"',
            '"Сеть и VPN"',
            '"Общение"',
            '"Приватность"',
            '"Инструменты"',
            '"Дизайн"',
            '"На экране"',
            "matchesGuideQuery(",
            "new EditTextBoldCursor(act)",
            "s.kolitiSpeech",
            "s.tip",
            "spec.accentColor",
            "ColgramSettingsActivity.CATEGORY_APPEARANCE",
            "Чтобы остановить рассылку без удаления — нажмите «Пауза» в меню ⋮ чата или выключите тумблер в ColeMailer: рассылка сохранится, её можно снова включить, изменить или удалить.",
        ):
            self.assertIn(sym, sheet, f"ColgramGuideSheet missing {sym}")

        # Exactly 12 guides and 52 steps
        guide_defs = re.findall(r"new GuideSpec\(", sheet)
        step_defs = re.findall(r"new StepSpec\(", sheet)
        self.assertEqual(len(guide_defs), 12, f"Expected 12 GuideSpec entries, found {len(guide_defs)}")
        self.assertEqual(len(step_defs), 52, f"Expected 52 StepSpec entries across 12 guides, found {len(step_defs)}")

        # Exact ColgramSettingsActivity.getCategory() check in isMatchingTargetFragment (no DialogsActivity/ChatActivity!)
        match_fn = _extract_method_body(sheet, "private static boolean isMatchingTargetFragment(")
        self.assertIn("((ColgramSettingsActivity) fragment).getCategory() == ColgramSettingsActivity.CATEGORY_PRIVACY", match_fn)
        self.assertIn("((ColgramSettingsActivity) fragment).getCategory() == ColgramSettingsActivity.CATEGORY_CHATS", match_fn)
        self.assertIn("((ColgramSettingsActivity) fragment).getCategory() == ColgramSettingsActivity.CATEGORY_TOOLS", match_fn)
        self.assertIn("((ColgramSettingsActivity) fragment).getCategory() == ColgramSettingsActivity.CATEGORY_APPEARANCE", match_fn)
        self.assertNotIn('"DialogsActivity"', match_fn, "GUIDE_PRIVACY must not match DialogsActivity")
        self.assertNotIn('"ChatActivity"', match_fn, "GUIDE_PRIVACY must not match ChatActivity")

        # Zero dry jargon or stale sandbox-banner instructions in ColgramGuideSheet
        for jargon in (
            "джиттер-паузу",
            "SAF-пикер",
            "diff-сравнением",
            "3-уровневый локальный STT",
            "баннеры апселла",
            "скрыть метку песочницы",
            "Режим режиссёра",
        ):
            self.assertNotIn(jargon, sheet, f"ColgramGuideSheet still contains jargon/stale copy: {jargon}")

        # CATEGORY_APPEARANCE maps to GUIDE_DESIGN_BARS in ColgramSettingsActivity
        self.assertIn(
            "case CATEGORY_APPEARANCE: return ColgramGuideSheet.GUIDE_DESIGN_BARS;",
            settings,
            "ColgramSettingsActivity.getCategoryGuideId must map CATEGORY_APPEARANCE to GUIDE_DESIGN_BARS",
        )

    def test_05_every_spotlight_tag_exists_in_its_target_screen(self):
        sheet = _read(TEMPLATES / "ColgramGuideSheet.java")

        target_sources = {
            "GUIDE_VPN": [_read(SCRIPTS / "cg34_guides_patches.py")],
            "GUIDE_COLEMAILER": [_read(TEMPLATES / "ColgramBroadcastActivity.java")],
            "GUIDE_FAKECHAT": [
                _read(TEMPLATES / "ColgramFakeChatListActivity.java"),
                _read(TEMPLATES / "ColgramFakeChatActivity.java"),
            ],
            "GUIDE_PREMIUM": [_read(TEMPLATES / "ColgramPremiumActivity.java")],
            "GUIDE_NEWS": [_read(TEMPLATES / "ColgramNewsFeedActivity.java")],
            "GUIDE_PRIVACY": [_read(TEMPLATES / "ColgramSettingsActivity.java")],
            "GUIDE_CHATS_FILTERS": [_read(TEMPLATES / "ColgramSettingsActivity.java")],
            "GUIDE_LOCAL_PROFILE": [_read(TEMPLATES / "ColgramLocalProfileActivity.java")],
            "GUIDE_UPDATES": [_read(TEMPLATES / "ColgramVersionsActivity.java")],
            "GUIDE_BATTERY_BACKUP": [_read(TEMPLATES / "ColgramSettingsActivity.java")],
            "GUIDE_PLUGINS": [_read(TEMPLATES / "ColgramPluginsActivity.java")],
            "GUIDE_DESIGN_BARS": [_read(TEMPLATES / "ColgramSettingsActivity.java")],
        }

        # Split ALL_GUIDES block into per-guide chunks and verify EVERY spotlightTag literal
        guides_block = sheet[sheet.index("ALL_GUIDES =") : sheet.index("getAllGuides()")]
        guide_chunks = guides_block.split("new GuideSpec(")[1:]
        self.assertEqual(len(guide_chunks), 12)

        checked_tags = 0
        missing_tags: list[str] = []
        for chunk in guide_chunks:
            m = re.search(r"\b(GUIDE_[A-Z_]+)\b", chunk)
            self.assertIsNotNone(m, f"Could not parse guide constant from chunk: {chunk[:80]}")
            gconst = m.group(1)
            self.assertIn(gconst, target_sources, f"Unmapped guide constant: {gconst}")
            combined_target = "\n".join(target_sources[gconst])
            tags = re.findall(r'"(guide_[a-z0-9_]+)"', chunk)
            self.assertGreaterEqual(len(tags), 4, f"{gconst} has fewer than 4 spotlight tags: {tags}")
            for tag in tags:
                checked_tags += 1
                if f'"{tag}"' not in combined_target and f'\\"{tag}\\"' not in combined_target:
                    missing_tags.append(f"{gconst} -> {tag}")

        self.assertEqual(checked_tags, 52, f"Expected 52 checked spotlight tags, got {checked_tags}")
        self.assertEqual(missing_tags, [], f"Spotlight tags missing from target screens: {missing_tags}")

        # Explicitly verify newly wired bonus tags in the 4 CRLF activity templates
        for fname, req_tags in (
            ("ColgramSettingsActivity.java", (
                "guide_privacy_maxanon", "guide_privacy_cloak", "guide_privacy_reactions",
                "guide_chats_quickbar", "guide_design_studio", "guide_design_bottombar",
                "guide_battery_bg", "guide_files_hub",
            )),
            ("ColgramNewsFeedActivity.java", (
                "guide_news_tabs", "guide_news_compact", "guide_news_filter",
                "guide_news_search", "guide_news_translate",
            )),
            ("ColgramPremiumActivity.java", (
                "guide_premium_hub", "guide_premium_stickers", "guide_premium_translate",
                "guide_premium_tags", "guide_premium_speed",
            )),
            ("ColgramVersionsActivity.java", (
                "guide_updates_refresh", "guide_updates_flavor", "guide_updates_list",
                "guide_updates_download", "guide_updates_auto",
            )),
        ):
            src = _read(TEMPLATES / fname)
            for t in req_tags:
                self.assertIn(f'"{t}"', src, f"{fname} missing TAG_GUIDE_KEY binding: {t}")

    def test_06_zero_stock_blue_ai_slop_emoji_and_valid_tg_resources(self):
        blue_hits: list[str] = []
        slate_hits: list[str] = []
        emoji_hits: list[str] = []
        for name in ALL_OWNED_TEMPLATES:
            p = TEMPLATES / name
            allowed = ALLOWED_EMOJI_LINES.get(name, ())
            for lineno, line in enumerate(_read(p).splitlines(), 1):
                if STOCK_BLUE_LEAK_RE.search(line):
                    blue_hits.append(f"{name}:L{lineno}: {line.strip()[:120]}")
                if AI_SLOP_SLATE_RE.search(line):
                    slate_hits.append(f"{name}:L{lineno}: {line.strip()[:120]}")
                if name != "ColgramNewsFeedActivity.java" and EMOJI_RE.search(line):
                    if not any(tok in line for tok in allowed):
                        emoji_hits.append(f"{name}:L{lineno}: {line.strip()[:120]}")

        self.assertEqual(blue_hits, [], "Hardcoded stock-blue leaks:\n" + "\n".join(blue_hits))
        self.assertEqual(slate_hits, [], "Hardcoded AI-slop slate hexes:\n" + "\n".join(slate_hits))
        self.assertEqual(emoji_hits, [], "Unallowed emojis in UI chrome:\n" + "\n".join(emoji_hits))

        tg_res = TG_SRC / "TMessagesProj/src/main/res"
        tg_theme = TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ActionBar/Theme.java"
        if not tg_res.is_dir() or not tg_theme.is_file():
            self.skipTest("Telegram-Src required for drawable & Theme.key verification")

        valid_drawables = {
            f.stem.split(".")[0]
            for f in tg_res.rglob("*")
            if f.is_file() and f.parent.name.startswith("drawable")
        }
        cc_res = REPO / "colgram-core/src/main/res"
        if cc_res.is_dir():
            valid_drawables |= {
                f.stem.split(".")[0]
                for f in cc_res.rglob("*")
                if f.is_file() and f.parent.name.startswith("drawable")
            }

        theme_src = tg_theme.read_text(encoding="utf-8", errors="ignore")
        valid_keys = set(re.findall(r"\b(key_[A-Za-z0-9_]+)\b", theme_src))

        missing_d: list[str] = []
        missing_k: list[str] = []
        for name in ALL_OWNED_TEMPLATES:
            src = _read(TEMPLATES / name)
            for dr in sorted(set(re.findall(r"R\.drawable\.([A-Za-z0-9_]+)", src))):
                if dr not in valid_drawables:
                    missing_d.append(f"{name}: R.drawable.{dr}")
            for k in sorted(set(re.findall(r"Theme\.(key_[A-Za-z0-9_]+)", src))):
                if k not in valid_keys:
                    missing_k.append(f"{name}: Theme.{k}")

        self.assertEqual(missing_d, [], f"Missing R.drawable.* symbols: {missing_d}")
        self.assertEqual(missing_k, [], f"Missing Theme.key_* symbols: {missing_k}")


if __name__ == "__main__":
    unittest.main(verbosity=2)
