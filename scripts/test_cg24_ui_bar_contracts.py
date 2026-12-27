"""Contract & isolated 2-pass patcher tests for CG24 WS-2 (Mini-App Float Fix, News Tab, Storage/Traffic 3A-3I)."""
from __future__ import annotations

import os
from pathlib import Path
import shutil
import sys
import tempfile
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
TEMPLATES = SCRIPTS / "templates"
CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
TG_SRC = ROOT / "Telegram-Src"

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import bottom_bar_patches
import cg24_miniapp_traffic_patches
import update_upstream


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


def _make_eol_patcher(misses: list[str], rewrites: list[str]):
    def _patch(filepath: str, target: str, replacement: str, description: str = "") -> bool:
        raw = Path(filepath).read_bytes()
        crlf = b"\r\n" in raw
        norm = raw.decode("utf-8", errors="ignore").replace("\r\n", "\n")
        t_norm = target.replace("\r\n", "\n")
        r_norm = replacement.replace("\r\n", "\n")
        if r_norm in norm:
            return True
        if (
            description == "DownloadController.isColgramStoryTrafficBlocked wire CG35 ColgramTrafficSaver story gate"
            and "// colgram-cg47-readonly-story-poll" in norm
        ):
            return True
        if (
            description == "StoriesController.preloadStory block and meter story preloads via ColgramTrafficSaver"
            and "// colgram-cg47-dedupe-story-blocked" in norm
        ):
            return True
        if t_norm not in norm:
            misses.append(description or filepath)
            return False
        updated = norm.replace(t_norm, r_norm, 1)
        if updated != norm:
            out = updated.replace("\n", "\r\n") if crlf else updated
            Path(filepath).write_bytes(out.encode("utf-8"))
            rewrites.append(filepath)
        return True

    return _patch


def _extract_method(src: str, signature_prefix: str) -> str:
    idx = src.index(signature_prefix)
    brace_open = src.index("{", idx)
    depth = 0
    for pos in range(brace_open, len(src)):
        ch = src[pos]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return src[idx : pos + 1]
    raise AssertionError(f"Unclosed brace for {signature_prefix}")


class Cg24UiBarStorageContractsTest(unittest.TestCase):
    def test_01_ws2_mirrors_byte_identical_and_crlf_pure(self):
        core_files = [
            "ColgramBottomBarPolicy.java",
            "ColgramUnlimitedMemory.java",
            "ColgramStorageCapEnforcer.java",
            "ColgramShieldConfig.java",
        ]
        template_files = [
            "ColgramNewsFeedActivity.java",
            "ColgramBottomBarController.java",
            "ColgramBottomBarConfig.java",
            "ColgramFloatWindowManager.java",
            "ColgramFilesActivity.java",
            "ColgramQuickBarView.java",
            "ColgramSettingsActivity.java",
        ]
        pairs = [
            (CORE / name, TG_SRC / "colgram-core/src/main/java/org/colgram/core" / name)
            for name in core_files
        ] + [
            (TEMPLATES / name, TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui" / name)
            for name in template_files
        ]

        for src, dst in pairs:
            self.assertTrue(src.is_file(), f"Missing source: {src}")
            if (TG_SRC / "TMessagesProj").is_dir():
                self.assertTrue(dst.is_file(), f"Missing mirror: {dst}")
                self.assertEqual(src.read_bytes(), dst.read_bytes(), f"Mirror drift: {src} != {dst}")
            raw = src.read_bytes()
            crlf_c = raw.count(b"\r\n")
            lf_only = raw.count(b"\n") - crlf_c
            self.assertTrue(crlf_c == 0 or lf_only == 0, f"Mixed EOL in {src}")

        for crlf_path in [TEMPLATES / n for n in template_files] + [SCRIPTS / "apply-patches.py"]:
            raw = crlf_path.read_bytes()
            crlf_c = raw.count(b"\r\n")
            lf_only = raw.count(b"\n") - crlf_c
            self.assertTrue(crlf_c == 0 or lf_only == 0, f"Mixed EOL in {crlf_path}")
            if os.name == "nt":
                self.assertGreater(crlf_c, 0, f"{crlf_path} must be CRLF pure")
                self.assertEqual(0, lf_only, f"{crlf_path} contains bare LF")

    def test_02_news_feed_and_bottom_bar_contracts(self):
        news = _read(TEMPLATES / "ColgramNewsFeedActivity.java")
        for sym in (
            "extends BaseFragment",
            "MainTabsActivity.TabFragmentDelegate",
            "hasMainTabs",
            "onParentScrollToTop()",
            "ChatObject.isChannelAndNotMegaGroup",
            "TL_messages_getHistory",
            "safeExecute(",
            "RejectedExecutionException",
            "ThemeDescription.ThemeDescriptionDelegate",
        ):
            self.assertIn(sym, news, sym)
        for forbidden in ("Toast.makeText", "AlertDialog.Builder", "ColgramAi", "ColgramKoliti"):
            self.assertNotIn(forbidden, news, f"Forbidden token in ColgramNewsFeedActivity: {forbidden}")

        ctrl = _read(TEMPLATES / "ColgramBottomBarController.java")
        self.assertIn("resolveActiveSlotsForDuplicatePositions(", ctrl)
        self.assertIn("onDynamicTabsUpdated()", ctrl)
        self.assertIn("child.getTag()", ctrl)
        self.assertNotIn("isSharedCallsSettingsLayout(", ctrl)

        cfg = _read(TEMPLATES / "ColgramBottomBarConfig.java")
        self.assertIn("applyConfig(", cfg)
        self.assertIn("showCallsTab", cfg)

    def test_03_storage_concurrency_and_settings_contracts(self):
        # 3A & 3F
        um = _read(CORE / "ColgramUnlimitedMemory.java")
        self.assertIn("targetKeepTypes[t] = KEEP_MEDIA_FOREVER;", um)
        self.assertIn("AtomicBoolean compressionRunning", um)
        self.assertIn("compressionRunning.compareAndSet(false, true)", um)
        self.assertNotIn("volatile boolean compressionRunning", um)

        # 3G
        sc = _read(CORE / "ColgramShieldConfig.java")
        self.assertIn("isDataSaverModeEnabled()", sc)
        self.assertIn("setDataSaverModeEnabled(boolean v)", sc)
        init_body = _extract_method(sc, "public static void init(Context ctx)")
        self.assertLess(init_body.index("loadAll(sp);"), init_body.index("prefs = sp;"))

        # 3B, 3E, 3I + WS-4 storage notification hook
        enf = _read(CORE / "ColgramStorageCapEnforcer.java")
        self.assertIn("captureStorageSnapshot(", enf)
        self.assertIn("ACACHE_PHASE_A_MAX_BYTES", enf)
        self.assertIn("scan.acacheFiles", enf)
        self.assertIn("ColgramPowerGuard.isCharging(ctx)", enf)
        self.assertIn("ColgramPowerGuard.isThermalThrottled(ctx)", enf)
        self.assertIn("ColgramNotificationCenter.notifyStorageEvent(", enf)
        self.assertIn('"Очистка хранилища Colgram"', enf)
        classify = _extract_method(enf, "private static void classifyFileIntoBreakdown(")
        self.assertNotIn('pathLower.contains("/files/")', classify)
        self.assertLess(classify.index('"/video/"'), classify.index('"/colgram/files/"'))

        fa = _read(TEMPLATES / "ColgramFilesActivity.java")
        self.assertIn("ColgramStorageCapEnforcer.captureStorageSnapshot(", fa)
        self.assertEqual(fa.count("bgExecutor.execute("), 1)
        self.assertEqual(fa.count("IMPORT_EXECUTOR.execute("), 1)

        csa = _read(TEMPLATES / "ColgramSettingsActivity.java")
        for sym in (
            "alwaysOnlineRow",
            "ColgramConfig.isAlwaysOnlineEnabled()",
            "contactSyncOptInRow",
            "ColgramConfig.isContactSyncOptInEnabled()",
            "accountExportImportRow",
            "ColgramAccountSwitcherHelper.showAccountExportImportSheet(this)",
            "trafficSaverModeRow",
            "ColgramTrafficSaver.getMode(",
            "colemailerBroadcastRow",
            "new ColgramBroadcastActivity()",
            "colgramNotificationsRow",
            "ColgramNotificationPrefs.formatSummary()",
            "new ColgramNotificationsActivity()",
        ):
            self.assertIn(sym, csa, sym)
        self.assertNotIn("Toast.makeText", csa)
        self.assertNotIn("AlertDialog.Builder", csa)

        ap = _read(SCRIPTS / "apply-patches.py")
        for sym in (
            "COLGRAM_MINIFLOAT_PATCH = 4",
            "isColgramFloatingPinned()",
            "activeSheets.remove(this);",
            "cg24_sync_auth_patches",
            "cg24_miniapp_traffic_patches",
            "cg24_def_mail_patches",
            "cg24_notifications_patches",
            "inject_ui_polish_patches(target_repo)",
        ):
            self.assertIn(sym, ap, sym)
        self.assertGreaterEqual(ap.count('"ColgramNewsFeedActivity.java"'), 2)
        self.assertGreaterEqual(ap.count('"ColgramBroadcastActivity.java"'), 2)
        self.assertGreaterEqual(ap.count('"ColgramNotificationsActivity.java"'), 2)

    def test_04_update_upstream_commits_fallback(self):
        self.assertEqual(update_upstream.parse_commit_update_version("update to 13.4.4 (7407)"), "13.4.4")
        self.assertIsNone(update_upstream.parse_commit_update_version("fix build typo"))

        def fake_get(url: str, timeout: int = 12):
            if "/tags?" in url:
                return [{"name": "release-11.4.2-5469"}]
            if "/commits?" in url:
                return [
                    {"sha": "7606ec2c47abcdef", "commit": {"message": "update to 13.4.4 (7407)\n"}},
                    {"sha": "1111111111abcdef", "commit": {"message": "update to 13.3.1 (7300)"}},
                ]
            raise OSError("unexpected url")

        with mock.patch.object(update_upstream, "_http_get_json", side_effect=fake_get):
            latest = update_upstream.fetch_latest_upstream_tag("DrKLO/Telegram")
            self.assertEqual(latest, "13.4.4")
            self.assertTrue(update_upstream.is_upstream_newer("12.10.6", latest))
            sha = update_upstream.fetch_tag_commit_sha("13.4.4", "DrKLO/Telegram")
            self.assertEqual(sha, "7606ec2c47abcdef")

    @unittest.skipUnless((TG_SRC / "TMessagesProj").is_dir(), "Telegram-Src required for isolated 2-pass patcher verification")
    def test_05_isolated_two_pass_idempotency_miniapp_traffic_and_bottom_bar(self):
        rel_files = [
            "TMessagesProj/src/main/java/org/telegram/ui/MainTabsActivity.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Components/glass/GlassTabView.java",
            "TMessagesProj/src/main/java/org/telegram/ui/MainTabsLayout.java",
            "TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java",
            "TMessagesProj/src/main/java/org/telegram/ui/bots/BotWebViewSheet.java",
            "TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java",
            "TMessagesProj/src/main/java/org/telegram/ui/ActionBar/BottomSheetTabsOverlay.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/DownloadController.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Stories/StoriesController.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/FileLoadOperation.java",
        ]
        with tempfile.TemporaryDirectory() as tmp:
            for rel in rel_files:
                dst = Path(tmp) / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(TG_SRC / rel, dst)

            misses1: list[str] = []
            rewrites1: list[str] = []
            p1 = _make_eol_patcher(misses1, rewrites1)
            bottom_bar_patches.apply(tmp, p1, p1)
            cg24_miniapp_traffic_patches.apply(tmp, p1, p1)
            self.assertEqual(misses1, [], f"Pass 1 misses: {misses1}")

            snap1 = {rel: (Path(tmp) / rel).read_bytes() for rel in rel_files}

            misses2: list[str] = []
            rewrites2: list[str] = []
            p2 = _make_eol_patcher(misses2, rewrites2)
            bottom_bar_patches.apply(tmp, p2, p2)
            cg24_miniapp_traffic_patches.apply(tmp, p2, p2)
            self.assertEqual(misses2, [], f"Pass 2 misses: {misses2}")
            self.assertEqual(rewrites2, [], f"Pass 2 rewrote files: {rewrites2}")
            for rel in rel_files:
                self.assertEqual((Path(tmp) / rel).read_bytes(), snap1[rel], f"Pass 2 drift in {rel}")

            # Verify News tab + GlassTabView + Mini-App + Traffic locks on patched output
            mta = snap1[rel_files[0]].decode("utf-8").replace("\r\n", "\n")
            self.assertIn("POSITION_NEWS = 1", mta)
            self.assertIn("TABS_COUNT = 6", mta)
            self.assertIn("new ColgramNewsFeedActivity(args)", mta)
            self.assertIn("NotificationCenter.appConfigUpdated", mta)
            self.assertIn("colgramBarController.onDynamicTabsUpdated()", mta)

            gtv = snap1[rel_files[1]].decode("utf-8").replace("\r\n", "\n")
            self.assertIn("COLGRAM_NEWS(TabAnimationType.STATIC, R.drawable.msg_channel)", gtv)

            bws = snap1[rel_files[4]].decode("utf-8").replace("\r\n", "\n")
            self.assertIn("public boolean isColgramFloatingPinned()", bws)
            self.assertIn("activeSheets.remove(this);", bws)
            self.assertIn("restoreAct == null || restoreAct.isFinishing() || restoreAct.isDestroyed()", bws)
            self.assertIn("windowView.requestLayout();", bws)

            la = snap1[rel_files[5]].decode("utf-8").replace("\r\n", "\n")
            self.assertIn("!sheet.isColgramFloatingPinned()", la)
            self.assertIn("ColgramFloatWindowManager.closeAll();", la)
            self.assertIn("ColgramFloatWindowManager.closeForActivity(this);", la)

            bst = snap1[rel_files[6]].decode("utf-8").replace("\r\n", "\n")
            self.assertIn("boolean dismissedAny = false;", bst)
            self.assertIn("!sheet.isColgramFloatingPinned()", bst)

            dc = snap1[rel_files[7]].decode("utf-8").replace("\r\n", "\n")
            self.assertNotIn("Math.min(600,", dc)
            self.assertIn("isColgramStoryTrafficBlocked()", dc)
            self.assertIn("ColgramPremiumConfig.isHideStoriesEnabled()", dc)
            self.assertIn("ColgramPowerGuard.isPowerSaveMode(ctx)", dc)
            self.assertIn("ColgramShieldConfig.isDataSaverModeEnabled()", dc)
            self.assertIn("getRestrictBackgroundStatus()", dc)

            sc = snap1[rel_files[8]].decode("utf-8").replace("\r\n", "\n")
            self.assertIn("loadFile(getStoryVideoDocument(currentAccount, storyItem), storyItem, FileLoader.PRIORITY_LOW, 1, true);", sc)

            flo = snap1[rel_files[9]].decode("utf-8").replace("\r\n", "\n")
            upd = _extract_method(flo, "private void updateParams()")
            for locked in (
                "TLRPC.TL_inputPeerPhotoFileLocation",
                "TLRPC.TL_inputStickerSetThumb",
                "TLRPC.TL_inputPhotoFileLocation",
                "!allowDisordererFileSave",
                "totalBytesCount < 256 * 1024",
                "if (isSmallOrThumbOrAvatar)",
                "maxDownloadRequests = 2;",
                "maxDownloadRequestsBig = 2;",
                "maxDownloadRequestsAnimation = 2;",
                "downloadChunkSize = 1024 * 128;",
                "colgramIsLargeStream ? 1024 * 512 : 1024 * 128",
                "maxDownloadRequests = colgramIsLargeStream ? 6 : 4;",
                "maxDownloadRequestsBig = colgramIsLargeStream ? 6 : 4;",
                "maxDownloadRequestsAnimation = colgramIsLargeStream ? 6 : 4;",
                "int colgramCellReqs = colgramFastCellStream ? 6 : (colgramSmartOrUltra ? 2 : 3);",
                "maxDownloadRequests = colgramCellReqs;",
                "!isPreloadVideoOperation",
                "StatsController.TYPE_ROAMING",
                "isDataSaverModeEnabled()",
            ):
                self.assertIn(locked, upd, locked)

    def test_06_mf3_theme_ui_manifest_and_ci_contracts(self):
        # 1. ColgramThemePolicy translucent scrim exemption + WCAG strongest-contrast contrastInkOn
        tp = _read(CORE / "ColgramThemePolicy.java")
        self.assertIn("whiteContrast >= darkContrast ? WHITE : 0xff101418", tp)
        self.assertIn("if ((lightDefaultColor >>> 24) < 0xee)", tp)

        # 2. NewsFeed UI-thread marshaling & unconditional pull-to-refresh reset
        news = _read(TEMPLATES / "ColgramNewsFeedActivity.java")
        fin_fn = _extract_method(news, "private void finishNetworkRefresh(")
        self.assertIn("AndroidUtilities.runOnUIThread(", fin_fn)
        self.assertIn("if (pullingDown && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL))", news)

        # 3. FloatWindowManager per-activity detach + grip contrast
        fwm = _read(TEMPLATES / "ColgramFloatWindowManager.java")
        self.assertIn("public static void closeForActivity(Activity activity)", fwm)
        self.assertIn("WeakReference<Activity>", fwm)
        self.assertIn("int bgColor = 0x55000000;", fwm)
        self.assertIn("int gripInk = ColgramThemePolicy.contrastInkOn(bgColor);", fwm)

        # 4. BottomBarConfig persistent manual Dark toggle + BottomBarController VelocityTracker recycle
        cfg = _read(TEMPLATES / "ColgramBottomBarConfig.java")
        self.assertIn("Theme.applyTheme(target, toNight);", cfg)
        self.assertIn("LaunchActivity.colgramSyncAllPanesAfterTheme(target, toNight);", cfg)
        ctrl = _read(TEMPLATES / "ColgramBottomBarController.java")
        self.assertIn("protected void onDetachedFromWindow()", ctrl)
        self.assertIn("velocityTracker.recycle();", ctrl)

        # 5. BroadcastActivity + AntiSpamActivity campaign preservation, folder dual removal, RESULT_OK, defensive copies
        bc = _read(TEMPLATES / "ColgramBroadcastActivity.java")
        self.assertIn("if (resultCode != Activity.RESULT_OK", bc)
        self.assertIn("draftInclude", bc)
        self.assertIn("draftExclude", bc)
        self.assertIn("camp.folderIds.remove(row.folderId);", bc)
        self.assertIn("camp.folderNames.remove(row.folderName);", bc)

        anti = _read(TEMPLATES / "ColgramAntiSpamActivity.java")
        self.assertIn("if (existing != null && name.equals(existing.name))", anti)
        self.assertIn("camp.folderIds.addAll(existing.folderIds);", anti)
        self.assertIn("camp.mediaPath = existing.mediaPath;", anti)

        # 6. PluginsActivity + FilesActivity + UiKit + NotificationsActivity hygiene & main-thread I/O removal
        plug = _read(TEMPLATES / "ColgramPluginsActivity.java")
        self.assertIn("if (resultCode != Activity.RESULT_OK", plug)
        self.assertIn("installedFileNamesCache", plug)
        self.assertIn("snapshotLoadedPlugins()", plug)
        self.assertEqual(plug.count("executor.execute("), 1)

        fa = _read(TEMPLATES / "ColgramFilesActivity.java")
        self.assertNotIn("pendingPickListener", fa)
        self.assertIn("setPickListener(", fa)
        self.assertIn("static final class FileEntry", fa)
        self.assertEqual(fa.count("bgExecutor.execute("), 1)
        self.assertEqual(fa.count("IMPORT_EXECUTOR.execute("), 1)

        uikit = _read(TEMPLATES / "ColgramUiKit.java")
        self.assertIn("WeakReference<BottomSheet> dismissingSheetRef", uikit)
        self.assertIn("clearDismissingSheet(", uikit)

        notif_ui = _read(TEMPLATES / "ColgramNotificationsActivity.java")
        bind_fn = _extract_method(notif_ui, "public void onBindViewHolder(")
        # Binder IPC must NOT run unconditionally at the top of onBindViewHolder before holder.getItemViewType()
        self.assertLess(
            bind_fn.index("holder.getItemViewType()"),
            bind_fn.index("hasPostNotificationsPermission("),
        )

        # 7. GlobalSearchView + AiActivity + AiChatBridge contrast, theme, no Toast, no main-thread latch
        gsv = _read(TEMPLATES / "ColgramGlobalSearchView.java")
        self.assertIn("pal.onAccentPrimary", gsv)

        ai_act = _read(TEMPLATES / "ColgramAiActivity.java")
        self.assertIn("pal.onAccentPrimary", ai_act)
        self.assertIn("ColgramAiChatBridge.cancelPendingUiRunnables();", ai_act)
        self.assertNotIn("Toast.makeText", ai_act)

        ai_br = _read(TEMPLATES / "ColgramAiChatBridge.java")
        self.assertNotIn("Toast.makeText", ai_br)
        self.assertIn("Theme.applyTheme(ti, false);", ai_br)
        self.assertIn("LaunchActivity.colgramSyncAllPanesAfterTheme(ti, false);", ai_br)
        self.assertIn("Looper.myLooper() != android.os.Looper.getMainLooper()", ai_br)
        self.assertNotIn("? 350L : 1500L", ai_br)
        self.assertIn("cancelPendingUiRunnables()", ai_br)

        # 8. apply-patches.py theme/manifest/BuildVars + koliti_split_patches miss reporting
        ap = _read(SCRIPTS / "apply-patches.py")
        for tok in (
            "def inject_cg24_theme_contrast_patches(",
            "def ensure_buildvars_proguard_keep(",
            "def strip_variant_manifest_privacy_leaks(",
            "colgramIsScrimOrOverlayBgKey",
            "colgramIsWhiteForegroundKey",
            'android:label="Import proxy (Colgram)"',
            'android:scheme="colgram"',
            "org.telegram.messenger.BuildVars",
            "org.colgram.action.ENABLE_BYPASS",
        ):
            self.assertIn(tok, ap, tok)

        import koliti_split_patches as ksp
        with tempfile.TemporaryDirectory() as tmp:
            dummy = Path(tmp) / "Dummy.java"
            dummy.write_text("class Dummy {}\n", encoding="utf-8")
            reported: list[str] = []
            ksp._patch_text_replace_eol(
                str(dummy),
                "MISSING_TARGET_SENTINEL",
                "REPLACEMENT_SENTINEL",
                "synthetic-miss-check",
                lambda p, t, r, lbl: reported.append(lbl) or False,
            )
            self.assertEqual(reported, ["synthetic-miss-check"])

        # 9. CI workflows & stray pyc cleanup
        build_yml = _read(ROOT / ".github/workflows/build-colgram.yml")
        self.assertIn("scripts/test_cg24_ui_bar_contracts.py", build_yml)
        self.assertIn("scripts/test_cg24_notifications_contracts.py", build_yml)
        self.assertIn("scripts/test_theme_repairs.py", build_yml)

        upstream_yml = _read(ROOT / ".github/workflows/upstream-check.yml")
        self.assertIn("REMOTE_SHA=", upstream_yml)
        self.assertIn("NATIVE_SYNC_OK=", upstream_yml)

        self.assertFalse(
            (ROOT / "colgram-core/src/main/assets/plugins/__pycache__/extera_compat.cpython-311.pyc").exists(),
            "Stray compiled bytecode must be deleted from plugins assets",
        )

    @unittest.skipUnless((TG_SRC / "TMessagesProj").is_dir(), "Telegram-Src required for isolated theme/manifest 2-pass test")
    def test_07_isolated_two_pass_theme_contrast_and_manifest_patches(self):
        import importlib.util

        spec = importlib.util.spec_from_file_location("apply_patches_mod", SCRIPTS / "apply-patches.py")
        ap_mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(ap_mod)

        rel_files = [
            "TMessagesProj/src/main/java/org/telegram/ui/ActionBar/Theme.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Cells/ChatMessageCell.java",
            "TMessagesProj/proguard-rules.pro",
            "TMessagesProj/src/main/AndroidManifest.xml",
        ]
        with tempfile.TemporaryDirectory() as tmp:
            for rel in rel_files:
                dst = Path(tmp) / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(TG_SRC / rel, dst)
            cfg_src = TG_SRC / "TMessagesProj/config"
            if cfg_src.is_dir():
                shutil.copytree(cfg_src, Path(tmp) / "TMessagesProj/config")

            ap_mod.PATCH_MISSES.clear()
            ap_mod.inject_cg24_theme_contrast_patches(tmp)
            ap_mod.ensure_buildvars_proguard_keep(tmp)
            ap_mod.inject_bypass_boot_and_manifest_hotfixes(tmp)
            ap_mod.normalize_variant_manifests(tmp)
            self.assertEqual(ap_mod.PATCH_MISSES, [], f"Pass 1 misses: {ap_mod.PATCH_MISSES}")

            snap1 = {rel: (Path(tmp) / rel).read_bytes() for rel in rel_files}
            theme_txt = snap1[rel_files[0]].decode("utf-8").replace("\r\n", "\n")
            cmc_txt = snap1[rel_files[1]].decode("utf-8").replace("\r\n", "\n")
            pg_txt = snap1[rel_files[2]].decode("utf-8").replace("\r\n", "\n")
            man_txt = snap1[rel_files[3]].decode("utf-8").replace("\r\n", "\n")

            self.assertIn("colgramIsScrimOrOverlayBgKey", theme_txt)
            self.assertIn("colgramIsWhiteForegroundKey", theme_txt)
            self.assertIn("colgramPaintCache.clear();", theme_txt)
            self.assertIn("colgramCustomSurfaceOverride(", theme_txt)
            self.assertIn("getThemedColor(Theme.key_chat_serviceText)", cmc_txt)
            self.assertIn("public static java.lang.String BUILD_VERSION_STRING;", pg_txt)
            self.assertIn('android:label="Import proxy (Colgram)"', man_txt)
            self.assertIn('android:scheme="colgram"', man_txt)
            self.assertNotIn("org.colgram.action.ENABLE_BYPASS", man_txt)

            # Verify variant manifests under TMessagesProj/config have privacy leaks stripped
            cfg_tmp = Path(tmp) / "TMessagesProj/config"
            if cfg_tmp.is_dir():
                for mf in cfg_tmp.rglob("AndroidManifest*.xml"):
                    m_txt = mf.read_text(encoding="utf-8", errors="ignore")
                    for leaked in (
                        "READ_PHONE_STATE",
                        "READ_PHONE_NUMBERS",
                        "SEND_SMS",
                        "READ_CALL_LOG",
                        "CALL_PHONE",
                        "com.google.android.maps.v2.API_KEY",
                        "GcmPushListenerService",
                    ):
                        self.assertNotIn(leaked, m_txt, f"{leaked} leaked in {mf}")

            # Pass 2 convergence (zero misses, zero byte drift)
            ap_mod.PATCH_MISSES.clear()
            ap_mod.inject_cg24_theme_contrast_patches(tmp)
            ap_mod.ensure_buildvars_proguard_keep(tmp)
            ap_mod.inject_bypass_boot_and_manifest_hotfixes(tmp)
            ap_mod.normalize_variant_manifests(tmp)
            self.assertEqual(ap_mod.PATCH_MISSES, [], f"Pass 2 misses: {ap_mod.PATCH_MISSES}")
            for rel in rel_files:
                self.assertEqual((Path(tmp) / rel).read_bytes(), snap1[rel], f"Pass 2 drift in {rel}")

    def test_08_cg25_news_tab_and_settings_crop_contracts(self):
        # 1. BUG 1 & BUG 2: ColgramNewsFeedActivity — no nagging refresh notice, tightened pull-to-refresh,
        #    edge-to-edge + WindowInsets top/bottom offsets, floating pullStatusBar pill, no setSections()
        news = _read(TEMPLATES / "ColgramNewsFeedActivity.java")
        fin_fn = _extract_method(news, "private void finishNetworkRefresh(")
        self.assertIn("AndroidUtilities.runOnUIThread(", fin_fn)
        self.assertNotIn("ColgramUiKit.showNotice(", fin_fn)
        self.assertNotIn("Лента обновлена", news)
        self.assertNotIn("Feed refreshed", news)

        ref_fn = _extract_method(news, "private void refreshFromNetwork(boolean manual)")
        self.assertIn("if (manual) {\n            updatePullStatusBanner(", ref_fn)

        for required in (
            "public boolean isSupportEdgeToEdge()",
            "public boolean drawEdgeNavigationBar()",
            "actionBar.setOccupyStatusBar(true);",
            "ViewCompat.setOnApplyWindowInsetsListener(rootContainer,",
            "AndroidUtilities.getDefaultWindowInsets(insets, false)",
            "ActionBar.getCurrentActionBarHeight()",
            "private float pullStartX;",
            "private float pullStartY;",
            "isTouchInsideChips(ev)",
            "Math.max(AndroidUtilities.dp(64), touchSlop * 5)",
            "dy > Math.abs(dx) * 2.0f",
            "dy < AndroidUtilities.dp(48)",
            "if (pullingDown && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL))",
            "rootContainer.addView(pullStatusBar,",
            "new DefaultItemAnimator()",
        ):
            self.assertIn(required, news, f"Missing CG25 NewsFeed fix token: {required}")
        self.assertNotIn("contentCol.addView(pullStatusBar", news)
        self.assertNotIn("ColgramMenuChrome.setupTelegramSectionsList(", news)

        # 2. BUG 3: ColgramMenuChrome — skip transforms on sectioned RecyclerListView (keep DialogsActivity intact)
        chrome = _read(TEMPLATES / "ColgramMenuChrome.java")
        attach_fn = _extract_method(chrome, "public static void attachDynamicListAnimations(")
        self.assertIn("if (listView.hasSections())", attach_fn)
        self.assertIn("view.setAlpha(1f);", attach_fn)
        self.assertNotIn("view.getAlpha() < 1f", attach_fn)
        self.assertIn("setupTelegramSectionsList(", chrome)

        # 3. BUG 3: ColgramSettingsActivity — seed lastVisibleNetworkState on resume & diff-invalidate rows
        csa = _read(TEMPLATES / "ColgramSettingsActivity.java")
        self.assertIn("private String buildVisibleNetworkState()", csa)
        self.assertIn("lastVisibleNetworkState = buildVisibleNetworkState();", csa)
        resume_fn = _extract_method(csa, "public void onResume()")
        self.assertIn("lastVisibleNetworkState = resumedNetState;", resume_fn)
        self.assertIn("uiHandler.postDelayed(refreshVisibleNetworkState, NETWORK_STATE_POLL_INTERVAL_MS);", resume_fn)
        self.assertNotIn("uiHandler.post(refreshVisibleNetworkState);", resume_fn)
        rows_block = csa[csa.index("int[] rowsToUpdate = {") : csa.index("};", csa.index("int[] rowsToUpdate = {")) + 2]
        self.assertNotIn("liveTelemetryRow", rows_block)

        # 4. BUG 3: apply-patches.py — strip attachDynamicListAnimations(listView) from SettingsActivity,
        #    while keeping DialogsActivity attachDynamicListAnimations(viewPage.listView) intact
        ap = _read(SCRIPTS / "apply-patches.py")
        self.assertIn("ColgramMenuChrome.attachDynamicListAnimations(viewPage.listView);", ap)
        settings_inj = ap.split("def settings_ai_and_anim_injector(content):", 1)[1].split("patch_file(", 1)[0]
        self.assertIn('if "ColgramMenuChrome.attachDynamicListAnimations(listView);" in content:', settings_inj)
        self.assertNotIn('if "ColgramMenuChrome.attachDynamicListAnimations(listView);" not in content:', settings_inj)

        # Isolated 2-pass verification of SettingsActivity injector on BOTH already-patched and pristine forms
        import importlib.util

        spec = importlib.util.spec_from_file_location("apply_patches_cg25", SCRIPTS / "apply-patches.py")
        ap_mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(ap_mod)

        # Verify CRLF purity on edited templates + apply-patches.py on Windows (uniform EOL on POSIX)
        for p in (
            TEMPLATES / "ColgramNewsFeedActivity.java",
            TEMPLATES / "ColgramMenuChrome.java",
            TEMPLATES / "ColgramSettingsActivity.java",
            SCRIPTS / "apply-patches.py",
        ):
            raw = p.read_bytes()
            crlf_c = raw.count(b"\r\n")
            lf_only = raw.count(b"\n") - crlf_c
            self.assertTrue(crlf_c == 0 or lf_only == 0, f"Mixed EOL in {p}")
            if os.name == "nt":
                self.assertGreater(crlf_c, 0, f"{p} must be CRLF pure")
                self.assertEqual(0, lf_only, f"{p} contains bare LF")

        # Execute the exact settings_ai_and_anim_injector logic extracted from apply-patches.py
        ns = {"CONVERGED": ap_mod.CONVERGED}
        fn_src = "if True:\n    if True:\n        def settings_ai_and_anim_injector(content):" + settings_inj
        exec(fn_src, ns)
        injector = ns["settings_ai_and_anim_injector"]

        legacy_settings = (
            '        items.add(SettingCell.Factory.of(108, 0xFFE11D48, 0xFF9F1239, R.drawable.msg_bot, "Koliti AI", "x"));\n'
            '        items.add(SettingCell.Factory.of(101, 0, 0, 0, "a", "b"));\n'
            "            case 107:\n"
            "                presentSettingFragment(new ColgramDefenderActivity());\n"
            "                break;\n"
            "            case 108:\n"
            "                presentSettingFragment(new ColgramAiActivity());\n"
            "                break;\n"
            "        listView.setClipToPadding(false);\n"
            "        ColgramMenuChrome.attachDynamicListAnimations(listView);\n"
        )
        p1 = injector(legacy_settings)
        self.assertIsInstance(p1, str)
        self.assertNotIn("ColgramMenuChrome.attachDynamicListAnimations(listView);", p1)
        self.assertIn("        listView.setClipToPadding(false);\n", p1)
        self.assertIs(injector(p1), ap_mod.CONVERGED)

        pristine_settings = (
            '        items.add(SettingCell.Factory.of(101, 0, 0, 0, "a", "b"));\n'
            "            case 107:\n"
            "                presentSettingFragment(new ColgramDefenderActivity());\n"
            "                break;\n"
            "        listView.setClipToPadding(false);\n"
        )
        q1 = injector(pristine_settings)
        self.assertIsInstance(q1, str)
        self.assertIn("SettingCell.Factory.of(108,", q1)
        self.assertIn("case 108:", q1)
        self.assertNotIn("ColgramMenuChrome.attachDynamicListAnimations(listView);", q1)
        self.assertIs(injector(q1), ap_mod.CONVERGED)

    def test_09_cg26_design_effects_and_phone_clipping_contracts(self):
        # --- Bug D1: fully disableable waves / glow / sheen / ripple / ambient effects ---
        dc = _read(CORE / "ColgramDesignConfig.java")
        for sym in (
            'KEY_MENU_EFFECTS_ENABLED = "menu_effects_enabled"',
            "public static boolean isMenuEffectsEnabled()",
            "public static void setMenuEffectsEnabled(boolean enabled)",
            "public static void applyCleanTelegramPreset()",
            '\\"menuEffectsEnabled\\": ',
            'kv.containsKey("menuEffectsEnabled")',
            "cardStyle = CARD_STYLE_CLASSIC_FLAT;",
        ):
            self.assertIn(sym, dc, f"ColgramDesignConfig missing: {sym}")

        cfg_core = _read(CORE / "ColgramConfig.java")
        mig_idx = cfg_core.index("if (!safeGetBoolean(sp, KEY_LIVE_WALLPAPER_WAVES_MIGRATED, false))")
        mig_slice = cfg_core[mig_idx : mig_idx + 420]
        self.assertNotIn("if (cur == ColgramLiveWallpaper.STYLE_OFF)", mig_slice)
        self.assertIn("if (!sp.contains(KEY_LIVE_WALLPAPER_STYLE))", mig_slice)

        studio = _read(TEMPLATES / "ColgramDesignStudioActivity.java")
        for sym in (
            '"Эффекты и волны в меню"',
            '"Фоновые волны и обои"',
            '"Чистый Telegram (без волн и эффектов)"',
            "ColgramDesignConfig.applyCleanTelegramPreset()",
            "ColgramConfig.setLiveWallpaperStyle(ColgramLiveWallpaper.STYLE_OFF)",
            "NotificationCenter.didSetNewTheme",
            "ColgramDesignConfig.isMenuEffectsEnabled()",
        ):
            self.assertIn(sym, studio, f"ColgramDesignStudioActivity missing: {sym}")
        self.assertIn(
            "ColgramMenuChrome.styleActionBar(actionBar);",
            _extract_method(studio, "public ArrayList<ThemeDescription> getThemeDescriptions()"),
        )
        self.assertNotIn("Toast.makeText", studio)
        self.assertNotIn("AlertDialog.Builder", studio)

        chrome = _read(TEMPLATES / "ColgramMenuChrome.java")
        motion_fn = _extract_method(chrome, "public static boolean canRunRichMotion(")
        self.assertIn("ColgramDesignConfig.isMenuEffectsEnabled()", motion_fn)
        attach_fn = _extract_method(chrome, "public static void attachDynamicListAnimations(")
        self.assertIn("canRunRichMotion(", attach_fn)
        self.assertIn("view.setAlpha(1f);", attach_fn)
        self.assertNotIn("view.getAlpha() < 1f", attach_fn)
        self.assertIn("cachedWavePaths", chrome)
        self.assertIn("cachedCrestPaths", chrome)
        ripple_fn = _extract_method(chrome, "private void triggerRipple(float x, float y)")
        self.assertIn("!org.colgram.core.ColgramDesignConfig.isMenuEffectsEnabled()", ripple_fn)
        self.assertIn("ColgramDesignConfig.getNeonIntensity() == 0", ripple_fn)

        aero = _read(TEMPLATES / "ColgramAeroStyler.java")
        self.assertGreaterEqual(aero.count("ColgramDesignConfig.isMenuEffectsEnabled()"), 3)

        uikit = _read(TEMPLATES / "ColgramUiKit.java")
        shimmer_fn = _extract_method(uikit, "private void syncShimmerAnim()")
        self.assertIn("ColgramDesignConfig.isMenuEffectsEnabled()", shimmer_fn)

        # --- Bug D2: adaptive / multi-line CTA buttons & collision-free 360dp-412dp rows ---
        cta_fn = _extract_method(uikit, "public static TextView makeCtaButton(Context ctx, ColgramAeroStyler.Palette pal,")
        self.assertIn("btn.setMaxLines(2);", cta_fn)
        self.assertNotIn("btn.setMaxLines(1);", cta_fn)
        self.assertIn("btn.setLineSpacing(0f, 1.05f);", cta_fn)
        self.assertIn("btn.setPadding(dp(12), dp(9), dp(12), dp(9));", cta_fn)
        self.assertIn("btn.setMinHeight(dp(CTA_HEIGHT_DP));", cta_fn)

        adapt_fn = _extract_method(uikit, "public static LinearLayout buildAdaptiveActionButtons(")
        self.assertIn("negLen > 15 || posLen > 15 || (negLen + posLen) > 26 || fontScale > 1.08f", adapt_fn)
        self.assertNotIn(", CTA_HEIGHT_DP", uikit, "Sheet buttons must use WRAP_CONTENT instead of fixed CTA_HEIGHT_DP")

        telem_fn = _extract_method(uikit, "public LiveTelemetryCardView(@NonNull Context context)")
        self.assertIn("HorizontalScrollView chipsScroll = new HorizontalScrollView(context);", telem_fn)
        self.assertIn("chipsScroll.setHorizontalScrollBarEnabled(false);", telem_fn)
        self.assertNotIn("chipsRow.addView(chipRtt, LayoutHelper.createLinear(0,", telem_fn)

        ash = _read(TEMPLATES / "ColgramAccountSwitcherHelper.java")
        for fixed in (
            "actions.addView(saveBtn, LayoutHelper.createLinear(0, 44,",
            "actions.addView(addBtn, LayoutHelper.createLinear(0, 44,",
            "backupRow.addView(fullBackupBtn, LayoutHelper.createLinear(0, 40,",
            "backupRow.addView(restoreBtn, LayoutHelper.createLinear(0, 40,",
            "root.addView(singleExportImportBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 40,",
            "btnRow.addView(expAccBtn, LayoutHelper.createLinear(0, 36,",
            "btnRow.addView(strBtn, LayoutHelper.createLinear(0, 36,",
            "importActions.addView(impFileBtn, LayoutHelper.createLinear(0, 42,",
            "importActions.addView(impStrBtn, LayoutHelper.createLinear(0, 42,",
        ):
            self.assertNotIn(fixed, ash, f"Fixed-height button leaked in ColgramAccountSwitcherHelper: {fixed}")
        self.assertIn('"Экспорт файла"', ash)
        self.assertIn("ColgramUiKit.buildAdaptiveActionButtons(", ash)
        self.assertGreaterEqual(ash.count("setMaxLines(2);"), 7)

        bb = _read(TEMPLATES / "ColgramBottomBarConfig.java")
        self.assertNotIn("createLinear(0, 34,", bb)
        self.assertNotIn("root.addView(saveBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 46))", bb)
        self.assertIn("tv.setMinHeight(dp(38));", bb)
        self.assertIn("tv.setMaxLines(2);", bb)

        qb = _read(TEMPLATES / "ColgramQuickBarView.java")
        self.assertNotIn("footerBtns.addView(hideBtn, LayoutHelper.createLinear(0, 44,", qb)
        self.assertNotIn("footerBtns.addView(saveBtn, LayoutHelper.createLinear(0, 44,", qb)
        self.assertIn("hideBtn.setMinHeight(dp(44));", qb)
        self.assertIn("saveBtn.setMinHeight(dp(44));", qb)

        ai = _read(TEMPLATES / "ColgramAiActivity.java")
        self.assertNotIn("btnRow.addView(primaryBtn, LayoutHelper.createLinear(0, 42,", ai)
        self.assertNotIn("btnRow.addView(secondaryBtn, LayoutHelper.createLinear(0, 42,", ai)
        ai_btn = _extract_method(ai, "private TextView makeButton(Context ctx, boolean primary)")
        self.assertNotIn("tv.setSingleLine(true);", ai_btn)
        self.assertIn("tv.setMaxLines(2);", ai_btn)
        self.assertIn("tv.setMinHeight(dp(42));", ai_btn)

        news = _read(TEMPLATES / "ColgramNewsFeedActivity.java")
        self.assertNotIn("LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 32,", news)
        chip_fn = _extract_method(news, "private TextView makeChip(")
        self.assertIn("tv.setMinHeight(dp(32));", chip_fn)
        self.assertIn("tv.setMaxLines(2);", chip_fn)

        csa = _read(TEMPLATES / "ColgramSettingsActivity.java")
        self.assertIn("checkCell.setColgramWrapTitle(true);", csa)
        self.assertIn("menuEffectsRow", csa)
        self.assertIn('"Эффекты и волны в меню"', csa)
        self.assertIn(
            'checkCell.setColgramWrapTitle(true);\n                        checkCell.setTextAndCheck("Кнопка «Копировать ID» в меню сообщений"',
            csa,
        )
        self.assertIn(
            'checkCell.setColgramWrapTitle(true);\n                        checkCell.setTextAndCheck("Подтверждение открытия внешних ссылок"',
            csa,
        )
        for detail_title in (
            '"Живые обои и волны чатов"',
            '"Бэкап аккаунтов и настроек (AES-256)"',
            '"Плагины: маркетплейс, exteraGram, Python"',
            '"Автоответчик и ключевые слова"',
            '"Проверка Bot API (имя и описание)"',
            '"Экономия трафика и автозагрузка"',
        ):
            self.assertIn(f"applyDetailIcon(detailCell, {detail_title}", csa)

        notif = _read(TEMPLATES / "ColgramNotificationsActivity.java")
        self.assertIn(
            'cell.setColgramWrapTitle(true);\n                    cell.setTextAndCheck("Защитник: только критичные"',
            notif,
        )
        self.assertIn(
            'cell.setColgramWrapTitle(true);\n                    cell.setTextAndCheck("Показывать текст сообщений"',
            notif,
        )
        self.assertIn('cell.setTextAndValue("Отправить тестовое уведомление", "Тест", true);', notif)
        self.assertIn('cell.setTextAndValue("Сбросить настройки уведомлений", "Сброс", false);', notif)

        fa = _read(TEMPLATES / "ColgramFilesActivity.java")
        self.assertIn('on ? "Вкл" : "Квота"', fa)
        self.assertIn('cell.setTextAndValue("Сжать до сингулярного кэша", "Старт", false);', fa)
        self.assertEqual(fa.count("bgExecutor.execute("), 1)
        self.assertEqual(fa.count("IMPORT_EXECUTOR.execute("), 1)

        plug = _read(TEMPLATES / "ColgramPluginsActivity.java")
        self.assertIn('s.setTextAndValue("Установить по ссылке", ".py / URL", divider);', plug)
        self.assertIn('s.setTextAndValue("Рассыльщик по папкам", "Открыть", divider);', plug)
        self.assertIn('catalogLoading ? "…" : "GitHub"', plug)
        self.assertEqual(plug.count("executor.execute("), 1)

        ar = _read(TEMPLATES / "ColgramAutoReplyActivity.java")
        self.assertIn('cell.setTextAndValue("Проверить шаблон сейчас", "Превью", false);', ar)

        cg26_templates = (
            "ColgramDesignStudioActivity.java",
            "ColgramMenuChrome.java",
            "ColgramAeroStyler.java",
            "ColgramUiKit.java",
            "ColgramSettingsActivity.java",
            "ColgramAccountSwitcherHelper.java",
            "ColgramBottomBarConfig.java",
            "ColgramQuickBarView.java",
            "ColgramAiActivity.java",
            "ColgramNewsFeedActivity.java",
            "ColgramNotificationsActivity.java",
            "ColgramFilesActivity.java",
            "ColgramPluginsActivity.java",
            "ColgramAutoReplyActivity.java",
        )
        for name in cg26_templates:
            p = TEMPLATES / name
            raw = p.read_bytes()
            crlf_c = raw.count(b"\r\n")
            lf_only = raw.count(b"\n") - crlf_c
            self.assertTrue(crlf_c == 0 or lf_only == 0, f"Mixed EOL in {p}")
            if os.name == "nt":
                self.assertGreater(crlf_c, 0, f"{p} must be CRLF pure")
                self.assertEqual(0, lf_only, f"{p} contains bare LF")
            txt = raw.decode("utf-8", errors="ignore")
            self.assertNotIn("AlertDialog.Builder", txt, f"Raw AlertDialog.Builder in {name}")
            if name != "ColgramUiKit.java":
                self.assertNotIn("Toast.makeText", txt, f"Toast.makeText in {name}")


if __name__ == "__main__":
    unittest.main()
