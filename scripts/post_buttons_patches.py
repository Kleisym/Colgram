# -*- coding: utf-8 -*-
"""
Colgram Workstream C Modular Patcher — Multi-Row Colored Inline Post Buttons.

Contract E entrypoint:
    apply(repo_path: str, patch_file_fn, eol_patch_fn) -> None

Strictly 2-pass idempotent, CRLF/LF-preserving, and isolated to ONLY:
  1. TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java
  2. TMessagesProj/src/main/java/org/telegram/ui/Components/ChatActivityEnterView.java
  3. TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java

ZERO edits to ChatAttachAlert.java or Koliti files.
"""

import os


def _eol_replace(path: str, old: str, new: str, label: str, eol_patch_fn, marker: str = "") -> None:
    if os.path.isfile(path):
        with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
            norm = fh.read().replace("\r\n", "\n")
        if (marker and marker in norm) or new in norm:
            return
    eol_patch_fn(path, old, new, label)


def _patch_send_messages_helper(repo_path: str, eol_patch_fn) -> None:
    smh = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java",
        "org", "telegram", "messenger", "SendMessagesHelper.java",
    )

    # 1. Local message markup + params null guard + pending Mode A media markup pickup
    _eol_replace(
        smh,
        (
            "            if (replyMarkup != null && encryptedChat == null) {\n"
            "                newMsg.flags |= TLRPC.MESSAGE_FLAG_HAS_MARKUP;\n"
            "                newMsg.reply_markup = replyMarkup;\n"
            "                String bot = params.get(\"bot\");\n"
            "                if (bot != null) {\n"
            "                    newMsg.via_bot_id = Long.parseLong(bot);\n"
            "                }\n"
            "            }"
        ),
        (
            "            // colgram-post-buttons-smh-local\n"
            "            if (replyMarkup == null && encryptedChat == null && !isGroup && getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot) {\n"
            "                replyMarkup = org.telegram.ui.ColgramPostButtonsBridge.consumeBotPendingMediaMarkup(currentAccount, peer);\n"
            "            }\n"
            "            if (replyMarkup != null && encryptedChat == null) {\n"
            "                newMsg.flags |= TLRPC.MESSAGE_FLAG_HAS_MARKUP;\n"
            "                newMsg.reply_markup = replyMarkup;\n"
            "                String bot = params != null ? params.get(\"bot\") : null;\n"
            "                if (bot != null) {\n"
            "                    newMsg.via_bot_id = Long.parseLong(bot);\n"
            "                }\n"
            "            }"
        ),
        "SendMessagesHelper.java bot-gated local replyMarkup + null-safe params",
        eol_patch_fn,
        marker="// colgram-post-buttons-smh-local",
    )

    # 2. Bot-gated MTProto reply_markup + flags |= 4 on mediaWebPage TL_messages_sendMedia
    _eol_replace(
        smh,
        (
            "                        reqSend.invert_media = newMsg.invert_media;\n"
            "                        applyMonoForumPeerId(reqSend, sendMessageParams.monoForumPeer);\n"
            "                        if (sendMessageParams.suggestionParams != null) {"
        ),
        (
            "                        reqSend.invert_media = newMsg.invert_media;\n"
            "                        applyMonoForumPeerId(reqSend, sendMessageParams.monoForumPeer);\n"
            "                        // colgram-post-buttons-smh-webpage\n"
            "                        if (replyMarkup != null && getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot) {\n"
            "                            reqSend.reply_markup = replyMarkup;\n"
            "                            reqSend.flags |= 4;\n"
            "                        }\n"
            "                        if (sendMessageParams.suggestionParams != null) {"
        ),
        "SendMessagesHelper.java bot-gated reply_markup on mediaWebPage",
        eol_patch_fn,
        marker="// colgram-post-buttons-smh-webpage",
    )

    # 3. Bot-gated MTProto reply_markup + flags |= 4 on TL_messages_sendMessage
    _eol_replace(
        smh,
        (
            "                        reqSend.invert_media = newMsg.invert_media;\n"
            "                        applyMonoForumPeerId(reqSend, sendMessageParams.monoForumPeer);\n"
            "                        if (retryMessageObject == null) {"
        ),
        (
            "                        reqSend.invert_media = newMsg.invert_media;\n"
            "                        applyMonoForumPeerId(reqSend, sendMessageParams.monoForumPeer);\n"
            "                        // colgram-post-buttons-smh-text\n"
            "                        if (replyMarkup != null && getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot) {\n"
            "                            reqSend.reply_markup = replyMarkup;\n"
            "                            reqSend.flags |= 4;\n"
            "                        }\n"
            "                        if (retryMessageObject == null) {"
        ),
        "SendMessagesHelper.java bot-gated reply_markup on sendMessage",
        eol_patch_fn,
        marker="// colgram-post-buttons-smh-text",
    )

    # 4. Bot-gated MTProto reply_markup + flags |= 4 on TL_messages_sendMedia
    _eol_replace(
        smh,
        (
            "                        if (delayedMessage != null) {\n"
            "                            delayedMessage.sendRequest = request;\n"
            "                        }\n"
            "                        applyMonoForumPeerId(request, sendMessageParams.monoForumPeer);\n"
            "                        reqSend = request;"
        ),
        (
            "                        // colgram-post-buttons-smh-media\n"
            "                        if (replyMarkup != null && getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot) {\n"
            "                            request.reply_markup = replyMarkup;\n"
            "                            request.flags |= 4;\n"
            "                        }\n"
            "                        if (delayedMessage != null) {\n"
            "                            delayedMessage.sendRequest = request;\n"
            "                        }\n"
            "                        applyMonoForumPeerId(request, sendMessageParams.monoForumPeer);\n"
            "                        reqSend = request;"
        ),
        "SendMessagesHelper.java bot-gated reply_markup on sendMedia",
        eol_patch_fn,
        marker="// colgram-post-buttons-smh-media",
    )


def _patch_chat_activity_enter_view(repo_path: str, eol_patch_fn) -> None:
    enter = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java",
        "org", "telegram", "ui", "Components", "ChatActivityEnterView.java",
    )

    # 1. Draft badge view inside sendButtonContainer
    _eol_replace(
        enter,
        (
            "        sendButton.setOnLongClickListener(this::onSendLongClick);\n"
            "        if (AndroidUtilities.isAccessibilityScreenReaderEnabled()) {\n"
            "            sendButtonContainer.setOnLongClickListener(this::onSendLongClick);\n"
            "        }"
        ),
        (
            "        sendButton.setOnLongClickListener(this::onSendLongClick);\n"
            "        if (AndroidUtilities.isAccessibilityScreenReaderEnabled()) {\n"
            "            sendButtonContainer.setOnLongClickListener(this::onSendLongClick);\n"
            "        }\n"
            "        // colgram-post-buttons-badge-init\n"
            "        colgramPostButtonsBadge = new android.widget.TextView(context);\n"
            "        colgramPostButtonsBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f);\n"
            "        colgramPostButtonsBadge.setTypeface(AndroidUtilities.bold());\n"
            "        colgramPostButtonsBadge.setGravity(Gravity.CENTER);\n"
            "        colgramPostButtonsBadge.setSingleLine(true);\n"
            "        colgramPostButtonsBadge.setPadding(dp(5), dp(1), dp(5), dp(1));\n"
            "        colgramPostButtonsBadge.setVisibility(GONE);\n"
            "        colgramPostButtonsBadge.setOnClickListener(v -> {\n"
            "            if (parentFragment != null) {\n"
            "                parentFragment.colgramOpenPostButtonsSheet(null);\n"
            "            }\n"
            "        });\n"
            "        sendButtonContainer.addView(colgramPostButtonsBadge, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, 17, Gravity.RIGHT | Gravity.TOP, 0, 2, 2, 0));\n"
            "        colgramUpdatePostButtonsBadge();"
        ),
        "ChatActivityEnterView.java post buttons draft badge init",
        eol_patch_fn,
        marker="// colgram-post-buttons-badge-init",
    )

    # 2. Legacy send long-press popup menu item (!isStories)
    _eol_replace(
        enter,
        (
            "                    sendPopupLayout.addView(sendWithoutSoundButton, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, DEFAULT_HEIGHT));\n"
            "                }\n"
            "                sendPopupLayout.setupRadialSelectors(getThemedColor(Theme.key_dialogButtonSelector));"
        ),
        (
            "                    sendPopupLayout.addView(sendWithoutSoundButton, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, DEFAULT_HEIGHT));\n"
            "                }\n"
            "                // colgram-post-buttons-legacy-send-menu\n"
            "                if (!isStories && parentFragment != null && parentFragment.colgramCanShowPostButtons()) {\n"
            "                    ActionBarMenuSubItem colgramButtonsItem = new ActionBarMenuSubItem(getContext(), false, true, resourcesProvider);\n"
            "                    String colgramBadge = parentFragment.colgramGetPendingPostButtonsBadge();\n"
            "                    colgramButtonsItem.setTextAndIcon(TextUtils.isEmpty(colgramBadge) ? \"Кнопки поста\" : \"Кнопки поста (\" + colgramBadge + \")\", R.drawable.msg_mini_customize);\n"
            "                    colgramButtonsItem.setMinimumWidth(dp(196));\n"
            "                    colgramButtonsItem.setOnClickListener(v -> {\n"
            "                        if (sendPopupWindow != null && sendPopupWindow.isShowing()) {\n"
            "                            sendPopupWindow.dismiss();\n"
            "                        }\n"
            "                        parentFragment.colgramOpenPostButtonsSheet(null);\n"
            "                    });\n"
            "                    sendPopupLayout.addView(colgramButtonsItem, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, DEFAULT_HEIGHT));\n"
            "                }\n"
            "                sendPopupLayout.setupRadialSelectors(getThemedColor(Theme.key_dialogButtonSelector));"
        ),
        "ChatActivityEnterView.java legacy send popup post buttons entry",
        eol_patch_fn,
        marker="// colgram-post-buttons-legacy-send-menu",
    )

    # 3. Primary MessageSendPreview ItemOptions entry
    _eol_replace(
        enter,
        (
            "                } else {\n"
            "                    dismissSendPreviewSent = !shownDialog;\n"
            "                    AndroidUtilities.cancelRunOnUIThread(dismissSendPreview);\n"
            "                    AndroidUtilities.runOnUIThread(dismissSendPreview, 500);\n"
            "                }\n"
            "            });\n"
            "        }\n"
            "        options.setupSelectors();"
        ),
        (
            "                } else {\n"
            "                    dismissSendPreviewSent = !shownDialog;\n"
            "                    AndroidUtilities.cancelRunOnUIThread(dismissSendPreview);\n"
            "                    AndroidUtilities.runOnUIThread(dismissSendPreview, 500);\n"
            "                }\n"
            "            });\n"
            "        }\n"
            "        // colgram-post-buttons-preview-send-menu\n"
            "        if (parentFragment != null && parentFragment.colgramCanShowPostButtons()) {\n"
            "            String colgramBadge = parentFragment.colgramGetPendingPostButtonsBadge();\n"
            "            options.add(R.drawable.msg_mini_customize, TextUtils.isEmpty(colgramBadge) ? \"Кнопки поста\" : \"Кнопки поста (\" + colgramBadge + \")\", () -> {\n"
            "                if (messageSendPreview != null) {\n"
            "                    messageSendPreview.dismiss(true);\n"
            "                    messageSendPreview = null;\n"
            "                }\n"
            "                parentFragment.colgramOpenPostButtonsSheet(null);\n"
            "            });\n"
            "        }\n"
            "        options.setupSelectors();"
        ),
        "ChatActivityEnterView.java MessageSendPreview post buttons entry",
        eol_patch_fn,
        marker="// colgram-post-buttons-preview-send-menu",
    )

    # 4. Sync badge on setDialogId
    _eol_replace(
        enter,
        (
            "    public void setDialogId(long id, int account) {\n"
            "        dialog_id = id;"
        ),
        (
            "    public void setDialogId(long id, int account) {\n"
            "        dialog_id = id;\n"
            "        // colgram-post-buttons-set-dialog\n"
            "        colgramUpdatePostButtonsBadge();"
        ),
        "ChatActivityEnterView.java sync badge in setDialogId",
        eol_patch_fn,
        marker="// colgram-post-buttons-set-dialog",
    )

    # 5. Mode B dispatch handoff in processSendingText
    _eol_replace(
        enter,
        (
            "        int maxLength = accountInstance.getMessagesController().getMaxMessageLength();\n"
            "        if (text.length() != 0) {"
        ),
        (
            "        int maxLength = accountInstance.getMessagesController().getMaxMessageLength();\n"
            "        if (text.length() != 0) {\n"
            "            // colgram-post-buttons-mode-b-handoff\n"
            "            if (parentFragment != null && parentFragment.colgramHasPendingPostButtons()\n"
            "                    && !org.telegram.ui.ColgramPostButtonsBridge.isBotAccount(currentAccount)) {\n"
            "                if (parentFragment.colgramSendTextWithPendingButtons(text, notify, (scheduleDate != 0 || isInScheduleMode()) ? Math.max(1, scheduleDate) : 0, this::colgramUpdatePostButtonsBadge)) {\n"
            "                    if (delegate != null && parentFragment != null && (scheduleDate != 0) == parentFragment.isInScheduleMode()) {\n"
            "                        delegate.prepareMessageSending();\n"
            "                    }\n"
            "                    return true;\n"
            "                }\n"
            "                return false;\n"
            "            }"
        ),
        "ChatActivityEnterView.java Mode B draft post buttons handoff",
        eol_patch_fn,
        marker="// colgram-post-buttons-mode-b-handoff",
    )

    # 6. Mode A native Bot Account replyMarkup attachment in processSendingText
    _eol_replace(
        enter,
        (
            "                SendMessagesHelper.getInstance(currentAccount).sendMessage(params);\n"
            "                start = end + 1;\n"
            "            } while (end != text.length());"
        ),
        (
            "                // colgram-post-buttons-mode-a-attach\n"
            "                if (end == text.length() && parentFragment != null && parentFragment.colgramHasPendingPostButtons()\n"
            "                        && org.telegram.ui.ColgramPostButtonsBridge.isBotAccount(currentAccount)) {\n"
            "                    params.replyMarkup = org.telegram.ui.ColgramPostButtonsBridge.takeDraftMarkupForBot(currentAccount, dialog_id);\n"
            "                    if (params.params == null) {\n"
            "                        params.params = new java.util.HashMap<>();\n"
            "                    }\n"
            "                    colgramUpdatePostButtonsBadge();\n"
            "                }\n"
            "                SendMessagesHelper.getInstance(currentAccount).sendMessage(params);\n"
            "                start = end + 1;\n"
            "            } while (end != text.length());"
        ),
        "ChatActivityEnterView.java Mode A bot draft replyMarkup attach",
        eol_patch_fn,
        marker="// colgram-post-buttons-mode-a-attach",
    )

    # 7. Badge field, colgramUpdatePostButtonsBadge(), and checkSendButton sync
    _eol_replace(
        enter,
        (
            "    public void checkSendButton(boolean animated) {\n"
            "        if (editingMessageObject != null || recordingAudioVideo) {"
        ),
        (
            "    // colgram-post-buttons-badge-method\n"
            "    private android.widget.TextView colgramPostButtonsBadge;\n\n"
            "    public void colgramUpdatePostButtonsBadge() {\n"
            "        if (colgramPostButtonsBadge == null) {\n"
            "            return;\n"
            "        }\n"
            "        String badge = parentFragment != null ? parentFragment.colgramGetPendingPostButtonsBadge() : \"\";\n"
            "        if (TextUtils.isEmpty(badge)) {\n"
            "            colgramPostButtonsBadge.setVisibility(GONE);\n"
            "        } else {\n"
            "            int bg = getThemedColor(Theme.key_chat_messagePanelSend);\n"
            "            int fg = org.colgram.core.ColgramThemePolicy.contrastInkOn(bg);\n"
            "            android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();\n"
            "            gd.setColor(bg);\n"
            "            gd.setCornerRadius(dp(9));\n"
            "            gd.setStroke(Math.max(1, dp(1f)), getThemedColor(Theme.key_chat_messagePanelBackground));\n"
            "            colgramPostButtonsBadge.setBackground(gd);\n"
            "            colgramPostButtonsBadge.setTextColor(fg);\n"
            "            colgramPostButtonsBadge.setText(badge);\n"
            "            colgramPostButtonsBadge.setVisibility(VISIBLE);\n"
            "        }\n"
            "    }\n\n"
            "    public void checkSendButton(boolean animated) {\n"
            "        colgramUpdatePostButtonsBadge();\n"
            "        if (editingMessageObject != null || recordingAudioVideo) {"
        ),
        "ChatActivityEnterView.java badge field + colgramUpdatePostButtonsBadge",
        eol_patch_fn,
        marker="// colgram-post-buttons-badge-method",
    )


def _patch_chat_activity(repo_path: str, eol_patch_fn) -> None:
    chat = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java",
        "org", "telegram", "ui", "ChatActivity.java",
    )

    # 1. Request code 9744
    _eol_replace(
        chat,
        "    private static final int COLGRAM_REQ_PICK_VIDEO_WALLPAPER = 9743;",
        (
            "    private static final int COLGRAM_REQ_PICK_VIDEO_WALLPAPER = 9743;\n"
            "    private static final int COLGRAM_REQ_PICK_POST_MEDIA = 9744;"
        ),
        "ChatActivity.java COLGRAM_REQ_PICK_POST_MEDIA = 9744",
        eol_patch_fn,
        marker="COLGRAM_REQ_PICK_POST_MEDIA = 9744;",
    )

    # 2. Header sub-item id 195
    _eol_replace(
        chat,
        "    private final static int colgram_select_between = 194;",
        (
            "    private final static int colgram_select_between = 194;\n"
            "    private final static int colgram_post_buttons = 195;"
        ),
        "ChatActivity.java colgram_post_buttons = 195",
        eol_patch_fn,
        marker="colgram_post_buttons = 195;",
    )

    # 3. onFragmentDestroy cleanup
    _eol_replace(
        chat,
        (
            "        colgramLoadedWallpaperImagePath = null;\n"
            "        colgramLoadedWallpaperDrawable = null;"
        ),
        (
            "        colgramLoadedWallpaperImagePath = null;\n"
            "        colgramLoadedWallpaperDrawable = null;\n"
            "        ColgramPostButtonsSheet.detachForChat(this);"
        ),
        "ChatActivity.java onFragmentDestroy detach ColgramPostButtonsSheet",
        eol_patch_fn,
        marker="ColgramPostButtonsSheet.detachForChat(this);",
    )

    # 4. Header 3-dot click handling
    _eol_replace(
        chat,
        (
            "                } else if (id == colgram_dm_auto_delete_mute) {\n"
            "                    colgramToggleDmAutoDeleteMute();"
        ),
        (
            "                } else if (id == colgram_dm_auto_delete_mute) {\n"
            "                    colgramToggleDmAutoDeleteMute();\n"
            "                } else if (id == colgram_post_buttons) {\n"
            "                    colgramOpenPostButtonsSheet(null);"
        ),
        "ChatActivity.java header 3-dot click colgram_post_buttons",
        eol_patch_fn,
        marker="id == colgram_post_buttons",
    )

    # 5. Header 3-dot item creation
    _eol_replace(
        chat,
        (
            "            if (themeDelegate.isThemeChangeAvailable(true)) {\n"
            "                headerItem.lazilyAddSubItem(change_colors, R.drawable.msg_background, LocaleController.getString(R.string.SetWallpapers));\n"
            "                if (colgramHasAnyRemovableWallpaper()) {\n"
            "                    headerItem.lazilyAddSubItem(colgram_clear_wallpaper, R.drawable.msg_delete, \"Убрать обои\");\n"
            "                }\n"
            "            }"
        ),
        (
            "            if (themeDelegate.isThemeChangeAvailable(true)) {\n"
            "                headerItem.lazilyAddSubItem(change_colors, R.drawable.msg_background, LocaleController.getString(R.string.SetWallpapers));\n"
            "                if (colgramHasAnyRemovableWallpaper()) {\n"
            "                    headerItem.lazilyAddSubItem(colgram_clear_wallpaper, R.drawable.msg_delete, \"Убрать обои\");\n"
            "                }\n"
            "            }\n"
            "            // colgram-post-buttons-header-item\n"
            "            if (colgramCanShowPostButtons()) {\n"
            "                headerItem.lazilyAddSubItem(colgram_post_buttons, R.drawable.msg_mini_customize, \"Кнопки поста\");\n"
            "            }"
        ),
        "ChatActivity.java header 3-dot item colgram_post_buttons",
        eol_patch_fn,
        marker="// colgram-post-buttons-header-item",
    )

    # 6. onActivityResultFragment forwarding for 9744
    _eol_replace(
        chat,
        (
            "        if (resultCode == Activity.RESULT_OK) {\n"
            "            if (requestCode == COLGRAM_REQ_PICK_VIDEO_WALLPAPER"
        ),
        (
            "        // colgram-post-buttons-activity-result\n"
            "        if (requestCode == COLGRAM_REQ_PICK_POST_MEDIA && ColgramPostButtonsSheet.handleActivityResult(getParentActivity(), requestCode, resultCode, data)) {\n"
            "            return;\n"
            "        }\n"
            "        if (resultCode == Activity.RESULT_OK) {\n"
            "            if (requestCode == COLGRAM_REQ_PICK_VIDEO_WALLPAPER"
        ),
        "ChatActivity.java onActivityResultFragment 9744",
        eol_patch_fn,
        marker="// colgram-post-buttons-activity-result",
    )

    # 7. Message context menu option 9992 handler
    _eol_replace(
        chat,
        (
            "            selectedObject = null;\n"
            "            selectedObjectGroup = null;\n"
            "            selectedObjectToEditCaption = null;\n"
            "            closeMenu(true);\n"
            "            return;\n"
            "        }\n\n"
            "        boolean preserveDim = false;\n"
            "        switch (option) {"
        ),
        (
            "            selectedObject = null;\n"
            "            selectedObjectGroup = null;\n"
            "            selectedObjectToEditCaption = null;\n"
            "            closeMenu(true);\n"
            "            return;\n"
            "        }\n"
            "        // colgram-post-buttons-option-9992\n"
            "        if (option == 9992) {\n"
            "            final MessageObject colgramTargetMsg = selectedObject;\n"
            "            selectedObject = null;\n"
            "            selectedObjectGroup = null;\n"
            "            selectedObjectToEditCaption = null;\n"
            "            closeMenu(true);\n"
            "            if (colgramTargetMsg != null) {\n"
            "                ColgramPostButtonsSheet.showForEditMessage(ChatActivity.this, colgramTargetMsg);\n"
            "            }\n"
            "            return;\n"
            "        }\n\n"
            "        boolean preserveDim = false;\n"
            "        switch (option) {"
        ),
        "ChatActivity.java processSelectedOption 9992",
        eol_patch_fn,
        marker="// colgram-post-buttons-option-9992",
    )

    # 8. fillMessageMenu option 9992 (place after groupedMessages so koliti_split 9991 anchor stays intact)
    menu_block = (
        "        // colgram-post-buttons-fill-menu-9992\n"
        "        if (ColgramPostButtonsBridge.canEditMessageButtons(currentAccount, selectedObject, currentChat, currentEncryptedChat, chatMode)) {\n"
        "            boolean colgramHasBtns = selectedObject.messageOwner != null && selectedObject.messageOwner.reply_markup != null;\n"
        "            items.add(colgramHasBtns ? \"Изменить кнопки\" : \"Кнопки поста\");\n"
        "            options.add(9992);\n"
        "            icons.add(R.drawable.msg_mini_customize);\n"
        "        }"
    )
    menu_anchor = (
        "        final MessageObject message = selectedObject;\n"
        "        final MessageObject.GroupedMessages groupedMessages = selectedObjectGroup;"
    )
    legacy_before_anchor = menu_block + "\n" + menu_anchor
    converged_after_anchor = menu_anchor + "\n" + menu_block
    if os.path.isfile(chat):
        with open(chat, "r", encoding="utf-8", errors="ignore", newline="") as fh:
            chat_norm = fh.read().replace("\r\n", "\n")
    else:
        chat_norm = ""
    if converged_after_anchor in chat_norm:
        pass
    elif legacy_before_anchor in chat_norm:
        eol_patch_fn(
            chat,
            legacy_before_anchor,
            converged_after_anchor,
            "ChatActivity.java fillMessageMenu option 9992",
        )
    else:
        _eol_replace(
            chat,
            menu_anchor,
            converged_after_anchor,
            "ChatActivity.java fillMessageMenu option 9992",
            eol_patch_fn,
            marker=converged_after_anchor,
        )

    # 9. Helper methods on ChatActivity
    _eol_replace(
        chat,
        "    private boolean colgramIsMessageSelected(MessageObject obj) {",
        (
            "    // colgram-post-buttons-chat-helpers\n"
            "    public boolean colgramCanShowPostButtons() {\n"
            "        return ColgramPostButtonsBridge.canOpenComposerBuilder(\n"
            "                currentAccount, dialog_id, currentChat, currentUser, currentEncryptedChat, chatMode);\n"
            "    }\n\n"
            "    public boolean colgramHasPendingPostButtons() {\n"
            "        return ColgramPostButtonsBridge.hasPendingButtons(currentAccount, dialog_id);\n"
            "    }\n\n"
            "    public String colgramGetPendingPostButtonsBadge() {\n"
            "        return ColgramPostButtonsBridge.getDraftBadge(currentAccount, dialog_id);\n"
            "    }\n\n"
            "    public void colgramOpenPostButtonsSheet(String initialMediaPath) {\n"
            "        if (!colgramCanShowPostButtons()) {\n"
            "            return;\n"
            "        }\n"
            "        ColgramPostButtonsSheet.showForComposer(this, initialMediaPath);\n"
            "    }\n\n"
            "    public boolean colgramSendTextWithPendingButtons(CharSequence text, boolean notify, int scheduleDate, Runnable onBadgeRefresh) {\n"
            "        return ColgramPostButtonsBridge.sendComposerTextWithPendingButtons(\n"
            "                this, text, notify, scheduleDate, onBadgeRefresh);\n"
            "    }\n\n"
            "    public void colgramRestoreDraftTextIfEmpty(CharSequence text) {\n"
            "        if (text == null || chatActivityEnterView == null || chatActivityEnterView.getEditField() == null) {\n"
            "            return;\n"
            "        }\n"
            "        CharSequence cur = chatActivityEnterView.getEditField().getText();\n"
            "        if (TextUtils.isEmpty(cur)) {\n"
            "            chatActivityEnterView.setFieldText(text);\n"
            "        }\n"
            "        chatActivityEnterView.colgramUpdatePostButtonsBadge();\n"
            "    }\n\n"
            "    public void colgramLaunchPostMediaPicker(String mimeType) {\n"
            "        try {\n"
            "            Intent intent = new Intent(Intent.ACTION_GET_CONTENT);\n"
            "            intent.setType(TextUtils.isEmpty(mimeType) ? \"*/*\" : mimeType);\n"
            "            intent.addCategory(Intent.CATEGORY_OPENABLE);\n"
            "            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);\n"
            "            startActivityForResult(\n"
            "                    Intent.createChooser(intent, ColgramPostButtonsBridge.isRuLocale() ? \"Выбрать медиа\" : \"Pick Media\"),\n"
            "                    COLGRAM_REQ_PICK_POST_MEDIA);\n"
            "        } catch (Throwable e) {\n"
            "            FileLog.e(e);\n"
            "        }\n"
            "    }\n\n"
            "    private boolean colgramIsMessageSelected(MessageObject obj) {"
        ),
        "ChatActivity.java post buttons bridge helpers",
        eol_patch_fn,
        marker="// colgram-post-buttons-chat-helpers",
    )


def apply(repo_path: str, patch_file_fn, eol_patch_fn) -> None:
    _patch_send_messages_helper(repo_path, eol_patch_fn)
    _patch_chat_activity_enter_view(repo_path, eol_patch_fn)
    _patch_chat_activity(repo_path, eol_patch_fn)
