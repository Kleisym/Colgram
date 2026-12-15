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

        # True tapered polygon geometry + mahogany handle + brass ferrule + beech shaft + ebony cap
        for token in (
            "buttBack",
            "gripFront",
            "ferruleLen",
            "wButt",
            "wGrip",
            "wFerrule",
            "wShaftStart",
            "wShaftEnd",
            "tipCapR",
            "0x36000000",   # soft drop shadow
            "0xFF5C2B14",   # mahogany / walnut handle
            "0xFF471E0C",   # handle butt end
            "0xFFD4A238",   # antique brass ferrule collar
            "0xCCF7DF8E",   # brass highlight
            "0xFFE0AC62",   # tapered honey-beech shaft
            "0xB8FFF1CC",   # wood-grain upper highlight
            "0xFF231F24",   # small dark-ebony tip cap
            "0xFFF0BE76",   # subtle small grip cuff
            "capPath.moveTo(",
            "capPath.lineTo(",
            "capPath.close()",
        ):
            self.assertIn(token, fn, f"drawRealProfessorKoliti missing realistic pointer element: {token}")

        # Verify shaft tapers cleanly (start wider than tip) and tip cap stays <= 2.5dp
        m_start = re.search(r"wShaftStart\s*=\s*Math\.max\([^,]+,\s*r\s*\*\s*([0-9.]+)f\)", fn)
        m_end = re.search(r"wShaftEnd\s*=\s*Math\.max\([^,]+,\s*r\s*\*\s*([0-9.]+)f\)", fn)
        m_tip = re.search(r"tipCapR\s*=\s*Math\.max\([^,]+,\s*r\s*\*\s*([0-9.]+)f\)", fn)
        self.assertIsNotNone(m_start)
        self.assertIsNotNone(m_end)
        self.assertIsNotNone(m_tip)
        self.assertGreater(float(m_start.group(1)), float(m_end.group(1)) * 2.0)
        # Overlay uses r = 30dp, StageView uses r = 22: r * factor <= 2.5dp
        self.assertLessEqual(30.0 * float(m_tip.group(1)), 2.5)

        # Old toy paw ball and 3-layer neon bullseye must be completely gone
        for banned in ("pawR", "beaconBase", "0xFFF5B72F);\n                c.drawCircle(tipX", "0xFFFFFFFF);\n                c.drawCircle(tipX"):
            self.assertNotIn(banned, fn, f"Old toy pointer artifact still present: {banned}")

        # Zero per-frame allocations
        for alloc in ("new Paint(", "new RectF(", "new Path(", "new LinearGradient("):
            self.assertNotIn(alloc, fn)

    def test_03_spotlight_edge_pointer_and_clean_card(self):
        overlay = _read(TEMPLATES / "ColgramSpotlightOverlay.java")
        on_draw = _extract_method_body(overlay, "protected void onDraw(Canvas canvas)")
        self.assertIn("resolveCutoutEdgeTarget(", on_draw)
        self.assertIn("pointerTargetScratch", on_draw)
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
