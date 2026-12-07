#!/usr/bin/env python3
"""
CG24/CG25 WS-3 upstream patches:
1. SendMessagesHelper.java — opt-in Saved-Messages `!инструкция` Colemailer command hook
   (passes `sendMessageParams.entities` so `!текст` also preserves Premium emoji & rich formatting).
2. ChatActivity.java — 1-tap `"Настроить рассылку"` item in 3-dot `headerItem` menu,
   strictly gated on `org.colgram.core.ColgramConfig.isBroadcasterEnabled()`.
3. DialogsActivity.java — 1-tap `"Настроить рассылку на папку"` / `"Настроить рассылку"`
   inside folder tab long-press `ItemOptions` menu, strictly gated on `isBroadcasterEnabled()`.

Called from scripts/apply-patches.py as:
    cg24_def_mail_patches.apply(repo_path, patch_file, _patch_file_eol)

Hard locks preserved:
- Keeps `ColgramHookHandler.startsWithCommandPrefix(sendMessageParams.message)` untouched.
- Keeps `ColgramHookHandler.startsWithDotCommand(sendMessageParams.message)` untouched.
- Keeps ALL `post_buttons_patches.py` markers & `_upgrade_any` helper blocks 100% untouched.
- Strictly 2-pass idempotent (0 misses, 0 Pass-2 rewrites) on both pristine and patched trees.
"""

import os


def _join(repo_path: str, rel: str) -> str:
    return os.path.join(repo_path, *rel.split("/"))


def _read_norm(path: str) -> str:
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        return fh.read().replace("\r\n", "\n")


def _patch_once(path: str, anchor: str, replacement: str, label: str, eol_patch_fn, marker: str = "") -> None:
    if not os.path.isfile(path):
        return
    norm = _read_norm(path)
    if (marker and marker in norm) or replacement in norm:
        return
    eol_patch_fn(path, anchor, replacement, label)


def _patch_send_messages_helper(repo_path: str, eol_patch_fn) -> None:
    send_helper = _join(
        repo_path,
        "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java",
    )
    if not os.path.isfile(send_helper):
        return

    anchor_fresh = (
        "        if (sendMessageParams != null && sendMessageParams.message != null) {\n"
        "            if (org.colgram.core.ColgramHookHandler.startsWithCommandPrefix(sendMessageParams.message)) {\n"
        "                int replyId = sendMessageParams.replyToMsg != null ? sendMessageParams.replyToMsg.getId() : 0;\n"
        "                long colgramReplySender = 0L;\n"
        "                if (sendMessageParams.replyToMsg != null) {\n"
        "                    colgramReplySender = sendMessageParams.replyToMsg.getSenderId();\n"
        "                    if (colgramReplySender == 0L && sendMessageParams.replyToMsg.messageOwner != null\n"
        "                            && sendMessageParams.replyToMsg.messageOwner.from_id != null) {\n"
        "                        colgramReplySender = MessageObject.getPeerId(sendMessageParams.replyToMsg.messageOwner.from_id);\n"
        "                    }\n"
        "                }\n"
        "                colgramRememberPendingReplyIfNeeded(sendMessageParams.peer, sendMessageParams.replyToMsg,\n"
        "                        org.colgram.core.ColgramHookHandler.startsWithDotCommand(sendMessageParams.message));\n"
        "                if (org.colgram.core.ColgramHookHandler.hookOnSendMessage("
        "currentAccount, sendMessageParams.peer, replyId, sendMessageParams.message, colgramReplySender)) {\n"
        "                    return;\n"
        "                }\n"
        "            } else if (colgramHasAnyPendingReply) {\n"
        "                colgramRememberPendingReplyIfNeeded(sendMessageParams.peer, null, false);\n"
        "            }\n"
        "        }"
    )
    anchor_v1 = (
        "        if (sendMessageParams != null && sendMessageParams.message != null) {\n"
        "            if (org.colgram.core.ColgramHookHandler.startsWithCommandPrefix(sendMessageParams.message)) {\n"
        "                int replyId = sendMessageParams.replyToMsg != null ? sendMessageParams.replyToMsg.getId() : 0;\n"
        "                long colgramReplySender = 0L;\n"
        "                if (sendMessageParams.replyToMsg != null) {\n"
        "                    colgramReplySender = sendMessageParams.replyToMsg.getSenderId();\n"
        "                    if (colgramReplySender == 0L && sendMessageParams.replyToMsg.messageOwner != null\n"
        "                            && sendMessageParams.replyToMsg.messageOwner.from_id != null) {\n"
        "                        colgramReplySender = MessageObject.getPeerId(sendMessageParams.replyToMsg.messageOwner.from_id);\n"
        "                    }\n"
        "                }\n"
        "                colgramRememberPendingReplyIfNeeded(sendMessageParams.peer, sendMessageParams.replyToMsg,\n"
        "                        org.colgram.core.ColgramHookHandler.startsWithDotCommand(sendMessageParams.message));\n"
        "                if (org.colgram.core.ColgramHookHandler.hookOnSendMessage("
        "currentAccount, sendMessageParams.peer, replyId, sendMessageParams.message, colgramReplySender)) {\n"
        "                    return;\n"
        "                }\n"
        "            } else if (sendMessageParams.message.startsWith(\"!\")\n"
        "                    && ColgramNativeColemailerBridge.tryHandleSelfSavedCommand("
        "currentAccount, sendMessageParams.peer, sendMessageParams.message)) {\n"
        "                return;\n"
        "            } else if (colgramHasAnyPendingReply) {\n"
        "                colgramRememberPendingReplyIfNeeded(sendMessageParams.peer, null, false);\n"
        "            }\n"
        "        }"
    )
    anchor_v2 = (
        "        if (sendMessageParams != null && sendMessageParams.message != null) {\n"
        "            if (org.colgram.core.ColgramHookHandler.startsWithCommandPrefix(sendMessageParams.message)) {\n"
        "                int replyId = sendMessageParams.replyToMsg != null ? sendMessageParams.replyToMsg.getId() : 0;\n"
        "                long colgramReplySender = 0L;\n"
        "                if (sendMessageParams.replyToMsg != null) {\n"
        "                    colgramReplySender = sendMessageParams.replyToMsg.getSenderId();\n"
        "                    if (colgramReplySender == 0L && sendMessageParams.replyToMsg.messageOwner != null\n"
        "                            && sendMessageParams.replyToMsg.messageOwner.from_id != null) {\n"
        "                        colgramReplySender = MessageObject.getPeerId(sendMessageParams.replyToMsg.messageOwner.from_id);\n"
        "                    }\n"
        "                }\n"
        "                colgramRememberPendingReplyIfNeeded(sendMessageParams.peer, sendMessageParams.replyToMsg,\n"
        "                        org.colgram.core.ColgramHookHandler.startsWithDotCommand(sendMessageParams.message));\n"
        "                if (org.colgram.core.ColgramHookHandler.hookOnSendMessage("
        "currentAccount, sendMessageParams.peer, replyId, sendMessageParams.message, colgramReplySender)) {\n"
        "                    return;\n"
        "                }\n"
        "            } else if (sendMessageParams.message.startsWith(\"!\")\n"
        "                    && ColgramNativeColemailerBridge.tryHandleSelfSavedCommand("
        "currentAccount, sendMessageParams.peer, sendMessageParams.message, sendMessageParams.entities)) {\n"
        "                return;\n"
        "            } else if (colgramHasAnyPendingReply) {\n"
        "                colgramRememberPendingReplyIfNeeded(sendMessageParams.peer, null, false);\n"
        "            }\n"
        "        }"
    )
    replacement_v3 = (
        "        if (sendMessageParams != null) {\n"
        "            String colgramBangText = sendMessageParams.message != null ? sendMessageParams.message : sendMessageParams.caption;\n"
        "            if (sendMessageParams.message != null && org.colgram.core.ColgramHookHandler.startsWithCommandPrefix(sendMessageParams.message)) {\n"
        "                int replyId = sendMessageParams.replyToMsg != null ? sendMessageParams.replyToMsg.getId() : 0;\n"
        "                long colgramReplySender = 0L;\n"
        "                if (sendMessageParams.replyToMsg != null) {\n"
        "                    colgramReplySender = sendMessageParams.replyToMsg.getSenderId();\n"
        "                    if (colgramReplySender == 0L && sendMessageParams.replyToMsg.messageOwner != null\n"
        "                            && sendMessageParams.replyToMsg.messageOwner.from_id != null) {\n"
        "                        colgramReplySender = MessageObject.getPeerId(sendMessageParams.replyToMsg.messageOwner.from_id);\n"
        "                    }\n"
        "                }\n"
        "                colgramRememberPendingReplyIfNeeded(sendMessageParams.peer, sendMessageParams.replyToMsg,\n"
        "                        org.colgram.core.ColgramHookHandler.startsWithDotCommand(sendMessageParams.message));\n"
        "                if (org.colgram.core.ColgramHookHandler.hookOnSendMessage("
        "currentAccount, sendMessageParams.peer, replyId, sendMessageParams.message, colgramReplySender)) {\n"
        "                    return;\n"
        "                }\n"
        "            } else if (colgramBangText != null\n"
        "                    && org.colgram.core.ColgramColemailerEngine.startsWithBangCommand(colgramBangText)\n"
        "                    && ColgramNativeColemailerBridge.tryHandleSelfSavedCommand("
        "currentAccount, sendMessageParams.peer, colgramBangText, sendMessageParams.entities, "
        "sendMessageParams.replyToMsg, sendMessageParams.path, sendMessageParams.photo, sendMessageParams.document)) {\n"
        "                return;\n"
        "            } else if (sendMessageParams.message != null && colgramHasAnyPendingReply) {\n"
        "                colgramRememberPendingReplyIfNeeded(sendMessageParams.peer, null, false);\n"
        "            }\n"
        "        }"
    )

    norm = _read_norm(send_helper)
    if replacement_v3 in norm:
        return
    if anchor_v2 in norm:
        eol_patch_fn(
            send_helper,
            anchor_v2,
            replacement_v3,
            "SendMessagesHelper.java CG27 upgrade Saved-Messages !command hook (trim + caption + reply/media)",
        )
    elif anchor_v1 in norm:
        eol_patch_fn(
            send_helper,
            anchor_v1,
            replacement_v3,
            "SendMessagesHelper.java CG27 upgrade v1 Saved-Messages !command hook (trim + caption + reply/media)",
        )
    else:
        eol_patch_fn(
            send_helper,
            anchor_fresh,
            replacement_v3,
            "SendMessagesHelper.java CG27 Saved-Messages !command hook (trim + caption + reply/media)",
        )


def _patch_chat_activity(repo_path: str, eol_patch_fn) -> None:
    chat = _join(
        repo_path,
        "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
    )
    if not os.path.isfile(chat):
        return

    # 1. Menu ID 196 + ActionBarMenuItem.Item colgramBroadcastItem field
    _patch_once(
        chat,
        (
            "    private final static int colgram_post_buttons = 195;\n"
            "    private ActionBarMenuItem.Item colgramPostButtonsItem;"
        ),
        (
            "    private final static int colgram_post_buttons = 195;\n"
            "    private ActionBarMenuItem.Item colgramPostButtonsItem;\n"
            "    private final static int colgram_broadcast_config = 196;\n"
            "    private ActionBarMenuItem.Item colgramBroadcastItem;"
        ),
        "ChatActivity.java colgram_broadcast_config = 196 + header item field",
        eol_patch_fn,
        marker="colgram_broadcast_config = 196;",
    )

    # 2. Click handler in ActionBarMenuOnItemClick
    _patch_once(
        chat,
        (
            "                } else if (id == colgram_post_buttons) {\n"
            "                    colgramOpenPostButtonsSheet(null);"
        ),
        (
            "                } else if (id == colgram_post_buttons) {\n"
            "                    colgramOpenPostButtonsSheet(null);\n"
            "                } else if (id == colgram_broadcast_config) {\n"
            "                    colgramOpenBroadcastForCurrentChat();"
        ),
        "ChatActivity.java header 3-dot click colgram_broadcast_config",
        eol_patch_fn,
        marker="id == colgram_broadcast_config",
    )

    # 3. Dynamic refresh when 3-dot submenu opens
    _patch_once(
        chat,
        (
            "                    // colgram-post-buttons-submenu-refresh\n"
            "                    colgramUpdatePostButtonsHeaderItem();"
        ),
        (
            "                    // colgram-post-buttons-submenu-refresh\n"
            "                    colgramUpdatePostButtonsHeaderItem();\n"
            "                    // colgram-broadcast-submenu-refresh\n"
            "                    colgramUpdateBroadcastHeaderItem();"
        ),
        "ChatActivity.java refresh colgramBroadcastItem onShowSubMenu",
        eol_patch_fn,
        marker="// colgram-broadcast-submenu-refresh",
    )

    # 4. Header 3-dot item registration
    _patch_once(
        chat,
        (
            "            // colgram-post-buttons-header-item\n"
            "            colgramPostButtonsItem = headerItem.lazilyAddSubItem(colgram_post_buttons, R.drawable.msg_mini_customize, \"Кнопки поста\");\n"
            "            colgramUpdatePostButtonsHeaderItem();"
        ),
        (
            "            // colgram-post-buttons-header-item\n"
            "            colgramPostButtonsItem = headerItem.lazilyAddSubItem(colgram_post_buttons, R.drawable.msg_mini_customize, \"Кнопки поста\");\n"
            "            colgramUpdatePostButtonsHeaderItem();\n"
            "            // colgram-broadcast-header-item\n"
            "            colgramBroadcastItem = headerItem.lazilyAddSubItem(colgram_broadcast_config, R.drawable.msg_send, \"Настроить рассылку\");\n"
            "            colgramUpdateBroadcastHeaderItem();"
        ),
        "ChatActivity.java header 3-dot item colgram_broadcast_config",
        eol_patch_fn,
        marker="// colgram-broadcast-header-item",
    )

    # 5. Helper methods placed strictly BEFORE // colgram-post-buttons-chat-helpers
    #    so post_buttons_patches.py's _upgrade_any block stays 100% byte-identical on Pass 2!
    _patch_once(
        chat,
        "    // colgram-post-buttons-chat-helpers\n",
        (
            "    // colgram-broadcast-chat-helpers\n"
            "    public boolean colgramCanShowBroadcastConfig() {\n"
            "        if (!org.colgram.core.ColgramConfig.isBroadcasterEnabled()) {\n"
            "            return false;\n"
            "        }\n"
            "        if (chatMode != MODE_DEFAULT || currentEncryptedChat != null || dialog_id == 0L) {\n"
            "            return false;\n"
            "        }\n"
            "        if (DialogObject.isEncryptedDialog(dialog_id) || DialogObject.isFolderDialogId(dialog_id)) {\n"
            "            return false;\n"
            "        }\n"
            "        if (currentUser != null && UserObject.isUserSelf(currentUser)) {\n"
            "            return false;\n"
            "        }\n"
            "        if (org.colgram.core.ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(dialog_id)) {\n"
            "            return false;\n"
            "        }\n"
            "        if (currentChat != null && ChatObject.isChannelAndNotMegaGroup(currentChat) && !ChatObject.canPost(currentChat)) {\n"
            "            return false;\n"
            "        }\n"
            "        return true;\n"
            "    }\n\n"
            "    public void colgramUpdateBroadcastHeaderItem() {\n"
            "        if (colgramBroadcastItem == null) {\n"
            "            return;\n"
            "        }\n"
            "        boolean visible = colgramCanShowBroadcastConfig();\n"
            "        colgramBroadcastItem.setVisibility(visible ? View.VISIBLE : View.GONE);\n"
            "        if (visible) {\n"
            "            org.colgram.core.ColgramColemailerEngine.BroadcastCampaign camp =\n"
            "                    org.colgram.core.ColgramColemailerEngine.getInstance().getCampaign(\n"
            "                            org.colgram.core.ColgramColemailerEngine.DEFAULT_CAMPAIGN_NAME);\n"
            "            String label = \"Настроить рассылку\";\n"
            "            if (camp != null) {\n"
            "                if (camp.excludeChatIds.contains(dialog_id)) {\n"
            "                    label = \"Настроить рассылку (искл.)\";\n"
            "                } else if (camp.includeChatIds.contains(dialog_id)) {\n"
            "                    label = \"Настроить рассылку (вкл.)\";\n"
            "                }\n"
            "            }\n"
            "            colgramBroadcastItem.setText(label);\n"
            "        }\n"
            "    }\n\n"
            "    public void colgramOpenBroadcastForCurrentChat() {\n"
            "        if (!colgramCanShowBroadcastConfig()) {\n"
            "            return;\n"
            "        }\n"
            "        String title;\n"
            "        if (currentUser != null) {\n"
            "            String uname = UserObject.getUserName(currentUser);\n"
            "            title = !TextUtils.isEmpty(uname) ? uname : (\"ID \" + dialog_id);\n"
            "        } else if (currentChat != null && !TextUtils.isEmpty(currentChat.title)) {\n"
            "            title = currentChat.title;\n"
            "        } else {\n"
            "            title = \"ID \" + dialog_id;\n"
            "        }\n"
            "        presentFragment(ColgramBroadcastActivity.openForChat(dialog_id, title));\n"
            "    }\n\n"
            "    // colgram-post-buttons-chat-helpers\n"
        ),
        "ChatActivity.java colgram broadcast config helpers",
        eol_patch_fn,
        marker="// colgram-broadcast-chat-helpers",
    )


def _patch_dialogs_activity(repo_path: str, eol_patch_fn) -> None:
    dialogs = _join(
        repo_path,
        "TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java",
    )
    if not os.path.isfile(dialogs):
        return

    anchor = (
        "                            .addIf(!defaultTab, R.drawable.msg_delete, LocaleController.getString(R.string.FilterDeleteItem), true, () -> {\n"
        "                                showDeleteAlert(dialogFilter);\n"
        "                            })"
    )
    replacement = (
        "                            // colgram-broadcast-folder-tab-menu\n"
        "                            .addIf(!defaultTab && dialogFilter != null && org.colgram.core.ColgramConfig.isBroadcasterEnabled(), R.drawable.msg_send, \"Настроить рассылку на папку\", () -> {\n"
        "                                presentFragment(ColgramBroadcastActivity.openForFolder(dialogFilter.id, dialogFilter.name));\n"
        "                            })\n"
        "                            .addIf(defaultTab && org.colgram.core.ColgramConfig.isBroadcasterEnabled(), R.drawable.msg_send, \"Настроить рассылку\", () -> {\n"
        "                                presentFragment(new ColgramBroadcastActivity());\n"
        "                            })\n"
        "                            .addIf(!defaultTab, R.drawable.msg_delete, LocaleController.getString(R.string.FilterDeleteItem), true, () -> {\n"
        "                                showDeleteAlert(dialogFilter);\n"
        "                            })"
    )
    _patch_once(
        dialogs,
        anchor,
        replacement,
        "DialogsActivity.java folder tab long-press broadcast config menu",
        eol_patch_fn,
        marker="// colgram-broadcast-folder-tab-menu",
    )


def apply(repo_path: str, patch_file_fn, eol_patch_fn) -> None:
    _patch_send_messages_helper(repo_path, eol_patch_fn)
    _patch_chat_activity(repo_path, eol_patch_fn)
    _patch_dialogs_activity(repo_path, eol_patch_fn)
