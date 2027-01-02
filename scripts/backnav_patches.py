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


def _is_full_telegram_source(norm) -> bool:
    return norm is not None and "package org.telegram." in norm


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

    _cg59_abl_helpers = (
        "    // colgram-cg59-safe-detach-attach\n"
        "    private boolean colgramDetachViewSafe(View view, BaseFragment ownerFragment, boolean inLayout) {\n"
        "        if (view == null) {\n"
        "            return true;\n"
        "        }\n"
        "        android.view.ViewParent initialParent = view.getParent();\n"
        "        if (initialParent == null) {\n"
        "            return true;\n"
        "        }\n"
        "        if (ownerFragment != null) {\n"
        "            try {\n"
        "                ownerFragment.onRemoveFromParent();\n"
        "            } catch (Throwable t) {\n"
        "                FileLog.e(t);\n"
        "            }\n"
        "        }\n"
        "        for (int attempt = 0; attempt < 4; attempt++) {\n"
        "            android.view.ViewParent vp = view.getParent();\n"
        "            if (vp == null) {\n"
        "                return true;\n"
        "            }\n"
        "            if (!(vp instanceof ViewGroup)) {\n"
        "                return false;\n"
        "            }\n"
        "            ViewGroup parent = (ViewGroup) vp;\n"
        "            try {\n"
        "                if (view.getAnimation() != null) {\n"
        "                    view.clearAnimation();\n"
        "                }\n"
        "                parent.endViewTransition(view);\n"
        "            } catch (Throwable t) {\n"
        "                FileLog.e(t);\n"
        "            }\n"
        "            if (view.getParent() == null) {\n"
        "                return true;\n"
        "            }\n"
        "            try {\n"
        "                if (inLayout && attempt == 0) {\n"
        "                    parent.removeViewInLayout(view);\n"
        "                } else {\n"
        "                    parent.removeView(view);\n"
        "                }\n"
        "            } catch (Throwable t) {\n"
        "                FileLog.e(t);\n"
        "            }\n"
        "            if (view.getParent() == null) {\n"
        "                return true;\n"
        "            }\n"
        "            try {\n"
        "                if (parent.indexOfChild(view) < 0) {\n"
        "                    parent.clearDisappearingChildren();\n"
        "                    parent.endViewTransition(view);\n"
        "                }\n"
        "            } catch (Throwable t) {\n"
        "                FileLog.e(t);\n"
        "            }\n"
        "        }\n"
        "        return view.getParent() == null;\n"
        "    }\n"
        "\n"
        "    private View colgramEnsureAttachedToContainer(\n"
        "            LayoutContainer target,\n"
        "            BaseFragment fragment,\n"
        "            View fragmentView,\n"
        "            int index,\n"
        "            ViewGroup.LayoutParams params,\n"
        "            boolean makeTargetVisible) {\n"
        "        if (target == null) {\n"
        "            return fragmentView;\n"
        "        }\n"
        "        if (fragmentView == null) {\n"
        "            if (makeTargetVisible) {\n"
        "                target.setVisibility(View.VISIBLE);\n"
        "            }\n"
        "            return null;\n"
        "        }\n"
        "        if (fragmentView.getParent() != null) {\n"
        "            colgramDetachViewSafe(fragmentView, fragment, false);\n"
        "        }\n"
        "        if (makeTargetVisible) {\n"
        "            target.setVisibility(View.VISIBLE);\n"
        "        }\n"
        "        if (fragmentView.getParent() == target) {\n"
        "            if (params != null) {\n"
        "                fragmentView.setLayoutParams(params);\n"
        "            }\n"
        "            target.bringChildToFront(fragmentView);\n"
        "            return fragmentView;\n"
        "        }\n"
        "        if (fragmentView.getParent() != null && fragment != null && parentActivity != null) {\n"
        '            FileLog.e("ActionBarLayout: fragmentView stuck in foreign parent; recreating view for " + fragment.getClass().getSimpleName());\n'
        "            fragment.fragmentView = null;\n"
        "            View recreated = fragment.performCreateView(parentActivity);\n"
        "            if (recreated != null) {\n"
        "                fragment.fragmentView = recreated;\n"
        "                fragmentView = recreated;\n"
        "                if (fragment.isSupportEdgeToEdge() && fragment.drawEdgeNavigationBar()) {\n"
        "                    ViewCompat.setOnApplyWindowInsetsListener(fragmentView, fragment::onInsetsInternal);\n"
        "                    target.invalidate();\n"
        "                }\n"
        "                if (fragmentView.getParent() != null) {\n"
        "                    colgramDetachViewSafe(fragmentView, fragment, false);\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        if (fragmentView.getParent() == null) {\n"
        "            if (index >= 0 && params != null) {\n"
        "                target.addView(fragmentView, Utilities.clamp(index, target.getChildCount(), 0), params);\n"
        "            } else if (params != null) {\n"
        "                target.addView(fragmentView, params);\n"
        "            } else {\n"
        "                target.addView(fragmentView);\n"
        "            }\n"
        "        } else if (fragmentView.getParent() == target) {\n"
        "            if (params != null) {\n"
        "                fragmentView.setLayoutParams(params);\n"
        "            }\n"
        "            target.bringChildToFront(fragmentView);\n"
        "        }\n"
        "        return fragmentView;\n"
        "    }\n"
        "\n"
        "    private void colgramAttachActionBarSafe(LayoutContainer target, ActionBar actionBar) {\n"
        "        if (target == null || actionBar == null) {\n"
        "            return;\n"
        "        }\n"
        "        if (removeActionBarExtraHeight) {\n"
        "            actionBar.setOccupyStatusBar(false);\n"
        "        }\n"
        "        colgramDetachViewSafe(actionBar, null, false);\n"
        "        if (actionBar.getParent() == null) {\n"
        "            target.addView(actionBar);\n"
        "        } else if (actionBar.getParent() == target) {\n"
        "            target.bringChildToFront(actionBar);\n"
        "        } else {\n"
        '            FileLog.e("ActionBarLayout: actionBar stuck in foreign parent; skipping duplicate addView");\n'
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
        "        // colgram-cg59-remove-direct-full-detach\n"
        "        if (!fragmentsStack.contains(fragment)) {\n"
        "            return;\n"
        "        }\n"
        "        if (fragment.fragmentView != null) {\n"
        "            colgramDetachViewSafe(fragment.fragmentView, fragment, false);\n"
        "        }\n"
        "        if (fragment.actionBar != null && fragment.actionBar.shouldAddToContainer()) {\n"
        "            colgramDetachViewSafe(fragment.actionBar, null, false);\n"
        "        }\n"
        "        fragment.detachSheets();\n"
        "        // colgram-cg44-remove-direct-finishing\n"
        "        if (!fragment.isFinished) {\n"
        "            fragment.setFinishing(true);\n"
        "            fragment.onPause();\n"
        "            fragment.onFragmentDestroy();\n"
        "        }\n"
        "        fragment.setParentLayout(null);\n"
        "        if (fragment.fragmentView != null && fragment.fragmentView.getParent() != null) {\n"
        "            colgramDetachViewSafe(fragment.fragmentView, null, false);\n"
        "        }\n"
        "        if (fragment.actionBar != null && fragment.actionBar.shouldAddToContainer() && fragment.actionBar.getParent() != null) {\n"
        "            colgramDetachViewSafe(fragment.actionBar, null, false);\n"
        "        }\n"
        "        fragmentsStack.remove(fragment);\n"
        '        onFragmentStackChanged("colgramRemoveFragmentDirect");\n'
        "    }\n"
        "\n"
        "    public void colgramPruneStaleAuthBelowTop() {\n"
        "        if (fragmentsStack.size() <= 1 || checkTransitionAnimation() || startedTracking || animationInProgress || predictiveBackInProgress || inPreviewMode) {\n"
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
    )

    _cg44_abl_helpers = (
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
        "        // colgram-cg44-remove-direct-finishing\n"
        "        if (!fragment.isFinished) {\n"
        "            fragment.setFinishing(true);\n"
        "            fragment.onPause();\n"
        "            fragment.onFragmentDestroy();\n"
        "        }\n"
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
    )

    # 1. Helper methods: safe detach/attach + direct removal + stale auth pruning below top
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
            + _cg59_abl_helpers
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

    # 4. Prune and guard animationInProgress/predictiveBackInProgress in onBackPressed (CG13+CG59)
    _abl_norm = _read_norm(abl_path)
    if _abl_norm is None or "// colgram-cg59-onbackpressed-anim-guard" not in _abl_norm:
        _onback_cg13 = (
            "    @Override\n"
            "    public void onBackPressed() {\n"
            "        if (transitionAnimationPreviewMode || startedTracking || checkTransitionAnimation() || fragmentsStack.isEmpty()) {\n"
            "            return;\n"
            "        }\n"
            "        colgramPruneStaleAuthBelowTop();\n"
            "        if (GroupCallPip.onBackPressed()) {"
        )
        _onback_orig = (
            "    @Override\n"
            "    public void onBackPressed() {\n"
            "        if (transitionAnimationPreviewMode || startedTracking || checkTransitionAnimation() || fragmentsStack.isEmpty()) {\n"
            "            return;\n"
            "        }\n"
            "        if (GroupCallPip.onBackPressed()) {"
        )
        _onback_new = (
            "    @Override\n"
            "    public void onBackPressed() {\n"
            "        // colgram-cg59-onbackpressed-anim-guard\n"
            "        if (transitionAnimationPreviewMode || startedTracking || animationInProgress || predictiveBackInProgress || checkTransitionAnimation() || fragmentsStack.isEmpty()) {\n"
            "            return;\n"
            "        }\n"
            "        colgramPruneStaleAuthBelowTop();\n"
            "        if (GroupCallPip.onBackPressed()) {"
        )
        _onback_old = _onback_cg13 if (_abl_norm is not None and _onback_cg13 in _abl_norm) else _onback_orig
        _eol_replace(
            abl_path,
            _onback_old,
            _onback_new,
            "ActionBarLayout.java prune stale auth and guard slide/predictive back in onBackPressed",
            eol_patch_fn,
            marker="// colgram-cg59-onbackpressed-anim-guard",
        )

    # 5. Guard active slide/predictive-back and prune before needCloseLastFragment in closeLastFragment (CG13+CG59)
    _abl_norm = _read_norm(abl_path)
    if _abl_norm is None or "// colgram-cg59-close-slide-guard" not in _abl_norm:
        _close_cg13 = (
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
        )
        _close_orig = (
            "    public void closeLastFragment(boolean animated, boolean forceNoAnimation) {\n"
            "        BaseFragment fragment = getLastFragment();\n"
            "        if (fragment != null && fragment.closeLastFragment()) {\n"
            "            return;\n"
            "        }\n"
            "        if (delegate != null && !delegate.needCloseLastFragment(this) || checkTransitionAnimation() || fragmentsStack.isEmpty()) {\n"
            "            return;\n"
            "        }"
        )
        _close_new = (
            "    public void closeLastFragment(boolean animated, boolean forceNoAnimation) {\n"
            "        BaseFragment fragment = getLastFragment();\n"
            "        if (fragment != null && fragment.closeLastFragment()) {\n"
            "            return;\n"
            "        }\n"
            "        // colgram-cg59-close-slide-guard\n"
            "        if (animationInProgress) {\n"
            "            if (!backAnimatorIsBack) {\n"
            "                return;\n"
            "            }\n"
            "            if (backAnimator != null) {\n"
            "                backAnimator.end();\n"
            "                backAnimator = null;\n"
            "            }\n"
            "            if (animationInProgress) {\n"
            "                return;\n"
            "            }\n"
            "        } else if (startedTracking || predictiveBackInProgress || predictiveInput) {\n"
            "            maybeStartTracking = false;\n"
            "            predictiveBackInProgress = false;\n"
            "            predictiveInput = false;\n"
            "            onSlideAnimationEnd(true);\n"
            "        }\n"
            "        if (!checkTransitionAnimation() && !fragmentsStack.isEmpty()) {\n"
            "            colgramPruneStaleAuthBelowTop();\n"
            "        }\n"
            "        if (delegate != null && !delegate.needCloseLastFragment(this) || checkTransitionAnimation() || fragmentsStack.isEmpty()) {\n"
            "            return;\n"
            "        }"
        )
        _close_old = _close_cg13 if (_abl_norm is not None and _close_cg13 in _abl_norm) else _close_orig
        _eol_replace(
            abl_path,
            _close_old,
            _close_new,
            "ActionBarLayout.java guard active slide and prune stale auth in closeLastFragment",
            eol_patch_fn,
            marker="// colgram-cg59-close-slide-guard",
        )

    # 6. CG44: Upgrade legacy colgramRemoveFragmentDirect on already-patched trees
    _eol_replace(
        abl_path,
        (
            "        fragment.onPause();\n"
            "        fragment.onFragmentDestroy();\n"
            "        fragment.setParentLayout(null);\n"
            "        fragmentsStack.remove(fragment);\n"
            '        onFragmentStackChanged("colgramRemoveFragmentDirect");'
        ),
        (
            "        // colgram-cg44-remove-direct-finishing\n"
            "        if (!fragment.isFinished) {\n"
            "            fragment.setFinishing(true);\n"
            "            fragment.onPause();\n"
            "            fragment.onFragmentDestroy();\n"
            "        }\n"
            "        fragment.setParentLayout(null);\n"
            "        fragmentsStack.remove(fragment);\n"
            '        onFragmentStackChanged("colgramRemoveFragmentDirect");'
        ),
        "ActionBarLayout.java colgramRemoveFragmentDirect finishing guard",
        eol_patch_fn,
        marker="// colgram-cg44-remove-direct-finishing",
    )

    # 6b. CG59: Upgrade CG44 colgramRemoveFragmentDirect + colgramPruneStaleAuthBelowTop with safe detach/attach helpers
    _eol_replace(
        abl_path,
        _cg44_abl_helpers,
        _cg59_abl_helpers,
        "ActionBarLayout.java upgrade colgramRemoveFragmentDirect with safe detach/attach helpers (CG59)",
        eol_patch_fn,
        marker="// colgram-cg59-safe-detach-attach",
    )

    # 7. CG44: Guard fragmentsStack.size() >= 2 in animateBackEndAnimation
    _eol_replace(
        abl_path,
        (
            "        Animator customTransition = currentFragment.getCustomSlideTransition(false, backAnimation, distToMove);\n"
            "        if (customTransition != null) {\n"
            "            animatorSet.playTogether(customTransition);\n"
            "        }\n"
            "\n"
            "        BaseFragment lastFragment = fragmentsStack.get(fragmentsStack.size() - 2);"
        ),
        (
            "        Animator customTransition = currentFragment.getCustomSlideTransition(false, backAnimation, distToMove);\n"
            "        if (customTransition != null) {\n"
            "            animatorSet.playTogether(customTransition);\n"
            "        }\n"
            "\n"
            "        // colgram-cg44-back-stack-bounds\n"
            "        BaseFragment lastFragment = fragmentsStack.size() >= 2 ? fragmentsStack.get(fragmentsStack.size() - 2) : null;"
        ),
        "ActionBarLayout.java animateBackEndAnimation stack bounds guard",
        eol_patch_fn,
        marker="// colgram-cg44-back-stack-bounds",
    )

    # 8. CG44: Set finishing before onFragmentDestroy in removeFragmentFromStackInternal
    _eol_replace(
        abl_path,
        (
            "            if (fragmentsStack.get(fragmentsStack.size() - 1) == fragment && fragmentsStack.size() > 1) {\n"
            "                fragment.finishFragment(false);\n"
            "            } else {\n"
            "                fragment.onPause();\n"
            "                fragment.onFragmentDestroy();\n"
            "                fragment.setParentLayout(null);\n"
            "                fragmentsStack.remove(fragment);\n"
            '                onFragmentStackChanged("removeFragmentFromStackInternal " + allowFinishFragment);\n'
            "            }"
        ),
        (
            "            if (fragmentsStack.get(fragmentsStack.size() - 1) == fragment && fragmentsStack.size() > 1) {\n"
            "                fragment.finishFragment(false);\n"
            "            } else {\n"
            "                // colgram-cg44-remove-internal-finishing\n"
            "                if (!fragment.isFinished) {\n"
            "                    fragment.setFinishing(true);\n"
            "                    fragment.onPause();\n"
            "                    fragment.onFragmentDestroy();\n"
            "                }\n"
            "                fragment.setParentLayout(null);\n"
            "                fragmentsStack.remove(fragment);\n"
            '                onFragmentStackChanged("removeFragmentFromStackInternal " + allowFinishFragment);\n'
            "            }"
        ),
        "ActionBarLayout.java removeFragmentFromStackInternal finishing guard",
        eol_patch_fn,
        marker="// colgram-cg44-remove-internal-finishing",
    )

    # 9-17. CG59: Full ActionBarLayout.java parent/child detach-attach hardening (real Telegram-Src)
    _abl_full = _read_norm(abl_path)
    if _is_full_telegram_source(_abl_full):
        # 9. Defense-in-depth guard in LayoutContainer.addView
        _lc_addview_134 = (
            "        @Override\n"
            "        public void addView(View child, int index, ViewGroup.LayoutParams params) {\n"
            "            super.addView(child, index, params);\n"
            "            applyInsets(this);\n"
            "        }"
        )
        _lc_addview_1210 = (
            "        @Override\n"
            "        public void addView(View child, int index, ViewGroup.LayoutParams params) {\n"
            "            super.addView(child, index, params);\n"
            "            ViewCompat.requestApplyInsets(this);\n"
            "        }"
        )
        _lc_use_134 = _abl_full is not None and _lc_addview_134 in _abl_full
        _lc_insets_call = "applyInsets(this);" if _lc_use_134 else "ViewCompat.requestApplyInsets(this);"
        _eol_replace(
            abl_path,
            _lc_addview_134 if _lc_use_134 else _lc_addview_1210,
            (
                "        @Override\n"
                "        public void addView(View child, int index, ViewGroup.LayoutParams params) {\n"
                "            // colgram-cg59-layoutcontainer-addview-guard\n"
                "            if (child == null) {\n"
                "                return;\n"
                "            }\n"
                "            if (child.getParent() != null) {\n"
                "                colgramDetachViewSafe(child, null, false);\n"
                "                if (child.getParent() == this) {\n"
                "                    if (params != null) {\n"
                "                        child.setLayoutParams(checkLayoutParams(params) ? params : generateLayoutParams(params));\n"
                "                    }\n"
                "                    bringChildToFront(child);\n"
                "                    " + _lc_insets_call + "\n"
                "                    return;\n"
                "                }\n"
                "                if (child.getParent() != null) {\n"
                '                    FileLog.e("ActionBarLayout.LayoutContainer.addView: child still has parent; skipping duplicate addView: " + child.getClass().getName());\n'
                "                    return;\n"
                "                }\n"
                "            }\n"
                "            super.addView(child, index, params);\n"
                "            " + _lc_insets_call + "\n"
                "        }"
            ),
            "ActionBarLayout.java LayoutContainer.addView parent-safety guard (CG59)",
            eol_patch_fn,
            marker="// colgram-cg59-layoutcontainer-addview-guard",
        )

        # 10. onSlideAnimationEnd: safe detach on cancel & complete flag reset on < 2 early exit
        _eol_replace(
            abl_path,
            (
                "    private void onSlideAnimationEnd(final boolean backAnimation) {\n"
                "        if (!backAnimation) {\n"
                "            if (fragmentsStack.size() < 2) {\n"
                '                checkBlackScreen("onSlideAnimationEnd exit");\n'
                "                return;\n"
                "            }\n"
                "            BaseFragment lastFragment = fragmentsStack.get(fragmentsStack.size() - 1);\n"
                "            lastFragment.prepareFragmentToSlide(true, false);\n"
                "            lastFragment.onPause();\n"
                "            lastFragment.onFragmentDestroy();\n"
                "            lastFragment.setParentLayout(null);"
            ),
            (
                "    private void onSlideAnimationEnd(final boolean backAnimation) {\n"
                "        // colgram-cg59-slide-end-safe-detach\n"
                "        if (!backAnimation) {\n"
                "            if (fragmentsStack.size() < 2) {\n"
                '                checkBlackScreen("onSlideAnimationEnd exit");\n'
                "                containerViewBack.setVisibility(View.INVISIBLE);\n"
                "                startedTracking = false;\n"
                "                animationInProgress = false;\n"
                "                predictiveBackInProgress = false;\n"
                "                predictiveInput = false;\n"
                "                layoutToIgnore = null;\n"
                "                containerView.setTranslationX(0);\n"
                "                containerViewBack.setTranslationX(0);\n"
                "                containerView.setLayerType(LAYER_TYPE_NONE, null);\n"
                "                setInnerTranslationX(0);\n"
                "                return;\n"
                "            }\n"
                "            BaseFragment lastFragment = fragmentsStack.get(fragmentsStack.size() - 1);\n"
                "            lastFragment.prepareFragmentToSlide(true, false);\n"
                "            lastFragment.onPause();\n"
                "            lastFragment.onFragmentDestroy();\n"
                "            lastFragment.setParentLayout(null);\n"
                "            if (lastFragment.fragmentView != null && lastFragment.fragmentView.getParent() != null) {\n"
                "                colgramDetachViewSafe(lastFragment.fragmentView, null, true);\n"
                "            }\n"
                "            if (lastFragment.actionBar != null && lastFragment.actionBar.shouldAddToContainer() && lastFragment.actionBar.getParent() != null) {\n"
                "                colgramDetachViewSafe(lastFragment.actionBar, null, true);\n"
                "            }\n"
                "            lastFragment.detachSheets();"
            ),
            "ActionBarLayout.java onSlideAnimationEnd forward cleanup and exit reset (CG59)",
            eol_patch_fn,
            marker="// colgram-cg59-slide-end-safe-detach",
        )

        _eol_replace(
            abl_path,
            (
                "                if (lastFragment.fragmentView != null) {\n"
                "                    ViewGroup parent = (ViewGroup) lastFragment.fragmentView.getParent();\n"
                "                    if (parent != null) {\n"
                "                        lastFragment.onRemoveFromParent();\n"
                "                        parent.removeViewInLayout(lastFragment.fragmentView);\n"
                "                    }\n"
                "                }\n"
                "                if (lastFragment.actionBar != null && lastFragment.actionBar.shouldAddToContainer()) {\n"
                "                    ViewGroup parent = (ViewGroup) lastFragment.actionBar.getParent();\n"
                "                    if (parent != null) {\n"
                "                        parent.removeViewInLayout(lastFragment.actionBar);\n"
                "                    }\n"
                "                }\n"
                "                lastFragment.detachSheets();"
            ),
            (
                "                // colgram-cg59-slide-cancel-safe-detach\n"
                "                if (lastFragment.fragmentView != null) {\n"
                "                    colgramDetachViewSafe(lastFragment.fragmentView, lastFragment, true);\n"
                "                }\n"
                "                if (lastFragment.actionBar != null && lastFragment.actionBar.shouldAddToContainer()) {\n"
                "                    colgramDetachViewSafe(lastFragment.actionBar, null, true);\n"
                "                }\n"
                "                lastFragment.detachSheets();"
            ),
            "ActionBarLayout.java onSlideAnimationEnd cancel safe detach (CG59)",
            eol_patch_fn,
            marker="// colgram-cg59-slide-cancel-safe-detach",
        )

        # 11. prepareForMoving: detach before VISIBLE + safe attach
        _eol_replace(
            abl_path,
            (
                "    private void prepareForMoving() {\n"
                "        maybeStartTracking = false;\n"
                "        startedTracking = true;\n"
                "        layoutToIgnore = containerViewBack;\n"
                "        containerViewBack.setVisibility(View.VISIBLE);\n"
                "        beginTrackingSent = false;\n"
                "\n"
                "        BaseFragment lastFragment = fragmentsStack.get(fragmentsStack.size() - 2);\n"
                "        View fragmentView = lastFragment.fragmentView;\n"
                "        if (fragmentView == null) {\n"
                "            fragmentView = lastFragment.performCreateView(parentActivity);\n"
                "            if (fragmentView != null && lastFragment.isSupportEdgeToEdge() && lastFragment.drawEdgeNavigationBar()) {\n"
                "                ViewCompat.setOnApplyWindowInsetsListener(fragmentView, lastFragment::onInsetsInternal);\n"
                "                containerViewBack.invalidate();\n"
                "            }\n"
                "        }\n"
                "        ViewGroup parent = (ViewGroup) fragmentView.getParent();\n"
                "        if (parent != null) {\n"
                "            lastFragment.onRemoveFromParent();\n"
                "            parent.removeView(fragmentView);\n"
                "        }\n"
                "        containerViewBack.addView(fragmentView);\n"
                "        containerViewBack.setShouldHandleBottomInsets(lastFragment.getEdgeToEdgeSupportMode());\n"
                "        containerViewBack.setDrawNavigationBar(lastFragment.drawEdgeNavigationBar());\n"
                "        FrameLayout.LayoutParams layoutParams = (FrameLayout.LayoutParams) fragmentView.getLayoutParams();\n"
                "        layoutParams.width = LayoutHelper.MATCH_PARENT;\n"
                "        layoutParams.height = LayoutHelper.MATCH_PARENT;\n"
                "        layoutParams.topMargin = layoutParams.bottomMargin = layoutParams.rightMargin = layoutParams.leftMargin = 0;\n"
                "        fragmentView.setLayoutParams(layoutParams);\n"
                "        if (lastFragment.actionBar != null && lastFragment.actionBar.shouldAddToContainer()) {\n"
                "            AndroidUtilities.removeFromParent(lastFragment.actionBar);\n"
                "            if (removeActionBarExtraHeight) {\n"
                "                lastFragment.actionBar.setOccupyStatusBar(false);\n"
                "            }\n"
                "            containerViewBack.addView(lastFragment.actionBar);\n"
                "        }"
            ),
            (
                "    private void prepareForMoving() {\n"
                "        // colgram-cg59-prepare-moving-safe-attach\n"
                "        maybeStartTracking = false;\n"
                "        if (fragmentsStack.size() < 2) {\n"
                "            startedTracking = false;\n"
                "            layoutToIgnore = null;\n"
                "            return;\n"
                "        }\n"
                "        startedTracking = true;\n"
                "        layoutToIgnore = containerViewBack;\n"
                "        beginTrackingSent = false;\n"
                "\n"
                "        BaseFragment lastFragment = fragmentsStack.get(fragmentsStack.size() - 2);\n"
                "        View fragmentView = lastFragment.fragmentView;\n"
                "        if (fragmentView == null) {\n"
                "            fragmentView = lastFragment.performCreateView(parentActivity);\n"
                "            if (fragmentView != null && lastFragment.isSupportEdgeToEdge() && lastFragment.drawEdgeNavigationBar()) {\n"
                "                ViewCompat.setOnApplyWindowInsetsListener(fragmentView, lastFragment::onInsetsInternal);\n"
                "                containerViewBack.invalidate();\n"
                "            }\n"
                "        }\n"
                "        fragmentView = colgramEnsureAttachedToContainer(containerViewBack, lastFragment, fragmentView, -1, null, true);\n"
                "        containerViewBack.setShouldHandleBottomInsets(lastFragment.getEdgeToEdgeSupportMode());\n"
                "        containerViewBack.setDrawNavigationBar(lastFragment.drawEdgeNavigationBar());\n"
                "        if (fragmentView != null && fragmentView.getLayoutParams() instanceof FrameLayout.LayoutParams) {\n"
                "            FrameLayout.LayoutParams layoutParams = (FrameLayout.LayoutParams) fragmentView.getLayoutParams();\n"
                "            layoutParams.width = LayoutHelper.MATCH_PARENT;\n"
                "            layoutParams.height = LayoutHelper.MATCH_PARENT;\n"
                "            layoutParams.topMargin = layoutParams.bottomMargin = layoutParams.rightMargin = layoutParams.leftMargin = 0;\n"
                "            fragmentView.setLayoutParams(layoutParams);\n"
                "        }\n"
                "        if (lastFragment.actionBar != null && lastFragment.actionBar.shouldAddToContainer()) {\n"
                "            colgramAttachActionBarSafe(containerViewBack, lastFragment.actionBar);\n"
                "        }"
            ),
            "ActionBarLayout.java prepareForMoving safe detach and attach (CG59)",
            eol_patch_fn,
            marker="// colgram-cg59-prepare-moving-safe-attach",
        )

        # 12. presentFragmentInternalRemoveOld: bounded retry detach so views never stay stuck in containerViewBack
        _eol_replace(
            abl_path,
            (
                "        if (removeLast) {\n"
                "            fragment.onFragmentDestroy();\n"
                "            fragment.setParentLayout(null);\n"
                "            fragmentsStack.remove(fragment);\n"
                '            onFragmentStackChanged("presentFragmentInternalRemoveOld");\n'
                "        } else {\n"
                "            if (fragment.fragmentView != null) {\n"
                "                ViewGroup parent = (ViewGroup) fragment.fragmentView.getParent();\n"
                "                if (parent != null) {\n"
                "                    fragment.onRemoveFromParent();\n"
                "                    try {\n"
                "                        parent.removeViewInLayout(fragment.fragmentView);\n"
                "                    } catch (Exception e) {\n"
                "                        FileLog.e(e);\n"
                "                        try {\n"
                "                            parent.removeView(fragment.fragmentView);\n"
                "                        } catch (Exception e2) {\n"
                "                            FileLog.e(e2);\n"
                "                        }\n"
                "                    }\n"
                "                }\n"
                "            }\n"
                "            if (fragment.actionBar != null && fragment.actionBar.shouldAddToContainer()) {\n"
                "                ViewGroup parent = (ViewGroup) fragment.actionBar.getParent();\n"
                "                if (parent != null) {\n"
                "                    parent.removeViewInLayout(fragment.actionBar);\n"
                "                }\n"
                "            }\n"
                "            fragment.detachSheets();\n"
                "        }"
            ),
            (
                "        // colgram-cg59-present-remove-old-detach\n"
                "        if (removeLast) {\n"
                "            fragment.onFragmentDestroy();\n"
                "            fragment.setParentLayout(null);\n"
                "            if (fragment.fragmentView != null && fragment.fragmentView.getParent() != null) {\n"
                "                colgramDetachViewSafe(fragment.fragmentView, null, true);\n"
                "            }\n"
                "            if (fragment.actionBar != null && fragment.actionBar.shouldAddToContainer() && fragment.actionBar.getParent() != null) {\n"
                "                colgramDetachViewSafe(fragment.actionBar, null, true);\n"
                "            }\n"
                "            fragment.detachSheets();\n"
                "            fragmentsStack.remove(fragment);\n"
                '            onFragmentStackChanged("presentFragmentInternalRemoveOld");\n'
                "        } else {\n"
                "            if (fragment.fragmentView != null) {\n"
                "                colgramDetachViewSafe(fragment.fragmentView, fragment, true);\n"
                "            }\n"
                "            if (fragment.actionBar != null && fragment.actionBar.shouldAddToContainer()) {\n"
                "                colgramDetachViewSafe(fragment.actionBar, null, true);\n"
                "            }\n"
                "            fragment.detachSheets();\n"
                "        }"
            ),
            "ActionBarLayout.java presentFragmentInternalRemoveOld safe detach (CG59)",
            eol_patch_fn,
            marker="// colgram-cg59-present-remove-old-detach",
        )

        # 13. presentFragment: safe attach for fragmentView, preview menu, and actionBar
        _eol_replace(
            abl_path,
            (
                "        fragment.setParentLayout(this);\n"
                "        View fragmentView = fragment.fragmentView;\n"
                "        if (fragmentView == null) {\n"
                "            fragmentView = fragment.performCreateView(parentActivity);\n"
                "            if (fragmentView != null && fragment.isSupportEdgeToEdge() && fragment.drawEdgeNavigationBar()) {\n"
                "                ViewCompat.setOnApplyWindowInsetsListener(fragmentView, fragment::onInsetsInternal);\n"
                "                containerViewBack.invalidate();\n"
                "            }\n"
                "        } else {\n"
                "            ViewGroup parent = (ViewGroup) fragmentView.getParent();\n"
                "            if (parent != null) {\n"
                "                fragment.onRemoveFromParent();\n"
                "                parent.removeView(fragmentView);\n"
                "            }\n"
                "        }\n"
                "\n"
                "        View wrappedView = fragmentView;\n"
                "        containerViewBack.addView(wrappedView);"
            ),
            (
                "        // colgram-cg59-present-safe-attach\n"
                "        fragment.setParentLayout(this);\n"
                "        View fragmentView = fragment.fragmentView;\n"
                "        if (fragmentView == null) {\n"
                "            fragmentView = fragment.performCreateView(parentActivity);\n"
                "            if (fragmentView != null && fragment.isSupportEdgeToEdge() && fragment.drawEdgeNavigationBar()) {\n"
                "                ViewCompat.setOnApplyWindowInsetsListener(fragmentView, fragment::onInsetsInternal);\n"
                "                containerViewBack.invalidate();\n"
                "            }\n"
                "        }\n"
                "\n"
                "        fragmentView = colgramEnsureAttachedToContainer(containerViewBack, fragment, fragmentView, -1, null, false);\n"
                "        View wrappedView = fragmentView;"
            ),
            "ActionBarLayout.java presentFragment safe attach fragmentView (CG59)",
            eol_patch_fn,
            marker="// colgram-cg59-present-safe-attach",
        )

        _eol_replace(
            abl_path,
            (
                "        if (fragment.actionBar != null && fragment.actionBar.shouldAddToContainer()) {\n"
                "            if (removeActionBarExtraHeight) {\n"
                "                fragment.actionBar.setOccupyStatusBar(false);\n"
                "            }\n"
                "            AndroidUtilities.removeFromParent(fragment.actionBar);\n"
                "            containerViewBack.addView(fragment.actionBar);\n"
                "        }"
            ),
            (
                "        // colgram-cg59-present-safe-actionbar\n"
                "        if (fragment.actionBar != null && fragment.actionBar.shouldAddToContainer()) {\n"
                "            colgramAttachActionBarSafe(containerViewBack, fragment.actionBar);\n"
                "        }"
            ),
            "ActionBarLayout.java presentFragment safe attach actionBar (CG59)",
            eol_patch_fn,
            marker="// colgram-cg59-present-safe-actionbar",
        )

        # 14. attachView & attachViewTo: safe attach
        _av_bg_134 = "ThemeBind.backgroundColor(fragmentView, Theme.key_windowBackgroundWhite);"
        _av_bg_1210 = "fragmentView.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));"
        _av_use_134 = _abl_full is not None and _av_bg_134 in _abl_full
        _av_bg = _av_bg_134 if _av_use_134 else _av_bg_1210
        _eol_replace(
            abl_path,
            (
                "    private void attachView(BaseFragment fragment) {\n"
                "        View fragmentView = fragment.fragmentView;\n"
                "        if (fragmentView == null) {\n"
                "            fragmentView = fragment.performCreateView(parentActivity);\n"
                "            if (fragmentView != null && fragment.isSupportEdgeToEdge() && fragment.drawEdgeNavigationBar()) {\n"
                "                ViewCompat.setOnApplyWindowInsetsListener(fragmentView, fragment::onInsetsInternal);\n"
                "                containerView.invalidate();\n"
                "            }\n"
                "        } else {\n"
                "            ViewGroup parent = (ViewGroup) fragmentView.getParent();\n"
                "            if (parent != null) {\n"
                "                fragment.onRemoveFromParent();\n"
                "                parent.removeView(fragmentView);\n"
                "            }\n"
                "        }\n"
                "        if (!fragment.hasOwnBackground && fragmentView.getBackground() == null) {\n"
                "            " + _av_bg + "\n"
                "        }\n"
                "        containerView.addView(fragmentView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));\n"
                "        containerView.setShouldHandleBottomInsets(fragment.getEdgeToEdgeSupportMode());\n"
                "        containerView.setDrawNavigationBar(fragment.drawEdgeNavigationBar());\n"
                "        if (fragment.actionBar != null && fragment.actionBar.shouldAddToContainer()) {\n"
                "            if (removeActionBarExtraHeight) {\n"
                "                fragment.actionBar.setOccupyStatusBar(false);\n"
                "            }\n"
                "            ViewGroup parent = (ViewGroup) fragment.actionBar.getParent();\n"
                "            if (parent != null) {\n"
                "                parent.removeView(fragment.actionBar);\n"
                "            }\n"
                "            containerView.addView(fragment.actionBar);\n"
                "        }"
            ),
            (
                "    private void attachView(BaseFragment fragment) {\n"
                "        // colgram-cg59-attachview-safe\n"
                "        View fragmentView = fragment.fragmentView;\n"
                "        if (fragmentView == null) {\n"
                "            fragmentView = fragment.performCreateView(parentActivity);\n"
                "            if (fragmentView != null && fragment.isSupportEdgeToEdge() && fragment.drawEdgeNavigationBar()) {\n"
                "                ViewCompat.setOnApplyWindowInsetsListener(fragmentView, fragment::onInsetsInternal);\n"
                "                containerView.invalidate();\n"
                "            }\n"
                "        }\n"
                "        fragmentView = colgramEnsureAttachedToContainer(containerView, fragment, fragmentView, -1, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT), false);\n"
                "        if (!fragment.hasOwnBackground && fragmentView != null && fragmentView.getBackground() == null) {\n"
                "            " + _av_bg + "\n"
                "        }\n"
                "        containerView.setShouldHandleBottomInsets(fragment.getEdgeToEdgeSupportMode());\n"
                "        containerView.setDrawNavigationBar(fragment.drawEdgeNavigationBar());\n"
                "        if (fragment.actionBar != null && fragment.actionBar.shouldAddToContainer()) {\n"
                "            colgramAttachActionBarSafe(containerView, fragment.actionBar);\n"
                "        }"
            ),
            "ActionBarLayout.java attachView safe detach and attach (CG59)",
            eol_patch_fn,
            marker="// colgram-cg59-attachview-safe",
        )

        _eol_replace(
            abl_path,
            (
                "    private void attachViewTo(BaseFragment fragment, int position) {\n"
                "        View fragmentView = fragment.fragmentView;\n"
                "        if (fragmentView == null) {\n"
                "            fragmentView = fragment.performCreateView(parentActivity);\n"
                "            if (fragmentView != null && fragment.isSupportEdgeToEdge() && fragment.drawEdgeNavigationBar()) {\n"
                "                ViewCompat.setOnApplyWindowInsetsListener(fragmentView, fragment::onInsetsInternal);\n"
                "                containerView.invalidate();\n"
                "            }\n"
                "        } else {\n"
                "            ViewGroup parent = (ViewGroup) fragmentView.getParent();\n"
                "            if (parent != null) {\n"
                "                fragment.onRemoveFromParent();\n"
                "                parent.removeView(fragmentView);\n"
                "            }\n"
                "        }\n"
                "        if (!fragment.hasOwnBackground && fragmentView.getBackground() == null) {\n"
                "            " + _av_bg + "\n"
                "        }\n"
                "        containerView.addView(fragmentView, Utilities.clamp(position, containerView.getChildCount(), 0), LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));\n"
                "        containerView.setShouldHandleBottomInsets(fragment.getEdgeToEdgeSupportMode());\n"
                "        containerView.setDrawNavigationBar(fragment.drawEdgeNavigationBar());\n"
                "        if (fragment.actionBar != null && fragment.actionBar.shouldAddToContainer()) {\n"
                "            if (removeActionBarExtraHeight) {\n"
                "                fragment.actionBar.setOccupyStatusBar(false);\n"
                "            }\n"
                "            ViewGroup parent = (ViewGroup) fragment.actionBar.getParent();\n"
                "            if (parent != null) {\n"
                "                parent.removeView(fragment.actionBar);\n"
                "            }\n"
                "            containerView.addView(fragment.actionBar);\n"
                "        }"
            ),
            (
                "    private void attachViewTo(BaseFragment fragment, int position) {\n"
                "        // colgram-cg59-attachviewto-safe\n"
                "        View fragmentView = fragment.fragmentView;\n"
                "        if (fragmentView == null) {\n"
                "            fragmentView = fragment.performCreateView(parentActivity);\n"
                "            if (fragmentView != null && fragment.isSupportEdgeToEdge() && fragment.drawEdgeNavigationBar()) {\n"
                "                ViewCompat.setOnApplyWindowInsetsListener(fragmentView, fragment::onInsetsInternal);\n"
                "                containerView.invalidate();\n"
                "            }\n"
                "        }\n"
                "        fragmentView = colgramEnsureAttachedToContainer(containerView, fragment, fragmentView, position, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT), false);\n"
                "        if (!fragment.hasOwnBackground && fragmentView != null && fragmentView.getBackground() == null) {\n"
                "            " + _av_bg + "\n"
                "        }\n"
                "        containerView.setShouldHandleBottomInsets(fragment.getEdgeToEdgeSupportMode());\n"
                "        containerView.setDrawNavigationBar(fragment.drawEdgeNavigationBar());\n"
                "        if (fragment.actionBar != null && fragment.actionBar.shouldAddToContainer()) {\n"
                "            colgramAttachActionBarSafe(containerView, fragment.actionBar);\n"
                "        }"
            ),
            "ActionBarLayout.java attachViewTo safe detach and attach (CG59)",
            eol_patch_fn,
            marker="// colgram-cg59-attachviewto-safe",
        )

        # 15. closeLastFragmentInternalRemoveOld: guarantee old fragment views don't linger in containerViewBack
        _eol_replace(
            abl_path,
            (
                "    private void closeLastFragmentInternalRemoveOld(BaseFragment fragment) {\n"
                "        fragment.finishing = true;\n"
                "        fragment.onPause();\n"
                "        fragment.onFragmentDestroy();\n"
                "        fragment.setParentLayout(null);\n"
                "        fragmentsStack.remove(fragment);"
            ),
            (
                "    private void closeLastFragmentInternalRemoveOld(BaseFragment fragment) {\n"
                "        fragment.finishing = true;\n"
                "        fragment.onPause();\n"
                "        fragment.onFragmentDestroy();\n"
                "        fragment.setParentLayout(null);\n"
                "        // colgram-cg59-close-remove-old-detach\n"
                "        if (fragment.fragmentView != null && fragment.fragmentView.getParent() != null) {\n"
                "            colgramDetachViewSafe(fragment.fragmentView, null, true);\n"
                "        }\n"
                "        if (fragment.actionBar != null && fragment.actionBar.shouldAddToContainer() && fragment.actionBar.getParent() != null) {\n"
                "            colgramDetachViewSafe(fragment.actionBar, null, true);\n"
                "        }\n"
                "        fragment.detachSheets();\n"
                "        fragmentsStack.remove(fragment);"
            ),
            "ActionBarLayout.java closeLastFragmentInternalRemoveOld safe detach (CG59)",
            eol_patch_fn,
            marker="// colgram-cg59-close-remove-old-detach",
        )

        # 16. closeLastFragment: SMOKING-GUN CRASH SITE — detach BEFORE setVisibility(VISIBLE) + safe attach
        _eol_replace(
            abl_path,
            (
                "            if (!inPreviewMode) {\n"
                "                containerView.setVisibility(View.VISIBLE);\n"
                "                ViewGroup parent = (ViewGroup) fragmentView.getParent();\n"
                "                if (parent != null) {\n"
                "                    previousFragment.onRemoveFromParent();\n"
                "                    try {\n"
                "                        parent.removeView(fragmentView);\n"
                "                    } catch (Exception e) {\n"
                "                        FileLog.e(e);\n"
                "                    }\n"
                "                }\n"
                "                containerView.addView(fragmentView);\n"
                "                containerView.setShouldHandleBottomInsets(previousFragment.getEdgeToEdgeSupportMode());\n"
                "                containerView.setDrawNavigationBar(previousFragment.drawEdgeNavigationBar());\n"
                "                FrameLayout.LayoutParams layoutParams = (FrameLayout.LayoutParams) fragmentView.getLayoutParams();\n"
                "                layoutParams.width = LayoutHelper.MATCH_PARENT;\n"
                "                layoutParams.height = LayoutHelper.MATCH_PARENT;\n"
                "                layoutParams.topMargin = layoutParams.bottomMargin = layoutParams.rightMargin = layoutParams.leftMargin = 0;\n"
                "                fragmentView.setLayoutParams(layoutParams);\n"
                "                if (previousFragment.actionBar != null && previousFragment.actionBar.shouldAddToContainer()) {\n"
                "                    if (removeActionBarExtraHeight) {\n"
                "                        previousFragment.actionBar.setOccupyStatusBar(false);\n"
                "                    }\n"
                "                    AndroidUtilities.removeFromParent(previousFragment.actionBar);\n"
                "                    containerView.addView(previousFragment.actionBar);\n"
                "                }\n"
                "                previousFragment.setTitleOverlayTextIfActionBarAttached(titleOverlayText, titleOverlayTextId, overlayAction);\n"
                "                previousFragment.attachSheets(containerView);\n"
                "            }"
            ),
            (
                "            if (!inPreviewMode) {\n"
                "                // colgram-cg59-close-safe-attach\n"
                "                fragmentView = colgramEnsureAttachedToContainer(containerView, previousFragment, fragmentView, -1, null, true);\n"
                "                containerView.setShouldHandleBottomInsets(previousFragment.getEdgeToEdgeSupportMode());\n"
                "                containerView.setDrawNavigationBar(previousFragment.drawEdgeNavigationBar());\n"
                "                if (fragmentView != null && fragmentView.getLayoutParams() instanceof FrameLayout.LayoutParams) {\n"
                "                    FrameLayout.LayoutParams layoutParams = (FrameLayout.LayoutParams) fragmentView.getLayoutParams();\n"
                "                    layoutParams.width = LayoutHelper.MATCH_PARENT;\n"
                "                    layoutParams.height = LayoutHelper.MATCH_PARENT;\n"
                "                    layoutParams.topMargin = layoutParams.bottomMargin = layoutParams.rightMargin = layoutParams.leftMargin = 0;\n"
                "                    fragmentView.setLayoutParams(layoutParams);\n"
                "                }\n"
                "                if (previousFragment.actionBar != null && previousFragment.actionBar.shouldAddToContainer()) {\n"
                "                    colgramAttachActionBarSafe(containerView, previousFragment.actionBar);\n"
                "                }\n"
                "                previousFragment.setTitleOverlayTextIfActionBarAttached(titleOverlayText, titleOverlayTextId, overlayAction);\n"
                "                previousFragment.attachSheets(containerView);\n"
                "            }"
            ),
            "ActionBarLayout.java closeLastFragment safe detach-before-visible and attach (CG59)",
            eol_patch_fn,
            marker="// colgram-cg59-close-safe-attach",
        )

        # 17. bringToFront: safe detach and attach
        _eol_replace(
            abl_path,
            (
                "        BaseFragment previousFragment = fragmentsStack.get(i);\n"
                "        previousFragment.setParentLayout(this);\n"
                "        View fragmentView = previousFragment.fragmentView;\n"
                "        if (fragmentView == null) {\n"
                "            fragmentView = previousFragment.performCreateView(parentActivity);\n"
                "            if (fragmentView != null && previousFragment.isSupportEdgeToEdge() && previousFragment.drawEdgeNavigationBar()) {\n"
                "                ViewCompat.setOnApplyWindowInsetsListener(fragmentView, previousFragment::onInsetsInternal);\n"
                "                containerView.invalidate();\n"
                "            }\n"
                "        } else {\n"
                "            ViewGroup parent = (ViewGroup) fragmentView.getParent();\n"
                "            if (parent != null) {\n"
                "                previousFragment.onRemoveFromParent();\n"
                "                parent.removeView(fragmentView);\n"
                "            }\n"
                "        }\n"
                "        containerView.addView(fragmentView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));\n"
                "        containerView.setShouldHandleBottomInsets(previousFragment.getEdgeToEdgeSupportMode());\n"
                "        containerView.setDrawNavigationBar(previousFragment.drawEdgeNavigationBar());\n"
                "        if (previousFragment.actionBar != null && previousFragment.actionBar.shouldAddToContainer()) {\n"
                "            if (removeActionBarExtraHeight) {\n"
                "                previousFragment.actionBar.setOccupyStatusBar(false);\n"
                "            }\n"
                "            AndroidUtilities.removeFromParent(previousFragment.actionBar);\n"
                "            containerView.addView(previousFragment.actionBar);\n"
                "        }"
            ),
            (
                "        // colgram-cg59-bringtofront-safe\n"
                "        BaseFragment previousFragment = fragmentsStack.get(i);\n"
                "        previousFragment.setParentLayout(this);\n"
                "        View fragmentView = previousFragment.fragmentView;\n"
                "        if (fragmentView == null) {\n"
                "            fragmentView = previousFragment.performCreateView(parentActivity);\n"
                "            if (fragmentView != null && previousFragment.isSupportEdgeToEdge() && previousFragment.drawEdgeNavigationBar()) {\n"
                "                ViewCompat.setOnApplyWindowInsetsListener(fragmentView, previousFragment::onInsetsInternal);\n"
                "                containerView.invalidate();\n"
                "            }\n"
                "        }\n"
                "        fragmentView = colgramEnsureAttachedToContainer(containerView, previousFragment, fragmentView, -1, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT), false);\n"
                "        containerView.setShouldHandleBottomInsets(previousFragment.getEdgeToEdgeSupportMode());\n"
                "        containerView.setDrawNavigationBar(previousFragment.drawEdgeNavigationBar());\n"
                "        if (previousFragment.actionBar != null && previousFragment.actionBar.shouldAddToContainer()) {\n"
                "            colgramAttachActionBarSafe(containerView, previousFragment.actionBar);\n"
                "        }"
            ),
            "ActionBarLayout.java bringToFront safe detach and attach (CG59)",
            eol_patch_fn,
            marker="// colgram-cg59-bringtofront-safe",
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
    _la_norm = open(launch_path, "r", encoding="utf-8", errors="ignore").read().replace("\r\n", "\n") if os.path.isfile(launch_path) else ""
    _la_sim_tail = "\n        checkSimBindRoot();\n        showSimBindSuggest();" if "checkSimBindRoot();" in _la_norm else ""
    _eol_replace(
        launch_path,
        (
            "        updateCurrentConnectionState(currentAccount);\n"
            "\n"
            "        switchingAccount = false;" + _la_sim_tail + "\n"
            "    }"
        ),
        (
            "        updateCurrentConnectionState(currentAccount);\n"
            "\n"
            "        colgramPurgeAuthFragmentsFromAllStacks(null);\n"
            "        switchingAccount = false;" + _la_sim_tail + "\n"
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

    # 6. CG44: Fix API 33 OnBackInvokedCallback unregister typo in onDestroy
    _eol_replace(
        launch_path,
        (
            "        if (Build.VERSION.SDK_INT >= 34) {\n"
            "            if (onBackAnimationCallback instanceof OnBackAnimationCallback) {\n"
            "                getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((OnBackAnimationCallback) onBackAnimationCallback);\n"
            "            }\n"
            "        } else if (Build.VERSION.SDK_INT >= 33) {\n"
            "            if (onBackAnimationCallback instanceof OnBackInvokedCallback) {\n"
            "                getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((OnBackInvokedCallback) onBackInvokedCallback);\n"
            "            }\n"
            "        }"
        ),
        (
            "        // colgram-cg44-launch-unregister-back\n"
            "        if (Build.VERSION.SDK_INT >= 34) {\n"
            "            if (onBackAnimationCallback instanceof OnBackAnimationCallback) {\n"
            "                getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((OnBackAnimationCallback) onBackAnimationCallback);\n"
            "                onBackAnimationCallback = null;\n"
            "            }\n"
            "        } else if (Build.VERSION.SDK_INT >= 33) {\n"
            "            if (onBackInvokedCallback instanceof OnBackInvokedCallback) {\n"
            "                getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((OnBackInvokedCallback) onBackInvokedCallback);\n"
            "                onBackInvokedCallback = null;\n"
            "            }\n"
            "        }"
        ),
        "LaunchActivity.java fix API 33 onBackInvokedCallback unregister typo",
        eol_patch_fn,
        marker="// colgram-cg44-launch-unregister-back",
    )

    # 7. CG44: Guard onBackInvoked (API 34+) when LaunchActivity is finishing/destroyed
    _eol_replace(
        launch_path,
        (
            "                    @Override\n"
            "                    public void onBackInvoked() {\n"
            "                        invoked = true;\n"
            "                        if (locked) {\n"
            "                            locker.unlock();\n"
            "                            locked = false;\n"
            "                        }"
        ),
        (
            "                    @Override\n"
            "                    public void onBackInvoked() {\n"
            "                        // colgram-cg44-launch-back-invoked-34\n"
            "                        if (isFinishing() || isDestroyed() || finished) {\n"
            "                            if (locked) {\n"
            "                                locker.unlock();\n"
            "                                locked = false;\n"
            "                            }\n"
            "                            return;\n"
            "                        }\n"
            "                        invoked = true;\n"
            "                        if (locked) {\n"
            "                            locker.unlock();\n"
            "                            locked = false;\n"
            "                        }"
        ),
        "LaunchActivity.java API 34+ onBackInvoked lifecycle guard",
        eol_patch_fn,
        marker="// colgram-cg44-launch-back-invoked-34",
    )

    # 8. CG44: Guard onBackInvoked (API 33) when LaunchActivity is finishing/destroyed
    _eol_replace(
        launch_path,
        (
            "                onBackInvokedCallback = new OnBackInvokedCallback() {\n"
            "                    @Override\n"
            "                    public void onBackInvoked() {\n"
            "                        if (AndroidUtilities.isTablet()) {"
        ),
        (
            "                onBackInvokedCallback = new OnBackInvokedCallback() {\n"
            "                    @Override\n"
            "                    public void onBackInvoked() {\n"
            "                        // colgram-cg44-launch-back-invoked-33\n"
            "                        if (isFinishing() || isDestroyed() || finished) {\n"
            "                            return;\n"
            "                        }\n"
            "                        if (AndroidUtilities.isTablet()) {"
        ),
        "LaunchActivity.java API 33 onBackInvoked lifecycle guard",
        eol_patch_fn,
        marker="// colgram-cg44-launch-back-invoked-33",
    )

    # 9. CG44: Guard onBackPressed() & onBackPressed(boolean) + null-guard actionBarLayout
    _eol_replace(
        launch_path,
        (
            "    @Override\n"
            "    public void onBackPressed() {\n"
            "        if (!onBackPressed(true)) {\n"
            "            return;\n"
            "        }\n"
            "        if (AndroidUtilities.isTablet()) {\n"
            "            if (layersActionBarLayout != null && layersActionBarLayout.getView().getVisibility() == View.VISIBLE) {\n"
            "                layersActionBarLayout.onBackPressed();\n"
            "            } else {\n"
            "                if (rightActionBarLayout != null && rightActionBarLayout.getView().getVisibility() == View.VISIBLE && !rightActionBarLayout.getFragmentStack().isEmpty()) {\n"
            "                    BaseFragment lastFragment = rightActionBarLayout.getFragmentStack().get(rightActionBarLayout.getFragmentStack().size() - 1);\n"
            "                    if (lastFragment.onBackPressed(true)) {\n"
            "                        lastFragment.finishFragment();\n"
            "                    }\n"
            "                } else {\n"
            "                    actionBarLayout.onBackPressed();\n"
            "                }\n"
            "            }\n"
            "        } else {\n"
            "            actionBarLayout.onBackPressed();\n"
            "        }\n"
            "    }\n"
            "\n"
            "    public boolean onBackPressed(boolean invoked) {\n"
            "        if (FloatingDebugController.onBackPressed(invoked)) {"
        ),
        (
            "    @Override\n"
            "    public void onBackPressed() {\n"
            "        // colgram-cg44-launch-onbackpressed\n"
            "        if (isFinishing() || isDestroyed() || finished) {\n"
            "            return;\n"
            "        }\n"
            "        if (!onBackPressed(true)) {\n"
            "            return;\n"
            "        }\n"
            "        if (AndroidUtilities.isTablet()) {\n"
            "            if (layersActionBarLayout != null && layersActionBarLayout.getView() != null && layersActionBarLayout.getView().getVisibility() == View.VISIBLE) {\n"
            "                layersActionBarLayout.onBackPressed();\n"
            "            } else {\n"
            "                if (rightActionBarLayout != null && rightActionBarLayout.getView() != null && rightActionBarLayout.getView().getVisibility() == View.VISIBLE && !rightActionBarLayout.getFragmentStack().isEmpty()) {\n"
            "                    BaseFragment lastFragment = rightActionBarLayout.getFragmentStack().get(rightActionBarLayout.getFragmentStack().size() - 1);\n"
            "                    if (lastFragment != null && lastFragment.onBackPressed(true)) {\n"
            "                        lastFragment.finishFragment();\n"
            "                    }\n"
            "                } else if (actionBarLayout != null) {\n"
            "                    actionBarLayout.onBackPressed();\n"
            "                }\n"
            "            }\n"
            "        } else if (actionBarLayout != null) {\n"
            "            actionBarLayout.onBackPressed();\n"
            "        }\n"
            "    }\n"
            "\n"
            "    public boolean onBackPressed(boolean invoked) {\n"
            "        if (isFinishing() || isDestroyed() || finished) {\n"
            "            return false;\n"
            "        }\n"
            "        if (FloatingDebugController.onBackPressed(invoked)) {"
        ),
        "LaunchActivity.java onBackPressed lifecycle and actionBarLayout null guards",
        eol_patch_fn,
        marker="// colgram-cg44-launch-onbackpressed",
    )

    # 10. CG44+CG57: Snapshot and clear stacks before calling onFragmentDestroy in clearFragments()
    _launch_norm = _read_norm(launch_path)
    if _launch_norm is None or "// colgram-cg57-clear-fragments-snapshot" not in _launch_norm:
        _clear_new = (
            "    public void clearFragments() {\n"
            "        // colgram-cg44-launch-clear-fragments\n"
            "        // colgram-cg57-clear-fragments-snapshot\n"
            "        ArrayList<BaseFragment> mainSnapshot = new ArrayList<>(mainFragmentsStack);\n"
            "        mainFragmentsStack.clear();\n"
            "        for (BaseFragment fragment : mainSnapshot) {\n"
            "            if (fragment != null && !fragment.isFinished) {\n"
            "                fragment.setFinishing(true);\n"
            "                fragment.onFragmentDestroy();\n"
            "            }\n"
            "        }\n"
            "        if (AndroidUtilities.isTablet()) {\n"
            "            ArrayList<BaseFragment> layerSnapshot = new ArrayList<>(layerFragmentsStack);\n"
            "            layerFragmentsStack.clear();\n"
            "            for (BaseFragment fragment : layerSnapshot) {\n"
            "                if (fragment != null && !fragment.isFinished) {\n"
            "                    fragment.setFinishing(true);\n"
            "                    fragment.onFragmentDestroy();\n"
            "                }\n"
            "            }\n"
            "            ArrayList<BaseFragment> rightSnapshot = new ArrayList<>(rightFragmentsStack);\n"
            "            rightFragmentsStack.clear();\n"
            "            for (BaseFragment fragment : rightSnapshot) {\n"
            "                if (fragment != null && !fragment.isFinished) {\n"
            "                    fragment.setFinishing(true);\n"
            "                    fragment.onFragmentDestroy();\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "    }"
        )
        _clear_cg44 = (
            "    public void clearFragments() {\n"
            "        // colgram-cg44-launch-clear-fragments\n"
            "        for (BaseFragment fragment : mainFragmentsStack) {\n"
            "            if (fragment != null && !fragment.isFinished) {\n"
            "                fragment.setFinishing(true);\n"
            "                fragment.onFragmentDestroy();\n"
            "            }\n"
            "        }\n"
            "        mainFragmentsStack.clear();\n"
            "        if (AndroidUtilities.isTablet()) {\n"
            "            for (BaseFragment fragment : layerFragmentsStack) {\n"
            "                if (fragment != null && !fragment.isFinished) {\n"
            "                    fragment.setFinishing(true);\n"
            "                    fragment.onFragmentDestroy();\n"
            "                }\n"
            "            }\n"
            "            layerFragmentsStack.clear();\n"
            "            for (BaseFragment fragment : rightFragmentsStack) {\n"
            "                if (fragment != null && !fragment.isFinished) {\n"
            "                    fragment.setFinishing(true);\n"
            "                    fragment.onFragmentDestroy();\n"
            "                }\n"
            "            }\n"
            "            rightFragmentsStack.clear();\n"
            "        }\n"
            "    }"
        )
        _clear_orig = (
            "    public void clearFragments() {\n"
            "        for (BaseFragment fragment : mainFragmentsStack) {\n"
            "            fragment.onFragmentDestroy();\n"
            "        }\n"
            "        mainFragmentsStack.clear();\n"
            "        if (AndroidUtilities.isTablet()) {\n"
            "            for (BaseFragment fragment : layerFragmentsStack) {\n"
            "                fragment.onFragmentDestroy();\n"
            "            }\n"
            "            layerFragmentsStack.clear();\n"
            "            for (BaseFragment fragment : rightFragmentsStack) {\n"
            "                fragment.onFragmentDestroy();\n"
            "            }\n"
            "            rightFragmentsStack.clear();\n"
            "        }\n"
            "    }"
        )
        _clear_old = _clear_cg44 if (_launch_norm is not None and _clear_cg44 in _launch_norm) else _clear_orig
        _eol_replace(
            launch_path,
            _clear_old,
            _clear_new,
            "LaunchActivity.java clearFragments finishing guard and stack snapshot (CG44+CG57)",
            eol_patch_fn,
            marker="// colgram-cg57-clear-fragments-snapshot",
        )

    # 11. CG59: Cancel active predictive back when onBackPressed(true) consumes back + lifecycle guards on API 34+ callbacks
    _launch_full = _read_norm(launch_path)
    if _is_full_telegram_source(_launch_full):
        _eol_replace(
            launch_path,
            (
                "                        if (AndroidUtilities.isTablet()) {\n"
                "                            onBackPressed();\n"
                "                            return;\n"
                "                        }\n"
                "                        if (!onBackPressed(true))\n"
                "                            return;\n"
                "                        if (actionBarLayout != null) {\n"
                "                            actionBarLayout.onBackInvoked();\n"
                "                        } else {\n"
                "                            onBackPressed();\n"
                "                        }\n"
                "                    }\n"
                "\n"
                "                    @Override\n"
                "                    public void onBackStarted(@NonNull BackEvent backEvent) {\n"
                "                        started = true;\n"
                "                        invoked = false;\n"
                "                        predictiveBackStarted = false;\n"
                "                    }\n"
                "\n"
                "                    private void onBackStartedInternal(BackEvent backEvent) {\n"
                "                        if (AndroidUtilities.isTablet()) return;\n"
                "                        if (!onBackPressed(false)) return;\n"
                "                        if (actionBarLayout != null) {\n"
                "                            boolean started = actionBarLayout.onBackStarted(backEvent.getTouchX(), backEvent.getTouchY());\n"
                "                            if (started && !locked) {\n"
                "                                locker.lock();\n"
                "                                locked = true;\n"
                "                            }\n"
                "                        }\n"
                "                    }\n"
                "\n"
                "                    private static final float LAZY_START = 0.015f;\n"
                "                    private boolean predictiveBackStarted;\n"
                "                    private boolean predictiveBackInvoked;\n"
                "\n"
                "                    @Override\n"
                "                    public void onBackProgressed(@NonNull BackEvent backEvent) {\n"
                "                        if (started && invoked) return;\n"
                "\n"
                "                        final float progress = backEvent.getProgress();\n"
                "                        if (!predictiveBackStarted && progress > LAZY_START) {\n"
                "                            predictiveBackStarted = true;\n"
                "                            onBackStartedInternal(backEvent);\n"
                "                        }\n"
                "\n"
                "                        final float fixedProgress = Math.max(0, progress - LAZY_START) / (1 - LAZY_START);\n"
                "\n"
                "                        if (AndroidUtilities.isTablet()) return;\n"
                "                        if (actionBarLayout != null) {\n"
                "                            actionBarLayout.onBackProgress(fixedProgress);\n"
                "                        }\n"
                "                    }\n"
                "\n"
                "                    @Override\n"
                "                    public void onBackCancelled() {\n"
                "                        started = false;\n"
                "                        invoked = false;\n"
                "                        if (locked) {\n"
                "                            locker.unlock();\n"
                "                            locked = false;\n"
                "                        }\n"
                "\n"
                "                        if (AndroidUtilities.isTablet()) return;\n"
                "                        if (actionBarLayout != null) {\n"
                "                            actionBarLayout.onBackCancelled();\n"
                "                        }\n"
                "                    }"
            ),
            (
                "                        // colgram-cg59-launch-predictive-back-cancel\n"
                "                        final boolean wasPredictive = predictiveBackStarted;\n"
                "                        predictiveBackStarted = false;\n"
                "                        started = false;\n"
                "                        if (AndroidUtilities.isTablet()) {\n"
                "                            onBackPressed();\n"
                "                            return;\n"
                "                        }\n"
                "                        if (!onBackPressed(true)) {\n"
                "                            if (wasPredictive && actionBarLayout != null) {\n"
                "                                actionBarLayout.onBackCancelled();\n"
                "                            }\n"
                "                            return;\n"
                "                        }\n"
                "                        if (actionBarLayout != null) {\n"
                "                            actionBarLayout.onBackInvoked();\n"
                "                        } else {\n"
                "                            onBackPressed();\n"
                "                        }\n"
                "                    }\n"
                "\n"
                "                    @Override\n"
                "                    public void onBackStarted(@NonNull BackEvent backEvent) {\n"
                "                        if (isFinishing() || isDestroyed() || finished) return;\n"
                "                        started = true;\n"
                "                        invoked = false;\n"
                "                        predictiveBackStarted = false;\n"
                "                    }\n"
                "\n"
                "                    private void onBackStartedInternal(BackEvent backEvent) {\n"
                "                        if (isFinishing() || isDestroyed() || finished) return;\n"
                "                        if (AndroidUtilities.isTablet()) return;\n"
                "                        if (!onBackPressed(false)) return;\n"
                "                        if (actionBarLayout != null) {\n"
                "                            boolean started = actionBarLayout.onBackStarted(backEvent.getTouchX(), backEvent.getTouchY());\n"
                "                            if (started && !locked) {\n"
                "                                locker.lock();\n"
                "                                locked = true;\n"
                "                            }\n"
                "                        }\n"
                "                    }\n"
                "\n"
                "                    private static final float LAZY_START = 0.015f;\n"
                "                    private boolean predictiveBackStarted;\n"
                "                    private boolean predictiveBackInvoked;\n"
                "\n"
                "                    @Override\n"
                "                    public void onBackProgressed(@NonNull BackEvent backEvent) {\n"
                "                        if (isFinishing() || isDestroyed() || finished) return;\n"
                "                        if (started && invoked) return;\n"
                "\n"
                "                        final float progress = backEvent.getProgress();\n"
                "                        if (!predictiveBackStarted && progress > LAZY_START) {\n"
                "                            predictiveBackStarted = true;\n"
                "                            onBackStartedInternal(backEvent);\n"
                "                        }\n"
                "\n"
                "                        final float fixedProgress = Math.max(0, progress - LAZY_START) / (1 - LAZY_START);\n"
                "\n"
                "                        if (AndroidUtilities.isTablet()) return;\n"
                "                        if (actionBarLayout != null) {\n"
                "                            actionBarLayout.onBackProgress(fixedProgress);\n"
                "                        }\n"
                "                    }\n"
                "\n"
                "                    @Override\n"
                "                    public void onBackCancelled() {\n"
                "                        started = false;\n"
                "                        invoked = false;\n"
                "                        predictiveBackStarted = false;\n"
                "                        if (locked) {\n"
                "                            locker.unlock();\n"
                "                            locked = false;\n"
                "                        }\n"
                "                        if (isFinishing() || isDestroyed() || finished) return;\n"
                "                        if (AndroidUtilities.isTablet()) return;\n"
                "                        if (actionBarLayout != null) {\n"
                "                            actionBarLayout.onBackCancelled();\n"
                "                        }\n"
                "                    }"
            ),
            "LaunchActivity.java API 34+ predictive back cancel-on-consume and lifecycle guards (CG59)",
            eol_patch_fn,
            marker="// colgram-cg59-launch-predictive-back-cancel",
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


def _patch_base_fragment(repo_path: str, eol_patch_fn) -> None:
    bf_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "ActionBar", "BaseFragment.java"
    )
    _eol_replace(
        bf_path,
        (
            "        if (hasForceLightStatusBar() && !AndroidUtilities.isTablet() && getParentLayout().getLastFragment() == this && getParentActivity() != null && !finishing) {\n"
            "            AndroidUtilities.setLightStatusBar(getParentActivity(), Theme.getColor(Theme.key_actionBarDefault) == Color.WHITE);\n"
            "        }"
        ),
        (
            "        // colgram-cg44-basefragment-parentlayout-npe\n"
            "        final INavigationLayout parentLayoutRef = getParentLayout();\n"
            "        if (hasForceLightStatusBar() && !AndroidUtilities.isTablet() && parentLayoutRef != null && parentLayoutRef.getLastFragment() == this && getParentActivity() != null && !finishing) {\n"
            "            AndroidUtilities.setLightStatusBar(getParentActivity(), Theme.getColor(Theme.key_actionBarDefault) == Color.WHITE);\n"
            "        }"
        ),
        "BaseFragment.java onFragmentDestroy null-guard getParentLayout()",
        eol_patch_fn,
        marker="// colgram-cg44-basefragment-parentlayout-npe",
    )

    _bf_full = _read_norm(bf_path)
    if _is_full_telegram_source(_bf_full):
        _eol_replace(
            bf_path,
            (
                "    public void attachSheets(ActionBarLayout.LayoutContainer parentLayout) {\n"
                "        if (sheetsStack != null) {\n"
                "            for (int i = 0; i < sheetsStack.size(); ++i) {\n"
                "                AttachedSheet sheet = sheetsStack.get(i);\n"
                "                if (sheet != null && sheet.attachedToParent()) {\n"
                "                    AndroidUtilities.removeFromParent(sheet.getWindowView());\n"
                "                    parentLayout.addView(sheet.getWindowView());\n"
                "                }\n"
                "            }\n"
                "        }\n"
                "    }\n"
                "\n"
                "    public void detachSheets() {\n"
                "        if (sheetsStack != null) {\n"
                "            for (int i = 0; i < sheetsStack.size(); ++i) {\n"
                "                AttachedSheet sheet = sheetsStack.get(i);\n"
                "                if (sheet != null && sheet.attachedToParent()) {\n"
                "                    AndroidUtilities.removeFromParent(sheet.getWindowView());\n"
                "                }\n"
                "            }\n"
                "        }\n"
                "    }"
            ),
            (
                "    public void attachSheets(ActionBarLayout.LayoutContainer parentLayout) {\n"
                "        // colgram-cg59-basefragment-attach-sheets\n"
                "        if (parentLayout == null || sheetsStack == null) {\n"
                "            return;\n"
                "        }\n"
                "        for (int i = 0; i < sheetsStack.size(); ++i) {\n"
                "            AttachedSheet sheet = sheetsStack.get(i);\n"
                "            if (sheet != null && sheet.attachedToParent()) {\n"
                "                View windowView = sheet.getWindowView();\n"
                "                if (windowView == null) {\n"
                "                    continue;\n"
                "                }\n"
                "                for (int attempt = 0; attempt < 3 && windowView.getParent() != null; attempt++) {\n"
                "                    ViewParent vp = windowView.getParent();\n"
                "                    if (!(vp instanceof ViewGroup)) {\n"
                "                        break;\n"
                "                    }\n"
                "                    ViewGroup vg = (ViewGroup) vp;\n"
                "                    try {\n"
                "                        if (windowView.getAnimation() != null) {\n"
                "                            windowView.clearAnimation();\n"
                "                        }\n"
                "                        vg.endViewTransition(windowView);\n"
                "                        vg.removeView(windowView);\n"
                "                    } catch (Throwable t) {\n"
                "                        FileLog.e(t);\n"
                "                    }\n"
                "                }\n"
                "                if (windowView.getParent() == null) {\n"
                "                    parentLayout.addView(windowView);\n"
                "                } else if (windowView.getParent() == parentLayout) {\n"
                "                    parentLayout.bringChildToFront(windowView);\n"
                "                }\n"
                "            }\n"
                "        }\n"
                "    }\n"
                "\n"
                "    public void detachSheets() {\n"
                "        if (sheetsStack == null) {\n"
                "            return;\n"
                "        }\n"
                "        for (int i = 0; i < sheetsStack.size(); ++i) {\n"
                "            AttachedSheet sheet = sheetsStack.get(i);\n"
                "            if (sheet != null && sheet.attachedToParent()) {\n"
                "                View windowView = sheet.getWindowView();\n"
                "                if (windowView == null) {\n"
                "                    continue;\n"
                "                }\n"
                "                for (int attempt = 0; attempt < 3 && windowView.getParent() != null; attempt++) {\n"
                "                    ViewParent vp = windowView.getParent();\n"
                "                    if (!(vp instanceof ViewGroup)) {\n"
                "                        break;\n"
                "                    }\n"
                "                    ViewGroup vg = (ViewGroup) vp;\n"
                "                    try {\n"
                "                        if (windowView.getAnimation() != null) {\n"
                "                            windowView.clearAnimation();\n"
                "                        }\n"
                "                        vg.endViewTransition(windowView);\n"
                "                        vg.removeView(windowView);\n"
                "                    } catch (Throwable t) {\n"
                "                        FileLog.e(t);\n"
                "                    }\n"
                "                }\n"
                "            }\n"
                "        }\n"
                "    }"
            ),
            "BaseFragment.java attachSheets and detachSheets safe parent handling (CG59)",
            eol_patch_fn,
            marker="// colgram-cg59-basefragment-attach-sheets",
        )


def _patch_dialogs_activity(repo_path: str, eol_patch_fn) -> None:
    dialogs_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "DialogsActivity.java"
    )
    _eol_replace(
        dialogs_path,
        (
            "            @Override\n"
            "            public void closeSearchField(boolean closeKeyboard) {\n"
            "                fragmentSearchField.editText.getText().clear();\n"
            "                if (closeKeyboard && fragmentSearchField.editText.isFocused()) {\n"
            "                    AndroidUtilities.hideKeyboard(fragmentSearchField.editText);\n"
            "                }\n"
            "                fragmentSearchField.editText.clearFocus();\n"
            "                fragmentSearchFieldWatcher.toggleSearch(false);\n"
            "            }"
        ),
        (
            "            @Override\n"
            "            public void closeSearchField(boolean closeKeyboard) {\n"
            "                // colgram-cg44-dialogs-search-null\n"
            "                if (fragmentSearchField != null && fragmentSearchField.editText != null) {\n"
            "                    fragmentSearchField.editText.getText().clear();\n"
            "                    if (closeKeyboard && fragmentSearchField.editText.isFocused()) {\n"
            "                        AndroidUtilities.hideKeyboard(fragmentSearchField.editText);\n"
            "                    }\n"
            "                    fragmentSearchField.editText.clearFocus();\n"
            "                }\n"
            "                if (fragmentSearchFieldWatcher != null) {\n"
            "                    fragmentSearchFieldWatcher.toggleSearch(false);\n"
            "                }\n"
            "            }"
        ),
        "DialogsActivity.java closeSearchField null guards",
        eol_patch_fn,
        marker="// colgram-cg44-dialogs-search-null",
    )

    _eol_replace(
        dialogs_path,
        (
            "        if (hasShownSheet()) {\n"
            "            if (invoked) closeSheet();\n"
            "            return false;\n"
            "        } else if (rightSlidingDialogContainer.hasFragment() && rightSlidingDialogContainer.getFragment().onBackPressed(invoked)) {"
        ),
        (
            "        if (hasShownSheet()) {\n"
            "            if (invoked) closeSheet();\n"
            "            return false;\n"
            "        } else if (rightSlidingDialogContainer != null && rightSlidingDialogContainer.hasFragment() && rightSlidingDialogContainer.getFragment().onBackPressed(invoked)) {"
        ),
        "DialogsActivity.java onBackPressed rightSlidingDialogContainer null guard",
        eol_patch_fn,
        marker="rightSlidingDialogContainer != null && rightSlidingDialogContainer.hasFragment() && rightSlidingDialogContainer.getFragment().onBackPressed(invoked)",
    )

    _eol_replace(
        dialogs_path,
        (
            "        } else if (animatorSearchVisible.getValue()) {\n"
            "            if (invoked) {\n"
            "                fragmentSearchField.editText.getText().clear();\n"
            "                fragmentSearchFieldWatcher.toggleSearch(false);\n"
            "                fragmentSearchField.editText.clearFocus();\n"
            "            }\n"
            "            return false;\n"
            "        } else if (filterTabsView != null && filterTabsView.getVisibility() == View.VISIBLE && !tabsAnimationInProgress && !filterTabsView.isAnimatingIndicator() && !startedTracking && !filterTabsView.isFirstTabSelected()) {\n"
            "            if (invoked) filterTabsView.selectFirstTab();\n"
            "            return false;\n"
            "        } else if (commentView != null && commentView.isPopupShowing()) {\n"
            "            if (invoked) commentView.hidePopup(true);\n"
            "            return false;\n"
            "        } else if (dialogStoriesCell.isFullExpanded() && dialogStoriesCell.scrollToFirst()) {\n"
            "            return false;\n"
            "        }"
        ),
        (
            "        } else if (animatorSearchVisible.getValue()) {\n"
            "            if (invoked) {\n"
            "                if (fragmentSearchField != null && fragmentSearchField.editText != null) {\n"
            "                    fragmentSearchField.editText.getText().clear();\n"
            "                    fragmentSearchField.editText.clearFocus();\n"
            "                }\n"
            "                if (fragmentSearchFieldWatcher != null) {\n"
            "                    fragmentSearchFieldWatcher.toggleSearch(false);\n"
            "                }\n"
            "            }\n"
            "            return false;\n"
            "        } else if (filterTabsView != null && filterTabsView.getVisibility() == View.VISIBLE && filterTabsView.isAnimatingIndicator()) {\n"
            "            // colgram-cg44-dialogs-folder-back\n"
            "            return false;\n"
            "        } else if (filterTabsView != null && filterTabsView.getVisibility() == View.VISIBLE && !tabsAnimationInProgress && !filterTabsView.isAnimatingIndicator() && !startedTracking && !filterTabsView.isFirstTabSelected()) {\n"
            "            if (invoked) filterTabsView.selectFirstTab();\n"
            "            return false;\n"
            "        } else if (commentView != null && commentView.isPopupShowing()) {\n"
            "            if (invoked) commentView.hidePopup(true);\n"
            "            return false;\n"
            "        } else if (dialogStoriesCell != null && dialogStoriesCell.isFullExpanded() && dialogStoriesCell.scrollToFirst()) {\n"
            "            return false;\n"
            "        }"
        ),
        "DialogsActivity.java onBackPressed null guards and folder animation consume",
        eol_patch_fn,
        marker="// colgram-cg44-dialogs-folder-back",
    )


def _patch_view_pager_fixed(repo_path: str, eol_patch_fn) -> None:
    vp_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Components", "ViewPagerFixed.java"
    )
    _vp_norm = _read_norm(vp_path)
    _vp_anim_cb = (
        "onTabAnimationUpdateInternal(true);"
        if (_vp_norm is not None and "onTabAnimationUpdateInternal(true);" in _vp_norm)
        else "onTabAnimationUpdate(true);"
    )
    _eol_replace(
        vp_path,
        (
            "        manualScrolling = ValueAnimator.ofFloat(0, 1);\n"
            "        manualScrolling.addUpdateListener(anm -> {\n"
            "            float progress = (float) anm.getAnimatedValue();\n"
            "            if (viewPages[1] == null) {\n"
            "                return;\n"
            "            }\n"
            "            if (animatingForward) {\n"
            "                setTranslationX(viewPages[1], viewPages[0].getMeasuredWidth() * (1f - progress));\n"
            "                setTranslationX(viewPages[0], -viewPages[0].getMeasuredWidth() * progress);\n"
            "            } else {\n"
            "                setTranslationX(viewPages[1], -viewPages[0].getMeasuredWidth() * (1f - progress));\n"
            "                setTranslationX(viewPages[0], viewPages[0].getMeasuredWidth() * progress);\n"
            "            }\n"
            "            currentProgress = progress;\n"
            "            " + _vp_anim_cb + "\n"
            "            if (tabsView != null) {\n"
            "                tabsView.listView.invalidate();\n"
            "                tabsView.listView.invalidateViews();\n"
            "                tabsView.invalidate();\n"
            "            }\n"
            "        });\n"
            "        manualScrolling.addListener(new AnimatorListenerAdapter() {\n"
            "            @Override\n"
            "            public void onAnimationEnd(Animator animation) {\n"
            "                if (viewPages[1] != null) {\n"
            "                    swapViews();\n"
            "                    viewsByType.put(viewTypes[1], viewPages[1]);\n"
            "                    removeView(viewPages[1]);\n"
            "                    setTranslationX(viewPages[0], 0);\n"
            "                    viewPages[1] = null;\n"
            "                }\n"
            "                manualScrolling = null;\n"
            "                " + _vp_anim_cb + "\n"
            "                if (tabsView != null) {\n"
            "                    tabsView.listView.invalidate();\n"
            "                    tabsView.listView.invalidateViews();\n"
            "                    tabsView.invalidate();\n"
            "                }\n"
            "                onScrollEnd();\n"
            "                notificationsLocker.unlock();\n"
            "            }\n"
            "        });"
        ),
        (
            "        manualScrolling = ValueAnimator.ofFloat(0, 1);\n"
            "        manualScrolling.addUpdateListener(anm -> {\n"
            "            float progress = (float) anm.getAnimatedValue();\n"
            "            if (viewPages[0] == null || viewPages[1] == null) {\n"
            "                return;\n"
            "            }\n"
            "            if (animatingForward) {\n"
            "                setTranslationX(viewPages[1], viewPages[0].getMeasuredWidth() * (1f - progress));\n"
            "                setTranslationX(viewPages[0], -viewPages[0].getMeasuredWidth() * progress);\n"
            "            } else {\n"
            "                setTranslationX(viewPages[1], -viewPages[0].getMeasuredWidth() * (1f - progress));\n"
            "                setTranslationX(viewPages[0], viewPages[0].getMeasuredWidth() * progress);\n"
            "            }\n"
            "            currentProgress = progress;\n"
            "            " + _vp_anim_cb + "\n"
            "            if (tabsView != null && tabsView.listView != null) {\n"
            "                tabsView.listView.invalidate();\n"
            "                tabsView.listView.invalidateViews();\n"
            "                tabsView.invalidate();\n"
            "            }\n"
            "        });\n"
            "        manualScrolling.addListener(new AnimatorListenerAdapter() {\n"
            "            // colgram-cg44-viewpager-manual-cancel\n"
            "            private boolean canceled;\n"
            "\n"
            "            @Override\n"
            "            public void onAnimationCancel(Animator animation) {\n"
            "                canceled = true;\n"
            "                if (manualScrolling == animation) {\n"
            "                    manualScrolling = null;\n"
            "                }\n"
            "                notificationsLocker.unlock();\n"
            "            }\n"
            "\n"
            "            @Override\n"
            "            public void onAnimationEnd(Animator animation) {\n"
            "                if (canceled) {\n"
            "                    return;\n"
            "                }\n"
            "                if (viewPages[1] != null) {\n"
            "                    swapViews();\n"
            "                    viewsByType.put(viewTypes[1], viewPages[1]);\n"
            "                    removeView(viewPages[1]);\n"
            "                    setTranslationX(viewPages[0], 0);\n"
            "                    viewPages[1] = null;\n"
            "                }\n"
            "                if (manualScrolling == animation) {\n"
            "                    manualScrolling = null;\n"
            "                }\n"
            "                " + _vp_anim_cb + "\n"
            "                if (tabsView != null && tabsView.listView != null) {\n"
            "                    tabsView.listView.invalidate();\n"
            "                    tabsView.listView.invalidateViews();\n"
            "                    tabsView.invalidate();\n"
            "                }\n"
            "                onScrollEnd();\n"
            "                notificationsLocker.unlock();\n"
            "            }\n"
            "        });"
        ),
        "ViewPagerFixed.java manualScrolling cancel and null guards",
        eol_patch_fn,
        marker="// colgram-cg44-viewpager-manual-cancel",
    )

    _eol_replace(
        vp_path,
        (
            "        if (tabsAnimation != null) {\n"
            "            tabsAnimation.cancel();\n"
            "        }\n"
            "        if (viewPages[1] != null) {"
        ),
        (
            "        // colgram-cg44-viewpager-setpos-cancel\n"
            "        if (manualScrolling != null) {\n"
            "            manualScrolling.cancel();\n"
            "            manualScrolling = null;\n"
            "        }\n"
            "        if (tabsAnimation != null) {\n"
            "            tabsAnimation.cancel();\n"
            "        }\n"
            "        if (viewPages[1] != null) {"
        ),
        "ViewPagerFixed.java setPosition cancel manualScrolling",
        eol_patch_fn,
        marker="// colgram-cg44-viewpager-setpos-cancel",
    )


def _patch_photo_viewer(repo_path: str, eol_patch_fn) -> None:
    pv_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "PhotoViewer.java"
    )
    _eol_replace(
        pv_path,
        "    private NotificationCenter.ObserversGroup observersGroup;",
        (
            "    private NotificationCenter.ObserversGroup observersGroup;\n"
            "    private Object colgramBackInvokedCallback;\n"
            "    private Object colgramBackInvokedDispatcher;\n"
            "\n"
            "    private void colgramUnregisterBackInvokedCallback() {\n"
            "        // colgram-cg44-photoviewer-back-unregister\n"
            "        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && colgramBackInvokedCallback instanceof android.window.OnBackInvokedCallback) {\n"
            "            try {\n"
            "                OnBackInvokedDispatcher dispatcher = colgramBackInvokedDispatcher instanceof OnBackInvokedDispatcher\n"
            "                        ? (OnBackInvokedDispatcher) colgramBackInvokedDispatcher\n"
            "                        : (windowView != null ? windowView.findOnBackInvokedDispatcher() : null);\n"
            "                if (dispatcher != null) {\n"
            "                    dispatcher.unregisterOnBackInvokedCallback((android.window.OnBackInvokedCallback) colgramBackInvokedCallback);\n"
            "                }\n"
            "            } catch (Throwable ignored) {\n"
            "            }\n"
            "        }\n"
            "        colgramBackInvokedCallback = null;\n"
            "        colgramBackInvokedDispatcher = null;\n"
            "    }"
        ),
        "PhotoViewer.java add colgramUnregisterBackInvokedCallback helper",
        eol_patch_fn,
        marker="// colgram-cg44-photoviewer-back-unregister",
    )

    _eol_replace(
        pv_path,
        (
            "            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {\n"
            "                final OnBackInvokedDispatcher dispatcher = windowView.findOnBackInvokedDispatcher();\n"
            "                if (dispatcher != null) {\n"
            "                    dispatcher.registerOnBackInvokedCallback(\n"
            "                        OnBackInvokedDispatcher.PRIORITY_DEFAULT,\n"
            "                        () -> {\n"
            "                            if (parentActivity instanceof LaunchActivity) {\n"
            "                                ((LaunchActivity) parentActivity).onBackPressed();\n"
            "                            } else {\n"
            "                                if (isVisible()) {\n"
            "                                    closePhoto(true, false);\n"
            "                                }\n"
            "                            }\n"
            "                        }\n"
            "                    );\n"
            "                }\n"
            "            }"
        ),
        (
            "            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {\n"
            "                colgramUnregisterBackInvokedCallback();\n"
            "                final OnBackInvokedDispatcher dispatcher = windowView.findOnBackInvokedDispatcher();\n"
            "                if (dispatcher != null) {\n"
            "                    // colgram-cg44-photoviewer-back-guard\n"
            "                    final android.window.OnBackInvokedCallback cb = () -> {\n"
            "                        if (parentActivity == null || parentActivity.isFinishing() || parentActivity.isDestroyed()) {\n"
            "                            return;\n"
            "                        }\n"
            "                        if (parentActivity instanceof LaunchActivity) {\n"
            "                            ((LaunchActivity) parentActivity).onBackPressed();\n"
            "                        } else if (isVisible()) {\n"
            "                            closePhoto(true, false);\n"
            "                        }\n"
            "                    };\n"
            "                    dispatcher.registerOnBackInvokedCallback(\n"
            "                        OnBackInvokedDispatcher.PRIORITY_DEFAULT,\n"
            "                        cb\n"
            "                    );\n"
            "                    colgramBackInvokedCallback = cb;\n"
            "                    colgramBackInvokedDispatcher = dispatcher;\n"
            "                }\n"
            "            }"
        ),
        "PhotoViewer.java guard and track OnBackInvokedCallback",
        eol_patch_fn,
        marker="// colgram-cg44-photoviewer-back-guard",
    )

    _eol_replace(
        pv_path,
        (
            "    private void onHideView() {\n"
            "        if (parentActivity instanceof LaunchActivity) {"
        ),
        (
            "    private void onHideView() {\n"
            "        colgramUnregisterBackInvokedCallback();\n"
            "        if (parentActivity instanceof LaunchActivity) {"
        ),
        "PhotoViewer.java unregister OnBackInvokedCallback in onHideView",
        eol_patch_fn,
        marker="    private void onHideView() {\n        colgramUnregisterBackInvokedCallback();",
    )


def apply(repo_path: str, patch_file_fn, eol_patch_fn) -> None:
    _ = patch_file_fn
    _patch_intro_activity(repo_path, eol_patch_fn)
    _patch_action_bar_layout(repo_path, eol_patch_fn)
    _patch_base_fragment(repo_path, eol_patch_fn)
    _patch_main_tabs_activity(repo_path, eol_patch_fn)
    _patch_launch_activity(repo_path, eol_patch_fn)
    _patch_dialogs_activity(repo_path, eol_patch_fn)
    _patch_view_pager_fixed(repo_path, eol_patch_fn)
    _patch_photo_viewer(repo_path, eol_patch_fn)
    _patch_login_activity(repo_path, eol_patch_fn)
    _patch_two_step_setup_activity(repo_path, eol_patch_fn)
