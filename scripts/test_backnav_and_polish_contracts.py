#!/usr/bin/env python3
"""Contract tests for Workstream B: 3-Layer Post-Login Back-Nav Fix, QR AD-10 Fix, and Peak Polish."""

from pathlib import Path
import re
import shutil
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
TEMPLATES = SCRIPTS / "templates"
TG_SRC = ROOT / "Telegram-Src"
sys.path.insert(0, str(SCRIPTS))

import backnav_patches as bp


TARGET_RELS = (
    "TMessagesProj/src/main/java/org/telegram/ui/IntroActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/ActionBar/ActionBarLayout.java",
    "TMessagesProj/src/main/java/org/telegram/ui/MainTabsActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/LoginActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/TwoStepVerificationSetupActivity.java",
)


def _make_recorder(misses: list):
    def _eol_patch(filepath: str, target: str, replacement: str, description: str = "") -> bool:
        p = Path(filepath)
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


def _write_synthetic_repo(repo: Path) -> None:
    ui = repo / "TMessagesProj/src/main/java/org/telegram/ui"
    abl_dir = ui / "ActionBar"
    abl_dir.mkdir(parents=True, exist_ok=True)

    (ui / "IntroActivity.java").write_text(
        "public class IntroActivity {\n"
        "    void init() {\n"
        "        startMessagingButton.setOnClickListener(view -> {\n"
        "            if (cur != null) {\n"
        '                MessagesController.getGlobalMainSettings().edit().putString("language", cur.getKey()).apply();\n'
        "            }\n"
        "\n"
        "            presentFragment(new LoginActivity().setIntroView(frameContainerView, startMessagingButton), false);\n"
        "            destroyed = true;\n"
        "        });\n"
        "        switchLanguageTextView.setOnClickListener(v -> {\n"
        "            if (targetInfo != null) {\n"
        "                LocaleController.getInstance().applyLanguage(targetInfo, true, false, currentAccount);\n"
        '                MessagesController.getGlobalMainSettings().edit().putString("language", targetInfo.getKey()).apply();\n'
        "            }\n"
        "            presentFragment(new LoginActivity().setIntroView(frameContainerView, startMessagingButton), false);\n"
        "            destroyed = true;\n"
        "        });\n"
        "    }\n"
        "}\n",
        encoding="utf-8",
    )

    (abl_dir / "ActionBarLayout.java").write_text(
        "public class ActionBarLayout {\n"
        "    @Override\n"
        "    public boolean onTouchEvent(MotionEvent ev) {\n"
        "        if (!checkTransitionAnimation() && !inActionMode && !animationInProgress && !predictiveBackInProgress) {\n"
        "            if (fragmentsStack.size() > 1 && allowSwipe()) {\n"
        "            }\n"
        "        }\n"
        "        return false;\n"
        "    }\n"
        "    public boolean onBackStarted(float touchX, float touchY) {\n"
        "        if (predictiveBackInProgress || predictiveInput) {\n"
        "            return false;\n"
        "        }\n"
        "        if (transitionAnimationPreviewMode || startedTracking || checkTransitionAnimation() || fragmentsStack.size() <= 1) {\n"
        "            return false;\n"
        "        }\n"
        "        return true;\n"
        "    }\n"
        "    @Override\n"
        "    public void onBackPressed() {\n"
        "        if (transitionAnimationPreviewMode || startedTracking || checkTransitionAnimation() || fragmentsStack.isEmpty()) {\n"
        "            return;\n"
        "        }\n"
        "        if (GroupCallPip.onBackPressed()) {\n"
        "            return;\n"
        "        }\n"
        "    }\n"
        "    public void closeLastFragment(boolean animated, boolean forceNoAnimation) {\n"
        "        BaseFragment fragment = getLastFragment();\n"
        "        if (fragment != null && fragment.closeLastFragment()) {\n"
        "            return;\n"
        "        }\n"
        "        if (delegate != null && !delegate.needCloseLastFragment(this) || checkTransitionAnimation() || fragmentsStack.isEmpty()) {\n"
        "            return;\n"
        "        }\n"
        "    }\n"
        "    public void removeAllFragments() {\n"
        "        for (int a = 0; a < fragmentsStack.size(); a++) {\n"
        "            removeFragmentFromStackInternal(fragmentsStack.get(a), false);\n"
        "            a--;\n"
        "        }\n"
        "        if (backgroundView != null) {\n"
        "            backgroundView.animate().alpha(0.0f).setDuration(180).withEndAction(() -> {\n"
        "                backgroundView.setVisibility(View.GONE);\n"
        "            }).start();\n"
        "        }\n"
        "    }\n"
        "}\n",
        encoding="utf-8",
    )

    (ui / "MainTabsActivity.java").write_text(
        "public class MainTabsActivity {\n"
        "    @Override\n"
        "    public boolean canBeginSlide() {\n"
        "        final BaseFragment fragment = getCurrentVisibleFragment();\n"
        "        return fragment != null && fragment.canBeginSlide();\n"
        "    }\n"
        "}\n",
        encoding="utf-8",
    )

    (ui / "LaunchActivity.java").write_text(
        "public class LaunchActivity {\n"
        "    public void switchToAccount(int account, boolean removeAll) {\n"
        "        updateCurrentConnectionState(currentAccount);\n"
        "\n"
        "        switchingAccount = false;\n"
        "    }\n"
        "    public int getMainFragmentsCount() {\n"
        "        return mainFragmentsStack.size();\n"
        "    }\n"
        "    private boolean handleColgramDeepLink(Intent intent) {\n"
        "        try {\n"
        "            if (actionBarLayout != null && actionBarLayout.getFragmentStack().isEmpty()) {\n"
        "                presentFragment(new DialogsActivity(null));\n"
        "            }\n"
        "            switch (host) {\n"
        '                case "intro":\n'
        "                    presentFragment(new IntroActivity());\n"
        "                    return true;\n"
        "            }\n"
        "        } catch (Throwable e) {}\n"
        "        return false;\n"
        "    }\n"
        "    @Override\n"
        "    public boolean needPresentFragment(INavigationLayout layout, INavigationLayout.NavigationParams params) {\n"
        "        BaseFragment fragment = params.fragment;\n"
        "        boolean removeLast = params.removeLast;\n"
        "        boolean forceWithoutAnimation = params.noAnimation;\n"
        "\n"
        "        if (ArticleViewer.hasInstance() && ArticleViewer.getInstance().isVisible()) {\n"
        "        }\n"
        "        return true;\n"
        "    }\n"
        "    @Override\n"
        "    public boolean needCloseLastFragment(INavigationLayout layout) {\n"
        "        if (AndroidUtilities.isTablet()) {\n"
        "        }\n"
        "        return true;\n"
        "    }\n"
        "}\n",
        encoding="utf-8",
    )

    (ui / "LoginActivity.java").write_text(
        "public class LoginActivity {\n"
        "    @Override\n"
        "    public boolean isSwipeBackEnabled(MotionEvent event) {\n"
        "        return !emailChangeIsSuggestion;\n"
        "    }\n"
        "\n"
        "    @Override\n"
        "    public boolean onBackPressed(boolean invoked) {\n"
        "        if (emailChangeIsSuggestion && currentViewNum == VIEW_ADD_EMAIL) {\n"
        "            return false;\n"
        "        }\n"
        "\n"
        "        if (currentViewNum == VIEW_PHONE_INPUT || activityMode == MODE_CHANGE_LOGIN_EMAIL && currentViewNum == VIEW_ADD_EMAIL) {\n"
        "            if (invoked) {\n"
        "                for (int a = 0; a < views.length; a++) {\n"
        "                    if (views[a] != null) {\n"
        "                        views[a].onDestroyActivity();\n"
        "                    }\n"
        "                }\n"
        "                clearCurrentState();\n"
        "            }\n"
        "            return true;\n"
        "        }\n"
        "        return false;\n"
        "    }\n"
        "    private void needFinishActivity(boolean afterSignup, boolean showSetPasswordConfirm, int otherwiseRelogin) {\n"
        "        if (getParentActivity() instanceof LaunchActivity) {\n"
        "            if (newAccount) {\n"
        "                newAccount = false;\n"
        "                pendingSwitchingAccount = true;\n"
        "                ((LaunchActivity) getParentActivity()).switchToAccount(currentAccount, true, obj -> {\n"
        "                    Bundle args = new Bundle();\n"
        '                    args.putBoolean("afterSignup", afterSignup);\n'
        "                    MainTabsActivity mainTabsActivity = new MainTabsActivity();\n"
        "                    mainTabsActivity.prepareDialogsActivity(args);\n"
        "                    return mainTabsActivity;\n"
        "                });\n"
        "                pendingSwitchingAccount = false;\n"
        "                finishFragment();\n"
        "            } else {\n"
        "                if (afterSignup && showSetPasswordConfirm) {\n"
        "                    TwoStepVerificationSetupActivity twoStepVerification = new TwoStepVerificationSetupActivity(TwoStepVerificationSetupActivity.TYPE_INTRO, null);\n"
        "                    twoStepVerification.setBlockingAlert(otherwiseRelogin);\n"
        "                    twoStepVerification.setFromRegistration(true);\n"
        "                    presentFragment(twoStepVerification, true);\n"
        "                } else {\n"
        "                    Bundle args = new Bundle();\n"
        '                    args.putBoolean("afterSignup", afterSignup);\n'
        "                    MainTabsActivity mainTabsActivity = new MainTabsActivity();\n"
        "                    mainTabsActivity.prepareDialogsActivity(args);\n"
        "                    presentFragment(mainTabsActivity, true);\n"
        "                }\n"
        "\n"
        "                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.mainUserInfoChanged);\n"
        "                LocaleController.getInstance().loadRemoteLanguages(currentAccount);\n"
        "                RestrictedLanguagesSelectActivity.checkRestrictedLanguages(true);\n"
        "            }\n"
        "        }\n"
        "    }\n"
        "    void phoneAlreadyLoggedIn() {\n"
        '                            builder.setPositiveButton(getString("AccountSwitch", R.string.AccountSwitch), (dialog, which) -> {\n'
        "                                if (UserConfig.selectedAccount != num) {\n"
        "                                    ((LaunchActivity) getParentActivity()).switchToAccount(num, true);\n"
        "                                }\n"
        "                                finishFragment();\n"
        "                            });\n"
        "    }\n"
        "    void passkeyAlreadyLoggedIn() {\n"
        "                        if (userConfig.getClientUserId() == userId && ConnectionsManager.getInstance(a).isTestBackend() == testBackend) {\n"
        "                            if (UserConfig.selectedAccount != a) {\n"
        "                                ((LaunchActivity) getParentActivity()).switchToAccount(a, true);\n"
        "                            }\n"
        "                            finishFragment();\n"
        "                            needHideProgress(false);\n"
        "                            return;\n"
        "                        }\n"
        "    }\n"
        "}\n",
        encoding="utf-8",
    )

    (ui / "TwoStepVerificationSetupActivity.java").write_text(
        "public class TwoStepVerificationSetupActivity {\n"
        "    void done() {\n"
        "        switch (currentType) {\n"
        "            case TYPE_PASSWORD_SET: {\n"
        "                if (closeAfterSet) {\n"
        "                    finishFragment();\n"
        "                } else if (fromRegistration) {\n"
        "                    final Bundle args = new Bundle();\n"
        '                    args.putBoolean("afterSignup", true);\n'
        "                    MainTabsActivity mainTabsActivity = new MainTabsActivity();\n"
        "                    mainTabsActivity.prepareDialogsActivity(args);\n"
        "                    presentFragment(mainTabsActivity, true);\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "    }\n"
        "    @Override\n"
        "    public boolean isSwipeBackEnabled(MotionEvent event) {\n"
        "        if (otherwiseReloginDays >= 0 && parentLayout.getFragmentStack().size() == 1) {\n"
        "            return false;\n"
        "        }\n"
        "        return super.isSwipeBackEnabled(event);\n"
        "    }\n"
        "\n"
        "    @Override\n"
        "    public boolean onBackPressed(boolean invoked) {\n"
        "        if (otherwiseReloginDays >= 0 && parentLayout.getFragmentStack().size() == 1) {\n"
        "            if (invoked) showSetForcePasswordAlert();\n"
        "            return false;\n"
        "        }\n"
        "        if (invoked) finishFragment(); // ???\n"
        "        return true;\n"
        "    }\n"
        "    @Override\n"
        "    public void finishFragment() {\n"
        "        if (otherwiseReloginDays >= 0 && parentLayout.getFragmentStack().size() == 1) {\n"
        "            final Bundle args = new Bundle();\n"
        '            args.putBoolean("afterSignup", true);\n'
        "            MainTabsActivity mainTabsActivity = new MainTabsActivity();\n"
        "            mainTabsActivity.prepareDialogsActivity(args);\n"
        "            presentFragment(mainTabsActivity, true);\n"
        "        } else {\n"
        "            super.finishFragment();\n"
        "        }\n"
        "    }\n"
        "}\n",
        encoding="utf-8",
    )


class BacknavPatchesTest(unittest.TestCase):
    def _assert_backnav_invariants(self, repo: Path) -> None:
        intro = (repo / TARGET_RELS[0]).read_text(encoding="utf-8")
        self.assertNotIn("setIntroView(frameContainerView, startMessagingButton), false);", intro)
        self.assertEqual(2, intro.count("setIntroView(frameContainerView, startMessagingButton), true);"))

        abl = (repo / TARGET_RELS[1]).read_text(encoding="utf-8")
        self.assertEqual(1, abl.count("public void colgramRemoveFragmentDirect("))
        self.assertEqual(1, abl.count("public void colgramPruneStaleAuthBelowTop()"))
        self.assertEqual(4, abl.count("colgramPruneStaleAuthBelowTop();"))

        tabs = (repo / TARGET_RELS[2]).read_text(encoding="utf-8")
        self.assertEqual(1, tabs.count("public boolean isSwipeBackEnabled(MotionEvent event)"))
        self.assertEqual(1, tabs.count("public boolean canBeginSlide()"))
        self.assertIn("public boolean isSwipeBackEnabled(MotionEvent event) {\n        return false;\n    }", tabs)
        self.assertIn("public boolean canBeginSlide() {\n        return false;\n    }", tabs)

        launch = (repo / TARGET_RELS[3]).read_text(encoding="utf-8")
        for token in (
            "public static boolean colgramIsAuthEntryFragment(",
            "public static boolean colgramIsRootHomeFragment(",
            "public void colgramPurgeAuthFragmentsFromLayout(",
            "public void colgramPurgeAuthFragmentsFromAllStacks(",
            "public void colgramResetToMainTabsAfterAuth(",
            "UserConfig.getActivatedAccountsCount() > 0 ? new MainTabsActivity() : new IntroActivity()",
            "if (colgramIsRootHomeFragment(fragment) && UserConfig.getActivatedAccountsCount() > 0)",
            "((ActionBarLayout) layout).colgramPruneStaleAuthBelowTop();",
        ):
            self.assertIn(token, launch)
        self.assertEqual(1, launch.count("public void colgramResetToMainTabsAfterAuth("))

        login = (repo / TARGET_RELS[4]).read_text(encoding="utf-8")
        self.assertEqual(1, login.count("public boolean colgramIsLoginMode()"))
        self.assertIn("!newAccount && activityMode == MODE_LOGIN", login)
        self.assertIn("presentFragment(new IntroActivity(), true);", login)
        self.assertIn("boolean sameSelectedSlot = (currentAccount == UserConfig.selectedAccount);", login)
        self.assertIn("launchActivity.colgramPurgeAuthFragmentsFromAllStacks(this);", login)
        self.assertEqual(2, login.count("launchActivity.colgramPurgeAuthFragmentsFromAllStacks(LoginActivity.this);"))

        tsv = (repo / TARGET_RELS[5]).read_text(encoding="utf-8")
        self.assertEqual(2, tsv.count("colgramPruneStaleAuthBelowTop()"))
        self.assertEqual(2, tsv.count("colgramPurgeAuthFragmentsFromAllStacks(this);"))

    def test_synthetic_two_pass_idempotency(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "Telegram-Src"
            _write_synthetic_repo(repo)
            misses = []
            recorder = _make_recorder(misses)

            bp.apply(str(repo), None, recorder)
            self.assertEqual([], misses, f"Synthetic pass 1 misses: {misses}")
            snap1 = {rel: (repo / rel).read_text(encoding="utf-8") for rel in TARGET_RELS}

            bp.apply(str(repo), None, recorder)
            self.assertEqual([], misses, f"Synthetic pass 2 misses: {misses}")
            snap2 = {rel: (repo / rel).read_text(encoding="utf-8") for rel in TARGET_RELS}
            self.assertEqual(snap1, snap2, "backnav_patches.py must be strictly 2-pass idempotent")
            self._assert_backnav_invariants(repo)

    def test_real_telegram_src_copies_two_pass_idempotency(self):
        if not TG_SRC.is_dir():
            self.skipTest("Telegram-Src not cloned")
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "Telegram-Src"
            for rel in TARGET_RELS:
                dst = repo / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(TG_SRC / rel, dst)

            misses = []
            recorder = _make_recorder(misses)
            bp.apply(str(repo), None, recorder)
            self.assertEqual([], misses, f"Real Telegram-Src pass 1 misses: {misses}")
            snap1 = {rel: (repo / rel).read_text(encoding="utf-8") for rel in TARGET_RELS}

            bp.apply(str(repo), None, recorder)
            self.assertEqual([], misses, f"Real Telegram-Src pass 2 misses: {misses}")
            snap2 = {rel: (repo / rel).read_text(encoding="utf-8") for rel in TARGET_RELS}
            self.assertEqual(snap1, snap2, "backnav_patches.py must converge identically on pass 2")
            self._assert_backnav_invariants(repo)


class QrLoginAndPolishContractsTest(unittest.TestCase):
    def test_qr_login_ad10_and_lifecycle_polish(self):
        qr = (TEMPLATES / "ColgramQRLoginBottomSheet.java").read_text(encoding="utf-8")
        for forbidden in (
            "startAutoConfirm",
            "stopAutoConfirm",
            "autoConfirmRunnable",
            "autoConfirmAttempts",
            "Toast.makeText",
            "import android.widget.Toast;",
            "bottomSheet.show()",
            "new Thread(",
        ):
            self.assertNotIn(forbidden, qr, f"ColgramQRLoginBottomSheet still contains {forbidden}")

        for required in (
            "MANUAL_CHECK_DEBOUNCE_MS = 3000L;",
            "scanInFlight",
            "onLoginTokenUpdate(",
            "activity.showDialog(bottomSheet",
            "sendTrackedRequest(",
            "cancelActiveRequests()",
            "bindRequestToGuid(",
            "instanceof TLRPC.TL_auth_authorization",
            "Utilities.globalQueue.postRunnable(",
            "ColgramUiKit.showNotice(",
        ):
            self.assertIn(required, qr, f"ColgramQRLoginBottomSheet missing {required}")

    def test_owned_templates_zero_toast_and_safe_executors(self):
        no_toast_templates = (
            "ColgramQRLoginBottomSheet.java",
            "ColgramDefenderActivity.java",
            "ColgramPremiumActivity.java",
            "ColgramPluginsActivity.java",
            "ColgramVersionsActivity.java",
            "ColgramAntiSpamActivity.java",
            "ColgramFilesActivity.java",
            "ColgramQuickBarView.java",
        )
        for name in no_toast_templates:
            txt = (TEMPLATES / name).read_text(encoding="utf-8")
            self.assertNotIn("Toast.makeText", txt, f"{name} still uses Toast.makeText")
            self.assertNotIn("import android.widget.Toast;", txt, f"{name} still has unused Toast import")

        defender = (TEMPLATES / "ColgramDefenderActivity.java").read_text(encoding="utf-8")
        self.assertIn("private boolean safeExecute(Runnable task)", defender)
        self.assertIn("RejectedExecutionException", defender)
        self.assertIn("mainHandler.removeCallbacksAndMessages(null);", defender)
        self.assertIn("finally {", defender)
        self.assertNotIn("EditTextBoldCursor", defender)
        # Only safeExecute itself should invoke executor.execute(...)
        self.assertEqual(1, defender.count("executor.execute("))

        for fname in ("ColgramPluginsActivity.java", "ColgramVersionsActivity.java"):
            txt = (TEMPLATES / fname).read_text(encoding="utf-8")
            self.assertIn("private boolean safeExecute(Runnable task)", txt, fname)
            self.assertIn("RejectedExecutionException", txt, fname)
            self.assertIn("mainHandler.removeCallbacksAndMessages(null);", txt, fname)
            self.assertEqual(1, txt.count("executor.execute("), f"{fname} has raw executor.execute outside safeExecute")

        antispam = (TEMPLATES / "ColgramAntiSpamActivity.java").read_text(encoding="utf-8")
        self.assertIn("private boolean safeExecute(Runnable task)", antispam)
        self.assertIn("RejectedExecutionException", antispam)
        self.assertEqual(1, antispam.count("workerExecutor.execute("))

        files = (TEMPLATES / "ColgramFilesActivity.java").read_text(encoding="utf-8")
        self.assertIn("private boolean safeBgExecute(Runnable task)", files)
        self.assertIn("private boolean safeImportExecute(Runnable task)", files)
        self.assertIn("RejectedExecutionException", files)
        self.assertNotIn("bgExecutor.shutdownNow();", files)
        self.assertEqual(1, files.count("bgExecutor.execute("))
        self.assertEqual(1, files.count("IMPORT_EXECUTOR.execute("))

    def test_premium_and_uikit_polish_contracts(self):
        premium = (TEMPLATES / "ColgramPremiumActivity.java").read_text(encoding="utf-8")
        self.assertGreaterEqual(premium.count("listAdapter.notifyItemChanged(heroRow)"), 2)
        self.assertIn("canNavigateNow()", premium)
        self.assertIn("360L", premium)
        self.assertIn("if (isFinishing() || getParentActivity() == null) return;", premium)

        uikit = (TEMPLATES / "ColgramUiKit.java").read_text(encoding="utf-8")
        self.assertIn("private static boolean isRu()", uikit)
        self.assertIn("new AtomicBoolean(false)", uikit)
        self.assertIn("(topOverlay && dy < -dp(32))", uikit)
        self.assertIn("animate().setListener(null).cancel();", uikit)
        self.assertRegex(
            uikit,
            re.compile(r"try\s*\{\s*sheet\.show\(\);\s*\}\s*catch\s*\(\s*Throwable"),
        )


if __name__ == "__main__":
    unittest.main()
