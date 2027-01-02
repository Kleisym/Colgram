# -*- coding: utf-8 -*-
"""
Colgram Workstream C Modular Patcher — Multi-Row Colored Inline Post Buttons.

Contract E entrypoint:
    apply(repo_path: str, patch_file_fn, eol_patch_fn) -> None

Strictly 2-pass idempotent, CRLF/LF-preserving, and isolated to ONLY:
  1. TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java
  2. TMessagesProj/src/main/java/org/telegram/ui/Components/ChatActivityEnterView.java
  3. TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java
  4. TMessagesProj/src/main/java/org/telegram/ui/Components/glass/GlassTabView.java
  5. TMessagesProj/src/main/java/org/telegram/ui/Components/ChatAttachAlert.java (scoped num==17 tab ONLY)

ZERO edits to Koliti files or ChatAttachAlert onDestroy/dismissInternal/colgramImportHud/PhotoLayout.
"""

import os


def _eol_replace(path: str, old: str, new: str, label: str, eol_patch_fn, marker: str = "") -> None:
    if os.path.isfile(path):
        with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
            norm = fh.read().replace("\r\n", "\n")
        if (marker and marker in norm) or new in norm:
            return
    eol_patch_fn(path, old, new, label)


def _strip_if_present(path: str, old: str, new: str, label: str, eol_patch_fn) -> None:
    if not os.path.isfile(path):
        return
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        norm = fh.read().replace("\r\n", "\n")
    if old not in norm:
        return
    eol_patch_fn(path, old, new, label)


def _upgrade_any(
    path: str,
    clean_old: str,
    upgrade_variants,
    new: str,
    label: str,
    eol_patch_fn,
    marker: str,
) -> None:
    if os.path.isfile(path):
        with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
            norm = fh.read().replace("\r\n", "\n")
        if new in norm:
            return
        if marker and marker in norm:
            for variant in upgrade_variants:
                if variant in norm:
                    eol_patch_fn(path, variant, new, f"{label} (upgrade)")
                    return
            raise RuntimeError(f"{label}: marker {marker!r} present but no known upgrade variant matched")
        if clean_old in norm:
            eol_patch_fn(path, clean_old, new, label)
            return
    eol_patch_fn(path, clean_old, new, label)


def _upgrade_or_replace(
    path: str,
    clean_old: str,
    cg13_old: str,
    new: str,
    label: str,
    eol_patch_fn,
    marker: str,
) -> None:
    _upgrade_any(path, clean_old, (cg13_old,), new, label, eol_patch_fn, marker)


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

    # 1. Draft badge view inside sendButtonContainer (CG28: do NOT call colgramUpdatePostButtonsBadge before slowModeButton init)
    clean_badge_init = (
        "        sendButton.setOnLongClickListener(this::onSendLongClick);\n"
        "        if (AndroidUtilities.isAccessibilityScreenReaderEnabled()) {\n"
        "            sendButtonContainer.setOnLongClickListener(this::onSendLongClick);\n"
        "        }"
    )
    cg17_badge_init = (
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
    )
    cg28_badge_init = (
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
        "        // colgram-post-buttons-badge-deferred"
    )
    _upgrade_any(
        enter,
        clean_badge_init,
        (cg17_badge_init,),
        cg28_badge_init,
        "ChatActivityEnterView.java post buttons draft badge init",
        eol_patch_fn,
        marker="// colgram-post-buttons-badge-init",
    )

    # 1b. Live colored draft buttons bar container directly above topView
    _eol_replace(
        enter,
        (
            "        textFieldContainer.setClipChildren(false);\n"
            "        textFieldContainer.setClipToPadding(false);\n"
            "        textFieldContainer.setPadding(0, dp(1), 0, 0);\n"
            "        addView(textFieldContainer, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT | Gravity.BOTTOM, 0, 1, 0, 0));"
        ),
        (
            "        textFieldContainer.setClipChildren(false);\n"
            "        textFieldContainer.setClipToPadding(false);\n"
            "        textFieldContainer.setPadding(0, dp(1), 0, 0);\n"
            "        addView(textFieldContainer, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT | Gravity.BOTTOM, 0, 1, 0, 0));\n"
            "        // colgram-post-buttons-draft-bar-init\n"
            "        colgramDraftButtonsBar = new android.widget.FrameLayout(context);\n"
            "        colgramDraftButtonsBar.setVisibility(GONE);\n"
            "        addView(colgramDraftButtonsBar, 0, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 40, Gravity.TOP | Gravity.LEFT));"
        ),
        "ChatActivityEnterView.java live draft buttons bar container init",
        eol_patch_fn,
        marker="// colgram-post-buttons-draft-bar-init",
    )

    # 1c. Strip legacy cluttered colgramPostButtonsButton from attachLayout (moved to Paperclip Attach tab)
    _strip_if_present(
        enter,
        (
            "                        notifyButton.setContentDescription(silent ? getString(\"AccDescrChanSilentOn\", R.string.AccDescrChanSilentOn) : getString(\"AccDescrChanSilentOff\", R.string.AccDescrChanSilentOff));\n"
            "                        updateFieldHint(true);\n"
            "                    }\n"
            "                });\n"
            "            }\n\n"
            "            // colgram-post-buttons-composer-button\n"
            "            colgramPostButtonsButton = new ImageView(context);\n"
            "            colgramPostButtonsButton.setScaleType(ImageView.ScaleType.CENTER);\n"
            "            colgramPostButtonsButton.setImageResource(R.drawable.msg_mini_customize);\n"
            "            colgramPostButtonsButton.setColorFilter(new PorterDuffColorFilter(getThemedColor(Theme.key_chat_messagePanelIcons), PorterDuff.Mode.MULTIPLY));\n"
            "            colgramPostButtonsButton.setBackground(Theme.createSelectorDrawable(getThemedColor(Theme.key_listSelector), 1));\n"
            "            colgramPostButtonsButton.setContentDescription(\"Post Buttons\");\n"
            "            colgramPostButtonsButton.setVisibility(GONE);\n"
            "            colgramPostButtonsButton.setOnClickListener(v -> {\n"
            "                if (parentFragment != null) {\n"
            "                    parentFragment.colgramOpenPostButtonsSheet(null);\n"
            "                }\n"
            "            });\n"
            "            attachLayout.addView(colgramPostButtonsButton, 0, LayoutHelper.createLinear(DEFAULT_HEIGHT, DEFAULT_HEIGHT));\n\n"
            "            attachButton = new ImageView(context) {"
        ),
        (
            "                        notifyButton.setContentDescription(silent ? getString(\"AccDescrChanSilentOn\", R.string.AccDescrChanSilentOn) : getString(\"AccDescrChanSilentOff\", R.string.AccDescrChanSilentOff));\n"
            "                        updateFieldHint(true);\n"
            "                    }\n"
            "                });\n"
            "            }\n\n"
            "            attachButton = new ImageView(context) {"
        ),
        "ChatActivityEnterView.java strip cluttered composer icon from attachLayout",
        eol_patch_fn,
    )

    # 2. Legacy send long-press popup menu item (!isStories) + dynamic refresh before measure
    _enter_popup_norm = ""
    if os.path.isfile(enter):
        with open(enter, "r", encoding="utf-8", errors="ignore", newline="") as fh:
            _enter_popup_norm = fh.read().replace("\r\n", "\n")
    _popup_134_anchor = (
        "                    sendPopupLayout.addView(sendWithoutSoundButton, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, DEFAULT_HEIGHT));\n"
        "                }\n"
        "                sendPopupWindow = new ActionBarPopupWindow(sendPopupLayout, LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT) {"
    )
    _popup_134_new = (
        "                    sendPopupLayout.addView(sendWithoutSoundButton, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, DEFAULT_HEIGHT));\n"
        "                }\n"
        "                // colgram-post-buttons-legacy-send-menu\n"
        "                if (!isStories) {\n"
        "                    colgramSendPopupButtonsItem = new ActionBarMenuSubItem(getContext(), false, true, resourcesProvider);\n"
        "                    colgramSendPopupButtonsItem.setTextAndIcon(\"Кнопки поста\", R.drawable.msg_mini_customize);\n"
        "                    colgramSendPopupButtonsItem.setMinimumWidth(dp(196));\n"
        "                    colgramSendPopupButtonsItem.setOnClickListener(v -> {\n"
        "                        if (sendPopupWindow != null && sendPopupWindow.isShowing()) {\n"
        "                            sendPopupWindow.dismiss();\n"
        "                        }\n"
        "                        if (parentFragment != null) {\n"
        "                            parentFragment.colgramOpenPostButtonsSheet(null);\n"
        "                        }\n"
        "                    });\n"
        "                    sendPopupLayout.addView(colgramSendPopupButtonsItem, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, DEFAULT_HEIGHT));\n"
        "                }\n"
        "                sendPopupWindow = new ActionBarPopupWindow(sendPopupLayout, LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT) {"
    )
    if "// colgram-post-buttons-legacy-send-menu" in _enter_popup_norm:
        pass
    elif _popup_134_anchor in _enter_popup_norm:
        _eol_replace(
            enter,
            _popup_134_anchor,
            _popup_134_new,
            "ChatActivityEnterView.java legacy send popup post buttons entry",
            eol_patch_fn,
            marker="// colgram-post-buttons-legacy-send-menu",
        )
    else:
        _upgrade_or_replace(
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
            (
                "                    sendPopupLayout.addView(sendWithoutSoundButton, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, DEFAULT_HEIGHT));\n"
                "                }\n"
                "                // colgram-post-buttons-legacy-send-menu\n"
                "                if (!isStories) {\n"
                "                    colgramSendPopupButtonsItem = new ActionBarMenuSubItem(getContext(), false, true, resourcesProvider);\n"
                "                    colgramSendPopupButtonsItem.setTextAndIcon(\"Кнопки поста\", R.drawable.msg_mini_customize);\n"
                "                    colgramSendPopupButtonsItem.setMinimumWidth(dp(196));\n"
                "                    colgramSendPopupButtonsItem.setOnClickListener(v -> {\n"
                "                        if (sendPopupWindow != null && sendPopupWindow.isShowing()) {\n"
                "                            sendPopupWindow.dismiss();\n"
                "                        }\n"
                "                        if (parentFragment != null) {\n"
                "                            parentFragment.colgramOpenPostButtonsSheet(null);\n"
                "                        }\n"
                "                    });\n"
                "                    sendPopupLayout.addView(colgramSendPopupButtonsItem, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, DEFAULT_HEIGHT));\n"
                "                }\n"
                "                sendPopupLayout.setupRadialSelectors(getThemedColor(Theme.key_dialogButtonSelector));"
            ),
            "ChatActivityEnterView.java legacy send popup post buttons entry",
            eol_patch_fn,
            marker="// colgram-post-buttons-legacy-send-menu",
        )

    _refresh_134_anchor = (
        "                } else {\n"
        "                    sendWhenOnlineButton.setVisibility(GONE);\n"
        "                }\n"
        "            }\n"
        "            sendPopupLayout.setupRadialSelectors(getThemedColor(Theme.key_dialogButtonSelector));\n"
        "            sendPopupLayout.measure(MeasureSpec.makeMeasureSpec(dp(1000), MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(dp(1000), MeasureSpec.AT_MOST));"
    )
    _refresh_134_new = (
        "                } else {\n"
        "                    sendWhenOnlineButton.setVisibility(GONE);\n"
        "                }\n"
        "            }\n"
        "            // colgram-post-buttons-legacy-send-refresh\n"
        "            if (colgramSendPopupButtonsItem != null) {\n"
        "                boolean colgramCanShowMenu = !isStories && parentFragment != null && parentFragment.colgramCanShowPostButtons();\n"
        "                colgramSendPopupButtonsItem.setVisibility(colgramCanShowMenu ? VISIBLE : GONE);\n"
        "                if (colgramCanShowMenu) {\n"
        "                    String colgramMenuBadge = parentFragment.colgramGetPendingPostButtonsBadge();\n"
        "                    colgramSendPopupButtonsItem.setText(TextUtils.isEmpty(colgramMenuBadge) ? \"Кнопки поста\" : (\"Кнопки поста (\" + colgramMenuBadge + \")\"));\n"
        "                }\n"
        "            }\n"
        "            sendPopupLayout.setupRadialSelectors(getThemedColor(Theme.key_dialogButtonSelector));\n"
        "            sendPopupLayout.measure(MeasureSpec.makeMeasureSpec(dp(1000), MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(dp(1000), MeasureSpec.AT_MOST));"
    )
    if "// colgram-post-buttons-legacy-send-refresh" in _enter_popup_norm:
        pass
    elif _refresh_134_anchor in _enter_popup_norm:
        _eol_replace(
            enter,
            _refresh_134_anchor,
            _refresh_134_new,
            "ChatActivityEnterView.java dynamic refresh of legacy send popup post buttons item",
            eol_patch_fn,
            marker="// colgram-post-buttons-legacy-send-refresh",
        )
    else:
        _eol_replace(
            enter,
            (
                "                } else {\n"
                "                    sendWhenOnlineButton.setVisibility(GONE);\n"
                "                }\n"
                "            }\n"
                "            sendPopupLayout.measure(MeasureSpec.makeMeasureSpec(dp(1000), MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(dp(1000), MeasureSpec.AT_MOST));"
            ),
            (
                "                } else {\n"
                "                    sendWhenOnlineButton.setVisibility(GONE);\n"
                "                }\n"
                "            }\n"
                "            // colgram-post-buttons-legacy-send-refresh\n"
                "            if (colgramSendPopupButtonsItem != null) {\n"
                "                boolean colgramCanShowMenu = !isStories && parentFragment != null && parentFragment.colgramCanShowPostButtons();\n"
                "                colgramSendPopupButtonsItem.setVisibility(colgramCanShowMenu ? VISIBLE : GONE);\n"
                "                if (colgramCanShowMenu) {\n"
                "                    String colgramMenuBadge = parentFragment.colgramGetPendingPostButtonsBadge();\n"
                "                    colgramSendPopupButtonsItem.setText(TextUtils.isEmpty(colgramMenuBadge) ? \"Кнопки поста\" : (\"Кнопки поста (\" + colgramMenuBadge + \")\"));\n"
                "                }\n"
                "            }\n"
                "            sendPopupLayout.measure(MeasureSpec.makeMeasureSpec(dp(1000), MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(dp(1000), MeasureSpec.AT_MOST));"
            ),
            "ChatActivityEnterView.java dynamic refresh of legacy send popup post buttons item",
            eol_patch_fn,
            marker="// colgram-post-buttons-legacy-send-refresh",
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

    # 3b. Draw/clipping + backgroundTop integration for colgramDraftButtonsBar (CG28: null-safe LayoutParams)
    clean_draw_bar = (
        "    public int getBackgroundTop() {\n"
        "        int t = getTop();\n"
        "        if (topView != null && topView.getVisibility() == View.VISIBLE) {\n"
        "            t += topView.getLayoutParams().height;\n"
        "        }\n"
        "        return t;\n"
        "    }\n\n"
        "    @Override\n"
        "    protected boolean drawChild(Canvas canvas, View child, long drawingTime) {\n"
        "        boolean clip = child == topView || child == textFieldContainer;\n"
        "        if (clip) {\n"
        "            final float separatorY = getMeasuredHeight() - animatorInputFieldHeight.getFactor();\n"
        "            canvas.save();\n"
        "            if (child == textFieldContainer) {\n"
        "                canvas.clipRect(0, separatorY, getMeasuredWidth(), getMeasuredHeight());\n"
        "            }\n"
        "            if (child == topView) {\n"
        "                canvas.clipRect(0, 0, getMeasuredWidth(), separatorY);\n"
        "            }\n"
        "        }"
    )
    cg17_draw_bar = (
        "    // colgram-post-buttons-draw-bar\n"
        "    public int getBackgroundTop() {\n"
        "        int t = getTop();\n"
        "        if (topView != null && topView.getVisibility() == View.VISIBLE) {\n"
        "            t += topView.getLayoutParams().height;\n"
        "        }\n"
        "        if (colgramDraftButtonsBar != null && colgramDraftButtonsBar.getVisibility() == View.VISIBLE) {\n"
        "            t += colgramDraftButtonsBar.getLayoutParams().height;\n"
        "        }\n"
        "        return t;\n"
        "    }\n\n"
        "    @Override\n"
        "    protected boolean drawChild(Canvas canvas, View child, long drawingTime) {\n"
        "        boolean clip = child == topView || child == textFieldContainer || child == colgramDraftButtonsBar;\n"
        "        if (clip) {\n"
        "            final float separatorY = getMeasuredHeight() - animatorInputFieldHeight.getFactor();\n"
        "            canvas.save();\n"
        "            if (child == textFieldContainer) {\n"
        "                canvas.clipRect(0, separatorY, getMeasuredWidth(), getMeasuredHeight());\n"
        "            }\n"
        "            if (child == topView || child == colgramDraftButtonsBar) {\n"
        "                canvas.clipRect(0, 0, getMeasuredWidth(), separatorY);\n"
        "            }\n"
        "        }"
    )
    cg28_draw_bar = (
        "    // colgram-post-buttons-draw-bar\n"
        "    public int getBackgroundTop() {\n"
        "        int t = getTop();\n"
        "        if (topView != null && topView.getVisibility() == View.VISIBLE && topView.getLayoutParams() != null) {\n"
        "            t += topView.getLayoutParams().height;\n"
        "        }\n"
        "        if (colgramDraftButtonsBar != null && colgramDraftButtonsBar.getVisibility() == View.VISIBLE && colgramDraftButtonsBar.getLayoutParams() != null) {\n"
        "            t += colgramDraftButtonsBar.getLayoutParams().height;\n"
        "        }\n"
        "        return t;\n"
        "    }\n\n"
        "    @Override\n"
        "    protected boolean drawChild(Canvas canvas, View child, long drawingTime) {\n"
        "        boolean clip = child == topView || child == textFieldContainer || child == colgramDraftButtonsBar;\n"
        "        if (clip) {\n"
        "            final float separatorY = getMeasuredHeight() - animatorInputFieldHeight.getFactor();\n"
        "            canvas.save();\n"
        "            if (child == textFieldContainer) {\n"
        "                canvas.clipRect(0, separatorY, getMeasuredWidth(), getMeasuredHeight());\n"
        "            }\n"
        "            if (child == topView || child == colgramDraftButtonsBar) {\n"
        "                canvas.clipRect(0, 0, getMeasuredWidth(), separatorY);\n"
        "            }\n"
        "        }"
    )
    _enter_norm_pb = open(enter, "r", encoding="utf-8", errors="ignore").read().replace("\r\n", "\n") if os.path.isfile(enter) else ""
    _vm_trash_block = (
        "        if (child == textFieldContainer && vmTrashOnly && vmMorphActive) {\n"
        "            // the trash's dust: the preview field stands in for the composer until the grains are in, then\n"
        "            // the composer's own row fades in under it as it goes\n"
        "            final float k = Math.max(vmComeBackK(), vmTrashRowK());\n"
        "            if (emojiButton != null) emojiButton.setAlpha(vmComeBackK()); // (the bin is in its place until it goes)\n"
        "            if (k < 1f) invalidate();\n"
        "            if (k <= 0.001f) return false;\n"
        "            final int sc = canvas.saveLayerAlpha(0, 0, getWidth(), getHeight(), (int) (255 * k));\n"
        "            canvas.translate(0, dp(6) * (1f - k));\n"
        "            final boolean r = super.drawChild(canvas, child, drawingTime);\n"
        "            canvas.restoreToCount(sc);\n"
        "            return r;\n"
        "        }\n"
    )
    if "if (child == textFieldContainer && vmTrashOnly && vmMorphActive)" in _enter_norm_pb:
        clean_draw_bar = clean_draw_bar.replace(
            "        boolean clip = child == topView || child == textFieldContainer;",
            _vm_trash_block + "        boolean clip = child == topView || child == textFieldContainer;",
            1,
        )
        cg28_draw_bar = cg28_draw_bar.replace(
            "        boolean clip = child == topView || child == textFieldContainer || child == colgramDraftButtonsBar;",
            _vm_trash_block + "        boolean clip = child == topView || child == textFieldContainer || child == colgramDraftButtonsBar;",
            1,
        )
    _upgrade_any(
        enter,
        clean_draw_bar,
        (cg17_draw_bar,),
        cg28_draw_bar,
        "ChatActivityEnterView.java getBackgroundTop and drawChild for draft buttons bar",
        eol_patch_fn,
        marker="// colgram-post-buttons-draw-bar",
    )

    # 3c. resizeForTopView height accounting for colgramDraftButtonsBar (CG28: null-safe topView & LayoutParams)
    clean_resize_bar = (
        "    private boolean resizeForTopViewLastShow;\n"
        "    private void resizeForTopView(boolean show) {\n"
        "        if (resizeForTopViewLastShow == show) {\n"
        "            return;\n"
        "        }\n\n"
        "        LayoutParams layoutParams = (LayoutParams) textFieldContainer.getLayoutParams();\n"
        "        layoutParams.topMargin = (show ? topView.getLayoutParams().height : 0);\n"
        "        layoutParams.topMargin += dp(9); // for prevent clipping\n"
        "        textFieldContainer.setLayoutParams(layoutParams);\n\n"
        "        resizeForTopViewLastShow = show;\n"
        "        setMinimumHeight(dp(44) + (show ? topView.getLayoutParams().height : 0));"
    )
    cg17_resize_bar = (
        "    // colgram-post-buttons-resize-bar\n"
        "    private boolean resizeForTopViewLastShow;\n"
        "    private void resizeForTopView(boolean show) {\n"
        "        boolean colgramShowDraft = colgramDraftButtonsBar != null && colgramDraftButtonsBar.getVisibility() == VISIBLE;\n"
        "        if (resizeForTopViewLastShow == show && colgramLastDraftBarShow == colgramShowDraft) {\n"
        "            return;\n"
        "        }\n\n"
        "        int colgramDraftH = colgramShowDraft ? colgramDraftButtonsBar.getLayoutParams().height : 0;\n"
        "        LayoutParams layoutParams = (LayoutParams) textFieldContainer.getLayoutParams();\n"
        "        layoutParams.topMargin = (show ? topView.getLayoutParams().height : 0) + colgramDraftH;\n"
        "        layoutParams.topMargin += dp(9); // for prevent clipping\n"
        "        textFieldContainer.setLayoutParams(layoutParams);\n\n"
        "        resizeForTopViewLastShow = show;\n"
        "        colgramLastDraftBarShow = colgramShowDraft;\n"
        "        setMinimumHeight(dp(44) + (show ? topView.getLayoutParams().height : 0) + colgramDraftH);"
    )
    cg28_resize_bar = (
        "    // colgram-post-buttons-resize-bar\n"
        "    private boolean resizeForTopViewLastShow;\n"
        "    private void resizeForTopView(boolean show) {\n"
        "        boolean colgramShowDraft = colgramDraftButtonsBar != null && colgramDraftButtonsBar.getVisibility() == VISIBLE;\n"
        "        if (resizeForTopViewLastShow == show && colgramLastDraftBarShow == colgramShowDraft) {\n"
        "            return;\n"
        "        }\n\n"
        "        int colgramTopH = (show && topView != null && topView.getLayoutParams() != null) ? topView.getLayoutParams().height : 0;\n"
        "        int colgramDraftH = (colgramShowDraft && colgramDraftButtonsBar.getLayoutParams() != null) ? colgramDraftButtonsBar.getLayoutParams().height : 0;\n"
        "        LayoutParams layoutParams = (LayoutParams) textFieldContainer.getLayoutParams();\n"
        "        layoutParams.topMargin = colgramTopH + colgramDraftH;\n"
        "        layoutParams.topMargin += dp(9); // for prevent clipping\n"
        "        textFieldContainer.setLayoutParams(layoutParams);\n\n"
        "        resizeForTopViewLastShow = show;\n"
        "        colgramLastDraftBarShow = colgramShowDraft;\n"
        "        setMinimumHeight(dp(44) + colgramTopH + colgramDraftH);"
    )
    _upgrade_any(
        enter,
        clean_resize_bar,
        (cg17_resize_bar,),
        cg28_resize_bar,
        "ChatActivityEnterView.java resizeForTopView height accounting for draft buttons bar",
        eol_patch_fn,
        marker="// colgram-post-buttons-resize-bar",
    )

    # 3d. Sync post buttons visibility on checkChannelRights
    _eol_replace(
        enter,
        (
            "    public void checkChannelRights() {\n"
            "        if (parentFragment == null) {\n"
            "            return;\n"
            "        }\n"
            "        updateRecordButton(parentFragment.getCurrentChat(), parentFragment.getCurrentUserInfo());\n"
            "    }"
        ),
        (
            "    public void checkChannelRights() {\n"
            "        if (parentFragment == null) {\n"
            "            return;\n"
            "        }\n"
            "        updateRecordButton(parentFragment.getCurrentChat(), parentFragment.getCurrentUserInfo());\n"
            "        // colgram-post-buttons-channel-rights\n"
            "        colgramUpdatePostButtonsBadge();\n"
            "    }"
        ),
        "ChatActivityEnterView.java refresh post buttons visibility on checkChannelRights",
        eol_patch_fn,
        marker="// colgram-post-buttons-channel-rights",
    )

    # 4. Sync badge on setDialogId (CG28: run AFTER currentAccount/accountInstance switch)
    set_dialog_switch_block = (
        "        if (currentAccount != account) {\n"
        "            notificationsLocker.unlock();\n"
        "            NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.recordStarted);\n"
        "            NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.recordPaused);\n"
        "            NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.recordResumed);\n"
        "            NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.recordStartError);\n"
        "            NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.recordStopped);\n"
        "            NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.recordProgressChanged);\n"
        "            NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.closeChats);\n"
        "            NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.audioDidSent);\n"
        "            NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.audioRouteChanged);\n"
        "            NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.messagePlayingProgressDidChanged);\n"
        "            NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.featuredStickersDidLoad);\n"
        "            NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.messageReceivedByServer2);\n"
        "            NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.sendingMessagesChanged);\n"
        "            currentAccount = account;\n"
        "            accountInstance = AccountInstance.getInstance(currentAccount);\n"
        "            NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.recordStarted);\n"
        "            NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.recordPaused);\n"
        "            NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.recordResumed);\n"
        "            NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.recordStartError);\n"
        "            NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.recordStopped);\n"
        "            NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.recordProgressChanged);\n"
        "            NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.closeChats);\n"
        "            NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.audioDidSent);\n"
        "            NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.audioRouteChanged);\n"
        "            NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.messagePlayingProgressDidChanged);\n"
        "            NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.featuredStickersDidLoad);\n"
        "            NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.messageReceivedByServer2);\n"
        "            NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.sendingMessagesChanged);\n"
        "        }"
    )
    clean_set_dialog = (
        "    public void setDialogId(long id, int account) {\n"
        "        dialog_id = id;\n"
        + set_dialog_switch_block
    )
    cg17_set_dialog = (
        "    public void setDialogId(long id, int account) {\n"
        "        dialog_id = id;\n"
        "        // colgram-post-buttons-set-dialog\n"
        "        colgramUpdatePostButtonsBadge();\n"
        + set_dialog_switch_block
    )
    cg28_set_dialog = (
        "    public void setDialogId(long id, int account) {\n"
        "        dialog_id = id;\n"
        + set_dialog_switch_block + "\n"
        "        // colgram-post-buttons-set-dialog\n"
        "        colgramUpdatePostButtonsBadge();"
    )
    if os.path.isfile(enter):
        with open(enter, "r", encoding="utf-8", errors="ignore", newline="") as fh:
            enter_raw = fh.read()
        enter_norm = enter_raw.replace("\r\n", "\n")
    else:
        enter_raw = ""
        enter_norm = ""
    if cg28_set_dialog in enter_norm:
        pass
    elif cg17_set_dialog in enter_norm or clean_set_dialog in enter_norm:
        _upgrade_any(
            enter,
            clean_set_dialog,
            (cg17_set_dialog,),
            cg28_set_dialog,
            "ChatActivityEnterView.java sync badge in setDialogId",
            eol_patch_fn,
            marker="// colgram-post-buttons-set-dialog",
        )
    else:
        # TG 13.4.6+: observer list inside setDialogId changed (updateAiAlways + addWeakObserver).
        # Always place the badge refresh AFTER the currentAccount/accountInstance switch block.
        sd_sig = "    public void setDialogId(long id, int account) {"
        sd_start = enter_norm.find(sd_sig)
        sd_end = enter_norm.find("\n        sendPlainEnabled = true;", sd_start) if sd_start >= 0 else -1
        if sd_start >= 0 and sd_end > sd_start:
            sd_body = enter_norm[sd_start:sd_end]
            acct_pos = sd_body.find("currentAccount = account;")
            marker_str = "        // colgram-post-buttons-set-dialog\n        colgramUpdatePostButtonsBadge();"
            marker_pos = sd_body.find("// colgram-post-buttons-set-dialog")
            if acct_pos >= 0 and marker_pos > acct_pos:
                pass
            elif acct_pos >= 0:
                cleaned_body = sd_body.replace("\n" + marker_str, "")
                # Insert right after the closing `}` of `if (currentAccount != account) { ... }`
                if cleaned_body.rstrip().endswith("}"):
                    updated_body = cleaned_body.rstrip() + "\n        // colgram-post-buttons-set-dialog\n        colgramUpdatePostButtonsBadge();\n"
                    new_norm = enter_norm[:sd_start] + updated_body + enter_norm[sd_end:]
                    eol = "\r\n" if "\r\n" in enter_raw else "\n"
                    out = new_norm.replace("\n", eol) if eol == "\r\n" else new_norm
                    with open(enter, "w", encoding="utf-8", newline="") as fh:
                        fh.write(out)
                    print(" [+] ChatActivityEnterView.java sync badge in setDialogId (post-switch)")
                else:
                    raise RuntimeError("post_buttons_patches: unexpected setDialogId block end before sendPlainEnabled")
            else:
                raise RuntimeError("post_buttons_patches: missing currentAccount = account; in setDialogId")
        else:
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

    # 4b. Defer clearing messageEditText on normal Send until async Mode B / staged-media dispatch succeeds
    _agent_hide_block = (
        "                if (isAgentModelBarShown() && messageEditText != null && keyboardVisible) {\n"
        "                    // [AGENT-MODEL] the agent's answer is read next, not typed after: the keyboard goes once the message has\n"
        "                    // flown into its bubble (the transition measures the field before the chat moves), or without a transition;\n"
        "                    // only an open one: hiding a closed keyboard still cuts the list's scroll to the new message short\n"
        "                    AndroidUtilities.cancelRunOnUIThread(agentHideKeyboardRunnable);\n"
        "                    AndroidUtilities.runOnUIThread(agentHideKeyboardRunnable, 1000);\n"
        "                    agentHideKeyboardAfterSend = true;\n"
        "                }\n"
        if "isAgentModelBarShown() && messageEditText != null && keyboardVisible" in _enter_norm_pb
        else ""
    )
    _eol_replace(
        enter,
        (
            "            if (processSendingText(message, notify, scheduleDate, scheduleRepeatPeriod, payStars)) {\n"
            + _agent_hide_block
            + "                if (delegate.hasForwardingMessages() || (scheduleDate != 0 && !isInScheduleMode()) || isInScheduleMode()) {\n"
            "                    if (messageEditText != null) {\n"
            "                        messageEditText.setText(\"\");\n"
            "                    }\n"
            "                    if (delegate != null) {\n"
            "                        delegate.onMessageSend(message, notify, scheduleDate, scheduleRepeatPeriod, payStars);\n"
            "                    }\n"
            "                } else {\n"
            "                    messageTransitionIsRunning = false;\n"
            "                    AndroidUtilities.runOnUIThread(moveToSendStateRunnable = () -> {\n"
            "                        moveToSendStateRunnable = null;\n"
            "                        hideTopView(true);\n"
            "                        if (messageEditText != null) {\n"
            "                            messageEditText.setText(\"\");\n"
            "                        }\n"
            "                        if (delegate != null) {\n"
            "                            delegate.onMessageSend(message, notify, scheduleDate, scheduleRepeatPeriod, payStars);\n"
            "                        }\n"
            "                    }, 200);\n"
            "                }"
        ),
        (
            "            // colgram-post-buttons-defer-clear\n"
            "            colgramDeferClearOnExternalSend = false;\n"
            "            if (processSendingText(message, notify, scheduleDate, scheduleRepeatPeriod, payStars)) {\n"
            "                boolean colgramDeferClear = colgramDeferClearOnExternalSend;\n"
            "                colgramDeferClearOnExternalSend = false;\n"
            + _agent_hide_block
            + "                if (colgramDeferClear) {\n"
            "                    if (delegate != null) {\n"
            "                        delegate.onMessageSend(message, notify, scheduleDate, scheduleRepeatPeriod, payStars);\n"
            "                    }\n"
            "                } else if (delegate.hasForwardingMessages() || (scheduleDate != 0 && !isInScheduleMode()) || isInScheduleMode()) {\n"
            "                    if (messageEditText != null) {\n"
            "                        messageEditText.setText(\"\");\n"
            "                    }\n"
            "                    if (delegate != null) {\n"
            "                        delegate.onMessageSend(message, notify, scheduleDate, scheduleRepeatPeriod, payStars);\n"
            "                    }\n"
            "                } else {\n"
            "                    messageTransitionIsRunning = false;\n"
            "                    AndroidUtilities.runOnUIThread(moveToSendStateRunnable = () -> {\n"
            "                        moveToSendStateRunnable = null;\n"
            "                        hideTopView(true);\n"
            "                        if (messageEditText != null) {\n"
            "                            messageEditText.setText(\"\");\n"
            "                        }\n"
            "                        if (delegate != null) {\n"
            "                            delegate.onMessageSend(message, notify, scheduleDate, scheduleRepeatPeriod, payStars);\n"
            "                        }\n"
            "                    }, 200);\n"
            "                }"
        ),
        "ChatActivityEnterView.java defer composer clear on async Mode B send",
        eol_patch_fn,
        marker="// colgram-post-buttons-defer-clear",
    )

    # 5. Mode B dispatch handoff + empty-text staged-media send in processSendingText
    _upgrade_any(
        enter,
        (
            "        int maxLength = accountInstance.getMessagesController().getMaxMessageLength();\n"
            "        if (text.length() != 0) {"
        ),
        (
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
            (
                "        int maxLength = accountInstance.getMessagesController().getMaxMessageLength();\n"
                "        // colgram-post-buttons-mode-b-handoff\n"
                "        if (parentFragment != null && parentFragment.colgramHasPendingPostButtons()\n"
                "                && (text.length() != 0 || parentFragment.colgramHasPendingStagedMedia())) {\n"
                "            if (!org.telegram.ui.ColgramPostButtonsBridge.isBotAccount(currentAccount)) {\n"
                "                if (parentFragment.colgramSendTextWithPendingButtons(text, notify, (scheduleDate != 0 || isInScheduleMode()) ? Math.max(1, scheduleDate) : 0, this::colgramUpdatePostButtonsBadge)) {\n"
                "                    colgramDeferClearOnExternalSend = true;\n"
                "                    if (delegate != null && parentFragment != null && (scheduleDate != 0) == parentFragment.isInScheduleMode()) {\n"
                "                        delegate.prepareMessageSending();\n"
                "                    }\n"
                "                    return true;\n"
                "                }\n"
                "                return false;\n"
                "            } else if (text.length() == 0 && parentFragment.colgramHasPendingStagedMedia()) {\n"
                "                if (org.telegram.ui.ColgramPostButtonsBridge.sendStagedBotMediaFromDraft(parentFragment, text, notify)) {\n"
                "                    colgramDeferClearOnExternalSend = true;\n"
                "                    if (delegate != null && parentFragment != null && (scheduleDate != 0) == parentFragment.isInScheduleMode()) {\n"
                "                        delegate.prepareMessageSending();\n"
                "                    }\n"
                "                    return true;\n"
                "                }\n"
                "                return false;\n"
                "            }\n"
                "        }\n"
                "        if (text.length() != 0) {"
            ),
        ),
        (
            "        int maxLength = accountInstance.getMessagesController().getMaxMessageLength();\n"
            "        // colgram-post-buttons-mode-b-handoff\n"
            "        if (parentFragment != null && parentFragment.colgramHasPendingPostButtons()\n"
            "                && (text.length() != 0 || parentFragment.colgramHasPendingStagedMedia())) {\n"
            "            if (!org.telegram.ui.ColgramPostButtonsBridge.isBotAccount(currentAccount)) {\n"
            "                boolean colgramWasSending = org.telegram.ui.ColgramPostButtonsBridge.isSending(currentAccount, dialog_id);\n"
            "                if (parentFragment.colgramSendTextWithPendingButtons(text, notify, (scheduleDate != 0 || isInScheduleMode()) ? Math.max(1, scheduleDate) : 0, this::colgramUpdatePostButtonsBadge)) {\n"
            "                    boolean colgramDispatched = !colgramWasSending && org.telegram.ui.ColgramPostButtonsBridge.isSending(currentAccount, dialog_id);\n"
            "                    if (colgramDispatched) {\n"
            "                        colgramDeferClearOnExternalSend = true;\n"
            "                        if (delegate != null && parentFragment != null && (scheduleDate != 0) == parentFragment.isInScheduleMode()) {\n"
            "                            delegate.prepareMessageSending();\n"
            "                        }\n"
            "                    }\n"
            "                    return colgramDispatched;\n"
            "                }\n"
            "                return false;\n"
            "            } else if (text.length() == 0 && parentFragment.colgramHasPendingStagedMedia()) {\n"
            "                if (org.telegram.ui.ColgramPostButtonsBridge.sendStagedBotMediaFromDraft(parentFragment, text, notify)) {\n"
            "                    colgramDeferClearOnExternalSend = true;\n"
            "                    if (delegate != null && parentFragment != null && (scheduleDate != 0) == parentFragment.isInScheduleMode()) {\n"
            "                        delegate.prepareMessageSending();\n"
            "                    }\n"
            "                    return true;\n"
            "                }\n"
            "                return false;\n"
            "            }\n"
            "        }\n"
            "        if (text.length() != 0) {"
        ),
        "ChatActivityEnterView.java Mode B draft post buttons & staged media handoff",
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

    # 7. Bar/badge fields, colgramUpdatePostButtonsBadge(), and checkSendButton sync (3-baseline: clean, cg13, cg14 -> cg17)
    clean_h7 = (
        "    public void checkSendButton(boolean animated) {\n"
        "        if (editingMessageObject != null || recordingAudioVideo) {"
    )
    cg13_h7 = (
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
    )
    cg14_h7 = (
        "    // colgram-post-buttons-badge-method\n"
        "    private android.widget.TextView colgramPostButtonsBadge;\n"
        "    private android.widget.ImageView colgramPostButtonsButton;\n"
        "    private android.widget.FrameLayout colgramDraftButtonsBar;\n"
        "    private ActionBarMenuSubItem colgramSendPopupButtonsItem;\n"
        "    private boolean colgramDeferClearOnExternalSend;\n"
        "    private boolean colgramLastDraftBarShow;\n"
        "    private boolean colgramLastHasStagedMedia;\n"
        "    private boolean colgramInsideUpdateBadge;\n\n"
        "    public void colgramUpdatePostButtonsBadge() {\n"
        "        if (colgramInsideUpdateBadge) {\n"
        "            return;\n"
        "        }\n"
        "        colgramInsideUpdateBadge = true;\n"
        "        try {\n"
        "            boolean colgramCanShow = !isStories && parentFragment != null && parentFragment.colgramCanShowPostButtons();\n"
        "            boolean colgramHasBtns = colgramCanShow && parentFragment.colgramHasPendingPostButtons();\n"
        "            boolean colgramHasMedia = colgramCanShow && parentFragment.colgramHasPendingStagedMedia();\n"
        "            boolean colgramMediaChanged = colgramHasMedia != colgramLastHasStagedMedia;\n"
        "            colgramLastHasStagedMedia = colgramHasMedia;\n"
        "            boolean colgramBarVisChanged = false;\n"
        "            boolean colgramBtnVisChanged = false;\n"
        "            if (colgramPostButtonsButton != null) {\n"
        "                int targetBtnVis = colgramCanShow ? VISIBLE : GONE;\n"
        "                colgramBtnVisChanged = colgramPostButtonsButton.getVisibility() != targetBtnVis;\n"
        "                colgramPostButtonsButton.setVisibility(targetBtnVis);\n"
        "                colgramPostButtonsButton.setColorFilter(new PorterDuffColorFilter(\n"
        "                        getThemedColor((colgramHasBtns || colgramHasMedia) ? Theme.key_chat_messagePanelSend : Theme.key_chat_messagePanelIcons),\n"
        "                        PorterDuff.Mode.MULTIPLY));\n"
        "            }\n"
        "            if (colgramDraftButtonsBar != null) {\n"
        "                boolean colgramShowBar = colgramHasBtns || colgramHasMedia;\n"
        "                int targetBarVis = colgramShowBar ? VISIBLE : GONE;\n"
        "                colgramBarVisChanged = colgramDraftButtonsBar.getVisibility() != targetBarVis;\n"
        "                colgramDraftButtonsBar.setVisibility(targetBarVis);\n"
        "                if (colgramShowBar) {\n"
        "                    org.telegram.ui.ColgramPostButtonsBridge.bindDraftPreviewBar(parentFragment, colgramDraftButtonsBar);\n"
        "                } else {\n"
        "                    colgramDraftButtonsBar.removeAllViews();\n"
        "                }\n"
        "            }\n"
        "            if (colgramPostButtonsBadge != null) {\n"
        "                String badge = colgramCanShow ? parentFragment.colgramGetPendingPostButtonsBadge() : \"\";\n"
        "                if (TextUtils.isEmpty(badge)) {\n"
        "                    colgramPostButtonsBadge.setVisibility(GONE);\n"
        "                } else {\n"
        "                    int bg = getThemedColor(Theme.key_chat_messagePanelSend);\n"
        "                    int fg = org.colgram.core.ColgramThemePolicy.contrastInkOn(bg);\n"
        "                    android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();\n"
        "                    gd.setColor(bg);\n"
        "                    gd.setCornerRadius(dp(9));\n"
        "                    gd.setStroke(Math.max(1, dp(1f)), getThemedColor(Theme.key_chat_messagePanelBackground));\n"
        "                    colgramPostButtonsBadge.setBackground(gd);\n"
        "                    colgramPostButtonsBadge.setTextColor(fg);\n"
        "                    colgramPostButtonsBadge.setText(badge);\n"
        "                    colgramPostButtonsBadge.setVisibility(VISIBLE);\n"
        "                }\n"
        "            }\n"
        "            if (colgramBtnVisChanged) {\n"
        "                updateFieldRight(lastAttachVisible);\n"
        "            }\n"
        "            if (colgramBarVisChanged || colgramMediaChanged) {\n"
        "                boolean topShown = animatorTopViewVisibility != null && animatorTopViewVisibility.getFloatValue() > 0;\n"
        "                resizeForTopView(topShown);\n"
        "                checkUi_TopViewVisibility();\n"
        "                requestLayout();\n"
        "                invalidate();\n"
        "                checkSendButton(false);\n"
        "            }\n"
        "        } finally {\n"
        "            colgramInsideUpdateBadge = false;\n"
        "        }\n"
        "    }\n\n"
        "    public void checkSendButton(boolean animated) {\n"
        "        if (!colgramInsideUpdateBadge) {\n"
        "            colgramUpdatePostButtonsBadge();\n"
        "        }\n"
        "        if (editingMessageObject != null || recordingAudioVideo) {"
    )
    cg17_h7 = (
        "    // colgram-post-buttons-badge-method\n"
        "    private android.widget.TextView colgramPostButtonsBadge;\n"
        "    private android.widget.FrameLayout colgramDraftButtonsBar;\n"
        "    private ActionBarMenuSubItem colgramSendPopupButtonsItem;\n"
        "    private boolean colgramDeferClearOnExternalSend;\n"
        "    private boolean colgramLastDraftBarShow;\n"
        "    private boolean colgramLastHasStagedMedia;\n"
        "    private boolean colgramInsideUpdateBadge;\n\n"
        "    public void colgramUpdatePostButtonsBadge() {\n"
        "        if (colgramInsideUpdateBadge) {\n"
        "            return;\n"
        "        }\n"
        "        colgramInsideUpdateBadge = true;\n"
        "        try {\n"
        "            boolean colgramCanShow = !isStories && parentFragment != null && parentFragment.colgramCanShowPostButtons();\n"
        "            boolean colgramHasBtns = colgramCanShow && parentFragment.colgramHasPendingPostButtons();\n"
        "            boolean colgramHasMedia = colgramCanShow && parentFragment.colgramHasPendingStagedMedia();\n"
        "            boolean colgramMediaChanged = colgramHasMedia != colgramLastHasStagedMedia;\n"
        "            colgramLastHasStagedMedia = colgramHasMedia;\n"
        "            boolean colgramBarVisChanged = false;\n"
        "            if (colgramDraftButtonsBar != null) {\n"
        "                boolean colgramShowBar = colgramHasBtns || colgramHasMedia;\n"
        "                int targetBarVis = colgramShowBar ? VISIBLE : GONE;\n"
        "                colgramBarVisChanged = colgramDraftButtonsBar.getVisibility() != targetBarVis;\n"
        "                colgramDraftButtonsBar.setVisibility(targetBarVis);\n"
        "                if (colgramShowBar) {\n"
        "                    org.telegram.ui.ColgramPostButtonsBridge.bindDraftPreviewBar(parentFragment, colgramDraftButtonsBar);\n"
        "                } else {\n"
        "                    colgramDraftButtonsBar.removeAllViews();\n"
        "                }\n"
        "            }\n"
        "            if (colgramPostButtonsBadge != null) {\n"
        "                String badge = colgramCanShow ? parentFragment.colgramGetPendingPostButtonsBadge() : \"\";\n"
        "                if (TextUtils.isEmpty(badge)) {\n"
        "                    colgramPostButtonsBadge.setVisibility(GONE);\n"
        "                } else {\n"
        "                    int bg = getThemedColor(Theme.key_chat_messagePanelSend);\n"
        "                    int fg = org.colgram.core.ColgramThemePolicy.contrastInkOn(bg);\n"
        "                    android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();\n"
        "                    gd.setColor(bg);\n"
        "                    gd.setCornerRadius(dp(9));\n"
        "                    gd.setStroke(Math.max(1, dp(1f)), getThemedColor(Theme.key_chat_messagePanelBackground));\n"
        "                    colgramPostButtonsBadge.setBackground(gd);\n"
        "                    colgramPostButtonsBadge.setTextColor(fg);\n"
        "                    colgramPostButtonsBadge.setText(badge);\n"
        "                    colgramPostButtonsBadge.setVisibility(VISIBLE);\n"
        "                }\n"
        "            }\n"
        "            if (colgramBarVisChanged || colgramMediaChanged) {\n"
        "                boolean topShown = animatorTopViewVisibility != null && animatorTopViewVisibility.getFloatValue() > 0;\n"
        "                resizeForTopView(topShown);\n"
        "                checkUi_TopViewVisibility();\n"
        "                requestLayout();\n"
        "                invalidate();\n"
        "                checkSendButton(false);\n"
        "            }\n"
        "        } finally {\n"
        "            colgramInsideUpdateBadge = false;\n"
        "        }\n"
        "    }\n\n"
        "    public void checkSendButton(boolean animated) {\n"
        "        if (!colgramInsideUpdateBadge) {\n"
        "            colgramUpdatePostButtonsBadge();\n"
        "        }\n"
        "        if (editingMessageObject != null || recordingAudioVideo) {"
    )
    cg28_h7 = (
        "    // colgram-post-buttons-badge-method\n"
        "    private android.widget.TextView colgramPostButtonsBadge;\n"
        "    private android.widget.FrameLayout colgramDraftButtonsBar;\n"
        "    private ActionBarMenuSubItem colgramSendPopupButtonsItem;\n"
        "    private boolean colgramDeferClearOnExternalSend;\n"
        "    private boolean colgramLastDraftBarShow;\n"
        "    private boolean colgramLastHasStagedMedia;\n"
        "    private boolean colgramInsideUpdateBadge;\n\n"
        "    public void colgramUpdatePostButtonsBadge() {\n"
        "        if (colgramInsideUpdateBadge) {\n"
        "            return;\n"
        "        }\n"
        "        colgramInsideUpdateBadge = true;\n"
        "        try {\n"
        "            boolean colgramCanShow = !isStories && parentFragment != null && parentFragment.colgramCanShowPostButtons();\n"
        "            boolean colgramHasBtns = colgramCanShow && parentFragment.colgramHasPendingPostButtons();\n"
        "            boolean colgramHasMedia = colgramCanShow && parentFragment.colgramHasPendingStagedMedia();\n"
        "            boolean colgramMediaChanged = colgramHasMedia != colgramLastHasStagedMedia;\n"
        "            colgramLastHasStagedMedia = colgramHasMedia;\n"
        "            boolean colgramBarVisChanged = false;\n"
        "            if (colgramDraftButtonsBar != null) {\n"
        "                boolean colgramShowBar = colgramHasBtns || colgramHasMedia;\n"
        "                int targetBarVis = colgramShowBar ? VISIBLE : GONE;\n"
        "                colgramBarVisChanged = colgramDraftButtonsBar.getVisibility() != targetBarVis;\n"
        "                colgramDraftButtonsBar.setVisibility(targetBarVis);\n"
        "                if (colgramShowBar) {\n"
        "                    org.telegram.ui.ColgramPostButtonsBridge.bindDraftPreviewBar(parentFragment, colgramDraftButtonsBar);\n"
        "                } else {\n"
        "                    colgramDraftButtonsBar.removeAllViews();\n"
        "                }\n"
        "            }\n"
        "            if (colgramPostButtonsBadge != null) {\n"
        "                String badge = colgramCanShow ? parentFragment.colgramGetPendingPostButtonsBadge() : \"\";\n"
        "                if (TextUtils.isEmpty(badge)) {\n"
        "                    colgramPostButtonsBadge.setVisibility(GONE);\n"
        "                } else {\n"
        "                    int bg = getThemedColor(Theme.key_chat_messagePanelSend);\n"
        "                    int fg = org.colgram.core.ColgramThemePolicy.contrastInkOn(bg);\n"
        "                    android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();\n"
        "                    gd.setColor(bg);\n"
        "                    gd.setCornerRadius(dp(9));\n"
        "                    gd.setStroke(Math.max(1, dp(1f)), getThemedColor(Theme.key_chat_messagePanelBackground));\n"
        "                    colgramPostButtonsBadge.setBackground(gd);\n"
        "                    colgramPostButtonsBadge.setTextColor(fg);\n"
        "                    colgramPostButtonsBadge.setText(badge);\n"
        "                    colgramPostButtonsBadge.setVisibility(VISIBLE);\n"
        "                }\n"
        "            }\n"
        "            if (colgramBarVisChanged || colgramMediaChanged) {\n"
        "                boolean topShown = animatorTopViewVisibility != null && animatorTopViewVisibility.getFloatValue() > 0;\n"
        "                resizeForTopView(topShown);\n"
        "                checkUi_TopViewVisibility();\n"
        "                requestLayout();\n"
        "                invalidate();\n"
        "                if (slowModeButton != null && sendButton != null && audioVideoButtonContainer != null && cancelBotButton != null) {\n"
        "                    checkSendButton(false);\n"
        "                }\n"
        "            }\n"
        "        } finally {\n"
        "            colgramInsideUpdateBadge = false;\n"
        "        }\n"
        "    }\n\n"
        "    public void checkSendButton(boolean animated) {\n"
        "        if (!colgramInsideUpdateBadge) {\n"
        "            colgramUpdatePostButtonsBadge();\n"
        "        }\n"
        "        if (editingMessageObject != null || recordingAudioVideo) {"
    )
    _upgrade_any(
        enter,
        clean_h7,
        (cg17_h7, cg14_h7, cg13_h7),
        cg28_h7,
        "ChatActivityEnterView.java draft bar, badge & checkSendButton sync",
        eol_patch_fn,
        marker="// colgram-post-buttons-badge-method",
    )

    # 8. Show Send button even with empty text when staged draft media is pending
    _eol_replace(
        enter,
        "        } else if (message.length() > 0 || forceShowSendButton || richDraftActive || audioToSend != null || videoToSendMessageObject != null || slowModeTimer == Integer.MAX_VALUE && !isSlowModeIgnored() || isLiveComment && getStarsPrice() > 0 || animatorIsBlockedByStreaming.getValue()) {",
        "        } else if (message.length() > 0 || forceShowSendButton || richDraftActive || audioToSend != null || videoToSendMessageObject != null || slowModeTimer == Integer.MAX_VALUE && !isSlowModeIgnored() || isLiveComment && getStarsPrice() > 0 || animatorIsBlockedByStreaming.getValue() || (parentFragment != null && parentFragment.colgramHasPendingStagedMedia())) {",
        "ChatActivityEnterView.java show send button when staged draft media is attached",
        eol_patch_fn,
        marker="animatorIsBlockedByStreaming.getValue() || (parentFragment != null && parentFragment.colgramHasPendingStagedMedia())",
    )

    # 9. Strip legacy width reservation in updateFieldRight back to clean native margins
    _strip_if_present(
        enter,
        (
            "        } else if (attachVisible == 1 || attachVisible == 2/* && layoutParams.rightMargin != dp(2)*/) {\n"
            "            if (botButton != null && botButton.getVisibility() == VISIBLE && scheduledButton != null && scheduledButton.getVisibility() == VISIBLE && attachButton != null && attachButton.getVisibility() == VISIBLE) {\n"
            "                layoutParams.rightMargin = dp(146);\n"
            "            } else if (botButton != null && botButton.getVisibility() == VISIBLE || notifyButton != null && notifyButton.getVisibility() == VISIBLE || scheduledButton != null && scheduledButton.getTag() != null) {\n"
            "                layoutParams.rightMargin = dp(98);\n"
            "            } else {\n"
            "                layoutParams.rightMargin = dp(50);\n"
            "            }\n"
            "            // colgram-post-buttons-field-right\n"
            "            if (colgramPostButtonsButton != null && colgramPostButtonsButton.getVisibility() == VISIBLE) {\n"
            "                layoutParams.rightMargin += dp(44);\n"
            "            }\n"
            "        }"
        ),
        (
            "        } else if (attachVisible == 1 || attachVisible == 2/* && layoutParams.rightMargin != dp(2)*/) {\n"
            "            if (botButton != null && botButton.getVisibility() == VISIBLE && scheduledButton != null && scheduledButton.getVisibility() == VISIBLE && attachButton != null && attachButton.getVisibility() == VISIBLE) {\n"
            "                layoutParams.rightMargin = dp(146);\n"
            "            } else if (botButton != null && botButton.getVisibility() == VISIBLE || notifyButton != null && notifyButton.getVisibility() == VISIBLE || scheduledButton != null && scheduledButton.getTag() != null) {\n"
            "                layoutParams.rightMargin = dp(98);\n"
            "            } else {\n"
            "                layoutParams.rightMargin = dp(50);\n"
            "            }\n"
            "        }"
        ),
        "ChatActivityEnterView.java restore clean native updateFieldRight margin",
        eol_patch_fn,
    )

    # 10. Island total height & Y positioning for colgramDraftButtonsBar right above topView (CG28: null-safe LayoutParams)
    clean_island_h = (
        "    private void checkUi_TopViewVisibility() {\n"
        "        final float visibility = animatorTopViewVisibility.getFloatValue();\n\n"
        "        if (topView != null) {\n"
        "            final float y = getMeasuredHeight() - animatorInputFieldHeight.getFactor();\n\n"
        "            topView.setTranslationY(y - topView.getMeasuredHeight() * visibility);\n"
        "            topView.setVisibility(visibility > 0 ? VISIBLE : GONE);\n"
        "        }\n\n"
        "        resizeForTopView(visibility > 0);\n"
        "    }\n\n\n\n"
        "    private float calculateIslandTotalHeight(boolean target) {\n"
        "        final float fieldHeight = target ?\n"
        "            animatorInputFieldHeight.getToFactor():\n"
        "            animatorInputFieldHeight.getFactor();\n\n"
        "        final float topViewVisibility = target ?\n"
        "            (animatorTopViewVisibility.getValue() ? 1 : 0):\n"
        "            animatorTopViewVisibility.getFloatValue();\n\n"
        "        return fieldHeight + (topView != null ? topView.getMeasuredHeight() : 0) * topViewVisibility;\n"
        "    }"
    )
    cg17_island_h = (
        "    // colgram-post-buttons-island-height\n"
        "    private void checkUi_TopViewVisibility() {\n"
        "        final float visibility = animatorTopViewVisibility.getFloatValue();\n"
        "        final float y = getMeasuredHeight() - animatorInputFieldHeight.getFactor();\n"
        "        final float colgramTopH = topView != null ? topView.getMeasuredHeight() * visibility : 0f;\n\n"
        "        if (topView != null) {\n"
        "            topView.setTranslationY(y - colgramTopH);\n"
        "            topView.setVisibility(visibility > 0 ? VISIBLE : GONE);\n"
        "        }\n"
        "        if (colgramDraftButtonsBar != null) {\n"
        "            final int colgramDraftH = colgramDraftButtonsBar.getMeasuredHeight() > 0\n"
        "                    ? colgramDraftButtonsBar.getMeasuredHeight()\n"
        "                    : colgramDraftButtonsBar.getLayoutParams().height;\n"
        "            colgramDraftButtonsBar.setTranslationY(y - colgramTopH - colgramDraftH);\n"
        "        }\n\n"
        "        resizeForTopView(visibility > 0);\n"
        "    }\n\n\n\n"
        "    private float calculateIslandTotalHeight(boolean target) {\n"
        "        final float fieldHeight = target ?\n"
        "            animatorInputFieldHeight.getToFactor():\n"
        "            animatorInputFieldHeight.getFactor();\n\n"
        "        final float topViewVisibility = target ?\n"
        "            (animatorTopViewVisibility.getValue() ? 1 : 0):\n"
        "            animatorTopViewVisibility.getFloatValue();\n\n"
        "        final float colgramDraftH = (colgramDraftButtonsBar != null && colgramDraftButtonsBar.getVisibility() == VISIBLE)\n"
        "            ? (colgramDraftButtonsBar.getMeasuredHeight() > 0 ? colgramDraftButtonsBar.getMeasuredHeight() : colgramDraftButtonsBar.getLayoutParams().height)\n"
        "            : 0f;\n\n"
        "        return fieldHeight + (topView != null ? topView.getMeasuredHeight() : 0) * topViewVisibility + colgramDraftH;\n"
        "    }"
    )
    cg28_island_h = (
        "    // colgram-post-buttons-island-height\n"
        "    private void checkUi_TopViewVisibility() {\n"
        "        final float visibility = animatorTopViewVisibility.getFloatValue();\n"
        "        final float y = getMeasuredHeight() - animatorInputFieldHeight.getFactor();\n"
        "        final float colgramTopH = topView != null ? topView.getMeasuredHeight() * visibility : 0f;\n\n"
        "        if (topView != null) {\n"
        "            topView.setTranslationY(y - colgramTopH);\n"
        "            topView.setVisibility(visibility > 0 ? VISIBLE : GONE);\n"
        "        }\n"
        "        if (colgramDraftButtonsBar != null) {\n"
        "            final int colgramDraftH = colgramDraftButtonsBar.getMeasuredHeight() > 0\n"
        "                    ? colgramDraftButtonsBar.getMeasuredHeight()\n"
        "                    : (colgramDraftButtonsBar.getLayoutParams() != null ? colgramDraftButtonsBar.getLayoutParams().height : 0);\n"
        "            colgramDraftButtonsBar.setTranslationY(y - colgramTopH - colgramDraftH);\n"
        "        }\n\n"
        "        resizeForTopView(visibility > 0);\n"
        "    }\n\n\n\n"
        "    private float calculateIslandTotalHeight(boolean target) {\n"
        "        final float fieldHeight = target ?\n"
        "            animatorInputFieldHeight.getToFactor():\n"
        "            animatorInputFieldHeight.getFactor();\n\n"
        "        final float topViewVisibility = target ?\n"
        "            (animatorTopViewVisibility.getValue() ? 1 : 0):\n"
        "            animatorTopViewVisibility.getFloatValue();\n\n"
        "        final float colgramDraftH = (colgramDraftButtonsBar != null && colgramDraftButtonsBar.getVisibility() == VISIBLE)\n"
        "            ? (colgramDraftButtonsBar.getMeasuredHeight() > 0 ? colgramDraftButtonsBar.getMeasuredHeight() : (colgramDraftButtonsBar.getLayoutParams() != null ? colgramDraftButtonsBar.getLayoutParams().height : 0))\n"
        "            : 0f;\n\n"
        "        return fieldHeight + (topView != null ? topView.getMeasuredHeight() : 0) * topViewVisibility + colgramDraftH;\n"
        "    }"
    )
    _upgrade_any(
        enter,
        clean_island_h,
        (cg17_island_h,),
        cg28_island_h,
        "ChatActivityEnterView.java island positioning & height for draft buttons bar",
        eol_patch_fn,
        marker="// colgram-post-buttons-island-height",
    )

    # 11. Bypass Premium animated-emoji paywall check when dispatching via pending Post Buttons
    _eol_replace(
        enter,
        (
            "            if (checkPremiumAnimatedEmoji(currentAccount, dialog_id, parentFragment, null, message)) {\n"
            "                return;\n"
            "            }"
        ),
        (
            "            // colgram-post-buttons-premium-emoji-bypass\n"
            "            if ((parentFragment == null || !parentFragment.colgramHasPendingPostButtons())\n"
            "                    && checkPremiumAnimatedEmoji(currentAccount, dialog_id, parentFragment, null, message)) {\n"
            "                return;\n"
            "            }"
        ),
        "ChatActivityEnterView.java bypass checkPremiumAnimatedEmoji when pending Post Buttons exist",
        eol_patch_fn,
        marker="// colgram-post-buttons-premium-emoji-bypass",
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

    # 2. Header sub-item id 195 + ActionBarMenuItem.Item colgramPostButtonsItem field
    _upgrade_or_replace(
        chat,
        "    private final static int colgram_select_between = 194;",
        (
            "    private final static int colgram_select_between = 194;\n"
            "    private final static int colgram_post_buttons = 195;"
        ),
        (
            "    private final static int colgram_select_between = 194;\n"
            "    private final static int colgram_post_buttons = 195;\n"
            "    private ActionBarMenuItem.Item colgramPostButtonsItem;"
        ),
        "ChatActivity.java colgram_post_buttons = 195 + header item field",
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

    # 5. Header 3-dot item creation (always add and dynamically toggle in onShowSubMenu/updateBottomOverlay)
    _upgrade_or_replace(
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
        (
            "            if (themeDelegate.isThemeChangeAvailable(true)) {\n"
            "                headerItem.lazilyAddSubItem(change_colors, R.drawable.msg_background, LocaleController.getString(R.string.SetWallpapers));\n"
            "                if (colgramHasAnyRemovableWallpaper()) {\n"
            "                    headerItem.lazilyAddSubItem(colgram_clear_wallpaper, R.drawable.msg_delete, \"Убрать обои\");\n"
            "                }\n"
            "            }\n"
            "            // colgram-post-buttons-header-item\n"
            "            colgramPostButtonsItem = headerItem.lazilyAddSubItem(colgram_post_buttons, R.drawable.msg_mini_customize, \"Кнопки поста\");\n"
            "            colgramUpdatePostButtonsHeaderItem();"
        ),
        "ChatActivity.java header 3-dot item colgram_post_buttons",
        eol_patch_fn,
        marker="// colgram-post-buttons-header-item",
    )

    # 5b. Refresh colgram_post_buttons header item when 3-dot submenu opens
    _eol_replace(
        chat,
        (
            "                @Override\n"
            "                public void onShowSubMenu() {\n"
            "                    updateScrimSourceBitmap();\n"
            "                    colgramUpdateDmMuteMenuItem();\n"
            "                }"
        ),
        (
            "                @Override\n"
            "                public void onShowSubMenu() {\n"
            "                    updateScrimSourceBitmap();\n"
            "                    colgramUpdateDmMuteMenuItem();\n"
            "                    // colgram-post-buttons-submenu-refresh\n"
            "                    colgramUpdatePostButtonsHeaderItem();\n"
            "                }"
        ),
        "ChatActivity.java refresh colgram_post_buttons onShowSubMenu",
        eol_patch_fn,
        marker="// colgram-post-buttons-submenu-refresh",
    )

    # 5c. Sync composer button, draft bar, and header item when updateBottomOverlay finishes
    _chat_overlay_norm = ""
    if os.path.isfile(chat):
        with open(chat, "r", encoding="utf-8", errors="ignore", newline="") as fh:
            _chat_overlay_norm = fh.read().replace("\r\n", "\n")
    _overlay_anim = (
        "barAnimated"
        if "ChatActivityChannelButtonsLayout.BUTTON_GIGA_GROUP_INFO, showGigaGroupButton && bottomChannelButtonsLayout.getVisibility() == View.VISIBLE, barAnimated);" in _chat_overlay_norm
        else "animated"
    )
    _eol_replace(
        chat,
        (
            "        bottomChannelButtonsLayout.showButton(ChatActivityChannelButtonsLayout.BUTTON_GIGA_GROUP_INFO, showGigaGroupButton && bottomChannelButtonsLayout.getVisibility() == View.VISIBLE, " + _overlay_anim + ");\n\n"
            "        checkRaiseSensors();\n"
            "    }"
        ),
        (
            "        bottomChannelButtonsLayout.showButton(ChatActivityChannelButtonsLayout.BUTTON_GIGA_GROUP_INFO, showGigaGroupButton && bottomChannelButtonsLayout.getVisibility() == View.VISIBLE, " + _overlay_anim + ");\n\n"
            "        // colgram-post-buttons-bottom-overlay\n"
            "        if (chatActivityEnterView != null) {\n"
            "            chatActivityEnterView.colgramUpdatePostButtonsBadge();\n"
            "        }\n"
            "        colgramUpdatePostButtonsHeaderItem();\n"
            "        checkRaiseSensors();\n"
            "    }"
        ),
        "ChatActivity.java sync post buttons UI in updateBottomOverlay",
        eol_patch_fn,
        marker="// colgram-post-buttons-bottom-overlay",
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
    cg13_helpers = (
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
    )
    cg14_helpers = (
        "    // colgram-post-buttons-chat-helpers\n"
        "    public boolean colgramCanShowPostButtons() {\n"
        "        if (chatMode == MODE_SAVED && getSavedDialogId() != getUserConfig().getClientUserId()) {\n"
        "            return false;\n"
        "        }\n"
        "        return ColgramPostButtonsBridge.canOpenComposerBuilder(\n"
        "                currentAccount, dialog_id, currentChat, currentUser, currentEncryptedChat, chatMode);\n"
        "    }\n\n"
        "    public boolean colgramHasPendingPostButtons() {\n"
        "        return ColgramPostButtonsBridge.hasPendingButtons(currentAccount, dialog_id);\n"
        "    }\n\n"
        "    public boolean colgramHasPendingStagedMedia() {\n"
        "        return ColgramPostButtonsBridge.hasPendingStagedMedia(currentAccount, dialog_id);\n"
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
        "    public void colgramUpdatePostButtonsHeaderItem() {\n"
        "        if (colgramPostButtonsItem == null) {\n"
        "            return;\n"
        "        }\n"
        "        boolean visible = colgramCanShowPostButtons();\n"
        "        colgramPostButtonsItem.setVisibility(visible ? View.VISIBLE : View.GONE);\n"
        "        if (visible) {\n"
        "            String badge = colgramGetPendingPostButtonsBadge();\n"
        "            String base = ColgramPostButtonsBridge.isRuLocale() ? \"Кнопки поста\" : \"Post Buttons\";\n"
        "            colgramPostButtonsItem.setText(TextUtils.isEmpty(badge) ? base : (base + \" (\" + badge + \")\"));\n"
        "        }\n"
        "    }\n\n"
        "    public boolean colgramSendTextWithPendingButtons(CharSequence text, boolean notify, int scheduleDate, Runnable onBadgeRefresh) {\n"
        "        return ColgramPostButtonsBridge.sendComposerTextWithPendingButtons(\n"
        "                this, text, notify, scheduleDate, onBadgeRefresh);\n"
        "    }\n\n"
        "    public void colgramClearComposerAfterExternalSend(CharSequence expectedText) {\n"
        "        if (chatActivityEnterView != null && chatActivityEnterView.getEditField() != null) {\n"
        "            CharSequence cur = chatActivityEnterView.getEditField().getText();\n"
        "            String curStr = cur == null ? \"\" : cur.toString();\n"
        "            String expStr = expectedText == null ? \"\" : expectedText.toString();\n"
        "            if (!curStr.isEmpty() && curStr.equals(expStr)) {\n"
        "                chatActivityEnterView.setFieldText(\"\");\n"
        "            }\n"
        "            chatActivityEnterView.colgramUpdatePostButtonsBadge();\n"
        "        }\n"
        "        colgramUpdatePostButtonsHeaderItem();\n"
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
        "    private void colgramArmBotMediaIfPending() {\n"
        "        if (editingMessageObject == null && colgramHasPendingPostButtons()\n"
        "                && ColgramPostButtonsBridge.isBotAccount(currentAccount)) {\n"
        "            ColgramPostButtonsBridge.armBotPendingMediaMarkup(\n"
        "                    currentAccount, dialog_id, ColgramPostButtonsBridge.getDraft(currentAccount, dialog_id).grid);\n"
        "        }\n"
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
    )
    new_helpers = (
        "    // colgram-post-buttons-chat-helpers\n"
        "    public boolean colgramCanShowPostButtons() {\n"
        "        if (chatMode == MODE_SAVED && getSavedDialogId() != getUserConfig().getClientUserId()) {\n"
        "            return false;\n"
        "        }\n"
        "        return ColgramPostButtonsBridge.canOpenComposerBuilder(\n"
        "                currentAccount, dialog_id, currentChat, currentUser, currentEncryptedChat, chatMode);\n"
        "    }\n\n"
        "    public boolean colgramHasPendingPostButtons() {\n"
        "        return ColgramPostButtonsBridge.hasPendingButtons(currentAccount, dialog_id);\n"
        "    }\n\n"
        "    public boolean colgramHasPendingStagedMedia() {\n"
        "        return ColgramPostButtonsBridge.hasPendingStagedMedia(currentAccount, dialog_id);\n"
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
        "    public void colgramUpdatePostButtonsHeaderItem() {\n"
        "        if (colgramPostButtonsItem == null) {\n"
        "            return;\n"
        "        }\n"
        "        boolean visible = colgramCanShowPostButtons();\n"
        "        colgramPostButtonsItem.setVisibility(visible ? View.VISIBLE : View.GONE);\n"
        "        if (visible) {\n"
        "            String badge = colgramGetPendingPostButtonsBadge();\n"
        "            String base = ColgramPostButtonsBridge.isRuLocale() ? \"Кнопки поста\" : \"Post Buttons\";\n"
        "            colgramPostButtonsItem.setText(TextUtils.isEmpty(badge) ? base : (base + \" (\" + badge + \")\"));\n"
        "        }\n"
        "    }\n\n"
        "    public boolean colgramSendTextWithPendingButtons(CharSequence text, boolean notify, int scheduleDate, Runnable onBadgeRefresh) {\n"
        "        return ColgramPostButtonsBridge.sendComposerTextWithPendingButtons(\n"
        "                this, text, notify, scheduleDate, onBadgeRefresh);\n"
        "    }\n\n"
        "    public void colgramClearComposerAfterExternalSend(CharSequence expectedText) {\n"
        "        if (chatActivityEnterView != null && chatActivityEnterView.getEditField() != null) {\n"
        "            CharSequence curRaw = org.telegram.ui.Components.QuoteSpan.stripNewlineHacks(\n"
        "                    chatActivityEnterView.getEditField().getTextToUse());\n"
        "            CharSequence expRaw = org.telegram.ui.Components.QuoteSpan.stripNewlineHacks(expectedText);\n"
        "            String curStr = curRaw == null ? \"\" : AndroidUtilities.getTrimmedString(curRaw).toString();\n"
        "            String expStr = expRaw == null ? \"\" : AndroidUtilities.getTrimmedString(expRaw).toString();\n"
        "            if (!curStr.isEmpty() && curStr.equals(expStr)) {\n"
        "                chatActivityEnterView.setFieldText(\"\");\n"
        "            }\n"
        "            chatActivityEnterView.colgramUpdatePostButtonsBadge();\n"
        "        }\n"
        "        colgramUpdatePostButtonsHeaderItem();\n"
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
        "    private void colgramArmBotMediaIfPending() {\n"
        "        if (editingMessageObject == null && colgramHasPendingPostButtons()\n"
        "                && ColgramPostButtonsBridge.isBotAccount(currentAccount)) {\n"
        "            ColgramPostButtonsBridge.armBotPendingMediaMarkup(\n"
        "                    currentAccount, dialog_id, ColgramPostButtonsBridge.getDraft(currentAccount, dialog_id).grid);\n"
        "        }\n"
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
    )
    _upgrade_any(
        chat,
        "    private boolean colgramIsMessageSelected(MessageObject obj) {",
        (cg14_helpers, cg13_helpers),
        new_helpers,
        "ChatActivity.java post buttons bridge helpers",
        eol_patch_fn,
        marker="// colgram-post-buttons-chat-helpers",
    )

    # 10. Paperclip media intercept in ChatActivity.didPressedButton (NO edits to attach alert!)
    _eol_replace(
        chat,
        (
            "                        if (!selectedPhotos.isEmpty()) {\n"
            "                            final int albumsCount = (int) Math.ceil(selectedPhotos.size() / 10f);"
        ),
        (
            "                        if (!selectedPhotos.isEmpty()) {\n"
            "                            // colgram-post-buttons-did-pressed-button\n"
            "                            if (editingMessageObject == null && ColgramPostButtonsBridge.interceptComposerAttachPhotos(ChatActivity.this, selectedPhotos, selectedPhotosOrder, forceDocument, notify, scheduleDate, invertMedia)) {\n"
            "                                return;\n"
            "                            }\n"
            "                            colgramArmBotMediaIfPending();\n"
            "                            final int albumsCount = (int) Math.ceil(selectedPhotos.size() / 10f);"
        ),
        "ChatActivity.java didPressedButton paperclip media intercept",
        eol_patch_fn,
        marker="// colgram-post-buttons-did-pressed-button",
    )

    # 11. Paperclip / Document picker intercept in ChatActivity.didSelectFiles
    _upgrade_or_replace(
        chat,
        (
            "            if (hasFiles) {\n"
            "                SendMessagesHelper.prepareSendingDocuments(getAccountInstance(), files, files, null, caption, captionEntities, null, dialog_id, replyingMessageObject, getThreadMessage(), null, replyingQuote, editingMessageObject, notify, scheduleDate, scheduleRepeatPeriod, null, getMessageChatSendParams(), effectId, invertMedia, payStars, getSendMonoForumPeerId(), getSendMessageSuggestionParams());\n"
            "            }"
        ),
        (
            "            if (hasFiles) {\n"
            "                // colgram-post-buttons-did-select-files\n"
            "                if (editingMessageObject == null && ColgramPostButtonsBridge.interceptComposerMediaSend(ChatActivity.this, files, null, caption, captionEntities, true, notify, scheduleDate, invertMedia)) {\n"
            "                    if (hasForwardMessages) {\n"
            "                        afterMessageSend();\n"
            "                    }\n"
            "                    return;\n"
            "                }\n"
            "                colgramArmBotMediaIfPending();\n"
            "                SendMessagesHelper.prepareSendingDocuments(getAccountInstance(), files, files, null, caption, captionEntities, null, dialog_id, replyingMessageObject, getThreadMessage(), null, replyingQuote, editingMessageObject, notify, scheduleDate, scheduleRepeatPeriod, null, getMessageChatSendParams(), effectId, invertMedia, payStars, getSendMonoForumPeerId(), getSendMessageSuggestionParams());\n"
            "            }"
        ),
        (
            "            if (hasFiles) {\n"
            "                // colgram-post-buttons-did-select-files\n"
            "                boolean colgramWasSending = ColgramPostButtonsBridge.isSending(currentAccount, dialog_id);\n"
            "                if (editingMessageObject == null && ColgramPostButtonsBridge.interceptComposerMediaSend(ChatActivity.this, files, null, caption, captionEntities, true, notify, scheduleDate, invertMedia)) {\n"
            "                    boolean colgramDispatched = !colgramWasSending && ColgramPostButtonsBridge.isSending(currentAccount, dialog_id);\n"
            "                    if (colgramDispatched && hasForwardMessages) {\n"
            "                        afterMessageSend();\n"
            "                    }\n"
            "                    return;\n"
            "                }\n"
            "                colgramArmBotMediaIfPending();\n"
            "                SendMessagesHelper.prepareSendingDocuments(getAccountInstance(), files, files, null, caption, captionEntities, null, dialog_id, replyingMessageObject, getThreadMessage(), null, replyingQuote, editingMessageObject, notify, scheduleDate, scheduleRepeatPeriod, null, getMessageChatSendParams(), effectId, invertMedia, payStars, getSendMonoForumPeerId(), getSendMessageSuggestionParams());\n"
            "            }"
        ),
        "ChatActivity.java didSelectFiles media intercept",
        eol_patch_fn,
        marker="// colgram-post-buttons-did-select-files",
    )

    # 12. Paperclip gallery intercept in ChatActivity.didSelectPhotos
    _eol_replace(
        chat,
        (
            "    @Override\n"
            "    public void didSelectPhotos(ArrayList<SendMessagesHelper.SendingMediaInfo> photos, boolean notify, int scheduleDate, int scheduleRepeatPeriod, long payStars) {\n"
            "        fillEditingMediaWithCaption(photos.get(0).caption, photos.get(0).entities);"
        ),
        (
            "    @Override\n"
            "    public void didSelectPhotos(ArrayList<SendMessagesHelper.SendingMediaInfo> photos, boolean notify, int scheduleDate, int scheduleRepeatPeriod, long payStars) {\n"
            "        fillEditingMediaWithCaption(photos.get(0).caption, photos.get(0).entities);\n"
            "        // colgram-post-buttons-did-select-photos\n"
            "        if (editingMessageObject == null && ColgramPostButtonsBridge.interceptComposerMediaSend(ChatActivity.this, null, photos, null, null, false, notify, scheduleDate, false)) {\n"
            "            return;\n"
            "        }\n"
            "        colgramArmBotMediaIfPending();"
        ),
        "ChatActivity.java didSelectPhotos media intercept",
        eol_patch_fn,
        marker="// colgram-post-buttons-did-select-photos",
    )

    # 13. Web image / search intercept in ChatActivity.didSelectSearchPhotos
    _eol_replace(
        chat,
        (
            "        if (photos.isEmpty()) {\n"
            "            return;\n"
            "        }\n"
            "        fillEditingMediaWithCaption(photos.get(0).caption, photos.get(0).entities);\n"
            "        SendMessagesHelper.prepareSendingMedia(getAccountInstance(), photos, dialog_id, replyingMessageObject, getThreadMessage(), null, replyingQuote, false, true, editingMessageObject, notify, scheduleDate, 0, chatMode, photos.get(0).updateStickersOrder, null, getMessageChatSendParams(), 0, false, 0, getSendMonoForumPeerId(), messageSuggestionParams);"
        ),
        (
            "        if (photos.isEmpty()) {\n"
            "            return;\n"
            "        }\n"
            "        fillEditingMediaWithCaption(photos.get(0).caption, photos.get(0).entities);\n"
            "        // colgram-post-buttons-did-select-search-photos\n"
            "        if (editingMessageObject == null && ColgramPostButtonsBridge.interceptComposerMediaSend(ChatActivity.this, null, photos, null, null, false, notify, scheduleDate, false)) {\n"
            "            return;\n"
            "        }\n"
            "        colgramArmBotMediaIfPending();\n"
            "        SendMessagesHelper.prepareSendingMedia(getAccountInstance(), photos, dialog_id, replyingMessageObject, getThreadMessage(), null, replyingQuote, false, true, editingMessageObject, notify, scheduleDate, 0, chatMode, photos.get(0).updateStickersOrder, null, getMessageChatSendParams(), 0, false, 0, getSendMonoForumPeerId(), messageSuggestionParams);"
        ),
        "ChatActivity.java didSelectSearchPhotos media intercept",
        eol_patch_fn,
        marker="// colgram-post-buttons-did-select-search-photos",
    )

    # 14. System share / paste group intercept in ChatActivity.sendPhotosGroup
    _eol_replace(
        chat,
        (
            "            fillEditingMediaWithCaption(photos.get(0).caption, photos.get(0).entities);\n"
            "            SendMessagesHelper.prepareSendingMedia(getAccountInstance(), photos, dialog_id, replyingMessageObject, getThreadMessage(), null, replyingQuote, forceDocument, true, null, notify, scheduleDate, 0, chatMode, photos.get(0).updateStickersOrder, null, getMessageChatSendParams(), 0, false, 0, getSendMonoForumPeerId(), messageSuggestionParams);"
        ),
        (
            "            fillEditingMediaWithCaption(photos.get(0).caption, photos.get(0).entities);\n"
            "            // colgram-post-buttons-send-photos-group\n"
            "            if (ColgramPostButtonsBridge.interceptComposerMediaSend(ChatActivity.this, null, photos, null, null, forceDocument, notify, scheduleDate, false)) {\n"
            "                return;\n"
            "            }\n"
            "            colgramArmBotMediaIfPending();\n"
            "            SendMessagesHelper.prepareSendingMedia(getAccountInstance(), photos, dialog_id, replyingMessageObject, getThreadMessage(), null, replyingQuote, forceDocument, true, null, notify, scheduleDate, 0, chatMode, photos.get(0).updateStickersOrder, null, getMessageChatSendParams(), 0, false, 0, getSendMonoForumPeerId(), messageSuggestionParams);"
        ),
        "ChatActivity.java sendPhotosGroup media intercept",
        eol_patch_fn,
        marker="// colgram-post-buttons-send-photos-group",
    )

    # 15. PhotoViewer / camera single-media intercept in ChatActivity.sendMedia
    _eol_replace(
        chat,
        (
            "        fillEditingMediaWithCaption(photoEntry.caption, photoEntry.entities);\n"
            "        AlertsCreator.ensurePaidMessageConfirmation(currentAccount, getDialogId(), 1, payStars -> {"
        ),
        (
            "        fillEditingMediaWithCaption(photoEntry.caption, photoEntry.entities);\n"
            "        // colgram-post-buttons-send-media\n"
            "        if (editingMessageObject == null && ColgramPostButtonsBridge.interceptComposerPhotoEntry(ChatActivity.this, photoEntry, videoEditedInfo, forceDocument, notify, scheduleDate)) {\n"
            "            return;\n"
            "        }\n"
            "        colgramArmBotMediaIfPending();\n"
            "        AlertsCreator.ensurePaidMessageConfirmation(currentAccount, getDialogId(), 1, payStars -> {"
        ),
        "ChatActivity.java sendMedia single photo/video intercept",
        eol_patch_fn,
        marker="// colgram-post-buttons-send-media",
    )


def _patch_glass_tab_view(repo_path: str, eol_patch_fn) -> None:
    gtv = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java",
        "org", "telegram", "ui", "Components", "glass", "GlassTabView.java",
    )
    _eol_replace(
        gtv,
        "        LINK(TabAnimationType.STATIC, R.drawable.tabs_link_24),",
        (
            "        LINK(TabAnimationType.STATIC, R.drawable.tabs_link_24),\n"
            "        COLGRAM_BUTTONS(TabAnimationType.STATIC, R.drawable.msg_customize),"
        ),
        "GlassTabView.java COLGRAM_BUTTONS static 24dp tab icon",
        eol_patch_fn,
        marker="COLGRAM_BUTTONS(",
    )


def _patch_chat_attach_alert(repo_path: str, eol_patch_fn) -> None:
    caa = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java",
        "org", "telegram", "ui", "Components", "ChatAttachAlert.java",
    )

    # 1. Field in ButtonsAdapter (anchored on upstream locationButton)
    _eol_replace(
        caa,
        "        private int locationButton;",
        (
            "        // colgram-post-buttons-attach-field\n"
            "        private int colgramPostButtonsButton;\n"
            "        private int locationButton;"
        ),
        "ChatAttachAlert.java colgramPostButtonsButton field",
        eol_patch_fn,
        marker="// colgram-post-buttons-attach-field",
    )

    # 2. Reset in ButtonsAdapter.notifyDataSetChanged
    _eol_replace(
        caa,
        "            locationButton = -1;",
        (
            "            // colgram-post-buttons-attach-reset\n"
            "            colgramPostButtonsButton = -1;\n"
            "            locationButton = -1;"
        ),
        "ChatAttachAlert.java colgramPostButtonsButton reset",
        eol_patch_fn,
        marker="// colgram-post-buttons-attach-reset",
    )

    # 3. Normal-chat slot right before locationButton (never in poll/non-chat/edit modes)
    _eol_replace(
        caa,
        (
            "                if (plainTextEnabled) {\n"
            "                    locationButton = buttonsCount++;\n"
            "                }"
        ),
        (
            "                // colgram-post-buttons-attach-slot\n"
            "                if (baseFragment instanceof ChatActivity && ((ChatActivity) baseFragment).colgramCanShowPostButtons()) {\n"
            "                    colgramPostButtonsButton = buttonsCount++;\n"
            "                }\n"
            "                if (plainTextEnabled) {\n"
            "                    locationButton = buttonsCount++;\n"
            "                }"
        ),
        "ChatAttachAlert.java normal-chat Post Buttons attach tab slot",
        eol_patch_fn,
        marker="// colgram-post-buttons-attach-slot",
    )

    # 4. Badge local variable in onBindViewHolder
    _eol_replace(
        caa,
        (
            "                    boolean err = false;\n"
            "                    boolean needPremium = false;"
        ),
        (
            "                    boolean err = false;\n"
            "                    boolean needPremium = false;\n"
            "                    // colgram-post-buttons-attach-bind-vars\n"
            "                    String colgramBadge = null;"
        ),
        "ChatAttachAlert.java colgramBadge local var in onBindViewHolder",
        eol_patch_fn,
        marker="// colgram-post-buttons-attach-bind-vars",
    )

    # 5. Bind tab id=17 + label + COLGRAM_BUTTONS icon + draft badge
    _eol_replace(
        caa,
        (
            "                    } else if (position == locationButton) {\n"
            "                        attachButton.setTextAndIcon(6, getString(R.string.ChatLocation), GlassTabView.TabAnimation.LOCATION);\n"
            "                        attachButton.setTag(6);"
        ),
        (
            "                    } else if (position == colgramPostButtonsButton) {\n"
            "                        // colgram-post-buttons-attach-bind-tab\n"
            "                        attachButton.setTextAndIcon(17, org.telegram.ui.ColgramPostButtonsBridge.getAttachTabLabel(), GlassTabView.TabAnimation.COLGRAM_BUTTONS);\n"
            "                        attachButton.setTag(17);\n"
            "                        if (baseFragment instanceof ChatActivity) {\n"
            "                            colgramBadge = ((ChatActivity) baseFragment).colgramGetPendingPostButtonsBadge();\n"
            "                        }\n"
            "                    } else if (position == locationButton) {\n"
            "                        attachButton.setTextAndIcon(6, getString(R.string.ChatLocation), GlassTabView.TabAnimation.LOCATION);\n"
            "                        attachButton.setTag(6);"
        ),
        "ChatAttachAlert.java bind colgramPostButtonsButton tab (id=17)",
        eol_patch_fn,
        marker="// colgram-post-buttons-attach-bind-tab",
    )

    # 6. Pass draft badge to GlassTabView.setCounter (cleanly cleared on recycled ViewHolders)
    _eol_replace(
        caa,
        "                    attachButton.glassTabView.setCounter(err ? \"!\" : null, err, false);",
        (
            "                    // colgram-post-buttons-attach-counter\n"
            "                    attachButton.glassTabView.setCounter(err ? \"!\" : (TextUtils.isEmpty(colgramBadge) ? null : colgramBadge), err, false);"
        ),
        "ChatAttachAlert.java setCounter draft badge on attach tab",
        eol_patch_fn,
        marker="// colgram-post-buttons-attach-counter",
    )

    # 7. Tap handler num==17: dismiss ChatAttachAlert cleanly, then open ColgramPostButtonsSheet on next UI tick
    _eol_replace(
        caa,
        "                } else if (num == 5) {",
        (
            "                } else if (num == 17) {\n"
            "                    // colgram-post-buttons-attach-tap\n"
            "                    final ChatActivity colgramChat = (lastFragment instanceof ChatActivity) ? (ChatActivity) lastFragment : null;\n"
            "                    dismiss();\n"
            "                    if (colgramChat != null) {\n"
            "                        AndroidUtilities.runOnUIThread(() -> {\n"
            "                            if (!colgramChat.isFinishing() && colgramChat.getParentActivity() != null) {\n"
            "                                org.telegram.ui.ColgramPostButtonsBridge.openComposerBuilder(colgramChat);\n"
            "                            }\n"
            "                        });\n"
            "                    }\n"
            "                } else if (num == 5) {"
        ),
        "ChatAttachAlert.java num==17 tap dismiss + openComposerBuilder",
        eol_patch_fn,
        marker="// colgram-post-buttons-attach-tap",
    )


def apply(repo_path: str, patch_file_fn, eol_patch_fn) -> None:
    _patch_send_messages_helper(repo_path, eol_patch_fn)
    _patch_chat_activity_enter_view(repo_path, eol_patch_fn)
    _patch_chat_activity(repo_path, eol_patch_fn)
    _patch_glass_tab_view(repo_path, eol_patch_fn)
    _patch_chat_attach_alert(repo_path, eol_patch_fn)
