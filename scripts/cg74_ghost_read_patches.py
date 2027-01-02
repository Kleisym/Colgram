# -*- coding: utf-8 -*-
"""CG74 Ghost Mode Local Read & Privacy Leaks patch module.

Strictly 2-pass idempotent, EOL-preserving, pure-LF module, raising RuntimeError
on any missing anchor (zero silent skips).

Patches:
1. MessagesController.java:
   - Belt-and-suspenders removal of `ignoreSetOnline = true;` in
     `colgramOnConnectedGhostOffline()` and `updateTimerProc()` (and removal of
     unconditional `if (ignoreSetOnline) ignoreSetOnline = false;`).
   - `colgramFlushPendingLocalReadsIfGhostOff()`: switch to
     `ColgramLocalReadStore.getFlushableWatermarksSnapshot(..., isGhostAutoFlushOnDisableEnabled())`
     without touching method signature or adding `dialogs_read_inbox_max.get(did)`.
   - `colgramClampDialogLocalRead()`: honor `isGhostOnlyDialog(...)`, clear
     `unread_mark = false`, fix outgoing-reply fake 1-unread badge, and clamp
     `unread_reactions_count` and `unread_poll_votes_count`.
   - `markDialogAsRead()`: pass `colgramSafeInboxMax` (never raw MAX_VALUE when
     resolved), record ghost-only reads & clear `unread_mark`, record topic reads
     and dismiss OS notifications/badges via `NotificationsController`.
   - Clamp all 8 missing server sync/load paths (`processLoadedDialogFilters`,
     `reloadDialogsReadValue`, `loadFullChat`, `processLoadedMessages`,
     `resetDialogs`, `completeDialogsReset`, `getChannelDifference`,
     `getDifference`, `loadUnreadDialogs`).
   - Advance ghost-only watermark on own sent message confirmation in
     `NotificationCenter.messageReceivedByServer`.
   - `markPollVotesAsRead()`, `markReactionsAsRead()`,
     `markMessageContentAsRead()`, `markDialogAsUnread()`.
2. MessagesStorage.java:
   - Invalidate `colgramClampedUnreadLru` in `processPendingRead`,
     `markMessagesAsDeletedInternal` (both overloads), `deleteDialog`, and
     clear in `resetDialogs`.
   - `putDialogsInternal()`: honor `isGhostOnlyDialog`, use `Math.max(0, ...)`,
     clear `unread_mark`, always clamp `unread_count = 0` when
     `top_message <= localMax`, clamp reactions & poll votes.
   - `updateDialogsWithReadMessagesInternal()`: always bump `messageId` up to
     `colgramLocalWm` when higher (not only when `stillUnread > 0`).
   - `processPendingRead()`: clamp `Integer.MAX_VALUE` to `last_mid`, clear
     `flags = flags & ~1`, run `updateFiltersReadCounter` when `unread_mark`
     cleared, and clear `unread_push_messages` in Secret Chat branch.
   - `loadUnreadMessages()`: skip locally-read messages in both `messages_v2`
     and `unread_push_messages` loops.
3. TopicsController.java: clamp forum topics against `getLocalTopicReadMax(...)`.
4. NotificationsController.java: skip locally-read messages in
   `processNewMessages()` and `processLoadedUnreadMessages()`.
5. StoriesController.java & StoriesStorage.java: record local story reads under
   stealth/ghost mode and clamp `max_read_id` on load/put/storage write.
6. ConnectionsManager.java & FeedReports.java: drop `TL_messages_reportFeedEvents`
   and `TL_messages_markDialogUnread`, and short-circuit `FeedReports.event()` /
   `FeedReports.resume()`.
7. LocationController.java: guard `markLiveLoactionsAsRead()`.
"""
from __future__ import annotations

import os
from typing import Callable, Optional, Sequence, Tuple

MARKER_PREFIX = "COLGRAM_CG74_GHOST_READ"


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
    already_markers: Sequence[str] = (),
    eol_patch_fn: Optional[Callable[[str, str, str, str], bool]] = None,
) -> bool:
    if not os.path.isfile(path):
        raise RuntimeError(f"cg74_ghost_read_patches: missing file {path} for {label}")
    norm, eol = _read_norm(path)
    new_norm = replacement.replace("\r\n", "\n")
    marker_norm = marker.replace("\r\n", "\n") if marker else ""
    if (marker_norm and marker_norm in norm) or (new_norm and new_norm in norm):
        return False
    for am in already_markers:
        if am.replace("\r\n", "\n") in norm:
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
            return _write_if_changed(path, norm, norm.replace(m_old, m_new, 1), eol)
    raise RuntimeError(f"cg74_ghost_read_patches: missing anchor for {label} in {path}")


def _patch_messages_controller(msg_dir: str, eol_patch_fn) -> int:
    path = os.path.join(msg_dir, "MessagesController.java")
    changed = 0

    # 1. Belt-and-suspenders removal of ignoreSetOnline mutation under Ghost Mode
    if _patch_once(
        path,
        [
            "        // colgram-cg68-ghost-conn-pending-only\n"
            "        if (!getUserConfig().isClientActivated() || !org.colgram.core.ColgramHookHandler.shouldStayOffline()) {\n"
            "            return;\n"
            "        }\n"
            "        ignoreSetOnline = true;\n"
            "        if (!colgramPendingGhostOfflineResend) {",
        ],
        "        // colgram-cg68-ghost-conn-pending-only\n"
        "        // colgram-cg74-no-ignore-set-online-conn\n"
        "        if (!getUserConfig().isClientActivated() || !org.colgram.core.ColgramHookHandler.shouldStayOffline()) {\n"
        "            return;\n"
        "        }\n"
        "        if (!colgramPendingGhostOfflineResend) {",
        "MessagesController.colgramOnConnectedGhostOffline remove ignoreSetOnline=true (CG74)",
        marker="// colgram-cg74-no-ignore-set-online-conn",
        already_markers=(
            "        // colgram-cg68-ghost-conn-pending-only\n"
            "        if (!getUserConfig().isClientActivated() || !org.colgram.core.ColgramHookHandler.shouldStayOffline()) {\n"
            "            return;\n"
            "        }\n"
            "        if (!colgramPendingGhostOfflineResend) {",
        ),
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                // colgram-cg68-ghost-no-uncond-offline\n"
            "                ignoreSetOnline = true;\n"
            "                if (statusSettingState != 2 && colgramPendingGhostOfflineResend) {",
        ],
        "                // colgram-cg68-ghost-no-uncond-offline\n"
        "                // colgram-cg74-no-ignore-set-online-timer\n"
        "                if (statusSettingState != 2 && colgramPendingGhostOfflineResend) {",
        "MessagesController.updateTimerProc remove ignoreSetOnline=true (CG74)",
        marker="// colgram-cg74-no-ignore-set-online-timer",
        already_markers=(
            "                // colgram-cg68-ghost-no-uncond-offline\n"
            "                if (statusSettingState != 2 && colgramPendingGhostOfflineResend) {",
        ),
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "            } else {\n"
            "                if (ignoreSetOnline) {\n"
            "                    ignoreSetOnline = false;\n"
            "                }\n"
            "                if (colgramAlwaysOnline) {",
        ],
        "            } else {\n"
        "                // colgram-cg74-keep-upstream-ignore-set-online\n"
        "                if (colgramAlwaysOnline) {",
        "MessagesController.updateTimerProc preserve upstream ignoreSetOnline (CG74)",
        marker="// colgram-cg74-keep-upstream-ignore-set-online",
        already_markers=(
            "            } else {\n"
            "                if (colgramAlwaysOnline) {\n"
            "                    colgramEnsureAlwaysOnlineTick();",
        ),
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 2. colgramFlushPendingLocalReadsIfGhostOff -> getFlushableWatermarksSnapshot
    if _patch_once(
        path,
        [
            "            java.util.Map<Long, Integer> pending = org.colgram.core.ColgramLocalReadStore.getAccountWatermarksSnapshot(ApplicationLoader.applicationContext, currentAccount);",
        ],
        "            // colgram-cg74-flushable-watermarks\n"
        "            java.util.Map<Long, Integer> pending = org.colgram.core.ColgramLocalReadStore.getFlushableWatermarksSnapshot(\n"
        "                    ApplicationLoader.applicationContext, currentAccount, org.colgram.core.ColgramConfig.isGhostAutoFlushOnDisableEnabled());",
        "MessagesController.colgramFlushPendingLocalReadsIfGhostOff use flushable snapshot (CG74)",
        marker="// colgram-cg74-flushable-watermarks",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 3. colgramClampDialogLocalRead + colgramEffectiveInboxReadMax helper
    if _patch_once(
        path,
        [
            "        // colgram-cg34-clamp-dialog-mentions\n"
            "        boolean colgramGhostOn = org.colgram.core.ColgramConfig.isGhostReadEnabled();\n"
            "        int localMax = org.colgram.core.ColgramLocalReadStore.getLocalReadMax(ApplicationLoader.applicationContext, currentAccount, d.id);\n"
            "        if (localMax > 0) {\n"
            "            if (d.read_inbox_max_id >= localMax) {\n"
            "                org.colgram.core.ColgramLocalReadStore.clearIfCaughtUp(ApplicationLoader.applicationContext, currentAccount, d.id, d.read_inbox_max_id);\n"
            "            } else if (!colgramGhostOn) {\n"
            "                colgramFlushPendingLocalReadsIfGhostOff();\n"
            "            } else {\n"
            "                d.read_inbox_max_id = localMax;\n"
            "                if (d.top_message > 0 && d.top_message <= localMax) {\n"
            "                    d.unread_count = 0;\n"
            "                } else if (d.top_message > 0) {\n"
            "                    d.unread_count = Math.min(d.unread_count, Math.max(0, d.top_message - localMax));\n"
            "                }\n"
            "            }\n"
            "        }",
        ],
        "        // colgram-cg34-clamp-dialog-mentions\n"
        "        // colgram-cg74-clamp-dialog-full\n"
        "        boolean colgramGhostOn = org.colgram.core.ColgramConfig.isGhostReadEnabled();\n"
        "        boolean colgramGhostOnly = org.colgram.core.ColgramLocalReadStore.isGhostOnlyDialog(ApplicationLoader.applicationContext, currentAccount, d.id);\n"
        "        int localMax = org.colgram.core.ColgramLocalReadStore.getLocalReadMax(ApplicationLoader.applicationContext, currentAccount, d.id);\n"
        "        if (localMax > 0) {\n"
        "            if (d.read_inbox_max_id >= localMax) {\n"
        "                org.colgram.core.ColgramLocalReadStore.clearIfCaughtUp(ApplicationLoader.applicationContext, currentAccount, d.id, d.read_inbox_max_id);\n"
        "            } else if (!colgramGhostOn && !colgramGhostOnly) {\n"
        "                colgramFlushPendingLocalReadsIfGhostOff();\n"
        "            } else {\n"
        "                d.read_inbox_max_id = localMax;\n"
        "                if (d.top_message > 0 && d.top_message <= localMax) {\n"
        "                    d.unread_count = 0;\n"
        "                    d.unread_mark = false;\n"
        "                } else if (d.top_message > 0) {\n"
        "                    d.unread_count = Math.min(d.unread_count, Math.max(0, d.top_message - localMax));\n"
        "                    if (d.unread_count > 0) {\n"
        "                        ArrayList<MessageObject> colgramTopList = dialogMessage.get(d.id);\n"
        "                        if (colgramTopList != null && !colgramTopList.isEmpty()) {\n"
        "                            boolean colgramTopIsOut = false;\n"
        "                            boolean colgramHasIncomingAfter = false;\n"
        "                            try {\n"
        "                                for (int ci = 0; ci < colgramTopList.size(); ci++) {\n"
        "                                    MessageObject cmo = colgramTopList.get(ci);\n"
        "                                    if (cmo == null) continue;\n"
        "                                    int cmid = cmo.getId();\n"
        "                                    if (cmid == d.top_message && cmo.isOut()) {\n"
        "                                        colgramTopIsOut = true;\n"
        "                                    } else if (cmid > localMax && !cmo.isOut()) {\n"
        "                                        colgramHasIncomingAfter = true;\n"
        "                                        break;\n"
        "                                    }\n"
        "                                }\n"
        "                            } catch (IndexOutOfBoundsException ignored) {\n"
        "                                colgramHasIncomingAfter = true;\n"
        "                            }\n"
        "                            if (colgramTopIsOut && !colgramHasIncomingAfter) {\n"
        "                                d.unread_count = 0;\n"
        "                            }\n"
        "                        }\n"
        "                    }\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        if (org.colgram.core.ColgramLocalReadStore.shouldClampUnreadReactions(\n"
        "                ApplicationLoader.applicationContext, currentAccount, d.id, d.top_message, d.unread_reactions_count)) {\n"
        "            d.unread_reactions_count = 0;\n"
        "        }\n"
        "        if (org.colgram.core.ColgramLocalReadStore.shouldClampUnreadPollVotes(\n"
        "                ApplicationLoader.applicationContext, currentAccount, d.id, d.top_message, d.unread_poll_votes_count)) {\n"
        "            d.unread_poll_votes_count = 0;\n"
        "        }",
        "MessagesController.colgramClampDialogLocalRead ghost-only/unread_mark/out-reply/reactions/poll clamp (CG74)",
        marker="// colgram-cg74-clamp-dialog-full",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "    public ConcurrentHashMap<Long, Integer> dialogs_read_outbox_max = new ConcurrentHashMap<>(100, 1.0f, 2);",
        ],
        "    // colgram-cg74-eff-inbox-max\n"
        "    private int colgramEffectiveInboxReadMax(long dialogId, int serverMax) {\n"
        "        if (DialogObject.isEncryptedDialog(dialogId) || DialogObject.isFolderDialogId(dialogId)) {\n"
        "            return serverMax;\n"
        "        }\n"
        "        int localMax = org.colgram.core.ColgramLocalReadStore.getLocalReadMax(ApplicationLoader.applicationContext, currentAccount, dialogId);\n"
        "        if (localMax <= 0) {\n"
        "            return serverMax;\n"
        "        }\n"
        "        if (serverMax >= localMax) {\n"
        "            org.colgram.core.ColgramLocalReadStore.clearIfCaughtUp(ApplicationLoader.applicationContext, currentAccount, dialogId, serverMax);\n"
        "            return serverMax;\n"
        "        }\n"
        "        if (org.colgram.core.ColgramConfig.isGhostReadEnabled()\n"
        "                || org.colgram.core.ColgramLocalReadStore.isGhostOnlyDialog(ApplicationLoader.applicationContext, currentAccount, dialogId)) {\n"
        "            return localMax;\n"
        "        }\n"
        "        return serverMax;\n"
        "    }\n"
        "    public ConcurrentHashMap<Long, Integer> dialogs_read_outbox_max = new ConcurrentHashMap<>(100, 1.0f, 2);",
        "MessagesController add colgramEffectiveInboxReadMax helper (CG74)",
        marker="// colgram-cg74-eff-inbox-max",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 4. markDialogAsRead(): threadId != 0 local topic read + notif dismissal, safe inbox max, ghost-only read
    if _patch_once(
        path,
        [
            "        if (threadId != 0) {\n"
            "            if (colgramGhostRead && !DialogObject.isEncryptedDialog(dialogId) && colgramEffMaxId > 0) {\n"
            "                getMessagesStorage().updateRepliesMaxReadId(dialogId < 0 ? -dialogId : dialogId, threadId, colgramEffMaxId, 0, true);\n"
            "                if (dialogId < 0) {\n"
            "                    getTopicsController().updateMaxReadId(-dialogId, threadId, colgramEffMaxId, 0, 0);\n"
            "                }\n"
            "            }\n"
            "            createReadTask = maxPositiveId != Integer.MAX_VALUE;\n"
            "        } else {",
        ],
        "        if (threadId != 0) {\n"
        "            if (colgramGhostRead && !DialogObject.isEncryptedDialog(dialogId) && colgramEffMaxId > 0) {\n"
        "                // colgram-cg74-ghost-topic-read\n"
        "                org.colgram.core.ColgramLocalReadStore.recordLocalTopicRead(ApplicationLoader.applicationContext, currentAccount, dialogId, threadId, colgramEffMaxId);\n"
        "                getMessagesStorage().updateRepliesMaxReadId(dialogId < 0 ? -dialogId : dialogId, threadId, colgramEffMaxId, 0, true);\n"
        "                if (dialogId < 0) {\n"
        "                    getTopicsController().updateMaxReadId(-dialogId, threadId, colgramEffMaxId, 0, 0);\n"
        "                }\n"
        "                final int colgramTopicReadMax = colgramEffMaxId;\n"
        "                final boolean colgramTopicPopup = popup;\n"
        "                getMessagesStorage().getStorageQueue().postRunnable(() -> AndroidUtilities.runOnUIThread(() -> {\n"
        "                    if (!colgramTopicPopup) {\n"
        "                        getNotificationsController().processReadMessages(null, dialogId, 0, colgramTopicReadMax, false);\n"
        "                        LongSparseIntArray dialogsToUpdate = new LongSparseIntArray(1);\n"
        "                        dialogsToUpdate.put(dialogId, 0);\n"
        "                        getNotificationsController().processDialogsUpdateRead(dialogsToUpdate);\n"
        "                    } else {\n"
        "                        getNotificationsController().processReadMessages(null, dialogId, 0, colgramTopicReadMax, true);\n"
        "                        LongSparseIntArray dialogsToUpdate = new LongSparseIntArray(1);\n"
        "                        dialogsToUpdate.put(dialogId, -1);\n"
        "                        getNotificationsController().processDialogsUpdateRead(dialogsToUpdate);\n"
        "                    }\n"
        "                }));\n"
        "            }\n"
        "            createReadTask = maxPositiveId != Integer.MAX_VALUE;\n"
        "        } else {",
        "MessagesController.markDialogAsRead record topic read & clear notifications under Ghost Mode (CG74)",
        marker="// colgram-cg74-ghost-topic-read",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                if (colgramSafeInboxMax > 0) {\n"
            "                    dialogs_read_inbox_max.put(dialogId, Math.max(value, colgramSafeInboxMax));\n"
            "                }\n\n"
            "                getMessagesStorage().processPendingRead(dialogId, maxPositiveId, maxNegativeId, scheduledCount);",
        ],
        "                if (colgramSafeInboxMax > 0) {\n"
        "                    dialogs_read_inbox_max.put(dialogId, Math.max(value, colgramSafeInboxMax));\n"
        "                }\n\n"
        "                // colgram-cg74-safe-pending-read\n"
        "                getMessagesStorage().processPendingRead(dialogId, colgramSafeInboxMax > 0 ? colgramSafeInboxMax : maxPositiveId, maxNegativeId, scheduledCount);",
        "MessagesController.markDialogAsRead pass colgramSafeInboxMax to processPendingRead (CG74)",
        marker="// colgram-cg74-safe-pending-read",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                org.colgram.core.ColgramLocalReadStore.recordLocalRead(ApplicationLoader.applicationContext, currentAccount, dialogId, colgramEffMaxId);\n"
            "                TLRPC.Dialog ghostDlg = dialogs_dict.get(dialogId);\n"
            "                if (ghostDlg != null && colgramEffMaxId > ghostDlg.read_inbox_max_id) {\n"
            "                    ghostDlg.read_inbox_max_id = colgramEffMaxId;\n"
            "                }",
        ],
        "                // colgram-cg74-ghost-only-read\n"
        "                org.colgram.core.ColgramLocalReadStore.recordGhostOnlyRead(ApplicationLoader.applicationContext, currentAccount, dialogId, colgramEffMaxId);\n"
        "                TLRPC.Dialog ghostDlg = dialogs_dict.get(dialogId);\n"
        "                if (ghostDlg != null) {\n"
        "                    if (colgramEffMaxId > ghostDlg.read_inbox_max_id) {\n"
        "                        ghostDlg.read_inbox_max_id = colgramEffMaxId;\n"
        "                    }\n"
        "                    ghostDlg.unread_mark = false;\n"
        "                }",
        "MessagesController.markDialogAsRead record ghost-only read & clear unread_mark (CG74)",
        marker="// colgram-cg74-ghost-only-read",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 5. Clamp all 8 missing server sync/load paths
    if _patch_once(
        path,
        [
            "                new_dialogs_dict.put(d.id, d);\n\n"
            "                Integer value = dialogs_read_inbox_max.get(d.id);\n"
            "                if (value == null) {\n"
            "                    value = 0;\n"
            "                }\n"
            "                dialogs_read_inbox_max.put(d.id, Math.max(value, d.read_inbox_max_id));\n\n"
            "                value = dialogs_read_outbox_max.get(d.id);\n"
            "                if (value == null) {\n"
            "                    value = 0;\n"
            "                }\n"
            "                dialogs_read_outbox_max.put(d.id, Math.max(value, d.read_outbox_max_id));\n"
            "            }\n\n"
            "            if (pinnedRemoteDialogs != null && !pinnedRemoteDialogs.dialogs.isEmpty()) {",
        ],
        "                colgramClampDialogLocalRead(d); // colgram-cg74-clamp-filters\n"
        "                new_dialogs_dict.put(d.id, d);\n\n"
        "                Integer value = dialogs_read_inbox_max.get(d.id);\n"
        "                if (value == null) {\n"
        "                    value = 0;\n"
        "                }\n"
        "                dialogs_read_inbox_max.put(d.id, Math.max(value, d.read_inbox_max_id));\n\n"
        "                value = dialogs_read_outbox_max.get(d.id);\n"
        "                if (value == null) {\n"
        "                    value = 0;\n"
        "                }\n"
        "                dialogs_read_outbox_max.put(d.id, Math.max(value, d.read_outbox_max_id));\n"
        "            }\n\n"
        "            if (pinnedRemoteDialogs != null && !pinnedRemoteDialogs.dialogs.isEmpty()) {",
        "MessagesController.processLoadedDialogFilters clamp synced dialog (CG74)",
        marker="// colgram-cg74-clamp-filters",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                    TLRPC.Dialog dialog = res.dialogs.get(a);\n"
            "                    DialogObject.initDialog(dialog);\n\n"
            "                    Integer value = dialogs_read_inbox_max.get(dialog.id);",
        ],
        "                    TLRPC.Dialog dialog = res.dialogs.get(a);\n"
        "                    DialogObject.initDialog(dialog);\n"
        "                    colgramClampDialogLocalRead(dialog); // colgram-cg74-clamp-reload-read\n\n"
        "                    Integer value = dialogs_read_inbox_max.get(dialog.id);",
        "MessagesController.reloadDialogsReadValue clamp synced dialog (CG74)",
        marker="// colgram-cg74-clamp-reload-read",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                    dialogs_read_inbox_max.put(dialogId, Math.max(res.full_chat.read_inbox_max_id, value));\n"
            "                    if (res.full_chat.read_inbox_max_id > value) {\n"
            "                        ArrayList<TLRPC.Update> arrayList = new ArrayList<>();\n"
            "                        TL_update.TL_updateReadChannelInbox update = new TL_update.TL_updateReadChannelInbox();",
        ],
        "                    // colgram-cg74-clamp-loadfullchat\n"
        "                    int colgramFullLocalMax = colgramEffectiveInboxReadMax(dialogId, res.full_chat.read_inbox_max_id);\n"
        "                    if (colgramFullLocalMax > res.full_chat.read_inbox_max_id) {\n"
        "                        res.full_chat.read_inbox_max_id = colgramFullLocalMax;\n"
        "                        TLRPC.Dialog colgramCd = dialogs_dict.get(dialogId);\n"
        "                        if (colgramCd != null && colgramCd.top_message > 0 && colgramCd.top_message <= colgramFullLocalMax) {\n"
        "                            res.full_chat.unread_count = 0;\n"
        "                        } else if (colgramCd != null && colgramCd.top_message > colgramFullLocalMax) {\n"
        "                            res.full_chat.unread_count = Math.min(res.full_chat.unread_count, Math.max(0, colgramCd.top_message - colgramFullLocalMax));\n"
        "                        }\n"
        "                    }\n"
        "                    dialogs_read_inbox_max.put(dialogId, Math.max(res.full_chat.read_inbox_max_id, value));\n"
        "                    if (res.full_chat.read_inbox_max_id > value) {\n"
        "                        ArrayList<TLRPC.Update> arrayList = new ArrayList<>();\n"
        "                        TL_update.TL_updateReadChannelInbox update = new TL_update.TL_updateReadChannelInbox();",
        "MessagesController.loadFullChat clamp full_chat read_inbox_max_id & unread_count (CG74)",
        marker="// colgram-cg74-clamp-loadfullchat",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "            for (int a = 0; a < size; a++) {\n"
            "                TLRPC.Message message = messagesRes.messages.get(a);\n\n"
            "                if (mode == 0) {",
        ],
        "            inboxValue = colgramEffectiveInboxReadMax(dialogId, inboxValue); // colgram-cg74-clamp-loaded-msgs\n"
        "            for (int a = 0; a < size; a++) {\n"
        "                TLRPC.Message message = messagesRes.messages.get(a);\n\n"
        "                if (mode == 0) {",
        "MessagesController.processLoadedMessages clamp inboxValue (CG74)",
        marker="// colgram-cg74-clamp-loaded-msgs",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                new_dialogs_dict.put(d.id, d);\n\n"
            "                Integer value = dialogs_read_inbox_max.get(d.id);\n"
            "                if (value == null) {\n"
            "                    value = 0;\n"
            "                }\n"
            "                dialogs_read_inbox_max.put(d.id, Math.max(value, d.read_inbox_max_id));\n\n"
            "                value = dialogs_read_outbox_max.get(d.id);\n"
            "                if (value == null) {\n"
            "                    value = 0;\n"
            "                }\n"
            "                dialogs_read_outbox_max.put(d.id, Math.max(value, d.read_outbox_max_id));\n"
            "            }\n\n"
            "            ImageLoader.saveMessagesThumbs(resetDialogsAll.messages);",
        ],
        "                colgramClampDialogLocalRead(d); // colgram-cg74-clamp-reset-dialogs\n"
        "                new_dialogs_dict.put(d.id, d);\n\n"
        "                Integer value = dialogs_read_inbox_max.get(d.id);\n"
        "                if (value == null) {\n"
        "                    value = 0;\n"
        "                }\n"
        "                dialogs_read_inbox_max.put(d.id, Math.max(value, d.read_inbox_max_id));\n\n"
        "                value = dialogs_read_outbox_max.get(d.id);\n"
        "                if (value == null) {\n"
        "                    value = 0;\n"
        "                }\n"
        "                dialogs_read_outbox_max.put(d.id, Math.max(value, d.read_outbox_max_id));\n"
        "            }\n\n"
        "            ImageLoader.saveMessagesThumbs(resetDialogsAll.messages);",
        "MessagesController.resetDialogs clamp synced dialog (CG74)",
        marker="// colgram-cg74-clamp-reset-dialogs",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                    if (value.draft instanceof TLRPC.TL_draftMessage) {\n"
            "                        mediaDataController.saveDraft(value.id, 0, value.draft, null, false);\n"
            "                    }\n"
            "                    dialogs_dict.put(key, value);",
        ],
        "                    if (value.draft instanceof TLRPC.TL_draftMessage) {\n"
        "                        mediaDataController.saveDraft(value.id, 0, value.draft, null, false);\n"
        "                    }\n"
        "                    colgramClampDialogLocalRead(value); // colgram-cg74-clamp-complete-reset\n"
        "                    dialogs_dict.put(key, value);",
        "MessagesController.completeDialogsReset clamp dialog (CG74)",
        marker="// colgram-cg74-clamp-complete-reset",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                                Integer inboxValue = dialogs_read_inbox_max.get(dialogId);\n"
            "                                if (inboxValue == null) {\n"
            "                                    inboxValue = getMessagesStorage().getDialogReadMax(false, dialogId);\n"
            "                                    dialogs_read_inbox_max.put(dialogId, inboxValue);\n"
            "                                }\n\n"
            "                                Integer outboxValue = dialogs_read_outbox_max.get(dialogId);",
        ],
        "                                Integer inboxValue = dialogs_read_inbox_max.get(dialogId);\n"
        "                                if (inboxValue == null) {\n"
        "                                    inboxValue = getMessagesStorage().getDialogReadMax(false, dialogId);\n"
        "                                    dialogs_read_inbox_max.put(dialogId, inboxValue);\n"
        "                                }\n"
        "                                inboxValue = colgramEffectiveInboxReadMax(dialogId, inboxValue); // colgram-cg74-clamp-chdiff\n\n"
        "                                Integer outboxValue = dialogs_read_outbox_max.get(dialogId);",
        "MessagesController.getChannelDifference clamp inboxValue (CG74)",
        marker="// colgram-cg74-clamp-chdiff",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                            Integer inboxValue = dialogs_read_inbox_max.get(dialogId);\n"
            "                            if (inboxValue == null) {\n"
            "                                inboxValue = getMessagesStorage().getDialogReadMax(false, dialogId);\n"
            "                                dialogs_read_inbox_max.put(dialogId, inboxValue);\n"
            "                            }\n\n"
            "                            Integer outboxValue = dialogs_read_outbox_max.get(dialogId);",
        ],
        "                            Integer inboxValue = dialogs_read_inbox_max.get(dialogId);\n"
        "                            if (inboxValue == null) {\n"
        "                                inboxValue = getMessagesStorage().getDialogReadMax(false, dialogId);\n"
        "                                dialogs_read_inbox_max.put(dialogId, inboxValue);\n"
        "                            }\n"
        "                            inboxValue = colgramEffectiveInboxReadMax(dialogId, inboxValue); // colgram-cg74-clamp-chdiff-tl\n\n"
        "                            Integer outboxValue = dialogs_read_outbox_max.get(dialogId);",
        "MessagesController.getChannelDifference tooLong clamp inboxValue (CG74)",
        marker="// colgram-cg74-clamp-chdiff-tl",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                            final TLRPC.Dialog colgramTooLongDialog = ((TLRPC.TL_updates_channelDifferenceTooLong) res).dialog;\n"
            "                            getMessagesStorage().overwriteChannel(channelId,",
        ],
        "                            final TLRPC.Dialog colgramTooLongDialog = ((TLRPC.TL_updates_channelDifferenceTooLong) res).dialog;\n"
        "                            colgramClampDialogLocalRead(colgramTooLongDialog); // colgram-cg74-clamp-chdiff-tl-dlg\n"
        "                            getMessagesStorage().overwriteChannel(channelId,",
        "MessagesController.getChannelDifference tooLong clamp res.dialog (CG74)",
        marker="// colgram-cg74-clamp-chdiff-tl-dlg",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                                            ConcurrentHashMap<Long, Integer> read_max = message.out ? dialogs_read_outbox_max : dialogs_read_inbox_max;\n"
            "                                            Integer value = read_max.get(message.dialog_id);\n"
            "                                            if (value == null) {\n"
            "                                                value = getMessagesStorage().getDialogReadMax(message.out, message.dialog_id);\n"
            "                                                read_max.put(message.dialog_id, value);\n"
            "                                            }\n"
            "                                            message.unread = value < message.id;",
        ],
        "                                            ConcurrentHashMap<Long, Integer> read_max = message.out ? dialogs_read_outbox_max : dialogs_read_inbox_max;\n"
        "                                            Integer value = read_max.get(message.dialog_id);\n"
        "                                            if (value == null) {\n"
        "                                                value = getMessagesStorage().getDialogReadMax(message.out, message.dialog_id);\n"
        "                                                read_max.put(message.dialog_id, value);\n"
        "                                            }\n"
        "                                            // colgram-cg74-clamp-getdiff\n"
        "                                            int colgramEffDiffRead = message.out ? value : colgramEffectiveInboxReadMax(message.dialog_id, value);\n"
        "                                            message.unread = colgramEffDiffRead < message.id;",
        "MessagesController.getDifference clamp inboxValue before message.unread (CG74)",
        marker="// colgram-cg74-clamp-getdiff",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                        getMessagesStorage().setDialogUnread(did, true);\n"
            "                        TLRPC.Dialog dialog = dialogs_dict.get(did);\n"
            "                        if (dialog != null && !dialog.unread_mark) {",
        ],
        "                        // colgram-cg74-skip-unread-mark-locally-read\n"
        "                        TLRPC.Dialog dialog = dialogs_dict.get(did);\n"
        "                        int colgramLocalWm = !DialogObject.isEncryptedDialog(did)\n"
        "                                ? org.colgram.core.ColgramLocalReadStore.getLocalReadMax(ApplicationLoader.applicationContext, currentAccount, did)\n"
        "                                : 0;\n"
        "                        boolean colgramSuppressMark = colgramLocalWm > 0\n"
        "                                && (org.colgram.core.ColgramConfig.isGhostReadEnabled()\n"
        "                                        || org.colgram.core.ColgramLocalReadStore.isGhostOnlyDialog(ApplicationLoader.applicationContext, currentAccount, did))\n"
        "                                && dialog != null && dialog.top_message > 0 && dialog.top_message <= colgramLocalWm;\n"
        "                        if (colgramSuppressMark) {\n"
        "                            continue;\n"
        "                        }\n"
        "                        getMessagesStorage().setDialogUnread(did, true);\n"
        "                        if (dialog != null && !dialog.unread_mark) {",
        "MessagesController.loadUnreadDialogs skip unread_mark for locally-read dialog (CG74)",
        marker="// colgram-cg74-skip-unread-mark-locally-read",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 6. Advance ghost-only watermark on own sent message confirmation
    if _patch_once(
        path,
        [
            "            TLRPC.Dialog dialog = dialogs_dict.get(did);\n"
            "            if (dialog != null && dialog.top_message == msgId) {\n"
            "                dialog.top_message = newMsgId;\n"
            "                getNotificationCenter().postNotificationName(NotificationCenter.dialogsNeedReload);\n"
            "            }",
        ],
        "            TLRPC.Dialog dialog = dialogs_dict.get(did);\n"
        "            if (dialog != null && dialog.top_message == msgId) {\n"
        "                dialog.top_message = newMsgId;\n"
        "                // colgram-cg74-advance-ghost-on-send\n"
        "                if (did != null && newMsgId != null && newMsgId > 0 && dialog.unread_count == 0\n"
        "                        && !DialogObject.isEncryptedDialog(did)\n"
        "                        && org.colgram.core.ColgramLocalReadStore.isGhostOnlyDialog(ApplicationLoader.applicationContext, currentAccount, did)) {\n"
        "                    org.colgram.core.ColgramLocalReadStore.recordGhostOnlyRead(ApplicationLoader.applicationContext, currentAccount, did, newMsgId);\n"
        "                    if (newMsgId > dialog.read_inbox_max_id) {\n"
        "                        dialog.read_inbox_max_id = newMsgId;\n"
        "                    }\n"
        "                }\n"
        "                getNotificationCenter().postNotificationName(NotificationCenter.dialogsNeedReload);\n"
        "            }",
        "MessagesController advance ghost-only watermark on own sent message (CG74)",
        marker="// colgram-cg74-advance-ghost-on-send",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 7. markPollVotesAsRead(): apply local read & record watermark under Ghost Read
    if _patch_once(
        path,
        [
            "    public void markPollVotesAsRead(long dialogId, long topicId) {\n"
            "        if (org.colgram.core.ColgramHookHandler.shouldPreventReadReceipt(dialogId)) {\n"
            "            return; // colgram-ghost-read-poll-votes\n"
            "        }\n"
            "        if (topicId == 0) {\n"
            "            TLRPC.Dialog dialog = dialogs_dict.get(dialogId);\n"
            "            if (dialog != null) {\n"
            "                dialog.unread_poll_votes_count = 0;\n"
            "            }\n"
            "            if (isForum(dialogId) || isMonoForumWithManageRights(dialogId)) {\n"
            "                topicsController.markAllPollVotesAsRead(-dialogId);\n"
            "            }\n"
            "        } else {\n"
            "            topicsController.markAllPollVotesAsRead(-dialogId, topicId);\n"
            "        }\n"
            "        getMessagesStorage().updateUnreadPollVotesCount(dialogId, topicId, 0);",
        ],
        "    public void markPollVotesAsRead(long dialogId, long topicId) {\n"
        "        // colgram-cg74-ghost-poll-votes\n"
        "        int colgramPollTopMsg = 0;\n"
        "        if (topicId == 0) {\n"
        "            TLRPC.Dialog dialog = dialogs_dict.get(dialogId);\n"
        "            if (dialog != null) {\n"
        "                colgramPollTopMsg = Math.max(0, dialog.top_message);\n"
        "                dialog.unread_poll_votes_count = 0;\n"
        "            }\n"
        "            if (isForum(dialogId) || isMonoForumWithManageRights(dialogId)) {\n"
        "                topicsController.markAllPollVotesAsRead(-dialogId);\n"
        "            }\n"
        "        } else {\n"
        "            topicsController.markAllPollVotesAsRead(-dialogId, topicId);\n"
        "        }\n"
        "        getMessagesStorage().updateUnreadPollVotesCount(dialogId, topicId, 0);\n"
        "        if (org.colgram.core.ColgramHookHandler.shouldPreventReadReceipt(dialogId)) {\n"
        "            // colgram-ghost-read-poll-votes\n"
        "            if (topicId == 0 && colgramPollTopMsg > 0) {\n"
        "                org.colgram.core.ColgramLocalReadStore.recordLocalPollVotesRead(ApplicationLoader.applicationContext, currentAccount, dialogId, colgramPollTopMsg);\n"
        "            }\n"
        "            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.updateInterfaces, UPDATE_MASK_REACTIONS_READ);\n"
        "            return;\n"
        "        }",
        "MessagesController.markPollVotesAsRead local clear & watermark under Ghost Mode (CG74)",
        marker="// colgram-cg74-ghost-poll-votes",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 8. markReactionsAsRead(): record watermark under Ghost Read
    if _patch_once(
        path,
        [
            "    public void markReactionsAsRead(long dialogId, long topicId) {\n"
            "        if (topicId == 0) {\n"
            "            TLRPC.Dialog dialog = dialogs_dict.get(dialogId);\n"
            "            if (dialog != null) {\n"
            "                dialog.unread_reactions_count = 0;\n"
            "            }\n"
            "            if (isForum(dialogId) || isMonoForumWithManageRights(dialogId)) {\n"
            "                topicsController.markAllReactionsAsRead(-dialogId);\n"
            "            }\n"
            "        } else {\n"
            "            topicsController.markAllReactionsAsRead(-dialogId, topicId);\n"
            "        }\n"
            "        getMessagesStorage().updateUnreadReactionsCount(dialogId, topicId, 0);\n"
            "        if (org.colgram.core.ColgramHookHandler.shouldPreventReadReceipt(dialogId)) {\n"
            "            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.updateInterfaces, UPDATE_MASK_REACTIONS_READ);\n"
            "            return;\n"
            "        }",
        ],
        "    public void markReactionsAsRead(long dialogId, long topicId) {\n"
        "        // colgram-cg74-ghost-reactions\n"
        "        int colgramReactTopMsg = 0;\n"
        "        if (topicId == 0) {\n"
        "            TLRPC.Dialog dialog = dialogs_dict.get(dialogId);\n"
        "            if (dialog != null) {\n"
        "                colgramReactTopMsg = Math.max(0, dialog.top_message);\n"
        "                dialog.unread_reactions_count = 0;\n"
        "            }\n"
        "            if (isForum(dialogId) || isMonoForumWithManageRights(dialogId)) {\n"
        "                topicsController.markAllReactionsAsRead(-dialogId);\n"
        "            }\n"
        "        } else {\n"
        "            topicsController.markAllReactionsAsRead(-dialogId, topicId);\n"
        "        }\n"
        "        getMessagesStorage().updateUnreadReactionsCount(dialogId, topicId, 0);\n"
        "        if (org.colgram.core.ColgramHookHandler.shouldPreventReadReceipt(dialogId)) {\n"
        "            if (topicId == 0 && colgramReactTopMsg > 0) {\n"
        "                org.colgram.core.ColgramLocalReadStore.recordLocalReactionsRead(ApplicationLoader.applicationContext, currentAccount, dialogId, colgramReactTopMsg);\n"
        "            }\n"
        "            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.updateInterfaces, UPDATE_MASK_REACTIONS_READ);\n"
        "            return;\n"
        "        }",
        "MessagesController.markReactionsAsRead record watermark under Ghost Mode (CG74)",
        marker="// colgram-cg74-ghost-reactions",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 9. markMessageContentAsRead(): record mention and played voice/round content reads
    if _patch_once(
        path,
        [
            "        ArrayList<Integer> arrayList = new ArrayList<>();\n"
            "        if (messageObject.messageOwner.mentioned) {\n"
            "            getMessagesStorage().markMentionMessageAsRead(-messageObject.messageOwner.peer_id.channel_id, messageObject.getId(), messageObject.getDialogId());\n"
            "        }\n"
            "        arrayList.add(messageObject.getId());\n"
            "        long dialogId = messageObject.getDialogId();",
        ],
        "        // colgram-cg74-ghost-content-read\n"
        "        long dialogId = messageObject.getDialogId();\n"
        "        boolean colgramGhostContent = org.colgram.core.ColgramHookHandler.shouldPreventReadReceipt(dialogId);\n"
        "        ArrayList<Integer> arrayList = new ArrayList<>();\n"
        "        if (messageObject.messageOwner.mentioned) {\n"
        "            if (colgramGhostContent) {\n"
        "                org.colgram.core.ColgramLocalReadStore.recordLocalMentionRead(ApplicationLoader.applicationContext, currentAccount, dialogId, messageObject.getId());\n"
        "            }\n"
        "            getMessagesStorage().markMentionMessageAsRead(-messageObject.messageOwner.peer_id.channel_id, messageObject.getId(), messageObject.getDialogId());\n"
        "        }\n"
        "        if (colgramGhostContent && (messageObject.isVoice() || messageObject.isRoundVideo())) {\n"
        "            org.colgram.core.ColgramLocalReadStore.recordLocalContentRead(ApplicationLoader.applicationContext, currentAccount, dialogId, messageObject.getId());\n"
        "        }\n"
        "        arrayList.add(messageObject.getId());",
        "MessagesController.markMessageContentAsRead record mention/content reads under Ghost Mode (CG74)",
        marker="// colgram-cg74-ghost-content-read",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 10. markDialogAsUnread(): keep local-only under Ghost Read or Ghost Online
    if _patch_once(
        path,
        [
            "            if (dialogsListsHideRead()) {\n"
            "                sortDialogs(null);\n"
            "                getNotificationCenter().postNotificationName(NotificationCenter.dialogsNeedReload);\n"
            "            }\n"
            "        }\n"
            "        if (!DialogObject.isEncryptedDialog(dialogId)) {\n"
            "            TLRPC.TL_messages_markDialogUnread req = new TLRPC.TL_messages_markDialogUnread();",
        ],
        "            if (dialogsListsHideRead()) {\n"
        "                sortDialogs(null);\n"
        "                getNotificationCenter().postNotificationName(NotificationCenter.dialogsNeedReload);\n"
        "            }\n"
        "        }\n"
        "        // colgram-cg74-ghost-mark-unread\n"
        "        if ((org.colgram.core.ColgramHookHandler.shouldPreventReadReceipt(dialogId)\n"
        "                || org.colgram.core.ColgramHookHandler.shouldStayOffline())\n"
        "                && !org.colgram.core.ColgramGhostMode.isAllowingSpamMentionClear()) {\n"
        "            return;\n"
        "        }\n"
        "        if (!DialogObject.isEncryptedDialog(dialogId)) {\n"
        "            TLRPC.TL_messages_markDialogUnread req = new TLRPC.TL_messages_markDialogUnread();",
        "MessagesController.markDialogAsUnread suppress server RPC under Ghost Mode (CG74)",
        marker="// colgram-cg74-ghost-mark-unread",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    return changed


def _patch_messages_storage(msg_dir: str, eol_patch_fn) -> int:
    path = os.path.join(msg_dir, "MessagesStorage.java")
    changed = 0

    # 1. Helper colgramClearClampedUnread()
    if _patch_once(
        path,
        [
            "    private void colgramInvalidateClampedUnread(long uid) {\n"
            "        if (colgramClampedUnreadLru.isEmpty()) return;\n"
            "        java.util.ArrayList<String> keys = colgramClampedUnreadKeysByUid.remove(uid);\n"
            "        if (keys != null) {\n"
            "            for (int i = 0; i < keys.size(); i++) {\n"
            "                colgramClampedUnreadLru.remove(keys.get(i));\n"
            "            }\n"
            "        }\n"
            "    }",
        ],
        "    private void colgramInvalidateClampedUnread(long uid) {\n"
        "        if (colgramClampedUnreadLru.isEmpty()) return;\n"
        "        java.util.ArrayList<String> keys = colgramClampedUnreadKeysByUid.remove(uid);\n"
        "        if (keys != null) {\n"
        "            for (int i = 0; i < keys.size(); i++) {\n"
        "                colgramClampedUnreadLru.remove(keys.get(i));\n"
        "            }\n"
        "        }\n"
        "    }\n\n"
        "    private void colgramClearClampedUnread() { // colgram-cg74-clear-lru-helper\n"
        "        colgramClampedUnreadLru.clear();\n"
        "        colgramClampedUnreadKeysByUid.clear();\n"
        "    }",
        "MessagesStorage add colgramClearClampedUnread helper (CG74)",
        marker="// colgram-cg74-clear-lru-helper",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 2. Invalidate LRU in deleteDialog, resetDialogs, and both markMessagesAsDeletedInternal overloads
    if _patch_once(
        path,
        [
            "                // colgram-cg28-allow-manual-clear: never block user-initiated deleteDialog(did, 1)\n"
            "                if (messagesOnly == 0 || messagesOnly == 1) {\n"
            "                    org.colgram.core.ColgramHookHandler.unmarkDialogDeleted(currentAccount, did);\n"
            "                }",
        ],
        "                // colgram-cg28-allow-manual-clear: never block user-initiated deleteDialog(did, 1)\n"
        "                colgramInvalidateClampedUnread(did); // colgram-cg74-lru-inv-del-dlg\n"
        "                if (messagesOnly == 0 || messagesOnly == 1) {\n"
        "                    org.colgram.core.ColgramHookHandler.unmarkDialogDeleted(currentAccount, did);\n"
        "                }",
        "MessagesStorage.deleteDialog invalidate clampedUnread LRU (CG74)",
        marker="// colgram-cg74-lru-inv-del-dlg",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                database.beginTransaction();\n"
            "                database.executeFast(\"DELETE FROM chat_pinned_count WHERE uid IN \" + ids).stepThis().dispose();",
        ],
        "                database.beginTransaction();\n"
        "                colgramClearClampedUnread(); // colgram-cg74-lru-inv-reset-dlgs\n"
        "                database.executeFast(\"DELETE FROM chat_pinned_count WHERE uid IN \" + ids).stepThis().dispose();",
        "MessagesStorage.resetDialogs clear clampedUnread LRU (CG74)",
        marker="// colgram-cg74-lru-inv-reset-dlgs",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "    private ArrayList<Long> markMessagesAsDeletedInternal(long dialogId, ArrayList<Integer> messages, boolean deleteFiles, int mode, int threadMessageId) {\n"
            "        SQLiteCursor cursor = null;\n"
            "        SQLitePreparedStatement state = null;\n"
            "        try {",
        ],
        "    private ArrayList<Long> markMessagesAsDeletedInternal(long dialogId, ArrayList<Integer> messages, boolean deleteFiles, int mode, int threadMessageId) {\n"
        "        SQLiteCursor cursor = null;\n"
        "        SQLitePreparedStatement state = null;\n"
        "        try {\n"
        "            colgramInvalidateClampedUnread(dialogId); // colgram-cg74-lru-inv-del-msgs",
        "MessagesStorage.markMessagesAsDeletedInternal(5-arg) invalidate clampedUnread LRU (CG74)",
        marker="// colgram-cg74-lru-inv-del-msgs",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "    private ArrayList<Long> markMessagesAsDeletedInternal(long channelId, int mid, boolean deleteFiles) {\n"
            "        SQLiteCursor cursor = null;\n"
            "        SQLitePreparedStatement state = null;\n"
            "        try {",
        ],
        "    private ArrayList<Long> markMessagesAsDeletedInternal(long channelId, int mid, boolean deleteFiles) {\n"
        "        SQLiteCursor cursor = null;\n"
        "        SQLitePreparedStatement state = null;\n"
        "        try {\n"
        "            colgramInvalidateClampedUnread(-channelId); // colgram-cg74-lru-inv-del-ch",
        "MessagesStorage.markMessagesAsDeletedInternal(3-arg) invalidate clampedUnread LRU (CG74)",
        marker="// colgram-cg74-lru-inv-del-ch",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 3. putDialogsInternal(): ghost-only, unread_mark, Math.max(0,...), always clamp <= localMax, reactions & polls
    if _patch_once(
        path,
        [
            "                        } else if (org.colgram.core.ColgramConfig.isGhostReadEnabled()) {\n"
            "                            int colgramServerReadMax = dialog.read_inbox_max_id;\n"
            "                            dialog.read_inbox_max_id = colgramLocalMax;\n"
            "                            if (dialog.top_message <= colgramLocalMax) {\n"
            "                                dialog.unread_count = 0;\n"
            "                            } else if (dialog.unread_count > 0) {",
        ],
        "                        } else if (org.colgram.core.ColgramConfig.isGhostReadEnabled()\n"
        "                                || org.colgram.core.ColgramLocalReadStore.isGhostOnlyDialog(ApplicationLoader.applicationContext, currentAccount, dialog.id)) { // colgram-cg74-put-dialogs-ghost-only\n"
        "                            int colgramServerReadMax = dialog.read_inbox_max_id;\n"
        "                            dialog.read_inbox_max_id = colgramLocalMax;\n"
        "                            if (dialog.top_message > 0 && dialog.top_message <= colgramLocalMax) {\n"
        "                                dialog.unread_count = 0;\n"
        "                                dialog.unread_mark = false;\n"
        "                            } else if (dialog.unread_count > 0) {",
        "MessagesStorage.putDialogsInternal honor ghost-only & clear unread_mark (CG74)",
        marker="// colgram-cg74-put-dialogs-ghost-only",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                                    dialog.unread_count = Math.max(1, dialog.unread_count - colgramLocallyRead);",
        ],
        "                                    dialog.unread_count = Math.max(0, dialog.unread_count - colgramLocallyRead); // colgram-cg74-put-dialogs-zero-floor",
        "MessagesStorage.putDialogsInternal use Math.max(0, ...) floor (CG74)",
        marker="// colgram-cg74-put-dialogs-zero-floor",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                    state_dialogs.requery();\n"
            "                    state_dialogs.bindLong(1, dialog.id);",
        ],
        "                    // colgram-cg74-put-dialogs-reactions-polls\n"
        "                    if (!DialogObject.isEncryptedDialog(dialog.id)) {\n"
        "                        if (org.colgram.core.ColgramLocalReadStore.shouldClampUnreadReactions(\n"
        "                                ApplicationLoader.applicationContext, currentAccount, dialog.id, dialog.top_message, dialog.unread_reactions_count)) {\n"
        "                            dialog.unread_reactions_count = 0;\n"
        "                        }\n"
        "                        if (org.colgram.core.ColgramLocalReadStore.shouldClampUnreadPollVotes(\n"
        "                                ApplicationLoader.applicationContext, currentAccount, dialog.id, dialog.top_message, dialog.unread_poll_votes_count)) {\n"
        "                            dialog.unread_poll_votes_count = 0;\n"
        "                        }\n"
        "                    }\n"
        "                    state_dialogs.requery();\n"
        "                    state_dialogs.bindLong(1, dialog.id);",
        "MessagesStorage.putDialogsInternal clamp unread reactions & poll votes (CG74)",
        marker="// colgram-cg74-put-dialogs-reactions-polls",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 4. updateDialogsWithReadMessagesInternal(): bump messageId whenever colgramLocalWm > messageId
    if _patch_once(
        path,
        [
            "                        // colgram-cg34-clamp-still-unread\n"
            "                        if (stillUnread > 0 && !DialogObject.isEncryptedDialog(key)\n"
            "                                && org.colgram.core.ColgramConfig.isGhostReadEnabled()) {\n"
            "                            int colgramLocalWm = org.colgram.core.ColgramLocalReadStore.getLocalReadMax(ApplicationLoader.applicationContext, currentAccount, key);\n"
            "                            if (colgramLocalWm > messageId) {\n"
            "                                // colgram-cg64-still-unread-lru\n"
            "                                stillUnread = Math.min(stillUnread, colgramQueryUnreadAfterLocalMaxCached(key, colgramLocalWm, messageId));\n"
            "                                messageId = colgramLocalWm;\n"
            "                            }\n"
            "                        }",
        ],
        "                        // colgram-cg34-clamp-still-unread\n"
        "                        // colgram-cg74-bump-local-wm-always\n"
        "                        if (!DialogObject.isEncryptedDialog(key)\n"
        "                                && (org.colgram.core.ColgramConfig.isGhostReadEnabled()\n"
        "                                        || org.colgram.core.ColgramLocalReadStore.isGhostOnlyDialog(ApplicationLoader.applicationContext, currentAccount, key))) {\n"
        "                            int colgramLocalWm = org.colgram.core.ColgramLocalReadStore.getLocalReadMax(ApplicationLoader.applicationContext, currentAccount, key);\n"
        "                            if (colgramLocalWm > messageId) {\n"
        "                                if (stillUnread > 0) {\n"
        "                                    // colgram-cg64-still-unread-lru\n"
        "                                    stillUnread = Math.min(stillUnread, colgramQueryUnreadAfterLocalMaxCached(key, colgramLocalWm, messageId));\n"
        "                                }\n"
        "                                messageId = colgramLocalWm;\n"
        "                            }\n"
        "                        }",
        "MessagesStorage.updateDialogsWithReadMessagesInternal always bump messageId to localWm (CG74)",
        marker="// colgram-cg74-bump-local-wm-always",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 5. processPendingRead(): clamp MAX_VALUE, invalidate LRU, clear unread_push_messages for Secret Chats, clear flags & ~1, updateFiltersReadCounter
    if _patch_once(
        path,
        [
            "                int prevUnreadCount = 0;\n"
            "                cursor = database.queryFinalized(\"SELECT unread_count, inbox_max, last_mid FROM dialogs WHERE did = \" + dialogId);\n"
            "                if (cursor.next()) {\n"
            "                    prevUnreadCount = unreadCount = cursor.intValue(0);\n"
            "                    currentMaxId = cursor.intValue(1);\n"
            "                    last_mid = cursor.longValue(2);\n"
            "                }",
        ],
        "                // colgram-cg74-pending-read-flags\n"
        "                int prevUnreadCount = 0;\n"
        "                int colgramPrevFlags = 0;\n"
        "                cursor = database.queryFinalized(\"SELECT unread_count, inbox_max, last_mid, flags FROM dialogs WHERE did = \" + dialogId);\n"
        "                if (cursor.next()) {\n"
        "                    prevUnreadCount = unreadCount = cursor.intValue(0);\n"
        "                    currentMaxId = cursor.intValue(1);\n"
        "                    last_mid = cursor.longValue(2);\n"
        "                    colgramPrevFlags = cursor.intValue(3);\n"
        "                }",
        "MessagesStorage.processPendingRead select flags (CG74)",
        marker="// colgram-cg74-pending-read-flags",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                if (!DialogObject.isEncryptedDialog(dialogId)) {\n"
            "                    currentMaxId = Math.max(currentMaxId, maxPositiveId);\n\n"
            "                    state = database.executeFast(\"UPDATE messages_v2\" + unreadIndexedBy + \" SET read_state = read_state | 1 WHERE uid = ? AND mid <= ? AND read_state IN(0,2) AND out = 0\");",
        ],
        "                if (!DialogObject.isEncryptedDialog(dialogId)) {\n"
        "                    // colgram-cg74-pending-read-max-clamp\n"
        "                    int colgramEffMaxPos = (maxPositiveId == Integer.MAX_VALUE)\n"
        "                            ? (last_mid > 0 && last_mid <= Integer.MAX_VALUE ? (int) last_mid : currentMaxId)\n"
        "                            : maxPositiveId;\n"
        "                    currentMaxId = Math.max(currentMaxId, colgramEffMaxPos);\n"
        "                    colgramInvalidateClampedUnread(dialogId);\n\n"
        "                    state = database.executeFast(\"UPDATE messages_v2\" + unreadIndexedBy + \" SET read_state = read_state | 1 WHERE uid = ? AND mid <= ? AND read_state IN(0,2) AND out = 0\");",
        "MessagesStorage.processPendingRead clamp MAX_VALUE & invalidate LRU (CG74)",
        marker="// colgram-cg74-pending-read-max-clamp",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                } else {\n"
            "                    currentMaxId = maxNegativeId;\n\n"
            "                    state = database.executeFast(\"UPDATE messages_v2\" + unreadIndexedBy + \" SET read_state = read_state | 1 WHERE uid = ? AND mid >= ? AND read_state IN(0,2) AND out = 0\");\n"
            "                    state.requery();\n"
            "                    state.bindLong(1, dialogId);\n"
            "                    state.bindInteger(2, currentMaxId);\n"
            "                    state.step();\n"
            "                    state.dispose();\n"
            "                    state = null;\n\n"
            "                    if (currentMaxId <= last_mid) {\n"
            "                        unreadCount = 0;\n"
            "                    } else {\n"
            "                        int updatedCount = 0;\n"
            "                        cursor = database.queryFinalized(\"SELECT changes()\");\n"
            "                        if (cursor.next()) {\n"
            "                            updatedCount = cursor.intValue(0) + scheduledCount;\n"
            "                        }\n"
            "                        cursor.dispose();\n"
            "                        unreadCount = Math.max(0, unreadCount - updatedCount);\n"
            "                    }\n"
            "                }",
        ],
        "                } else {\n"
        "                    currentMaxId = maxNegativeId;\n"
        "                    colgramInvalidateClampedUnread(dialogId); // colgram-cg74-pending-read-secret-push\n\n"
        "                    state = database.executeFast(\"UPDATE messages_v2\" + unreadIndexedBy + \" SET read_state = read_state | 1 WHERE uid = ? AND mid >= ? AND read_state IN(0,2) AND out = 0\");\n"
        "                    state.requery();\n"
        "                    state.bindLong(1, dialogId);\n"
        "                    state.bindInteger(2, currentMaxId);\n"
        "                    state.step();\n"
        "                    state.dispose();\n"
        "                    state = null;\n\n"
        "                    if (currentMaxId <= last_mid) {\n"
        "                        unreadCount = 0;\n"
        "                    } else {\n"
        "                        int updatedCount = 0;\n"
        "                        cursor = database.queryFinalized(\"SELECT changes()\");\n"
        "                        if (cursor.next()) {\n"
        "                            updatedCount = cursor.intValue(0) + scheduledCount;\n"
        "                        }\n"
        "                        cursor.dispose();\n"
        "                        unreadCount = Math.max(0, unreadCount - updatedCount);\n"
        "                    }\n\n"
        "                    state = database.executeFast(\"DELETE FROM unread_push_messages WHERE uid = ? AND mid >= ?\");\n"
        "                    state.requery();\n"
        "                    state.bindLong(1, dialogId);\n"
        "                    state.bindInteger(2, currentMaxId);\n"
        "                    state.step();\n"
        "                    state.dispose();\n"
        "                    state = null;\n"
        "                }",
        "MessagesStorage.processPendingRead clear secret unread_push_messages & invalidate LRU (CG74)",
        marker="// colgram-cg74-pending-read-secret-push",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                state = database.executeFast(\"UPDATE dialogs SET unread_count = ?, inbox_max = ? WHERE did = ?\");\n"
            "                state.requery();\n"
            "                state.bindInteger(1, unreadCount);\n"
            "                state.bindInteger(2, currentMaxId);\n"
            "                state.bindLong(3, dialogId);\n"
            "                state.step();\n"
            "                state.dispose();\n"
            "                state = null;\n\n"
            "                database.commitTransaction();\n\n"
            "                if (isForum(dialogId, FORUM_TYPE_DIRECT | FORUM_TYPE_CHAT_TABS | FORUM_TYPE_BOT)) {\n"
            "                    updateTopicsWithReadFromAllInternal(dialogId, oldMaxId, currentMaxId);\n"
            "                }\n\n"
            "                //TODO topics maybe read all topics when all messages read\n"
            "                if (prevUnreadCount != 0 && unreadCount == 0 && !isForum(dialogId, FORUM_TYPE_CHAT | FORUM_TYPE_BOT | FORUM_TYPE_DIRECT)) {",
        ],
        "                // colgram-cg74-pending-read-clear-mark\n"
        "                state = database.executeFast(\"UPDATE dialogs SET unread_count = ?, inbox_max = ?, flags = flags & ~1 WHERE did = ?\");\n"
        "                state.requery();\n"
        "                state.bindInteger(1, unreadCount);\n"
        "                state.bindInteger(2, currentMaxId);\n"
        "                state.bindLong(3, dialogId);\n"
        "                state.step();\n"
        "                state.dispose();\n"
        "                state = null;\n\n"
        "                database.commitTransaction();\n\n"
        "                if (isForum(dialogId, FORUM_TYPE_DIRECT | FORUM_TYPE_CHAT_TABS | FORUM_TYPE_BOT)) {\n"
        "                    updateTopicsWithReadFromAllInternal(dialogId, oldMaxId, currentMaxId);\n"
        "                }\n\n"
        "                //TODO topics maybe read all topics when all messages read\n"
        "                boolean colgramWasUnreadMark = (colgramPrevFlags & 1) != 0;\n"
        "                if ((prevUnreadCount != 0 || colgramWasUnreadMark) && unreadCount == 0 && !isForum(dialogId, FORUM_TYPE_CHAT | FORUM_TYPE_BOT | FORUM_TYPE_DIRECT)) {",
        "MessagesStorage.processPendingRead clear flags & ~1 and update filter counters (CG74)",
        marker="// colgram-cg74-pending-read-clear-mark",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 6. loadUnreadMessages(): skip locally read messages in both messages_v2 & unread_push_messages loops
    if _patch_once(
        path,
        [
            "                            message.id = cursor.intValue(3);\n"
            "                            message.date = cursor.intValue(4);\n"
            "                            message.dialog_id = cursor.longValue(5);\n"
            "                            messages.add(message);",
        ],
        "                            message.id = cursor.intValue(3);\n"
        "                            message.date = cursor.intValue(4);\n"
        "                            message.dialog_id = cursor.longValue(5);\n"
        "                            // colgram-cg74-load-unread-skip-local\n"
        "                            if (!DialogObject.isEncryptedDialog(message.dialog_id) && message.id > 0) {\n"
        "                                int colgramWm = org.colgram.core.ColgramLocalReadStore.getLocalReadMax(ApplicationLoader.applicationContext, currentAccount, message.dialog_id);\n"
        "                                if (colgramWm > 0 && message.id <= colgramWm\n"
        "                                        && (org.colgram.core.ColgramConfig.isGhostReadEnabled()\n"
        "                                                || org.colgram.core.ColgramLocalReadStore.isGhostOnlyDialog(ApplicationLoader.applicationContext, currentAccount, message.dialog_id))) {\n"
        "                                    continue;\n"
        "                                }\n"
        "                            }\n"
        "                            messages.add(message);",
        "MessagesStorage.loadUnreadMessages skip locally-read messages_v2 rows (CG74)",
        marker="// colgram-cg74-load-unread-skip-local",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                            message.id = cursor.intValue(1);\n"
            "                            message.date = cursor.intValue(2);\n"
            "                            message.dialog_id = cursor.longValue(3);\n"
            "                            message.random_id = cursor.longValue(4);",
        ],
        "                            message.id = cursor.intValue(1);\n"
        "                            message.date = cursor.intValue(2);\n"
        "                            message.dialog_id = cursor.longValue(3);\n"
        "                            message.random_id = cursor.longValue(4);\n"
        "                            // colgram-cg74-load-unread-skip-push\n"
        "                            if (!DialogObject.isEncryptedDialog(message.dialog_id) && message.id > 0) {\n"
        "                                int colgramWm = org.colgram.core.ColgramLocalReadStore.getLocalReadMax(ApplicationLoader.applicationContext, currentAccount, message.dialog_id);\n"
        "                                if (colgramWm > 0 && message.id <= colgramWm\n"
        "                                        && (org.colgram.core.ColgramConfig.isGhostReadEnabled()\n"
        "                                                || org.colgram.core.ColgramLocalReadStore.isGhostOnlyDialog(ApplicationLoader.applicationContext, currentAccount, message.dialog_id))) {\n"
        "                                    continue;\n"
        "                                }\n"
        "                            }",
        "MessagesStorage.loadUnreadMessages skip locally-read unread_push_messages rows (CG74)",
        marker="// colgram-cg74-load-unread-skip-push",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    return changed


def _patch_topics_controller(msg_dir: str, eol_patch_fn) -> int:
    path = os.path.join(msg_dir, "TopicsController.java")
    changed = 0

    if _patch_once(
        path,
        [
            "    public void processTopics(long chatId, ArrayList<TLRPC.TL_forumTopic> newTopics, LongSparseArray<TLRPC.Message> messagesMap, boolean fromCache, int loadType, int totalCount) {",
        ],
        "    // colgram-cg74-clamp-topic-read\n"
        "    private void colgramClampTopicLocalRead(long chatId, TLRPC.TL_forumTopic topic) {\n"
        "        if (topic == null) {\n"
        "            return;\n"
        "        }\n"
        "        long dialogId = chatId > 0 ? -chatId : chatId;\n"
        "        int localTopicMax = org.colgram.core.ColgramLocalReadStore.getLocalTopicReadMax(\n"
        "                ApplicationLoader.applicationContext, currentAccount, dialogId, topic.id);\n"
        "        if (localTopicMax <= 0) {\n"
        "            return;\n"
        "        }\n"
        "        if (topic.read_inbox_max_id >= localTopicMax) {\n"
        "            org.colgram.core.ColgramLocalReadStore.clearTopicIfCaughtUp(\n"
        "                    ApplicationLoader.applicationContext, currentAccount, dialogId, topic.id, topic.read_inbox_max_id);\n"
        "            return;\n"
        "        }\n"
        "        if (org.colgram.core.ColgramConfig.isGhostReadEnabled() || localTopicMax > 0) {\n"
        "            topic.read_inbox_max_id = localTopicMax;\n"
        "            if (topic.top_message > 0 && topic.top_message <= localTopicMax) {\n"
        "                topic.unread_count = 0;\n"
        "            } else if (topic.top_message > localTopicMax) {\n"
        "                topic.unread_count = Math.min(topic.unread_count, Math.max(0, topic.top_message - localTopicMax));\n"
        "            }\n"
        "        }\n"
        "    }\n\n"
        "    public void processTopics(long chatId, ArrayList<TLRPC.TL_forumTopic> newTopics, LongSparseArray<TLRPC.Message> messagesMap, boolean fromCache, int loadType, int totalCount) {",
        "TopicsController add colgramClampTopicLocalRead helper (CG74)",
        marker="// colgram-cg74-clamp-topic-read",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                if (newTopic instanceof TLRPC.TL_forumTopicDeleted) {\n"
            "                    if (deletedTopics == null) {\n"
            "                        deletedTopics = new ArrayList<>();\n"
            "                    }\n"
            "                    deletedTopics.add((long) newTopic.id);\n"
            "                    continue;\n"
            "                }\n"
            "                if (!topicsMap.containsKey(newTopic.id)) {",
        ],
        "                if (newTopic instanceof TLRPC.TL_forumTopicDeleted) {\n"
        "                    if (deletedTopics == null) {\n"
        "                        deletedTopics = new ArrayList<>();\n"
        "                    }\n"
        "                    deletedTopics.add((long) newTopic.id);\n"
        "                    continue;\n"
        "                }\n"
        "                colgramClampTopicLocalRead(chatId, newTopic); // colgram-cg74-process-topics-clamp\n"
        "                if (!topicsMap.containsKey(newTopic.id)) {",
        "TopicsController.processTopics clamp newTopic (CG74)",
        marker="// colgram-cg74-process-topics-clamp",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "    public void saveTopics(long chatId) {\n"
            "        ArrayList<TLRPC.TL_forumTopic> list = topicsByChatId.get(chatId);\n"
            "        if (list != null) {\n"
            "            getMessagesStorage().saveTopics(-chatId, topicsByChatId.get(chatId), true, true, getConnectionsManager().getCurrentTime());",
        ],
        "    public void saveTopics(long chatId) {\n"
        "        ArrayList<TLRPC.TL_forumTopic> list = topicsByChatId.get(chatId);\n"
        "        if (list != null) {\n"
        "            // colgram-cg74-save-topics-clamp\n"
        "            for (int ti = 0; ti < list.size(); ti++) {\n"
        "                colgramClampTopicLocalRead(chatId, list.get(ti));\n"
        "            }\n"
        "            getMessagesStorage().saveTopics(-chatId, list, true, true, getConnectionsManager().getCurrentTime());",
        "TopicsController.saveTopics clamp topics before persistence (CG74)",
        marker="// colgram-cg74-save-topics-clamp",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                        if (update.onlyCounters) {\n"
            "                            if (update.unreadCount >= 0) {\n"
            "                                topic.unread_count = update.unreadCount;\n"
            "                            }\n"
            "                            if (update.unreadMentions >= 0) {\n"
            "                                topic.unread_mentions_count = update.unreadMentions;\n"
            "                            }\n"
            "                        } else {\n"
            "                            topicsByTopMsgId.remove(messageHash(topic.top_message, -update.dialogId));\n"
            "                            topic.topMessage = update.topMessage;\n"
            "                            topic.groupedMessages = update.groupedMessages;\n"
            "                            topic.top_message = update.topMessageId;\n"
            "                            topic.unread_count = update.unreadCount;\n"
            "                            topic.unread_mentions_count = update.unreadMentions;\n"
            "                            topicsByTopMsgId.put(messageHash(topic.top_message, -update.dialogId), topic);\n"
            "                        }",
        ],
        "                        if (update.onlyCounters) {\n"
        "                            if (update.unreadCount >= 0) {\n"
        "                                topic.unread_count = update.unreadCount;\n"
        "                            }\n"
        "                            if (update.unreadMentions >= 0) {\n"
        "                                topic.unread_mentions_count = update.unreadMentions;\n"
        "                            }\n"
        "                        } else {\n"
        "                            topicsByTopMsgId.remove(messageHash(topic.top_message, -update.dialogId));\n"
        "                            topic.topMessage = update.topMessage;\n"
        "                            topic.groupedMessages = update.groupedMessages;\n"
        "                            topic.top_message = update.topMessageId;\n"
        "                            topic.unread_count = update.unreadCount;\n"
        "                            topic.unread_mentions_count = update.unreadMentions;\n"
        "                            topicsByTopMsgId.put(messageHash(topic.top_message, -update.dialogId), topic);\n"
        "                        }\n"
        "                        colgramClampTopicLocalRead(-update.dialogId, topic); // colgram-cg74-update-topic-clamp",
        "TopicsController clamp live topic counter updates (CG74)",
        marker="// colgram-cg74-update-topic-clamp",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    return changed


def _patch_notifications_controller(msg_dir: str, eol_patch_fn) -> int:
    path = os.path.join(msg_dir, "NotificationsController.java")
    changed = 0

    if _patch_once(
        path,
        [
            "                    if (BuildVars.LOGS_ENABLED) {\n"
            "                        FileLog.d(\"colgram: notification suppressed for dialog \" + messageObject.getDialogId() + \" sender \" + messageObject.getFromChatId());\n"
            "                    }\n"
            "                    continue;\n"
            "                }",
        ],
        "                    if (BuildVars.LOGS_ENABLED) {\n"
        "                        FileLog.d(\"colgram: notification suppressed for dialog \" + messageObject.getDialogId() + \" sender \" + messageObject.getFromChatId());\n"
        "                    }\n"
        "                    continue;\n"
        "                }\n"
        "                // colgram-cg74-notif-skip-local-new\n"
        "                if (messageObject != null && messageObject.messageOwner != null && !messageObject.isStoryPush && !DialogObject.isEncryptedDialog(messageObject.getDialogId()) && messageObject.getId() > 0) {\n"
        "                    long colgramNotifDid = messageObject.getDialogId();\n"
        "                    int colgramNotifWm = org.colgram.core.ColgramLocalReadStore.getLocalReadMax(ApplicationLoader.applicationContext, currentAccount, colgramNotifDid);\n"
        "                    if (colgramNotifWm > 0 && messageObject.getId() <= colgramNotifWm\n"
        "                            && (org.colgram.core.ColgramConfig.isGhostReadEnabled()\n"
        "                                    || org.colgram.core.ColgramLocalReadStore.isGhostOnlyDialog(ApplicationLoader.applicationContext, currentAccount, colgramNotifDid))) {\n"
        "                        continue;\n"
        "                    }\n"
        "                }",
        "NotificationsController.processNewMessages skip locally-read messages (CG74)",
        marker="// colgram-cg74-notif-skip-local-new",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                    // COLGRAM_CG65_ANTIPING_SILENCE_ARG_UNREAD1 = 1\n"
            "                    if (org.colgram.core.ColgramHookHandler.shouldSilenceNotificationsFrom(currentAccount, messageObject.getFromChatId())\n"
            "                            || ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject)) {\n"
            "                        continue;\n"
            "                    }",
        ],
        "                    // COLGRAM_CG65_ANTIPING_SILENCE_ARG_UNREAD1 = 1\n"
        "                    if (org.colgram.core.ColgramHookHandler.shouldSilenceNotificationsFrom(currentAccount, messageObject.getFromChatId())\n"
        "                            || ColgramNativeColemailerBridge.shouldSuppressNotification(currentAccount, messageObject)) {\n"
        "                        continue;\n"
        "                    }\n"
        "                    // colgram-cg74-notif-skip-local-unread\n"
        "                    if (!DialogObject.isEncryptedDialog(messageObject.getDialogId()) && message.id > 0) {\n"
        "                        long colgramNotifDid = messageObject.getDialogId();\n"
        "                        int colgramNotifWm = org.colgram.core.ColgramLocalReadStore.getLocalReadMax(ApplicationLoader.applicationContext, currentAccount, colgramNotifDid);\n"
        "                        if (colgramNotifWm > 0 && message.id <= colgramNotifWm\n"
        "                                && (org.colgram.core.ColgramConfig.isGhostReadEnabled()\n"
        "                                        || org.colgram.core.ColgramLocalReadStore.isGhostOnlyDialog(ApplicationLoader.applicationContext, currentAccount, colgramNotifDid))) {\n"
        "                            continue;\n"
        "                        }\n"
        "                    }",
        "NotificationsController.processLoadedUnreadMessages skip locally-read messages (CG74)",
        marker="// colgram-cg74-notif-skip-local-unread",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    return changed


def _patch_stories(java_dir: str, eol_patch_fn) -> int:
    sc_path = os.path.join(java_dir, "org", "telegram", "ui", "Stories", "StoriesController.java")
    ss_path = os.path.join(java_dir, "org", "telegram", "ui", "Stories", "StoriesStorage.java")
    changed = 0

    if _patch_once(
        sc_path,
        [
            "            if (!org.colgram.core.ColgramHookHandler.shouldUseStealthStories()) {\n"
            "                TL_stories.TL_stories_readStories req = new TL_stories.TL_stories_readStories();\n"
            "                req.peer = MessagesController.getInstance(currentAccount).getInputPeer(dialogId);\n"
            "                req.max_id = storyItem.id;\n"
            "                ConnectionsManager.getInstance(currentAccount).sendRequest(req, null);\n"
            "            }",
        ],
        "            // colgram-cg74-stealth-story-record\n"
        "            if (org.colgram.core.ColgramHookHandler.shouldUseStealthStories()\n"
        "                    || org.colgram.core.ColgramConfig.isGhostReadEnabled()) {\n"
        "                org.colgram.core.ColgramLocalReadStore.recordLocalStoryRead(ApplicationLoader.applicationContext, currentAccount, dialogId, newReadId);\n"
        "            } else {\n"
        "                TL_stories.TL_stories_readStories req = new TL_stories.TL_stories_readStories();\n"
        "                req.peer = MessagesController.getInstance(currentAccount).getInputPeer(dialogId);\n"
        "                req.max_id = storyItem.id;\n"
        "                ConnectionsManager.getInstance(currentAccount).sendRequest(req, null);\n"
        "            }",
        "StoriesController.markStoryAsRead record local story read under stealth/ghost (CG74)",
        marker="// colgram-cg74-stealth-story-record",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        sc_path,
        [
            "    public int getMaxStoriesReadId(long dialogId) {\n"
            "        TL_stories.PeerStories peerStories = getStories(dialogId);\n"
            "        if (peerStories == null) {\n"
            "            peerStories = getStoriesFromFullPeer(dialogId);\n"
            "        }\n"
            "        if (peerStories != null) {\n"
            "            return Math.max(peerStories.max_read_id, dialogIdToMaxReadId.get(dialogId, 0));\n"
            "        }\n"
            "        return dialogIdToMaxReadId.get(dialogId, 0);\n"
            "    }",
        ],
        "    public int getMaxStoriesReadId(long dialogId) {\n"
        "        // colgram-cg74-story-max-read-clamp\n"
        "        int localStoryMax = org.colgram.core.ColgramLocalReadStore.getLocalStoryReadMax(ApplicationLoader.applicationContext, currentAccount, dialogId);\n"
        "        TL_stories.PeerStories peerStories = getStories(dialogId);\n"
        "        if (peerStories == null) {\n"
        "            peerStories = getStoriesFromFullPeer(dialogId);\n"
        "        }\n"
        "        if (peerStories != null) {\n"
        "            return Math.max(localStoryMax, Math.max(peerStories.max_read_id, dialogIdToMaxReadId.get(dialogId, 0)));\n"
        "        }\n"
        "        return Math.max(localStoryMax, dialogIdToMaxReadId.get(dialogId, 0));\n"
        "    }",
        "StoriesController.getMaxStoriesReadId clamp with local story watermark (CG74)",
        marker="// colgram-cg74-story-max-read-clamp",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        sc_path,
        [
            "    private void putToAllStories(long dialogId, TL_stories.PeerStories stories) {\n"
            "        TL_stories.PeerStories old = allStoriesMap.get(dialogId);",
        ],
        "    private void putToAllStories(long dialogId, TL_stories.PeerStories stories) {\n"
        "        // colgram-cg74-story-put-clamp\n"
        "        if (stories != null) {\n"
        "            int localStoryMax = org.colgram.core.ColgramLocalReadStore.getLocalStoryReadMax(ApplicationLoader.applicationContext, currentAccount, dialogId);\n"
        "            if (localStoryMax > 0) {\n"
        "                if (stories.max_read_id >= localStoryMax) {\n"
        "                    org.colgram.core.ColgramLocalReadStore.clearStoryIfCaughtUp(ApplicationLoader.applicationContext, currentAccount, dialogId, stories.max_read_id);\n"
        "                } else {\n"
        "                    stories.max_read_id = localStoryMax;\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        TL_stories.PeerStories old = allStoriesMap.get(dialogId);",
        "StoriesController.putToAllStories clamp max_read_id with local watermark (CG74)",
        marker="// colgram-cg74-story-put-clamp",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        ss_path,
        [
            "                state.dispose();\n"
            "                database.executeFast(String.format(Locale.US, \"REPLACE INTO stories_counter VALUES(%d, %d, %d)\", dialogId, 0, userStories.max_read_id)).stepThis().dispose();",
        ],
        "                state.dispose();\n"
        "                // colgram-cg74-stories-storage-clamp\n"
        "                int colgramLocalStoryMax = org.colgram.core.ColgramLocalReadStore.getLocalStoryReadMax(\n"
        "                        org.telegram.messenger.ApplicationLoader.applicationContext, currentAccount, dialogId);\n"
        "                if (colgramLocalStoryMax > 0) {\n"
        "                    if (userStories.max_read_id >= colgramLocalStoryMax) {\n"
        "                        org.colgram.core.ColgramLocalReadStore.clearStoryIfCaughtUp(\n"
        "                                org.telegram.messenger.ApplicationLoader.applicationContext, currentAccount, dialogId, userStories.max_read_id);\n"
        "                    } else {\n"
        "                        userStories.max_read_id = colgramLocalStoryMax;\n"
        "                    }\n"
        "                }\n"
        "                database.executeFast(String.format(Locale.US, \"REPLACE INTO stories_counter VALUES(%d, %d, %d)\", dialogId, 0, userStories.max_read_id)).stepThis().dispose();",
        "StoriesStorage.putStoriesInternal clamp max_read_id with local watermark (CG74)",
        marker="// colgram-cg74-stories-storage-clamp",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    return changed


def _patch_firewall_and_telemetry(java_dir: str, eol_patch_fn) -> int:
    cm_path = os.path.join(java_dir, "org", "telegram", "tgnet", "ConnectionsManager.java")
    fr_path = os.path.join(java_dir, "org", "telegram", "messenger", "FeedReports.java")
    lc_path = os.path.join(java_dir, "org", "telegram", "messenger", "LocationController.java")
    changed = 0

    if _patch_once(
        cm_path,
        [
            "        if (object instanceof TLRPC.TL_messages_reportReadMetrics\n"
            "                && (org.colgram.core.ColgramConfig.isGhostReadEnabled()\n"
            "                        || org.colgram.core.ColgramConfig.isGhostOnlineEnabled()\n"
            "                        || org.colgram.core.ColgramConfig.isMaxAnonymityEnabled())) {\n"
            "            return true;\n"
            "        }",
        ],
        "        // colgram-cg74-fw-feed-events-unread\n"
        "        if ((object instanceof TLRPC.TL_messages_reportReadMetrics\n"
        "                || object instanceof TLRPC.TL_messages_reportFeedEvents)\n"
        "                && (org.colgram.core.ColgramConfig.isGhostReadEnabled()\n"
        "                        || org.colgram.core.ColgramConfig.isGhostOnlineEnabled()\n"
        "                        || org.colgram.core.ColgramConfig.isMaxAnonymityEnabled())) {\n"
        "            return true;\n"
        "        }\n"
        "        if (object instanceof TLRPC.TL_messages_markDialogUnread\n"
        "                && (org.colgram.core.ColgramConfig.isGhostReadEnabled()\n"
        "                        || org.colgram.core.ColgramConfig.isGhostOnlineEnabled())\n"
        "                && !org.colgram.core.ColgramGhostMode.isAllowingSpamMentionClear()) {\n"
        "            return true;\n"
        "        }",
        "ConnectionsManager firewall drop reportFeedEvents & markDialogUnread (CG74)",
        marker="// colgram-cg74-fw-feed-events-unread",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        fr_path,
        [
            "    public static void event(int account, FeedTelemetry.Event event) {\n"
            "        enqueue(owner(account), event);\n"
            "    }",
        ],
        "    public static void event(int account, FeedTelemetry.Event event) {\n"
        "        // colgram-cg74-feed-reports-event-ghost\n"
        "        if (org.colgram.core.ColgramConfig.isGhostReadEnabled()\n"
        "                || org.colgram.core.ColgramConfig.isGhostOnlineEnabled()\n"
        "                || org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {\n"
        "            return;\n"
        "        }\n"
        "        enqueue(owner(account), event);\n"
        "    }",
        "FeedReports.event short-circuit under Ghost/MaxAnonymity (CG74)",
        marker="// colgram-cg74-feed-reports-event-ghost",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        fr_path,
        [
            "    public static void resume(int account) {\n"
            "        String owner = owner(account);\n"
            "        if (owner != null) queue.postRunnable(() -> outbox(owner).resume());\n"
            "    }",
        ],
        "    public static void resume(int account) {\n"
        "        // colgram-cg74-feed-reports-resume-ghost\n"
        "        if (org.colgram.core.ColgramConfig.isGhostReadEnabled()\n"
        "                || org.colgram.core.ColgramConfig.isGhostOnlineEnabled()\n"
        "                || org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {\n"
        "            return;\n"
        "        }\n"
        "        String owner = owner(account);\n"
        "        if (owner != null) queue.postRunnable(() -> outbox(owner).resume());\n"
        "    }",
        "FeedReports.resume short-circuit under Ghost/MaxAnonymity (CG74)",
        marker="// colgram-cg74-feed-reports-resume-ghost",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        lc_path,
        [
            "    public void markLiveLoactionsAsRead(long dialogId) {\n"
            "        if (DialogObject.isEncryptedDialog(dialogId)) {\n"
            "            return;\n"
            "        }",
        ],
        "    public void markLiveLoactionsAsRead(long dialogId) {\n"
        "        if (DialogObject.isEncryptedDialog(dialogId)) {\n"
        "            return;\n"
        "        }\n"
        "        // colgram-cg74-ghost-live-location\n"
        "        if (org.colgram.core.ColgramHookHandler.shouldPreventReadReceipt(dialogId)) {\n"
        "            return;\n"
        "        }",
        "LocationController.markLiveLoactionsAsRead guard under Ghost Mode (CG74)",
        marker="// colgram-cg74-ghost-live-location",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    return changed


def apply(target_repo: str, eol_patch_fn=None) -> int:
    """Apply all CG74 Ghost Mode Local Read & Privacy Leak patches idempotently."""
    java_dir = os.path.join(target_repo, "TMessagesProj", "src", "main", "java")
    msg_dir = os.path.join(java_dir, "org", "telegram", "messenger")
    changed = 0
    changed += _patch_messages_controller(msg_dir, eol_patch_fn)
    changed += _patch_messages_storage(msg_dir, eol_patch_fn)
    changed += _patch_topics_controller(msg_dir, eol_patch_fn)
    changed += _patch_notifications_controller(msg_dir, eol_patch_fn)
    changed += _patch_stories(java_dir, eol_patch_fn)
    changed += _patch_firewall_and_telemetry(java_dir, eol_patch_fn)
    return changed
