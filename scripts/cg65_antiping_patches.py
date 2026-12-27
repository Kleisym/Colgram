# -*- coding: utf-8 -*-
"""CG65 Anti-Ping Full Overhaul patch module.

Strictly 2-pass idempotent, fail-hard on missing anchors, and EOL-preserving.

Patches:
1. ApplicationLoader.java:
   - Initialize ColgramShieldConfig early alongside ColgramConfig so anti-ping
     preferences are loaded before the first notification / sync callback.
2. MessagesStorage.java:
   - putDialogsInternal(): run colgramPreFilterSpamMentions(dialogs.messages)
     before writing messages_v2 / loadUnreadMessages().
   - overwriteChannel(): run colgramPreFilterSpamMentions(difference.messages)
     before putDialogsInternal().
   - colgramDispatchPlugins(): snapshot pre-stripped msg.mentioned flags before
     colgramPreFilterSpamMentions clears them so muted-megagroup spam pings are
     never dropped by the 10-message plugin cap.
3. MessagesController.java:
   - TL_updates_channelDifferenceTooLong: pass res.dialog (not stale
     dialogs_dict.get(-channelId)) to reconcileChannelMentionsAfterTooLong().
   - loadMessagesInternal (colgramParallelPeerDialogs): clamp via
     colgramClampDialogLocalRead(dialog) before passing unread_mentions_count
     downstream and reconcile if > 0.
   - processLoadedDialogs / processDialogsUpdate / loadPinnedDialogs: bounded
     debounced reconcileDialogMentionsIfNeeded() for group dialogs with server
     unread_mentions_count > 0.
   - reloadMentionsCountForChannel: clamp server count via
     ColgramLocalReadStore.clampServerUnreadMentionsCount() + reconcile if > 0.
   - processUpdateArray: pre-filter incoming group messages with chatsDict
     available before constructing MessageObject so both messagesFinal and
     pushMessagesFinal are filtered without racing async putChats().
4. NotificationsController.java:
   - processEditedMessages: suppress edited messages that trip Anti-Ping or
     sender silence rules by removing them from sparseArray/pushMessages/
     delayedPushMessages.
   - showOrUpdateNotification: guard override_dialog_id with
     !ColgramNativeColemailerBridge.shouldSuppressNotification(...).
   - Pass currentAccount to ColgramHookHandler.shouldSilenceNotificationsFrom().
5. ChatActivity.java:
   - loadLastUnreadMention & colgramProbeGhostUnreadMention: check
     ColgramNativeColemailerBridge.interceptIncomingSpamPing() before marking
     as mention or jumping; if suppressed, clear and advance within a bounded loop.
"""
from __future__ import annotations

import os
from typing import Callable, Optional, Sequence, Tuple

MARKER_PREFIX = "COLGRAM_CG65_ANTIPING"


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


def _patch_once(
    path: str,
    anchors: Sequence[str],
    replacement: str,
    label: str,
    marker: str = "",
    eol_patch_fn: Optional[Callable[[str, str, str, str], bool]] = None,
) -> bool:
    if not os.path.isfile(path):
        raise RuntimeError(f"cg65_antiping_patches: missing file {path} for {label}")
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
    raise RuntimeError(f"cg65_antiping_patches: missing anchor for {label} in {path}")


def _patch_application_loader(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger",
        "ApplicationLoader.java",
    )
    return _patch_once(
        path,
        [
            "            final Context colgramInitCtx = applicationContext != null ? applicationContext : this;\n"
            "            org.colgram.core.ColgramConfig.init(colgramInitCtx);\n"
            "            // colgram-cg34-early-premium-init",
        ],
        "            final Context colgramInitCtx = applicationContext != null ? applicationContext : this;\n"
        "            org.colgram.core.ColgramConfig.init(colgramInitCtx);\n"
        "            // COLGRAM_CG65_ANTIPING_SHIELD_INIT = 1\n"
        "            org.colgram.core.ColgramShieldConfig.init(colgramInitCtx);\n"
        "            // colgram-cg34-early-premium-init",
        "ApplicationLoader initialize ColgramShieldConfig early (CG65)",
        marker="COLGRAM_CG65_ANTIPING_SHIELD_INIT = 1",
        eol_patch_fn=eol_patch_fn,
    )


def _patch_messages_storage(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger",
        "MessagesStorage.java",
    )
    changed = False

    changed |= _patch_once(
        path,
        [
            "    private void putDialogsInternal(TLRPC.messages_Dialogs dialogs, int check) {\n"
            "        SQLitePreparedStatement state_messages = null;\n"
            "        SQLitePreparedStatement state_dialogs = null;\n"
            "        SQLitePreparedStatement state_media = null;\n"
            "        SQLitePreparedStatement state_settings = null;\n"
            "        SQLitePreparedStatement state_holes = null;\n"
            "        SQLitePreparedStatement state_media_holes = null;\n"
            "        SQLitePreparedStatement state_polls = null;\n"
            "        SQLitePreparedStatement state_tasks = null;\n"
            "        SQLiteCursor cursor = null;\n"
            "        try {\n"
            "            database.beginTransaction();\n"
            "            LongSparseArray<TLRPC.Message> new_dialogMessage = new LongSparseArray<>(dialogs.messages.size());",
        ],
        "    private void putDialogsInternal(TLRPC.messages_Dialogs dialogs, int check) {\n"
        "        SQLitePreparedStatement state_messages = null;\n"
        "        SQLitePreparedStatement state_dialogs = null;\n"
        "        SQLitePreparedStatement state_media = null;\n"
        "        SQLitePreparedStatement state_settings = null;\n"
        "        SQLitePreparedStatement state_holes = null;\n"
        "        SQLitePreparedStatement state_media_holes = null;\n"
        "        SQLitePreparedStatement state_polls = null;\n"
        "        SQLitePreparedStatement state_tasks = null;\n"
        "        SQLiteCursor cursor = null;\n"
        "        try {\n"
        "            // COLGRAM_CG65_ANTIPING_PUT_DIALOGS = 1\n"
        "            colgramPreFilterSpamMentions(dialogs.messages);\n"
        "            database.beginTransaction();\n"
        "            LongSparseArray<TLRPC.Message> new_dialogMessage = new LongSparseArray<>(dialogs.messages.size());",
        "MessagesStorage.putDialogsInternal pre-filter spam mentions (CG65)",
        marker="COLGRAM_CG65_ANTIPING_PUT_DIALOGS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "                TLRPC.TL_messages_dialogs dialogs = new TLRPC.TL_messages_dialogs();\n"
            "                dialogs.chats.addAll(difference.chats);\n"
            "                dialogs.users.addAll(difference.users);\n"
            "                dialogs.messages.addAll(difference.messages);\n"
            "                TLRPC.Dialog dialog = difference.dialog;\n"
            "                dialog.id = did;\n"
            "                dialog.flags = 1;\n"
            "                dialog.notify_settings = null;\n"
            "                dialog.pinned = pinned != 0;\n"
            "                dialog.pinnedNum = pinned;\n"
            "                dialogs.dialogs.add(dialog);\n"
            "                putDialogsInternal(dialogs, 0);",
        ],
        "                TLRPC.TL_messages_dialogs dialogs = new TLRPC.TL_messages_dialogs();\n"
        "                dialogs.chats.addAll(difference.chats);\n"
        "                dialogs.users.addAll(difference.users);\n"
        "                // COLGRAM_CG65_ANTIPING_OVERWRITE_CHANNEL = 1\n"
        "                colgramPreFilterSpamMentions(difference.messages);\n"
        "                dialogs.messages.addAll(difference.messages);\n"
        "                TLRPC.Dialog dialog = difference.dialog;\n"
        "                dialog.id = did;\n"
        "                dialog.flags = 1;\n"
        "                dialog.notify_settings = null;\n"
        "                dialog.pinned = pinned != 0;\n"
        "                dialog.pinnedNum = pinned;\n"
        "                dialogs.dialogs.add(dialog);\n"
        "                putDialogsInternal(dialogs, 0);",
        "MessagesStorage.overwriteChannel pre-filter spam mentions (CG65)",
        marker="COLGRAM_CG65_ANTIPING_OVERWRITE_CHANNEL = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "    // COLGRAM_CG65_ANTIPING_DISPATCH_PREMENTION = 1\n"
            "    private static java.util.HashSet<Integer> colgramSnapshotMentionedIds(ArrayList<TLRPC.Message> messages) {\n"
            "        java.util.HashSet<Integer> ids = null;\n"
            "        if (messages == null || messages.isEmpty()) {\n"
            "            return null;\n"
            "        }\n"
            "        for (int i = 0, n = messages.size(); i < n; i++) {\n"
            "            TLRPC.Message m = messages.get(i);\n"
            "            if (m != null && m.mentioned && m.id > 0) {\n"
            "                if (ids == null) {\n"
            "                    ids = new java.util.HashSet<>();\n"
            "                }\n"
            "                ids.add(m.id);\n"
            "            }\n"
            "        }\n"
            "        return ids;\n"
            "    }\n"
            "\n"
            "    private void colgramDispatchPlugins(ArrayList<TLRPC.Message> messages) {\n"
            "        colgramDispatchPlugins(messages, null);\n"
            "    }\n"
            "\n"
            "    private void colgramDispatchPlugins(ArrayList<TLRPC.Message> messages, java.util.HashSet<Integer> colgramPreMentionedIds) {\n"
            "        try {",
            "    private void colgramDispatchPlugins(ArrayList<TLRPC.Message> messages) {\n"
            "        try {",
        ],
        "    // COLGRAM_CG65_ANTIPING_DISPATCH_PREMENTION = 1\n"
        "    // COLGRAM_CG65_ANTIPING_DISPATCH_PREMENTION_IDENTITY = 1\n"
        "    private static java.util.Set<TLRPC.Message> colgramSnapshotMentionedIds(ArrayList<TLRPC.Message> messages) {\n"
        "        java.util.Set<TLRPC.Message> set = null;\n"
        "        if (messages == null || messages.isEmpty()) {\n"
        "            return null;\n"
        "        }\n"
        "        for (int i = 0, n = messages.size(); i < n; i++) {\n"
        "            TLRPC.Message m = messages.get(i);\n"
        "            if (m != null && m.mentioned && m.id > 0) {\n"
        "                if (set == null) {\n"
        "                    set = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());\n"
        "                }\n"
        "                set.add(m);\n"
        "            }\n"
        "        }\n"
        "        return set;\n"
        "    }\n"
        "\n"
        "    private void colgramDispatchPlugins(ArrayList<TLRPC.Message> messages) {\n"
        "        colgramDispatchPlugins(messages, null);\n"
        "    }\n"
        "\n"
        "    private void colgramDispatchPlugins(ArrayList<TLRPC.Message> messages, java.util.Set<TLRPC.Message> colgramPreMentionedIds) {\n"
        "        try {",
        "MessagesStorage.colgramDispatchPlugins add pre-stripped mentioned snapshot (CG65)",
        marker="COLGRAM_CG65_ANTIPING_DISPATCH_PREMENTION_IDENTITY = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "                // colgram-cg61-cap-muted-spam-dispatch\n"
            "                boolean colgramWasMentioned = colgramMessage.mentioned\n"
            "                        || (colgramPreMentionedIds != null && colgramPreMentionedIds.contains(colgramMessage.id));\n"
            "                if (colgramDispatched >= 10 && !colgramWasMentioned) {",
            "                // colgram-cg61-cap-muted-spam-dispatch\n"
            "                if (colgramDispatched >= 10 && !colgramMessage.mentioned) {",
        ],
        "                // colgram-cg61-cap-muted-spam-dispatch\n"
        "                boolean colgramWasMentioned = colgramMessage.mentioned\n"
        "                        || (colgramPreMentionedIds != null && colgramPreMentionedIds.contains(colgramMessage));\n"
        "                if (colgramDispatched >= 10 && !colgramWasMentioned) {",
        "MessagesStorage.colgramDispatchPlugins honor pre-stripped mentioned flag (CG65)",
        marker="colgramPreMentionedIds.contains(colgramMessage));",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "        if (useQueue) {\n"
            "            storageQueue.postRunnable(() -> {\n"
            "                if (colgramIncoming) {\n"
            "                    java.util.HashSet<Integer> colgramPreMentioned = colgramSnapshotMentionedIds(messages);\n"
            "                    colgramPreFilterSpamMentions(messages);\n"
            "                    colgramDispatchPlugins(messages, colgramPreMentioned);\n"
            "                }\n"
            "                putMessagesInternal(messages, withTransaction, doNotUpdateDialogDate, downloadMask, ifNoLastMessage, mode, threadMessageId);\n"
            "            });\n"
            "        } else {\n"
            "            if (colgramIncoming) {\n"
            "                java.util.HashSet<Integer> colgramPreMentioned = colgramSnapshotMentionedIds(messages);\n"
            "                colgramPreFilterSpamMentions(messages);\n"
            "                colgramDispatchPlugins(messages, colgramPreMentioned);\n"
            "            }\n"
            "            putMessagesInternal(messages, withTransaction, doNotUpdateDialogDate, downloadMask, ifNoLastMessage, mode, threadMessageId);\n"
            "        }",
            "        if (useQueue) {\n"
            "            storageQueue.postRunnable(() -> {\n"
            "                if (colgramIncoming) {\n"
            "                    colgramPreFilterSpamMentions(messages);\n"
            "                    colgramDispatchPlugins(messages);\n"
            "                }\n"
            "                putMessagesInternal(messages, withTransaction, doNotUpdateDialogDate, downloadMask, ifNoLastMessage, mode, threadMessageId);\n"
            "            });\n"
            "        } else {\n"
            "            if (colgramIncoming) {\n"
            "                colgramPreFilterSpamMentions(messages);\n"
            "                colgramDispatchPlugins(messages);\n"
            "            }\n"
            "            putMessagesInternal(messages, withTransaction, doNotUpdateDialogDate, downloadMask, ifNoLastMessage, mode, threadMessageId);\n"
            "        }",
        ],
        "        if (useQueue) {\n"
        "            storageQueue.postRunnable(() -> {\n"
        "                if (colgramIncoming) {\n"
        "                    java.util.Set<TLRPC.Message> colgramPreMentioned = colgramSnapshotMentionedIds(messages);\n"
        "                    colgramPreFilterSpamMentions(messages);\n"
        "                    colgramDispatchPlugins(messages, colgramPreMentioned);\n"
        "                }\n"
        "                putMessagesInternal(messages, withTransaction, doNotUpdateDialogDate, downloadMask, ifNoLastMessage, mode, threadMessageId);\n"
        "            });\n"
        "        } else {\n"
        "            if (colgramIncoming) {\n"
        "                java.util.Set<TLRPC.Message> colgramPreMentioned = colgramSnapshotMentionedIds(messages);\n"
        "                colgramPreFilterSpamMentions(messages);\n"
        "                colgramDispatchPlugins(messages, colgramPreMentioned);\n"
        "            }\n"
        "            putMessagesInternal(messages, withTransaction, doNotUpdateDialogDate, downloadMask, ifNoLastMessage, mode, threadMessageId);\n"
        "        }",
        "MessagesStorage.putMessages preserve pre-stripped mentioned snapshot (CG65)",
        marker="java.util.Set<TLRPC.Message> colgramPreMentioned = colgramSnapshotMentionedIds(messages);",
        eol_patch_fn=eol_patch_fn,
    )

    # P0-3: Always clamp local mention state in putDialogsInternal even when Ghost Read is OFF.
    changed |= _patch_once(
        path,
        [
            "                        } else if (org.colgram.core.ColgramConfig.isGhostReadEnabled()\n"
            "                                && org.colgram.core.ColgramLocalReadStore.hasLocalMentionState(ApplicationLoader.applicationContext, currentAccount, dialog.id)) {",
        ],
        "                        // COLGRAM_CG65_ANTIPING_PUT_DIALOGS_MENTION_CLAMP = 1\n"
        "                        } else if (org.colgram.core.ColgramLocalReadStore.hasLocalMentionState(ApplicationLoader.applicationContext, currentAccount, dialog.id)) {",
        "MessagesStorage.putDialogsInternal clamp mention state regardless of Ghost Read (CG65 P0-3)",
        marker="COLGRAM_CG65_ANTIPING_PUT_DIALOGS_MENTION_CLAMP = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # P1-1: Guard markMentionMessageAsRead SQL decrement so already-stripped/read mentions never double-decrement.
    changed |= _patch_once(
        path,
        [
            "                database.executeFast(String.format(Locale.US, \"UPDATE messages_v2 SET read_state = read_state | 2 WHERE mid = %d AND uid = %d\", messageId, dialogId)).stepThis().dispose();\n"
            "                cursor = database.queryFinalized(\"SELECT unread_count_i FROM dialogs WHERE did = \" + did);\n"
            "                int old_mentions_count = 0;\n"
            "                if (cursor.next()) {\n"
            "                    old_mentions_count = Math.max(0, cursor.intValue(0) - 1);\n"
            "                }\n"
            "                cursor.dispose();\n"
            "                cursor = null;\n"
            "                database.executeFast(String.format(Locale.US, \"UPDATE dialogs SET unread_count_i = %d WHERE did = %d\", old_mentions_count, did)).stepThis().dispose();\n"
            "                LongSparseIntArray sparseArray = new LongSparseIntArray(1);\n"
            "                sparseArray.put(did, old_mentions_count);\n"
            "                if (old_mentions_count == 0) {\n"
            "                    updateFiltersReadCounter(null, sparseArray, true);\n"
            "                }\n"
            "                getMessagesController().processDialogsUpdateRead(null, sparseArray);\n"
            "\n"
            "                database.executeFast(String.format(Locale.US, \"UPDATE messages_topics SET read_state = read_state | 2 WHERE mid = %d AND uid = %d\", messageId, dialogId)).stepThis().dispose();\n"
            "                cursor = database.queryFinalized(String.format(Locale.US, \"SELECT data FROM messages_topics WHERE mid = %d AND uid = %d\", messageId, dialogId));\n"
            "                long topicId = 0;\n"
            "                while (cursor.next()) {\n"
            "                    NativeByteBuffer data = cursor.byteBufferValue(0);\n"
            "                    if (data != null) {\n"
            "                        TLRPC.Message message = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);\n"
            "                        data.reuse();\n"
            "                        topicId = MessageObject.getTopicId(currentAccount, message, getForumTypeFlags(dialogId));\n"
            "                    }\n"
            "                }\n"
            "                cursor.dispose();\n"
            "                cursor = null;\n"
            "\n"
            "                if (topicId != 0) {\n"
            "                    int topicMentionsCount = 0;\n"
            "                    cursor = database.queryFinalized(String.format(Locale.US, \"SELECT unread_mentions FROM topics WHERE did = %d AND topic_id = %d\", did, topicId));\n"
            "                    if (cursor.next()) {\n"
            "                        topicMentionsCount = Math.max(0, cursor.intValue(0) - 1);\n"
            "                    }\n"
            "                    cursor.dispose();\n"
            "                    cursor = null;\n"
            "\n"
            "                    database.executeFast(String.format(Locale.US, \"UPDATE topics SET unread_mentions = %d WHERE did = %d AND topic_id = %d\",topicMentionsCount, dialogId, topicId)).stepThis().dispose();\n"
            "\n"
            "                    getMessagesController().getTopicsController().updateMentionsUnread(dialogId, topicId, topicMentionsCount);\n"
            "                }",
        ],
        "                // COLGRAM_CG65_ANTIPING_MARK_MENTION_GUARD = 1\n"
        "                // COLGRAM_CG65_ANTIPING_MARK_MENTION_GUARD_TOPICS = 1\n"
        "                boolean colgramWasUnreadMention = false;\n"
        "                cursor = database.queryFinalized(String.format(Locale.US, \"SELECT 1 FROM messages_v2 WHERE mid = %d AND uid = %d AND mention = 1 AND (read_state & 2) = 0 LIMIT 1\", messageId, dialogId));\n"
        "                if (cursor.next()) {\n"
        "                    colgramWasUnreadMention = true;\n"
        "                }\n"
        "                cursor.dispose();\n"
        "                cursor = null;\n"
        "                if (!colgramWasUnreadMention) {\n"
        "                    cursor = database.queryFinalized(String.format(Locale.US, \"SELECT 1 FROM messages_topics WHERE mid = %d AND uid = %d AND mention = 1 AND (read_state & 2) = 0 LIMIT 1\", messageId, dialogId));\n"
        "                    if (cursor.next()) {\n"
        "                        colgramWasUnreadMention = true;\n"
        "                    }\n"
        "                    cursor.dispose();\n"
        "                    cursor = null;\n"
        "                }\n"
        "                database.executeFast(String.format(Locale.US, \"UPDATE messages_v2 SET read_state = read_state | 2 WHERE mid = %d AND uid = %d\", messageId, dialogId)).stepThis().dispose();\n"
        "                if (colgramWasUnreadMention) {\n"
        "                    cursor = database.queryFinalized(\"SELECT unread_count_i FROM dialogs WHERE did = \" + did);\n"
        "                    int old_mentions_count = 0;\n"
        "                    if (cursor.next()) {\n"
        "                        old_mentions_count = Math.max(0, cursor.intValue(0) - 1);\n"
        "                    }\n"
        "                    cursor.dispose();\n"
        "                    cursor = null;\n"
        "                    database.executeFast(String.format(Locale.US, \"UPDATE dialogs SET unread_count_i = %d WHERE did = %d\", old_mentions_count, did)).stepThis().dispose();\n"
        "                    LongSparseIntArray sparseArray = new LongSparseIntArray(1);\n"
        "                    sparseArray.put(did, old_mentions_count);\n"
        "                    if (old_mentions_count == 0) {\n"
        "                        updateFiltersReadCounter(null, sparseArray, true);\n"
        "                    }\n"
        "                    getMessagesController().processDialogsUpdateRead(null, sparseArray);\n"
        "                }\n"
        "\n"
        "                database.executeFast(String.format(Locale.US, \"UPDATE messages_topics SET read_state = read_state | 2 WHERE mid = %d AND uid = %d\", messageId, dialogId)).stepThis().dispose();\n"
        "                if (colgramWasUnreadMention) {\n"
        "                    cursor = database.queryFinalized(String.format(Locale.US, \"SELECT data FROM messages_topics WHERE mid = %d AND uid = %d\", messageId, dialogId));\n"
        "                    long topicId = 0;\n"
        "                    while (cursor.next()) {\n"
        "                        NativeByteBuffer data = cursor.byteBufferValue(0);\n"
        "                        if (data != null) {\n"
        "                            TLRPC.Message message = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);\n"
        "                            data.reuse();\n"
        "                            topicId = MessageObject.getTopicId(currentAccount, message, getForumTypeFlags(dialogId));\n"
        "                        }\n"
        "                    }\n"
        "                    cursor.dispose();\n"
        "                    cursor = null;\n"
        "\n"
        "                    if (topicId != 0) {\n"
        "                        int topicMentionsCount = 0;\n"
        "                        cursor = database.queryFinalized(String.format(Locale.US, \"SELECT unread_mentions FROM topics WHERE did = %d AND topic_id = %d\", did, topicId));\n"
        "                        if (cursor.next()) {\n"
        "                            topicMentionsCount = Math.max(0, cursor.intValue(0) - 1);\n"
        "                        }\n"
        "                        cursor.dispose();\n"
        "                        cursor = null;\n"
        "\n"
        "                        database.executeFast(String.format(Locale.US, \"UPDATE topics SET unread_mentions = %d WHERE did = %d AND topic_id = %d\",topicMentionsCount, dialogId, topicId)).stepThis().dispose();\n"
        "\n"
        "                        getMessagesController().getTopicsController().updateMentionsUnread(dialogId, topicId, topicMentionsCount);\n"
        "                    }\n"
        "                }",
        "MessagesStorage.markMentionMessageAsRead guard decrement on unread mention row in messages_v2 or messages_topics (CG65 P1-1/P2-3)",
        marker="COLGRAM_CG65_ANTIPING_MARK_MENTION_GUARD_TOPICS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # P1-5: Fast-skip in colgramPreFilterSpamMentions must recognize fullwidth '＠' ('\uff20').
    changed |= _patch_once(
        path,
        [
            "                            if (!colgramMaybePing && m.message != null && m.message.indexOf('@') >= 0) {\n"
            "                                colgramMaybePing = true;\n"
            "                            }",
        ],
        "                            // COLGRAM_CG65_ANTIPING_PREFILTER_FULLWIDTH_AT = 1\n"
        "                            if (!colgramMaybePing && m.message != null\n"
        "                                    && (m.message.indexOf('@') >= 0 || m.message.indexOf('\\uff20') >= 0)) {\n"
        "                                colgramMaybePing = true;\n"
        "                            }",
        "MessagesStorage.colgramPreFilterSpamMentions recognize fullwidth '@' (CG65 P1-5)",
        marker="m.message.indexOf('\\uff20') >= 0",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "                            topic.unread_mentions_count = cursor.intValue(5);",
        ],
        "                            topic.unread_mentions_count = cursor.intValue(5);\n"
        "                            // COLGRAM_CG68_ANTIPING_LOAD_TOPICS_CLAMP = 1\n"
        "                            if (topic.unread_mentions_count > 0\n"
        "                                    && org.colgram.core.ColgramLocalReadStore.hasLocalMentionState(ApplicationLoader.applicationContext, currentAccount, dialogId)) {\n"
        "                                topic.unread_mentions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
        "                                        ApplicationLoader.applicationContext, currentAccount, dialogId,\n"
        "                                        topic.unread_mentions_count, topic.top_message, -1, true);\n"
        "                            }",
        "MessagesStorage.loadTopics clamp unread_mentions_count (CG68)",
        marker="COLGRAM_CG68_ANTIPING_LOAD_TOPICS_CLAMP = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def _patch_messages_controller(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger",
        "MessagesController.java",
    )
    changed = False

    changed |= _patch_once(
        path,
        [
            "                            getMessagesStorage().overwriteChannel(channelId, (TLRPC.TL_updates_channelDifferenceTooLong) res, newDialogType, () -> AndroidUtilities.runOnUIThread(() -> {\n"
            "                                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.onReceivedChannelDifference, channelId);\n"
            "                                ColgramNativeColemailerBridge.reconcileChannelMentionsAfterTooLong(currentAccount, channelId, dialogs_dict.get(-channelId));\n"
            "                            }));",
        ],
        "                            final TLRPC.Dialog colgramTooLongDialog = ((TLRPC.TL_updates_channelDifferenceTooLong) res).dialog;\n"
        "                            getMessagesStorage().overwriteChannel(channelId, (TLRPC.TL_updates_channelDifferenceTooLong) res, newDialogType, () -> AndroidUtilities.runOnUIThread(() -> {\n"
        "                                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.onReceivedChannelDifference, channelId);\n"
        "                                // COLGRAM_CG65_ANTIPING_TOOLONG_DLG = 1\n"
        "                                ColgramNativeColemailerBridge.reconcileChannelMentionsAfterTooLong(currentAccount, channelId, colgramTooLongDialog != null ? colgramTooLongDialog : dialogs_dict.get(-channelId));\n"
        "                            }));",
        "MessagesController.channelDifferenceTooLong pass fresh res.dialog (CG65)",
        marker="COLGRAM_CG65_ANTIPING_TOOLONG_DLG = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "                                if (!res.dialogs.isEmpty()) {\n"
            "                                    TLRPC.Dialog dialog = res.dialogs.get(0);\n"
            "                                    colgramPeerDialogRef.set(dialog);\n"
            "                                    dialogs_read_inbox_max.put(dialogId, dialog.read_inbox_max_id);\n"
            "                                    dialogs_read_outbox_max.put(dialogId, dialog.read_outbox_max_id);",
        ],
        "                                if (!res.dialogs.isEmpty()) {\n"
        "                                    TLRPC.Dialog dialog = res.dialogs.get(0);\n"
        "                                    // COLGRAM_CG65_ANTIPING_PEER_DIALOG_CLAMP = 1\n"
        "                                    colgramClampDialogLocalRead(dialog);\n"
        "                                    if (dialog.unread_mentions_count > 0) {\n"
        "                                        ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, dialog);\n"
        "                                    }\n"
        "                                    colgramPeerDialogRef.set(dialog);\n"
        "                                    dialogs_read_inbox_max.put(dialogId, dialog.read_inbox_max_id);\n"
        "                                    dialogs_read_outbox_max.put(dialogId, dialog.read_outbox_max_id);",
        "MessagesController.colgramParallelPeerDialogs clamp and reconcile (CG65)",
        marker="COLGRAM_CG65_ANTIPING_PEER_DIALOG_CLAMP = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "                            if (colgramMergedDlg != null) {\n"
            "                                colgramResolvedLastMsgId = colgramMergedDlg.top_message;\n"
            "                                colgramResolvedUnread = colgramMergedDlg.unread_count;\n"
            "                                colgramResolvedMentions = colgramMergedDlg.unread_mentions_count;\n"
            "                            }",
        ],
        "                            if (colgramMergedDlg != null) {\n"
        "                                // COLGRAM_CG65_ANTIPING_MERGED_DLG_CLAMP = 1\n"
        "                                colgramClampDialogLocalRead(colgramMergedDlg);\n"
        "                                colgramResolvedLastMsgId = colgramMergedDlg.top_message;\n"
        "                                colgramResolvedUnread = colgramMergedDlg.unread_count;\n"
        "                                colgramResolvedMentions = colgramMergedDlg.unread_mentions_count;\n"
        "                            }",
        "MessagesController.colgramParallelPeerDialogs clamp merged dialog (CG65)",
        marker="COLGRAM_CG65_ANTIPING_MERGED_DLG_CLAMP = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "                if (dialogsRes.dialogs != null) {\n"
            "                    // COLGRAM_CG65_ANTIPING_LOADED_DIALOGS_RECONCILE = 1\n"
            "                    int colgramMentionsReconciled = 0;\n"
            "                    for (int i = 0; i < dialogsRes.dialogs.size(); i++) {\n"
            "                        final TLRPC.Dialog colgramDlg = dialogsRes.dialogs.get(i);\n"
            "                        final long dialogId = colgramDlg.id;\n"
            "                        if (isForum(dialogId) || isMonoForumWithManageRights(dialogId)) {\n"
            "                            topicsController.preloadTopics(-dialogId);\n"
            "                        }\n"
            "                        if (colgramMentionsReconciled < 4 && dialogId < 0L && colgramDlg.unread_mentions_count > 0) {\n"
            "                            colgramMentionsReconciled++;\n"
            "                            ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, colgramDlg);\n"
            "                        }\n"
            "                    }\n"
            "                }",
            "                if (dialogsRes.dialogs != null) {\n"
            "                    for (int i = 0; i < dialogsRes.dialogs.size(); i++) {\n"
            "                        final long dialogId = dialogsRes.dialogs.get(i).id;\n"
            "                        if (isForum(dialogId) || isMonoForumWithManageRights(dialogId)) {\n"
            "                            topicsController.preloadTopics(-dialogId);\n"
            "                        }\n"
            "                    }\n"
            "                }",
        ],
        "                if (dialogsRes.dialogs != null) {\n"
        "                    // COLGRAM_CG65_ANTIPING_LOADED_DIALOGS_RECONCILE = 1\n"
        "                    // COLGRAM_CG65_ANTIPING_LOADED_DIALOGS_RECONCILE_V2 = 1\n"
        "                    int colgramMentionsReconciled = 0;\n"
        "                    for (int i = 0; i < dialogsRes.dialogs.size(); i++) {\n"
        "                        final TLRPC.Dialog colgramDlg = dialogsRes.dialogs.get(i);\n"
        "                        final long dialogId = colgramDlg.id;\n"
        "                        if (isForum(dialogId) || isMonoForumWithManageRights(dialogId)) {\n"
        "                            topicsController.preloadTopics(-dialogId);\n"
        "                        }\n"
        "                        if (colgramMentionsReconciled < 12 && dialogId < 0L && colgramDlg.unread_mentions_count > 0) {\n"
        "                            colgramMentionsReconciled++;\n"
        "                            ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, colgramDlg);\n"
        "                        }\n"
        "                    }\n"
        "                }",
        "MessagesController.processLoadedDialogs bounded mention reconcile (CG65 P0-5)",
        marker="COLGRAM_CG65_ANTIPING_LOADED_DIALOGS_RECONCILE_V2 = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "            getFileLoader().checkMediaExistance(newMessages);\n"
            "\n"
            "            for (int a = 0; a < dialogsRes.dialogs.size(); a++) {",
        ],
        "            getFileLoader().checkMediaExistance(newMessages);\n"
        "\n"
        "            // COLGRAM_CG65_ANTIPING_DIALOGS_UPDATE_COUNTER = 1\n"
        "            int colgramUpdateMentionsReconciled = 0;\n"
        "            for (int a = 0; a < dialogsRes.dialogs.size(); a++) {",
        "MessagesController.processDialogsUpdate declare reconciled counter (CG65 P0-5)",
        marker="COLGRAM_CG65_ANTIPING_DIALOGS_UPDATE_COUNTER = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "                // colgram-cg34-process-dialogs-update-clamp\n"
            "                colgramClampDialogLocalRead(d);\n"
            "                // COLGRAM_CG65_ANTIPING_DIALOGS_UPDATE_RECONCILE = 1\n"
            "                if (d.id < 0L && d.unread_mentions_count > 0 && a < 4) {\n"
            "                    ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, d);\n"
            "                }\n"
            "                new_dialogs_dict.put(d.id, d);",
            "                // colgram-cg34-process-dialogs-update-clamp\n"
            "                colgramClampDialogLocalRead(d);\n"
            "                new_dialogs_dict.put(d.id, d);",
        ],
        "                // colgram-cg34-process-dialogs-update-clamp\n"
        "                colgramClampDialogLocalRead(d);\n"
        "                // COLGRAM_CG65_ANTIPING_DIALOGS_UPDATE_RECONCILE = 1\n"
        "                // COLGRAM_CG65_ANTIPING_DIALOGS_UPDATE_RECONCILE_V2 = 1\n"
        "                if (colgramUpdateMentionsReconciled < 12 && d.id < 0L && d.unread_mentions_count > 0) {\n"
        "                    colgramUpdateMentionsReconciled++;\n"
        "                    ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, d);\n"
        "                }\n"
        "                new_dialogs_dict.put(d.id, d);",
        "MessagesController.processDialogsUpdate bounded mention reconcile using dedicated counter (CG65 P0-5)",
        marker="COLGRAM_CG65_ANTIPING_DIALOGS_UPDATE_RECONCILE_V2 = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "                boolean firstIsFolder = !newPinnedDialogs.isEmpty() && newPinnedDialogs.get(0) instanceof TLRPC.TL_dialogFolder;\n"
            "                for (int a = 0, N = newPinnedDialogs.size(); a < N; a++) {",
        ],
        "                boolean firstIsFolder = !newPinnedDialogs.isEmpty() && newPinnedDialogs.get(0) instanceof TLRPC.TL_dialogFolder;\n"
        "                // COLGRAM_CG65_ANTIPING_PINNED_COUNTER = 1\n"
        "                int colgramPinnedMentionsReconciled = 0;\n"
        "                for (int a = 0, N = newPinnedDialogs.size(); a < N; a++) {",
        "MessagesController.loadPinnedDialogs declare reconciled counter (CG65 P0-5)",
        marker="COLGRAM_CG65_ANTIPING_PINNED_COUNTER = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "                    colgramClampDialogLocalRead(d);\n"
            "                    // COLGRAM_CG65_ANTIPING_PINNED_RECONCILE = 1\n"
            "                    if (d.id < 0L && d.unread_mentions_count > 0 && a < 4) {\n"
            "                        ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, d);\n"
            "                    }\n"
            "                    Integer value = dialogs_read_inbox_max.get(d.id);",
            "                    colgramClampDialogLocalRead(d);\n"
            "                    Integer value = dialogs_read_inbox_max.get(d.id);",
        ],
        "                    colgramClampDialogLocalRead(d);\n"
        "                    // COLGRAM_CG65_ANTIPING_PINNED_RECONCILE = 1\n"
        "                    // COLGRAM_CG65_ANTIPING_PINNED_RECONCILE_V2 = 1\n"
        "                    if (colgramPinnedMentionsReconciled < 12 && d.id < 0L && d.unread_mentions_count > 0) {\n"
        "                        colgramPinnedMentionsReconciled++;\n"
        "                        ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, d);\n"
        "                    }\n"
        "                    Integer value = dialogs_read_inbox_max.get(d.id);",
        "MessagesController.loadPinnedDialogs bounded mention reconcile using dedicated counter (CG65 P0-5)",
        marker="COLGRAM_CG65_ANTIPING_PINNED_RECONCILE_V2 = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "                int newCount;\n"
            "                if (res.count != 0) {\n"
            "                    newCount = res.count;\n"
            "                } else {\n"
            "                    newCount = res.messages.size();\n"
            "                }\n"
            "                // COLGRAM_CG65_ANTIPING_RELOAD_MENTIONS_CLAMP = 1\n"
            "                long colgramMentDid = -peer.channel_id;\n"
            "                TLRPC.Dialog colgramMentDlg = dialogs_dict.get(colgramMentDid);\n"
            "                int colgramTopMsg = colgramMentDlg != null ? colgramMentDlg.top_message : 0;\n"
            "                newCount = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
            "                        ApplicationLoader.applicationContext, currentAccount, colgramMentDid,\n"
            "                        newCount, colgramTopMsg, -1, true);\n"
            "                getMessagesStorage().resetMentionsCount(colgramMentDid, 0, newCount);\n"
            "                if (newCount > 0 && peer.channel_id > 0L) {\n"
            "                    TLRPC.Dialog colgramReconcileDlg = colgramMentDlg != null ? colgramMentDlg : new TLRPC.TL_dialog();\n"
            "                    if (colgramMentDlg == null) {\n"
            "                        colgramReconcileDlg.id = colgramMentDid;\n"
            "                        colgramReconcileDlg.unread_mentions_count = newCount;\n"
            "                    }\n"
            "                    ColgramNativeColemailerBridge.reconcileChannelMentionsAfterTooLong(currentAccount, peer.channel_id, colgramReconcileDlg);\n"
            "                }",
            "                int newCount;\n"
            "                if (res.count != 0) {\n"
            "                    newCount = res.count;\n"
            "                } else {\n"
            "                    newCount = res.messages.size();\n"
            "                }\n"
            "                getMessagesStorage().resetMentionsCount(-peer.channel_id, 0, newCount);",
        ],
        "                int newCount;\n"
        "                if (res.count != 0) {\n"
        "                    newCount = res.count;\n"
        "                } else {\n"
        "                    newCount = res.messages != null ? res.messages.size() : 0;\n"
        "                }\n"
        "                // COLGRAM_CG65_ANTIPING_RELOAD_MENTIONS_CLAMP = 1\n"
        "                // COLGRAM_CG65_ANTIPING_RELOAD_MENTIONS_BASIC_GROUPS = 1\n"
        "                // COLGRAM_CG65_ANTIPING_RELOAD_MENTIONS_FRESH_COUNT = 1\n"
        "                long colgramMentDid = peer.channel_id != 0L ? -peer.channel_id : (peer.chat_id != 0L ? -peer.chat_id : peer.user_id);\n"
        "                if (colgramMentDid != 0L) {\n"
        "                    TLRPC.Dialog colgramMentDlg = dialogs_dict.get(colgramMentDid);\n"
        "                    int colgramTopMsg = colgramMentDlg != null ? colgramMentDlg.top_message : 0;\n"
        "                    newCount = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
        "                            ApplicationLoader.applicationContext, currentAccount, colgramMentDid,\n"
        "                            newCount, colgramTopMsg, -1, true);\n"
        "                    getMessagesStorage().resetMentionsCount(colgramMentDid, 0, newCount);\n"
        "                    if (newCount > 0 && colgramMentDid < 0L) {\n"
        "                        TLRPC.Dialog colgramReconcileDlg = new TLRPC.TL_dialog();\n"
        "                        colgramReconcileDlg.id = colgramMentDid;\n"
        "                        colgramReconcileDlg.unread_mentions_count = newCount;\n"
        "                        colgramReconcileDlg.top_message = colgramTopMsg;\n"
        "                        ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, colgramReconcileDlg);\n"
        "                    }\n"
        "                }",
        "MessagesController.reloadMentionsCountForChannel clamp and reconcile basic groups with fresh count (CG65 P0-5/P2-4)",
        marker="COLGRAM_CG65_ANTIPING_RELOAD_MENTIONS_FRESH_COUNT = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "                    boolean isDialogCreated = createdDialogIds.contains(message.dialog_id);\n"
            "                    MessageObject obj = new MessageObject(currentAccount, message, usersDict, chatsDict, isDialogCreated, isDialogCreated);",
        ],
        "                    // COLGRAM_CG65_ANTIPING_PROCESS_UPDATE_PREFILTER = 1\n"
        "                    if (!message.out && !message.post && message.dialog_id < 0L) {\n"
        "                        ColgramNativeColemailerBridge.preFilterIncomingMessagesWithChats(\n"
        "                                currentAccount, java.util.Collections.singletonList(message), chatsDict);\n"
        "                    }\n"
        "                    boolean isDialogCreated = createdDialogIds.contains(message.dialog_id);\n"
        "                    MessageObject obj = new MessageObject(currentAccount, message, usersDict, chatsDict, isDialogCreated, isDialogCreated);",
        "MessagesController.processUpdateArray pre-filter with chatsDict before MessageObject (CG65)",
        marker="COLGRAM_CG65_ANTIPING_PROCESS_UPDATE_PREFILTER = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "                    // COLGRAM_CG65_ANTIPING_PROCESS_UPDATE_PREFILTER = 1\n"
            "                    if (!message.out && !message.post && message.dialog_id < 0L) {\n"
            "                        ColgramNativeColemailerBridge.preFilterIncomingMessagesWithChats(\n"
            "                                currentAccount, java.util.Collections.singletonList(message), chatsDict);\n"
            "                    }",
        ],
        "                    // COLGRAM_CG65_ANTIPING_PROCESS_UPDATE_PREFILTER = 1\n"
        "                    // COLGRAM_CG68_ANTIPING_USERS_UPDATE = 1\n"
        "                    if (!message.out && !message.post && message.dialog_id < 0L) {\n"
        "                        ColgramNativeColemailerBridge.preFilterIncomingMessagesWithChatsAndUsers(\n"
        "                                currentAccount, java.util.Collections.singletonList(message), chatsDict, usersDict);\n"
        "                    }",
        "MessagesController.processUpdateArray upgrade pre-filter to pass usersDict (CG68)",
        marker="COLGRAM_CG68_ANTIPING_USERS_UPDATE = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # P0-1: Always persist local all-mentions watermark under Ghost Read even during allowSpamMentionClear.
    changed |= _patch_once(
        path,
        [
            "        getMessagesStorage().resetMentionsCount(dialogId, topicId, 0);\n"
            "        if (org.colgram.core.ColgramHookHandler.shouldPreventReadReceipt(dialogId)) {\n"
            "            // colgram-cg34-persist-all-mentions-read\n"
            "            if (topicId == 0) {\n"
            "                TLRPC.Dialog md = dialogs_dict.get(dialogId);\n"
            "                int upTo = (md != null && md.top_message > 0) ? md.top_message : Integer.MAX_VALUE;\n"
            "                org.colgram.core.ColgramLocalReadStore.recordAllMentionsRead(ApplicationLoader.applicationContext, currentAccount, dialogId, upTo);\n"
            "            }\n"
            "            return;\n"
            "        }",
        ],
        "        getMessagesStorage().resetMentionsCount(dialogId, topicId, 0);\n"
        "        // COLGRAM_CG65_ANTIPING_MARK_MENTIONS_LOCAL = 1\n"
        "        // COLGRAM_CG65_ANTIPING_MARK_MENTIONS_NO_MAX_WM = 1\n"
        "        final boolean colgramPreventRead = org.colgram.core.ColgramHookHandler.shouldPreventReadReceipt(dialogId);\n"
        "        final boolean colgramAllowSpamMentionClear = org.colgram.core.ColgramGhostMode.isAllowingSpamMentionClear();\n"
        "        if (colgramPreventRead || (colgramAllowSpamMentionClear && org.colgram.core.ColgramConfig.isGhostReadEnabled())) {\n"
        "            // colgram-cg34-persist-all-mentions-read\n"
        "            if (topicId == 0) {\n"
        "                TLRPC.Dialog md = dialogs_dict.get(dialogId);\n"
        "                if (md != null && md.top_message > 0) {\n"
        "                    org.colgram.core.ColgramLocalReadStore.recordAllMentionsRead(ApplicationLoader.applicationContext, currentAccount, dialogId, md.top_message);\n"
        "                } else if (colgramPreventRead && !colgramAllowSpamMentionClear) {\n"
        "                    org.colgram.core.ColgramLocalReadStore.recordAllMentionsRead(ApplicationLoader.applicationContext, currentAccount, dialogId, Integer.MAX_VALUE);\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        if (colgramPreventRead) {\n"
        "            return;\n"
        "        }",
        "MessagesController.markMentionsAsRead avoid Integer.MAX_VALUE watermark on spam mention clear (CG65 P0-1/P1-2)",
        marker="COLGRAM_CG65_ANTIPING_MARK_MENTIONS_NO_MAX_WM = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # CG68: Advance PTS when markMentionsAsRead receives TL_messages_affectedHistory
    changed |= _patch_once(
        path,
        [
            "        if (topicId != 0) {\n"
            "            req.top_msg_id = (int) topicId;\n"
            "            req.flags |= 1;\n"
            "        }\n"
            "        getConnectionsManager().sendRequest(req, null);",
        ],
        "        if (topicId != 0) {\n"
        "            req.top_msg_id = (int) topicId;\n"
        "            req.flags |= 1;\n"
        "        }\n"
        "        // COLGRAM_CG68_MARK_MENTIONS_PTS = 1\n"
        "        getConnectionsManager().sendRequest(req, (mResp, mErr) -> {\n"
        "            if (mErr == null && mResp instanceof TLRPC.TL_messages_affectedHistory) {\n"
        "                final TLRPC.TL_messages_affectedHistory ah = (TLRPC.TL_messages_affectedHistory) mResp;\n"
        "                if (ah.pts > 0) {\n"
        "                    Utilities.stageQueue.postRunnable(() -> processNewDifferenceParams(-1, ah.pts, -1, ah.pts_count));\n"
        "                }\n"
        "            }\n"
        "        });",
        "MessagesController.markMentionsAsRead propagate affectedHistory PTS (CG68)",
        marker="COLGRAM_CG68_MARK_MENTIONS_PTS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # P0-3: Clamp unread_mentions_count even when Ghost Read is OFF (keep regular read_inbox_max Ghost-gated).
    changed |= _patch_once(
        path,
        [
            "        if (d.unread_mentions_count <= 0) {\n"
            "            org.colgram.core.ColgramLocalReadStore.clearMentionsIfCaughtUp(ApplicationLoader.applicationContext, currentAccount, d.id, 0);\n"
            "        } else if (org.colgram.core.ColgramLocalReadStore.hasLocalMentionState(ApplicationLoader.applicationContext, currentAccount, d.id)) {\n"
            "            if (!colgramGhostOn) {\n"
            "                colgramFlushPendingLocalReadsIfGhostOff();\n"
            "            } else {\n"
            "                d.unread_mentions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
            "                        ApplicationLoader.applicationContext, currentAccount, d.id,\n"
            "                        d.unread_mentions_count, d.top_message, -1, true);\n"
            "            }\n"
            "        }",
        ],
        "        if (d.unread_mentions_count <= 0) {\n"
        "            org.colgram.core.ColgramLocalReadStore.clearMentionsIfCaughtUp(ApplicationLoader.applicationContext, currentAccount, d.id, 0);\n"
        "        } else if (org.colgram.core.ColgramLocalReadStore.hasLocalMentionState(ApplicationLoader.applicationContext, currentAccount, d.id)) {\n"
        "            // COLGRAM_CG65_ANTIPING_CLAMP_MENTIONS_ALWAYS = 1\n"
        "            d.unread_mentions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
        "                    ApplicationLoader.applicationContext, currentAccount, d.id,\n"
        "                    d.unread_mentions_count, d.top_message, -1, true);\n"
        "            if (!colgramGhostOn) {\n"
        "                colgramFlushPendingLocalReadsIfGhostOff();\n"
        "            }\n"
        "        }",
        "MessagesController.colgramClampDialogLocalRead always clamp mention state (CG65 P0-3)",
        marker="COLGRAM_CG65_ANTIPING_CLAMP_MENTIONS_ALWAYS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # P1-2: Pass chats map from res.chats in getChannelDifference before async putChats() runs.
    changed |= _patch_once(
        path,
        [
            "                                colgramRecordObservedFromMessages(res.new_messages);\n"
            "                                ColgramNativeColemailerBridge.preFilterIncomingMessages(currentAccount, res.new_messages);",
        ],
        "                                colgramRecordObservedFromMessages(res.new_messages);\n"
        "                                // COLGRAM_CG65_ANTIPING_CHDIFF_CHATS = 1\n"
        "                                java.util.HashMap<Long, TLRPC.Chat> colgramChDiffChats = null;\n"
        "                                if (res.chats != null && !res.chats.isEmpty()) {\n"
        "                                    colgramChDiffChats = new java.util.HashMap<>(res.chats.size());\n"
        "                                    for (int ci = 0, cn = res.chats.size(); ci < cn; ci++) {\n"
        "                                        TLRPC.Chat c = res.chats.get(ci);\n"
        "                                        if (c != null) {\n"
        "                                            colgramChDiffChats.put(c.id, c);\n"
        "                                        }\n"
        "                                    }\n"
        "                                }\n"
        "                                if (channelFinal != null) {\n"
        "                                    if (colgramChDiffChats == null) {\n"
        "                                        colgramChDiffChats = new java.util.HashMap<>(1);\n"
        "                                    }\n"
        "                                    colgramChDiffChats.putIfAbsent(channelFinal.id, channelFinal);\n"
        "                                }\n"
        "                                ColgramNativeColemailerBridge.preFilterIncomingMessagesWithChats(currentAccount, res.new_messages, colgramChDiffChats);",
        "MessagesController.getChannelDifference pass chats map to preFilterIncomingMessagesWithChats (CG65 P1-2)",
        marker="COLGRAM_CG65_ANTIPING_CHDIFF_CHATS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "                                ColgramNativeColemailerBridge.preFilterIncomingMessagesWithChats(currentAccount, res.new_messages, colgramChDiffChats);",
        ],
        "                                // COLGRAM_CG68_ANTIPING_CHDIFF_USERS = 1\n"
        "                                java.util.HashMap<Long, TLRPC.User> colgramChDiffUsers = null;\n"
        "                                if (res.users != null && !res.users.isEmpty()) {\n"
        "                                    colgramChDiffUsers = new java.util.HashMap<>(res.users.size());\n"
        "                                    for (int ui = 0, un = res.users.size(); ui < un; ui++) {\n"
        "                                        TLRPC.User u = res.users.get(ui);\n"
        "                                        if (u != null) colgramChDiffUsers.put(u.id, u);\n"
        "                                    }\n"
        "                                }\n"
        "                                ColgramNativeColemailerBridge.preFilterIncomingMessagesWithChatsAndUsers(currentAccount, res.new_messages, colgramChDiffChats, colgramChDiffUsers);",
        "MessagesController.getChannelDifference upgrade to pass chats+users maps (CG68)",
        marker="COLGRAM_CG68_ANTIPING_CHDIFF_USERS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # P1-2: Pass chats map from res.chats in getDifference before async putChats() runs.
    changed |= _patch_once(
        path,
        [
            "                                ArrayList<MessageObject> pushMessages = new ArrayList<>();\n"
            "                                long clientUserId = getUserConfig().getClientUserId();\n"
            "                                for (int a = 0; a < res.new_messages.size(); a++) {",
        ],
        "                                ArrayList<MessageObject> pushMessages = new ArrayList<>();\n"
        "                                // COLGRAM_CG65_ANTIPING_DIFF_CHATS_MAP = 1\n"
        "                                java.util.HashMap<Long, TLRPC.Chat> colgramDiffChatsMap = null;\n"
        "                                if (res.chats != null && !res.chats.isEmpty()) {\n"
        "                                    colgramDiffChatsMap = new java.util.HashMap<>(res.chats.size());\n"
        "                                    for (int ci = 0, cn = res.chats.size(); ci < cn; ci++) {\n"
        "                                        TLRPC.Chat c = res.chats.get(ci);\n"
        "                                        if (c != null) {\n"
        "                                            colgramDiffChatsMap.put(c.id, c);\n"
        "                                        }\n"
        "                                    }\n"
        "                                }\n"
        "                                long clientUserId = getUserConfig().getClientUserId();\n"
        "                                for (int a = 0; a < res.new_messages.size(); a++) {",
        "MessagesController.getDifference build chats map for anti-ping pre-filter (CG65 P1-2)",
        marker="COLGRAM_CG65_ANTIPING_DIFF_CHATS_MAP = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "                                    colgramRecordObservedFromMessage(message);\n"
            "                                    ColgramNativeColemailerBridge.interceptIncomingSpamPing(currentAccount, message);",
        ],
        "                                    colgramRecordObservedFromMessage(message);\n"
        "                                    // COLGRAM_CG65_ANTIPING_DIFF_CHATS_CALL = 1\n"
        "                                    ColgramNativeColemailerBridge.preFilterIncomingMessagesWithChats(\n"
        "                                            currentAccount, java.util.Collections.singletonList(message), colgramDiffChatsMap);",
        "MessagesController.getDifference pass chats map to preFilterIncomingMessagesWithChats (CG65 P1-2)",
        marker="COLGRAM_CG65_ANTIPING_DIFF_CHATS_CALL = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "                                    // COLGRAM_CG65_ANTIPING_DIFF_CHATS_CALL = 1\n"
            "                                    ColgramNativeColemailerBridge.preFilterIncomingMessagesWithChats(\n"
            "                                            currentAccount, java.util.Collections.singletonList(message), colgramDiffChatsMap);",
        ],
        "                                    // COLGRAM_CG65_ANTIPING_DIFF_CHATS_CALL = 1\n"
        "                                    // COLGRAM_CG68_ANTIPING_DIFF_USERS = 1\n"
        "                                    java.util.HashMap<Long, TLRPC.User> colgramDiffUsersMap = null;\n"
        "                                    if (res.users != null && !res.users.isEmpty()) {\n"
        "                                        colgramDiffUsersMap = new java.util.HashMap<>(res.users.size());\n"
        "                                        for (int ui = 0, un = res.users.size(); ui < un; ui++) {\n"
        "                                            TLRPC.User u = res.users.get(ui);\n"
        "                                            if (u != null) colgramDiffUsersMap.put(u.id, u);\n"
        "                                        }\n"
        "                                    }\n"
        "                                    ColgramNativeColemailerBridge.preFilterIncomingMessagesWithChatsAndUsers(\n"
        "                                            currentAccount, java.util.Collections.singletonList(message), colgramDiffChatsMap, colgramDiffUsersMap);",
        "MessagesController.getDifference upgrade to pass chats+users maps (CG68)",
        marker="COLGRAM_CG68_ANTIPING_DIFF_USERS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # P1-2: Pre-filter edited messages with chatsDict BEFORE building MessageObject AND inside editingMessages loop.
    changed |= _patch_once(
        path,
        [
            "                ImageLoader.saveMessageThumbs(message);\n"
            "                AndroidUtilities.runOnUIThread(()-> getSendMessagesHelper().onMessageEdited(message));\n"
            "\n"
            "                boolean isDialogCreated = createdDialogIds.contains(message.dialog_id);\n"
            "                MessageObject obj = new MessageObject(currentAccount, message, usersDict, chatsDict, isDialogCreated, isDialogCreated);",
        ],
        "                ImageLoader.saveMessageThumbs(message);\n"
        "                AndroidUtilities.runOnUIThread(()-> getSendMessagesHelper().onMessageEdited(message));\n"
        "\n"
        "                // COLGRAM_CG65_ANTIPING_EDIT_PREFILTER_BEFORE_MO = 1\n"
        "                if (!message.out && !message.post && (message.dialog_id < 0L || message.mentioned)) {\n"
        "                    ColgramNativeColemailerBridge.preFilterIncomingMessagesWithChats(\n"
        "                            currentAccount, java.util.Collections.singletonList(message), chatsDict);\n"
        "                }\n"
        "                boolean isDialogCreated = createdDialogIds.contains(message.dialog_id);\n"
        "                MessageObject obj = new MessageObject(currentAccount, message, usersDict, chatsDict, isDialogCreated, isDialogCreated);",
        "MessagesController.processUpdateArray pre-filter edited message with chatsDict before MessageObject (CG65 P1-2)",
        marker="COLGRAM_CG65_ANTIPING_EDIT_PREFILTER_BEFORE_MO = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "                // COLGRAM_CG65_ANTIPING_EDIT_PREFILTER_BEFORE_MO = 1\n"
            "                if (!message.out && !message.post && (message.dialog_id < 0L || message.mentioned)) {\n"
            "                    ColgramNativeColemailerBridge.preFilterIncomingMessagesWithChats(\n"
            "                            currentAccount, java.util.Collections.singletonList(message), chatsDict);\n"
            "                }",
        ],
        "                // COLGRAM_CG65_ANTIPING_EDIT_PREFILTER_BEFORE_MO = 1\n"
        "                // COLGRAM_CG68_ANTIPING_EDIT_USERS = 1\n"
        "                if (!message.out && !message.post && (message.dialog_id < 0L || message.mentioned)) {\n"
        "                    ColgramNativeColemailerBridge.preFilterIncomingMessagesWithChatsAndUsers(\n"
        "                            currentAccount, java.util.Collections.singletonList(message), chatsDict, usersDict);\n"
        "                }",
        "MessagesController.processUpdateArray edited message upgrade to pass usersDict (CG68)",
        marker="COLGRAM_CG68_ANTIPING_EDIT_USERS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "                ArrayList<MessageObject> messageObjects = editingMessages.valueAt(b);\n"
            "                ColgramNativeColemailerBridge.preFilterIncomingMessageObjects(currentAccount, messageObjects);\n"
            "                for (int a = 0, size2 = messageObjects.size(); a < size2; a++) {\n"
            "                    messagesRes.messages.add(messageObjects.get(a).messageOwner);\n"
            "                }",
        ],
        "                ArrayList<MessageObject> messageObjects = editingMessages.valueAt(b);\n"
        "                for (int a = 0, size2 = messageObjects.size(); a < size2; a++) {\n"
        "                    messagesRes.messages.add(messageObjects.get(a).messageOwner);\n"
        "                }\n"
        "                // COLGRAM_CG65_ANTIPING_EDITING_CHATS = 1\n"
        "                ColgramNativeColemailerBridge.preFilterIncomingMessagesWithChats(currentAccount, messagesRes.messages, chatsDict);",
        "MessagesController.processUpdateArray pass chatsDict when pre-filtering editingMessages (CG65 P1-2)",
        marker="COLGRAM_CG65_ANTIPING_EDITING_CHATS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "                // COLGRAM_CG65_ANTIPING_EDITING_CHATS = 1\n"
            "                ColgramNativeColemailerBridge.preFilterIncomingMessagesWithChats(currentAccount, messagesRes.messages, chatsDict);",
        ],
        "                // COLGRAM_CG65_ANTIPING_EDITING_CHATS = 1\n"
        "                // COLGRAM_CG68_ANTIPING_EDITING_USERS = 1\n"
        "                ColgramNativeColemailerBridge.preFilterIncomingMessagesWithChatsAndUsers(currentAccount, messagesRes.messages, chatsDict, usersDict);",
        "MessagesController.processUpdateArray editingMessages upgrade to pass usersDict (CG68)",
        marker="COLGRAM_CG68_ANTIPING_EDITING_USERS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def _patch_notifications_controller(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger",
        "NotificationsController.java",
    )
    changed = False

    changed |= _patch_once(
        path,
        [
            "                    if (oldMessage != null) {\n"
            "                        updated = true;\n"
            "                        sparseArray.put(messageObject.getId(), messageObject);\n"
            "                        int idx = pushMessages.indexOf(oldMessage);\n"
            "                        if (idx >= 0) {\n"
            "                            pushMessages.set(idx, messageObject);\n"
            "                        }\n"
            "                        idx = delayedPushMessages.indexOf(oldMessage);\n"
            "                        if (idx >= 0) {\n"
            "                            delayedPushMessages.set(idx, messageObject);\n"
            "                        }\n"
            "                    }",
        ],
        "                    if (oldMessage != null) {\n"
        "                        // COLGRAM_CG65_ANTIPING_EDITED_SUPPRESS = 1\n"
        "                        if (org.colgram.core.ColgramHookHandler.shouldSilenceNotificationsFrom(currentAccount, messageObject.getFromChatId())\n"
        "                                || ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject)) {\n"
        "                            updated = true;\n"
        "                            sparseArray.remove(messageObject.getId());\n"
        "                            pushMessages.remove(oldMessage);\n"
        "                            delayedPushMessages.remove(oldMessage);\n"
        "                        } else {\n"
        "                            updated = true;\n"
        "                            sparseArray.put(messageObject.getId(), messageObject);\n"
        "                            int idx = pushMessages.indexOf(oldMessage);\n"
        "                            if (idx >= 0) {\n"
        "                                pushMessages.set(idx, messageObject);\n"
        "                            }\n"
        "                            idx = delayedPushMessages.indexOf(oldMessage);\n"
        "                            if (idx >= 0) {\n"
        "                                delayedPushMessages.set(idx, messageObject);\n"
        "                            }\n"
        "                        }\n"
        "                    }",
        "NotificationsController.processEditedMessages suppress spam edits (CG65)",
        marker="COLGRAM_CG65_ANTIPING_EDITED_SUPPRESS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "                        // COLGRAM_CG65_ANTIPING_EDITED_SUPPRESS = 1\n"
            "                        if (org.colgram.core.ColgramHookHandler.shouldSilenceNotificationsFrom(currentAccount, messageObject.getFromChatId())\n"
            "                                || ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject)) {\n"
            "                            updated = true;\n"
            "                            sparseArray.remove(messageObject.getId());\n"
            "                            pushMessages.remove(oldMessage);\n"
            "                            delayedPushMessages.remove(oldMessage);\n"
            "                        } else {",
        ],
        "                        // COLGRAM_CG65_ANTIPING_EDITED_SUPPRESS = 1\n"
        "                        // COLGRAM_CG68_ANTIPING_EDITED_POPUP_CLEAR = 1\n"
        "                        if (org.colgram.core.ColgramHookHandler.shouldSilenceNotificationsFrom(currentAccount, messageObject.getFromChatId())\n"
        "                                || ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject)) {\n"
        "                            updated = true;\n"
        "                            sparseArray.remove(messageObject.getId());\n"
        "                            pushMessages.remove(oldMessage);\n"
        "                            delayedPushMessages.remove(oldMessage);\n"
        "                            final MessageObject colgramOldPopup = oldMessage;\n"
        "                            AndroidUtilities.runOnUIThread(() -> popupMessages.remove(colgramOldPopup));\n"
        "                            if (sparseArray.size() == 0) {\n"
        "                                removeNotificationsForDialog(did);\n"
        "                            }\n"
        "                        } else {",
        "NotificationsController.processEditedMessages upgrade to remove popup and stale banner (CG68)",
        marker="COLGRAM_CG68_ANTIPING_EDITED_POPUP_CLEAR = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "            long override_dialog_id = dialog_id;\n"
            "            if (lastMessageObject.messageOwner.mentioned) {\n"
            "                override_dialog_id = lastMessageObject.getFromChatId();\n"
            "            }",
        ],
        "            long override_dialog_id = dialog_id;\n"
        "            // COLGRAM_CG65_ANTIPING_OVERRIDE_DIALOG_ID = 1\n"
        "            if (lastMessageObject.messageOwner.mentioned && !ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, lastMessageObject)) {\n"
        "                override_dialog_id = lastMessageObject.getFromChatId();\n"
        "            }",
        "NotificationsController.showOrUpdateNotification guard override_dialog_id (CG65)",
        marker="COLGRAM_CG65_ANTIPING_OVERRIDE_DIALOG_ID = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "                        && (org.colgram.core.ColgramHookHandler.shouldSilenceNotificationsFrom(messageObject.getFromChatId())\n"
            "                                || ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject))) {",
            "                        && (org.colgram.core.ColgramHookHandler.shouldSilenceNotificationsFrom(currentAccount, messageObject.getFromChatId())\n"
            "                                || ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject))) {",
        ],
        "                        // COLGRAM_CG65_ANTIPING_SILENCE_ARG_NEW = 1\n"
        "                        && (org.colgram.core.ColgramHookHandler.shouldSilenceNotificationsFrom(currentAccount, messageObject.getFromChatId())\n"
        "                                || ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject))) {",
        "NotificationsController.processNewMessages pass currentAccount to shouldSilenceNotificationsFrom (CG65)",
        marker="COLGRAM_CG65_ANTIPING_SILENCE_ARG_NEW = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "                    if (org.colgram.core.ColgramHookHandler.shouldSilenceNotificationsFrom(messageObject.getFromChatId())\n"
            "                            || ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject)) {",
            "                    if (org.colgram.core.ColgramHookHandler.shouldSilenceNotificationsFrom(currentAccount, messageObject.getFromChatId())\n"
            "                            || ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject)) {",
        ],
        "                    // COLGRAM_CG65_ANTIPING_SILENCE_ARG_UNREAD1 = 1\n"
        "                    if (org.colgram.core.ColgramHookHandler.shouldSilenceNotificationsFrom(currentAccount, messageObject.getFromChatId())\n"
        "                            || ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject)) {",
        "NotificationsController.processLoadedUnreadMessages[1] pass currentAccount (CG65)",
        marker="COLGRAM_CG65_ANTIPING_SILENCE_ARG_UNREAD1 = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "                            && (org.colgram.core.ColgramHookHandler.shouldSilenceNotificationsFrom(messageObject.getFromChatId())\n"
            "                                    || ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject))) {",
            "                            && (org.colgram.core.ColgramHookHandler.shouldSilenceNotificationsFrom(currentAccount, messageObject.getFromChatId())\n"
            "                                    || ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject))) {",
        ],
        "                            // COLGRAM_CG65_ANTIPING_SILENCE_ARG_UNREAD2 = 1\n"
        "                            && (org.colgram.core.ColgramHookHandler.shouldSilenceNotificationsFrom(currentAccount, messageObject.getFromChatId())\n"
        "                                    || ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject))) {",
        "NotificationsController.processLoadedUnreadMessages[2] pass currentAccount (CG65)",
        marker="COLGRAM_CG65_ANTIPING_SILENCE_ARG_UNREAD2 = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def _patch_chat_activity(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui",
        "ChatActivity.java",
    )
    changed = False

    changed |= _patch_once(
        path,
        [
            "    // COLGRAM_CG65_ANTIPING_CHAT_JUMP = 1\n"
            "    // COLGRAM_CG65_ANTIPING_CHAT_CURSOR = 1\n"
            "    private int colgramSpamMentionSkipCount = 0;\n"
            "    private int colgramSpamMentionCursor = -1;\n"
            "\n"
            "    private void loadLastUnreadMention() {\n"
            "        wasManualScroll = true;",
            "    // COLGRAM_CG65_ANTIPING_CHAT_JUMP = 1\n"
            "    private int colgramSpamMentionSkipCount = 0;\n"
            "\n"
            "    private void loadLastUnreadMention() {\n"
            "        wasManualScroll = true;",
            "    private void loadLastUnreadMention() {\n"
            "        wasManualScroll = true;",
        ],
        "    // COLGRAM_CG65_ANTIPING_CHAT_JUMP = 1\n"
        "    // COLGRAM_CG65_ANTIPING_CHAT_CURSOR = 1\n"
        "    // COLGRAM_CG65_ANTIPING_CHAT_EMPTY_RETRY = 1\n"
        "    private int colgramSpamMentionSkipCount = 0;\n"
        "    private int colgramSpamMentionCursor = -1;\n"
        "    private int colgramSpamMentionEmptyRetries = 0;\n"
        "\n"
        "    private void loadLastUnreadMention() {\n"
        "        wasManualScroll = true;",
        "ChatActivity add bounded spam mention skip counter, cursor, and empty-retry cap (CG65 P2-5)",
        marker="COLGRAM_CG65_ANTIPING_CHAT_EMPTY_RETRY = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # P0-3: Always clamp local mention state in ChatActivity overwrite path even when Ghost Read is OFF.
    changed |= _patch_once(
        path,
        [
            "            // colgram-cg34-clear-history-clamp-mentions\n"
            "            newUnreadMessageCount = differenceTooLong.dialog.unread_count;\n"
            "            int colgramTooLongMentions = differenceTooLong.dialog.unread_mentions_count;\n"
            "            if (org.colgram.core.ColgramConfig.isGhostReadEnabled()\n"
            "                    && org.colgram.core.ColgramLocalReadStore.hasLocalMentionState(ApplicationLoader.applicationContext, currentAccount, dialog_id)) {",
        ],
        "            // colgram-cg34-clear-history-clamp-mentions\n"
        "            // COLGRAM_CG65_ANTIPING_CHAT_OVERWRITE_MENTION_CLAMP = 1\n"
        "            newUnreadMessageCount = differenceTooLong.dialog.unread_count;\n"
        "            int colgramTooLongMentions = differenceTooLong.dialog.unread_mentions_count;\n"
        "            if (org.colgram.core.ColgramLocalReadStore.hasLocalMentionState(ApplicationLoader.applicationContext, currentAccount, dialog_id)) {",
        "ChatActivity clear-history overwrite clamp mention state regardless of Ghost Read (CG65 P0-3)",
        marker="COLGRAM_CG65_ANTIPING_CHAT_OVERWRITE_MENTION_CLAMP = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # P1-2 + P1-4: Register users/chats before spam-ping check, do not wipe count on RPC error,
    # and raise skip cap from 10 to 100 with monotonic cursor decrement.
    changed |= _patch_once(
        path,
        [
            "            // COLGRAM_CG65_ANTIPING_CHAT_JUMP_V2 = 1\n"
            "            final int colgramReqOffset = colgramSpamMentionCursor >= 0 ? colgramSpamMentionCursor : Math.max(0, newMentionsCount - 1);\n"
            "            req.add_offset = colgramReqOffset;\n"
            "            getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {\n"
            "                TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;\n"
            "                if (error != null || res.messages.isEmpty()) {\n"
            "                    colgramSpamMentionSkipCount = 0;\n"
            "                    colgramSpamMentionCursor = -1;\n"
            "                    if (res != null) {\n"
            "                        newMentionsCount = res.count;\n"
            "                    } else {\n"
            "                        newMentionsCount = 0;\n"
            "                    }\n"
            "                    messagesStorage.resetMentionsCount(dialog_id, getTopicId(), newMentionsCount);\n"
            "                    if (newMentionsCount == 0) {\n"
            "                        hasAllMentionsLocal = true;\n"
            "                        showMentionDownButton(false, true);\n"
            "                    } else {\n"
            "                        sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
            "                        loadLastUnreadMention();\n"
            "                    }\n"
            "                } else {\n"
            "                    TLRPC.Message colgramMentMsg = res.messages.get(0);\n"
            "                    int id = colgramMentMsg.id;\n"
            "                    if (org.telegram.messenger.ColgramNativeColemailerBridge.interceptIncomingSpamPing(currentAccount, colgramMentMsg)) {\n"
            "                        messagesStorage.markMentionMessageAsRead(dialog_id, id, dialog_id);\n"
            "                        if (newMentionsCount > 0) {\n"
            "                            newMentionsCount--;\n"
            "                        }\n"
            "                        int colgramNextOffset = Math.max(0, colgramReqOffset - 1);\n"
            "                        if (res.count > 0 && res.count - 1 < colgramNextOffset) {\n"
            "                            colgramNextOffset = res.count - 1;\n"
            "                        }\n"
            "                        if (colgramReqOffset > 0 && newMentionsCount > 0 && colgramSpamMentionSkipCount < 10) {\n"
            "                            colgramSpamMentionSkipCount++;\n"
            "                            colgramSpamMentionCursor = colgramNextOffset;\n"
            "                            sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
            "                            loadLastUnreadMention();\n"
            "                        } else {\n"
            "                            colgramSpamMentionSkipCount = 0;\n"
            "                            colgramSpamMentionCursor = -1;\n"
            "                            if (newMentionsCount <= 0) {\n"
            "                                hasAllMentionsLocal = true;\n"
            "                                showMentionDownButton(false, true);\n"
            "                            } else {\n"
            "                                sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
            "                            }\n"
            "                        }\n"
            "                        return;\n"
            "                    }\n"
            "                    colgramSpamMentionSkipCount = 0;\n"
            "                    colgramSpamMentionCursor = -1;\n"
            "                    MessageObject object = messagesDict[0].get(id);\n"
            "                    messagesStorage.markMessageAsMention(dialog_id, id);\n"
            "                    if (object != null) {\n"
            "                        object.messageOwner.media_unread = true;\n"
            "                        object.messageOwner.mentioned = true;\n"
            "                    }\n"
            "                    scrollToMessageId(id, 0, false, 0, true, 0);\n"
            "                }",
            "            req.add_offset = newMentionsCount - 1;\n"
            "            getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {\n"
            "                TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;\n"
            "                if (error != null || res.messages.isEmpty()) {\n"
            "                    if (res != null) {\n"
            "                        newMentionsCount = res.count;\n"
            "                    } else {\n"
            "                        newMentionsCount = 0;\n"
            "                    }\n"
            "                    messagesStorage.resetMentionsCount(dialog_id, getTopicId(), newMentionsCount);\n"
            "                    if (newMentionsCount == 0) {\n"
            "                        hasAllMentionsLocal = true;\n"
            "                        showMentionDownButton(false, true);\n"
            "                    } else {\n"
            "                        sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
            "                        loadLastUnreadMention();\n"
            "                    }\n"
            "                } else {\n"
            "                    TLRPC.Message colgramMentMsg = res.messages.get(0);\n"
            "                    int id = colgramMentMsg.id;\n"
            "                    if (org.telegram.messenger.ColgramNativeColemailerBridge.interceptIncomingSpamPing(currentAccount, colgramMentMsg)) {\n"
            "                        messagesStorage.markMentionMessageAsRead(dialog_id, id, dialog_id);\n"
            "                        if (newMentionsCount > 0) {\n"
            "                            newMentionsCount--;\n"
            "                        }\n"
            "                        if (newMentionsCount > 0 && colgramSpamMentionSkipCount < 10) {\n"
            "                            colgramSpamMentionSkipCount++;\n"
            "                            sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
            "                            loadLastUnreadMention();\n"
            "                        } else {\n"
            "                            colgramSpamMentionSkipCount = 0;\n"
            "                            if (newMentionsCount <= 0) {\n"
            "                                hasAllMentionsLocal = true;\n"
            "                                showMentionDownButton(false, true);\n"
            "                            }\n"
            "                        }\n"
            "                        return;\n"
            "                    }\n"
            "                    colgramSpamMentionSkipCount = 0;\n"
            "                    MessageObject object = messagesDict[0].get(id);\n"
            "                    messagesStorage.markMessageAsMention(dialog_id, id);\n"
            "                    if (object != null) {\n"
            "                        object.messageOwner.media_unread = true;\n"
            "                        object.messageOwner.mentioned = true;\n"
            "                    }\n"
            "                    scrollToMessageId(id, 0, false, 0, true, 0);\n"
            "                }",
            "            req.add_offset = newMentionsCount - 1;\n"
            "            getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {\n"
            "                TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;\n"
            "                if (error != null || res.messages.isEmpty()) {\n"
            "                    if (res != null) {\n"
            "                        newMentionsCount = res.count;\n"
            "                    } else {\n"
            "                        newMentionsCount = 0;\n"
            "                    }\n"
            "                    messagesStorage.resetMentionsCount(dialog_id, getTopicId(), newMentionsCount);\n"
            "                    if (newMentionsCount == 0) {\n"
            "                        hasAllMentionsLocal = true;\n"
            "                        showMentionDownButton(false, true);\n"
            "                    } else {\n"
            "                        sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
            "                        loadLastUnreadMention();\n"
            "                    }\n"
            "                } else {\n"
            "                    int id = res.messages.get(0).id;\n"
            "                    MessageObject object = messagesDict[0].get(id);\n"
            "                    messagesStorage.markMessageAsMention(dialog_id, id);\n"
            "                    if (object != null) {\n"
            "                        object.messageOwner.media_unread = true;\n"
            "                        object.messageOwner.mentioned = true;\n"
            "                    }\n"
            "                    scrollToMessageId(id, 0, false, 0, true, 0);\n"
            "                }",
        ],
        "            // COLGRAM_CG65_ANTIPING_CHAT_JUMP_V2 = 1\n"
        "            // COLGRAM_CG65_ANTIPING_CHAT_JUMP_V3 = 1\n"
        "            // COLGRAM_CG65_ANTIPING_CHAT_JUMP_V4 = 1\n"
        "            final int colgramReqOffset = colgramSpamMentionCursor >= 0 ? colgramSpamMentionCursor : Math.max(0, newMentionsCount - 1);\n"
        "            req.add_offset = colgramReqOffset;\n"
        "            getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {\n"
        "                if (error != null || !(response instanceof TLRPC.messages_Messages)) {\n"
        "                    colgramSpamMentionSkipCount = 0;\n"
        "                    colgramSpamMentionCursor = -1;\n"
        "                    colgramSpamMentionEmptyRetries = 0;\n"
        "                    return;\n"
        "                }\n"
        "                TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;\n"
        "                if (res.users != null && !res.users.isEmpty()) {\n"
        "                    getMessagesController().putUsers(res.users, false);\n"
        "                }\n"
        "                if (res.chats != null && !res.chats.isEmpty()) {\n"
        "                    getMessagesController().putChats(res.chats, false);\n"
        "                }\n"
        "                if (res.messages == null || res.messages.isEmpty()) {\n"
        "                    colgramSpamMentionSkipCount = 0;\n"
        "                    colgramSpamMentionCursor = -1;\n"
        "                    newMentionsCount = res.count;\n"
        "                    messagesStorage.resetMentionsCount(dialog_id, getTopicId(), newMentionsCount);\n"
        "                    if (newMentionsCount == 0) {\n"
        "                        colgramSpamMentionEmptyRetries = 0;\n"
        "                        hasAllMentionsLocal = true;\n"
        "                        showMentionDownButton(false, true);\n"
        "                    } else if (colgramSpamMentionEmptyRetries < 2) {\n"
        "                        colgramSpamMentionEmptyRetries++;\n"
        "                        sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
        "                        loadLastUnreadMention();\n"
        "                    } else {\n"
        "                        colgramSpamMentionEmptyRetries = 0;\n"
        "                        sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
        "                    }\n"
        "                } else {\n"
        "                    colgramSpamMentionEmptyRetries = 0;\n"
        "                    TLRPC.Message colgramMentMsg = res.messages.get(0);\n"
        "                    int id = colgramMentMsg.id;\n"
        "                    if (org.telegram.messenger.ColgramNativeColemailerBridge.interceptIncomingSpamPing(currentAccount, colgramMentMsg)) {\n"
        "                        messagesStorage.markMentionMessageAsRead(dialog_id, id, dialog_id);\n"
        "                        if (newMentionsCount > 0) {\n"
        "                            newMentionsCount--;\n"
        "                        }\n"
        "                        int colgramNextOffset = Math.max(0, colgramReqOffset - 1);\n"
        "                        if (res.count > 0 && res.count - 1 < colgramNextOffset) {\n"
        "                            colgramNextOffset = res.count - 1;\n"
        "                        }\n"
        "                        if (colgramReqOffset > 0 && newMentionsCount > 0 && colgramSpamMentionSkipCount < 100) {\n"
        "                            colgramSpamMentionSkipCount++;\n"
        "                            colgramSpamMentionCursor = colgramNextOffset;\n"
        "                            sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
        "                            loadLastUnreadMention();\n"
        "                        } else {\n"
        "                            colgramSpamMentionSkipCount = 0;\n"
        "                            colgramSpamMentionCursor = -1;\n"
        "                            if (newMentionsCount <= 0) {\n"
        "                                hasAllMentionsLocal = true;\n"
        "                                showMentionDownButton(false, true);\n"
        "                            } else {\n"
        "                                sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
        "                            }\n"
        "                        }\n"
        "                        return;\n"
        "                    }\n"
        "                    colgramSpamMentionSkipCount = 0;\n"
        "                    colgramSpamMentionCursor = -1;\n"
        "                    MessageObject object = messagesDict[0].get(id);\n"
        "                    messagesStorage.markMessageAsMention(dialog_id, id);\n"
        "                    if (object != null) {\n"
        "                        object.messageOwner.media_unread = true;\n"
        "                        object.messageOwner.mentioned = true;\n"
        "                    }\n"
        "                    scrollToMessageId(id, 0, false, 0, true, 0);\n"
        "                }",
        "ChatActivity.loadLastUnreadMention register users/chats, keep count on error, cap empty retries at 2, skip up to 100 spam pings (CG65 P1-2/P1-4/P2-5)",
        marker="COLGRAM_CG65_ANTIPING_CHAT_JUMP_V4 = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # P1-2: Register users/chats in colgramProbeGhostUnreadMention before interceptIncomingSpamPing.
    changed |= _patch_once(
        path,
        [
            "            if (res.messages == null || res.messages.isEmpty()) {\n"
            "                newMentionsCount = 0;\n"
            "                hasAllMentionsLocal = true;\n"
            "                messagesStorage.resetMentionsCount(dialog_id, getTopicId(), 0);\n"
            "                showMentionDownButton(false, true);\n"
            "                return;\n"
            "            }\n"
            "            int targetId = 0;",
        ],
        "            if (res.messages == null || res.messages.isEmpty()) {\n"
        "                newMentionsCount = 0;\n"
        "                hasAllMentionsLocal = true;\n"
        "                messagesStorage.resetMentionsCount(dialog_id, getTopicId(), 0);\n"
        "                showMentionDownButton(false, true);\n"
        "                return;\n"
        "            }\n"
        "            // COLGRAM_CG65_ANTIPING_GHOST_PROBE_PUT_CHATS = 1\n"
        "            if (res.users != null && !res.users.isEmpty()) {\n"
        "                getMessagesController().putUsers(res.users, false);\n"
        "            }\n"
        "            if (res.chats != null && !res.chats.isEmpty()) {\n"
        "                getMessagesController().putChats(res.chats, false);\n"
        "            }\n"
        "            int targetId = 0;",
        "ChatActivity.colgramProbeGhostUnreadMention register users/chats before spam check (CG65 P1-2)",
        marker="COLGRAM_CG65_ANTIPING_GHOST_PROBE_PUT_CHATS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "            int targetId = 0;\n"
            "            int oldestId = Integer.MAX_VALUE;\n"
            "            for (int i = res.messages.size() - 1; i >= 0; i--) {\n"
            "                TLRPC.Message m = res.messages.get(i);\n"
            "                if (m == null || m.id <= 0) continue;\n"
            "                if (m.id < oldestId) oldestId = m.id;\n"
            "                if (targetId == 0 && !org.colgram.core.ColgramLocalReadStore.isMentionLocallyRead(\n"
            "                        ApplicationLoader.applicationContext, currentAccount, dialog_id, m.id)) {\n"
            "                    // COLGRAM_CG65_ANTIPING_GHOST_PROBE = 1\n"
            "                    if (org.telegram.messenger.ColgramNativeColemailerBridge.interceptIncomingSpamPing(currentAccount, m)) {\n"
            "                        org.colgram.core.ColgramLocalReadStore.recordLocalMentionRead(\n"
            "                                ApplicationLoader.applicationContext, currentAccount, dialog_id, m.id);\n"
            "                        messagesStorage.markMentionMessageAsRead(dialog_id, m.id, dialog_id);\n"
            "                        continue;\n"
            "                    }\n"
            "                    targetId = m.id;\n"
            "                }\n"
            "            }",
            "            int targetId = 0;\n"
            "            int oldestId = Integer.MAX_VALUE;\n"
            "            for (int i = res.messages.size() - 1; i >= 0; i--) {\n"
            "                TLRPC.Message m = res.messages.get(i);\n"
            "                if (m == null || m.id <= 0) continue;\n"
            "                if (m.id < oldestId) oldestId = m.id;\n"
            "                if (targetId == 0 && !org.colgram.core.ColgramLocalReadStore.isMentionLocallyRead(\n"
            "                        ApplicationLoader.applicationContext, currentAccount, dialog_id, m.id)) {\n"
            "                    targetId = m.id;\n"
            "                }\n"
            "            }",
        ],
        "            int targetId = 0;\n"
        "            int oldestId = Integer.MAX_VALUE;\n"
        "            int colgramSkippedInPage = 0;\n"
        "            for (int i = res.messages.size() - 1; i >= 0; i--) {\n"
        "                TLRPC.Message m = res.messages.get(i);\n"
        "                if (m == null || m.id <= 0) continue;\n"
        "                if (m.id < oldestId) oldestId = m.id;\n"
        "                if (targetId == 0 && !org.colgram.core.ColgramLocalReadStore.isMentionLocallyRead(\n"
        "                        ApplicationLoader.applicationContext, currentAccount, dialog_id, m.id)) {\n"
        "                    // COLGRAM_CG65_ANTIPING_GHOST_PROBE = 1\n"
        "                    // COLGRAM_CG65_ANTIPING_GHOST_PROBE_V2 = 1\n"
        "                    if (org.telegram.messenger.ColgramNativeColemailerBridge.interceptIncomingSpamPing(currentAccount, m)) {\n"
        "                        org.colgram.core.ColgramLocalReadStore.recordLocalMentionRead(\n"
        "                                ApplicationLoader.applicationContext, currentAccount, dialog_id, m.id);\n"
        "                        messagesStorage.markMentionMessageAsRead(dialog_id, m.id, dialog_id);\n"
        "                        colgramSkippedInPage++;\n"
        "                        continue;\n"
        "                    }\n"
        "                    targetId = m.id;\n"
        "                }\n"
        "            }\n"
        "            if (colgramSkippedInPage > 0 && newMentionsCount > 0) {\n"
        "                newMentionsCount = Math.max(0, newMentionsCount - colgramSkippedInPage);\n"
        "                if (newMentionsCount > 0) {\n"
        "                    sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
        "                } else if (targetId == 0) {\n"
        "                    hasAllMentionsLocal = true;\n"
        "                    showMentionDownButton(false, true);\n"
        "                }\n"
        "            }",
        "ChatActivity.colgramProbeGhostUnreadMention filter spam pings and update badge (CG65)",
        marker="COLGRAM_CG65_ANTIPING_GHOST_PROBE_V2 = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def _patch_connections_manager(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "tgnet",
        "ConnectionsManager.java",
    )
    if not os.path.isfile(path):
        return False
    return _patch_once(
        path,
        [
            "        if (org.colgram.core.ColgramConfig.isGhostReadEnabled()) {\n"
            "            if (object instanceof TLRPC.TL_messages_readHistory\n"
            "                    || object instanceof TLRPC.TL_channels_readHistory\n"
            "                    || object instanceof TLRPC.TL_messages_readDiscussion\n"
            "                    || object instanceof TLRPC.TL_messages_readSavedHistory\n"
            "                    || object instanceof TLRPC.TL_messages_readMentions\n"
            "                    || object instanceof TLRPC.TL_messages_readReactions\n"
            "                    || object instanceof TLRPC.TL_messages_readPollVotes\n"
            "                    || object instanceof TLRPC.TL_messages_readEncryptedHistory) {\n"
            "                return true;\n"
            "            }\n"
            "            if (!org.colgram.core.ColgramGhostMode.isAllowingSpamMentionClear()\n"
            "                    && (object instanceof TLRPC.TL_messages_readMessageContents\n"
            "                            || object instanceof TLRPC.TL_channels_readMessageContents)) {\n"
            "                return true;\n"
            "            }\n"
            "        }",
        ],
        "        // COLGRAM_CG65_ANTIPING_FW_READ_MENTIONS = 1\n"
        "        if (org.colgram.core.ColgramConfig.isGhostReadEnabled()) {\n"
        "            if (object instanceof TLRPC.TL_messages_readHistory\n"
        "                    || object instanceof TLRPC.TL_channels_readHistory\n"
        "                    || object instanceof TLRPC.TL_messages_readDiscussion\n"
        "                    || object instanceof TLRPC.TL_messages_readSavedHistory\n"
        "                    || object instanceof TLRPC.TL_messages_readReactions\n"
        "                    || object instanceof TLRPC.TL_messages_readPollVotes\n"
        "                    || object instanceof TLRPC.TL_messages_readEncryptedHistory) {\n"
        "                return true;\n"
        "            }\n"
        "            if (!org.colgram.core.ColgramGhostMode.isAllowingSpamMentionClear()\n"
        "                    && (object instanceof TLRPC.TL_messages_readMentions\n"
        "                            || object instanceof TLRPC.TL_messages_readMessageContents\n"
        "                            || object instanceof TLRPC.TL_channels_readMessageContents)) {\n"
        "                return true;\n"
        "            }\n"
        "        }",
        "ConnectionsManager.colgramShouldDropFirewallRequest exempt TL_messages_readMentions during explicit spam clear (CG65 P0-1)",
        marker="&& (object instanceof TLRPC.TL_messages_readMentions",
        eol_patch_fn=eol_patch_fn,
    )


def _patch_launch_activity(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui",
        "LaunchActivity.java",
    )
    if not os.path.isfile(path):
        return False
    return _patch_once(
        path,
        [
            "        org.colgram.core.ColgramObservedPresenceStore.flushNow(ApplicationLoader.applicationContext);",
        ],
        "        org.colgram.core.ColgramObservedPresenceStore.flushNow(ApplicationLoader.applicationContext);\n"
        "        // COLGRAM_CG65_ANTIPING_FLUSH_LOCAL_READ_STORE = 1\n"
        "        org.colgram.core.ColgramLocalReadStore.flushNow();",
        "LaunchActivity.onPause flush ColgramLocalReadStore asynchronously via SharedPreferences.apply (CG65 P1-3)",
        marker="COLGRAM_CG65_ANTIPING_FLUSH_LOCAL_READ_STORE = 1",
        eol_patch_fn=eol_patch_fn,
    )


def apply(root_dir: str, eol_patch_fn=None) -> bool:
    """Apply all CG65 Anti-Ping overhaul patches idempotently."""
    changed = False
    changed |= _patch_application_loader(root_dir, eol_patch_fn=eol_patch_fn)
    changed |= _patch_connections_manager(root_dir, eol_patch_fn=eol_patch_fn)
    changed |= _patch_messages_storage(root_dir, eol_patch_fn=eol_patch_fn)
    changed |= _patch_messages_controller(root_dir, eol_patch_fn=eol_patch_fn)
    changed |= _patch_notifications_controller(root_dir, eol_patch_fn=eol_patch_fn)
    changed |= _patch_chat_activity(root_dir, eol_patch_fn=eol_patch_fn)
    changed |= _patch_launch_activity(root_dir, eol_patch_fn=eol_patch_fn)
    return changed


def apply_cg65_antiping_patches(root_dir: str, eol_patch_fn=None) -> bool:
    return apply(root_dir, eol_patch_fn=eol_patch_fn)


if __name__ == "__main__":
    import sys

    target = sys.argv[1] if len(sys.argv) > 1 else os.path.join(
        os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "Telegram-Src"
    )
    did_change = apply(target)
    print(f"[+] cg65_antiping_patches applied (changed={did_change})")
