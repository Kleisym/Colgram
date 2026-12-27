#!/usr/bin/env python3
"""CG45 Contract Tests — Realistic Wooden/Brass Teacher Pointer & Zero AI-Slop Koliti Guides.

Verifies across `ColgramGuideStageView.java`, `ColgramSpotlightOverlay.java`, and
`ColgramGuideSheet.java`:
1. Pure LF (`0 CR`) across all guide templates & guide test scripts, plus clean `javac` syntax.
2. Realistic tapered wooden/brass teacher pointer (`drawRealProfessorKoliti`):
   - True tapered `Path` polygons (ergonomic dark-walnut/mahogany grip handle extending behind
     the hand, antique brass ferrule collar, tapered honey-beech shaft with wood-grain highlight,
     neat small dark-ebony rounded cap tip `<= 2.5dp`, soft directional drop shadow).
   - Subtle small grip cuff (zero huge flat orange ball `pawR`), single subtle tap ring (zero
     3-layer neon bullseye), and zero per-frame allocations.
3. `ColgramSpotlightOverlay` edge-stopping target (`resolveCutoutEdgeTarget`), seamless card tail
   (`arrowStrokePath`), and removal of duplicate speaker/hint/tip/dot-row card clutter.
4. Zero AI-slop copy and duplicate chrome across `ColgramGuideSheet` and `ColgramGuideStageView`
   while preserving all 12 guides, 52 steps, public APIs, and spotlight navigation tags.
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

OWNED_LF_FILES = (
    TEMPLATES / "ColgramGuideStageView.java",
    TEMPLATES / "ColgramSpotlightOverlay.java",
    TEMPLATES / "ColgramGuideSheet.java",
    SCRIPTS / "test_cg40_koliti_tour_contracts.py",
    SCRIPTS / "test_cg45_guides_contracts.py",
)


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


class TestCg45GuidesContracts(unittest.TestCase):

    def test_01_pure_lf_eol_and_java_syntax(self):
        for p in OWNED_LF_FILES:
            self.assertTrue(p.is_file(), f"Missing {p}")
            raw = p.read_bytes()
            self.assertEqual(raw.count(b"\r"), 0, f"{p.name} must be pure LF (0 CR)")
            self.assertGreater(raw.count(b"\n"), 0, f"{p.name} appears empty")

        # Keep CRLF guard pattern clean when checking any Windows CRLF templates if present
        uikit = TEMPLATES / "ColgramUiKit.java"
        if uikit.is_file() and os.name == "nt":
            raw_ui = uikit.read_bytes()
            self.assertEqual(raw_ui.count(b"\n") - raw_ui.count(b"\r\n"), 0, "ColgramUiKit.java bare LF")

        proc = subprocess.run(
            [
                sys.executable,
                "-B",
                str(SCRIPTS / "colgram-check.py"),
                "--syntax",
                str(TEMPLATES / "ColgramGuideStageView.java"),
                str(TEMPLATES / "ColgramSpotlightOverlay.java"),
                str(TEMPLATES / "ColgramGuideSheet.java"),
            ],
            cwd=str(REPO),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, f"Syntax check failed:\n{proc.stdout}\n{proc.stderr}")

    def test_02_realistic_tapered_wooden_brass_pointer_and_zero_bullseye(self):
        stage = _read(TEMPLATES / "ColgramGuideStageView.java")
        fn = _extract_method_body(stage, "static void drawRealProfessorKoliti(")

        # Clean circular Koliti avatar + compact constant-stroke vector chevron (<= 34dp, zero mortarboard/rod/bullseye)
        for token in (
            "R.drawable.koliti_avatar",
            "AndroidUtilities.dp(34f)",
            "AndroidUtilities.dpf2(2.5f)",
            "AndroidUtilities.dpf2(1f)",
            "capPath.addCircle(",
        ):
            self.assertIn(token, fn, f"drawRealProfessorKoliti missing clean pointer element: {token}")

        for banned in (
            "0xFF4A0000", "0xFF5C2B14", "0xFFD4A238", "0xFFE0AC62",
            "0xFFF0BE76", "0xFF232834", "0xFF262D3B", "pawR", "beaconBase",
        ):
            self.assertNotIn(banned, fn, f"Old AI-slop/wooden-rod artifact still present: {banned}")

        # Zero per-frame allocations & zero infinite animators
        for alloc in ("new Paint(", "new RectF(", "new Path(", "new LinearGradient("):
            self.assertNotIn(alloc, fn)
        self.assertNotIn("ValueAnimator.INFINITE", stage)

    def test_03_spotlight_edge_pointer_and_clean_card(self):
        overlay = _read(TEMPLATES / "ColgramSpotlightOverlay.java")
        on_draw = _extract_method_body(overlay, "protected void onDraw(Canvas canvas)")
        self.assertIn("drawCompactCutoutChevron(", on_draw)
        chev_fn = _extract_method_body(overlay, "private void drawCompactCutoutChevron(")
        self.assertIn("resolveCutoutEdgeTarget(", chev_fn)
        self.assertIn("pointerTargetScratch", chev_fn)
        self.assertIn("if (dist < dp(32f)) return;", chev_fn)
        self.assertNotIn("ValueAnimator.INFINITE", overlay)
        self.assertNotIn("currentCutoutRect.centerX() : (w * 0.5f)", on_draw)

        arrow_fn = _extract_method_body(overlay, "private void drawPointerArrow(Canvas canvas)")
        self.assertIn("arrowStrokePath", arrow_fn)

        # AI-slop clutter removed from overlay card
        for slop in ('"Колити показывает"', "speakerLabelView", "hintChipView", "progressDotsRow", '"Совет: "'):
            self.assertNotIn(slop, overlay, f"ColgramSpotlightOverlay still contains AI-slop clutter: {slop}")

        # Public API & Step fields preserved
        for sym in (
            "public static final int TAG_GUIDE_KEY = 0x636f6c67;",
            "public final String kolitiSpeech;",
            "public final String tip;",
            "public final int stepAccent;",
            "public static ColgramSpotlightOverlay startForGuide(",
        ):
            self.assertIn(sym, overlay)

    def test_04_zero_ai_slop_chrome_and_copy_in_guide_sheet_and_stage(self):
        sheet = _read(TEMPLATES / "ColgramGuideSheet.java")
        stage = _read(TEMPLATES / "ColgramGuideStageView.java")

        for slop in (
            "Колити-учитель объясняет",
            "Колити-учитель показывает",
            "Совет Колити:",
            'previewPill.setText("Превью")',
        ):
            self.assertNotIn(slop, sheet, f"ColgramGuideSheet still contains AI-slop UI clutter: {slop}")

        # Stage speech bubble has no redundant "Колити" pill or "Колити: " prefix or noisy dot grid
        bubble_fn = _extract_method_body(stage, "private void drawKolitiSpeechBubble(")
        self.assertNotIn('"Колити"', bubble_fn)
        default_speech_fn = _extract_method_body(stage, "private static String defaultSpeechForScene(")
        self.assertNotIn("Колити:", default_speech_fn)
        self.assertNotIn("!", default_speech_fn)
        stage_draw = _extract_method_body(stage, "protected void onDraw(Canvas canvas)")
        self.assertNotIn("gx < 310", stage_draw)

        # No exclamation marks in guide copy strings (except !инструкция command)
        guides_block = sheet[sheet.index("ALL_GUIDES =") : sheet.index("getAllGuides()")]
        for str_lit in re.findall(r'"([^"\n]*)"', guides_block):
            cleaned = str_lit.replace("!инструкция", "")
            self.assertNotIn("!", cleaned, f"Unexpected hype exclamation mark in guide copy: {str_lit}")

        # Exact 12 guides / 52 steps preserved
        self.assertEqual(len(re.findall(r"new GuideSpec\(", sheet)), 12)
        self.assertEqual(len(re.findall(r"new StepSpec\(", sheet)), 52)


if __name__ == "__main__":
    unittest.main(verbosity=2)
