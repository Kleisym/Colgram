# -*- coding: utf-8 -*-
"""CG81 Audit Fixes & Telegram 13.4.6 Integration patch module.

Strictly 2-pass idempotent, EOL-preserving on every patched Java file, pure LF,
and fail-loud via eol_patch_fn (which records misses into PATCH_MISSES) or
RuntimeError when invoked standalone without eol_patch_fn.

Sections:
1. Anti-Ping & Notifications:
   - NotificationsController.java: remove stale FCM spam notifications when a
     non-FCM MTProto message is suppressed; pass messageObject.isSupergroup()
     into the 5-arg ColgramNativeColemailerBridge.shouldSuppressNotification
     overload (PushListenerController delegates to processNewMessages with
     isFcm=true and localSupergroup already set).
   - MessagesStorage.java: pre-filter incoming group messages with chats/users
     maps for ALL load_type values in putMessages(...), and replace bare
     colgramPreFilterSpamMentions in putDialogsInternal / overwriteChannel;
     clamp unread_mentions_count in getDialogs; clamp (without double
     decrementing) already-locally-read mentions in markMentionMessageAsRead;
     restore locally-read voice/round media_unread in putMessagesInternal;
     honor isGhostOnlyDialog in updateChatInfoInternal.
   - TopicsController.java: clamp topic.unread_mentions_count in
     colgramClampTopicLocalRead.
   - MessagesController.java: invoke reconcileDialogMentionsIfNeeded on UI
     thread AFTER putUsers/putChats in processDialogsUpdate, loadPinnedDialogs,
     completeDialogsReset, processLoadedDialogFilters, and reloadDialogsReadValue.
   - ChatActivity.java: validate local mention via interceptIncomingSpamPing
     even when hasAllMentionsLocal is true; clamp res.count when empty;
     reconcile group mentions on chat open when loaded_mentions_count != 0.

2. Ghost Mode, Anti-Delete, Presence VIP, Pins & Archive:
   - ConnectionsManager.java: extend colgramIsOnlineTriggeringRequest (15 RPCs),
     colgramIsBotForbiddenRequest (2 RPCs), and gate story read/view drops on
     isStealthStoriesEnabled() || isGhostReadEnabled().
   - QrShareServer.java: short-circuit loadTheme / saveTheme / requestToken on
     bot accounts.
   - StoriesController.java: gate StoriesList.markAsRead() on stealth/ghost.
   - MessagesController.java: ghost offline state/retry safety; ghost read
     clamp at 3 call sites; mention flush gated on
     isGhostAutoFlushOnDisableEnabled() with dedicated in-flight set, backoff,
     and 400/403 cleanup; played voice/video-note restore in
     processLoadedMessages; anti-delete account & ID validation & push guard;
     VIP presence routing in putUser (skipping fromCache alerts),
     TL_updateShortMessage, and TL_updateEncryptedChatTyping; loadPinnedDialogs
     persist server pins even when d == null after putDialogs; compact
     maxServerIdx in colgramApplyFolderLocalPins; chain reorderPinnedDialogs
     in addDialogToFolder Undo callback; migrateDialogs folder 0 only.
   - SecretChatHelper.java: account/muted anti-delete guards, SQLite
     random_ids resolution on storageQueue, and history_deleted discard guard.
   - DialogsActivity.java: set minPinnedNum = 0 when filter.pinnedDialogs empty.
   - ColgramPresenceMonitorEngine.java (patched in Telegram-Src): gate
     onForegroundTimerTick to selectedAccount and key lastQueriedOutboxMsgId /
     backfilledUserAttempted by account:userId.

3. FLAG_SECURE & Traffic Dedup:
   - FloatingHost.java & RtmpStreamActivity.java: guard FLAG_SECURE with
     !ColgramHookHandler.shouldBypassFlagSecure().
   - DownloadController.java & FileLoader.java: replace mutating
     shouldBlockAutoDownload(...) with read-only canBlockAutoDownload(...) +
     recordBlockedOnce(...) using stable per-message / per-document keys.
"""
from __future__ import annotations

import os
from typing import Callable, Optional, Sequence, Tuple


def _read_norm(path: str) -> Tuple[str, str]:
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        raw = fh.read()
    eol = "\r\n" if "\r\n" in raw else "\n"
    return raw.replace("\r\n", "\n"), eol


def _write_norm(path: str, norm: str, eol: str) -> bool:
    with open(path, "w", encoding="utf-8", newline="") as fh:
        fh.write(norm.replace("\n", eol))
    return True


def _patch_once(
    path: str,
    anchors: Sequence[str],
    replacement: str,
    label: str,
    marker: str = "",
    already_markers: Sequence[str] = (),
    eol_patch_fn: Optional[Callable[[str, str, str, str], bool]] = None,
) -> bool:
    if not os.path.isfile(path):
        if eol_patch_fn is not None:
            return bool(eol_patch_fn(path, anchors[0], replacement, label))
        raise RuntimeError(f"cg81_audit_fixes_patches: missing file {path} for {label}")
    norm, eol = _read_norm(path)
    new_norm = replacement.replace("\r\n", "\n")
    marker_norm = marker.replace("\r\n", "\n") if marker else ""
    if (marker_norm and marker_norm in norm) or (new_norm and new_norm in norm):
        return False
    for am in already_markers:
        if am and am.replace("\r\n", "\n") in norm:
            return False
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    if _tlm.is_replacement_present(norm, new_norm):
        return False
    for anchor in anchors:
        old_norm = anchor.replace("\r\n", "\n")
        matched = _tlm.find_matching_anchor(norm, old_norm, new_norm)
        if matched is not None:
            m_old, m_new = matched
            if eol_patch_fn is not None:
                return bool(eol_patch_fn(path, m_old, m_new, label))
            return _write_norm(path, norm.replace(m_old, m_new, 1), eol)
    if eol_patch_fn is not None:
        return bool(eol_patch_fn(path, anchors[0], replacement, label))
    raise RuntimeError(f"cg81_audit_fixes_patches: missing anchor for {label} in {path}")


def _patch_notifications_controller(msg_dir: str, eol_patch_fn) -> int:
    path = os.path.join(msg_dir, "NotificationsController.java")
    changed = 0

    # 1a. processNewMessages: track stale FCM removals, pass 5-arg overload, and clear stale FCM spam immediately.
    if _patch_once(
        path,
        [
            "            int popup = 0;\n"
            "            boolean hasScheduled = false;\n\n"
            "            for (int a = 0; a < messageObjects.size(); a++) {\n"
            "                MessageObject messageObject = messageObjects.get(a);\n"
            "                // Colgram: silently suppress notifications for ads/spam, muted users/chats,\n"
            "                // and 1-on-1 DM Instant Auto-Delete Mute dialogs BEFORE any sound/vibration/banner.\n"
            "                if (messageObject != null && messageObject.messageOwner != null\n"
            "                        // COLGRAM_CG65_ANTIPING_SILENCE_ARG_NEW = 1\n"
            "                        && (org.colgram.core.ColgramHookHandler.shouldSilenceNotificationsFrom(currentAccount, messageObject.getFromChatId())\n"
            "                                || ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject))) {\n"
            "                    if (BuildVars.LOGS_ENABLED) {\n"
            "                        FileLog.d(\"colgram: notification suppressed for dialog \" + messageObject.getDialogId() + \" sender \" + messageObject.getFromChatId());\n"
            "                    }\n"
            "                    continue;\n"
            "                }",
        ],
        "            int popup = 0;\n"
        "            boolean hasScheduled = false;\n"
        "            boolean colgramRemovedStaleFcm = false;\n\n"
        "            for (int a = 0; a < messageObjects.size(); a++) {\n"
        "                MessageObject messageObject = messageObjects.get(a);\n"
        "                // Colgram: silently suppress notifications for ads/spam, muted users/chats,\n"
        "                // and 1-on-1 DM Instant Auto-Delete Mute dialogs BEFORE any sound/vibration/banner.\n"
        "                // COLGRAM_CG81_STALE_FCM_CLEANUP = 1\n"
        "                if (messageObject != null && messageObject.messageOwner != null\n"
        "                        // COLGRAM_CG65_ANTIPING_SILENCE_ARG_NEW = 1\n"
        "                        && (org.colgram.core.ColgramHookHandler.shouldSilenceNotificationsFrom(currentAccount, messageObject.getFromChatId())\n"
        "                                || ColgramNativeColemailerBridge.shouldSuppressNotification(\n"
        "                                        currentAccount, messageObject.getDialogId(), messageObject.messageOwner, isFcm, messageObject.isSupergroup()))) {\n"
        "                    if (!isFcm) {\n"
        "                        long colgramOrigDid = messageObject.getDialogId();\n"
        "                        long colgramDictDid;\n"
        "                        if (messageObject.isStoryReactionPush) {\n"
        "                            colgramDictDid = colgramOrigDid;\n"
        "                        } else if (messageObject.messageOwner.peer_id != null && messageObject.messageOwner.peer_id.channel_id != 0) {\n"
        "                            colgramDictDid = -messageObject.messageOwner.peer_id.channel_id;\n"
        "                        } else {\n"
        "                            colgramDictDid = 0;\n"
        "                        }\n"
        "                        int colgramMid = messageObject.getId();\n"
        "                        SparseArray<MessageObject> colgramSparse = pushMessagesDict.get(colgramDictDid);\n"
        "                        MessageObject colgramOldFcm = colgramSparse != null ? colgramSparse.get(colgramMid) : null;\n"
        "                        if (colgramOldFcm == null && messageObject.messageOwner.random_id != 0) {\n"
        "                            MessageObject colgramRndFcm = fcmRandomMessagesDict.get(messageObject.messageOwner.random_id);\n"
        "                            if (colgramRndFcm != null && colgramRndFcm.isFcmMessage()) {\n"
        "                                colgramOldFcm = colgramRndFcm;\n"
        "                                fcmRandomMessagesDict.remove(messageObject.messageOwner.random_id);\n"
        "                            }\n"
        "                        }\n"
        "                        if (colgramOldFcm != null && colgramOldFcm.isFcmMessage()) {\n"
        "                            if (colgramSparse != null) {\n"
        "                                colgramSparse.remove(colgramMid);\n"
        "                            }\n"
        "                            pushMessages.remove(colgramOldFcm);\n"
        "                            delayedPushMessages.remove(colgramOldFcm);\n"
        "                            final MessageObject colgramOldPopup = colgramOldFcm;\n"
        "                            AndroidUtilities.runOnUIThread(() -> popupMessages.remove(colgramOldPopup));\n"
        "                            boolean colgramHasRemainingForDialog = false;\n"
        "                            if (colgramSparse != null) {\n"
        "                                for (int si = 0, sn = colgramSparse.size(); si < sn; si++) {\n"
        "                                    MessageObject rem = colgramSparse.valueAt(si);\n"
        "                                    if (rem != null && rem.getDialogId() == colgramOrigDid) {\n"
        "                                        colgramHasRemainingForDialog = true;\n"
        "                                        break;\n"
        "                                    }\n"
        "                                }\n"
        "                            }\n"
        "                            if (!colgramHasRemainingForDialog) {\n"
        "                                removeNotificationsForDialog(colgramOrigDid);\n"
        "                            }\n"
        "                            colgramRemovedStaleFcm = true;\n"
        "                        }\n"
        "                    }\n"
        "                    if (BuildVars.LOGS_ENABLED) {\n"
        "                        FileLog.d(\"colgram: notification suppressed for dialog \" + messageObject.getDialogId() + \" sender \" + messageObject.getFromChatId());\n"
        "                    }\n"
        "                    continue;\n"
        "                }",
        "NotificationsController.processNewMessages clear stale FCM spam notifications and pass isSupergroup (CG81)",
        marker="// COLGRAM_CG81_STALE_FCM_CLEANUP = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "            if (storiesUpdated) {\n"
            "                updateStoryPushesRunnable();\n"
            "            }\n"
            "            if (countDownLatch != null) {",
        ],
        "            // COLGRAM_CG81_STALE_FCM_REFRESH = 1\n"
        "            if (colgramRemovedStaleFcm) {\n"
        "                showOrUpdateNotification(false);\n"
        "            }\n"
        "            if (storiesUpdated) {\n"
        "                updateStoryPushesRunnable();\n"
        "            }\n"
        "            if (countDownLatch != null) {",
        "NotificationsController.processNewMessages flush showOrUpdateNotification after stale FCM removal (CG81)",
        marker="// COLGRAM_CG81_STALE_FCM_REFRESH = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 1b. Pass isSupergroup() into remaining shouldSuppressNotification sites in NotificationsController.
    remaining_sites = [
        (
            "                        if (org.colgram.core.ColgramHookHandler.shouldSilenceNotificationsFrom(currentAccount, messageObject.getFromChatId())\n"
            "                                || ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject)) {",
            "                        if (org.colgram.core.ColgramHookHandler.shouldSilenceNotificationsFrom(currentAccount, messageObject.getFromChatId())\n"
            "                                || ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject.getDialogId(), messageObject.messageOwner, messageObject.isFcmMessage(), messageObject.isSupergroup())) {",
            "NotificationsController.processEditedMessages pass 5-arg shouldSuppressNotification (CG81)",
            "shouldSuppressNotification(currentAccount, messageObject.getDialogId(), messageObject.messageOwner, messageObject.isFcmMessage(), messageObject.isSupergroup())) {\n                            updated = true;",
        ),
        (
            "                if (messageObject.messageOwner.mentioned && !ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject)) {",
            "                if (messageObject.messageOwner.mentioned && !ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject.getDialogId(), messageObject.messageOwner, isFcm, messageObject.isSupergroup())) {",
            "NotificationsController.processNewMessages mention check pass 5-arg shouldSuppressNotification (CG81)",
            "shouldSuppressNotification(currentAccount, messageObject.getDialogId(), messageObject.messageOwner, isFcm, messageObject.isSupergroup())) {\n                    if (!allowPinned",
        ),
        (
            "                    if (org.colgram.core.ColgramHookHandler.shouldSilenceNotificationsFrom(currentAccount, messageObject.getFromChatId())\n"
            "                            || ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject)) {",
            "                    if (org.colgram.core.ColgramHookHandler.shouldSilenceNotificationsFrom(currentAccount, messageObject.getFromChatId())\n"
            "                            || ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject.getDialogId(), messageObject.messageOwner, messageObject.isFcmMessage(), messageObject.isSupergroup())) {",
            "NotificationsController.processLoadedUnreadMessages #1 pass 5-arg shouldSuppressNotification (CG81)",
            "shouldSuppressNotification(currentAccount, messageObject.getDialogId(), messageObject.messageOwner, messageObject.isFcmMessage(), messageObject.isSupergroup())) {\n                        continue;",
        ),
        (
            "                    if (messageObject.messageOwner.mentioned && !ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject)) {\n"
            "                        dialog_id = messageObject.getFromChatId();",
            "                    if (messageObject.messageOwner.mentioned && !ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject.getDialogId(), messageObject.messageOwner, messageObject.isFcmMessage(), messageObject.isSupergroup())) {\n"
            "                        dialog_id = messageObject.getFromChatId();",
            "NotificationsController.processLoadedUnreadMessages mention #1 pass 5-arg shouldSuppressNotification (CG81)",
            "shouldSuppressNotification(currentAccount, messageObject.getDialogId(), messageObject.messageOwner, messageObject.isFcmMessage(), messageObject.isSupergroup())) {\n                        dialog_id = messageObject.getFromChatId();",
        ),
        (
            "                            && (org.colgram.core.ColgramHookHandler.shouldSilenceNotificationsFrom(currentAccount, messageObject.getFromChatId())\n"
            "                                    || ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject))) {",
            "                            && (org.colgram.core.ColgramHookHandler.shouldSilenceNotificationsFrom(currentAccount, messageObject.getFromChatId())\n"
            "                                    || ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject.getDialogId(), messageObject.messageOwner, messageObject.isFcmMessage(), messageObject.isSupergroup()))) {",
            "NotificationsController.processLoadedUnreadMessages #2 pass 5-arg shouldSuppressNotification (CG81)",
            "shouldSuppressNotification(currentAccount, messageObject.getDialogId(), messageObject.messageOwner, messageObject.isFcmMessage(), messageObject.isSupergroup()))) {\n                        continue;",
        ),
        (
            "                    if (messageObject.messageOwner.mentioned && !ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject)) {\n"
            "                        dialogId = messageObject.getFromChatId();",
            "                    if (messageObject.messageOwner.mentioned && !ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject.getDialogId(), messageObject.messageOwner, messageObject.isFcmMessage(), messageObject.isSupergroup())) {\n"
            "                        dialogId = messageObject.getFromChatId();",
            "NotificationsController.processLoadedUnreadMessages mention #2 pass 5-arg shouldSuppressNotification (CG81)",
            "shouldSuppressNotification(currentAccount, messageObject.getDialogId(), messageObject.messageOwner, messageObject.isFcmMessage(), messageObject.isSupergroup())) {\n                        dialogId = messageObject.getFromChatId();",
        ),
        (
            "            if (lastMessageObject.messageOwner.mentioned && !ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, lastMessageObject)) {",
            "            if (lastMessageObject.messageOwner.mentioned && !ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, lastMessageObject.getDialogId(), lastMessageObject.messageOwner, lastMessageObject.isFcmMessage(), lastMessageObject.isSupergroup())) {",
            "NotificationsController override_dialog_id pass 5-arg shouldSuppressNotification (CG81)",
            "lastMessageObject.messageOwner, lastMessageObject.isFcmMessage(), lastMessageObject.isSupergroup())) {",
        ),
    ]
    for old, new, label, marker in remaining_sites:
        if _patch_once(path, [old], new, label, marker=marker, eol_patch_fn=eol_patch_fn):
            changed += 1

    return changed


def _patch_messages_storage(msg_dir: str, eol_patch_fn) -> int:
    path = os.path.join(msg_dir, "MessagesStorage.java")
    changed = 0

    # 1. Helper to call preFilterIncomingMessagesWithChatsAndUsers with ArrayList<Chat>/ArrayList<User>.
    if _patch_once(
        path,
        [
            "    private void colgramPreFilterSpamMentions(ArrayList<TLRPC.Message> messages) {",
        ],
        "    // COLGRAM_CG81_PREFILTER_WITH_MAPS = 1\n"
        "    private void colgramPreFilterMessagesWithMaps(ArrayList<TLRPC.Message> messages, ArrayList<TLRPC.Chat> chats, ArrayList<TLRPC.User> users) {\n"
        "        if (messages == null || messages.isEmpty()) {\n"
        "            return;\n"
        "        }\n"
        "        java.util.HashMap<Long, TLRPC.Chat> chatMap = null;\n"
        "        if (chats != null && !chats.isEmpty()) {\n"
        "            chatMap = new java.util.HashMap<>(chats.size() * 2);\n"
        "            for (int i = 0, n = chats.size(); i < n; i++) {\n"
        "                TLRPC.Chat c = chats.get(i);\n"
        "                if (c != null) chatMap.put(c.id, c);\n"
        "            }\n"
        "        }\n"
        "        java.util.HashMap<Long, TLRPC.User> userMap = null;\n"
        "        if (users != null && !users.isEmpty()) {\n"
        "            userMap = new java.util.HashMap<>(users.size() * 2);\n"
        "            for (int i = 0, n = users.size(); i < n; i++) {\n"
        "                TLRPC.User u = users.get(i);\n"
        "                if (u != null) userMap.put(u.id, u);\n"
        "            }\n"
        "        }\n"
        "        ColgramNativeColemailerBridge.preFilterIncomingMessagesWithChatsAndUsers(currentAccount, messages, chatMap, userMap);\n"
        "    }\n\n"
        "    private void colgramPreFilterSpamMentions(ArrayList<TLRPC.Message> messages) {",
        "MessagesStorage add colgramPreFilterMessagesWithMaps helper (CG81)",
        marker="// COLGRAM_CG81_PREFILTER_WITH_MAPS = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 2. putMessages(messages_Messages, ...) pre-filter group messages for ALL load_type values.
    if _patch_once(
        path,
        [
            "                    if (messages.messages.isEmpty()) {\n"
            "                        if (load_type == LOAD_BACKWARD) {\n"
            "                            doneHolesInTable(holesTableName, dialogId, max_id, threadMessageId);\n"
            "                            doneHolesInMedia(dialogId, max_id, -1, threadMessageId);\n"
            "                        }\n"
            "                        return;\n"
            "                    }\n"
            "                    database.beginTransaction();",
        ],
        "                    if (messages.messages.isEmpty()) {\n"
        "                        if (load_type == LOAD_BACKWARD) {\n"
        "                            doneHolesInTable(holesTableName, dialogId, max_id, threadMessageId);\n"
        "                            doneHolesInMedia(dialogId, max_id, -1, threadMessageId);\n"
        "                        }\n"
        "                        return;\n"
        "                    }\n"
        "                    // COLGRAM_CG81_PUT_MSGS_PREFILTER_ALL = 1\n"
        "                    if (dialogId < 0L && mode == 0) {\n"
        "                        colgramPreFilterMessagesWithMaps(messages.messages, messages.chats, messages.users);\n"
        "                    }\n"
        "                    database.beginTransaction();",
        "MessagesStorage.putMessages pre-filter group messages with chats/users for all load_types (CG81)",
        marker="// COLGRAM_CG81_PUT_MSGS_PREFILTER_ALL = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 3. putDialogsInternal & overwriteChannel pass chats/users maps.
    if _patch_once(
        path,
        [
            "            // COLGRAM_CG65_ANTIPING_PUT_DIALOGS = 1\n"
            "            colgramPreFilterSpamMentions(dialogs.messages);",
        ],
        "            // COLGRAM_CG65_ANTIPING_PUT_DIALOGS = 1\n"
        "            // COLGRAM_CG81_PUT_DIALOGS_MAPS = 1\n"
        "            colgramPreFilterMessagesWithMaps(dialogs.messages, dialogs.chats, dialogs.users);",
        "MessagesStorage.putDialogsInternal pass chats/users maps to spam pre-filter (CG81)",
        marker="// COLGRAM_CG81_PUT_DIALOGS_MAPS = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                // COLGRAM_CG65_ANTIPING_OVERWRITE_CHANNEL = 1\n"
            "                colgramPreFilterSpamMentions(difference.messages);",
        ],
        "                // COLGRAM_CG65_ANTIPING_OVERWRITE_CHANNEL = 1\n"
        "                // COLGRAM_CG81_OVERWRITE_CH_MAPS = 1\n"
        "                colgramPreFilterMessagesWithMaps(difference.messages, difference.chats, difference.users);",
        "MessagesStorage.overwriteChannel pass chats/users maps to spam pre-filter (CG81)",
        marker="// COLGRAM_CG81_OVERWRITE_CH_MAPS = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 4. getDialogs: clamp unread_mentions_count from cache.
    if _patch_once(
        path,
        [
            "                        dialog.unread_mentions_count = cursor.intValue(15);\n"
            "                        int dialog_flags = cursor.intValue(16);",
        ],
        "                        dialog.unread_mentions_count = cursor.intValue(15);\n"
        "                        // COLGRAM_CG81_GET_DIALOGS_CLAMP_MENTIONS = 1\n"
        "                        if (!DialogObject.isEncryptedDialog(dialog.id) && dialog.unread_mentions_count > 0) {\n"
        "                            dialog.unread_mentions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
        "                                    ApplicationLoader.applicationContext, currentAccount, dialog.id,\n"
        "                                    dialog.unread_mentions_count, dialog.top_message, -1, true);\n"
        "                        }\n"
        "                        int dialog_flags = cursor.intValue(16);",
        "MessagesStorage.getDialogs clamp unread_mentions_count via ColgramLocalReadStore (CG81)",
        marker="// COLGRAM_CG81_GET_DIALOGS_CLAMP_MENTIONS = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 5. markMentionMessageAsRead: clamp unread_count_i when already locally read (no double-decrement).
    if _patch_once(
        path,
        [
            "                    getMessagesController().processDialogsUpdateRead(null, sparseArray);\n"
            "                }\n\n"
            "                database.executeFast(String.format(Locale.US, \"UPDATE messages_topics SET read_state = read_state | 2 WHERE mid = %d AND uid = %d\", messageId, dialogId)).stepThis().dispose();",
        ],
        "                    getMessagesController().processDialogsUpdateRead(null, sparseArray);\n"
        "                } else if (org.colgram.core.ColgramLocalReadStore.isMentionLocallyRead(ApplicationLoader.applicationContext, currentAccount, did, messageId)) {\n"
        "                    // COLGRAM_CG81_MARK_MENTION_LOCAL_CLAMP = 1\n"
        "                    cursor = database.queryFinalized(\"SELECT unread_count_i FROM dialogs WHERE did = \" + did);\n"
        "                    int colgramCurMentions = 0;\n"
        "                    if (cursor.next()) {\n"
        "                        colgramCurMentions = cursor.intValue(0);\n"
        "                    }\n"
        "                    cursor.dispose();\n"
        "                    cursor = null;\n"
        "                    int colgramClampedMentions = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
        "                            ApplicationLoader.applicationContext, currentAccount, did, colgramCurMentions, 0, -1, true);\n"
        "                    if (colgramClampedMentions < colgramCurMentions) {\n"
        "                        database.executeFast(String.format(Locale.US, \"UPDATE dialogs SET unread_count_i = %d WHERE did = %d\", colgramClampedMentions, did)).stepThis().dispose();\n"
        "                        LongSparseIntArray sparseArray = new LongSparseIntArray(1);\n"
        "                        sparseArray.put(did, colgramClampedMentions);\n"
        "                        if (colgramClampedMentions == 0) {\n"
        "                            updateFiltersReadCounter(null, sparseArray, true);\n"
        "                        }\n"
        "                        getMessagesController().processDialogsUpdateRead(null, sparseArray);\n"
        "                    }\n"
        "                }\n\n"
        "                database.executeFast(String.format(Locale.US, \"UPDATE messages_topics SET read_state = read_state | 2 WHERE mid = %d AND uid = %d\", messageId, dialogId)).stepThis().dispose();",
        "MessagesStorage.markMentionMessageAsRead clamp unread_count_i for locally read mentions without double-decrement (CG81)",
        marker="// COLGRAM_CG81_MARK_MENTION_LOCAL_CLAMP = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 6. putMessagesInternal: clear media_unread for locally played voice/video notes before serializing.
    if _patch_once(
        path,
        [
            "                    MessageObject.normalizeFlags(message);\n"
            "                    keepSavedTranscription(message, messageId);\n"
            "                    NativeByteBuffer data = new NativeByteBuffer(message.getObjectSize());\n"
            "                    message.serializeToStream(data);\n\n"
            "                    boolean updateDialog = true;",
            "                    MessageObject.normalizeFlags(message);\n"
            "                    NativeByteBuffer data = new NativeByteBuffer(message.getObjectSize());\n"
            "                    message.serializeToStream(data);\n\n"
            "                    boolean updateDialog = true;",
        ],
        "                    // COLGRAM_CG81_CONTENT_READ_RESTORE_STORAGE = 1\n"
        "                    if (message.media_unread && !message.out && !DialogObject.isEncryptedDialog(message.dialog_id) && message.id > 0\n"
        "                            && org.colgram.core.ColgramLocalReadStore.isContentLocallyRead(\n"
        "                                    ApplicationLoader.applicationContext, currentAccount, message.dialog_id, message.id)) {\n"
        "                        message.media_unread = false;\n"
        "                    }\n"
        "                    MessageObject.normalizeFlags(message);\n"
        + ("                    keepSavedTranscription(message, messageId);\n" if (os.path.isfile(path) and "keepSavedTranscription(message, messageId);" in open(path, "r", encoding="utf-8", errors="ignore").read()) else "")
        + "                    NativeByteBuffer data = new NativeByteBuffer(message.getObjectSize());\n"
        "                    message.serializeToStream(data);\n\n"
        "                    boolean updateDialog = true;",
        "MessagesStorage.putMessagesInternal restore locally played voice/video-note media_unread=false (CG81)",
        marker="// COLGRAM_CG81_CONTENT_READ_RESTORE_STORAGE = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 7. updateChatInfoInternal: honor isGhostOnlyDialog alongside isGhostReadEnabled.
    if _patch_once(
        path,
        [
            "                        } else if (org.colgram.core.ColgramConfig.isGhostReadEnabled()) {\n"
            "                            int colgramServerChReadMax = info.read_inbox_max_id;",
        ],
        "                        } else if (org.colgram.core.ColgramConfig.isGhostReadEnabled()\n"
        "                                || org.colgram.core.ColgramLocalReadStore.isGhostOnlyDialog(ApplicationLoader.applicationContext, currentAccount, -info.id)) { // COLGRAM_CG81_CHATINFO_GHOST_ONLY = 1\n"
        "                            int colgramServerChReadMax = info.read_inbox_max_id;",
        "MessagesStorage.updateChatInfoInternal honor isGhostOnlyDialog (CG81)",
        marker="// COLGRAM_CG81_CHATINFO_GHOST_ONLY = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    return changed


def _patch_topics_controller(msg_dir: str, eol_patch_fn) -> int:
    path = os.path.join(msg_dir, "TopicsController.java")
    return int(_patch_once(
        path,
        [
            "        long dialogId = chatId > 0 ? -chatId : chatId;\n"
            "        int localTopicMax = org.colgram.core.ColgramLocalReadStore.getLocalTopicReadMax(",
        ],
        "        long dialogId = chatId > 0 ? -chatId : chatId;\n"
        "        // COLGRAM_CG81_TOPIC_CLAMP_MENTIONS = 1\n"
        "        if (topic.unread_mentions_count > 0) {\n"
        "            topic.unread_mentions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
        "                    ApplicationLoader.applicationContext, currentAccount, dialogId,\n"
        "                    topic.unread_mentions_count, topic.top_message, -1, true);\n"
        "        }\n"
        "        int localTopicMax = org.colgram.core.ColgramLocalReadStore.getLocalTopicReadMax(",
        "TopicsController.colgramClampTopicLocalRead clamp unread_mentions_count (CG81)",
        marker="// COLGRAM_CG81_TOPIC_CLAMP_MENTIONS = 1",
        eol_patch_fn=eol_patch_fn,
    ))


def _patch_chat_activity(ui_dir: str, eol_patch_fn) -> int:
    path = os.path.join(ui_dir, "ChatActivity.java")
    changed = 0

    # 1. loadLastUnreadMention: validate local mention via interceptIncomingSpamPing even when hasAllMentionsLocal == true.
    if _patch_once(
        path,
        [
            "        if (hasAllMentionsLocal) {\n"
            "            getMessagesStorage().getUnreadMention(dialog_id, getTopicId(), param -> {\n"
            "                if (param == 0) {\n"
            "                    hasAllMentionsLocal = false;\n"
            "                    loadLastUnreadMention();\n"
            "                } else {\n"
            "                    scrollToMessageId(param, 0, false, 0, true, 0);\n"
            "                }\n"
            "            });",
        ],
        "        if (hasAllMentionsLocal) {\n"
        "            // COLGRAM_CG81_LOCAL_MENTION_SPAM_CHECK = 1\n"
        "            getMessagesStorage().getUnreadMention(dialog_id, getTopicId(), param -> {\n"
        "                if (param == 0) {\n"
        "                    colgramSpamMentionSkipCount = 0;\n"
        "                    hasAllMentionsLocal = false;\n"
        "                    loadLastUnreadMention();\n"
        "                } else {\n"
        "                    final MessageObject colgramLocalMo = messagesDict[0].get(param);\n"
        "                    if (colgramLocalMo != null && colgramLocalMo.messageOwner != null) {\n"
        "                        if (org.telegram.messenger.ColgramNativeColemailerBridge.interceptIncomingSpamPing(currentAccount, colgramLocalMo.messageOwner)) {\n"
        "                            getMessagesStorage().markMentionMessageAsRead(dialog_id, param, dialog_id);\n"
        "                            if (newMentionsCount > 0) {\n"
        "                                newMentionsCount--;\n"
        "                            }\n"
        "                            if (sideControlsButtonsLayout != null) {\n"
        "                                sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
        "                            }\n"
        "                            if (newMentionsCount > 0 && colgramSpamMentionSkipCount < 100) {\n"
        "                                colgramSpamMentionSkipCount++;\n"
        "                                loadLastUnreadMention();\n"
        "                            } else {\n"
        "                                colgramSpamMentionSkipCount = 0;\n"
        "                                if (newMentionsCount <= 0) {\n"
        "                                    showMentionDownButton(false, true);\n"
        "                                }\n"
        "                            }\n"
        "                            return;\n"
        "                        }\n"
        "                        colgramSpamMentionSkipCount = 0;\n"
        "                        scrollToMessageId(param, 0, false, 0, true, 0);\n"
        "                    } else {\n"
        "                        final long colgramMentDid = dialog_id;\n"
        "                        final int colgramMentId = param;\n"
        "                        getMessagesStorage().getStorageQueue().postRunnable(() -> {\n"
        "                            final TLRPC.Message colgramDbMsg = getMessagesStorage().getMessage(colgramMentDid, colgramMentId);\n"
        "                            final boolean colgramDbSpam = colgramDbMsg != null\n"
        "                                    && org.telegram.messenger.ColgramNativeColemailerBridge.interceptIncomingSpamPing(currentAccount, colgramDbMsg);\n"
        "                            AndroidUtilities.runOnUIThread(() -> {\n"
        "                                if (finishing) return;\n"
        "                                if (colgramDbSpam) {\n"
        "                                    getMessagesStorage().markMentionMessageAsRead(colgramMentDid, colgramMentId, colgramMentDid);\n"
        "                                    if (newMentionsCount > 0) {\n"
        "                                        newMentionsCount--;\n"
        "                                    }\n"
        "                                    if (sideControlsButtonsLayout != null) {\n"
        "                                        sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
        "                                    }\n"
        "                                    if (newMentionsCount > 0 && colgramSpamMentionSkipCount < 100) {\n"
        "                                        colgramSpamMentionSkipCount++;\n"
        "                                        loadLastUnreadMention();\n"
        "                                    } else {\n"
        "                                        colgramSpamMentionSkipCount = 0;\n"
        "                                        if (newMentionsCount <= 0) {\n"
        "                                            showMentionDownButton(false, true);\n"
        "                                        }\n"
        "                                    }\n"
        "                                } else {\n"
        "                                    colgramSpamMentionSkipCount = 0;\n"
        "                                    scrollToMessageId(colgramMentId, 0, false, 0, true, 0);\n"
        "                                }\n"
        "                            });\n"
        "                        });\n"
        "                    }\n"
        "                }\n"
        "            });",
        "ChatActivity.loadLastUnreadMention validate local mentions via interceptIncomingSpamPing (CG81)",
        marker="// COLGRAM_CG81_LOCAL_MENTION_SPAM_CHECK = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 2. Clamp res.count when res.messages.isEmpty().
    if _patch_once(
        path,
        [
            "                if (res.messages == null || res.messages.isEmpty()) {\n"
            "                    colgramSpamMentionSkipCount = 0;\n"
            "                    colgramSpamMentionCursor = -1;\n"
            "                    newMentionsCount = res.count;\n"
            "                    messagesStorage.resetMentionsCount(dialog_id, getTopicId(), newMentionsCount);",
        ],
        "                if (res.messages == null || res.messages.isEmpty()) {\n"
        "                    colgramSpamMentionSkipCount = 0;\n"
        "                    colgramSpamMentionCursor = -1;\n"
        "                    // COLGRAM_CG81_EMPTY_MENTION_CLAMP = 1\n"
        "                    TLRPC.Dialog colgramMentDlg = getMessagesController().dialogs_dict.get(dialog_id);\n"
        "                    int colgramTopMsg = colgramMentDlg != null ? colgramMentDlg.top_message : 0;\n"
        "                    newMentionsCount = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
        "                            ApplicationLoader.applicationContext, currentAccount, dialog_id,\n"
        "                            res.count, colgramTopMsg, 0, false);\n"
        "                    messagesStorage.resetMentionsCount(dialog_id, getTopicId(), newMentionsCount);",
        "ChatActivity.loadLastUnreadMention clamp res.count when empty (CG81)",
        marker="// COLGRAM_CG81_EMPTY_MENTION_CLAMP = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 3. Reconcile group mentions on chat open when loaded_mentions_count > 0.
    if _patch_once(
        path,
        [
            "                    if (loaded_mentions_count != 0) {\n"
            "                        showMentionDownButton(true, true);\n"
            "                        if (sideControlsButtonsLayout != null) {\n"
            "                            sideControlsButtonsLayout.setButtonCount(\n"
            "                                ChatActivitySideControlsButtonsLayout.BUTTON_MENTION,\n"
            "                                newMentionsCount = loaded_mentions_count, true);\n"
            "                        }\n"
            "                    }",
        ],
        "                    if (loaded_mentions_count != 0) {\n"
        "                        showMentionDownButton(true, true);\n"
        "                        if (sideControlsButtonsLayout != null) {\n"
        "                            sideControlsButtonsLayout.setButtonCount(\n"
        "                                ChatActivitySideControlsButtonsLayout.BUTTON_MENTION,\n"
        "                                newMentionsCount = loaded_mentions_count, true);\n"
        "                        }\n"
        "                        // COLGRAM_CG81_OPEN_CHAT_RECONCILE_MENTIONS = 1\n"
        "                        if (dialog_id < 0L && loaded_mentions_count > 0) {\n"
        "                            TLRPC.Dialog colgramOpenDlg = getMessagesController().dialogs_dict.get(dialog_id);\n"
        "                            if (colgramOpenDlg == null) {\n"
        "                                colgramOpenDlg = new TLRPC.TL_dialog();\n"
        "                                colgramOpenDlg.id = dialog_id;\n"
        "                                colgramOpenDlg.unread_mentions_count = loaded_mentions_count;\n"
        "                            }\n"
        "                            org.telegram.messenger.ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, colgramOpenDlg);\n"
        "                        }\n"
        "                    }",
        "ChatActivity reconcile group mentions on chat open when unread_mentions_count > 0 (CG81)",
        marker="// COLGRAM_CG81_OPEN_CHAT_RECONCILE_MENTIONS = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    return changed


def _patch_connections_manager(java_dir: str, eol_patch_fn) -> int:
    path = os.path.join(java_dir, "org", "telegram", "tgnet", "ConnectionsManager.java")
    changed = 0

    if _patch_once(
        path,
        [
            "            case \"TL_payments_getStarsStatus\":\n"
            "                return true;",
        ],
        "            case \"TL_payments_getStarsStatus\":\n"
        "            // COLGRAM_CG81_BOT_FORBIDDEN_QR = 1\n"
        "            case \"TL_contacts_exportNoPaidMessagesToken\":\n"
        "            case \"TL_messages_setShareTheme\":\n"
        "                return true;",
        "ConnectionsManager.colgramIsBotForbiddenRequest add QR share RPCs (CG81)",
        marker="// COLGRAM_CG81_BOT_FORBIDDEN_QR = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                || object instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_incrementStoryViews\n"
            "                || object instanceof org.telegram.tgnet.tl.TL_account.setPrivacy;\n"
            "    }",
        ],
        "                || object instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_incrementStoryViews\n"
        "                || object instanceof org.telegram.tgnet.tl.TL_account.setPrivacy\n"
        "                // COLGRAM_CG81_ONLINE_TRIGGER_RPCS = 1\n"
        "                || object instanceof TLRPC.TL_messages_sendEncrypted\n"
        "                || object instanceof TLRPC.TL_messages_sendEncryptedFile\n"
        "                || object instanceof TLRPC.TL_messages_sendEncryptedService\n"
        "                || object instanceof TLRPC.TL_messages_sendScheduledMessages\n"
        "                || object instanceof TLRPC.TL_messages_deleteHistory\n"
        "                || object instanceof TLRPC.TL_channels_leaveChannel\n"
        "                || object instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_sendStory\n"
        "                || object instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_sendReaction\n"
        "                || object instanceof TLRPC.TL_messages_toggleDialogPin\n"
        "                || object instanceof TLRPC.TL_messages_reorderPinnedDialogs\n"
        "                || object instanceof TLRPC.TL_folders_editPeerFolders\n"
        "                || object instanceof org.telegram.tgnet.tl.TL_account.updateProfile\n"
        "                || object instanceof org.telegram.tgnet.tl.TL_account.updateUsername\n"
        "                || object instanceof org.telegram.tgnet.tl.TL_account.updateEmojiStatus\n"
        "                || object instanceof TLRPC.TL_photos_uploadProfilePhoto;\n"
        "    }",
        "ConnectionsManager.colgramIsOnlineTriggeringRequest add 15 mutating RPCs (CG81)",
        marker="// COLGRAM_CG81_ONLINE_TRIGGER_RPCS = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "        if (org.colgram.core.ColgramConfig.isStealthStoriesEnabled()\n"
            "                && (object instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_readStories\n"
            "                        || object instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_incrementStoryViews)) {",
        ],
        "        // COLGRAM_CG81_FW_STEALTH_OR_GHOST_STORIES = 1\n"
        "        if ((org.colgram.core.ColgramConfig.isStealthStoriesEnabled()\n"
        "                || org.colgram.core.ColgramConfig.isGhostReadEnabled())\n"
        "                && (object instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_readStories\n"
        "                        || object instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_incrementStoryViews)) {",
        "ConnectionsManager.colgramShouldDropFirewallRequest gate story drops on stealth or ghost read (CG81)",
        marker="// COLGRAM_CG81_FW_STEALTH_OR_GHOST_STORIES = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    return changed


def _patch_qr_share_and_stories(ui_dir: str, eol_patch_fn) -> int:
    changed = 0
    qss_path = os.path.join(ui_dir, "QrShare", "QrShareServer.java")
    if _patch_once(
        qss_path,
        [
            "    private void requestToken(boolean revoke, boolean temporary) {\n"
            "        // the latest request wins, e.g. when the timer is switched on and off quickly",
        ],
        "    // COLGRAM_CG81_QR_BOT_GUARD = 1\n"
        "    private boolean colgramIsBotAccount() {\n"
        "        final TLRPC.User u = UserConfig.getInstance(account).getCurrentUser();\n"
        "        return u != null && u.bot;\n"
        "    }\n\n"
        "    private void requestToken(boolean revoke, boolean temporary) {\n"
        "        if (colgramIsBotAccount()) {\n"
        "            return;\n"
        "        }\n"
        "        // the latest request wins, e.g. when the timer is switched on and off quickly",
        "QrShareServer.requestToken short-circuit for bot accounts (CG81)",
        marker="// COLGRAM_CG81_QR_BOT_GUARD = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        qss_path,
        [
            "    private void loadTheme() {\n"
            "        final MessagesController controller = MessagesController.getInstance(account);",
        ],
        "    private void loadTheme() {\n"
        "        if (colgramIsBotAccount()) { // COLGRAM_CG81_QR_LOAD_THEME_BOT = 1\n"
        "            return;\n"
        "        }\n"
        "        final MessagesController controller = MessagesController.getInstance(account);",
        "QrShareServer.loadTheme short-circuit for bot accounts (CG81)",
        marker="// COLGRAM_CG81_QR_LOAD_THEME_BOT = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        qss_path,
        [
            "    private void saveTheme() {\n"
            "        if (pendingTheme == null) {\n"
            "            return;\n"
            "        }",
        ],
        "    private void saveTheme() {\n"
        "        if (pendingTheme == null || colgramIsBotAccount()) { // COLGRAM_CG81_QR_SAVE_THEME_BOT = 1\n"
        "            pendingTheme = null;\n"
        "            return;\n"
        "        }",
        "QrShareServer.saveTheme short-circuit for bot accounts (CG81)",
        marker="// COLGRAM_CG81_QR_SAVE_THEME_BOT = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    sc_path = os.path.join(ui_dir, "Stories", "StoriesController.java")
    if _patch_once(
        sc_path,
        [
            "            if (!org.colgram.core.ColgramHookHandler.shouldUseStealthStories()) {\n"
            "                TL_stories.TL_stories_incrementStoryViews req = new TL_stories.TL_stories_incrementStoryViews();",
        ],
        "            // COLGRAM_CG81_STORIES_LIST_GHOST_GATE = 1\n"
        "            if (!org.colgram.core.ColgramHookHandler.shouldUseStealthStories()\n"
        "                    && !org.colgram.core.ColgramConfig.isGhostReadEnabled()) {\n"
        "                TL_stories.TL_stories_incrementStoryViews req = new TL_stories.TL_stories_incrementStoryViews();",
        "StoriesController.StoriesList.markAsRead gate on stealth stories or ghost read (CG81)",
        marker="// COLGRAM_CG81_STORIES_LIST_GHOST_GATE = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    return changed


def _patch_messages_controller(msg_dir: str, eol_patch_fn) -> int:
    path = os.path.join(msg_dir, "MessagesController.java")
    changed = 0

    # 1. Mention flush fields, auto-flush gate, dedicated in-flight set, backoff, and 400/403 cleanup.
    if _patch_once(
        path,
        [
            "    private final java.util.Set<Long> colgramFlushingLocalReads = java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());\n"
            "    private final ConcurrentHashMap<Long, Long> colgramFlushRetryAfterMs = new ConcurrentHashMap<>();\n"
            "    private final ConcurrentHashMap<Long, Integer> colgramFlushFailStreak = new ConcurrentHashMap<>();",
        ],
        "    private final java.util.Set<Long> colgramFlushingLocalReads = java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());\n"
        "    private final ConcurrentHashMap<Long, Long> colgramFlushRetryAfterMs = new ConcurrentHashMap<>();\n"
        "    private final ConcurrentHashMap<Long, Integer> colgramFlushFailStreak = new ConcurrentHashMap<>();\n"
        "    // COLGRAM_CG81_MENTION_FLUSH_STATE = 1\n"
        "    private final java.util.Set<Long> colgramFlushingMentions = java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());\n"
        "    private final ConcurrentHashMap<Long, Long> colgramMentionFlushRetryAfterMs = new ConcurrentHashMap<>();\n"
        "    private final ConcurrentHashMap<Long, Integer> colgramMentionFlushFailStreak = new ConcurrentHashMap<>();",
        "MessagesController add dedicated mention flush backoff state (CG81)",
        marker="// COLGRAM_CG81_MENTION_FLUSH_STATE = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "            // colgram-cg34-flush-pending-mentions\n"
            "            java.util.Map<Long, Integer> pendingMentions = org.colgram.core.ColgramLocalReadStore.getPendingMentionFlushDialogs(ApplicationLoader.applicationContext, currentAccount);\n"
            "            for (java.util.Map.Entry<Long, Integer> me : pendingMentions.entrySet()) {\n"
            "                final long mdid = me.getKey();\n"
            "                final int mwm = me.getValue() != null ? me.getValue() : 0;\n"
            "                if (mdid == 0L || DialogObject.isEncryptedDialog(mdid)) {\n"
            "                    continue;\n"
            "                }\n"
            "                TLRPC.InputPeer mPeer = getInputPeer(mdid);\n"
            "                if (mPeer == null || mPeer instanceof TLRPC.TL_inputPeerEmpty) {\n"
            "                    continue;\n"
            "                }\n"
            "                if (mwm > 0) {\n"
            "                    TLRPC.TL_messages_readMentions mReq = new TLRPC.TL_messages_readMentions();\n"
            "                    mReq.peer = mPeer;\n"
            "                    getConnectionsManager().sendRequest(mReq, (mResp, mErr) -> {\n"
            "                        if (mErr == null) {\n"
            "                            if (mResp instanceof TLRPC.TL_messages_affectedHistory && ((TLRPC.TL_messages_affectedHistory) mResp).pts > 0) {\n"
            "                                final TLRPC.TL_messages_affectedHistory ah = (TLRPC.TL_messages_affectedHistory) mResp;\n"
            "                                Utilities.stageQueue.postRunnable(() -> processNewDifferenceParams(-1, ah.pts, -1, ah.pts_count));\n"
            "                            }\n"
            "                            org.colgram.core.ColgramLocalReadStore.clearMentionsForDialog(ApplicationLoader.applicationContext, currentAccount, mdid);\n"
            "                        }\n"
            "                    });\n"
            "                } else {\n"
            "                    java.util.List<Integer> mids = org.colgram.core.ColgramLocalReadStore.getLocallyReadMentionIds(ApplicationLoader.applicationContext, currentAccount, mdid);\n"
            "                    if (mids.isEmpty()) {\n"
            "                        continue;\n"
            "                    }\n"
            "                    TLObject mReq;\n"
            "                    if (mPeer instanceof TLRPC.TL_inputPeerChannel) {\n"
            "                        TLRPC.TL_channels_readMessageContents chReq = new TLRPC.TL_channels_readMessageContents();\n"
            "                        chReq.channel = getInputChannel(-mdid);\n"
            "                        if (chReq.channel == null) continue;\n"
            "                        chReq.id.addAll(mids);\n"
            "                        mReq = chReq;\n"
            "                    } else {\n"
            "                        TLRPC.TL_messages_readMessageContents msgReq = new TLRPC.TL_messages_readMessageContents();\n"
            "                        msgReq.id.addAll(mids);\n"
            "                        mReq = msgReq;\n"
            "                    }\n"
            "                    getConnectionsManager().sendRequest(mReq, (mResp, mErr) -> {\n"
            "                        if (mErr == null) {\n"
            "                            if (mResp instanceof TLRPC.TL_messages_affectedMessages && ((TLRPC.TL_messages_affectedMessages) mResp).pts > 0) {\n"
            "                                final TLRPC.TL_messages_affectedMessages am = (TLRPC.TL_messages_affectedMessages) mResp;\n"
            "                                Utilities.stageQueue.postRunnable(() -> processNewDifferenceParams(-1, am.pts, -1, am.pts_count));\n"
            "                            }\n"
            "                            org.colgram.core.ColgramLocalReadStore.clearMentionsForDialog(ApplicationLoader.applicationContext, currentAccount, mdid);\n"
            "                        }\n"
            "                    });\n"
            "                }\n"
            "            }",
        ],
        "            // colgram-cg34-flush-pending-mentions\n"
        "            // COLGRAM_CG81_MENTION_FLUSH_GUARDED = 1\n"
        "            if (!org.colgram.core.ColgramConfig.isGhostAutoFlushOnDisableEnabled()) {\n"
        "                return;\n"
        "            }\n"
        "            java.util.Map<Long, Integer> pendingMentions = org.colgram.core.ColgramLocalReadStore.getPendingMentionFlushDialogs(ApplicationLoader.applicationContext, currentAccount);\n"
        "            for (java.util.Map.Entry<Long, Integer> me : pendingMentions.entrySet()) {\n"
        "                final long mdid = me.getKey();\n"
        "                final int mwm = me.getValue() != null ? me.getValue() : 0;\n"
        "                if (mdid == 0L || DialogObject.isEncryptedDialog(mdid)) {\n"
        "                    continue;\n"
        "                }\n"
        "                Long mNextAllowed = colgramMentionFlushRetryAfterMs.get(mdid);\n"
        "                if (mNextAllowed != null && nowMs < mNextAllowed) {\n"
        "                    continue;\n"
        "                }\n"
        "                if (!colgramFlushingMentions.add(mdid)) {\n"
        "                    continue;\n"
        "                }\n"
        "                TLRPC.InputPeer mPeer = getInputPeer(mdid);\n"
        "                if (mPeer == null || mPeer instanceof TLRPC.TL_inputPeerEmpty) {\n"
        "                    colgramFlushingMentions.remove(mdid);\n"
        "                    int mst = colgramMentionFlushFailStreak.getOrDefault(mdid, 0) + 1;\n"
        "                    colgramMentionFlushFailStreak.put(mdid, mst);\n"
        "                    colgramMentionFlushRetryAfterMs.put(mdid, SystemClock.elapsedRealtime() + Math.min(300_000L, 5_000L << Math.min(mst, 6)));\n"
        "                    continue;\n"
        "                }\n"
        "                TLMethod<?> mReq;\n"
        "                final java.util.ArrayList<Integer> mChunk;\n"
        "                if (mwm > 0) {\n"
        "                    mChunk = null;\n"
        "                    TLRPC.TL_messages_readMentions rmReq = new TLRPC.TL_messages_readMentions();\n"
        "                    rmReq.peer = mPeer;\n"
        "                    mReq = rmReq;\n"
        "                } else {\n"
        "                    java.util.List<Integer> mids = org.colgram.core.ColgramLocalReadStore.getLocallyReadMentionIds(ApplicationLoader.applicationContext, currentAccount, mdid);\n"
        "                    if (mids.isEmpty()) {\n"
        "                        colgramFlushingMentions.remove(mdid);\n"
        "                        continue;\n"
        "                    }\n"
        "                    // COLGRAM_CG84_MENTION_FLUSH_CHUNK_100 = 1\n"
        "                    int mChunkEnd = Math.min(mids.size(), 100);\n"
        "                    mChunk = new java.util.ArrayList<>(mids.subList(0, mChunkEnd));\n"
        "                    if (mPeer instanceof TLRPC.TL_inputPeerChannel) {\n"
        "                        TLRPC.TL_channels_readMessageContents chReq = new TLRPC.TL_channels_readMessageContents();\n"
        "                        chReq.channel = getInputChannel(-mdid);\n"
        "                        if (chReq.channel == null) {\n"
        "                            colgramFlushingMentions.remove(mdid);\n"
        "                            continue;\n"
        "                        }\n"
        "                        chReq.id.addAll(mChunk);\n"
        "                        mReq = chReq;\n"
        "                    } else {\n"
        "                        TLRPC.TL_messages_readMessageContents msgReq = new TLRPC.TL_messages_readMessageContents();\n"
        "                        msgReq.id.addAll(mChunk);\n"
        "                        mReq = msgReq;\n"
        "                    }\n"
        "                }\n"
        "                getConnectionsManager().sendRequest(mReq, (mResp, mErr) -> {\n"
        "                    colgramFlushingMentions.remove(mdid);\n"
        "                    if (mErr == null) {\n"
        "                        colgramMentionFlushFailStreak.remove(mdid);\n"
        "                        colgramMentionFlushRetryAfterMs.remove(mdid);\n"
        "                        if (mResp instanceof TLRPC.TL_messages_affectedHistory && ((TLRPC.TL_messages_affectedHistory) mResp).pts > 0) {\n"
        "                            final TLRPC.TL_messages_affectedHistory ah = (TLRPC.TL_messages_affectedHistory) mResp;\n"
        "                            Utilities.stageQueue.postRunnable(() -> processNewDifferenceParams(-1, ah.pts, -1, ah.pts_count));\n"
        "                        } else if (mResp instanceof TLRPC.TL_messages_affectedMessages && ((TLRPC.TL_messages_affectedMessages) mResp).pts > 0) {\n"
        "                            final TLRPC.TL_messages_affectedMessages am = (TLRPC.TL_messages_affectedMessages) mResp;\n"
        "                            Utilities.stageQueue.postRunnable(() -> processNewDifferenceParams(-1, am.pts, -1, am.pts_count));\n"
        "                        }\n"
        "                        if (mChunk != null) {\n"
        "                            org.colgram.core.ColgramLocalReadStore.removeLocalMentionReadIds(ApplicationLoader.applicationContext, currentAccount, mdid, mChunk);\n"
        "                        } else {\n"
        "                            org.colgram.core.ColgramLocalReadStore.clearMentionsForDialog(ApplicationLoader.applicationContext, currentAccount, mdid);\n"
        "                        }\n"
        "                    } else {\n"
        "                        String mErrText = mErr.text != null ? mErr.text.toUpperCase(java.util.Locale.US) : \"\";\n"
        "                        boolean mMsgInvalid = (mErr.code == 400 || mErr.code == 403) && mErrText.contains(\"MSG_ID_INVALID\");\n"
        "                        boolean mPermErr = (mErr.code == 400 || mErr.code == 403)\n"
        "                                && (mErrText.contains(\"CHANNEL_PRIVATE\")\n"
        "                                        || mErrText.contains(\"PEER_ID_INVALID\")\n"
        "                                        || mErrText.contains(\"USER_DEACTIVATED\")\n"
        "                                        || mErrText.contains(\"CHANNEL_INVALID\")\n"
        "                                        || mErrText.contains(\"CHAT_ID_INVALID\")\n"
        "                                        || mErrText.contains(\"USER_ID_INVALID\")\n"
        "                                        || mErrText.contains(\"CHANNEL_PUBLIC_GROUP_NA\"));\n"
        "                        if (mMsgInvalid && mChunk != null) {\n"
        "                            colgramMentionFlushFailStreak.remove(mdid);\n"
        "                            colgramMentionFlushRetryAfterMs.remove(mdid);\n"
        "                            org.colgram.core.ColgramLocalReadStore.removeLocalMentionReadIds(ApplicationLoader.applicationContext, currentAccount, mdid, mChunk);\n"
        "                        } else if (mPermErr) {\n"
        "                            colgramMentionFlushFailStreak.remove(mdid);\n"
        "                            colgramMentionFlushRetryAfterMs.remove(mdid);\n"
        "                            org.colgram.core.ColgramLocalReadStore.clearMentionsForDialog(ApplicationLoader.applicationContext, currentAccount, mdid);\n"
        "                        } else {\n"
        "                            int mst = colgramMentionFlushFailStreak.getOrDefault(mdid, 0) + 1;\n"
        "                            colgramMentionFlushFailStreak.put(mdid, mst);\n"
        "                            long mDelayMs = Math.min(300_000L, 5_000L << Math.min(mst, 6));\n"
        "                            if (mErrText.startsWith(\"FLOOD_WAIT_\")) {\n"
        "                                try {\n"
        "                                    long fwSec = Long.parseLong(mErrText.substring(\"FLOOD_WAIT_\".length()).replaceAll(\"[^0-9].*\", \"\"));\n"
        "                                    if (fwSec > 0L) {\n"
        "                                        mDelayMs = Math.max(mDelayMs, Math.min(600_000L, (fwSec + 2L) * 1000L));\n"
        "                                    }\n"
        "                                } catch (Throwable ignored) {}\n"
        "                            }\n"
        "                            colgramMentionFlushRetryAfterMs.put(mdid, SystemClock.elapsedRealtime() + mDelayMs);\n"
        "                        }\n"
        "                    }\n"
        "                });\n"
        "            }",
        "MessagesController.colgramFlushPendingLocalReadsIfGhostOff gate mention flush with backoff & 400/403 cleanup (CG81)",
        marker="// COLGRAM_CG81_MENTION_FLUSH_GUARDED = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 2. Ghost offline state & retry exhaustion.
    if _patch_once(
        path,
        [
            "            offlineSent = false;\n"
            "            statusSettingState = 0;\n"
            "            colgramGhostOfflineRetryAttempt = 0;\n"
            "            if (statusRequest != 0) {",
        ],
        "            offlineSent = false;\n"
        "            // COLGRAM_CG81_GHOST_OFFLINE_STATE = 1\n"
        "            if (statusRequest == 0) {\n"
        "                statusSettingState = 0;\n"
        "            }\n"
        "            colgramGhostOfflineRetryAttempt = 0;\n"
        "            if (statusRequest != 0) {",
        "MessagesController.scheduleGhostOfflineAfterActivity preserve statusSettingState while request in flight (CG81)",
        marker="// COLGRAM_CG81_GHOST_OFFLINE_STATE = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                if (colgramGhostOfflineRetryAttempt < COLGRAM_GHOST_OFFLINE_BACKOFF_MS.length) {\n"
            "                    long retryMs = COLGRAM_GHOST_OFFLINE_BACKOFF_MS[colgramGhostOfflineRetryAttempt++];\n"
            "                    Utilities.stageQueue.cancelRunnable(colgramGhostOfflineRunnable);\n"
            "                    Utilities.stageQueue.postRunnable(colgramGhostOfflineRunnable, retryMs);\n"
            "                }",
        ],
        "                if (colgramGhostOfflineRetryAttempt < COLGRAM_GHOST_OFFLINE_BACKOFF_MS.length) {\n"
        "                    long retryMs = COLGRAM_GHOST_OFFLINE_BACKOFF_MS[colgramGhostOfflineRetryAttempt++];\n"
        "                    Utilities.stageQueue.cancelRunnable(colgramGhostOfflineRunnable);\n"
        "                    Utilities.stageQueue.postRunnable(colgramGhostOfflineRunnable, retryMs);\n"
        "                } else { // COLGRAM_CG81_GHOST_OFFLINE_EXHAUSTED = 1\n"
        "                    colgramPendingGhostOfflineResend = true;\n"
        "                }",
        "MessagesController.sendColgramGhostOfflineNow flag resend when retries exhaust (CG81)",
        marker="// COLGRAM_CG81_GHOST_OFFLINE_EXHAUSTED = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 3. Reconcile mentions AFTER putUsers/putChats on UI thread across dialog loaders.
    if _patch_once(
        path,
        [
            "                    putUsers(users, true);\n"
            "                    putChats(chats, true);\n"
            "                    dialogFiltersLoaded = true;",
        ],
        "                    putUsers(users, true);\n"
        "                    putChats(chats, true);\n"
        "                    // COLGRAM_CG81_FILTERS_RECONCILE = 1\n"
        "                    int colgramFilterReconciled = 0;\n"
        "                    for (int ri = 0, rn = new_dialogs_dict.size(); ri < rn && colgramFilterReconciled < 12; ri++) {\n"
        "                        TLRPC.Dialog colgramRd = new_dialogs_dict.valueAt(ri);\n"
        "                        if (colgramRd != null && colgramRd.id < 0L && colgramRd.unread_mentions_count > 0) {\n"
        "                            colgramFilterReconciled++;\n"
        "                            ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, colgramRd);\n"
        "                        }\n"
        "                    }\n"
        "                    dialogFiltersLoaded = true;",
        "MessagesController.processLoadedDialogFilters reconcile mentions after putChats/putUsers (CG81)",
        marker="// COLGRAM_CG81_FILTERS_RECONCILE = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                if (!arrayList.isEmpty()) {\n"
            "                    processUpdateArray(arrayList, null, null, false, 0);\n"
            "                }\n"
            "            }\n"
            "        });\n"
            "    }\n\n"
            "    public TLRPC.ChannelParticipant getAdminInChannel(",
        ],
        "                // COLGRAM_CG81_RELOAD_READ_RECONCILE = 1\n"
        "                final TLRPC.TL_messages_peerDialogs colgramPeerRes = res;\n"
        "                AndroidUtilities.runOnUIThread(() -> {\n"
        "                    putUsers(colgramPeerRes.users, false);\n"
        "                    putChats(colgramPeerRes.chats, false);\n"
        "                    int colgramReconciled = 0;\n"
        "                    for (int a = 0, n = colgramPeerRes.dialogs.size(); a < n && colgramReconciled < 12; a++) {\n"
        "                        TLRPC.Dialog colgramRd = colgramPeerRes.dialogs.get(a);\n"
        "                        if (colgramRd != null && colgramRd.id < 0L && colgramRd.unread_mentions_count > 0) {\n"
        "                            colgramReconciled++;\n"
        "                            ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, colgramRd);\n"
        "                        }\n"
        "                    }\n"
        "                });\n"
        "                if (!arrayList.isEmpty()) {\n"
        "                    processUpdateArray(arrayList, null, null, false, 0);\n"
        "                }\n"
        "            }\n"
        "        });\n"
        "    }\n\n"
        "    public TLRPC.ChannelParticipant getAdminInChannel(",
        "MessagesController.reloadDialogsReadValue putUsers/putChats and reconcile mentions on UI thread (CG81)",
        marker="// COLGRAM_CG81_RELOAD_READ_RECONCILE = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                putUsers(dialogsRes.users, false);\n"
            "                putChats(dialogsRes.chats, false);\n\n"
            "                for (int a = 0; a < allDialogs.size(); a++) {",
        ],
        "                putUsers(dialogsRes.users, false);\n"
        "                putChats(dialogsRes.chats, false);\n"
        "                // COLGRAM_CG81_RESET_DIALOGS_RECONCILE = 1\n"
        "                int colgramResetReconciled = 0;\n"
        "                for (int ri = 0, rn = new_dialogs_dict.size(); ri < rn && colgramResetReconciled < 12; ri++) {\n"
        "                    TLRPC.Dialog colgramRd = new_dialogs_dict.valueAt(ri);\n"
        "                    if (colgramRd != null && colgramRd.id < 0L && colgramRd.unread_mentions_count > 0) {\n"
        "                        colgramResetReconciled++;\n"
        "                        ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, colgramRd);\n"
        "                    }\n"
        "                }\n\n"
        "                for (int a = 0; a < allDialogs.size(); a++) {",
        "MessagesController.completeDialogsReset reconcile mentions after putChats/putUsers (CG81)",
        marker="// COLGRAM_CG81_RESET_DIALOGS_RECONCILE = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                // COLGRAM_CG65_ANTIPING_DIALOGS_UPDATE_RECONCILE = 1\n"
            "                // COLGRAM_CG65_ANTIPING_DIALOGS_UPDATE_RECONCILE_V2 = 1\n"
            "                if (colgramUpdateMentionsReconciled < 12 && d.id < 0L && d.unread_mentions_count > 0) {\n"
            "                    colgramUpdateMentionsReconciled++;\n"
            "                    ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, d);\n"
            "                }\n"
            "                new_dialogs_dict.put(d.id, d);",
        ],
        "                // COLGRAM_CG65_ANTIPING_DIALOGS_UPDATE_RECONCILE = 1\n"
        "                // COLGRAM_CG65_ANTIPING_DIALOGS_UPDATE_RECONCILE_V2 = 1\n"
        "                // COLGRAM_CG81_DIALOGS_UPDATE_RECONCILE_MOVED = 1\n"
        "                new_dialogs_dict.put(d.id, d);",
        "MessagesController.processDialogsUpdate remove pre-putChats reconcileDialogMentionsIfNeeded (CG81)",
        marker="// COLGRAM_CG81_DIALOGS_UPDATE_RECONCILE_MOVED = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "            AndroidUtilities.runOnUIThread(() -> {\n"
            "                putUsers(dialogsRes.users, true);\n"
            "                putChats(dialogsRes.chats, true);\n\n"
            "                for (int a = 0; a < new_dialogs_dict.size(); a++) {",
        ],
        "            AndroidUtilities.runOnUIThread(() -> {\n"
        "                putUsers(dialogsRes.users, true);\n"
        "                putChats(dialogsRes.chats, true);\n"
        "                // COLGRAM_CG81_DIALOGS_UPDATE_RECONCILE_UI = 1\n"
        "                int colgramUpdReconciled = 0;\n"
        "                for (int ri = 0, rn = new_dialogs_dict.size(); ri < rn && colgramUpdReconciled < 12; ri++) {\n"
        "                    TLRPC.Dialog colgramRd = new_dialogs_dict.valueAt(ri);\n"
        "                    if (colgramRd != null && colgramRd.id < 0L && colgramRd.unread_mentions_count > 0) {\n"
        "                        colgramUpdReconciled++;\n"
        "                        ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, colgramRd);\n"
        "                    }\n"
        "                }\n\n"
        "                for (int a = 0; a < new_dialogs_dict.size(); a++) {",
        "MessagesController.processDialogsUpdate reconcile mentions on UI thread after putChats/putUsers (CG81)",
        marker="// COLGRAM_CG81_DIALOGS_UPDATE_RECONCILE_UI = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                    // COLGRAM_CG65_ANTIPING_PINNED_RECONCILE = 1\n"
            "                    // COLGRAM_CG65_ANTIPING_PINNED_RECONCILE_V2 = 1\n"
            "                    if (colgramPinnedMentionsReconciled < 12 && d.id < 0L && d.unread_mentions_count > 0) {\n"
            "                        colgramPinnedMentionsReconciled++;\n"
            "                        ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, d);\n"
            "                    }\n"
            "                    Integer value = dialogs_read_inbox_max.get(d.id);",
        ],
        "                    // COLGRAM_CG65_ANTIPING_PINNED_RECONCILE = 1\n"
        "                    // COLGRAM_CG65_ANTIPING_PINNED_RECONCILE_V2 = 1\n"
        "                    // COLGRAM_CG81_PINNED_RECONCILE_MOVED = 1\n"
        "                    Integer value = dialogs_read_inbox_max.get(d.id);",
        "MessagesController.loadPinnedDialogs remove pre-putChats reconcileDialogMentionsIfNeeded (CG81)",
        marker="// COLGRAM_CG81_PINNED_RECONCILE_MOVED = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 4. VIP Presence routing in putUser (skip fromCache alerts), TL_updateShortMessage, TL_updateEncryptedChatTyping.
    if _patch_once(
        path,
        [
            "        if (!user.bot && !user.support && !user.self && user.id > 0 && !UserObject.isService(user.id)) {\n"
            "            if (user.status != null && user.status.expires > 0) {\n"
            "                int colgramPutNow = colgramSafeCurrentTimeSec();\n"
            "                int colgramPutObs = colgramPutNow > 0 ? Math.min(user.status.expires, colgramPutNow) : user.status.expires;\n"
            "                org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
            "                        ApplicationLoader.applicationContext, user.id, colgramPutObs, colgramPutNow);\n"
            "            } else if (oldUser != null && oldUser.status != null\n"
            "                    && (user.status == null || org.colgram.core.ColgramObservedPresenceStore.isHiddenStatus(user.status.expires))) {\n"
            "                int colgramPutNow = colgramSafeCurrentTimeSec();\n"
            "                if (oldUser.status instanceof TLRPC.TL_userStatusOnline\n"
            "                        || (colgramPutNow > 0 && oldUser.status.expires > colgramPutNow - 300)) {\n"
            "                    org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
            "                            ApplicationLoader.applicationContext, user.id, colgramPutNow, colgramPutNow);\n"
            "                }\n"
            "            }\n"
            "        }",
        ],
        "        // COLGRAM_CG81_PUTUSER_VIP_DISPATCH = 1\n"
        "        if (!user.bot && !user.support && !user.self && user.id > 0 && !UserObject.isService(user.id)) {\n"
        "            if (user.status != null && user.status.expires > 0) {\n"
        "                int colgramPutNow = colgramSafeCurrentTimeSec();\n"
        "                int colgramPutObs = colgramPutNow > 0 ? Math.min(user.status.expires, colgramPutNow) : user.status.expires;\n"
        "                if (fromCache) {\n"
        "                    org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
        "                            ApplicationLoader.applicationContext, user.id, colgramPutObs, colgramPutNow);\n"
        "                } else {\n"
        "                    boolean colgramPutOnline = user.status instanceof TLRPC.TL_userStatusOnline\n"
        "                            || (colgramPutNow > 0 && user.status.expires > colgramPutNow);\n"
        "                    byte colgramPutSrc = colgramPutOnline\n"
        "                            ? org.colgram.core.ColgramPresenceWatchlistStore.SRC_ONLINE\n"
        "                            : org.colgram.core.ColgramPresenceWatchlistStore.SRC_OFFLINE;\n"
        "                    org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                            currentAccount, user.id, colgramPutObs, colgramPutNow, colgramPutSrc, 0);\n"
        "                }\n"
        "            } else if (oldUser != null && oldUser.status != null\n"
        "                    && (user.status == null || org.colgram.core.ColgramObservedPresenceStore.isHiddenStatus(user.status.expires))) {\n"
        "                int colgramPutNow = colgramSafeCurrentTimeSec();\n"
        "                if (oldUser.status instanceof TLRPC.TL_userStatusOnline\n"
        "                        || (colgramPutNow > 0 && oldUser.status.expires > colgramPutNow - 300)) {\n"
        "                    if (fromCache) {\n"
        "                        org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
        "                                ApplicationLoader.applicationContext, user.id, colgramPutNow, colgramPutNow);\n"
        "                    } else {\n"
        "                        org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                                currentAccount, user.id, colgramPutNow, colgramPutNow,\n"
        "                                org.colgram.core.ColgramPresenceWatchlistStore.SRC_OFFLINE, 0);\n"
        "                    }\n"
        "                }\n"
        "            }\n"
        "        }",
        "MessagesController.putUser route non-cache presence via VIP engine (CG81)",
        marker="// COLGRAM_CG81_PUTUSER_VIP_DISPATCH = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                    if (!updates.out && userId > 0 && userId != clientUserId) {\n"
            "                        org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
            "                                ApplicationLoader.applicationContext, userId, updates.date,\n"
            "                                colgramSafeCurrentTimeSec());\n"
            "                        updateStatus = true;\n"
            "                    }",
        ],
        "                    // COLGRAM_CG81_SHORT_MSG_VIP_DISPATCH = 1\n"
        "                    if (!updates.out && userId > 0 && userId != clientUserId) {\n"
        "                        org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                                currentAccount, userId, updates.date, colgramSafeCurrentTimeSec(),\n"
        "                                org.colgram.core.ColgramPresenceWatchlistStore.SRC_MESSAGE, 0);\n"
        "                        updateStatus = true;\n"
        "                    }",
        "MessagesController TL_updateShortMessage route presence via VIP engine (CG81)",
        marker="// COLGRAM_CG81_SHORT_MSG_VIP_DISPATCH = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                    if (encryptedChat.user_id > 0) {\n"
            "                        org.colgram.core.ColgramObservedPresenceStore.recordObservedActivity(\n"
            "                                ApplicationLoader.applicationContext, encryptedChat.user_id,\n"
            "                                date > 0 ? date : colgramEncTypNow, colgramEncTypNow);\n"
            "                    }",
        ],
        "                    // COLGRAM_CG81_ENC_TYPING_VIP_DISPATCH = 1\n"
        "                    if (encryptedChat.user_id > 0) {\n"
        "                        org.telegram.ui.ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert(\n"
        "                                currentAccount, encryptedChat.user_id,\n"
        "                                date > 0 ? date : colgramEncTypNow, colgramEncTypNow,\n"
        "                                org.colgram.core.ColgramPresenceWatchlistStore.SRC_TYPING, 0);\n"
        "                    }",
        "MessagesController TL_updateEncryptedChatTyping route presence via VIP engine (CG81)",
        marker="// COLGRAM_CG81_ENC_TYPING_VIP_DISPATCH = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 5. Anti-Delete account & message ID validation & deleteMessagesByPush guard.
    if _patch_once(
        path,
        [
            "                        } else if (org.colgram.core.ColgramHookHandler.isForcePurged(targetDid, id)\n"
            "                                || (dialogId != targetDid && org.colgram.core.ColgramHookHandler.isForcePurged(dialogId, id))\n"
            "                                || org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(targetDid, id)\n"
            "                                || (dialogId != targetDid && org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(dialogId, id))) {",
        ],
        "                        } else if (org.colgram.core.ColgramHookHandler.isForcePurged(currentAccount, targetDid, id)\n"
        "                                || (dialogId != targetDid && org.colgram.core.ColgramHookHandler.isForcePurged(currentAccount, dialogId, id))\n"
        "                                || org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(currentAccount, targetDid, id)\n"
        "                                || (dialogId != targetDid && org.colgram.core.ColgramHookHandler.isMessageMarkedDeleted(currentAccount, dialogId, id))) { // COLGRAM_CG81_ANTIDELETE_ACC_ARGS = 1",
        "MessagesController.deleteMessages pass currentAccount to isForcePurged/isMessageMarkedDeleted (CG81)",
        marker="// COLGRAM_CG81_ANTIDELETE_ACC_ARGS = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                        if (id != null && id > 0) {\n"
            "                            colgramHasPositivePurge = true;\n"
            "                            break;\n"
            "                        }",
        ],
        "                        // COLGRAM_CG81_ANTIDELETE_VALID_ID = 1\n"
        "                        if (id != null && org.colgram.core.ColgramHookHandler.isValidMessageIdForDialog(targetDid, id)) {\n"
        "                            colgramHasPositivePurge = true;\n"
        "                            break;\n"
        "                        }",
        "MessagesController.deleteMessages validate purge message IDs via isValidMessageIdForDialog (CG81)",
        marker="// COLGRAM_CG81_ANTIDELETE_VALID_ID = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                if (channelId == 0) {\n"
            "                    for (int b = 0, size2 = ids.size(); b < size2; b++) {\n"
            "                        Integer id = ids.get(b);\n"
            "                        MessageObject obj = dialogMessagesByIds.get(id);\n"
            "                        if (obj != null) {\n"
            "                            obj.deleted = true;\n"
            "                        }\n"
            "                    }\n"
            "                } else {\n"
            "                    ArrayList<MessageObject> objs = dialogMessage.get(-channelId);\n"
            "                    if (objs != null) {\n"
            "                        for (int i = 0; i < objs.size(); ++i) {\n"
            "                            MessageObject obj = objs.get(i);\n"
            "                            for (int b = 0, size2 = ids.size(); b < size2; b++) {\n"
            "                                if (obj.getId() == ids.get(b)) {\n"
            "                                    obj.deleted = true;\n"
            "                                    break;\n"
            "                                }\n"
            "                            }\n"
            "                        }\n"
            "                    }\n"
            "                }",
        ],
        "                // COLGRAM_CG81_PUSH_DEL_GUARD = 1\n"
        "                long colgramPushTargetDid = channelId != 0 ? -channelId : dialogId;\n"
        "                boolean colgramPushKeep = org.colgram.core.ColgramHookHandler.shouldPreserveDeletedForDialog(\n"
        "                        colgramPushTargetDid, isDialogMuted(colgramPushTargetDid, 0));\n"
        "                if (!colgramPushKeep) {\n"
        "                    if (channelId == 0) {\n"
        "                        for (int b = 0, size2 = ids.size(); b < size2; b++) {\n"
        "                            Integer id = ids.get(b);\n"
        "                            MessageObject obj = dialogMessagesByIds.get(id);\n"
        "                            if (obj != null) {\n"
        "                                obj.deleted = true;\n"
        "                            }\n"
        "                        }\n"
        "                    } else {\n"
        "                        ArrayList<MessageObject> objs = dialogMessage.get(-channelId);\n"
        "                        if (objs != null) {\n"
        "                            for (int i = 0; i < objs.size(); ++i) {\n"
        "                                MessageObject obj = objs.get(i);\n"
        "                                for (int b = 0, size2 = ids.size(); b < size2; b++) {\n"
        "                                    if (obj.getId() == ids.get(b)) {\n"
        "                                        obj.deleted = true;\n"
        "                                        break;\n"
        "                                    }\n"
        "                                }\n"
        "                            }\n"
        "                        }\n"
        "                    }\n"
        "                }",
        "MessagesController.deleteMessagesByPush guard obj.deleted with shouldPreserveDeletedForDialog (CG81)",
        marker="// COLGRAM_CG81_PUSH_DEL_GUARD = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 6. Played voice/video-note restore in processLoadedMessages.
    if _patch_once(
        path,
        [
            "                    } else if (threadMessageId == 0) {\n"
            "                        message.unread = (message.out ? outboxValue : inboxValue) < message.id;\n"
            "                    } else {\n"
            "                        message.unread = true;\n"
            "                    }",
        ],
        "                    } else if (threadMessageId == 0) {\n"
        "                        message.unread = (message.out ? outboxValue : inboxValue) < message.id;\n"
        "                    } else {\n"
        "                        message.unread = true;\n"
        "                    }\n"
        "                    // COLGRAM_CG81_CONTENT_READ_RESTORE_UI = 1\n"
        "                    if (message.media_unread && !message.out && !DialogObject.isEncryptedDialog(dialogId) && message.id > 0\n"
        "                            && org.colgram.core.ColgramLocalReadStore.isContentLocallyRead(\n"
        "                                    ApplicationLoader.applicationContext, currentAccount, dialogId, message.id)) {\n"
        "                        message.media_unread = false;\n"
        "                    }",
        "MessagesController.processLoadedMessages restore locally played voice/video-note media_unread=false (CG81)",
        marker="// COLGRAM_CG81_CONTENT_READ_RESTORE_UI = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 7. Ghost read clamping at 3 update handlers.
    ghost_read_sites = [
        (
            "                    message.unread = value < message.id;\n\n"
            "                    if (message.dialog_id == clientUserId) {\n"
            "                        message.unread = false;\n"
            "                        message.media_unread = false;\n"
            "                        message.out = true;\n"
            "                    }\n\n"
            "                    // COLGRAM_CG81_SHORT_MSG_VIP_DISPATCH = 1",
            "                    // COLGRAM_CG81_GHOST_CLAMP_SHORT_MSG = 1\n"
            "                    int colgramEffRead = message.out ? value : colgramEffectiveInboxReadMax(message.dialog_id, value);\n"
            "                    message.unread = colgramEffRead < message.id;\n\n"
            "                    if (message.dialog_id == clientUserId) {\n"
            "                        message.unread = false;\n"
            "                        message.media_unread = false;\n"
            "                        message.out = true;\n"
            "                    }\n\n"
            "                    // COLGRAM_CG81_SHORT_MSG_VIP_DISPATCH = 1",
            "MessagesController TL_updateShortMessage clamp inbox read max under Ghost Mode (CG81)",
            "// COLGRAM_CG81_GHOST_CLAMP_SHORT_MSG = 1",
        ),
        (
            "                    message.unread = !(value >= message.id || chat != null && ChatObject.isNotInChat(chat) || message.action instanceof TLRPC.TL_messageActionChatMigrateTo || message.action instanceof TLRPC.TL_messageActionChannelCreate);",
            "                    // COLGRAM_CG81_GHOST_CLAMP_NEW_MSG = 1\n"
            "                    int colgramEffRead = message.out ? value : colgramEffectiveInboxReadMax(message.dialog_id, value);\n"
            "                    message.unread = !(colgramEffRead >= message.id || chat != null && ChatObject.isNotInChat(chat) || message.action instanceof TLRPC.TL_messageActionChatMigrateTo || message.action instanceof TLRPC.TL_messageActionChannelCreate);",
            "MessagesController TL_updateNewMessage clamp inbox read max under Ghost Mode (CG81)",
            "// COLGRAM_CG81_GHOST_CLAMP_NEW_MSG = 1",
        ),
        (
            "                message.unread = value < message.id;\n"
            "                if (message.dialog_id == clientUserId) {\n"
            "                    message.out = true;\n"
            "                    message.unread = false;\n"
            "                    message.media_unread = false;\n"
            "                }\n"
            "                if (message.out && message.message == null) {",
            "                // COLGRAM_CG81_GHOST_CLAMP_EDIT_MSG = 1\n"
            "                int colgramEffRead = message.out ? value : colgramEffectiveInboxReadMax(message.dialog_id, value);\n"
            "                message.unread = colgramEffRead < message.id;\n"
            "                if (message.dialog_id == clientUserId) {\n"
            "                    message.out = true;\n"
            "                    message.unread = false;\n"
            "                    message.media_unread = false;\n"
            "                }\n"
            "                if (message.out && message.message == null) {",
            "MessagesController TL_updateEditMessage clamp inbox read max under Ghost Mode (CG81)",
            "// COLGRAM_CG81_GHOST_CLAMP_EDIT_MSG = 1",
        ),
    ]
    for old, new, label, marker in ghost_read_sites:
        if _patch_once(path, [old], new, label, marker=marker, eol_patch_fn=eol_patch_fn):
            changed += 1

    # 8. Archive Undo callback chaining & migrateDialogs folder 0 only.
    if _patch_once(
        path,
        [
            "        if (!req.folder_peers.isEmpty()) {\n"
            "            getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "                if (error == null) {\n"
            "                    processUpdates((TLRPC.Updates) response, false);\n"
            "                }\n"
            "                if (newTaskId != 0) {\n"
            "                    getMessagesStorage().removePendingTask(newTaskId);\n"
            "                }\n"
            "            });\n"
            "            getMessagesStorage().setDialogsFolderId(null, req.folder_peers, 0, folderId);\n"
            "            // COLGRAM_CG78_UNDO_RESTORE_PIN = 1\n"
            "            if (taskId == 0 && pinnedNum > 0 && dialogIds != null && !dialogIds.isEmpty()) {\n"
            "                ArrayList<Long> colgramUndoDids = new ArrayList<>();\n"
            "                ArrayList<Integer> colgramUndoNums = new ArrayList<>();\n"
            "                for (int a = 0, N = dialogIds.size(); a < N; a++) {\n"
            "                    long uDid = dialogIds.get(a);\n"
            "                    TLRPC.Dialog uDlg = dialogs_dict.get(uDid);\n"
            "                    if (uDlg != null && uDlg.pinned && uDlg.pinnedNum > 0 && uDlg.folder_id == folderId) {\n"
            "                        colgramUndoDids.add(uDid);\n"
            "                        colgramUndoNums.add(uDlg.pinnedNum);\n"
            "                    }\n"
            "                }\n"
            "                if (!colgramUndoDids.isEmpty()) {\n"
            "                    getMessagesStorage().setDialogsPinned(colgramUndoDids, colgramUndoNums);\n"
            "                    reorderPinnedDialogs(folderId, null, 0);\n"
            "                }\n"
            "            }\n"
            "        }",
        ],
        "        if (!req.folder_peers.isEmpty()) {\n"
        "            // COLGRAM_CG78_UNDO_RESTORE_PIN = 1\n"
        "            // COLGRAM_CG81_UNDO_REORDER_AFTER_EDIT = 1\n"
        "            final ArrayList<Long> colgramUndoDids = new ArrayList<>();\n"
        "            final ArrayList<Integer> colgramUndoNums = new ArrayList<>();\n"
        "            if (taskId == 0 && pinnedNum > 0 && dialogIds != null && !dialogIds.isEmpty()) {\n"
        "                for (int a = 0, N = dialogIds.size(); a < N; a++) {\n"
        "                    long uDid = dialogIds.get(a);\n"
        "                    TLRPC.Dialog uDlg = dialogs_dict.get(uDid);\n"
        "                    if (uDlg != null && uDlg.pinned && uDlg.pinnedNum > 0 && uDlg.folder_id == folderId) {\n"
        "                        colgramUndoDids.add(uDid);\n"
        "                        colgramUndoNums.add(uDlg.pinnedNum);\n"
        "                    }\n"
        "                }\n"
        "            }\n"
        "            getConnectionsManager().sendRequest(req, (response, error) -> {\n"
        "                if (error == null) {\n"
        "                    processUpdates((TLRPC.Updates) response, false);\n"
        "                    if (!colgramUndoDids.isEmpty()) {\n"
        "                        AndroidUtilities.runOnUIThread(() -> reorderPinnedDialogs(folderId, null, 0));\n"
        "                    }\n"
        "                }\n"
        "                if (newTaskId != 0) {\n"
        "                    getMessagesStorage().removePendingTask(newTaskId);\n"
        "                }\n"
        "            });\n"
        "            getMessagesStorage().setDialogsFolderId(null, req.folder_peers, 0, folderId);\n"
        "            if (!colgramUndoDids.isEmpty()) {\n"
        "                getMessagesStorage().setDialogsPinned(colgramUndoDids, colgramUndoNums);\n"
        "            }\n"
        "        }",
        "MessagesController.addDialogToFolder chain reorderPinnedDialogs in editPeerFolders callback (CG81)",
        marker="// COLGRAM_CG81_UNDO_REORDER_AFTER_EDIT = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                            for (int i = 0; i < 2; i++) {\n"
            "                                getUserConfig().setDialogsLoadOffset(i,\n"
            "                                        Integer.MAX_VALUE,",
        ],
        "                            for (int i = 0; i < 1; i++) { // COLGRAM_CG81_MIGRATE_FOLDER0_ONLY = 1\n"
        "                                getUserConfig().setDialogsLoadOffset(i,\n"
        "                                        Integer.MAX_VALUE,",
        "MessagesController.migrateDialogs set offset MAX_VALUE for folder 0 only (CG81)",
        marker="// COLGRAM_CG81_MIGRATE_FOLDER0_ONLY = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 9. Pins: compact maxServerIdx in colgramApplyFolderLocalPins & persist server pins when d == null in loadPinnedDialogs.
    if _patch_once(
        path,
        [
            "            if (!DialogObject.isEncryptedDialog(spDid)) {\n"
            "                serverPinCount++;\n"
            "            }\n"
            "        }\n"
            "        // COLGRAM_CG78_FOLDER_APPLY_NO_PRUNE = 1",
        ],
        "            if (!DialogObject.isEncryptedDialog(spDid)) {\n"
        "                serverPinCount++;\n"
        "            }\n"
        "        }\n"
        "        // COLGRAM_CG81_COMPACT_FOLDER_PIN_IDX = 1\n"
        "        if (maxServerIdx >= Integer.MAX_VALUE - n) {\n"
        "            int sz = filter.pinnedDialogs.size();\n"
        "            Integer[] colgramOrder = new Integer[sz];\n"
        "            for (int i = 0; i < sz; i++) {\n"
        "                colgramOrder[i] = i;\n"
        "            }\n"
        "            java.util.Arrays.sort(colgramOrder, (a, b) -> Integer.compare(filter.pinnedDialogs.valueAt(a), filter.pinnedDialogs.valueAt(b)));\n"
        "            long[] colgramKeys = new long[sz];\n"
        "            for (int i = 0; i < sz; i++) {\n"
        "                colgramKeys[i] = filter.pinnedDialogs.keyAt(colgramOrder[i]);\n"
        "            }\n"
        "            for (int i = 0; i < sz; i++) {\n"
        "                filter.pinnedDialogs.put(colgramKeys[i], i);\n"
        "            }\n"
        "            maxServerIdx = sz > 0 ? sz - 1 : 0;\n"
        "        }\n"
        "        // COLGRAM_CG78_FOLDER_APPLY_NO_PRUNE = 1",
        "MessagesController.colgramApplyFolderLocalPins compact maxServerIdx before overflow (CG81)",
        marker="// COLGRAM_CG81_COMPACT_FOLDER_PIN_IDX = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                    if (!newPinnedDialogs.isEmpty()) {\n"
            "                        putUsers(res.users, false);\n"
            "                        putChats(res.chats, false);\n"
            "                        ArrayList<Long> dids = new ArrayList<>();\n"
            "                        ArrayList<Integer> pinned = new ArrayList<>();\n"
            "                        for (int a = 0, N = newPinnedDialogs.size(); a < N; a++) {\n"
            "                            TLRPC.Dialog dialog = newPinnedDialogs.get(a);\n"
            "                            dialog.pinnedNum = (N - a) + maxPinnedNum;\n\n"
            "                            pinnedDialogs.add(dialog.id);\n"
            "                            TLRPC.Dialog d = dialogs_dict.get(dialog.id);\n"
            "                            if (d != null) {\n"
            "                                d.pinned = true;\n"
            "                                d.pinnedNum = dialog.pinnedNum;\n"
            "                                dids.add(dialog.id);\n"
            "                                pinned.add(dialog.pinnedNum);\n"
            "                            } else {",
        ],
        "                    // COLGRAM_CG81_PINNED_PERSIST_ALL_AND_RECONCILE = 1\n"
        "                    ArrayList<Long> colgramServerPinDids = new ArrayList<>();\n"
        "                    ArrayList<Integer> colgramServerPinNums = new ArrayList<>();\n"
        "                    if (!newPinnedDialogs.isEmpty()) {\n"
        "                        putUsers(res.users, false);\n"
        "                        putChats(res.chats, false);\n"
        "                        int colgramPinUiReconciled = 0;\n"
        "                        for (int a = 0, N = newPinnedDialogs.size(); a < N; a++) {\n"
        "                            TLRPC.Dialog dialog = newPinnedDialogs.get(a);\n"
        "                            dialog.pinnedNum = (N - a) + maxPinnedNum;\n\n"
        "                            pinnedDialogs.add(dialog.id);\n"
        "                            colgramServerPinDids.add(dialog.id);\n"
        "                            colgramServerPinNums.add(dialog.pinnedNum);\n"
        "                            if (colgramPinUiReconciled < 12 && dialog.id < 0L && dialog.unread_mentions_count > 0) {\n"
        "                                colgramPinUiReconciled++;\n"
        "                                ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, dialog);\n"
        "                            }\n"
        "                            TLRPC.Dialog d = dialogs_dict.get(dialog.id);\n"
        "                            if (d != null) {\n"
        "                                d.pinned = true;\n"
        "                                d.pinnedNum = dialog.pinnedNum;\n"
        "                            } else {",
        "MessagesController.loadPinnedDialogs persist all server pins and reconcile after putChats (CG81)",
        marker="// COLGRAM_CG81_PINNED_PERSIST_ALL_AND_RECONCILE = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                        getMessagesStorage().setDialogsPinned(dids, pinned);\n"
            "                    }\n"
            "                    // Colgram S2: prune server-owned pins",
        ],
        "                    }\n"
        "                    // COLGRAM_CG81_PINNED_DEFER_SAVE = 1\n"
        "                    // Colgram S2: prune server-owned pins",
        "MessagesController.loadPinnedDialogs defer setDialogsPinned until after putDialogs (CG81)",
        marker="// COLGRAM_CG81_PINNED_DEFER_SAVE = 1",
        already_markers=("colgramServerPinDids);\n                    getUserConfig().setPinnedDialogsLoaded",),
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                    getMessagesStorage().unpinAllDialogsExceptNew(colgramKeepPinnedIds, folderId);\n"
            "                    getMessagesStorage().putDialogs(toCache, 1);\n"
            "                    getUserConfig().setPinnedDialogsLoaded(folderId, true);",
        ],
        "                    getMessagesStorage().unpinAllDialogsExceptNew(colgramKeepPinnedIds, folderId);\n"
        "                    getMessagesStorage().putDialogs(toCache, 1);\n"
        "                    if (!colgramServerPinDids.isEmpty()) {\n"
        "                        getMessagesStorage().setDialogsPinned(colgramServerPinDids, colgramServerPinNums);\n"
        "                    }\n"
        "                    getUserConfig().setPinnedDialogsLoaded(folderId, true);",
        "MessagesController.loadPinnedDialogs apply setDialogsPinned after putDialogs(toCache, 1) (CG81)",
        marker="getMessagesStorage().setDialogsPinned(colgramServerPinDids, colgramServerPinNums);",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    return changed


def _patch_secret_chat_helper(msg_dir: str, eol_patch_fn) -> int:
    path = os.path.join(msg_dir, "SecretChatHelper.java")
    changed = 0

    if _patch_once(
        path,
        [
            "        if (newChat instanceof TLRPC.TL_encryptedChatDiscarded && newChat.history_deleted) {\n"
            "            AndroidUtilities.runOnUIThread(() -> getMessagesController().deleteDialog(dialog_id, 0));\n"
            "        }",
        ],
        "        // COLGRAM_CG81_SEC_DISCARD_GUARD = 1\n"
        "        if (newChat instanceof TLRPC.TL_encryptedChatDiscarded && newChat.history_deleted) {\n"
        "            boolean colgramSecMuted = getMessagesController().isDialogMuted(dialog_id, 0);\n"
        "            if (!org.colgram.core.ColgramHookHandler.hookShouldPreventDialogDelete(currentAccount, dialog_id, \"\", colgramSecMuted)) {\n"
        "                AndroidUtilities.runOnUIThread(() -> getMessagesController().deleteDialog(dialog_id, 0));\n"
        "            }\n"
        "        }",
        "SecretChatHelper guard history_deleted discard with hookShouldPreventDialogDelete (CG81)",
        marker="// COLGRAM_CG81_SEC_DISCARD_GUARD = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                    long did = DialogObject.makeEncryptedDialogId(chat.id);\n"
            "                    if (org.colgram.core.ColgramConfig.isAntiDeleteEnabled()) {\n"
            "                        org.colgram.core.ColgramHookHandler.hookShouldPreventDialogDelete(did, \"\");",
        ],
        "                    long did = DialogObject.makeEncryptedDialogId(chat.id);\n"
        "                    // COLGRAM_CG81_SEC_FLUSH_GUARD = 1\n"
        "                    boolean colgramSecFlushMuted = getMessagesController().isDialogMuted(did, 0);\n"
        "                    if (org.colgram.core.ColgramHookHandler.shouldPreserveDeletedForDialog(did, colgramSecFlushMuted)) {\n"
        "                        org.colgram.core.ColgramHookHandler.hookShouldPreventDialogDelete(currentAccount, did, \"\", colgramSecFlushMuted);",
        "SecretChatHelper pass currentAccount & muted state on FlushHistory (CG81)",
        marker="// COLGRAM_CG81_SEC_FLUSH_GUARD = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                        if (org.colgram.core.ColgramConfig.isAntiDeleteEnabled()) {\n"
            "                            long did = DialogObject.makeEncryptedDialogId(chat.id);\n"
            "                            for (int i = 0; i < serviceMessage.action.random_ids.size(); i++) {\n"
            "                                Long rid = serviceMessage.action.random_ids.get(i);\n"
            "                                MessageObject msg = rid != null ? getMessagesController().dialogMessagesByRandomIds.get(rid) : null;\n"
            "                                if (msg != null) {\n"
            "                                    org.colgram.core.ColgramHookHandler.hookShouldPreventDelete(did, msg.getId());\n"
            "                                }\n"
            "                            }\n"
            "                        } else {",
        ],
        "                        // COLGRAM_CG81_SEC_DEL_RANDOMS_SQLITE = 1\n"
        "                        final long colgramSecDid = DialogObject.makeEncryptedDialogId(chat.id);\n"
        "                        final boolean colgramSecDelMuted = getMessagesController().isDialogMuted(colgramSecDid, 0);\n"
        "                        if (org.colgram.core.ColgramHookHandler.shouldPreserveDeletedForDialog(colgramSecDid, colgramSecDelMuted)) {\n"
        "                            final ArrayList<Long> colgramMissingRandomIds = new ArrayList<>();\n"
        "                            for (int i = 0; i < serviceMessage.action.random_ids.size(); i++) {\n"
        "                                Long rid = serviceMessage.action.random_ids.get(i);\n"
        "                                if (rid == null) continue;\n"
        "                                MessageObject msg = getMessagesController().dialogMessagesByRandomIds.get(rid);\n"
        "                                if (msg != null) {\n"
        "                                    org.colgram.core.ColgramHookHandler.hookShouldPreventDelete(currentAccount, colgramSecDid, msg.getId(), colgramSecDelMuted);\n"
        "                                } else {\n"
        "                                    colgramMissingRandomIds.add(rid);\n"
        "                                }\n"
        "                            }\n"
        "                            if (!colgramMissingRandomIds.isEmpty()) {\n"
        "                                getMessagesStorage().getStorageQueue().postRunnable(() -> {\n"
        "                                    SQLiteCursor colgramCur = null;\n"
        "                                    try {\n"
        "                                        colgramCur = getMessagesStorage().getDatabase().queryFinalized(\n"
        "                                                String.format(Locale.US, \"SELECT mid FROM randoms_v2 WHERE uid = %d AND random_id IN(%s)\",\n"
        "                                                        colgramSecDid, TextUtils.join(\",\", colgramMissingRandomIds)));\n"
        "                                        while (colgramCur.next()) {\n"
        "                                            int colgramMid = colgramCur.intValue(0);\n"
        "                                            org.colgram.core.ColgramHookHandler.hookShouldPreventDelete(currentAccount, colgramSecDid, colgramMid, colgramSecDelMuted);\n"
        "                                        }\n"
        "                                    } catch (Throwable ignored) {\n"
        "                                    } finally {\n"
        "                                        if (colgramCur != null) {\n"
        "                                            colgramCur.dispose();\n"
        "                                        }\n"
        "                                    }\n"
        "                                });\n"
        "                            }\n"
        "                        } else {",
        "SecretChatHelper resolve missing secret delete random_ids via SQLite with account/muted guards (CG81)",
        marker="// COLGRAM_CG81_SEC_DEL_RANDOMS_SQLITE = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    return changed


def _patch_dialogs_and_presence_engine(ui_dir: str, eol_patch_fn) -> int:
    changed = 0
    da_path = os.path.join(ui_dir, "DialogsActivity.java")

    if _patch_once(
        da_path,
        [
            "                    int minPinnedNum = Integer.MAX_VALUE;\n"
            "                    if (filter != null && !isDialogPinned(dialog)) {\n"
            "                        for (int c = 0, N = filter.pinnedDialogs.size(); c < N; c++) {\n"
            "                            minPinnedNum = Math.min(minPinnedNum, filter.pinnedDialogs.valueAt(c));\n"
            "                        }\n"
            "                        minPinnedNum -= canPinCount;\n"
            "                    }",
        ],
        "                    int minPinnedNum = Integer.MAX_VALUE;\n"
        "                    // COLGRAM_CG81_MIN_PIN_EMPTY_1 = 1\n"
        "                    if (filter != null && !isDialogPinned(dialog)) {\n"
        "                        if (filter.pinnedDialogs.size() == 0) {\n"
        "                            minPinnedNum = 0;\n"
        "                        } else {\n"
        "                            for (int c = 0, N = filter.pinnedDialogs.size(); c < N; c++) {\n"
        "                                minPinnedNum = Math.min(minPinnedNum, filter.pinnedDialogs.valueAt(c));\n"
        "                            }\n"
        "                            minPinnedNum -= canPinCount;\n"
        "                        }\n"
        "                    }",
        "DialogsActivity preview pin menu set minPinnedNum=0 when pinnedDialogs is empty (CG81)",
        marker="// COLGRAM_CG81_MIN_PIN_EMPTY_1 = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        da_path,
        [
            "        int minPinnedNum = Integer.MAX_VALUE;\n"
            "        if (filter != null && (action == pin || action == pin2) && canPinCount != 0) {\n"
            "            for (int c = 0, N = filter.pinnedDialogs.size(); c < N; c++) {\n"
            "                minPinnedNum = Math.min(minPinnedNum, filter.pinnedDialogs.valueAt(c));\n"
            "            }\n"
            "            minPinnedNum -= canPinCount;\n"
            "        }",
        ],
        "        int minPinnedNum = Integer.MAX_VALUE;\n"
        "        // COLGRAM_CG81_MIN_PIN_EMPTY_2 = 1\n"
        "        if (filter != null && (action == pin || action == pin2) && canPinCount != 0) {\n"
        "            if (filter.pinnedDialogs.size() == 0) {\n"
        "                minPinnedNum = 0;\n"
        "            } else {\n"
        "                for (int c = 0, N = filter.pinnedDialogs.size(); c < N; c++) {\n"
        "                    minPinnedNum = Math.min(minPinnedNum, filter.pinnedDialogs.valueAt(c));\n"
        "                }\n"
        "                minPinnedNum -= canPinCount;\n"
        "            }\n"
        "        }",
        "DialogsActivity bulk pin action set minPinnedNum=0 when pinnedDialogs is empty (CG81)",
        marker="// COLGRAM_CG81_MIN_PIN_EMPTY_2 = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    pme_path = os.path.join(ui_dir, "ColgramPresenceMonitorEngine.java")
    if _patch_once(
        pme_path,
        [
            "    private static final ConcurrentHashMap<Long, Integer> lastQueriedOutboxMsgId = new ConcurrentHashMap<>();\n"
            "    private static final ConcurrentHashMap<Long, Long> lastManualRefreshMs = new ConcurrentHashMap<>();\n"
            "    private static final ConcurrentHashMap<Long, Boolean> backfilledUserAttempted = new ConcurrentHashMap<>();",
        ],
        "    // COLGRAM_CG81_PME_ACCOUNT_KEYS = 1\n"
        "    private static final ConcurrentHashMap<String, Integer> lastQueriedOutboxMsgId = new ConcurrentHashMap<>();\n"
        "    private static final ConcurrentHashMap<String, Long> lastManualRefreshMs = new ConcurrentHashMap<>();\n"
        "    private static final ConcurrentHashMap<String, Boolean> backfilledUserAttempted = new ConcurrentHashMap<>();",
        "ColgramPresenceMonitorEngine key outbox/backfill maps by account:userId (CG81)",
        marker="COLGRAM_CG81_PME_ACCOUNT_KEYS = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        pme_path,
        [
            "    public static void onForegroundTimerTick(final int currentAccount) {\n"
            "        if (currentAccount < 0 || currentAccount >= UserConfig.MAX_ACCOUNT_COUNT) {\n"
            "            return;\n"
            "        }",
        ],
        "    public static void onForegroundTimerTick(final int currentAccount) {\n"
        "        // COLGRAM_CG81_PME_SELECTED_ACCOUNT = 1\n"
        "        if (currentAccount < 0 || currentAccount >= UserConfig.MAX_ACCOUNT_COUNT\n"
        "                || currentAccount != UserConfig.selectedAccount) {\n"
        "            return;\n"
        "        }",
        "ColgramPresenceMonitorEngine.onForegroundTimerTick gate to UserConfig.selectedAccount (CG81)",
        marker="// COLGRAM_CG81_PME_SELECTED_ACCOUNT = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        pme_path,
        [
            "        Integer prevMsgId = lastQueriedOutboxMsgId.get(userId);\n"
            "        if (prevMsgId != null && prevMsgId.intValue() >= maxMsgId) {\n"
            "            return;\n"
            "        }",
        ],
        "        final String colgramOutboxKey = currentAccount + \":\" + userId;\n"
        "        Integer prevMsgId = lastQueriedOutboxMsgId.get(colgramOutboxKey);\n"
        "        if (prevMsgId != null && prevMsgId.intValue() >= maxMsgId) {\n"
        "            return;\n"
        "        }",
        "ColgramPresenceMonitorEngine.maybeFetchVipOutboxReadDate read account:userId key (CG81)",
        marker="final String colgramOutboxKey = currentAccount + \":\" + userId;",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        pme_path,
        [
            "        lastQueriedOutboxMsgId.put(userId, maxMsgId);",
        ],
        "        lastQueriedOutboxMsgId.put(colgramOutboxKey, maxMsgId);",
        "ColgramPresenceMonitorEngine.maybeFetchVipOutboxReadDate write account:userId key (CG81)",
        marker="lastQueriedOutboxMsgId.put(colgramOutboxKey, maxMsgId);",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        pme_path,
        [
            "        if (backfilledUserAttempted.putIfAbsent(userId, Boolean.TRUE) != null) {",
        ],
        "        if (backfilledUserAttempted.putIfAbsent(currentAccount + \":\" + userId, Boolean.TRUE) != null) {",
        "ColgramPresenceMonitorEngine.requestOnDemandUserBackfill key by account:userId (CG81)",
        marker='backfilledUserAttempted.putIfAbsent(currentAccount + ":" + userId, Boolean.TRUE)',
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    return changed


def _patch_flag_secure_and_traffic(java_dir: str, eol_patch_fn) -> int:
    changed = 0
    fh_path = os.path.join(java_dir, "org", "telegram", "utils", "pip", "FloatingHost.java")
    rtmp_path = os.path.join(java_dir, "org", "telegram", "ui", "RtmpStreamActivity.java")
    dc_path = os.path.join(java_dir, "org", "telegram", "messenger", "DownloadController.java")
    fl_path = os.path.join(java_dir, "org", "telegram", "messenger", "FileLoader.java")

    if _patch_once(
        fh_path,
        [
            "        isSecure = content.isSecure();\n"
            "        windowLayoutParams.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;\n"
            "        if (isSecure) {\n"
            "            windowLayoutParams.flags |= WindowManager.LayoutParams.FLAG_SECURE;\n"
            "        }",
        ],
        "        isSecure = content.isSecure();\n"
        "        windowLayoutParams.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;\n"
        "        // COLGRAM_CG81_PIP_FLAG_SECURE_ADD = 1\n"
        "        if (isSecure && !org.colgram.core.ColgramHookHandler.shouldBypassFlagSecure()) {\n"
        "            windowLayoutParams.flags |= WindowManager.LayoutParams.FLAG_SECURE;\n"
        "        }",
        "FloatingHost.addWindow guard FLAG_SECURE with shouldBypassFlagSecure (CG81)",
        marker="// COLGRAM_CG81_PIP_FLAG_SECURE_ADD = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        fh_path,
        [
            "        isSecure = !isSecure;\n"
            "        if (isSecure) {\n"
            "            windowLayoutParams.flags |= WindowManager.LayoutParams.FLAG_SECURE;\n"
            "        } else {",
        ],
        "        isSecure = !isSecure;\n"
        "        // COLGRAM_CG81_PIP_FLAG_SECURE_UPD = 1\n"
        "        if (isSecure && !org.colgram.core.ColgramHookHandler.shouldBypassFlagSecure()) {\n"
        "            windowLayoutParams.flags |= WindowManager.LayoutParams.FLAG_SECURE;\n"
        "        } else {",
        "FloatingHost.updateSecureFlag guard FLAG_SECURE with shouldBypassFlagSecure (CG81)",
        marker="// COLGRAM_CG81_PIP_FLAG_SECURE_UPD = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        rtmp_path,
        [
            "        if (!BuildVars.DEBUG_PRIVATE_VERSION) {\n"
            "            params.flags |= WindowManager.LayoutParams.FLAG_SECURE;\n"
            "            AndroidUtilities.logFlagSecure();\n"
            "        }",
        ],
        "        // COLGRAM_CG81_RTMP_FLAG_SECURE = 1\n"
        "        if (!BuildVars.DEBUG_PRIVATE_VERSION && !org.colgram.core.ColgramHookHandler.shouldBypassFlagSecure()) {\n"
        "            params.flags |= WindowManager.LayoutParams.FLAG_SECURE;\n"
        "            AndroidUtilities.logFlagSecure();\n"
        "        }",
        "RtmpStreamActivity guard FLAG_SECURE with shouldBypassFlagSecure (CG81)",
        marker="// COLGRAM_CG81_RTMP_FLAG_SECURE = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        dc_path,
        [
            "        if (org.colgram.core.ColgramTrafficSaver.shouldBlockAutoDownload(\n"
            "                colgramKind, sz, colgramWifi, colgramFg, colgramPmOrSmall, colgramTtl, colgramAntiDel)) {\n"
            "            return true;\n"
            "        }",
        ],
        "        // COLGRAM_CG81_DC_READONLY_TRAFFIC_DEDUPE = 1\n"
        "        if (org.colgram.core.ColgramTrafficSaver.canBlockAutoDownload(\n"
        "                colgramKind, sz, colgramWifi, colgramFg, colgramPmOrSmall, colgramTtl, colgramAntiDel)) {\n"
        "            String colgramDlKey = \"dc_msg_\" + currentAccount + \"_\" + MessageObject.getDialogId(message) + \"_\" + message.id + \"_\" + colgramKind;\n"
        "            org.colgram.core.ColgramTrafficSaver.recordBlockedOnce(ApplicationLoader.applicationContext, colgramKind, colgramDlKey, sz);\n"
        "            return true;\n"
        "        }",
        "DownloadController.isColgramRawMessageBlocked use canBlockAutoDownload + recordBlockedOnce (CG81)",
        marker="// COLGRAM_CG81_DC_READONLY_TRAFFIC_DEDUPE = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        fl_path,
        [
            "        return org.colgram.core.ColgramTrafficSaver.shouldBlockAutoDownload(\n"
            "                mediaType, document.size, isWifi, fg, pmOrSmall, ttl, org.colgram.core.ColgramConfig.isAntiDeleteEnabled());",
        ],
        "        // COLGRAM_CG81_FL_READONLY_TRAFFIC_DEDUPE = 1\n"
        "        boolean colgramBlocked = org.colgram.core.ColgramTrafficSaver.canBlockAutoDownload(\n"
        "                mediaType, document.size, isWifi, fg, pmOrSmall, ttl, org.colgram.core.ColgramConfig.isAntiDeleteEnabled());\n"
        "        if (colgramBlocked) {\n"
        "            String colgramDocKey = \"fl_doc_\" + currentAccount + \"_\" + document.id + \"_\" + mediaType;\n"
        "            org.colgram.core.ColgramTrafficSaver.recordBlockedOnce(ApplicationLoader.applicationContext, mediaType, colgramDocKey, document.size);\n"
        "        }\n"
        "        return colgramBlocked;",
        "FileLoader.isColgramTrafficBlocked use canBlockAutoDownload + recordBlockedOnce (CG81)",
        marker="// COLGRAM_CG81_FL_READONLY_TRAFFIC_DEDUPE = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    return changed


def apply(target_repo: str, eol_patch_fn=None) -> int:
    """Apply all CG81 Audit Fixes & Telegram 13.4.6 Integration patches idempotently."""
    java_dir = os.path.join(target_repo, "TMessagesProj", "src", "main", "java")
    msg_dir = os.path.join(java_dir, "org", "telegram", "messenger")
    ui_dir = os.path.join(java_dir, "org", "telegram", "ui")
    changed = 0
    changed += _patch_notifications_controller(msg_dir, eol_patch_fn)
    changed += _patch_messages_storage(msg_dir, eol_patch_fn)
    changed += _patch_topics_controller(msg_dir, eol_patch_fn)
    changed += _patch_chat_activity(ui_dir, eol_patch_fn)
    changed += _patch_connections_manager(java_dir, eol_patch_fn)
    changed += _patch_qr_share_and_stories(ui_dir, eol_patch_fn)
    changed += _patch_messages_controller(msg_dir, eol_patch_fn)
    changed += _patch_secret_chat_helper(msg_dir, eol_patch_fn)
    changed += _patch_dialogs_and_presence_engine(ui_dir, eol_patch_fn)
    changed += _patch_flag_secure_and_traffic(java_dir, eol_patch_fn)
    return changed
