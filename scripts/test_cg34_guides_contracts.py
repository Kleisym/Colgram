#!/usr/bin/env python3
"""CG34 contract tests for Colgram interactive animated guides & live spotlight coachmarks."""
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
TG_SRC = REPO / "Telegram-Src"

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import cg34_guides_patches  # noqa: E402


def _read(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8")


def _make_eol_recorder(misses: list[str], rewrites: list[str]):
    def _eol_patch(path: str, old: str, new: str, label: str = "") -> bool:
        p = pathlib.Path(path)
        if not p.is_file():
            misses.append(f"MISSING {label} ({p.name})")
            return False
        raw = p.read_bytes()
        use_crlf = b"\r\n" in raw
        norm = raw.decode("utf-8", errors="ignore").replace("\r\n", "\n")
        old_norm = old.replace("\r\n", "\n")
        new_norm = new.replace("\r\n", "\n")
        if new_norm and new_norm in norm:
            return False
        if old_norm not in norm:
            misses.append(f"ANCHOR MISS: {label} ({p.name})")
            return False
        updated = norm.replace(old_norm, new_norm, 1)
        out = updated.replace("\n", "\r\n") if use_crlf else updated
        p.write_bytes(out.encode("utf-8"))
        rewrites.append(f"{p.name}: {label}")
        return True

    return _eol_patch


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
    raise AssertionError(f"Closing brace not found for: {signature_prefix}")


class Cg34GuidesContractsTest(unittest.TestCase):
    def test_pure_lf_on_new_files_and_uniform_eol_on_updated_templates(self):
        pure_lf_files = (
            TEMPLATES / "ColgramGuideStageView.java",
            TEMPLATES / "ColgramGuideSheet.java",
            TEMPLATES / "ColgramSpotlightOverlay.java",
            TEMPLATES / "ColgramLocalProfileActivity.java",
            SCRIPTS / "cg34_guides_patches.py",
            SCRIPTS / "test_cg34_guides_contracts.py",
        )
        for path in pure_lf_files:
            self.assertTrue(path.is_file(), f"Missing file: {path}")
            raw = path.read_bytes()
            crlf = raw.count(b"\r\n")
            lf_only = raw.count(b"\n") - crlf
            self.assertEqual(crlf, 0, f"{path.name} must be pure LF (found {crlf} CRLF)")
            self.assertGreater(lf_only, 0, f"{path.name} appears empty")

        for path in (
            TEMPLATES / "ColgramBroadcastActivity.java",
            TEMPLATES / "ColgramPluginsActivity.java",
        ):
            raw = path.read_bytes()
            crlf = raw.count(b"\r\n")
            lf_only = raw.count(b"\n") - crlf
            self.assertFalse(crlf > 0 and lf_only > 0, f"Mixed EOL in {path.name}: crlf={crlf} lf={lf_only}")

    def test_package_zero_video_network_and_koliti_hygiene(self):
        forbidden = (
            "MediaPlayer",
            "VideoView",
            "ExoPlayer",
            "HttpURLConnection",
            "OkHttp",
            "DownloadManager",
            ".mp4",
            ".webm",
            "http://",
            "https://",
            "import org.colgram.core.ColgramAiEngine;",
            "import org.colgram.core.ColgramNativeLlama;",
        )
        for name in cg34_guides_patches.GUIDE_TEMPLATE_FILES:
            src = _read(TEMPLATES / name)
            self.assertTrue(src.startswith("package org.telegram.ui;\n"), f"{name} wrong package header")
            for tok in forbidden:
                self.assertNotIn(tok, src, f"{name} must not depend on external video/network/Koliti token: {tok}")

    def test_stage_view_animator_lifecycle_and_all_24_scenes(self):
        src = _read(TEMPLATES / "ColgramGuideStageView.java")
        for sym in (
            "public final class ColgramGuideStageView extends View",
            "protected void onAttachedToWindow()",
            "protected void onDetachedFromWindow()",
            "protected void onVisibilityChanged(",
            "protected void onWindowVisibilityChanged(int visibility)",
            "cancelAnimator();",
            "ValueAnimator a = cycleAnimator;",
            "a.removeAllUpdateListeners();",
            "ColgramOptimizer.snapshotMotionState(",
            "ApplicationLoader.mainInterfacePaused",
            "ValueAnimator.areAnimatorsEnabled()",
            "ColgramAeroStyler.Palette.resolve(",
            "public void setPaused(boolean paused)",
            "public void stopAndRelease()",
        ):
            self.assertIn(sym, src, f"ColgramGuideStageView missing {sym}")

        scene_ids = (
            "SCENE_COLEMAILER_FOLDERS",
            "SCENE_COLEMAILER_TEMPLATE",
            "SCENE_COLEMAILER_BANG",
            "SCENE_COLEMAILER_RUN",
            "SCENE_VPN_LOCAL",
            "SCENE_VPN_SYSTEM",
            "SCENE_VPN_SUBS",
            "SCENE_VPN_ROUTING",
            "SCENE_FAKECHAT_CREATE",
            "SCENE_FAKECHAT_SWIPE",
            "SCENE_FAKECHAT_HOLD_SEND",
            "SCENE_FAKECHAT_STEALTH",
            "SCENE_PRIVACY_GHOST",
            "SCENE_PRIVACY_ANTIDELETE",
            "SCENE_PRIVACY_EDIT_HISTORY",
            "SCENE_PRIVACY_MENTIONS",
            "SCENE_PROFILE_TOGGLE",
            "SCENE_PROFILE_GIFTS",
            "SCENE_PROFILE_BADGES",
            "SCENE_PROFILE_THEME",
            "SCENE_PLUGINS_BUILTIN",
            "SCENE_PLUGINS_CATALOG",
            "SCENE_PLUGINS_INSTALL",
            "SCENE_PLUGINS_MANAGE",
        )
        for scene in scene_ids:
            self.assertIn(f"public static final int {scene} =", src)
            self.assertIn(f"case {scene}:", src)

        on_draw = _extract_method_body(src, "protected void onDraw(Canvas canvas)")
        for alloc in ("new Paint(", "new RectF(", "new Path(", "new LinearGradient("):
            self.assertNotIn(alloc, on_draw, f"ColgramGuideStageView.onDraw must not allocate: {alloc}")

    def test_guide_sheet_all_6_guides_controls_and_public_api(self):
        src = _read(TEMPLATES / "ColgramGuideSheet.java")
        for sym in (
            'public static final String GUIDE_COLEMAILER = "colemailer";',
            'public static final String GUIDE_VPN = "vpn";',
            'public static final String GUIDE_FAKECHAT = "fakechat";',
            'public static final String GUIDE_PRIVACY = "privacy";',
            'public static final String GUIDE_LOCAL_PROFILE = "local_profile";',
            'public static final String GUIDE_PLUGINS = "plugins";',
            "public static final long AUTO_ADVANCE_MS = 3500L;",
            "public static BottomSheet showGuide(BaseFragment fragment, String guideId)",
            "public static BottomSheet showGuide(Context context, BaseFragment fragment, String guideId)",
            "public static BottomSheet showGuide(Context context, BaseFragment fragment, String guideId, int initialStep)",
            "public static BottomSheet showAllGuidesHub(BaseFragment fragment)",
            "public static BottomSheet showAllGuidesHub(Context context, BaseFragment fragment)",
            "public static List<ColgramSpotlightOverlay.Step> buildSpotlightSteps(String guideId)",
            "ColgramAeroStyler.applyFlagshipSheetChrome(",
            '"Рассылка Colemailer"',
            '"Обход блокировок и VPN"',
            '"Фейк-чат (Песочница)"',
            '"Невидимка и Анти-удаление"',
            '"Локальный профиль и подарки"',
            '"Плагины Colgram"',
            '"Пошаговый показ на экране"',
            '"Шаг "',
            "stageView.stopAndRelease();",
            "ColgramSpotlightOverlay.startForGuide(",
            "ColgramBuildFlags.KOLITI_ENABLED",
        ):
            self.assertIn(sym, src, f"ColgramGuideSheet missing {sym}")

        # Verify at least the 6 original CG34 GuideSpec entries are registered in ALL_GUIDES (CG35 expands to 9+)
        guide_defs = re.findall(r"new GuideSpec\(", src)
        self.assertGreaterEqual(len(guide_defs), 6, f"Expected >= 6 GuideSpec entries, found {len(guide_defs)}")

    def test_spotlight_overlay_lifecycle_cutout_autoscroll_and_tap_through(self):
        src = _read(TEMPLATES / "ColgramSpotlightOverlay.java")
        for sym in (
            "public static final int TAG_GUIDE_KEY = 0x636f6c67;",
            "private static final int SCRIM_COLOR = 0xA8000000;",
            "Path.FillType.EVEN_ODD",
            "public static ColgramSpotlightOverlay start(BaseFragment fragment, List<Step> steps)",
            "public static ColgramSpotlightOverlay start(BaseFragment fragment, List<Step> steps, Runnable onFinish)",
            "public static ColgramSpotlightOverlay start(Activity activity, View rootScope, ActionBar actionBar,",
            "public static ColgramSpotlightOverlay startForGuide(BaseFragment fragment, String guideId)",
            "public static void dismissActive()",
            "getDecorView()",
            "KeyEvent.KEYCODE_BACK",
            "removeOnAttachStateChangeListener(hostDetachListener)",
            "removeOnGlobalLayoutListener(globalLayoutListener)",
            "protected void onDetachedFromWindow()",
            "scrollToPositionWithOffset(",
            "findActionBarMenuItem(",
            "findViewByGuideTag(",
            'wanted.startsWith("guide_")',
            "step.allowTapThrough && hitCutoutRect.contains(x, y)",
            "ColgramBuildFlags.KOLITI_ENABLED",
            '"Пропустить"',
            '"Далее"',
            '"Готово"',
        ):
            self.assertIn(sym, src, f"ColgramSpotlightOverlay missing {sym}")

        on_draw = _extract_method_body(src, "protected void onDraw(Canvas canvas)")
        for alloc in ("new Paint(", "new RectF(", "new Path("):
            self.assertNotIn(alloc, on_draw, f"ColgramSpotlightOverlay.onDraw must not allocate: {alloc}")

    def test_authorized_templates_have_guide_buttons_and_tags(self):
        cases = (
            ("ColgramBroadcastActivity.java", "ColgramGuideSheet.GUIDE_COLEMAILER", "guide_colemailer_help"),
            ("ColgramPluginsActivity.java", "ColgramGuideSheet.GUIDE_PLUGINS", "guide_plugins_help"),
            ("ColgramLocalProfileActivity.java", "ColgramGuideSheet.GUIDE_LOCAL_PROFILE", "guide_profile_help"),
        )
        for fname, guide_const, help_tag in cases:
            src = _read(TEMPLATES / fname)
            self.assertIn("R.drawable.msg_info", src, f"{fname} missing msg_info icon")
            self.assertIn(guide_const, src, f"{fname} missing {guide_const}")
            self.assertIn("ColgramGuideSheet.showGuide(", src, f"{fname} missing ColgramGuideSheet.showGuide call")
            self.assertIn(help_tag, src, f"{fname} missing {help_tag}")
            self.assertIn("ColgramSpotlightOverlay.TAG_GUIDE_KEY", src, f"{fname} missing spotlight TAG_GUIDE_KEY")

    def test_cg34_guides_patches_sync_and_proxy_list_two_pass_idempotency(self):
        with tempfile.TemporaryDirectory() as tmp:
            fake_repo = pathlib.Path(tmp) / "Telegram-Src"
            ui_dir = fake_repo / "TMessagesProj/src/main/java/org/telegram/ui"
            ui_dir.mkdir(parents=True, exist_ok=True)

            # Sync pass 1 -> copies all 6 files; pass 2 -> 0 changes
            synced1 = cg34_guides_patches.sync_guide_templates(str(fake_repo), root_dir=str(REPO))
            self.assertEqual(
                set(synced1),
                set(cg34_guides_patches.GUIDE_TEMPLATE_FILES) | set(cg34_guides_patches.UPDATED_TEMPLATE_FILES),
            )
            synced2 = cg34_guides_patches.sync_guide_templates(str(fake_repo), root_dir=str(REPO))
            self.assertEqual(synced2, [], "Pass 2 template sync must be a no-op")

            # Patch real ProxyListActivity copy (if present) or synthetic stub and verify 2-pass idempotency & EOL
            real_proxy = TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ProxyListActivity.java"
            proxy_copy = ui_dir / "ProxyListActivity.java"
            if real_proxy.is_file():
                shutil.copy2(real_proxy, proxy_copy)
            else:
                proxy_copy.write_text(
                    "package org.telegram.ui;\n"
                    "public class ProxyListActivity {\n"
                    "    private static final int MENU_DELETE = 0;\n"
                    "    private static final int MENU_SHARE = 1;\n"
                    "    void init() {\n"
                    "        ColgramMenuChrome.styleActionBar(actionBar);\n"
                    "        switch (id) {\n"
                    "                    case MENU_DELETE:\n"
                    "                        break;\n"
                    "        }\n"
                    "    }\n"
                    "        @Override\n"
                    "        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {\n"
                    "            switch (holder.getItemViewType()) {\n"
                    "                default: break;\n"
                    "            }\n"
                    "        }\n"
                    "}\n",
                    encoding="utf-8",
                )

            orig_bytes = proxy_copy.read_bytes()
            orig_had_crlf = b"\r\n" in orig_bytes
            orig_had_bare_lf = (orig_bytes.count(b"\n") - orig_bytes.count(b"\r\n")) > 0

            misses1: list[str] = []
            rewrites1: list[str] = []
            cg34_guides_patches.patch_proxy_list_activity(
                str(fake_repo), patch_file_eol=_make_eol_recorder(misses1, rewrites1)
            )
            self.assertEqual(misses1, [], f"Pass 1 misses on ProxyListActivity.java: {misses1}")
            after1 = proxy_copy.read_bytes()
            sha1 = hashlib.sha256(after1).hexdigest()
            after1_txt = after1.decode("utf-8")
            for marker in (
                "COLGRAM_MENU_GUIDE = 94",
                "COLGRAM_PROXY_GUIDE_MENU = 1",
                "ColgramGuideSheet.showGuide(ProxyListActivity.this, ColgramGuideSheet.GUIDE_VPN)",
                "COLGRAM_PROXY_GUIDE_TAGS = 1",
                "guide_vpn_system",
            ):
                self.assertIn(marker, after1_txt)

            # EOL style strictly preserved (no mixed EOL introduced)
            crlf1 = after1.count(b"\r\n")
            lf1 = after1.count(b"\n") - crlf1
            if orig_had_crlf and not orig_had_bare_lf:
                self.assertEqual(lf1, 0, "Patch introduced bare LF into CRLF ProxyListActivity.java")
            elif orig_had_bare_lf and not orig_had_crlf:
                self.assertEqual(crlf1, 0, "Patch introduced CRLF into LF ProxyListActivity.java")

            # Pass 2 strictly no-op (0 rewrites, identical SHA-256, clean EOL)
            misses2: list[str] = []
            rewrites2: list[str] = []
            changed2 = cg34_guides_patches.patch_proxy_list_activity(
                str(fake_repo), patch_file_eol=_make_eol_recorder(misses2, rewrites2)
            )
            self.assertFalse(changed2, "Pass 2 ProxyListActivity patch must be idempotent no-op")
            self.assertEqual(misses2, [], f"Pass 2 misses on ProxyListActivity.java: {misses2}")
            self.assertEqual(rewrites2, [], f"Pass 2 must perform 0 rewrites, got: {rewrites2}")
            after2 = proxy_copy.read_bytes()
            self.assertEqual(hashlib.sha256(after2).hexdigest(), sha1)
            self.assertEqual(after2, after1)

            # Verify patched ProxyListActivity copy passes javac syntax check
            res = subprocess.run(
                [sys.executable, "-B", str(SCRIPTS / "colgram-check.py"), "--syntax", str(proxy_copy)],
                cwd=str(REPO),
                capture_output=True,
                text=True,
                timeout=120,
            )
            self.assertEqual(res.returncode, 0, f"Patched ProxyListActivity syntax failed:\n{res.stdout}\n{res.stderr}")

    def test_cg34_guides_patches_real_anchor_rewrite_from_pre_cg34_proxy_list(self):
        with tempfile.TemporaryDirectory() as tmp:
            fake_repo = pathlib.Path(tmp) / "Telegram-Src"
            ui_dir = fake_repo / "TMessagesProj/src/main/java/org/telegram/ui"
            ui_dir.mkdir(parents=True, exist_ok=True)
            real_proxy = TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ProxyListActivity.java"
            proxy_copy = ui_dir / "ProxyListActivity.java"

            live_sha = None
            if real_proxy.is_file():
                raw_live = real_proxy.read_bytes()
                live_sha = hashlib.sha256(raw_live).hexdigest()
                use_crlf = b"\r\n" in raw_live
                norm = raw_live.decode("utf-8").replace("\r\n", "\n")
                strip_hunks = (
                    (
                        "    private static final int MENU_SHARE = 1;\n"
                        "    private static final int COLGRAM_MENU_GUIDE = 94;",
                        "    private static final int MENU_SHARE = 1;",
                        "COLGRAM_MENU_GUIDE = 94",
                    ),
                    (
                        '        simpleActionBar.setTitle(ColgramSubscriptionControls.label("Настройки подключения", "Connection Settings"));\n'
                        "        // COLGRAM_CG86_ACTIONBAR_OPAQUE = 1\n"
                        "        simpleActionBar.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));\n"
                        "        // COLGRAM_PROXY_GUIDE_MENU = 1\n"
                        "        org.telegram.ui.ActionBar.SimpleActionBarMenu colgramGuideMenu = simpleActionBar.getMenu() != null ? simpleActionBar.getMenu() : simpleActionBar.createMenu();\n"
                        "        org.telegram.ui.ActionBar.SimpleActionBarMenuItem colgramGuideBtn = colgramGuideMenu.addItem(COLGRAM_MENU_GUIDE, R.drawable.msg_info);\n"
                        '        colgramGuideBtn.setContentDescription(ColgramSubscriptionControls.label("Интерактивный гайд", "Interactive Guide"));\n'
                        '        colgramGuideBtn.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_vpn_help");',
                        '        simpleActionBar.setTitle(ColgramSubscriptionControls.label("Настройки подключения", "Connection Settings"));',
                        "// COLGRAM_PROXY_GUIDE_MENU = 1",
                    ),
                    (
                        "                    case COLGRAM_MENU_GUIDE:\n"
                        "                        ColgramGuideSheet.showGuide(ProxyListActivity.this, ColgramGuideSheet.GUIDE_VPN);\n"
                        "                        break;\n"
                        "                    case MENU_DELETE:",
                        "                    case MENU_DELETE:",
                        "case COLGRAM_MENU_GUIDE:",
                    ),
                    (
                        "        @Override\n"
                        "        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {\n"
                        "            // COLGRAM_PROXY_GUIDE_TAGS = 1\n"
                        "            String colgramGuideTag = null;\n"
                        "            if (position == colgramDpiRow) colgramGuideTag = \"guide_vpn_local\";\n"
                        "            else if (position == colgramSystemDpiRow) colgramGuideTag = \"guide_vpn_system\";\n"
                        "            else if (position == colgramSubscriptionImportRow) colgramGuideTag = \"guide_vpn_sub_import\";\n"
                        "            else if (position == callsRow) colgramGuideTag = \"guide_vpn_calls\";\n"
                        "            else if (position == useProxyRow) colgramGuideTag = \"guide_vpn_proxy\";\n"
                        "            else if (position == warpRow) colgramGuideTag = \"guide_vpn_warp\";\n"
                        "            holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, colgramGuideTag);\n"
                        "            switch (holder.getItemViewType()) {",
                        "        @Override\n"
                        "        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {\n"
                        "            switch (holder.getItemViewType()) {",
                        "// COLGRAM_PROXY_GUIDE_TAGS = 1",
                    ),
                )
                for patched_blk, pre_blk, marker in strip_hunks:
                    self.assertIn(patched_blk, norm, f"Live ProxyListActivity missing guide block for {marker}")
                    norm = norm.replace(patched_blk, pre_blk, 1)
                    self.assertNotIn(marker, norm, f"Failed to strip {marker}")
                out = norm.replace("\n", "\r\n") if use_crlf else norm
                proxy_copy.write_bytes(out.encode("utf-8"))
            else:
                use_crlf = False
                proxy_copy.write_text(
                    "package org.telegram.ui;\n"
                    "public class ProxyListActivity {\n"
                    "    private static final int MENU_DELETE = 0;\n"
                    "    private static final int MENU_SHARE = 1;\n"
                    "    void init() {\n"
                    "        ColgramMenuChrome.styleActionBar(actionBar);\n"
                    "        switch (id) {\n"
                    "                    case MENU_DELETE:\n"
                    "                        break;\n"
                    "        }\n"
                    "    }\n"
                    "        @Override\n"
                    "        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {\n"
                    "            switch (holder.getItemViewType()) {\n"
                    "                default: break;\n"
                    "            }\n"
                    "        }\n"
                    "}\n",
                    encoding="utf-8",
                )

            misses1: list[str] = []
            rewrites1: list[str] = []
            changed1 = cg34_guides_patches.patch_proxy_list_activity(
                str(fake_repo), patch_file_eol=_make_eol_recorder(misses1, rewrites1)
            )
            self.assertTrue(changed1, "Pass 1 on pre-CG34 ProxyListActivity must rewrite all 4 anchors")
            self.assertEqual(misses1, [], f"Pre-CG34 Pass 1 misses: {misses1}")
            self.assertEqual(len(rewrites1), 4, f"Expected 4 rewrites on Pass 1, got {len(rewrites1)}: {rewrites1}")

            if live_sha is not None:
                import cg86_network_warp_ui_patches  # noqa: E402
                cg86_network_warp_ui_patches._patch_proxy_list_activity(
                    str(fake_repo / "TMessagesProj/src/main/java/org/telegram/ui"),
                    _make_eol_recorder(misses1, rewrites1),
                )
                self.assertEqual(misses1, [], f"CG86 Pass 1 misses: {misses1}")

            after1 = proxy_copy.read_bytes()
            sha1 = hashlib.sha256(after1).hexdigest()
            if live_sha is not None:
                self.assertEqual(sha1, live_sha, "Pre-CG34 Pass 1 must converge identically to live ProxyListActivity")
            crlf1 = after1.count(b"\r\n")
            lf1 = after1.count(b"\n") - crlf1
            if use_crlf:
                self.assertEqual(lf1, 0, "Pre-CG34 Pass 1 introduced bare LF into CRLF ProxyListActivity")
            else:
                self.assertEqual(crlf1, 0, "Pre-CG34 Pass 1 introduced CRLF into LF ProxyListActivity")

            misses2: list[str] = []
            rewrites2: list[str] = []
            changed2 = cg34_guides_patches.patch_proxy_list_activity(
                str(fake_repo), patch_file_eol=_make_eol_recorder(misses2, rewrites2)
            )
            self.assertFalse(changed2, "Pre-CG34 Pass 2 must be strictly idempotent")
            self.assertEqual(misses2, [], f"Pre-CG34 Pass 2 misses: {misses2}")
            self.assertEqual(rewrites2, [], f"Pre-CG34 Pass 2 must perform 0 rewrites, got: {rewrites2}")
            self.assertEqual(hashlib.sha256(proxy_copy.read_bytes()).hexdigest(), sha1)


if __name__ == "__main__":
    unittest.main()
