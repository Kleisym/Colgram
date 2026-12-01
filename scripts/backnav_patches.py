# -*- coding: utf-8 -*-
"""
Colgram Workstream B — Airtight 3-Layer Post-Login Back-Navigation Fix.

Prevents authenticated users from ever bouncing back to IntroActivity / LoginActivity
via Android <=12 back button, Android 13 OnBackInvokedCallback, Android 14-16
OnBackAnimationCallback (predictive back), horizontal swipe-back, forced 2FA setup,
same-slot re-login, or Tablet split stacks — while preserving intentional "Add Account"
cancellation before login completes.

Idempotent across 2+ runs on both freshly patched (010 + apply-patches.py) and
already-patched Telegram-Src trees.
"""

import os


def _read_norm(path: str):
    if not os.path.isfile(path):
        return None
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        return fh.read().replace("\r\n", "\n")


def _eol_replace(path: str, old: str, new: str, label: str, eol_patch_fn, marker: str = "") -> None:
    norm = _read_norm(path)
    if norm is not None:
        if (marker and marker in norm) or new in norm:
            return
    eol_patch_fn(path, old, new, label)


def _patch_intro_activity(repo_path: str, eol_patch_fn) -> None:
    intro_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "IntroActivity.java"
    )

    _eol_replace(
        intro_path,
        (
            "            if (cur != null) {\n"
            '                MessagesController.getGlobalMainSettings().edit().putString("language", cur.getKey()).apply();\n'
            "            }\n"
            "\n"
            "            presentFragment(new LoginActivity().setIntroView(frameContainerView, startMessagingButton), false);\n"
            "            destroyed = true;"
        ),
        (
            "            if (cur != null) {\n"
            '                MessagesController.getGlobalMainSettings().edit().putString("language", cur.getKey()).apply();\n'
            "            }\n"
            "\n"
            "            presentFragment(new LoginActivity().setIntroView(frameContainerView, startMessagingButton), true);\n"
            "            destroyed = true;"
        ),
        "IntroActivity.java startMessagingButton removeLast=true",
        eol_patch_fn,
    )

    _eol_replace(
        intro_path,
        (
            "            if (targetInfo != null) {\n"
            "                LocaleController.getInstance().applyLanguage(targetInfo, true, false, currentAccount);\n"
            '                MessagesController.getGlobalMainSettings().edit().putString("language", targetInfo.getKey()).apply();\n'
            "            }\n"
            "            presentFragment(new LoginActivity().setIntroView(frameContainerView, startMessagingButton), false);\n"
            "            destroyed = true;"
        ),
        (
            "            if (targetInfo != null) {\n"
            "                LocaleController.getInstance().applyLanguage(targetInfo, true, false, currentAccount);\n"
            '                MessagesController.getGlobalMainSettings().edit().putString("language", targetInfo.getKey()).apply();\n'
            "            }\n"
            "            presentFragment(new LoginActivity().setIntroView(frameContainerView, startMessagingButton), true);\n"
            "            destroyed = true;"
        ),
        "IntroActivity.java switchLanguageTextView removeLast=true",
        eol_patch_fn,
    )


def _patch_action_bar_layout(repo_path: str, eol_patch_fn) -> None:
    abl_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "ActionBar", "ActionBarLayout.java"
    )

    # 1. Helper methods: direct removal (without needCloseLastFragment activity finish) + stale auth pruning below top
    _eol_replace(
        abl_path,
        (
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
            "    }"
        ),
        (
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
            "\n"
            "    public void colgramRemoveFragmentDirect(BaseFragment fragment) {\n"
            "        if (fragment == null || !fragmentsStack.contains(fragment)) {\n"
            "            return;\n"
            "        }\n"
            "        if ((fragmentsStack.size() > 0 && fragmentsStack.get(fragmentsStack.size() - 1) == fragment)\n"
            "                || (fragmentsStack.size() > 1 && fragmentsStack.get(fragmentsStack.size() - 2) == fragment)) {\n"
            "            onOpenAnimationEnd();\n"
            "            onCloseAnimationEnd();\n"
            "        }\n"
            "        if (fragment.fragmentView != null) {\n"
            "            ViewGroup parent = (ViewGroup) fragment.fragmentView.getParent();\n"
            "            if (parent != null) {\n"
            "                fragment.onRemoveFromParent();\n"
            "                try {\n"
            "                    parent.removeView(fragment.fragmentView);\n"
            "                } catch (Exception ignore) {\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "        fragment.onPause();\n"
            "        fragment.onFragmentDestroy();\n"
            "        fragment.setParentLayout(null);\n"
            "        fragmentsStack.remove(fragment);\n"
            '        onFragmentStackChanged("colgramRemoveFragmentDirect");\n'
            "    }\n"
            "\n"
            "    public void colgramPruneStaleAuthBelowTop() {\n"
            "        if (fragmentsStack.size() <= 1 || checkTransitionAnimation() || startedTracking || predictiveBackInProgress || inPreviewMode) {\n"
            "            return;\n"
            "        }\n"
            "        final BaseFragment top = fragmentsStack.get(fragmentsStack.size() - 1);\n"
            "        if (top == null) {\n"
            "            return;\n"
            "        }\n"
            "        final boolean topIsRootHome = org.telegram.ui.LaunchActivity.colgramIsRootHomeFragment(top);\n"
            "        final boolean hasActivated = org.telegram.messenger.UserConfig.getActivatedAccountsCount() > 0;\n"
            "        if (!topIsRootHome && (!hasActivated || org.telegram.ui.LaunchActivity.colgramIsAuthEntryFragment(top))) {\n"
            "            return;\n"
            "        }\n"
            "        ArrayList<BaseFragment> toRemove = null;\n"
            "        for (int i = fragmentsStack.size() - 2; i >= 0; i--) {\n"
            "            BaseFragment prev = fragmentsStack.get(i);\n"
            "            if (prev == null || prev == top) {\n"
            "                continue;\n"
            "            }\n"
            "            boolean remove = false;\n"
            "            if (topIsRootHome) {\n"
            "                remove = org.telegram.ui.LaunchActivity.colgramIsAuthEntryFragment(prev);\n"
            "            } else if (hasActivated) {\n"
            "                if (prev instanceof org.telegram.ui.IntroActivity) {\n"
            "                    remove = true;\n"
            "                } else if (prev instanceof org.telegram.ui.LoginActivity\n"
            "                        && ((org.telegram.ui.LoginActivity) prev).colgramIsLoginMode()\n"
            "                        && org.telegram.messenger.UserConfig.getInstance(prev.getCurrentAccount()).isClientActivated()) {\n"
            "                    remove = true;\n"
            "                }\n"
            "            }\n"
            "            if (remove) {\n"
            "                if (toRemove == null) {\n"
            "                    toRemove = new ArrayList<>();\n"
            "                }\n"
            "                toRemove.add(prev);\n"
            "            }\n"
            "        }\n"
            "        if (toRemove != null) {\n"
            "            for (int i = 0; i < toRemove.size(); i++) {\n"
            "                colgramRemoveFragmentDirect(toRemove.get(i));\n"
            "            }\n"
            "        }\n"
            "    }"
        ),
        "ActionBarLayout.java add colgramRemoveFragmentDirect and colgramPruneStaleAuthBelowTop",
        eol_patch_fn,
        marker="public void colgramPruneStaleAuthBelowTop()",
    )

    # 2. Prune before swipe-back check in onTouchEvent
    _eol_replace(
        abl_path,
        (
            "    @Override\n"
            "    public boolean onTouchEvent(MotionEvent ev) {\n"
            "        if (!checkTransitionAnimation() && !inActionMode && !animationInProgress && !predictiveBackInProgress) {\n"
            "            if (fragmentsStack.size() > 1 && allowSwipe()) {"
        ),
        (
            "    @Override\n"
            "    public boolean onTouchEvent(MotionEvent ev) {\n"
            "        if (!checkTransitionAnimation() && !inActionMode && !animationInProgress && !predictiveBackInProgress) {\n"
            "            if (ev != null && ev.getAction() == MotionEvent.ACTION_DOWN) {\n"
            "                colgramPruneStaleAuthBelowTop();\n"
            "            }\n"
            "            if (fragmentsStack.size() > 1 && allowSwipe()) {"
        ),
        "ActionBarLayout.java prune stale auth in onTouchEvent",
        eol_patch_fn,
        marker=(
            "            if (ev != null && ev.getAction() == MotionEvent.ACTION_DOWN) {\n"
            "                colgramPruneStaleAuthBelowTop();\n"
            "            }"
        ),
    )

    # 3. Prune before Android 14-16 predictive back starts in onBackStarted
    _eol_replace(
        abl_path,
        (
            "        if (predictiveBackInProgress || predictiveInput) {\n"
            "            return false;\n"
            "        }\n"
            "        if (transitionAnimationPreviewMode || startedTracking || checkTransitionAnimation() || fragmentsStack.size() <= 1) {\n"
            "            return false;\n"
            "        }"
        ),
        (
            "        if (predictiveBackInProgress || predictiveInput) {\n"
            "            return false;\n"
            "        }\n"
            "        if (transitionAnimationPreviewMode || startedTracking || checkTransitionAnimation()) {\n"
            "            return false;\n"
            "        }\n"
            "        colgramPruneStaleAuthBelowTop();\n"
            "        if (fragmentsStack.size() <= 1) {\n"
            "            return false;\n"
            "        }"
        ),
        "ActionBarLayout.java prune stale auth in onBackStarted",
        eol_patch_fn,
        marker=(
            "        colgramPruneStaleAuthBelowTop();\n"
            "        if (fragmentsStack.size() <= 1) {"
        ),
    )

    # 4. Prune before onBackPressed
    _eol_replace(
        abl_path,
        (
            "    @Override\n"
            "    public void onBackPressed() {\n"
            "        if (transitionAnimationPreviewMode || startedTracking || checkTransitionAnimation() || fragmentsStack.isEmpty()) {\n"
            "            return;\n"
            "        }\n"
            "        if (GroupCallPip.onBackPressed()) {"
        ),
        (
            "    @Override\n"
            "    public void onBackPressed() {\n"
            "        if (transitionAnimationPreviewMode || startedTracking || checkTransitionAnimation() || fragmentsStack.isEmpty()) {\n"
            "            return;\n"
            "        }\n"
            "        colgramPruneStaleAuthBelowTop();\n"
            "        if (GroupCallPip.onBackPressed()) {"
        ),
        "ActionBarLayout.java prune stale auth in onBackPressed",
        eol_patch_fn,
        marker=(
            "        colgramPruneStaleAuthBelowTop();\n"
            "        if (GroupCallPip.onBackPressed()) {"
        ),
    )

    # 5. Prune before needCloseLastFragment in closeLastFragment
    _eol_replace(
        abl_path,
        (
            "    public void closeLastFragment(boolean animated, boolean forceNoAnimation) {\n"
            "        BaseFragment fragment = getLastFragment();\n"
            "        if (fragment != null && fragment.closeLastFragment()) {\n"
            "            return;\n"
            "        }\n"
            "        if (delegate != null && !delegate.needCloseLastFragment(this) || checkTransitionAnimation() || fragmentsStack.isEmpty()) {\n"
            "            return;\n"
            "        }"
        ),
        (
            "    public void closeLastFragment(boolean animated, boolean forceNoAnimation) {\n"
            "        BaseFragment fragment = getLastFragment();\n"
            "        if (fragment != null && fragment.closeLastFragment()) {\n"
            "            return;\n"
            "        }\n"
            "        if (!checkTransitionAnimation() && !fragmentsStack.isEmpty()) {\n"
            "            colgramPruneStaleAuthBelowTop();\n"
            "        }\n"
            "        if (delegate != null && !delegate.needCloseLastFragment(this) || checkTransitionAnimation() || fragmentsStack.isEmpty()) {\n"
            "            return;\n"
            "        }"
        ),
        "ActionBarLayout.java prune stale auth in closeLastFragment",
        eol_patch_fn,
        marker=(
            "        if (!checkTransitionAnimation() && !fragmentsStack.isEmpty()) {\n"
            "            colgramPruneStaleAuthBelowTop();\n"
            "        }"
        ),
    )


def _patch_main_tabs_activity(repo_path: str, eol_patch_fn) -> None:
    tabs_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "MainTabsActivity.java"
    )

    _eol_replace(
        tabs_path,
        (
            "    @Override\n"
            "    public boolean canBeginSlide() {\n"
            "        final BaseFragment fragment = getCurrentVisibleFragment();\n"
            "        return fragment != null && fragment.canBeginSlide();\n"
            "    }"
        ),
        (
            "    @Override\n"
            "    public boolean isSwipeBackEnabled(MotionEvent event) {\n"
            "        return false;\n"
            "    }\n"
            "\n"
            "    @Override\n"
            "    public boolean canBeginSlide() {\n"
            "        return false;\n"
            "    }"
        ),
        "MainTabsActivity.java disable swipe-back and slide on root tabs",
        eol_patch_fn,
        marker=(
            "    public boolean isSwipeBackEnabled(MotionEvent event) {\n"
            "        return false;\n"
            "    }\n"
            "\n"
            "    @Override\n"
            "    public boolean canBeginSlide() {\n"
            "        return false;\n"
            "    }"
        ),
    )


def _patch_launch_activity(repo_path: str, eol_patch_fn) -> None:
    launch_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "LaunchActivity.java"
    )

    # 1. Purge auth fragments at end of switchToAccount
    _eol_replace(
        launch_path,
        (
            "        updateCurrentConnectionState(currentAccount);\n"
            "\n"
            "        switchingAccount = false;\n"
            "    }"
        ),
        (
            "        updateCurrentConnectionState(currentAccount);\n"
            "\n"
            "        colgramPurgeAuthFragmentsFromAllStacks(null);\n"
            "        switchingAccount = false;\n"
            "    }"
        ),
        "LaunchActivity.java switchToAccount purge auth fragments",
        eol_patch_fn,
        marker="colgramPurgeAuthFragmentsFromAllStacks(null);\n        switchingAccount = false;",
    )

    # 2. Add auth-stack purge & root reset helpers
    _eol_replace(
        launch_path,
        (
            "    public int getMainFragmentsCount() {\n"
            "        return mainFragmentsStack.size();\n"
            "    }"
        ),
        (
            "    public int getMainFragmentsCount() {\n"
            "        return mainFragmentsStack.size();\n"
            "    }\n"
            "\n"
            "    public static boolean colgramIsAuthEntryFragment(BaseFragment fragment) {\n"
            "        if (fragment instanceof IntroActivity) {\n"
            "            return true;\n"
            "        }\n"
            "        if (fragment instanceof LoginActivity) {\n"
            "            return ((LoginActivity) fragment).colgramIsLoginMode();\n"
            "        }\n"
            "        return false;\n"
            "    }\n"
            "\n"
            "    public static boolean colgramIsRootHomeFragment(BaseFragment fragment) {\n"
            "        if (fragment instanceof MainTabsActivity) {\n"
            "            return true;\n"
            "        }\n"
            "        if (fragment instanceof DialogsActivity) {\n"
            "            DialogsActivity dialogs = (DialogsActivity) fragment;\n"
            "            return dialogs.isMainDialogList() && !dialogs.isArchive() && !dialogs.isCommunity();\n"
            "        }\n"
            "        return false;\n"
            "    }\n"
            "\n"
            "    public void colgramPurgeAuthFragmentsFromLayout(INavigationLayout layout, BaseFragment keepFragment) {\n"
            "        if (layout == null || layout.getFragmentStack() == null || layout.getFragmentStack().isEmpty()) {\n"
            "            return;\n"
            "        }\n"
            "        ArrayList<BaseFragment> snapshot = new ArrayList<>(layout.getFragmentStack());\n"
            "        for (int i = 0; i < snapshot.size(); i++) {\n"
            "            BaseFragment f = snapshot.get(i);\n"
            "            if (f == null || f == keepFragment) {\n"
            "                continue;\n"
            "            }\n"
            "            if (colgramIsAuthEntryFragment(f)) {\n"
            "                if (layout instanceof ActionBarLayout) {\n"
            "                    ((ActionBarLayout) layout).colgramRemoveFragmentDirect(f);\n"
            "                } else {\n"
            "                    layout.removeFragmentFromStack(f, true);\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "    }\n"
            "\n"
            "    public void colgramPurgeAuthFragmentsFromAllStacks(BaseFragment keepFragment) {\n"
            "        colgramPurgeAuthFragmentsFromLayout(actionBarLayout, keepFragment);\n"
            "        if (AndroidUtilities.isTablet()) {\n"
            "            colgramPurgeAuthFragmentsFromLayout(layersActionBarLayout, keepFragment);\n"
            "            colgramPurgeAuthFragmentsFromLayout(rightActionBarLayout, keepFragment);\n"
            "            if (layersActionBarLayout != null && layersActionBarLayout.getFragmentStack().isEmpty()\n"
            "                    && layersActionBarLayout.getView() != null) {\n"
            "                layersActionBarLayout.getView().setVisibility(View.GONE);\n"
            "            }\n"
            "        }\n"
            "    }\n"
            "\n"
            "    public void colgramResetToMainTabsAfterAuth(boolean afterSignup) {\n"
            "        boolean wasSwitching = switchingAccount;\n"
            "        switchingAccount = true;\n"
            "        try {\n"
            "            if (AndroidUtilities.isTablet()) {\n"
            "                if (layersActionBarLayout != null) {\n"
            "                    layersActionBarLayout.removeAllFragments();\n"
            "                    if (layersActionBarLayout.getView() != null) {\n"
            "                        layersActionBarLayout.getView().setVisibility(View.GONE);\n"
            "                    }\n"
            "                }\n"
            "                if (rightActionBarLayout != null) {\n"
            "                    rightActionBarLayout.removeAllFragments();\n"
            "                    if (!tabletFullSize) {\n"
            "                        if (backgroundTablet != null) {\n"
            "                            backgroundTablet.setVisibility(View.VISIBLE);\n"
            "                        }\n"
            "                        if (rightActionBarLayout.getView() != null) {\n"
            "                            rightActionBarLayout.getView().setVisibility(View.GONE);\n"
            "                        }\n"
            "                    }\n"
            "                }\n"
            "            }\n"
            "            if (actionBarLayout != null) {\n"
            "                actionBarLayout.removeAllFragments();\n"
            "                Bundle args = new Bundle();\n"
            '                args.putBoolean("afterSignup", afterSignup);\n'
            "                MainTabsActivity mainTabsActivity = new MainTabsActivity();\n"
            "                mainTabsActivity.prepareDialogsActivity(args);\n"
            "                actionBarLayout.addFragmentToStack(mainTabsActivity, INavigationLayout.FORCE_ATTACH_VIEW_AS_FIRST);\n"
            "                actionBarLayout.rebuildFragments(INavigationLayout.REBUILD_FLAG_REBUILD_LAST);\n"
            "            }\n"
            "            if (AndroidUtilities.isTablet()) {\n"
            "                if (layersActionBarLayout != null) {\n"
            "                    layersActionBarLayout.rebuildFragments(INavigationLayout.REBUILD_FLAG_REBUILD_LAST);\n"
            "                }\n"
            "                if (rightActionBarLayout != null) {\n"
            "                    rightActionBarLayout.rebuildFragments(INavigationLayout.REBUILD_FLAG_REBUILD_LAST);\n"
            "                }\n"
            "            }\n"
            "            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.mainUserInfoChanged);\n"
            "            LocaleController.getInstance().loadRemoteLanguages(currentAccount);\n"
            "            RestrictedLanguagesSelectActivity.checkRestrictedLanguages(true);\n"
            "            updateCurrentConnectionState(currentAccount);\n"
            "        } finally {\n"
            "            switchingAccount = wasSwitching;\n"
            "        }\n"
            "    }"
        ),
        "LaunchActivity.java add post-auth stack purge helpers",
        eol_patch_fn,
        marker="public void colgramResetToMainTabsAfterAuth(boolean afterSignup)",
    )

    # 3. handleColgramDeepLink: use MainTabsActivity when authorized, guard colgram://intro
    _eol_replace(
        launch_path,
        (
            "            if (actionBarLayout != null && actionBarLayout.getFragmentStack().isEmpty()) {\n"
            "                presentFragment(new DialogsActivity(null));\n"
            "            }"
        ),
        (
            "            if (actionBarLayout != null && actionBarLayout.getFragmentStack().isEmpty()) {\n"
            "                presentFragment(UserConfig.getActivatedAccountsCount() > 0 ? new MainTabsActivity() : new IntroActivity());\n"
            "            }"
        ),
        "LaunchActivity.java handleColgramDeepLink root MainTabsActivity",
        eol_patch_fn,
    )

    _eol_replace(
        launch_path,
        (
            '                case "intro":\n'
            "                    presentFragment(new IntroActivity());\n"
            "                    return true;"
        ),
        (
            '                case "intro":\n'
            "                    if (UserConfig.getActivatedAccountsCount() > 0) {\n"
            "                        presentFragment(new ColgramSettingsActivity());\n"
            "                    } else {\n"
            "                        presentFragment(new IntroActivity());\n"
            "                    }\n"
            "                    return true;"
        ),
        "LaunchActivity.java handleColgramDeepLink guard intro when authorized",
        eol_patch_fn,
        marker='case "intro":\n                    if (UserConfig.getActivatedAccountsCount() > 0)',
    )

    # 4. needPresentFragment: purge auth fragments whenever presenting root home on an authorized session
    _eol_replace(
        launch_path,
        (
            "    @Override\n"
            "    public boolean needPresentFragment(INavigationLayout layout, INavigationLayout.NavigationParams params) {\n"
            "        BaseFragment fragment = params.fragment;\n"
            "        boolean removeLast = params.removeLast;\n"
            "        boolean forceWithoutAnimation = params.noAnimation;\n"
            "\n"
            "        if (ArticleViewer.hasInstance() && ArticleViewer.getInstance().isVisible()) {"
        ),
        (
            "    @Override\n"
            "    public boolean needPresentFragment(INavigationLayout layout, INavigationLayout.NavigationParams params) {\n"
            "        BaseFragment fragment = params.fragment;\n"
            "        boolean removeLast = params.removeLast;\n"
            "        boolean forceWithoutAnimation = params.noAnimation;\n"
            "\n"
            "        if (colgramIsRootHomeFragment(fragment) && UserConfig.getActivatedAccountsCount() > 0) {\n"
            "            BaseFragment keep = (removeLast && layout != null && !layout.getFragmentStack().isEmpty())\n"
            "                    ? layout.getFragmentStack().get(layout.getFragmentStack().size() - 1)\n"
            "                    : null;\n"
            "            colgramPurgeAuthFragmentsFromAllStacks(keep);\n"
            "        }\n"
            "\n"
            "        if (ArticleViewer.hasInstance() && ArticleViewer.getInstance().isVisible()) {"
        ),
        "LaunchActivity.java needPresentFragment purge auth below root home",
        eol_patch_fn,
        marker="if (colgramIsRootHomeFragment(fragment) && UserConfig.getActivatedAccountsCount() > 0)",
    )

    # 5. needCloseLastFragment: prune stale auth below top before deciding stack.size() <= 1
    _eol_replace(
        launch_path,
        (
            "    @Override\n"
            "    public boolean needCloseLastFragment(INavigationLayout layout) {\n"
            "        if (AndroidUtilities.isTablet()) {"
        ),
        (
            "    @Override\n"
            "    public boolean needCloseLastFragment(INavigationLayout layout) {\n"
            "        if (layout instanceof ActionBarLayout) {\n"
            "            ((ActionBarLayout) layout).colgramPruneStaleAuthBelowTop();\n"
            "        }\n"
            "        if (layout != null && !layout.getFragmentStack().isEmpty()) {\n"
            "            BaseFragment top = layout.getFragmentStack().get(layout.getFragmentStack().size() - 1);\n"
            "            if (colgramIsRootHomeFragment(top) && UserConfig.getActivatedAccountsCount() > 0) {\n"
            "                colgramPurgeAuthFragmentsFromLayout(layout, top);\n"
            "            }\n"
            "        }\n"
            "        if (AndroidUtilities.isTablet()) {"
        ),
        "LaunchActivity.java needCloseLastFragment prune stale auth guard",
        eol_patch_fn,
        marker="((ActionBarLayout) layout).colgramPruneStaleAuthBelowTop();",
    )


def _patch_login_activity(repo_path: str, eol_patch_fn) -> None:
    login_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "LoginActivity.java"
    )

    # 1. Expose colgramIsLoginMode() + clean pre-auth back to IntroActivity when stack.size() <= 1
    _eol_replace(
        login_path,
        (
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
            "        }"
        ),
        (
            "    public boolean colgramIsLoginMode() {\n"
            "        return activityMode == MODE_LOGIN;\n"
            "    }\n"
            "\n"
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
            "            if (!newAccount && activityMode == MODE_LOGIN\n"
            "                    && !UserConfig.getInstance(currentAccount).isClientActivated()\n"
            "                    && (parentLayout == null || parentLayout.getFragmentStack().size() <= 1)) {\n"
            "                boolean hasIntroInMain = AndroidUtilities.isTablet()\n"
            "                        && getParentActivity() instanceof LaunchActivity\n"
            "                        && ((LaunchActivity) getParentActivity()).getActionBarLayout() != null\n"
            "                        && ((LaunchActivity) getParentActivity()).getActionBarLayout().getLastFragment() instanceof IntroActivity;\n"
            "                if (!hasIntroInMain) {\n"
            "                    if (invoked) {\n"
            "                        for (int a = 0; a < views.length; a++) {\n"
            "                            if (views[a] != null) {\n"
            "                                views[a].onDestroyActivity();\n"
            "                            }\n"
            "                        }\n"
            "                        clearCurrentState();\n"
            "                        presentFragment(new IntroActivity(), true);\n"
            "                    }\n"
            "                    return false;\n"
            "                }\n"
            "            }\n"
            "            if (invoked) {\n"
            "                for (int a = 0; a < views.length; a++) {\n"
            "                    if (views[a] != null) {\n"
            "                        views[a].onDestroyActivity();\n"
            "                    }\n"
            "                }\n"
            "                clearCurrentState();\n"
            "            }\n"
            "            return true;\n"
            "        }"
        ),
        "LoginActivity.java colgramIsLoginMode and pre-auth back to IntroActivity",
        eol_patch_fn,
        marker="public boolean colgramIsLoginMode()",
    )

    # 2. needFinishActivity: purge all auth fragments + handle same-slot newAccount re-login
    _eol_replace(
        login_path,
        (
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
            "        }"
        ),
        (
            "        if (getParentActivity() instanceof LaunchActivity) {\n"
            "            LaunchActivity launchActivity = (LaunchActivity) getParentActivity();\n"
            "            if (newAccount) {\n"
            "                boolean sameSelectedSlot = (currentAccount == UserConfig.selectedAccount);\n"
            "                newAccount = false;\n"
            "                if (sameSelectedSlot) {\n"
            "                    launchActivity.colgramResetToMainTabsAfterAuth(afterSignup);\n"
            "                } else {\n"
            "                    pendingSwitchingAccount = true;\n"
            "                    launchActivity.switchToAccount(currentAccount, true, obj -> {\n"
            "                        Bundle args = new Bundle();\n"
            '                        args.putBoolean("afterSignup", afterSignup);\n'
            "                        MainTabsActivity mainTabsActivity = new MainTabsActivity();\n"
            "                        mainTabsActivity.prepareDialogsActivity(args);\n"
            "                        return mainTabsActivity;\n"
            "                    });\n"
            "                    pendingSwitchingAccount = false;\n"
            "                    launchActivity.colgramPurgeAuthFragmentsFromAllStacks(null);\n"
            "                    finishFragment();\n"
            "                }\n"
            "            } else {\n"
            "                launchActivity.colgramPurgeAuthFragmentsFromAllStacks(this);\n"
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
            "        }"
        ),
        "LoginActivity.java needFinishActivity purge auth stack",
        eol_patch_fn,
        marker="launchActivity.colgramPurgeAuthFragmentsFromAllStacks(this);",
    )

    # 3. AccountAlreadyLoggedIn (phone) same-slot guard
    _eol_replace(
        login_path,
        (
            '                            builder.setPositiveButton(getString("AccountSwitch", R.string.AccountSwitch), (dialog, which) -> {\n'
            "                                if (UserConfig.selectedAccount != num) {\n"
            "                                    ((LaunchActivity) getParentActivity()).switchToAccount(num, true);\n"
            "                                }\n"
            "                                finishFragment();\n"
            "                            });"
        ),
        (
            '                            builder.setPositiveButton(getString("AccountSwitch", R.string.AccountSwitch), (dialog, which) -> {\n'
            "                                LaunchActivity launchActivity = (LaunchActivity) getParentActivity();\n"
            "                                if (UserConfig.selectedAccount != num) {\n"
            "                                    launchActivity.switchToAccount(num, true);\n"
            "                                } else {\n"
            "                                    launchActivity.colgramPurgeAuthFragmentsFromAllStacks(LoginActivity.this);\n"
            "                                    if (parentLayout != null && parentLayout.getFragmentStack().size() <= 1) {\n"
            "                                        launchActivity.colgramResetToMainTabsAfterAuth(false);\n"
            "                                        return;\n"
            "                                    }\n"
            "                                }\n"
            "                                finishFragment();\n"
            "                            });"
        ),
        "LoginActivity.java AccountAlreadyLoggedIn phone switch/reset guard",
        eol_patch_fn,
        marker="launchActivity.colgramPurgeAuthFragmentsFromAllStacks(LoginActivity.this);\n                                    if (parentLayout != null && parentLayout.getFragmentStack().size() <= 1) {\n                                        launchActivity.colgramResetToMainTabsAfterAuth(false);\n                                        return;\n                                    }\n                                }\n                                finishFragment();",
    )

    # 4. AccountAlreadyLoggedIn (passkey) same-slot guard
    _eol_replace(
        login_path,
        (
            "                        if (userConfig.getClientUserId() == userId && ConnectionsManager.getInstance(a).isTestBackend() == testBackend) {\n"
            "                            if (UserConfig.selectedAccount != a) {\n"
            "                                ((LaunchActivity) getParentActivity()).switchToAccount(a, true);\n"
            "                            }\n"
            "                            finishFragment();\n"
            "                            needHideProgress(false);\n"
            "                            return;\n"
            "                        }"
        ),
        (
            "                        if (userConfig.getClientUserId() == userId && ConnectionsManager.getInstance(a).isTestBackend() == testBackend) {\n"
            "                            LaunchActivity launchActivity = (LaunchActivity) getParentActivity();\n"
            "                            if (UserConfig.selectedAccount != a) {\n"
            "                                launchActivity.switchToAccount(a, true);\n"
            "                            } else {\n"
            "                                launchActivity.colgramPurgeAuthFragmentsFromAllStacks(LoginActivity.this);\n"
            "                                if (parentLayout != null && parentLayout.getFragmentStack().size() <= 1) {\n"
            "                                    launchActivity.colgramResetToMainTabsAfterAuth(false);\n"
            "                                    needHideProgress(false);\n"
            "                                    return;\n"
            "                                }\n"
            "                            }\n"
            "                            finishFragment();\n"
            "                            needHideProgress(false);\n"
            "                            return;\n"
            "                        }"
        ),
        "LoginActivity.java passkey already-logged-in switch/reset guard",
        eol_patch_fn,
        marker="launchActivity.colgramResetToMainTabsAfterAuth(false);\n                                    needHideProgress(false);",
    )


def _patch_two_step_setup_activity(repo_path: str, eol_patch_fn) -> None:
    tsv_path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "TwoStepVerificationSetupActivity.java",
    )

    _eol_replace(
        tsv_path,
        (
            "                } else if (fromRegistration) {\n"
            "                    final Bundle args = new Bundle();\n"
            '                    args.putBoolean("afterSignup", true);\n'
            "                    MainTabsActivity mainTabsActivity = new MainTabsActivity();\n"
            "                    mainTabsActivity.prepareDialogsActivity(args);\n"
            "                    presentFragment(mainTabsActivity, true);\n"
            "                }"
        ),
        (
            "                } else if (fromRegistration) {\n"
            "                    if (getParentActivity() instanceof LaunchActivity) {\n"
            "                        ((LaunchActivity) getParentActivity()).colgramPurgeAuthFragmentsFromAllStacks(this);\n"
            "                    }\n"
            "                    final Bundle args = new Bundle();\n"
            '                    args.putBoolean("afterSignup", true);\n'
            "                    MainTabsActivity mainTabsActivity = new MainTabsActivity();\n"
            "                    mainTabsActivity.prepareDialogsActivity(args);\n"
            "                    presentFragment(mainTabsActivity, true);\n"
            "                }"
        ),
        "TwoStepVerificationSetupActivity.java purge auth before MainTabsActivity after registration",
        eol_patch_fn,
        marker="((LaunchActivity) getParentActivity()).colgramPurgeAuthFragmentsFromAllStacks(this);\n                    final Bundle args",
    )

    _eol_replace(
        tsv_path,
        (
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
            "    }"
        ),
        (
            "    @Override\n"
            "    public boolean isSwipeBackEnabled(MotionEvent event) {\n"
            "        if (parentLayout instanceof org.telegram.ui.ActionBar.ActionBarLayout) {\n"
            "            ((org.telegram.ui.ActionBar.ActionBarLayout) parentLayout).colgramPruneStaleAuthBelowTop();\n"
            "        }\n"
            "        if (otherwiseReloginDays >= 0 && parentLayout != null && parentLayout.getFragmentStack().size() == 1) {\n"
            "            return false;\n"
            "        }\n"
            "        return super.isSwipeBackEnabled(event);\n"
            "    }\n"
            "\n"
            "    @Override\n"
            "    public boolean onBackPressed(boolean invoked) {\n"
            "        if (parentLayout instanceof org.telegram.ui.ActionBar.ActionBarLayout) {\n"
            "            ((org.telegram.ui.ActionBar.ActionBarLayout) parentLayout).colgramPruneStaleAuthBelowTop();\n"
            "        }\n"
            "        if (otherwiseReloginDays >= 0 && parentLayout != null && parentLayout.getFragmentStack().size() == 1) {\n"
            "            if (invoked) showSetForcePasswordAlert();\n"
            "            return false;\n"
            "        }\n"
            "        if (invoked) finishFragment(); // ???\n"
            "        return true;\n"
            "    }"
        ),
        "TwoStepVerificationSetupActivity.java prune stale auth in back/swipe guards",
        eol_patch_fn,
        marker="((org.telegram.ui.ActionBar.ActionBarLayout) parentLayout).colgramPruneStaleAuthBelowTop();",
    )

    _eol_replace(
        tsv_path,
        (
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
            "    }"
        ),
        (
            "    @Override\n"
            "    public void finishFragment() {\n"
            "        if (getParentActivity() instanceof LaunchActivity && (fromRegistration || otherwiseReloginDays >= 0)) {\n"
            "            ((LaunchActivity) getParentActivity()).colgramPurgeAuthFragmentsFromAllStacks(this);\n"
            "        }\n"
            "        if (otherwiseReloginDays >= 0 && parentLayout != null && parentLayout.getFragmentStack().size() == 1) {\n"
            "            final Bundle args = new Bundle();\n"
            '            args.putBoolean("afterSignup", true);\n'
            "            MainTabsActivity mainTabsActivity = new MainTabsActivity();\n"
            "            mainTabsActivity.prepareDialogsActivity(args);\n"
            "            presentFragment(mainTabsActivity, true);\n"
            "        } else {\n"
            "            super.finishFragment();\n"
            "        }\n"
            "    }"
        ),
        "TwoStepVerificationSetupActivity.java purge auth in finishFragment",
        eol_patch_fn,
        marker="if (getParentActivity() instanceof LaunchActivity && (fromRegistration || otherwiseReloginDays >= 0))",
    )


def apply(repo_path: str, patch_file_fn, eol_patch_fn) -> None:
    _ = patch_file_fn
    _patch_intro_activity(repo_path, eol_patch_fn)
    _patch_action_bar_layout(repo_path, eol_patch_fn)
    _patch_main_tabs_activity(repo_path, eol_patch_fn)
    _patch_launch_activity(repo_path, eol_patch_fn)
    _patch_login_activity(repo_path, eol_patch_fn)
    _patch_two_step_setup_activity(repo_path, eol_patch_fn)
