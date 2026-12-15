#!/usr/bin/env python3
"""CG44 Engineer 1 Contract Tests — Rapid Back-Button Crash Fixes, Cold-Phone Blur/Motion
Optimization, and Unified Traffic/Battery Settings UX.
"""
from __future__ import annotations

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
TG_SRC = REPO / "Telegram-Src"

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import backnav_patches as bp

OWNED_LF_FILES = (
    SCRIPTS / "backnav_patches.py",
    TEMPLATES / "ColgramGuideSheet.java",
    TEMPLATES / "ColgramSpotlightOverlay.java",
    TEMPLATES / "ColgramGuideStageView.java",
    pathlib.Path(__file__).resolve(),
)

OWNED_CRLF_TEMPLATES = (
    "ColgramGlobalOrbController.java",
    "ColgramVideoWallpaperView.java",
    "ColgramNewsFeedActivity.java",
    "ColgramMenuChrome.java",
    "ColgramUiKit.java",
    "ColgramSettingsActivity.java",
)

ALL_PATCHED_TG_RELS = (
    "TMessagesProj/src/main/java/org/telegram/ui/IntroActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/ActionBar/ActionBarLayout.java",
    "TMessagesProj/src/main/java/org/telegram/ui/ActionBar/BaseFragment.java",
    "TMessagesProj/src/main/java/org/telegram/ui/MainTabsActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Components/ViewPagerFixed.java",
    "TMessagesProj/src/main/java/org/telegram/ui/PhotoViewer.java",
    "TMessagesProj/src/main/java/org/telegram/ui/LoginActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/TwoStepVerificationSetupActivity.java",
)


def _read(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8")


def _extract_method(src: str, signature_prefix: str) -> str:
    idx = src.find(signature_prefix)
    if idx < 0:
        raise AssertionError(f"Missing signature: {signature_prefix}")
    brace = src.find("{", idx)
    if brace < 0:
        raise AssertionError(f"Missing opening brace for: {signature_prefix}")
    depth = 0
    for i in range(brace, len(src)):
        ch = src[i]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return src[idx : i + 1]
    raise AssertionError(f"Unclosed brace for: {signature_prefix}")


def _make_recorder(misses: list[str]):
    def _eol_patch(filepath: str, target: str, replacement: str, description: str = "") -> bool:
        p = pathlib.Path(filepath)
        if not p.is_file():
            misses.append(f"MISSING:{description}")
            return False
        raw = p.read_text(encoding="utf-8", errors="ignore")
        nl = "\r\n" if "\r\n" in raw else "\n"
        norm = raw.replace("\r\n", "\n")
        t_norm = target.replace("\r\n", "\n")
        r_norm = replacement.replace("\r\n", "\n")
        if r_norm in norm:
            return True
        if t_norm not in norm:
            misses.append(description or p.name)
            return False
        p.write_text(norm.replace(t_norm, r_norm, 1).replace("\n", nl), encoding="utf-8", newline="")
        return True

    return _eol_patch


class TestCg44BackUiThermalContracts(unittest.TestCase):
    def test_01_eol_hygiene_and_template_syntax(self):
        for p in OWNED_LF_FILES:
            self.assertTrue(p.is_file(), f"Missing {p}")
            raw = p.read_bytes()
            self.assertEqual(0, raw.count(b"\r"), f"{p.name} must stay pure LF (0 CR)")
            self.assertGreater(raw.count(b"\n"), 0, f"{p.name} appears empty")

        for name in OWNED_CRLF_TEMPLATES:
            p = TEMPLATES / name
            self.assertTrue(p.is_file(), f"Missing {p}")
            raw = p.read_bytes()
            crlf = raw.count(b"\r\n")
            bare_lf = raw.count(b"\n") - crlf
            self.assertFalse(crlf > 0 and bare_lf > 0, f"Mixed EOL in {name}")
            if os.name == "nt":
                self.assertGreater(crlf, 0, f"{name} must stay pure CRLF on Windows")
                self.assertEqual(0, bare_lf, f"{name} must have 0 bare LF on Windows")

        template_paths = [
            str(TEMPLATES / "ColgramGuideSheet.java"),
            str(TEMPLATES / "ColgramSpotlightOverlay.java"),
            str(TEMPLATES / "ColgramGuideStageView.java"),
            *(str(TEMPLATES / n) for n in OWNED_CRLF_TEMPLATES),
        ]
        proc = subprocess.run(
            [sys.executable, "-B", str(SCRIPTS / "colgram-check.py"), "--syntax", *template_paths],
            cwd=str(REPO),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, f"Template syntax check failed:\n{proc.stdout}\n{proc.stderr}")

    @unittest.skipUnless((TG_SRC / "TMessagesProj").is_dir(), "Telegram-Src required for patcher syntax & idempotency check")
    def test_02_backnav_patches_two_pass_idempotency_and_patched_java_syntax(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = pathlib.Path(tmp) / "Telegram-Src"
            copied_paths: list[str] = []
            for rel in ALL_PATCHED_TG_RELS:
                dst = repo / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(TG_SRC / rel, dst)
                copied_paths.append(str(dst))

            misses: list[str] = []
            rec = _make_recorder(misses)
            bp.apply(str(repo), None, rec)
            self.assertEqual([], misses, f"Pass 1 misses: {misses}")
            snap1 = {rel: (repo / rel).read_bytes() for rel in ALL_PATCHED_TG_RELS}

            bp.apply(str(repo), None, rec)
            self.assertEqual([], misses, f"Pass 2 misses: {misses}")
            snap2 = {rel: (repo / rel).read_bytes() for rel in ALL_PATCHED_TG_RELS}
            self.assertEqual(snap1, snap2, "backnav_patches.py must be strictly 2-pass idempotent")

            for rel in ALL_PATCHED_TG_RELS:
                raw = snap1[rel]
                crlf = raw.count(b"\r\n")
                bare_lf = raw.count(b"\n") - crlf
                self.assertFalse(crlf > 0 and bare_lf > 0, f"Mixed EOL in patched {rel}")

            abl = (repo / "TMessagesProj/src/main/java/org/telegram/ui/ActionBar/ActionBarLayout.java").read_text(encoding="utf-8")
            self.assertIn("fragmentsStack.size() >= 2 ? fragmentsStack.get(fragmentsStack.size() - 2) : null;", abl)
            self.assertIn("if (!fragment.isFinished) {\n            fragment.setFinishing(true);", abl.replace("\r\n", "\n"))
            self.assertNotIn("fragment.isFinished()", abl)

            bf = (repo / "TMessagesProj/src/main/java/org/telegram/ui/ActionBar/BaseFragment.java").read_text(encoding="utf-8")
            self.assertIn("final INavigationLayout parentLayoutRef = getParentLayout();", bf)
            self.assertIn("parentLayoutRef != null && parentLayoutRef.getLastFragment() == this", bf)

            launch = (repo / "TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java").read_text(encoding="utf-8")
            self.assertIn("if (onBackInvokedCallback instanceof OnBackInvokedCallback)", launch)
            self.assertIn("unregisterOnBackInvokedCallback((OnBackInvokedCallback) onBackInvokedCallback);", launch)
            self.assertGreaterEqual(launch.count("if (isFinishing() || isDestroyed() || finished)"), 4)
            self.assertIn("else if (actionBarLayout != null)", launch)
            self.assertIn("fragment.setFinishing(true);\n                fragment.onFragmentDestroy();", launch.replace("\r\n", "\n"))

            dialogs = (repo / "TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java").read_text(encoding="utf-8")
            self.assertIn("rightSlidingDialogContainer != null && rightSlidingDialogContainer.hasFragment()", dialogs)
            self.assertIn("dialogStoriesCell != null && dialogStoriesCell.isFullExpanded()", dialogs)
            self.assertIn("if (fragmentSearchField != null && fragmentSearchField.editText != null)", dialogs)
            self.assertIn("// colgram-cg44-dialogs-folder-back", dialogs)

            vp = (repo / "TMessagesProj/src/main/java/org/telegram/ui/Components/ViewPagerFixed.java").read_text(encoding="utf-8")
            self.assertIn("if (viewPages[0] == null || viewPages[1] == null)", vp)
            self.assertIn("private boolean canceled;", vp)
            self.assertIn("public void onAnimationCancel(Animator animation)", vp)
            self.assertIn("if (manualScrolling != null) {\n            manualScrolling.cancel();", vp.replace("\r\n", "\n"))

            pv = (repo / "TMessagesProj/src/main/java/org/telegram/ui/PhotoViewer.java").read_text(encoding="utf-8")
            self.assertIn("if (parentActivity == null || parentActivity.isFinishing() || parentActivity.isDestroyed())", pv)
            self.assertIn("colgramUnregisterBackInvokedCallback();", pv)

            proc = subprocess.run(
                [sys.executable, "-B", str(SCRIPTS / "colgram-check.py"), "--syntax", *copied_paths],
                cwd=str(REPO),
                capture_output=True,
                text=True,
            )
            self.assertEqual(proc.returncode, 0, f"Patched Telegram-Src syntax failed:\n{proc.stdout}\n{proc.stderr}")

    def test_03_guide_sheet_lifecycle_and_newsfeed_blur_media_contracts(self):
        guide = _read(TEMPLATES / "ColgramGuideSheet.java")
        self.assertIn("private static boolean isValidActivity(Activity act)", guide)
        self.assertIn("private static boolean isValidFragment(BaseFragment fragment)", guide)
        player_fn = _extract_method(guide, "private static BottomSheet openGuidePlayerSheet(")
        hub_fn = _extract_method(guide, "private static BottomSheet openGuidesHubSheet(")
        launch_fn = _extract_method(guide, "private static void launchLiveSpotlightOnScreen(")
        self.assertIn("if (!isValidActivity(act)) return null;", player_fn)
        self.assertIn("if (!isValidActivity(act)) return null;", hub_fn)
        self.assertGreaterEqual(launch_fn.count("isValidFragment("), 3)

        news = _read(TEMPLATES / "ColgramNewsFeedActivity.java")
        clear_fn = _extract_method(news, "public void clearViews()")
        for tok in ("uiHandler.removeCallbacksAndMessages(null);", "iBlur3Capture = null;", "segmentSlideAnim.cancel();"):
            self.assertIn(tok, clear_fn)
        back_fn = _extract_method(news, "public boolean onBackPressed(boolean invoked)")
        self.assertIn("clearSearchQuery();", back_fn)
        self.assertIn("return false;", back_fn)

        blur_fn = _extract_method(news, "private void blur3_InvalidateBlurNow()")
        self.assertIn("!SharedConfig.chatBlurEnabled()", blur_fn)
        self.assertIn("computeBlurStateHash(", news)
        self.assertIn("ColgramOptimizer.shouldUseLowPowerUiMotion(", news)
        self.assertIn("ColgramOptimizer.getUiMotionFrameIntervalMs(", news)
        self.assertIn("lastBlurStateHash", news)

        bind_media = _extract_method(news, "private static void bindMediaToImageView(")
        self.assertIn("ColgramTrafficSaver.getMode(iv.getContext()) == org.colgram.core.ColgramTrafficSaver.MODE_OFF", bind_media)
        self.assertIn('bindMediaToImageView(singleMediaView, item, "400_320", mediaPlaceholderBg, compactMode);', news)
        self.assertIn('bindMediaToImageView(collageViews[i], post.mediaItems.get(i), "240_200", mediaPlaceholderBg, compactMode);', news)

    def test_04_ui_motion_thermal_wallpaper_and_settings_unification(self):
        chrome = _read(TEMPLATES / "ColgramMenuChrome.java")
        rich_fn = _extract_method(chrome, "public static boolean canRunRichMotion(Context ctx)")
        self.assertIn("ColgramPowerGuard.isThermalThrottled(ctx)", rich_fn)
        self.assertIn("ColgramPowerGuard.shouldThrottle(ctx)", rich_fn)
        self.assertIn("ColgramOptimizer.shouldUseLowPowerUiMotion(ctx)", rich_fn)
        self.assertEqual(len(re.findall(r"ValueAnimator\.areAnimatorsEnabled\(\)", chrome)), 2)

        typing_cls = chrome[chrome.index("public static final class TypingWaveView") : chrome.index("public static final class HeroBannerCell")]
        self.assertIn("lastFrameStepMs", typing_cls)
        self.assertIn("ColgramOptimizer.getUiMotionFrameIntervalMs(", typing_cls)

        hero_cls = chrome[chrome.index("public static final class HeroBannerCell") :]
        self.assertIn("lastPulseFrameMs", hero_cls)
        self.assertIn("ColgramOptimizer.getUiMotionFrameIntervalMs(", hero_cls)

        uikit = _read(TEMPLATES / "ColgramUiKit.java")
        self.assertEqual(len(re.findall(r"ValueAnimator\.areAnimatorsEnabled\(\)", uikit)), 1)
        self.assertIn("lastShimmerFrameMs", uikit)
        self.assertIn("lastPulseFrameMs", uikit)
        self.assertIn("REFRESH_INTERVAL_THROTTLED_MS = 6000L;", uikit)
        self.assertIn("ColgramOptimizer.getUiMotionFrameIntervalMs(", uikit)

        ov = _read(TEMPLATES / "ColgramSpotlightOverlay.java")
        self.assertIn("lastPulseFrameMs", ov)
        self.assertIn("ColgramPowerGuard.isThermalThrottled(", ov)
        self.assertIn("ColgramOptimizer.shouldUseLowPowerUiMotion(", ov)

        stage = _read(TEMPLATES / "ColgramGuideStageView.java")
        self.assertIn("lastStageFrameMs", stage)
        self.assertIn("ColgramPowerGuard.isThermalThrottled(", stage)
        self.assertIn("ColgramOptimizer.shouldUseLowPowerUiMotion(", stage)

        orb = _read(TEMPLATES / "ColgramGlobalOrbController.java")
        self.assertEqual(len(re.findall(r"ValueAnimator\.areAnimatorsEnabled\(\)", orb)), 1)
        self.assertIn("ColgramOptimizer.shouldUseLowPowerUiMotion(activity)", orb)
        self.assertIn("ColgramOptimizer.getUiMotionFrameIntervalMs(activity)", orb)

        wp = _read(TEMPLATES / "ColgramVideoWallpaperView.java")
        should_play = _extract_method(wp, "private boolean shouldBePlaying()")
        self.assertIn("ColgramPowerGuard.isPowerSaveMode(ctx)", should_play)
        self.assertIn("ColgramPowerGuard.isThermalThrottled(ctx)", should_play)
        self.assertIn("ColgramPowerGuard.shouldThrottle(ctx)", should_play)
        self.assertIn("ColgramOptimizer.shouldUseLowPowerUiMotion(ctx)", should_play)

        settings = _read(TEMPLATES / "ColgramSettingsActivity.java")
        update_rows = _extract_method(settings, "private void updateRows()")
        self.assertIn("trafficSaverModeRow = rowCount++;", update_rows)
        self.assertIn("trafficSaverAntiDeleteRow = rowCount++;", update_rows)
        self.assertNotIn("dataSaverModeRow = rowCount++;", update_rows)
        picker_fn = _extract_method(settings, "private void showTrafficSaverModePicker()")
        self.assertIn('"Умная экономия батареи и трафика"', picker_fn)
        self.assertIn("ColgramTrafficSaver.setMode(act, idx);", picker_fn)
        self.assertIn("ColgramOptimizer.setEcoMode(act, idx);", picker_fn)
        self.assertIn("NETWORK_STATE_POLL_THROTTLED_MS = 8000L;", settings)
        self.assertIn("ApplicationLoader.mainInterfacePaused", settings)


if __name__ == "__main__":
    unittest.main()
