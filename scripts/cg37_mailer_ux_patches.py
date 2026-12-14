# -*- coding: utf-8 -*-
"""CG37 ColeMailer 1-Tap Pause / Resume / Manage UX in ChatActivity.

Exports `apply(repo_path, eol_patch_fn=None)`:
1. ChatActivity.java (3-dot overflow menu):
   - Adds `colgram_broadcast_pause_toggle = 201` (`colgramBroadcastPauseItem`) directly
     above `colgramBroadcastItem` so any chat/group targeted by a saved ColeMailer
     broadcast (active OR paused) immediately shows:
       * Active: "Приостановить рассылку" + "Управление рассылками"
       * Paused: "Возобновить рассылку" + "Управление рассылками"
   - Allows opening `ColgramBroadcastActivity.openForChat(...)` even when the global
     broadcaster switch is OFF as long as this chat has saved broadcast(s).
2. ChatActivity.java (native `ChatActivityTopPanelLayout` live active banner):
   - Lazily mounts a compact 40dp Telegram-native top banner (`Рассылка активна · [Пауза]`)
     ONLY when an active broadcast targets the currently open chat/group; strictly
     hidden / zero-allocation on chats without active broadcasts.
3. ChatActivity.java lifecycle sync:
   - Subscribes to `ColgramNativeColemailerBridge.addBroadcastStateListener(...)` on
     `onResume()` and unsubscribes cleanly in `onPause()` and `onFragmentDestroy()`.

Strictly 2-pass idempotent, EOL-preserving, and preserves all CG24/CG28/CG30/CG34/CG35 markers.
"""
from __future__ import annotations

import os
from typing import Callable, Optional, Sequence, Tuple


def _read_norm(path: str) -> Tuple[str, str]:
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        raw = fh.read()
    eol = "\r\n" if "\r\n" in raw else "\n"
    return raw.replace("\r\n", "\n"), eol


def _write_if_changed(path: str, old_norm: str, new_norm: str, eol: str) -> bool:
    if new_norm == old_norm:
        return False
    out = new_norm.replace("\n", eol)
    with open(path, "w", encoding="utf-8", newline="") as fh:
        fh.write(out)
    return True


def _patch_variants(
    path: str,
    anchors: Sequence[str],
    replacement: str,
    label: str,
    marker: str = "",
    eol_patch_fn: Optional[Callable[[str, str, str, str], bool]] = None,
) -> bool:
    if not os.path.isfile(path):
        return False
    norm, eol = _read_norm(path)
    new_norm = replacement.replace("\r\n", "\n")
    marker_norm = marker.replace("\r\n", "\n") if marker else ""
    if (marker_norm and marker_norm in norm) or (new_norm and new_norm in norm):
        return False
    for anchor in anchors:
        old_norm = anchor.replace("\r\n", "\n")
        if old_norm in norm:
            if eol_patch_fn is not None:
                return bool(eol_patch_fn(path, old_norm, new_norm, label))
            return _write_if_changed(path, norm, norm.replace(old_norm, new_norm, 1), eol)
    if eol_patch_fn is not None and anchors:
        return bool(eol_patch_fn(path, anchors[0].replace("\r\n", "\n"), new_norm, label))
    raise RuntimeError(f"cg37_mailer_ux_patches: missing anchor for {label} in {path}")


def _patch_chat_activity_mailer_ux(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "ChatActivity.java",
    )
    if not os.path.isfile(path):
        return False

    changed = False

    # 1. Declare menu item id 201 + live banner view + state listener field
    changed |= _patch_variants(
        path,
        [
            "    // colgram-cg34-allow-delete-field\n",
            "    private final static int tag_message = 28;\n",
        ],
        (
            "    // COLGRAM_CG37_MAILER_PAUSE_FIELD = 1\n"
            "    private final static int colgram_broadcast_pause_toggle = 201;\n"
            "    private ActionBarMenuItem.Item colgramBroadcastPauseItem;\n"
            "    private View colgramBroadcastActiveBanner;\n"
            "    private Runnable colgramBroadcastStateObserver;\n"
            "    // colgram-cg34-allow-delete-field\n"
        ),
        "ChatActivity declare colgram_broadcast_pause_toggle=201 & active banner fields (CG37)",
        marker="COLGRAM_CG37_MAILER_PAUSE_FIELD = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 2. Handle click on colgram_broadcast_pause_toggle in ActionBarMenuOnItemClick
    changed |= _patch_variants(
        path,
        [
            "                } else if (id == topic_close) {\n",
        ],
        (
            "                } else if (id == colgram_broadcast_pause_toggle) {\n"
            "                    // COLGRAM_CG37_MAILER_PAUSE_CLICK = 1\n"
            "                    colgramHandleBroadcastQuickPause();\n"
            "                } else if (id == topic_close) {\n"
        ),
        "ChatActivity handle colgram_broadcast_pause_toggle click (CG37)",
        marker="COLGRAM_CG37_MAILER_PAUSE_CLICK = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 3. Refresh pause toggle & manage label on 3-dot submenu open (immediately after colgramUpdateBroadcastHeaderItem)
    changed |= _patch_variants(
        path,
        [
            "                    // colgram-fake-chat-submenu-refresh\n",
        ],
        (
            "                    // COLGRAM_CG37_MAILER_PAUSE_REFRESH = 1\n"
            "                    colgramUpdateBroadcastPauseHeaderItem();\n"
            "                    // colgram-fake-chat-submenu-refresh\n"
        ),
        "ChatActivity.onShowSubMenu refresh colgramBroadcastPauseItem (CG37)",
        marker="COLGRAM_CG37_MAILER_PAUSE_REFRESH = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 4a. Register 1-tap pause/resume sub-item directly above colgramBroadcastItem
    changed |= _patch_variants(
        path,
        [
            "            // colgram-broadcast-header-item\n",
        ],
        (
            "            // COLGRAM_CG37_MAILER_PAUSE_ITEM = 1\n"
            "            colgramBroadcastPauseItem = headerItem.lazilyAddSubItem(\n"
            "                    colgram_broadcast_pause_toggle,\n"
            "                    R.drawable.msg_round_pause_m,\n"
            "                    \"Приостановить рассылку\");\n"
            "            // colgram-broadcast-header-item\n"
        ),
        "ChatActivity.createView add colgramBroadcastPauseItem to 3-dot headerItem (CG37)",
        marker="COLGRAM_CG37_MAILER_PAUSE_ITEM = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 4b. Sync pause item & manage label right after colgramBroadcastItem is created
    changed |= _patch_variants(
        path,
        [
            "            // colgram-fake-chat-header-item\n",
        ],
        (
            "            // COLGRAM_CG37_MAILER_PAUSE_INIT = 1\n"
            "            colgramUpdateBroadcastPauseHeaderItem();\n"
            "            // colgram-fake-chat-header-item\n"
        ),
        "ChatActivity.createView initialize colgramBroadcastPauseItem visibility (CG37)",
        marker="COLGRAM_CG37_MAILER_PAUSE_INIT = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 5. Live active broadcast top banner inside native ChatActivityTopPanelLayout
    changed |= _patch_variants(
        path,
        [
            (
                "        topPanelLayout.setViewVisible(topChatPanelView, show, animated);\n"
                "\n"
                "        checkListViewPaddings();"
            ),
        ],
        (
            "        topPanelLayout.setViewVisible(topChatPanelView, show, animated);\n"
            "        // COLGRAM_CG37_MAILER_TOP_BANNER = 1\n"
            "        colgramUpdateBroadcastActiveBanner(animated);\n"
            "\n"
            "        checkListViewPaddings();"
        ),
        "ChatActivity.updateTopPanel sync live ColeMailer active top banner (CG37)",
        marker="COLGRAM_CG37_MAILER_TOP_BANNER = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 6a. onResume: attach state observer and refresh banner + menu
    changed |= _patch_variants(
        path,
        [
            (
                "        checkShowBlur(false);\n"
                "        activityResumeTime = System.currentTimeMillis();"
            ),
        ],
        (
            "        checkShowBlur(false);\n"
            "        activityResumeTime = System.currentTimeMillis();\n"
            "        // COLGRAM_CG37_MAILER_RESUME = 1\n"
            "        colgramAttachBroadcastObserverAndRefresh();"
        ),
        "ChatActivity.onResume attach ColeMailer state observer & refresh banner (CG37)",
        marker="COLGRAM_CG37_MAILER_RESUME = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 6b. onPause: detach state observer
    changed |= _patch_variants(
        path,
        [
            (
                "        scrolling = false;\n"
                "        if (scrimPopupWindow != null) {"
            ),
        ],
        (
            "        // COLGRAM_CG37_MAILER_PAUSE_DETACH = 1\n"
            "        colgramDetachBroadcastObserver();\n"
            "        scrolling = false;\n"
            "        if (scrimPopupWindow != null) {"
        ),
        "ChatActivity.onPause detach ColeMailer state observer (CG37)",
        marker="COLGRAM_CG37_MAILER_PAUSE_DETACH = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 6c. onFragmentDestroy: detach state observer and clear banner reference
    changed |= _patch_variants(
        path,
        [
            "        ColgramPostButtonsSheet.detachForChat(this);",
        ],
        (
            "        ColgramPostButtonsSheet.detachForChat(this);\n"
            "        // COLGRAM_CG37_MAILER_DESTROY = 1\n"
            "        colgramDetachBroadcastObserver();\n"
            "        colgramBroadcastActiveBanner = null;"
        ),
        "ChatActivity.onFragmentDestroy cleanup ColeMailer state observer & banner (CG37)",
        marker="COLGRAM_CG37_MAILER_DESTROY = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 7a. Allow opening Broadcast manager when this chat has saved broadcasts even if global toggle is OFF
    changed |= _patch_variants(
        path,
        [
            (
                "    public boolean colgramCanShowBroadcastConfig() {\n"
                "        if (!org.colgram.core.ColgramConfig.isBroadcasterEnabled()) {\n"
                "            return false;\n"
                "        }"
            ),
        ],
        (
            "    public boolean colgramCanShowBroadcastConfig() {\n"
            "        // COLGRAM_CG37_MAILER_CAN_SHOW = 1\n"
            "        if (!org.colgram.core.ColgramConfig.isBroadcasterEnabled()\n"
            "                && !ColgramBroadcastActivity.hasSavedBroadcastsForDialog(currentAccount, dialog_id)) {\n"
            "            return false;\n"
            "        }"
        ),
        "ChatActivity.colgramCanShowBroadcastConfig allow saved broadcasts for chat even when paused (CG37)",
        marker="COLGRAM_CG37_MAILER_CAN_SHOW = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 7b. Helper methods placed strictly BEFORE // colgram-post-buttons-chat-helpers
    changed |= _patch_variants(
        path,
        [
            "    // colgram-post-buttons-chat-helpers\n",
        ],
        (
            "    // COLGRAM_CG37_MAILER_HELPERS = 1\n"
            "    private boolean colgramIsEligibleBroadcastChat() {\n"
            "        if (chatMode != MODE_DEFAULT || currentEncryptedChat != null || dialog_id == 0L) {\n"
            "            return false;\n"
            "        }\n"
            "        if (DialogObject.isEncryptedDialog(dialog_id) || DialogObject.isFolderDialogId(dialog_id)) {\n"
            "            return false;\n"
            "        }\n"
            "        if (currentUser != null && UserObject.isUserSelf(currentUser)) {\n"
            "            return false;\n"
            "        }\n"
            "        return !org.colgram.core.ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(dialog_id);\n"
            "    }\n\n"
            "    private String colgramResolveBroadcastChatTitle() {\n"
            "        if (currentUser != null) {\n"
            "            String uname = UserObject.getUserName(currentUser);\n"
            "            if (!TextUtils.isEmpty(uname)) {\n"
            "                return uname;\n"
            "            }\n"
            "        } else if (currentChat != null && !TextUtils.isEmpty(currentChat.title)) {\n"
            "            return currentChat.title;\n"
            "        }\n"
            "        return \"ID \" + dialog_id;\n"
            "    }\n\n"
            "    public void colgramUpdateBroadcastPauseHeaderItem() {\n"
            "        boolean eligible = colgramIsEligibleBroadcastChat();\n"
            "        ColgramBroadcastActivity.bindChatBroadcastMenuItems(\n"
            "                currentAccount,\n"
            "                dialog_id,\n"
            "                eligible,\n"
            "                colgramBroadcastPauseItem,\n"
            "                colgramBroadcastItem,\n"
            "                themeDelegate);\n"
            "    }\n\n"
            "    public void colgramHandleBroadcastQuickPause() {\n"
            "        if (!colgramIsEligibleBroadcastChat()) {\n"
            "            return;\n"
            "        }\n"
            "        ColgramBroadcastActivity.handleChatQuickPauseAction(\n"
            "                this,\n"
            "                currentAccount,\n"
            "                dialog_id,\n"
            "                colgramResolveBroadcastChatTitle(),\n"
            "                () -> {\n"
            "                    colgramUpdateBroadcastHeaderItem();\n"
            "                    colgramUpdateBroadcastPauseHeaderItem();\n"
            "                    colgramUpdateBroadcastActiveBanner(true);\n"
            "                });\n"
            "    }\n\n"
            "    private void colgramUpdateBroadcastActiveBanner(boolean animated) {\n"
            "        if (topPanelLayout == null) {\n"
            "            return;\n"
            "        }\n"
            "        boolean showActive = colgramIsEligibleBroadcastChat()\n"
            "                && ColgramBroadcastActivity.hasActiveBroadcastsForDialog(currentAccount, dialog_id);\n"
            "        if (!showActive) {\n"
            "            if (colgramBroadcastActiveBanner != null) {\n"
            "                topPanelLayout.setViewVisible(colgramBroadcastActiveBanner, false, animated);\n"
            "            }\n"
            "            return;\n"
            "        }\n"
            "        if (getContext() == null) {\n"
            "            return;\n"
            "        }\n"
            "        if (colgramBroadcastActiveBanner == null) {\n"
            "            colgramBroadcastActiveBanner = ColgramBroadcastActivity.createChatActiveBannerView(\n"
            "                    this,\n"
            "                    currentAccount,\n"
            "                    dialog_id,\n"
            "                    colgramResolveBroadcastChatTitle(),\n"
            "                    themeDelegate,\n"
            "                    () -> {\n"
            "                        colgramUpdateBroadcastHeaderItem();\n"
            "                        colgramUpdateBroadcastPauseHeaderItem();\n"
            "                        colgramUpdateBroadcastActiveBanner(true);\n"
            "                    });\n"
            "            colgramBroadcastActiveBanner.setVisibility(View.GONE);\n"
            "            topPanelLayout.addView(colgramBroadcastActiveBanner, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 40));\n"
            "            topPanelLayout.setPriority(colgramBroadcastActiveBanner, 11);\n"
            "            topPanelLayout.setDebugName(colgramBroadcastActiveBanner, \"colgram broadcast active banner\");\n"
            "        }\n"
            "        ColgramBroadcastActivity.bindChatActiveBannerView(\n"
            "                colgramBroadcastActiveBanner, currentAccount, dialog_id, themeDelegate);\n"
            "        topPanelLayout.setViewVisible(colgramBroadcastActiveBanner, true, animated);\n"
            "    }\n\n"
            "    private void colgramAttachBroadcastObserverAndRefresh() {\n"
            "        if (colgramBroadcastStateObserver == null) {\n"
            "            colgramBroadcastStateObserver = () -> {\n"
            "                if (getParentActivity() == null || fragmentView == null) {\n"
            "                    return;\n"
            "                }\n"
            "                colgramUpdateBroadcastHeaderItem();\n"
            "                colgramUpdateBroadcastPauseHeaderItem();\n"
            "                colgramUpdateBroadcastActiveBanner(true);\n"
            "                checkListViewPaddings();\n"
            "            };\n"
            "        }\n"
            "        org.telegram.messenger.ColgramNativeColemailerBridge.addBroadcastStateListener(colgramBroadcastStateObserver);\n"
            "        colgramUpdateBroadcastHeaderItem();\n"
            "        colgramUpdateBroadcastPauseHeaderItem();\n"
            "        colgramUpdateBroadcastActiveBanner(false);\n"
            "    }\n\n"
            "    private void colgramDetachBroadcastObserver() {\n"
            "        if (colgramBroadcastStateObserver != null) {\n"
            "            org.telegram.messenger.ColgramNativeColemailerBridge.removeBroadcastStateListener(colgramBroadcastStateObserver);\n"
            "        }\n"
            "    }\n\n"
            "    // colgram-post-buttons-chat-helpers\n"
        ),
        "ChatActivity add CG37 ColeMailer 1-tap pause/resume & live active top banner helpers (CG37)",
        marker="COLGRAM_CG37_MAILER_HELPERS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def apply_cg37_mailer_ux_patches(repo_path: str, eol_patch_fn=None) -> bool:
    return _patch_chat_activity_mailer_ux(repo_path, eol_patch_fn=eol_patch_fn)


apply = apply_cg37_mailer_ux_patches
