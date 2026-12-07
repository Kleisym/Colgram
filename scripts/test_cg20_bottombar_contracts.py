"""Contract tests for CG20 Workstream D: Dynamic Bottom Bar, UI Polish, Mirrors, and Modular Wiring."""
from __future__ import annotations

import importlib.util
import os
from pathlib import Path
import shutil
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
TEMPLATES = SCRIPTS / "templates"
CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
TG_SRC = ROOT / "Telegram-Src"

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import bottom_bar_patches
import ui_polish_patches


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


def _make_eol_patcher(misses: list[str], rewrites: list[str]):
    def _patch(filepath: str, target: str, replacement: str, description: str = "") -> bool:
        raw = Path(filepath).read_bytes()
        crlf = b"\r\n" in raw
        norm = raw.decode("utf-8", errors="ignore").replace("\r\n", "\n")
        t_norm = target.replace("\r\n", "\n")
        r_norm = replacement.replace("\r\n", "\n")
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


class Cg20BottomBarContractsTest(unittest.TestCase):
    def test_01_ws_d_mirrors_byte_identical_and_uniform_eol(self):
        pairs = [
            (
                CORE / "ColgramBottomBarPolicy.java",
                TG_SRC / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core" / "ColgramBottomBarPolicy.java",
            ),
        ]
        templates = [
            "ColgramBottomBarController.java",
            "ColgramBottomBarConfig.java",
            "ColgramQuickBarView.java",
            "ColgramDesignStudioActivity.java",
            "ColgramSettingsActivity.java",
            "ColgramMenuChrome.java",
            "ColgramUiKit.java",
            "ColgramAeroStyler.java",
            "ColgramBrowserRoutes.java",
        ]
        for name in templates:
            pairs.append((TEMPLATES / name, TG_SRC / "TMessagesProj" / "src" / "main" / "java" / "org" / "telegram" / "ui" / name))

        for src, dst in pairs:
            self.assertTrue(src.is_file(), f"Missing source: {src}")
            if (TG_SRC / "TMessagesProj").is_dir():
                self.assertTrue(dst.is_file(), f"Missing mirror: {dst}")
                self.assertEqual(src.read_bytes(), dst.read_bytes(), f"Mirror drift: {src} != {dst}")
            raw = src.read_bytes()
            crlf_count = raw.count(b"\r\n")
            lf_only = raw.count(b"\n") - crlf_count
            self.assertTrue(crlf_count == 0 or lf_only == 0, f"Mixed EOL in {src}")

        for crlf_req in ("ColgramBottomBarController.java", "ColgramSettingsActivity.java"):
            raw = (TEMPLATES / crlf_req).read_bytes()
            crlf_count = raw.count(b"\r\n")
            lf_only = raw.count(b"\n") - crlf_count
            self.assertTrue(crlf_count == 0 or lf_only == 0, f"{crlf_req} mixes CRLF and LF")
            if os.name == "nt":
                self.assertGreater(crlf_count, 0, f"{crlf_req} must be CRLF pure")
                self.assertEqual(0, lf_only, f"{crlf_req} contains bare LF")

    def test_02_bottom_bar_policy_and_ui_templates_contracts(self):
        policy = _read(CORE / "ColgramBottomBarPolicy.java")
        for sym in (
            'KEY_CHATS = "chats"',
            'KEY_NEWS = "news"',
            "classifyNativeTab(",
            "stableHash(",
            "computeProjection(",
            "computeAdaptiveDockWidthPx(",
            "computeMinTotalWidthForTabsPx(",
            "android.",
        ):
            if sym == "android.":
                self.assertNotIn("import android.", policy)
                self.assertNotIn("import org.json.", policy)
            else:
                self.assertIn(sym, policy)

        bar_cfg = _read(TEMPLATES / "ColgramBottomBarConfig.java")
        self.assertNotIn("Toast.makeText", bar_cfg)
        self.assertNotIn("AlertDialog.Builder", bar_cfg)
        self.assertIn("ColgramBuildFlags.KOLITI_ENABLED", bar_cfg)
        self.assertIn("ColgramQuickBarView.notifyExternalStateChanged()", bar_cfg)
        self.assertIn("ColgramThemePolicy.contrastInkOn", bar_cfg)
        self.assertIn("invalidateCache()", bar_cfg)
        self.assertIn("Нижняя панель и вкладки", bar_cfg)

        qb = _read(TEMPLATES / "ColgramQuickBarView.java")
        self.assertIn("notifyExternalStateChanged()", qb)
        self.assertIn("ColgramBottomBarConfig.notifyStateRefreshed()", qb)
        self.assertIn("ColgramThemePolicy.contrastInkOn", qb)

        ctrl = _read(TEMPLATES / "ColgramBottomBarController.java")
        self.assertNotIn("Toast.makeText", ctrl)
        self.assertNotIn("AlertDialog.Builder", ctrl)
        self.assertIn("ColgramBottomBarPolicy.computeProjection", ctrl)
        self.assertIn("ColgramBottomBarPolicy.computeAdaptiveDockWidthPx", ctrl)
        self.assertIn("tabsViewBackground.updateColors()", ctrl)
        self.assertIn("getDockHorizontalOffsetPx()", ctrl)

    def test_03_ui_polish_contracts_and_l13_locks(self):
        styler = _read(TEMPLATES / "ColgramAeroStyler.java")
        self.assertIn("public final int onAccentPrimary;", styler)
        self.assertIn("ColgramThemePolicy.contrastInkOn(accentPrimary)", styler)

        uikit = _read(TEMPLATES / "ColgramUiKit.java")
        self.assertIn("ColgramThemePolicy.contrastInkOn", uikit)
        self.assertIn("beginSheetButtonAction(", uikit)
        self.assertIn("markSheetDismissing(", uikit)
        self.assertIn("endSheetButtonAction(", uikit)
        self.assertIn("bs != dismissingSheet", uikit)
        self.assertNotIn("new BlurMaskFilter", uikit)
        self.assertNotIn("setMaskFilter(", uikit)
        self.assertNotIn("RenderEffect.create", uikit)
        self.assertNotIn("setRenderEffect(", uikit)
        self.assertNotIn("import org.colgram.core.ColgramAi", uikit)

        chrome = _read(TEMPLATES / "ColgramMenuChrome.java")
        attach_anim = _extract_method(chrome, "public static void attachDynamicListAnimations")
        self.assertNotIn("view.getAlpha() < 1f", attach_anim)
        self.assertIn("view.setAlpha(1f);", attach_anim)

        browser = _read(TEMPLATES / "ColgramBrowserRoutes.java")
        self.assertNotIn("Toast.makeText", browser)
        self.assertIn("ColgramUiKit.showNotice", browser)

        csa = _read(TEMPLATES / "ColgramSettingsActivity.java")
        self.assertNotIn("unlimitedMemoryRow", csa)
        self.assertIn("bottomBarRow", csa)
        self.assertIn("Нижняя панель и вкладки", csa)
        self.assertIn("ColgramAccountSwitcherHelper.notifySettingsImportedLiveReload(", csa)
        ash = _read(TEMPLATES / "ColgramAccountSwitcherHelper.java")
        self.assertIn("ColgramBottomBarConfig.invalidateCache()", ash)
        self.assertIn("ColgramMenuChrome.styleActionBar(actionBar);", _extract_method(csa, "public ArrayList<ThemeDescription> getThemeDescriptions()"))
        rows_block = csa[csa.index("int[] rowsToUpdate = {") : csa.index("};", csa.index("int[] rowsToUpdate = {")) + 2]
        self.assertNotIn("liveTelemetryRow", rows_block)
        # Preserve L13 locks
        for sym in (
            "ColgramStorageCapEnforcer.formatSingularSettingsSubtitle",
            "ColgramStorageCapEnforcer.isSingularInfiniteModeEnabled",
            "ColgramStorageCapEnforcer.setSingularInfiniteModeEnabled",
            "checkCell.setColgramWrapTitle(false);",
            "ColgramUiKit.LiveTelemetryCardView",
        ):
            self.assertIn(sym, csa, sym)
        self.assertNotIn("Toast.makeText", csa)
        self.assertNotIn("AlertDialog.Builder", csa)

        studio = _read(TEMPLATES / "ColgramDesignStudioActivity.java")
        self.assertIn("Нижняя панель и вкладки", studio)
        self.assertGreaterEqual(studio.count("ColgramBottomBarConfig.invalidateCache()"), 2)
        self.assertIn("ColgramMenuChrome.styleActionBar(actionBar);", _extract_method(studio, "public ArrayList<ThemeDescription> getThemeDescriptions()"))

        ap = _read(SCRIPTS / "apply-patches.py")
        self.assertIn("from ui_polish_patches import apply as inject_ui_polish_patches", ap)
        self.assertIn("inject_ui_polish_patches(target_repo)", ap)
        self.assertIn("set_ui_polish_eol_patch_fn(_patch_file_eol)", ap)
        self.assertIn("bottom_bar_patches", ap)
        self.assertIn("qr_login_patches", ap)
        self.assertIn("updater_patches", ap)
        self.assertGreaterEqual(ap.count('"ColgramBottomBarController.java"'), 2)

    @unittest.skipUnless((TG_SRC / "TMessagesProj").is_dir(), "Telegram-Src required for isolated patcher tests")
    def test_04_bottom_bar_patches_two_pass_idempotency_and_pristine_support(self):
        rel_files = [
            "TMessagesProj/src/main/java/org/telegram/ui/MainTabsActivity.java",
            "TMessagesProj/src/main/java/org/telegram/ui/MainTabsLayout.java",
            "TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java",
        ]
        with tempfile.TemporaryDirectory() as tmp:
            for rel in rel_files:
                dst = Path(tmp) / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(TG_SRC / rel, dst)

            misses: list[str] = []
            rewrites: list[str] = []
            patcher = _make_eol_patcher(misses, rewrites)
            bottom_bar_patches.apply(tmp, patcher, patcher)
            self.assertEqual(misses, [], f"Pass 1 misses: {misses}")

            snap_after_p1 = {rel: (Path(tmp) / rel).read_bytes() for rel in rel_files}
            rewrites2: list[str] = []
            misses2: list[str] = []
            patcher2 = _make_eol_patcher(misses2, rewrites2)
            bottom_bar_patches.apply(tmp, patcher2, patcher2)
            self.assertEqual(misses2, [], f"Pass 2 misses: {misses2}")
            self.assertEqual(rewrites2, [], f"Pass 2 rewrote files: {rewrites2}")
            for rel in rel_files:
                self.assertEqual((Path(tmp) / rel).read_bytes(), snap_after_p1[rel])

            mta = snap_after_p1[rel_files[0]].decode("utf-8").replace("\r\n", "\n")
            self.assertIn("colgramBarController.attach(", mta)
            self.assertIn("colgramBarController.updateTabsPosition(factor);", mta)
            self.assertNotIn("private static final class ColgramDockPager", mta)
            self.assertNotIn("tabsView.setClickable(factor > 1)", mta)

            mtl = snap_after_p1[rel_files[1]].decode("utf-8").replace("\r\n", "\n")
            self.assertIn("ColgramBottomBarPolicy.computeMinTotalWidthForTabsPx", mtl)
            self.assertIn("totalWeight > 0", mtl)
            self.assertIn("entry.item.view instanceof GlassTabView", mtl)
            self.assertIn("!colgramTouchCancelled", mtl)

            da = snap_after_p1[rel_files[2]].decode("utf-8").replace("\r\n", "\n")
            self.assertIn('!ColgramBottomBarConfig.isNativeTabEnabled("settings")', da)

        # Synthetic pristine upstream (12.10.6 without 010 bottom dock)
        pristine_mta = """package org.telegram.ui;
public class MainTabsActivity extends ViewPagerActivity {
    public static final int TABS_COUNT = 4;
    private static final int POSITION_CHATS = 0;
    private static final int POSITION_CONTACTS = 1;
    private static final int POSITION_CALLS_OR_SETTINGS = 2;
    private static final int POSITION_PROFILE = 3;

    private static final int INDEX_CHATS = 0;
    private static final int INDEX_CONTACTS = 1;
    private static final int INDEX_SETTINGS = 2;
    private static final int INDEX_CALLS = 3;
    private static final int INDEX_PROFILE = 4;

    private static int indexToPosition(int index) {
        return index > 2 ? index - 1 : index;
    }
    private FrameLayout tabsViewWrapper;
    private MainTabsLayout tabsView;
    private BlurredBackgroundDrawable tabsViewBackground;
    private View fadeView;
    public View createView(Context context) {
        tabsView = new MainTabsLayout(context, resourceProvider);
        for (int index = 0; index < tabs.length; index++) {
            final int position = indexToPosition(index);
            tabs[index].setOnClickListener(v -> {
                if (viewPager == null || viewPager.isManualScrolling() || viewPager.isTouch()) {
                    return;
                }

                if (viewPager.getCurrentPosition() == position) {
                    final BaseFragment fragment = getCurrentVisibleFragment();
                    if (fragment instanceof MainTabsActivity.TabFragmentDelegate) {
                        ((MainTabsActivity.TabFragmentDelegate) fragment).onParentScrollToTop();
                    }
                    return;
                }

                selectTab(position, true);
                viewPager.scrollToPosition(position);
            });
            tabsView.addView(tabs[index]);
            tabsView.setViewVisible(view, true, false);
        }
        checkUi_callTabVisible(getUserConfig().showCallsTab, false);

        selectTab(viewPager.getCurrentPosition(), false);
        iBlur3FactoryGlass.setLiquidGlassEffectAllowed(LiteMode.isEnabled(LiteMode.FLAG_LIQUID_GLASS));
        tabsView.setBackground(tabsViewBackground);

        BlurredBackgroundDrawableViewFactory iBlur3FactoryFade = null;
        updateLayoutWrapper = new UpdateLayoutWrapper(context);
        contentView.addView(updateLayoutWrapper, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM));
        return contentView;
    }
    public boolean openCallsSelector(View anchor) {
        if (getUserConfig().showCallsTab) {
            o.add(R.drawable.msg_archive_hide, getString(R.string.HideCallTab), () -> {
                getUserConfig().setShowCallsTab(false);
                checkUi_callTabVisible(false, true);
                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.callTabsVisibleToggled);
            });
        } else {
            o.add(R.drawable.menu_add_tab_24, getString(R.string.GroupCallShowInMainTabs), () -> {
                getUserConfig().setShowCallsTab(true);
                checkUi_callTabVisible(true, true);
                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.callTabsVisibleToggled);
            });
        }
        return true;
    }
    @Override
    public void onResume() {
        super.onResume();
        checkUnreadCount(true);

        showAccountChangeHint();
    }
    @Override
    public void clearViews() {
        super.clearViews();
        tabsView = null;
        tabsViewWrapper = null;
    }
    private void openFolder(int folderId) {
        if (viewPager.getCurrentPosition() == POSITION_CHATS && dialogsActivity != null) {
            dialogsActivity.scrollToFolder(folderId);
        } else {
            if (dialogsActivity == null) {
                prepareDialogsActivity(null);
            }
            pendingFolderId = folderId;
            selectTab(POSITION_CHATS, true);
            viewPager.scrollToPosition(POSITION_CHATS);
        }
    }
    @Override
    protected void onViewPagerScrollEnd() {
        if (viewPager != null) {
            final int currentPosition = viewPager.getCurrentPosition();
            if (currentPosition != POSITION_CALLS_OR_SETTINGS && dropCallsFragmentAfterPageScroll) {
                dropFragmentAtPosition(POSITION_CALLS_OR_SETTINGS);
                dropCallsFragmentAfterPageScroll = false;
            }
            if (currentPosition != POSITION_PROFILE) {
                dropFragmentAtPosition(POSITION_PROFILE);
            }
            if (pendingFolderId != null && currentPosition == POSITION_CHATS && dialogsActivity != null) {
                dialogsActivity.scrollToFolder(pendingFolderId);
                pendingFolderId = null;
            }
        }
    }
    @Override
    protected int getFragmentsCount() {
        return TABS_COUNT;
    }

    @Override
    protected int getStartPosition() {
        return POSITION_CHATS;
    }
    public DialogsActivity prepareDialogsActivity(Bundle bundle) {
        dialogsActivity.setMainTabsActivityController(new MainTabsActivityControllerImpl());
        putFragmentAtPosition(POSITION_CHATS, dialogsActivity);
        return dialogsActivity;
    }
    @Override
    protected BaseFragment createBaseFragmentAt(int position) {
        if (position == POSITION_CONTACTS) {
            return null;
        } else if (position == POSITION_CALLS_OR_SETTINGS) {
            if (getUserConfig().showCallsTab) {
                Bundle args = new Bundle();
                args.putBoolean("needFinishFragment", false);
                args.putBoolean("hasMainTabs", true);
                return new CallLogActivity(args);
            }
            Bundle args = new Bundle();
            args.putBoolean("hasMainTabs", true);
            return new SettingsActivity(args);
        }
        return null;
    }
    public void selectTab(int position, boolean animated) {
        for (int a = 0; a < tabs.length; a++) {
            tabs[a].setSelected(indexToPosition(a) == position, animated);
        }
    }
    public void setGestureSelectedOverride(float animatedPosition, boolean allow) {
        for (int index = 0; index < tabs.length; index++) {
            final int position = indexToPosition(index);
            final float visibility = Math.max(0, 1f - Math.abs(position - animatedPosition));
            tabs[index].setGestureSelectedOverride(visibility, allow);
        }
    }
    public void didReceivedNotification(int id) {
        if (false) {
        } else if (id == NotificationCenter.callTabsVisibleToggled) {
            final boolean callTabsVisible = getUserConfig().showCallsTab;
            checkUi_callTabVisible(callTabsVisible, true);
            if (viewPager != null && viewPager.getCurrentPosition() == POSITION_CALLS_OR_SETTINGS) {
                viewPager.scrollToPosition(POSITION_CHATS);
                selectTab(POSITION_CHATS, true);
                dropCallsFragmentAfterPageScroll = true;
            } else {
                dropFragmentAtPosition(POSITION_CALLS_OR_SETTINGS);
            }
        }
    }
    @Override
    public boolean onFragmentCreate() {
        observersGroup = NotificationCenter.getInstance(currentAccount);
        return true;
    }
    @Override
    public void onFragmentDestroy() {
        if (accountSwitchHint != null) {
        }
    }
    private void checkUi_fadeView() {
        final float animatedPosition = viewPager.getPositionAnimated();
        final float isProfile = 1f - MathUtils.clamp(Math.abs(POSITION_PROFILE - animatedPosition), 0, 1);
    }
    private void checkUi_tabsPosition() {
        tabsViewWrapper.setTranslationY(lerp(hiddenY, normalY, factor));
        tabsView.setClickable(factor > 1);
        tabsView.setEnabled(factor > 1);
        tabsView.setAlpha(factor);
        tabsView.setVisibility(factor > 0 ? View.VISIBLE : View.GONE);
    }
    private void checkUi_callTabVisible(boolean callTabsVisible, boolean animated) {
        if (tabsView != null && tabs != null && tabs.length > INDEX_CALLS) {
            if (tabs[INDEX_SETTINGS] != null) {
                tabsView.setViewVisible(tabs[INDEX_SETTINGS], !callTabsVisible, animated);
            }
            if (tabs[INDEX_CALLS] != null) {
                tabsView.setViewVisible(tabs[INDEX_CALLS], callTabsVisible, animated);
            }
        }
    }
    private void showAccountChangeHint() {
        AndroidUtilities.runOnUIThread(() -> {
            if (true) {
                final View v = tabs[INDEX_PROFILE];
                final float translate = (contentView.getWidth() - ((tabsView.getX() + v.getX()) + v.getWidth()) + v.getWidth() / 2f) / AndroidUtilities.density;
            }
        }, 1500);
    }
    private void blur3_updateColors() {
        if (tabsView != null) {
            tabsView.invalidate();
        }
        if (tabs != null) {
        }
    }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            mta_path = Path(tmp) / "TMessagesProj/src/main/java/org/telegram/ui/MainTabsActivity.java"
            mta_path.parent.mkdir(parents=True, exist_ok=True)
            mta_path.write_text(pristine_mta, encoding="utf-8")

            misses_p1: list[str] = []
            rewrites_p1: list[str] = []
            p1 = _make_eol_patcher(misses_p1, rewrites_p1)
            bottom_bar_patches.apply(tmp, p1, p1)
            self.assertEqual(misses_p1, [], f"Pristine Pass 1 misses: {misses_p1}")
            self.assertGreater(len(rewrites_p1), 0)
            p1_text = mta_path.read_text(encoding="utf-8")
            self.assertIn("colgramBarController.attach(", p1_text)
            self.assertIn("colgramBarController.updateTabsPosition(factor);", p1_text)
            self.assertIn("public static final int TABS_COUNT = 6;", p1_text)
            self.assertIn("private static final int POSITION_SETTINGS = 3;", p1_text)
            self.assertIn("private static final int POSITION_CALLS = 4;", p1_text)
            self.assertNotIn("POSITION_CALLS_OR_SETTINGS", p1_text)

            misses_p2: list[str] = []
            rewrites_p2: list[str] = []
            p2 = _make_eol_patcher(misses_p2, rewrites_p2)
            bottom_bar_patches.apply(tmp, p2, p2)
            self.assertEqual(misses_p2, [], f"Pristine Pass 2 misses: {misses_p2}")
            self.assertEqual(rewrites_p2, [])

    @unittest.skipUnless((TG_SRC / "TMessagesProj").is_dir(), "Telegram-Src required for isolated ui_polish_patches test")
    def test_05_ui_polish_patches_two_pass_and_miss_recording(self):
        rel_files = [
            "TMessagesProj/src/main/java/org/telegram/ui/LoginActivity.java",
            "TMessagesProj/src/main/java/org/telegram/ui/ActionBar/Theme.java",
            "TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Components/ChatAttachAlert.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Components/ChatAttachAlertDocumentLayout.java",
        ]
        with tempfile.TemporaryDirectory() as tmp:
            for rel in rel_files:
                dst = Path(tmp) / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(TG_SRC / rel, dst)

            misses: list[str] = []
            rewrites: list[str] = []
            patcher = _make_eol_patcher(misses, rewrites)
            ui_polish_patches.set_default_eol_patch_fn(patcher)
            try:
                ui_polish_patches.apply(tmp)
                self.assertEqual(misses, [], f"ui_polish Pass 1 misses: {misses}")

                snap = {rel: (Path(tmp) / rel).read_bytes() for rel in rel_files}
                rewrites2: list[str] = []
                misses2: list[str] = []
                patcher2 = _make_eol_patcher(misses2, rewrites2)
                ui_polish_patches.set_default_eol_patch_fn(patcher2)
                ui_polish_patches.apply(tmp)
                self.assertEqual(misses2, [], f"ui_polish Pass 2 misses: {misses2}")
                self.assertEqual(rewrites2, [], f"ui_polish Pass 2 rewrote files: {rewrites2}")
                for rel in rel_files:
                    self.assertEqual((Path(tmp) / rel).read_bytes(), snap[rel])
            finally:
                ui_polish_patches.set_default_eol_patch_fn(None)

            la = snap[rel_files[0]].decode("utf-8").replace("\r\n", "\n")
            self.assertIn("pal.onAccentPrimary", la)
            self.assertIn("colgramPal.onAccentPrimary", la)

            caa = snap[rel_files[3]].decode("utf-8").replace("\r\n", "\n")
            self.assertIn("public static final int COLGRAM_FILES_TAB_ID = 18;", caa)
            self.assertIn("attachButton.setTag(COLGRAM_FILES_TAB_ID);", caa)
            self.assertIn("if (currentAttachLayout == layout && selectedId == newId)", caa)

            doc = snap[rel_files[4]].decode("utf-8").replace("\r\n", "\n")
            self.assertIn("dir.getCanonicalPath().equals(currentDir.getCanonicalPath())", doc)

        # Synthetic unpatched input must rewrite (> 0) on Pass 1 and converge to 0 on Pass 2
        with tempfile.TemporaryDirectory() as tmp:
            doc_path = Path(tmp) / "TMessagesProj/src/main/java/org/telegram/ui/Components/ChatAttachAlertDocumentLayout.java"
            doc_path.parent.mkdir(parents=True, exist_ok=True)
            doc_path.write_text(
                "public class ChatAttachAlertDocumentLayout {\n"
                "    public void colgramOpenDirectory(File dir, String title) {\n"
                "        if (dir == null || !dir.isDirectory() || !dir.canRead()) {\n"
                "            return;\n"
                "        }\n"
                "        HistoryEntry he = new HistoryEntry();\n"
                "    }\n"
                "}\n",
                encoding="utf-8",
            )
            dlg_path = Path(tmp) / "TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java"
            dlg_path.parent.mkdir(parents=True, exist_ok=True)
            dlg_path.write_text(
                "public class DialogsActivity {\n"
                "    void setup() {\n"
                "        actionBar.setTitleActionRunnable(() -> {\n"
                "            if (ColgramEasterEggs.handleDialogsTitleTap(DialogsActivity.this, fragmentView)) {\n"
                "                return;\n"
                "            }\n"
                "            if (initialDialogsType != DIALOGS_TYPE_WIDGET) {\n"
                "                hideFloatingButton(false);\n"
                "            }\n"
                "        });\n"
                "    }\n"
                "}\n",
                encoding="utf-8",
            )
            syn_misses: list[str] = []
            syn_rewrites: list[str] = []
            syn_patcher = _make_eol_patcher(syn_misses, syn_rewrites)
            ui_polish_patches.set_default_eol_patch_fn(syn_patcher)
            try:
                ui_polish_patches.apply(tmp)
                self.assertEqual(syn_misses, [], f"Synthetic ui_polish Pass 1 misses: {syn_misses}")
                self.assertEqual(len(syn_rewrites), 2)
                self.assertNotIn("ColgramEasterEggs.handleDialogsTitleTap", dlg_path.read_text(encoding="utf-8"))
                syn_misses2: list[str] = []
                syn_rewrites2: list[str] = []
                syn_patcher2 = _make_eol_patcher(syn_misses2, syn_rewrites2)
                ui_polish_patches.set_default_eol_patch_fn(syn_patcher2)
                ui_polish_patches.apply(tmp)
                self.assertEqual(syn_misses2, [], f"Synthetic ui_polish Pass 2 misses: {syn_misses2}")
                self.assertEqual(syn_rewrites2, [], f"Synthetic ui_polish Pass 2 rewrites: {syn_rewrites2}")
            finally:
                ui_polish_patches.set_default_eol_patch_fn(None)

        # Negative test: missing anchor records to PATCH_MISSES without raising RuntimeError
        with tempfile.TemporaryDirectory() as tmp:
            bad = Path(tmp) / "TMessagesProj/src/main/java/org/telegram/ui/Components/ChatAttachAlert.java"
            bad.parent.mkdir(parents=True, exist_ok=True)
            bad.write_text("public class ChatAttachAlert {}\n", encoding="utf-8")
            rec_misses: list[str] = []
            rec_rewrites: list[str] = []
            rec_patcher = _make_eol_patcher(rec_misses, rec_rewrites)
            ui_polish_patches.set_default_eol_patch_fn(rec_patcher)
            try:
                ui_polish_patches.apply(tmp)
            finally:
                ui_polish_patches.set_default_eol_patch_fn(None)
            self.assertGreater(len(ui_polish_patches.PATCH_MISSES), 0)
            self.assertGreater(len(rec_misses), 0)


if __name__ == "__main__":
    unittest.main()
