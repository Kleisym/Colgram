#!/usr/bin/env python3
"""CG41 Engineer 4 Contract Tests — API 24-25 Crash Fixes, Spotlight Loop Fix,
Searchable Koliti Hub & Full UI/UX Polish.

Verifies across all 12 owned Java templates:
1. Strict EOL purity (exact existing EOL preserved: pure LF on LF templates & this test;
   uniform EOL and pure CRLF on Windows guarded by `if os.name == "nt":` on CRLF templates)
   and clean javac syntax via `scripts/colgram-check.py --syntax`.
2. P0 API 24-25 `NoSuchMethodError` guards around `ValueAnimator.areAnimatorsEnabled()` at all
   4 sites (`ColgramMenuChrome.java`, `ColgramUiKit.java`, `ColgramGlobalOrbController.java`),
   `ColgramBottomBarController` null-guarded `showCallsTab` + multi-touch `activePointerId`,
   and `ColgramCallRoutes.hasVpn()` `try/catch (Throwable)`.
3. P0/P1 `ColgramSpotlightOverlay` infinite 60-120Hz layout/animator storm kill (`1f` delta guard,
   conditional `setLayoutParams` with `lp.width = cardW`, coalesced `globalLayoutListener`),
   safe-viewport intersection check (`scrollRecyclerCentered`), bidirectional smart scan, and
   API 33+ `OnBackInvokedCallback` cleanup.
4. P1 `ColgramGuideSheet` searchable Hub IME fix (`new BottomSheet(act, true, rp)`, weighted
   `ScrollView`, `hideKeyboard(searchInput)` in `cleanup`, `hubTitle` `ellipsize=END` + `weight=1f`),
   scrollable Guide Player Sheet (`playerScroll`), monotonic top-to-bottom step ordering for
   `GUIDE_VPN`, `GUIDE_PREMIUM`, `GUIDE_UPDATES`, `GUIDE_BATTERY_BACKUP`, and context-aware
   `GUIDE_FAKECHAT` spotlight steps.
5. P1 mis-targeted spotlight tags fixed (`guide_news_help`, `guide_updates_download` guarded by
   `row.title.startsWith("Проверить")`, `guide_infinite_storage` unique to `infiniteStorageRow`)
   and zero per-frame String allocations / UTF-16 surrogate pair safety in `ColgramGuideStageView`.
6. P1/P2 OTA background minimize (`«Свернуть»` + `«Отменить загрузку»`, outside-tap/Back does
   not cancel, `rebuildRows()` on start), `ColgramNewsFeedActivity` standalone header layout,
   in-place customization sheet refresh, Light-mode circular ripple, `ColgramPremiumActivity`
   `CATEGORY_PRIVACY` link + real layered launcher icon picker, `ColgramSettingsActivity`
   unified guides, accurate expander counts (15/3/2/9), updated copy, one-shot `playSectionIconPop`,
   and `SpringAnimation` detach/dismiss cleanup in `ColgramUiKit` & `ColgramMenuChrome`.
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

OWNED_LF_TEMPLATES = (
    "ColgramSpotlightOverlay.java",
    "ColgramGuideSheet.java",
    "ColgramGuideStageView.java",
)

OWNED_CRLF_TEMPLATES = (
    "ColgramMenuChrome.java",
    "ColgramUiKit.java",
    "ColgramGlobalOrbController.java",
    "ColgramBottomBarController.java",
    "ColgramSettingsActivity.java",
    "ColgramNewsFeedActivity.java",
    "ColgramPremiumActivity.java",
    "ColgramVersionsActivity.java",
    "ColgramCallRoutes.java",
)

ALL_OWNED_TEMPLATES = OWNED_LF_TEMPLATES + OWNED_CRLF_TEMPLATES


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


class TestCg41UiKolitiContracts(unittest.TestCase):

    def test_01_eol_hygiene_and_java_syntax(self):
        for name in OWNED_LF_TEMPLATES:
            p = TEMPLATES / name
            self.assertTrue(p.is_file(), f"Missing {p}")
            raw = p.read_bytes()
            self.assertEqual(raw.count(b"\r"), 0, f"{name} must stay pure LF")
            self.assertGreater(raw.count(b"\n"), 0, f"{name} appears empty")

        self_raw = pathlib.Path(__file__).read_bytes()
        self.assertEqual(self_raw.count(b"\r"), 0, "test_cg41_ui_koliti_contracts.py must be pure LF")

        for name in OWNED_CRLF_TEMPLATES:
            p = TEMPLATES / name
            self.assertTrue(p.is_file(), f"Missing {p}")
            raw = p.read_bytes()
            crlf = raw.count(b"\r\n")
            bare_lf = raw.count(b"\n") - crlf
            self.assertFalse(crlf > 0 and bare_lf > 0, f"Mixed EOL in {name}: crlf={crlf}, bare_lf={bare_lf}")
            if os.name == "nt":
                self.assertGreater(crlf, 0, f"{name} must stay pure CRLF on Windows")
                self.assertEqual(bare_lf, 0, f"{name} contains bare LF on Windows")

        proc = subprocess.run(
            [sys.executable, "-B", str(SCRIPTS / "colgram-check.py"), "--syntax", *(str(TEMPLATES / n) for n in ALL_OWNED_TEMPLATES)],
            cwd=str(REPO),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, f"Java syntax check failed:\n{proc.stdout}\n{proc.stderr}")

    def test_02_p0_api24_animator_guards_bottombar_npe_pointer_and_callroutes(self):
        # All 4 ValueAnimator.areAnimatorsEnabled() sites guarded with Build.VERSION.SDK_INT < 26
        for name, expected_count in (
            ("ColgramMenuChrome.java", 2),
            ("ColgramUiKit.java", 1),
            ("ColgramGlobalOrbController.java", 1),
        ):
            src = _read(TEMPLATES / name)
            all_calls = re.findall(r"ValueAnimator\.areAnimatorsEnabled\(\)", src)
            guarded = re.findall(
                r"Build\.VERSION\.SDK_INT\s*<\s*26\s*\|\|\s*ValueAnimator\.areAnimatorsEnabled\(\)",
                src,
            )
            self.assertEqual(len(all_calls), expected_count, f"{name}: unexpected areAnimatorsEnabled count")
            self.assertEqual(len(guarded), expected_count, f"{name}: unguarded ValueAnimator.areAnimatorsEnabled()")

        # ColgramBottomBarController: null-guarded showCallsTab + activePointerId multi-touch tracking
        bb = _read(TEMPLATES / "ColgramBottomBarController.java")
        attach_fn = _extract_method_body(bb, "public void attach(")
        dyn_fn = _extract_method_body(bb, "public void onDynamicTabsUpdated()")
        guard_expr = "activity != null && activity.getUserConfig() != null && activity.getUserConfig().showCallsTab"
        self.assertIn(guard_expr, attach_fn)
        self.assertIn(guard_expr, dyn_fn)
        self.assertNotIn("= activity.getUserConfig().showCallsTab;", attach_fn)
        self.assertNotIn("= activity.getUserConfig().showCallsTab;", dyn_fn)
        for tok in (
            "activePointerId = MotionEvent.INVALID_POINTER_ID",
            "ev.getPointerId(0)",
            "ev.findPointerIndex(activePointerId)",
            "MotionEvent.ACTION_POINTER_UP",
            "onSecondaryPointerUp(ev)",
        ):
            self.assertIn(tok, bb, f"ColgramBottomBarController missing multi-touch token: {tok}")

        # ColgramCallRoutes.hasVpn wrapped in try/catch (Throwable)
        cr = _read(TEMPLATES / "ColgramCallRoutes.java")
        has_vpn = _extract_method_body(cr, "private static boolean hasVpn(Context context)")
        self.assertIn("if (context == null) return false;", has_vpn)
        self.assertIn("try {", has_vpn)
        self.assertIn("catch (Throwable", has_vpn)

    def test_03_p0_p1_spotlight_infinite_loop_kill_safe_viewport_and_smart_scan(self):
        ov = _read(TEMPLATES / "ColgramSpotlightOverlay.java")

        # Global layout listener coalesced cleanly (48ms debounce)
        self.assertIn("pendingResolveTask == null", ov)
        self.assertIn("mainHandler.postDelayed(pendingLayoutDebounce, 48L);", ov)
        self.assertIn("scheduleResolveCurrentStep(0L, false);", ov)

        # Cutout morph skips unchanged rects (< 1f on all 4 edges)
        resolve_fn = _extract_method_body(ov, "private void resolveAndPositionTarget(boolean allowAutoScroll)")
        self.assertIn("Math.abs(nextRectScratch.left - targetCutoutRect.left) < 1f", resolve_fn)
        self.assertIn("Math.abs(nextRectScratch.top - targetCutoutRect.top) < 1f", resolve_fn)
        self.assertIn("Math.abs(nextRectScratch.right - targetCutoutRect.right) < 1f", resolve_fn)
        self.assertIn("Math.abs(nextRectScratch.bottom - targetCutoutRect.bottom) < 1f", resolve_fn)
        self.assertIn("if (!cutoutUnchanged)", resolve_fn)

        # Safe-viewport intersection check & bidirectional scan
        self.assertIn("rawT < safeTop || rawB > safeBottom", resolve_fn)
        self.assertIn("scrollRecyclerCentered(rv, adapterPos);", resolve_fn)
        self.assertIn("int dir = scanDirection < 0 ? -1 : 1;", resolve_fn)
        self.assertIn("scanDirection = -dir;", resolve_fn)

        # positionFloatingCard only calls setLayoutParams when topMargin or width changed, and sets lp.width = cardW
        pos_fn = _extract_method_body(ov, "private void positionFloatingCard(RectF cutout)")
        self.assertGreaterEqual(pos_fn.count("if (lp.topMargin != nextTop || lp.width != cardW)"), 2)
        self.assertGreaterEqual(pos_fn.count("lp.width = cardW;"), 2)
        self.assertEqual(pos_fn.count("cardContainer.setLayoutParams(lp);"), 2)

        # API 33+ predictive back callback registered & unregistered
        self.assertIn("OnBackInvokedCallback", ov)
        self.assertIn("registerOnBackInvokedCallback(", ov)
        self.assertIn("unregisterOnBackInvokedCallback(", ov)

    def test_04_p1_koliti_guides_hub_ime_player_scroll_monotonic_steps_and_stage_zero_alloc(self):
        sheet = _read(TEMPLATES / "ColgramGuideSheet.java")

        # Hub sheet focusable=true for IME + flexible weight ScrollView + hideKeyboard in cleanup + ellipsize hubTitle
        hub_fn = _extract_method_body(sheet, "private static BottomSheet openGuidesHubSheet(")
        self.assertIn("new BottomSheet(act, true, rp)", hub_fn)
        self.assertNotIn("new BottomSheet(act, false, rp)", hub_fn)
        self.assertIn("hubTitle.setEllipsize(TextUtils.TruncateAt.END);", hub_fn)
        self.assertIn("LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0)", hub_fn)
        self.assertIn("LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f, 0, 0, 0, 12)", hub_fn)
        self.assertIn("AndroidUtilities.hideKeyboard(searchInput);", hub_fn)

        # Player sheet wraps stage + controls + infoCard in ScrollView (weight=1f) with bottom CTA pinned
        player_fn = _extract_method_body(sheet, "private static BottomSheet openGuidePlayerSheet(")
        self.assertIn("new BottomSheet(act, false, rp)", player_fn)
        self.assertIn("ScrollView playerScroll = new ScrollView(act);", player_fn)
        self.assertIn("root.addView(playerScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f,", player_fn)
        self.assertIn("playerBody.addView(stageWrap,", player_fn)
        self.assertIn("playerBody.addView(controlsRow,", player_fn)
        self.assertIn("playerBody.addView(infoCard,", player_fn)

        # Monotonic top-to-bottom step ordering in ALL_GUIDES
        guides_block = sheet[sheet.index("ALL_GUIDES =") : sheet.index("getAllGuides()")]
        guide_chunks = guides_block.split("new GuideSpec(")[1:]
        by_id: dict[str, list[str]] = {}
        for chunk in guide_chunks:
            m = re.search(r"\b(GUIDE_[A-Z_]+)\b", chunk)
            self.assertIsNotNone(m)
            by_id[m.group(1)] = re.findall(r'"(guide_[a-z0-9_]+)"', chunk)

        self.assertEqual(
            by_id["GUIDE_VPN"],
            ["guide_vpn_calls", "guide_vpn_warp", "guide_vpn_system", "guide_vpn_local", "guide_vpn_sub_import"],
        )
        self.assertEqual(
            by_id["GUIDE_PREMIUM"],
            ["guide_premium_hub", "guide_premium_stickers", "guide_premium_speed", "guide_premium_tags", "guide_premium_translate"],
        )
        self.assertEqual(
            by_id["GUIDE_UPDATES"],
            ["guide_updates_flavor", "guide_updates_auto", "guide_updates_download", "guide_updates_list"],
        )
        self.assertEqual(
            by_id["GUIDE_BATTERY_BACKUP"],
            ["guide_files_hub", "guide_infinite_storage", "guide_battery_bg", "guide_settings_backup"],
        )

        # Context-aware GUIDE_FAKECHAT spotlight overload
        self.assertIn("public static List<ColgramSpotlightOverlay.Step> buildSpotlightSteps(String guideId, BaseFragment fragment)", sheet)
        self.assertIn('"ColgramFakeChatListActivity".equals(cls)', sheet)
        self.assertIn('"guide_fakechat_send".equals(tag)', sheet)

        # ColgramGuideStageView cached speech lines & surrogate-pair guard
        stage = _read(TEMPLATES / "ColgramGuideStageView.java")
        bubble_fn = _extract_method_body(stage, "private void drawKolitiSpeechBubble(")
        self.assertIn("Character.isHighSurrogate(", bubble_fn)
        self.assertIn("cachedSpeechVisibleLen", bubble_fn)
        self.assertIn("cachedSpeechLine1", bubble_fn)
        self.assertNotIn(".trim()", bubble_fn)

    def test_05_p1_mis_targeted_spotlight_tags_fixed(self):
        news = _read(TEMPLATES / "ColgramNewsFeedActivity.java")
        self.assertIn('searchGuideBtn.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_news_help");', news)
        self.assertNotIn('searchGuideBtn.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_news_translate");', news)
        # Real TranslatePromptBannerRow keeps guide_news_translate
        self.assertIn('setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_news_translate");', news)

        versions = _read(TEMPLATES / "ColgramVersionsActivity.java")
        self.assertIn('row.actionId == ACTION_CHECK_NOW && row.title != null && row.title.startsWith("Проверить")', versions)
        self.assertNotIn("else if (row.actionId == ACTION_CHECK_NOW || row.actionId == ACTION_OPEN_ACTIVE_DOWNLOAD)", versions)

        settings = _read(TEMPLATES / "ColgramSettingsActivity.java")
        self.assertIn('else if (position == infiniteStorageRow) {\n                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_infinite_storage");', settings.replace("\r\n", "\n"))
        self.assertNotIn("position == infiniteStorageRow || position == storageCapRow || position == cloudVaultRow", settings)

    def test_06_p1_p2_ota_minimize_news_premium_settings_and_spring_cleanup(self):
        # OTA background minimize without cancelling on outside-tap/Back
        uikit = _read(TEMPLATES / "ColgramUiKit.java")
        ota_fn = _extract_method_body(uikit, "public static ProgressSheetHandle showOtaProgressSheet(")
        self.assertNotIn("sheet.setOnCancelListener(", ota_fn)
        self.assertIn('"Свернуть"', ota_fn)
        self.assertIn('"Отменить загрузку"', ota_fn)
        self.assertIn("sheet.setCanceledOnTouchOutside(true);", ota_fn)

        versions = _read(TEMPLATES / "ColgramVersionsActivity.java")
        dl_fn = _extract_method_body(versions, "private void downloadAndInstall(Row row)")
        self.assertIn("rebuildRows();", dl_fn)
        ver_create = _extract_method_body(versions, "public View createView(Context context)")
        self.assertNotIn("listView.post(() -> {", ver_create)

        # NewsFeed standalone header layout, in-place sheet refresh, Light-mode circular ripple
        news = _read(TEMPLATES / "ColgramNewsFeedActivity.java")
        self.assertIn("LinearLayout standaloneRow = new LinearLayout(context);", news)
        self.assertIn("isDarkChrome ? 0x28FFFFFF : 0x1A000000", news)
        self.assertIn("ColgramAeroStyler.Palette.resolve(resourceProvider).dark ? 0x28FFFFFF : 0x1A000000", news)
        cust_fn = _extract_method_body(news, "private void showCustomizationSheet(boolean focusChannelPicker)")
        self.assertNotIn("showCustomizationSheet(focusChannelPicker);", cust_fn)
        self.assertIn("populateChannelRowsRef[0].run();", cust_fn)

        # PremiumActivity ghostHubRow -> CATEGORY_PRIVACY & layered launcher icon picker
        prem = _read(TEMPLATES / "ColgramPremiumActivity.java")
        self.assertIn("ColgramSettingsActivity.forCategory(ColgramSettingsActivity.CATEGORY_PRIVACY)", prem)
        self.assertNotIn("presentFragment(new ColgramSettingsActivity());", prem)
        picker_fn = _extract_method_body(prem, "private void showLauncherIconPicker()")
        self.assertIn("icon.background", picker_fn)
        self.assertIn("icon.foreground", picker_fn)
        self.assertIn("setClipToOutline(true)", picker_fn)
        self.assertIn("bgIv.setColorFilter(null)", picker_fn)
        self.assertIn("fgIv.setColorFilter(null)", picker_fn)
        self.assertNotIn("ColgramUiKit.showChoiceSheet(", picker_fn)

        # SettingsActivity unified guides, accurate dynamic/matched expander counts, fresh copy, no double-post
        settings = _read(TEMPLATES / "ColgramSettingsActivity.java").replace("\r\n", "\n")
        self.assertIn("case CATEGORY_TOOLS: return ColgramGuideSheet.GUIDE_BATTERY_BACKUP;", settings)
        self.assertIn("case CATEGORY_ABOUT: return ColgramGuideSheet.GUIDE_UPDATES;", settings)
        self.assertNotIn("case CATEGORY_TOOLS: return ColgramGuideSheet.GUIDE_FAKECHAT;", settings)
        self.assertNotIn("case CATEGORY_ABOUT: return ColgramGuideSheet.GUIDE_BATTERY_BACKUP;", settings)
        self.assertNotIn("Скрывает индикаторы песочницы", settings)
        self.assertNotIn("9 гайдов, 36 сцен", settings)
        self.assertNotIn('"Colgram CG35"', settings)
        self.assertNotIn('"Что нового в CG35"', settings)
        self.assertNotIn('"Что нового в Colgram CG35"', settings)
        settings_create = _extract_method_body(settings, "public View createView(Context context)")
        self.assertNotIn("listView.post(() -> {", settings_create)

        # Verify expander counts match exact rowCount++ counts inside updateRows()
        upd = _extract_method_body(settings, "private void updateRows()")
        for flag, expected_n in (
            ("networkAdvancedExpanded", 16),
            ("privacyAdvancedExpanded", 9),
            ("storageAdvancedExpanded", 3),
            ("toolsAdvancedExpanded", 2),
        ):
            m = re.search(rf"if \({flag}\) \{{(.*?)\}}", upd, re.DOTALL)
            self.assertIsNotNone(m, f"Missing {flag} block in updateRows()")
            actual_n = len(re.findall(r"=\s*rowCount\+\+;", m.group(1)))
            self.assertEqual(actual_n, expected_n, f"{flag} row count mismatch: {actual_n} != {expected_n}")
        self.assertIn("int networkAdvCount = 16;", settings)
        self.assertIn("int privacyAdvCount = 9;", settings)
        self.assertIn("int storageAdvCount = 3;", settings)
        self.assertIn("int toolsAdvCount = 2;", settings)

        # SpringAnimation cancellation on dismiss/detach in ColgramUiKit & ColgramMenuChrome
        self.assertIn("void cancelEnterSprings()", uikit)
        self.assertIn("card.cancelEnterSprings();", uikit)
        chrome = _read(TEMPLATES / "ColgramMenuChrome.java")
        spring_fn = _extract_method_body(chrome, "public static void attachSpringPress(View target)")
        self.assertIn("addOnAttachStateChangeListener(", spring_fn)
        self.assertIn("springPair[0].cancel();", spring_fn)
        self.assertIn("springPair[1].cancel();", spring_fn)
        pop_fn = _extract_method_body(chrome, "public static void playSectionIconPop(ViewGroup container)")
        self.assertIn("TAG_SECTION_POP_DONE", pop_fn)


if __name__ == "__main__":
    unittest.main(verbosity=2)
