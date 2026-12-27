#!/usr/bin/env python3
"""CG39 Grand Finale Engineer 3 Contract Tests.

Verifies across all 9 owned files:
1. Exact EOL hygiene (pure CRLF on CRLF templates, pure LF on LF templates & this test)
   and clean javac syntax via `scripts/colgram-check.py --syntax`.
2. `ColgramMenuChrome.Motion` flagship motion kit (`playHeroEntrance`, `playSectionIconPop`,
   `playSheetContentStagger`, `animatePillStateChange`, `animateStepCrossfade`,
   `attachPremiumRipple`), PowerManager/PowerSave & detach cancellation, sectioned-list
   squircle icon pop fix, `HeroBannerCell.setLivePulse`, and custom-accent squircle harmonization.
3. `ColgramUiKit.BypassShieldPulseView` micro-scene lifecycle + zero-alloc `onDraw`,
   `LiveTelemetryCardView` integration, staggered bottom sheets, and reusable
   `createKolitiTipBanner` / `KolitiTipBannerCell`.
4. Flagship screen upgrades: `ColgramSettingsActivity`, `ColgramNewsFeedActivity`
   (sliding segmented capsule + filter pill spring + contextual Koliti guide),
   `ColgramBroadcastActivity` (live campaign pulse + Koliti tip + CG37 pause controls),
   and `ColgramVersionsActivity` (spinning refresh + live pulse + Koliti tip + CG37 4-stream UI).
5. Animated Professor Koliti mascot (`ColgramGuideStageView` + `ColgramGuideSheet`):
   academic mortarboard cap with swinging tassel, moving pointer stick, eye tracking,
   animated talking mouth synced to `speechProgress`, speech bubble, `Motion.animateStepCrossfade`,
   all 11 guides including `GUIDE_PREMIUM` and `GUIDE_UPDATES`, and strict detach/PowerSave cleanup.
6. Zero hardcoded stock-blue leaks (`0xFF2AABEE`, `0xFF229AF0`, `0xFF7EC8FF`, `0xFF1565C0`,
   `0xFF93C5FD`, `0xFF3390EC`), zero AI-slop slate hexes, zero unallowed emoji spam, and 100%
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

OWNED_CRLF_TEMPLATES = (
    "ColgramMenuChrome.java",
    "ColgramUiKit.java",
    "ColgramSettingsActivity.java",
    "ColgramNewsFeedActivity.java",
    "ColgramBroadcastActivity.java",
    "ColgramVersionsActivity.java",
)

OWNED_LF_TEMPLATES = (
    "ColgramGuideSheet.java",
    "ColgramGuideStageView.java",
)

ALL_OWNED_TEMPLATES = OWNED_CRLF_TEMPLATES + OWNED_LF_TEMPLATES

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
    "ColgramBroadcastActivity.java": (
        'String fallback = !TextUtils.isEmpty(emoticon) ? emoticon : "\\uD83D\\uDE00";',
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


class TestCg39TgMotionContracts(unittest.TestCase):

    def test_01_strict_eol_hygiene_and_syntax(self):
        for name in OWNED_CRLF_TEMPLATES:
            p = TEMPLATES / name
            self.assertTrue(p.is_file(), f"Missing {p}")
            raw = p.read_bytes()
            crlf = raw.count(b"\r\n")
            bare_lf = raw.count(b"\n") - crlf
            self.assertFalse(crlf > 0 and bare_lf > 0, f"Mixed EOL in {name}: crlf={crlf}, lf={bare_lf}")
            if os.name == "nt":
                self.assertGreater(crlf, 0, f"{name} must be pure CRLF on Windows")
                self.assertEqual(bare_lf, 0, f"{name} contains bare LF bytes")

        lf_paths = [TEMPLATES / n for n in OWNED_LF_TEMPLATES] + [pathlib.Path(__file__)]
        for p in lf_paths:
            self.assertTrue(p.is_file(), f"Missing {p}")
            raw = p.read_bytes()
            crlf = raw.count(b"\r\n")
            bare_lf = raw.count(b"\n") - crlf
            self.assertEqual(crlf, 0, f"{p.name} must be pure LF (found {crlf} CRLF)")
            self.assertGreater(bare_lf, 0, f"{p.name} appears empty")

        targets = [str(TEMPLATES / n) for n in ALL_OWNED_TEMPLATES]
        proc = subprocess.run(
            [sys.executable, "-B", str(SCRIPTS / "colgram-check.py"), "--syntax", *targets],
            cwd=str(REPO),
            capture_output=True,
            text=True,
        )
        self.assertEqual(
            proc.returncode,
            0,
            f"colgram-check.py --syntax failed:\n{proc.stdout}\n{proc.stderr}",
        )

    def test_02_menu_chrome_motion_kit_hero_pulse_and_section_pop(self):
        chrome = _read(TEMPLATES / "ColgramMenuChrome.java")
        for sym in (
            "public static final class Motion",
            "public static boolean isMotionAllowed(Context ctx)",
            "public static void cancelViewAnimations(View v)",
            "public static void playHeroEntrance(View hero)",
            "public static void playSectionIconPop(RecyclerView recyclerView)",
            "public static void playSectionIconPop(ViewGroup container)",
            "public static void playSheetContentStagger(ViewGroup container)",
            "public static void animatePillStateChange(View pill, boolean active)",
            "public static void animateStepCrossfade(View container, Runnable swapContent)",
            "public static void attachPremiumRipple(View v, int accentColor)",
            "public void setLivePulse(boolean active, int accentColor)",
            "public static int resolveThemeAccentFallback(boolean dark)",
            "public static int resolveReadableAccent(int raw, int bg, double minContrast)",
            "PowerManager",
            "isPowerSaveMode()",
            "onViewDetachedFromWindow",
            "OvershootInterpolator(ICON_POP_OVERSHOOT)",
            "ICON_POP_START_SCALE = 0.84f",
            "ICON_POP_STAGGER_MS = 18L",
            "ICON_POP_OVERSHOOT = 1.35f",
        ):
            self.assertIn(sym, chrome, f"ColgramMenuChrome.java missing: {sym}")

        # Sectioned-list entrance keeps outer rows stationary while popping inner squircle tiles
        attach_fn = _extract_method_body(chrome, "public static void attachDynamicListAnimations(")
        self.assertIn("if (listView.hasSections())", attach_fn)
        self.assertIn("view.setAlpha(1f);", attach_fn)
        self.assertNotIn("view.getAlpha() < 1f", attach_fn)
        self.assertIn("Motion.playHeroEntrance(view)", attach_fn)
        self.assertIn("Motion.popSquircleIcon(icon, pos)", attach_fn)
        self.assertIn("Motion.playSectionIconPop(listView)", attach_fn)

        # Squircle gradient harmonizes blue for both Cyber and custom accents (e.g. Red/Crimson)
        grad_fn = _extract_method_body(chrome, "public static int[] resolveSquircleGradient(int rawAccent)")
        self.assertIn("ColgramDesignConfig.getAccentColor()", grad_fn)
        self.assertIn("isWarmRedHue(themeAccent)", grad_fn)

        # HeroBannerCell livePulse cleans up on detach
        detach_fn = _extract_method_body(chrome, "protected void onDetachedFromWindow()")
        # Find HeroBannerCell's onDetachedFromWindow specifically
        hero_src = chrome[chrome.index("public static final class HeroBannerCell"):]
        hero_detach = _extract_method_body(hero_src, "protected void onDetachedFromWindow()")
        self.assertIn("ValueAnimator a = livePulseAnim;", hero_detach)
        self.assertIn("livePulseAnim = null;", hero_detach)
        self.assertIn("a.removeAllUpdateListeners();", hero_detach)
        self.assertIn("a.cancel();", hero_detach)

    def test_03_uikit_bypass_shield_pulse_sheets_and_koliti_tip_banner(self):
        uikit = _read(TEMPLATES / "ColgramUiKit.java")
        for sym in (
            "public static final class BypassShieldPulseView extends View",
            "public static final int STATE_CONNECTED = 0;",
            "public static final int STATE_CONNECTING = 1;",
            "public static final int STATE_IDLE = 2;",
            "public void setState(int newState, int color)",
            "public void stopAnimations()",
            "ColgramMenuChrome.canRunRichMotion(",
            "ColgramMenuChrome.Motion.isMotionAllowed(",
            "ColgramMenuChrome.Motion.playSheetContentStagger(root)",
            "ColgramMenuChrome.resolveReadableAccent(",
            "public static LinearLayout createKolitiTipBanner(Context ctx, String tipText, Runnable onOpenGuide)",
            "public static final class KolitiTipBannerCell extends FrameLayout",
        ):
            self.assertIn(sym, uikit, f"ColgramUiKit.java missing: {sym}")

        # Verify BypassShieldPulseView lifecycle cleanup & zero allocations in onDraw
        shield_src = uikit[
            uikit.index("public static final class BypassShieldPulseView") :
            uikit.index("public static final class LiveTelemetryCardView")
        ]
        for hook in (
            "protected void onAttachedToWindow()",
            "protected void onDetachedFromWindow()",
            "protected void onVisibilityChanged(",
            "protected void onWindowVisibilityChanged(int visibility)",
            "stopAnimations();",
        ):
            self.assertIn(hook, shield_src, f"BypassShieldPulseView missing lifecycle hook: {hook}")

        shield_draw = _extract_method_body(shield_src, "protected void onDraw(Canvas canvas)")
        for alloc in ("new Paint(", "new RectF(", "new Path(", "new LinearGradient("):
            self.assertNotIn(alloc, shield_draw, f"BypassShieldPulseView.onDraw must not allocate: {alloc}")

        # LiveTelemetryCardView mounts BypassShieldPulseView and stops it on detach
        telem_src = uikit[
            uikit.index("public static final class LiveTelemetryCardView") :
            uikit.index("public static LinearLayout createKolitiTipBanner(")
        ]
        self.assertIn("private final BypassShieldPulseView shieldPulseView;", telem_src)
        self.assertIn("shieldPulseView.setState(shieldState, pillColor);", telem_src)
        self.assertIn("shieldPulseView.stopAnimations();", telem_src)

    def test_04_flagship_menus_motion_and_contextual_koliti_hints(self):
        settings = _read(TEMPLATES / "ColgramSettingsActivity.java")
        for sym in (
            "hero.setLivePulse(",
            "ColgramMenuChrome.Motion.playHeroEntrance(hero)",
            "ColgramMenuChrome.Motion.playSectionIconPop(listView)",
            "ColgramUiKit.KolitiTipBannerCell",
            "getCategoryKolitiTip()",
        ):
            self.assertIn(sym, settings, f"ColgramSettingsActivity.java missing: {sym}")

        news = _read(TEMPLATES / "ColgramNewsFeedActivity.java")
        for sym in (
            "private View segmentActiveIndicator;",
            "private GradientDrawable segmentActiveIndicatorBg;",
            "private ValueAnimator segmentSlideAnim;",
            "updateSlidingSegmentIndicator(",
            "ColgramMenuChrome.Motion.animatePillStateChange(",
            "ColgramMenuChrome.resolveThemeAccentFallback(",
            "ColgramUiKit.createKolitiTipBanner(",
            "searchGuideBtn",
            "ColgramGuideSheet.GUIDE_NEWS",
            '"Для Вас"',
            '"Добавлены"',
        ):
            self.assertIn(sym, news, f"ColgramNewsFeedActivity.java missing: {sym}")
        news_destroy = _extract_method_body(news, "public void onFragmentDestroy()")
        self.assertIn("segmentSlideAnim.cancel()", news_destroy)

        broadcast = _read(TEMPLATES / "ColgramBroadcastActivity.java")
        for sym in (
            "ColgramMenuChrome.Motion.playHeroEntrance(hero)",
            "hero.setLivePulse(",
            "ColgramMenuChrome.Motion.playSectionIconPop(listView)",
            "class CampaignPulseDotView extends View",
            "ROW_KOLITI_TIP",
            "ColgramUiKit.KolitiTipBannerCell",
            "SavedCampaignRowCell",
            "handleChatQuickPauseAction(",
            "setCampaignPausedState(",
        ):
            self.assertIn(sym, broadcast, f"ColgramBroadcastActivity.java missing: {sym}")
        self.assertEqual(broadcast.count("executor.execute("), 1, "Preserve single executor.execute call")

        versions = _read(TEMPLATES / "ColgramVersionsActivity.java")
        for sym in (
            "refreshSpinAnim",
            "syncRefreshSpinAnim()",
            "stopRefreshSpinAnim()",
            "hero.setLivePulse(",
            "ColgramMenuChrome.Motion.playHeroEntrance(hero)",
            "ColgramMenuChrome.Motion.playSectionIconPop(listView)",
            "MENU_GUIDE",
            "ColgramUiKit.KolitiTipBannerCell",
            "ColgramGuideSheet.GUIDE_UPDATES",
            "ColgramUiKit.showOtaProgressSheet(",
            "reattachActiveDownloadSheet(",
        ):
            self.assertIn(sym, versions, f"ColgramVersionsActivity.java missing: {sym}")
        self.assertEqual(versions.count("executor.execute("), 1, "Preserve single executor.execute call")
        ver_destroy = _extract_method_body(versions, "public void onFragmentDestroy()")
        self.assertIn("stopRefreshSpinAnim();", ver_destroy)

    def test_05_professor_koliti_mascot_guide_stage_and_all_11_guides(self):
        stage = _read(TEMPLATES / "ColgramGuideStageView.java")
        for sym in (
            "drawProfessorKoliti(",
            "drawKolitiSpeechBubble(",
            "resolvePointerTarget(",
            "public void setSpeechText(String text)",
            "public float getSpeechProgress()",
            "speechProgress",
            "kolitiPath",
            "tasselPath",
            "MAX_IDLE_CYCLES",
            "PowerManager",
            "ColgramOptimizer.snapshotMotionState(",
            "onDetachedFromWindow()",
            "cancelAnimator();",
            "SCENE_PREMIUM_OVERVIEW = 1001",
            "SCENE_PREMIUM_EMOJIS = 1002",
            "SCENE_PREMIUM_TRANSLATE = 1003",
            "SCENE_PREMIUM_ADBLOCK_SPEED = 1004",
            "SCENE_UPDATES_VERSIONS = 1101",
            "SCENE_UPDATES_FLAVORS = 1102",
            "SCENE_UPDATES_PARALLEL = 1103",
            "SCENE_UPDATES_AUTO = 1104",
        ):
            self.assertIn(sym, stage, f"ColgramGuideStageView.java missing: {sym}")

        stage_draw = _extract_method_body(stage, "protected void onDraw(Canvas canvas)")
        for alloc in ("new Paint(", "new RectF(", "new Path(", "new LinearGradient("):
            self.assertNotIn(alloc, stage_draw, f"ColgramGuideStageView.onDraw must not allocate: {alloc}")

        guide = _read(TEMPLATES / "ColgramGuideSheet.java")
        for sym in (
            'public static final String GUIDE_PREMIUM = "premium";',
            'public static final String GUIDE_UPDATES = "updates";',
            "public final String kolitiSpeech;",
            "stageView.setSpeechText(",
            "ColgramMenuChrome.Motion.animateStepCrossfade(",
            "ColgramMenuChrome.Motion.playSheetContentStagger(",
            "Интерактивные подсказки",
            "new ColgramPremiumActivity()",
            "new ColgramVersionsActivity()",
            "Чтобы остановить рассылку без удаления — нажмите «Пауза» в меню ⋮ чата или выключите тумблер в ColeMailer: рассылка сохранится, её можно снова включить, изменить или удалить.",
        ):
            self.assertIn(sym, guide, f"ColgramGuideSheet.java missing: {sym}")

        guide_defs = re.findall(r"new GuideSpec\(", guide)
        self.assertGreaterEqual(len(guide_defs), 11, f"Expected >= 11 guides (incl. premium & updates), got {len(guide_defs)}")

    def test_06_zero_stock_blue_leaks_zero_slop_and_valid_tg_symbols(self):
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

        self.assertEqual(blue_hits, [], "Found hardcoded stock-blue leaks:\n" + "\n".join(blue_hits))
        self.assertEqual(slate_hits, [], "Found hardcoded AI-slop slate hexes:\n" + "\n".join(slate_hits))
        self.assertEqual(emoji_hits, [], "Found unallowed emoji in UI chrome:\n" + "\n".join(emoji_hits))

        # Verify all referenced R.drawable.* and Theme.key_* exist in Telegram-Src
        tg_res = TG_SRC / "TMessagesProj/src/main/res"
        tg_theme = TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ActionBar/Theme.java"
        if not tg_res.is_dir() or not tg_theme.is_file():
            self.skipTest("Telegram-Src required for symbol verification")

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
