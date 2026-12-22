# -*- coding: utf-8 -*-
"""CG36 Track 4 — Eliminate False «Здесь ничего нет» on New Chats, Channels & News Jumps.

Modular, 2-pass idempotent patch script exporting `apply(repo_path, eol_patch_fn=None)`:

Root Causes Fixed:
1. MessagesController.java — 60-Second Empty-Chat Cooldown Trap:
   - `processLoadedMessages` stamped `lastServerQueryTime.put(dialogId, now)` BEFORE
     `loadMessagesInternal(..., fromCache=false)` even returned from the server.
   - Any transient proxy/bypass drop, RPC error, or quick Back-navigation cancellation
     left `lastServerQueryTime` stamped for 60s, causing re-entry within 60s to evaluate
     `reload = false` and immediately display «Здесь ничего нет» without sending
     `TL_messages_getHistory`.
   - Fix:
     a) Do NOT pre-stamp `lastServerQueryTime` / `lastSavedServerQueryTime` before
        the network response arrives; stamp only inside `!isCache` when the server
        confirms 0 messages (`messagesRes.messages.isEmpty()`).
     b) Bind `TL_messages_getPeerDialogs` to `classGuid` and clear cooldown on
        `getPeerDialogs` / `getHistory` / `getSavedHistory` errors.
     c) Expose `colgramClearServerQueryCooldown(long dialogId)` and clear stale
        cooldowns on `didUpdateConnectionState` -> `ConnectionStateConnected`.
2. ChatActivity.java — Permanent `endReached=true` & «Здесь ничего нет» Latch on Transient Errors:
   - `loadingMessagesFailed` unconditionally latched `endReached[0] = endReached[1] = true`
     and called `createEmptyView(false); chatListView.setEmptyView(emptyViewContainer);`
     even on transient proxy/network drops, while `didUpdateConnectionState` was an
     empty no-op that never retried.
   - The 9-second `firstLoadMessages()` timeout hid skeletons and rendered
     `emptyViewContainer` («Здесь ничего нет») even while offline or still connecting.
   - Jumping from News to a deleted/gapped `message_id` (`LOAD_AROUND_MESSAGE`) with 0
     returned messages left the channel empty instead of falling back to latest posts.
   - Fix:
     a) On transient `loadingMessagesFailed` when `messages.isEmpty()`, keep loading
        progress visible, do NOT latch `endReached = true` or «Здесь ничего нет»,
        arm `colgramRetryHistoryOnConnect = true`, and schedule bounded backoff retry
        (or instant retry on `ConnectionStateConnected`).
     b) Upgrade `didUpdateConnectionState` to automatically trigger
        `colgramScheduleEmptyChatHistoryReload(true)` when transitioning to
        `ConnectionStateConnected` with an empty uncached chat.
     c) Prevent the 9s `firstLoadMessages()` timer from displaying «Здесь ничего нет»
        while offline/connecting (still calls `resumeDelayedFragmentAnimation()` so
        fragment transitions never stall).
     d) Guard `messagesDidLoad` empty-cache delivery while offline and auto-fallback
        from an empty `LOAD_AROUND_MESSAGE` jump to latest channel history (`load_type=2`).
     e) Cancel pending retry runnables cleanly in `onFragmentDestroy()`.
"""
from __future__ import annotations

import os


def _read_norm(path: str) -> tuple[str, str]:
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


def _patch_eol_variants(
    path: str,
    anchors: list[str],
    replacement: str,
    label: str,
    eol_patch_fn=None,
    marker: str = "",
) -> bool:
    """Apply an EOL-preserving, 2-pass idempotent replacement matching any known anchor variant."""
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
    if eol_patch_fn is not None:
        return bool(eol_patch_fn(path, anchors[-1].replace("\r\n", "\n"), new_norm, label))
    raise RuntimeError(f"cg36_chatload_patches: anchor missing for {label} in {path}")


def _patch_messages_controller(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "messenger",
        "MessagesController.java",
    )
    if not os.path.isfile(path):
        return False

    changed = False

    # 1. Expose thread-safe server-query cooldown clearer on MessagesController (dialogId + threadMessageId for Saved Messages)
    changed |= _patch_eol_variants(
        path,
        [
            "    // colgram-cg36-clear-query-cooldown\n"
            "    public void colgramClearServerQueryCooldown(long dialogId) {\n"
            "        Utilities.stageQueue.postRunnable(() -> {\n"
            "            lastServerQueryTime.remove(dialogId);\n"
            "            lastSavedServerQueryTime.remove(dialogId);\n"
            "        });\n"
            "    }",
            "    private LongSparseArray<Long> lastSavedServerQueryTime = new LongSparseArray<>();\n"
            "    private LongSparseArray<Long> lastServerQueryTime = new LongSparseArray<>();",
        ],
        (
            "    // colgram-cg36-clear-query-cooldown\n"
            "    // colgram-cg41-clear-saved-cooldown-thread\n"
            "    public void colgramClearServerQueryCooldown(long dialogId) {\n"
            "        colgramClearServerQueryCooldown(dialogId, 0L);\n"
            "    }\n\n"
            "    public void colgramClearServerQueryCooldown(long dialogId, long threadMessageId) {\n"
            "        Utilities.stageQueue.postRunnable(() -> {\n"
            "            lastServerQueryTime.remove(dialogId);\n"
            "            lastSavedServerQueryTime.remove(dialogId);\n"
            "            if (threadMessageId != 0L) {\n"
            "                lastSavedServerQueryTime.remove(threadMessageId);\n"
            "            }\n"
            "        });\n"
            "    }"
        ) if "// colgram-cg36-clear-query-cooldown" in _read_norm(path)[0] else (
            "    private LongSparseArray<Long> lastSavedServerQueryTime = new LongSparseArray<>();\n"
            "    private LongSparseArray<Long> lastServerQueryTime = new LongSparseArray<>();\n\n"
            "    // colgram-cg36-clear-query-cooldown\n"
            "    // colgram-cg41-clear-saved-cooldown-thread\n"
            "    public void colgramClearServerQueryCooldown(long dialogId) {\n"
            "        colgramClearServerQueryCooldown(dialogId, 0L);\n"
            "    }\n\n"
            "    public void colgramClearServerQueryCooldown(long dialogId, long threadMessageId) {\n"
            "        Utilities.stageQueue.postRunnable(() -> {\n"
            "            lastServerQueryTime.remove(dialogId);\n"
            "            lastSavedServerQueryTime.remove(dialogId);\n"
            "            if (threadMessageId != 0L) {\n"
            "                lastSavedServerQueryTime.remove(threadMessageId);\n"
            "            }\n"
            "        });\n"
            "    }"
        ),
        "MessagesController add colgramClearServerQueryCooldown(dialogId, threadMessageId) helper (CG36+CG41)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg41-clear-saved-cooldown-thread",
    )

    # 2. Clear stale empty-chat server-query cooldowns and getDifference stall backoff on ConnectionStateConnected
    changed |= _patch_eol_variants(
        path,
        [
            "        } else if (id == NotificationCenter.didUpdateConnectionState) {\n"
            "            if (getConnectionsManager().getConnectionState() == ConnectionsManager.ConnectionStateConnected) {\n"
            "                // colgram-cg36-clear-cooldown-on-connect\n"
            "                Utilities.stageQueue.postRunnable(() -> {\n"
            "                    lastServerQueryTime.clear();\n"
            "                    lastSavedServerQueryTime.clear();\n"
            "                });",
            "        } else if (id == NotificationCenter.didUpdateConnectionState) {\n"
            "            if (getConnectionsManager().getConnectionState() == ConnectionsManager.ConnectionStateConnected\n"
            "                    && colgramDialogsRetryPending.size() > 0) {\n"
            "                for (int i = 0; i < colgramDialogsRetryPending.size(); i++) {\n"
            "                    if (colgramDialogsRetryPending.valueAt(i)) {\n"
            "                        int retryFolderId = colgramDialogsRetryPending.keyAt(i);\n"
            "                        colgramDialogsRetryPending.put(retryFolderId, false);\n"
            "                        loadDialogs(retryFolderId, 0, 100, false);\n"
            "                    }\n"
            "                }\n"
            "            }\n"
            "        } else if (id == NotificationCenter.currentUserPremiumStatusChanged) {",
        ],
        (
            "        } else if (id == NotificationCenter.didUpdateConnectionState) {\n"
            "            if (getConnectionsManager().getConnectionState() == ConnectionsManager.ConnectionStateConnected) {\n"
            "                // colgram-cg36-clear-cooldown-on-connect\n"
            "                // colgram-cg41-reset-diff-backoff-on-connect\n"
            "                colgramDiffAuthRevokedAtMs = 0L;\n"
            "                colgramConsecutiveDiffStalls = 0;\n"
            "                Utilities.stageQueue.postRunnable(() -> {\n"
            "                    lastServerQueryTime.clear();\n"
            "                    lastSavedServerQueryTime.clear();\n"
            "                });"
        ) if "// colgram-cg36-clear-cooldown-on-connect" in _read_norm(path)[0] else (
            "        } else if (id == NotificationCenter.didUpdateConnectionState) {\n"
            "            if (getConnectionsManager().getConnectionState() == ConnectionsManager.ConnectionStateConnected) {\n"
            "                // colgram-cg36-clear-cooldown-on-connect\n"
            "                // colgram-cg41-reset-diff-backoff-on-connect\n"
            "                colgramDiffAuthRevokedAtMs = 0L;\n"
            "                colgramConsecutiveDiffStalls = 0;\n"
            "                Utilities.stageQueue.postRunnable(() -> {\n"
            "                    lastServerQueryTime.clear();\n"
            "                    lastSavedServerQueryTime.clear();\n"
            "                });\n"
            "                if (colgramDialogsRetryPending.size() > 0) {\n"
            "                    for (int i = 0; i < colgramDialogsRetryPending.size(); i++) {\n"
            "                        if (colgramDialogsRetryPending.valueAt(i)) {\n"
            "                            int retryFolderId = colgramDialogsRetryPending.keyAt(i);\n"
            "                            colgramDialogsRetryPending.put(retryFolderId, false);\n"
            "                            loadDialogs(retryFolderId, 0, 100, false);\n"
            "                        }\n"
            "                    }\n"
            "                }\n"
            "            }\n"
            "        } else if (id == NotificationCenter.currentUserPremiumStatusChanged) {"
        ),
        "MessagesController clear stale empty-chat query cooldown & getDifference stall backoff on ConnectionStateConnected (CG36+CG41)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg41-reset-diff-backoff-on-connect",
    )

    # 3. Bind TL_messages_getPeerDialogs to classGuid and clear cooldown (including threadMessageId) on error
    changed |= _patch_eol_variants(
        path,
        [
            "                        } else {\n"
            "                            colgramClearServerQueryCooldown(dialogId);\n"
            "                            AndroidUtilities.runOnUIThread(() -> {\n"
            "                                getNotificationCenter().postNotificationName(NotificationCenter.loadingMessagesFailed, classGuid, req, error);\n"
            "                            });\n"
            "                        }\n"
            "                    });\n"
            "                    getConnectionsManager().bindRequestToGuid(colgramPeerDialogsReqId, classGuid);\n"
            "                    return;",
            "                    getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "                        if (response != null) {\n"
            "                            TLRPC.TL_messages_peerDialogs res = (TLRPC.TL_messages_peerDialogs) response;\n"
            "                            if (!res.dialogs.isEmpty()) {\n"
            "                                TLRPC.Dialog dialog = res.dialogs.get(0);\n\n"
            "                                if (dialog.top_message != 0) {\n"
            "                                    TLRPC.TL_messages_dialogs dialogs = new TLRPC.TL_messages_dialogs();\n"
            "                                    dialogs.chats = res.chats;\n"
            "                                    dialogs.users = res.users;\n"
            "                                    dialogs.dialogs = res.dialogs;\n"
            "                                    dialogs.messages = res.messages;\n"
            "                                    getMessagesStorage().putDialogs(dialogs, 2);\n"
            "                                }\n\n"
            "                                loadMessagesInternal(dialogId, mergeDialogId, loadInfo, count, max_id, offset_date, false, minDate, classGuid, load_type, dialog.top_message, 0, threadMessageId, loadIndex, first_unread, dialog.unread_count, last_date, queryFromServer, dialog.unread_mentions_count, false, processMessages, isTopic, null, 0L);\n"
            "                            } else {\n"
            "                                loadMessagesInternal(dialogId, mergeDialogId, loadInfo, count, max_id, offset_date, false, minDate, classGuid, load_type, 0, 0, threadMessageId, loadIndex, first_unread, unread_count, last_date, queryFromServer, mentionsCount, false, processMessages, isTopic, null, 0L);\n"
            "                            }\n"
            "                        } else {\n"
            "                            AndroidUtilities.runOnUIThread(() -> {\n"
            "                                getNotificationCenter().postNotificationName(NotificationCenter.loadingMessagesFailed, classGuid, req, error);\n"
            "                            });\n"
            "                        }\n"
            "                    });\n"
            "                    return;",
        ],
        (
            "                        } else {\n"
            "                            // colgram-cg41-peer-dialogs-clear-thread\n"
            "                            colgramClearServerQueryCooldown(dialogId, threadMessageId);\n"
            "                            AndroidUtilities.runOnUIThread(() -> {\n"
            "                                getNotificationCenter().postNotificationName(NotificationCenter.loadingMessagesFailed, classGuid, req, error);\n"
            "                            });\n"
            "                        }\n"
            "                    });\n"
            "                    getConnectionsManager().bindRequestToGuid(colgramPeerDialogsReqId, classGuid);\n"
            "                    return;"
        ) if "// colgram-cg36-peer-dialogs-bind-and-clear" in _read_norm(path)[0] else (
            "                    // colgram-cg36-peer-dialogs-bind-and-clear\n"
            "                    int colgramPeerDialogsReqId = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "                        if (response != null) {\n"
            "                            TLRPC.TL_messages_peerDialogs res = (TLRPC.TL_messages_peerDialogs) response;\n"
            "                            if (!res.dialogs.isEmpty()) {\n"
            "                                TLRPC.Dialog dialog = res.dialogs.get(0);\n\n"
            "                                if (dialog.top_message != 0) {\n"
            "                                    TLRPC.TL_messages_dialogs dialogs = new TLRPC.TL_messages_dialogs();\n"
            "                                    dialogs.chats = res.chats;\n"
            "                                    dialogs.users = res.users;\n"
            "                                    dialogs.dialogs = res.dialogs;\n"
            "                                    dialogs.messages = res.messages;\n"
            "                                    getMessagesStorage().putDialogs(dialogs, 2);\n"
            "                                }\n\n"
            "                                loadMessagesInternal(dialogId, mergeDialogId, loadInfo, count, max_id, offset_date, false, minDate, classGuid, load_type, dialog.top_message, 0, threadMessageId, loadIndex, first_unread, dialog.unread_count, last_date, queryFromServer, dialog.unread_mentions_count, false, processMessages, isTopic, null, 0L);\n"
            "                            } else {\n"
            "                                loadMessagesInternal(dialogId, mergeDialogId, loadInfo, count, max_id, offset_date, false, minDate, classGuid, load_type, 0, 0, threadMessageId, loadIndex, first_unread, unread_count, last_date, queryFromServer, mentionsCount, false, processMessages, isTopic, null, 0L);\n"
            "                            }\n"
            "                        } else {\n"
            "                            // colgram-cg41-peer-dialogs-clear-thread\n"
            "                            colgramClearServerQueryCooldown(dialogId, threadMessageId);\n"
            "                            AndroidUtilities.runOnUIThread(() -> {\n"
            "                                getNotificationCenter().postNotificationName(NotificationCenter.loadingMessagesFailed, classGuid, req, error);\n"
            "                            });\n"
            "                        }\n"
            "                    });\n"
            "                    getConnectionsManager().bindRequestToGuid(colgramPeerDialogsReqId, classGuid);\n"
            "                    return;"
        ),
        "MessagesController bind getPeerDialogs to classGuid and clear cooldown with threadMessageId on error (CG36+CG41)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg41-peer-dialogs-clear-thread",
    )

    # 4. Clear cooldown (including threadMessageId) on TL_messages_getHistory & TL_messages_getSavedHistory error
    changed |= _patch_eol_variants(
        path,
        [
            "                        // colgram-cg36-gethistory-clear-cooldown\n"
            "                        colgramClearServerQueryCooldown(dialogId);\n"
            "                        AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.loadingMessagesFailed, classGuid, req, error));",
            "                        processLoadedMessages(res, res.messages.size(), dialogId, mergeDialogId, count, mid, offset_date, false, classGuid, first_unread, last_message_id, unread_count, last_date, load_type, false, mode, threadMessageId, loadIndex, queryFromServer, mentionsCount, processMessages, isTopic, null);\n"
            "                    } else {\n"
            "                        AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.loadingMessagesFailed, classGuid, req, error));\n"
            "                    }\n"
            "                });\n"
            "                getConnectionsManager().bindRequestToGuid(reqId, classGuid);\n"
            "            }\n"
            "        }\n"
            "    }",
        ],
        (
            "                        // colgram-cg36-gethistory-clear-cooldown\n"
            "                        // colgram-cg41-gethistory-clear-thread\n"
            "                        colgramClearServerQueryCooldown(dialogId, threadMessageId);\n"
            "                        AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.loadingMessagesFailed, classGuid, req, error));"
        ) if "// colgram-cg36-gethistory-clear-cooldown" in _read_norm(path)[0] else (
            "                        processLoadedMessages(res, res.messages.size(), dialogId, mergeDialogId, count, mid, offset_date, false, classGuid, first_unread, last_message_id, unread_count, last_date, load_type, false, mode, threadMessageId, loadIndex, queryFromServer, mentionsCount, processMessages, isTopic, null);\n"
            "                    } else {\n"
            "                        // colgram-cg36-gethistory-clear-cooldown\n"
            "                        // colgram-cg41-gethistory-clear-thread\n"
            "                        colgramClearServerQueryCooldown(dialogId, threadMessageId);\n"
            "                        AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.loadingMessagesFailed, classGuid, req, error));\n"
            "                    }\n"
            "                });\n"
            "                getConnectionsManager().bindRequestToGuid(reqId, classGuid);\n"
            "            }\n"
            "        }\n"
            "    }"
        ),
        "MessagesController clear server-query cooldown with threadMessageId on TL_messages_getHistory error (CG36+CG41)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg41-gethistory-clear-thread",
    )

    # 5. Do NOT pre-stamp lastServerQueryTime / lastSavedServerQueryTime BEFORE the server responds!
    #    Only stamp inside !isCache once the server confirms 0 messages (so aborted/failed/proxy-dropped
    #    loads NEVER poison the dialog for 60 seconds!).
    changed |= _patch_eol_variants(
        path,
        [
            "            } else if (mode == ChatActivity.MODE_SAVED) {\n"
            "                lastSavedServerQueryTime.put(threadMessageId, SystemClock.elapsedRealtime());\n"
            "            } else if (mode == ChatActivity.MODE_DEFAULT) {\n"
            "                lastServerQueryTime.put(dialogId, SystemClock.elapsedRealtime());\n"
            "            }",
        ],
        (
            "            } else if (mode == ChatActivity.MODE_SAVED) {\n"
            "                // colgram-cg36-defer-query-cooldown: stamp only after confirmed empty server response\n"
            "            } else if (mode == ChatActivity.MODE_DEFAULT) {\n"
            "                // colgram-cg36-defer-query-cooldown: never lock out retries for 60s before RPC succeeds\n"
            "            }"
        ),
        "MessagesController stop pre-stamping lastServerQueryTime before RPC succeeds (CG36)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg36-defer-query-cooldown",
    )

    changed |= _patch_eol_variants(
        path,
        [
            "        int size = messagesRes.messages.size();\n"
            "        if (!isCache) {\n"
            "            Integer inboxValue = dialogs_read_inbox_max.get(dialogId);",
        ],
        (
            "        int size = messagesRes.messages.size();\n"
            "        if (!isCache) {\n"
            "            // colgram-cg36-stamp-confirmed-empty\n"
            "            if (size == 0) {\n"
            "                if (mode == ChatActivity.MODE_DEFAULT) {\n"
            "                    lastServerQueryTime.put(dialogId, SystemClock.elapsedRealtime());\n"
            "                } else if (mode == ChatActivity.MODE_SAVED) {\n"
            "                    lastSavedServerQueryTime.put(threadMessageId, SystemClock.elapsedRealtime());\n"
            "                }\n"
            "            } else {\n"
            "                if (mode == ChatActivity.MODE_DEFAULT) {\n"
            "                    lastServerQueryTime.remove(dialogId);\n"
            "                } else if (mode == ChatActivity.MODE_SAVED) {\n"
            "                    lastSavedServerQueryTime.remove(threadMessageId);\n"
            "                }\n"
            "            }\n"
            "            Integer inboxValue = dialogs_read_inbox_max.get(dialogId);"
        ),
        "MessagesController stamp lastServerQueryTime only on confirmed empty server response (CG36)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg36-stamp-confirmed-empty",
    )

    # 5b. CG44: Parallelize cold/unread TL_messages_getPeerDialogs with optimistic TL_messages_getHistory
    #     instead of burning 2 sequential RTTs on chat open.
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                if (!ChatObject.isMonoForum(chat) && loadDialog && (load_type == LOAD_AROUND_MESSAGE || load_type == LOAD_FROM_UNREAD) && last_message_id == 0) {\n"
                "                    TLRPC.TL_messages_getPeerDialogs req = new TLRPC.TL_messages_getPeerDialogs();\n"
                "                    TLRPC.InputPeer inputPeer = getInputPeer(dialogId);\n"
                "                    TLRPC.TL_inputDialogPeer inputDialogPeer = new TLRPC.TL_inputDialogPeer();\n"
                "                    inputDialogPeer.peer = inputPeer;\n"
                "                    req.peers.add(inputDialogPeer);\n\n"
                "                    // colgram-cg36-peer-dialogs-bind-and-clear\n"
                "                    int colgramPeerDialogsReqId = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
                "                        if (response != null) {\n"
                "                            TLRPC.TL_messages_peerDialogs res = (TLRPC.TL_messages_peerDialogs) response;\n"
                "                            if (!res.dialogs.isEmpty()) {\n"
                "                                TLRPC.Dialog dialog = res.dialogs.get(0);\n\n"
                "                                if (dialog.top_message != 0) {\n"
                "                                    TLRPC.TL_messages_dialogs dialogs = new TLRPC.TL_messages_dialogs();\n"
                "                                    dialogs.chats = res.chats;\n"
                "                                    dialogs.users = res.users;\n"
                "                                    dialogs.dialogs = res.dialogs;\n"
                "                                    dialogs.messages = res.messages;\n"
                "                                    getMessagesStorage().putDialogs(dialogs, 2);\n"
                "                                }\n\n"
                "                                loadMessagesInternal(dialogId, mergeDialogId, loadInfo, count, max_id, offset_date, false, minDate, classGuid, load_type, dialog.top_message, 0, threadMessageId, loadIndex, first_unread, dialog.unread_count, last_date, queryFromServer, dialog.unread_mentions_count, false, processMessages, isTopic, null, 0L);\n"
                "                            } else {\n"
                "                                loadMessagesInternal(dialogId, mergeDialogId, loadInfo, count, max_id, offset_date, false, minDate, classGuid, load_type, 0, 0, threadMessageId, loadIndex, first_unread, unread_count, last_date, queryFromServer, mentionsCount, false, processMessages, isTopic, null, 0L);\n"
                "                            }\n"
                "                        } else {\n"
                "                            // colgram-cg41-peer-dialogs-clear-thread\n"
                "                            colgramClearServerQueryCooldown(dialogId, threadMessageId);\n"
                "                            AndroidUtilities.runOnUIThread(() -> {\n"
                "                                getNotificationCenter().postNotificationName(NotificationCenter.loadingMessagesFailed, classGuid, req, error);\n"
                "                            });\n"
                "                        }\n"
                "                    });\n"
                "                    getConnectionsManager().bindRequestToGuid(colgramPeerDialogsReqId, classGuid);\n"
                "                    return;\n"
                "                }\n"
                "                TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();\n"
                "                req.peer = getInputPeer(dialogId);\n"
                "                if (load_type == 4) {\n"
                "                    req.add_offset = -count + 5;\n"
                "                } else if (load_type == 3) {\n"
                "                    req.add_offset = -count / 2;\n"
                "                } else if (load_type == 1) {\n"
                "                    req.add_offset = -count - 1;\n"
                "                } else if (load_type == 2 && max_id != 0) {\n"
                "                    req.add_offset = -count + 6;\n"
                "                } else {\n"
                "                    if (dialogId < 0 && max_id != 0) {\n"
                "                        if (ChatObject.isChannel(chat)) {\n"
                "                            req.add_offset = -1;\n"
                "                            req.limit += 1;\n"
                "                        }\n"
                "                    }\n"
                "                }\n"
                "                req.limit = count;\n"
                "                req.offset_id = max_id;\n"
                "                req.offset_date = offset_date;\n"
                "//                req.hash = hash;\n"
                "                int reqId = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
                "                    if (response != null) {\n"
                "                        TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;\n"
                "                        removeDeletedMessagesFromArray(dialogId, res.messages);\n"
                "                        if (res.messages.size() > count) {\n"
                "                            res.messages.remove(0);\n"
                "                        }\n"
                "                        int mid = max_id;\n"
                "                        if (offset_date != 0 && !res.messages.isEmpty()) {\n"
                "                            mid = res.messages.get(res.messages.size() - 1).id;\n"
                "                            for (int a = res.messages.size() - 1; a >= 0; a--) {\n"
                "                                TLRPC.Message message = res.messages.get(a);\n"
                "                                if (message.date > offset_date) {\n"
                "                                    mid = message.id;\n"
                "                                    break;\n"
                "                                }\n"
                "                            }\n"
                "                        }\n"
                "                        processLoadedMessages(res, res.messages.size(), dialogId, mergeDialogId, count, mid, offset_date, false, classGuid, first_unread, last_message_id, unread_count, last_date, load_type, false, mode, threadMessageId, loadIndex, queryFromServer, mentionsCount, processMessages, isTopic, null);\n"
                "                    } else {\n"
                "                        // colgram-cg36-gethistory-clear-cooldown\n"
                "                        // colgram-cg41-gethistory-clear-thread\n"
                "                        colgramClearServerQueryCooldown(dialogId, threadMessageId);\n"
                "                        AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.loadingMessagesFailed, classGuid, req, error));\n"
                "                    }\n"
                "                });\n"
                "                getConnectionsManager().bindRequestToGuid(reqId, classGuid);"
            ),
            (
                "                // colgram-cg44-parallel-peer-dialogs\n"
                "                final boolean colgramParallelPeerDialogs = !ChatObject.isMonoForum(chat) && loadDialog && (load_type == LOAD_AROUND_MESSAGE || load_type == LOAD_FROM_UNREAD) && last_message_id == 0;\n"
                "                final java.util.concurrent.atomic.AtomicReference<TLRPC.Dialog> colgramPeerDialogRef = colgramParallelPeerDialogs ? new java.util.concurrent.atomic.AtomicReference<>(null) : null;\n"
                "                final java.util.concurrent.atomic.AtomicBoolean colgramHistoryFinished = colgramParallelPeerDialogs ? new java.util.concurrent.atomic.AtomicBoolean(false) : null;\n"
                "                final java.util.concurrent.atomic.AtomicBoolean colgramHistorySucceeded = colgramParallelPeerDialogs ? new java.util.concurrent.atomic.AtomicBoolean(false) : null;\n"
                "                final java.util.concurrent.atomic.AtomicInteger colgramHistoryTopMsgId = colgramParallelPeerDialogs ? new java.util.concurrent.atomic.AtomicInteger(0) : null;\n"
                "                final TLRPC.Dialog colgramFallbackDlg = colgramParallelPeerDialogs ? dialogs_dict.get(dialogId) : null;\n"
                "                if (colgramParallelPeerDialogs) {\n"
                "                    TLRPC.TL_messages_getPeerDialogs peerReq = new TLRPC.TL_messages_getPeerDialogs();\n"
                "                    TLRPC.InputPeer inputPeer = getInputPeer(dialogId);\n"
                "                    TLRPC.TL_inputDialogPeer inputDialogPeer = new TLRPC.TL_inputDialogPeer();\n"
                "                    inputDialogPeer.peer = inputPeer;\n"
                "                    peerReq.peers.add(inputDialogPeer);\n\n"
                "                    // colgram-cg36-peer-dialogs-bind-and-clear\n"
                "                    int colgramPeerDialogsReqId = getConnectionsManager().sendRequest(peerReq, (response, error) -> {\n"
                "                        if (response != null) {\n"
                "                            TLRPC.TL_messages_peerDialogs res = (TLRPC.TL_messages_peerDialogs) response;\n"
                "                            if (!res.dialogs.isEmpty()) {\n"
                "                                TLRPC.Dialog dialog = res.dialogs.get(0);\n"
                "                                colgramPeerDialogRef.set(dialog);\n"
                "                                dialogs_read_inbox_max.put(dialogId, dialog.read_inbox_max_id);\n"
                "                                dialogs_read_outbox_max.put(dialogId, dialog.read_outbox_max_id);\n\n"
                "                                if (dialog.top_message != 0) {\n"
                "                                    TLRPC.TL_messages_dialogs dialogs = new TLRPC.TL_messages_dialogs();\n"
                "                                    dialogs.chats = res.chats;\n"
                "                                    dialogs.users = res.users;\n"
                "                                    dialogs.dialogs = res.dialogs;\n"
                "                                    dialogs.messages = res.messages;\n"
                "                                    getMessagesStorage().putDialogs(dialogs, 2);\n"
                "                                }\n\n"
                "                                if (colgramHistoryFinished.get() && (!colgramHistorySucceeded.get() || (dialog.top_message > 0 && dialog.top_message > colgramHistoryTopMsgId.get()))) {\n"
                "                                    loadMessagesInternal(dialogId, mergeDialogId, loadInfo, count, max_id, offset_date, false, minDate, classGuid, load_type, dialog.top_message, 0, threadMessageId, loadIndex, first_unread, dialog.unread_count, last_date, queryFromServer, dialog.unread_mentions_count, false, processMessages, isTopic, null, 0L);\n"
                "                                }\n"
                "                            } else if (colgramHistoryFinished.get() && !colgramHistorySucceeded.get()) {\n"
                "                                loadMessagesInternal(dialogId, mergeDialogId, loadInfo, count, max_id, offset_date, false, minDate, classGuid, load_type, 0, 0, threadMessageId, loadIndex, first_unread, unread_count, last_date, queryFromServer, mentionsCount, false, processMessages, isTopic, null, 0L);\n"
                "                            }\n"
                "                        } else if (colgramHistoryFinished.get() && !colgramHistorySucceeded.get()) {\n"
                "                            // colgram-cg41-peer-dialogs-clear-thread\n"
                "                            colgramClearServerQueryCooldown(dialogId, threadMessageId);\n"
                "                            AndroidUtilities.runOnUIThread(() -> {\n"
                "                                getNotificationCenter().postNotificationName(NotificationCenter.loadingMessagesFailed, classGuid, peerReq, error);\n"
                "                            });\n"
                "                        }\n"
                "                    });\n"
                "                    getConnectionsManager().bindRequestToGuid(colgramPeerDialogsReqId, classGuid);\n"
                "                }\n"
                "                TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();\n"
                "                req.peer = getInputPeer(dialogId);\n"
                "                if (load_type == 4) {\n"
                "                    req.add_offset = -count + 5;\n"
                "                } else if (load_type == 3) {\n"
                "                    req.add_offset = -count / 2;\n"
                "                } else if (load_type == 1) {\n"
                "                    req.add_offset = -count - 1;\n"
                "                } else if (load_type == 2 && max_id != 0) {\n"
                "                    req.add_offset = -count + 6;\n"
                "                } else {\n"
                "                    if (dialogId < 0 && max_id != 0) {\n"
                "                        if (ChatObject.isChannel(chat)) {\n"
                "                            req.add_offset = -1;\n"
                "                            req.limit += 1;\n"
                "                        }\n"
                "                    }\n"
                "                }\n"
                "                req.limit = count;\n"
                "                req.offset_id = max_id;\n"
                "                req.offset_date = offset_date;\n"
                "//                req.hash = hash;\n"
                "                int reqId = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
                "                    if (response != null) {\n"
                "                        TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;\n"
                "                        removeDeletedMessagesFromArray(dialogId, res.messages);\n"
                "                        if (res.messages.size() > count) {\n"
                "                            res.messages.remove(0);\n"
                "                        }\n"
                "                        int mid = max_id;\n"
                "                        if (offset_date != 0 && !res.messages.isEmpty()) {\n"
                "                            mid = res.messages.get(res.messages.size() - 1).id;\n"
                "                            for (int a = res.messages.size() - 1; a >= 0; a--) {\n"
                "                                TLRPC.Message message = res.messages.get(a);\n"
                "                                if (message.date > offset_date) {\n"
                "                                    mid = message.id;\n"
                "                                    break;\n"
                "                                }\n"
                "                            }\n"
                "                        }\n"
                "                        int colgramResolvedLastMsgId = last_message_id;\n"
                "                        int colgramResolvedUnread = unread_count;\n"
                "                        int colgramResolvedMentions = mentionsCount;\n"
                "                        if (colgramParallelPeerDialogs) {\n"
                "                            colgramHistoryTopMsgId.set(res.messages.isEmpty() ? 0 : res.messages.get(0).id);\n"
                "                            colgramHistorySucceeded.set(true);\n"
                "                            colgramHistoryFinished.set(true);\n"
                "                            TLRPC.Dialog colgramMergedDlg = colgramPeerDialogRef.get();\n"
                "                            if (colgramMergedDlg == null) {\n"
                "                                colgramMergedDlg = colgramFallbackDlg;\n"
                "                            }\n"
                "                            if (colgramMergedDlg != null) {\n"
                "                                colgramResolvedLastMsgId = colgramMergedDlg.top_message;\n"
                "                                colgramResolvedUnread = colgramMergedDlg.unread_count;\n"
                "                                colgramResolvedMentions = colgramMergedDlg.unread_mentions_count;\n"
                "                            }\n"
                "                        }\n"
                "                        processLoadedMessages(res, res.messages.size(), dialogId, mergeDialogId, count, mid, offset_date, false, classGuid, first_unread, colgramResolvedLastMsgId, colgramResolvedUnread, last_date, load_type, false, mode, threadMessageId, loadIndex, queryFromServer, colgramResolvedMentions, processMessages, isTopic, null);\n"
                "                    } else {\n"
                "                        if (colgramParallelPeerDialogs) {\n"
                "                            colgramHistoryFinished.set(true);\n"
                "                        }\n"
                "                        // colgram-cg36-gethistory-clear-cooldown\n"
                "                        // colgram-cg41-gethistory-clear-thread\n"
                "                        colgramClearServerQueryCooldown(dialogId, threadMessageId);\n"
                "                        AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.loadingMessagesFailed, classGuid, req, error));\n"
                "                    }\n"
                "                });\n"
                "                getConnectionsManager().bindRequestToGuid(reqId, classGuid);"
            ),
        ],
        (
            "                // colgram-cg44-parallel-peer-dialogs\n"
            "                // colgram-cg45-parallel-peer-dialogs-v2\n"
            "                final boolean colgramParallelPeerDialogs = !ChatObject.isMonoForum(chat) && loadDialog && (load_type == LOAD_AROUND_MESSAGE || load_type == LOAD_FROM_UNREAD) && last_message_id == 0;\n"
            "                final java.util.concurrent.atomic.AtomicReference<TLRPC.Dialog> colgramPeerDialogRef = colgramParallelPeerDialogs ? new java.util.concurrent.atomic.AtomicReference<>(null) : null;\n"
            "                final java.util.concurrent.atomic.AtomicBoolean colgramHistoryFinished = colgramParallelPeerDialogs ? new java.util.concurrent.atomic.AtomicBoolean(false) : null;\n"
            "                final java.util.concurrent.atomic.AtomicBoolean colgramHistorySucceeded = colgramParallelPeerDialogs ? new java.util.concurrent.atomic.AtomicBoolean(false) : null;\n"
            "                final java.util.concurrent.atomic.AtomicInteger colgramHistoryTopMsgId = colgramParallelPeerDialogs ? new java.util.concurrent.atomic.AtomicInteger(0) : null;\n"
            "                final java.util.concurrent.atomic.AtomicBoolean colgramFailureEmitted = colgramParallelPeerDialogs ? new java.util.concurrent.atomic.AtomicBoolean(false) : null;\n"
            "                final TLRPC.Dialog colgramFallbackDlg = colgramParallelPeerDialogs ? dialogs_dict.get(dialogId) : null;\n"
            "                if (colgramParallelPeerDialogs) {\n"
            "                    TLRPC.TL_messages_getPeerDialogs peerReq = new TLRPC.TL_messages_getPeerDialogs();\n"
            "                    TLRPC.InputPeer inputPeer = getInputPeer(dialogId);\n"
            "                    TLRPC.TL_inputDialogPeer inputDialogPeer = new TLRPC.TL_inputDialogPeer();\n"
            "                    inputDialogPeer.peer = inputPeer;\n"
            "                    peerReq.peers.add(inputDialogPeer);\n\n"
            "                    // colgram-cg36-peer-dialogs-bind-and-clear\n"
            "                    int colgramPeerDialogsReqId = getConnectionsManager().sendRequest(peerReq, (response, error) -> {\n"
            "                        if (response != null) {\n"
            "                            TLRPC.TL_messages_peerDialogs res = (TLRPC.TL_messages_peerDialogs) response;\n"
            "                            if (!res.dialogs.isEmpty()) {\n"
            "                                TLRPC.Dialog dialog = res.dialogs.get(0);\n"
            "                                colgramPeerDialogRef.set(dialog);\n"
            "                                dialogs_read_inbox_max.put(dialogId, dialog.read_inbox_max_id);\n"
            "                                dialogs_read_outbox_max.put(dialogId, dialog.read_outbox_max_id);\n\n"
            "                                if (dialog.top_message != 0) {\n"
            "                                    TLRPC.TL_messages_dialogs dialogs = new TLRPC.TL_messages_dialogs();\n"
            "                                    dialogs.chats = res.chats;\n"
            "                                    dialogs.users = res.users;\n"
            "                                    dialogs.dialogs = res.dialogs;\n"
            "                                    dialogs.messages = res.messages;\n"
            "                                    getMessagesStorage().putDialogs(dialogs, 2);\n"
            "                                }\n\n"
            "                                if (colgramHistoryFinished.get() && (!colgramHistorySucceeded.get() || (load_type == LOAD_FROM_UNREAD && max_id == 0 && dialog.top_message > 0 && dialog.top_message > colgramHistoryTopMsgId.get()))) {\n"
            "                                    Utilities.stageQueue.postRunnable(() -> loadMessagesInternal(dialogId, mergeDialogId, loadInfo, count, max_id, offset_date, false, minDate, classGuid, load_type, dialog.top_message, 0, threadMessageId, loadIndex, first_unread, dialog.unread_count, last_date, queryFromServer, dialog.unread_mentions_count, false, processMessages, isTopic, null, 0L));\n"
            "                                }\n"
            "                            } else if (colgramHistoryFinished.get() && !colgramHistorySucceeded.get()) {\n"
            "                                Utilities.stageQueue.postRunnable(() -> loadMessagesInternal(dialogId, mergeDialogId, loadInfo, count, max_id, offset_date, false, minDate, classGuid, load_type, 0, 0, threadMessageId, loadIndex, first_unread, unread_count, last_date, queryFromServer, mentionsCount, false, processMessages, isTopic, null, 0L));\n"
            "                            }\n"
            "                        } else if (colgramHistoryFinished.get() && !colgramHistorySucceeded.get()) {\n"
            "                            // colgram-cg41-peer-dialogs-clear-thread\n"
            "                            colgramClearServerQueryCooldown(dialogId, threadMessageId);\n"
            "                            if (colgramFailureEmitted.compareAndSet(false, true)) {\n"
            "                                AndroidUtilities.runOnUIThread(() -> {\n"
            "                                    getNotificationCenter().postNotificationName(NotificationCenter.loadingMessagesFailed, classGuid, peerReq, error);\n"
            "                                });\n"
            "                            }\n"
            "                        }\n"
            "                    });\n"
            "                    getConnectionsManager().bindRequestToGuid(colgramPeerDialogsReqId, classGuid);\n"
            "                }\n"
            "                TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();\n"
            "                req.peer = getInputPeer(dialogId);\n"
            "                if (load_type == 4) {\n"
            "                    req.add_offset = -count + 5;\n"
            "                } else if (load_type == 3) {\n"
            "                    req.add_offset = -count / 2;\n"
            "                } else if (load_type == 1) {\n"
            "                    req.add_offset = -count - 1;\n"
            "                } else if (load_type == 2 && max_id != 0) {\n"
            "                    req.add_offset = -count + 6;\n"
            "                } else {\n"
            "                    if (dialogId < 0 && max_id != 0) {\n"
            "                        if (ChatObject.isChannel(chat)) {\n"
            "                            req.add_offset = -1;\n"
            "                            req.limit += 1;\n"
            "                        }\n"
            "                    }\n"
            "                }\n"
            "                req.limit = count;\n"
            "                req.offset_id = max_id;\n"
            "                req.offset_date = offset_date;\n"
            "//                req.hash = hash;\n"
            "                int reqId = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "                    if (response != null) {\n"
            "                        TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;\n"
            "                        removeDeletedMessagesFromArray(dialogId, res.messages);\n"
            "                        if (res.messages.size() > count) {\n"
            "                            res.messages.remove(0);\n"
            "                        }\n"
            "                        int mid = max_id;\n"
            "                        if (offset_date != 0 && !res.messages.isEmpty()) {\n"
            "                            mid = res.messages.get(res.messages.size() - 1).id;\n"
            "                            for (int a = res.messages.size() - 1; a >= 0; a--) {\n"
            "                                TLRPC.Message message = res.messages.get(a);\n"
            "                                if (message.date > offset_date) {\n"
            "                                    mid = message.id;\n"
            "                                    break;\n"
            "                                }\n"
            "                            }\n"
            "                        }\n"
            "                        int colgramResolvedLastMsgId = last_message_id;\n"
            "                        int colgramResolvedUnread = unread_count;\n"
            "                        int colgramResolvedMentions = mentionsCount;\n"
            "                        if (colgramParallelPeerDialogs) {\n"
            "                            colgramHistoryTopMsgId.set(res.messages.isEmpty() ? 0 : res.messages.get(0).id);\n"
            "                            colgramHistorySucceeded.set(true);\n"
            "                            colgramHistoryFinished.set(true);\n"
            "                            TLRPC.Dialog colgramMergedDlg = colgramPeerDialogRef.get();\n"
            "                            if (colgramMergedDlg == null) {\n"
            "                                colgramMergedDlg = colgramFallbackDlg;\n"
            "                            }\n"
            "                            if (colgramMergedDlg != null) {\n"
            "                                colgramResolvedLastMsgId = colgramMergedDlg.top_message;\n"
            "                                colgramResolvedUnread = colgramMergedDlg.unread_count;\n"
            "                                colgramResolvedMentions = colgramMergedDlg.unread_mentions_count;\n"
            "                            }\n"
            "                        }\n"
            "                        processLoadedMessages(res, res.messages.size(), dialogId, mergeDialogId, count, mid, offset_date, false, classGuid, first_unread, colgramResolvedLastMsgId, colgramResolvedUnread, last_date, load_type, false, mode, threadMessageId, loadIndex, queryFromServer, colgramResolvedMentions, processMessages, isTopic, null);\n"
            "                    } else {\n"
            "                        if (colgramParallelPeerDialogs) {\n"
            "                            colgramHistoryFinished.set(true);\n"
            "                        }\n"
            "                        // colgram-cg36-gethistory-clear-cooldown\n"
            "                        // colgram-cg41-gethistory-clear-thread\n"
            "                        colgramClearServerQueryCooldown(dialogId, threadMessageId);\n"
            "                        if (!colgramParallelPeerDialogs || colgramFailureEmitted.compareAndSet(false, true)) {\n"
            "                            AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.loadingMessagesFailed, classGuid, req, error));\n"
            "                        }\n"
            "                    }\n"
            "                });\n"
            "                getConnectionsManager().bindRequestToGuid(reqId, classGuid);"
        ),
        "MessagesController parallelize cold/unread getPeerDialogs and getHistory without LOAD_AROUND duplicate reload or double failure (CG44+CG45)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg45-parallel-peer-dialogs-v2",
    )
    changed |= _patch_eol_variants(
        path,
        [
            "                                colgramPeerDialogRef.set(dialog);\n"
            "                                dialogs_read_inbox_max.put(dialogId, dialog.read_inbox_max);\n"
            "                                dialogs_read_outbox_max.put(dialogId, dialog.read_outbox_max);"
        ],
        (
            "                                colgramPeerDialogRef.set(dialog);\n"
            "                                dialogs_read_inbox_max.put(dialogId, dialog.read_inbox_max_id);\n"
            "                                dialogs_read_outbox_max.put(dialogId, dialog.read_outbox_max_id);"
        ),
        "MessagesController use TLRPC.Dialog.read_inbox_max_id/read_outbox_max_id in parallel peerDialogs (CG44)",
        eol_patch_fn=eol_patch_fn,
        marker="dialogs_read_inbox_max.put(dialogId, dialog.read_inbox_max_id);",
    )

    # 5c. CG44: Thread-safe access to lastServerQueryTime & lastSavedServerQueryTime across
    #     storageQueue, stageQueue, UI thread, and colgramInstantCallbackExecutor.
    changed |= _patch_eol_variants(
        path,
        [
            "    public void colgramClearServerQueryCooldown(long dialogId, long threadMessageId) {\n"
            "        Utilities.stageQueue.postRunnable(() -> {\n"
            "            lastServerQueryTime.remove(dialogId);\n"
            "            lastSavedServerQueryTime.remove(dialogId);\n"
            "            if (threadMessageId != 0L) {\n"
            "                lastSavedServerQueryTime.remove(threadMessageId);\n"
            "            }\n"
            "        });\n"
            "    }",
        ],
        (
            "    public void colgramClearServerQueryCooldown(long dialogId, long threadMessageId) {\n"
            "        // colgram-cg44-sync-query-time-clear\n"
            "        synchronized (lastServerQueryTime) {\n"
            "            lastServerQueryTime.remove(dialogId);\n"
            "            lastSavedServerQueryTime.remove(dialogId);\n"
            "            if (threadMessageId != 0L) {\n"
            "                lastSavedServerQueryTime.remove(threadMessageId);\n"
            "            }\n"
            "        }\n"
            "    }"
        ),
        "MessagesController synchronize colgramClearServerQueryCooldown without stageQueue hop (CG44)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg44-sync-query-time-clear",
    )
    changed |= _patch_eol_variants(
        path,
        [
            "                Utilities.stageQueue.postRunnable(() -> {\n"
            "                    lastServerQueryTime.clear();\n"
            "                    lastSavedServerQueryTime.clear();\n"
            "                });",
        ],
        (
            "                // colgram-cg44-sync-query-time-conn\n"
            "                synchronized (lastServerQueryTime) {\n"
            "                    lastServerQueryTime.clear();\n"
            "                    lastSavedServerQueryTime.clear();\n"
            "                }"
        ),
        "MessagesController synchronize query cooldown clear on reconnect (CG44)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg44-sync-query-time-conn",
    )
    changed |= _patch_eol_variants(
        path,
        [
            "    public void clearQueryTime() {\n"
            "        lastServerQueryTime.clear();\n"
            "        lastScheduledServerQueryTime.clear();\n"
            "        lastQuickReplyServerQueryTime.clear();\n"
            "        lastWelcomeMessagesServerQueryTime.clear();\n"
            "        lastSavedServerQueryTime.clear();\n"
            "    }",
        ],
        (
            "    public void clearQueryTime() {\n"
            "        // colgram-cg44-sync-query-time-fn\n"
            "        synchronized (lastServerQueryTime) {\n"
            "            lastServerQueryTime.clear();\n"
            "            lastSavedServerQueryTime.clear();\n"
            "        }\n"
            "        lastScheduledServerQueryTime.clear();\n"
            "        lastQuickReplyServerQueryTime.clear();\n"
            "        lastWelcomeMessagesServerQueryTime.clear();\n"
            "    }"
        ),
        "MessagesController synchronize clearQueryTime (CG44)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg44-sync-query-time-fn",
    )
    changed |= _patch_eol_variants(
        path,
        [
            "        lastWelcomeMessagesServerQueryTime.clear();\n"
            "        lastSavedServerQueryTime.clear();\n"
            "        lastServerQueryTime.clear();",
        ],
        (
            "        lastWelcomeMessagesServerQueryTime.clear();\n"
            "        // colgram-cg44-sync-query-time-cleanup\n"
            "        synchronized (lastServerQueryTime) {\n"
            "            lastSavedServerQueryTime.clear();\n"
            "            lastServerQueryTime.clear();\n"
            "        }"
        ),
        "MessagesController synchronize cleanup query times (CG44)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg44-sync-query-time-cleanup",
    )
    changed |= _patch_eol_variants(
        path,
        [
            "        } else if (mode == ChatActivity.MODE_SAVED) {\n"
            "            reload = resCount == 0 && (!isInitialLoading || (SystemClock.elapsedRealtime() - lastSavedServerQueryTime.get(threadMessageId, 0L)) > 60 * 1000 || isCache);\n"
            "        } else {\n"
            "            reload = resCount == 0 && (!isInitialLoading || (SystemClock.elapsedRealtime() - lastServerQueryTime.get(dialogId, 0L)) > 60 * 1000 || (isCache && isTopic));\n"
            "        }",
        ],
        (
            "        } else {\n"
            "            // colgram-cg44-sync-query-time-read\n"
            "            synchronized (lastServerQueryTime) {\n"
            "                if (mode == ChatActivity.MODE_SAVED) {\n"
            "                    reload = resCount == 0 && (!isInitialLoading || (SystemClock.elapsedRealtime() - lastSavedServerQueryTime.get(threadMessageId, 0L)) > 60 * 1000 || isCache);\n"
            "                } else {\n"
            "                    reload = resCount == 0 && (!isInitialLoading || (SystemClock.elapsedRealtime() - lastServerQueryTime.get(dialogId, 0L)) > 60 * 1000 || (isCache && isTopic));\n"
            "                }\n"
            "            }\n"
            "        }"
        ),
        "MessagesController synchronize processLoadedMessages query time read (CG44)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg44-sync-query-time-read",
    )
    changed |= _patch_eol_variants(
        path,
        [
            "        if (!isCache) {\n"
            "            // colgram-cg36-stamp-confirmed-empty\n"
            "            if (size == 0) {\n"
            "                if (mode == ChatActivity.MODE_DEFAULT) {\n"
            "                    lastServerQueryTime.put(dialogId, SystemClock.elapsedRealtime());\n"
            "                } else if (mode == ChatActivity.MODE_SAVED) {\n"
            "                    lastSavedServerQueryTime.put(threadMessageId, SystemClock.elapsedRealtime());\n"
            "                }\n"
            "            } else {\n"
            "                if (mode == ChatActivity.MODE_DEFAULT) {\n"
            "                    lastServerQueryTime.remove(dialogId);\n"
            "                } else if (mode == ChatActivity.MODE_SAVED) {\n"
            "                    lastSavedServerQueryTime.remove(threadMessageId);\n"
            "                }\n"
            "            }",
            (
                "        if (!isCache) {\n"
                "            // colgram-cg36-stamp-confirmed-empty\n"
                "            // colgram-cg44-sync-query-time\n"
                "            synchronized (lastServerQueryTime) {\n"
                "                if (size == 0) {\n"
                "                    if (mode == ChatActivity.MODE_DEFAULT) {\n"
                "                        lastServerQueryTime.put(dialogId, SystemClock.elapsedRealtime());\n"
                "                    } else if (mode == ChatActivity.MODE_SAVED) {\n"
                "                        lastSavedServerQueryTime.put(threadMessageId, SystemClock.elapsedRealtime());\n"
                "                    }\n"
                "                } else {\n"
                "                    if (mode == ChatActivity.MODE_DEFAULT) {\n"
                "                        lastServerQueryTime.remove(dialogId);\n"
                "                    } else if (mode == ChatActivity.MODE_SAVED) {\n"
                "                        lastSavedServerQueryTime.remove(threadMessageId);\n"
                "                    }\n"
                "                }\n"
                "            }"
            ),
        ],
        (
            "        if (!isCache) {\n"
            "            // colgram-cg36-stamp-confirmed-empty\n"
            "            // colgram-cg44-sync-query-time-write\n"
            "            synchronized (lastServerQueryTime) {\n"
            "                if (size == 0) {\n"
            "                    if (mode == ChatActivity.MODE_DEFAULT) {\n"
            "                        lastServerQueryTime.put(dialogId, SystemClock.elapsedRealtime());\n"
            "                    } else if (mode == ChatActivity.MODE_SAVED) {\n"
            "                        lastSavedServerQueryTime.put(threadMessageId, SystemClock.elapsedRealtime());\n"
            "                    }\n"
            "                } else {\n"
            "                    if (mode == ChatActivity.MODE_DEFAULT) {\n"
            "                        lastServerQueryTime.remove(dialogId);\n"
            "                    } else if (mode == ChatActivity.MODE_SAVED) {\n"
            "                        lastSavedServerQueryTime.remove(threadMessageId);\n"
            "                    }\n"
            "                }\n"
            "            }"
        ),
        "MessagesController synchronize processLoadedMessages query time write (CG44)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg44-sync-query-time-write",
    )
    changed |= _patch_eol_variants(
        path,
        [
            "    public void forceNoReload(long dialogId, int mode) {\n"
            "        if (mode == ChatActivity.MODE_SCHEDULED) {\n"
            "            lastScheduledServerQueryTime.put(dialogId, SystemClock.elapsedRealtime());\n"
            "        } else if (mode == ChatActivity.MODE_DEFAULT) {\n"
            "            lastServerQueryTime.put(dialogId, SystemClock.elapsedRealtime());\n"
            "        }\n"
            "    }",
        ],
        (
            "    public void forceNoReload(long dialogId, int mode) {\n"
            "        // colgram-cg44-sync-query-time-force\n"
            "        if (mode == ChatActivity.MODE_SCHEDULED) {\n"
            "            lastScheduledServerQueryTime.put(dialogId, SystemClock.elapsedRealtime());\n"
            "        } else if (mode == ChatActivity.MODE_DEFAULT) {\n"
            "            synchronized (lastServerQueryTime) {\n"
            "                lastServerQueryTime.put(dialogId, SystemClock.elapsedRealtime());\n"
            "            }\n"
            "        }\n"
            "    }"
        ),
        "MessagesController synchronize forceNoReload (CG44)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg44-sync-query-time-force",
    )

    # 5d. CG44: Resolve dialogs_read_inbox_max / outbox from dialogs_dict first and async globalQueue
    #     fallback instead of blocking stageQueue / instant callback thread on SQLite CountDownLatch.await().
    changed |= _patch_eol_variants(
        path,
        [
            "            Integer inboxValue = dialogs_read_inbox_max.get(dialogId);\n"
            "            if (inboxValue == null) {\n"
            "                inboxValue = getMessagesStorage().getDialogReadMax(false, dialogId);\n"
            "                dialogs_read_inbox_max.put(dialogId, inboxValue);\n"
            "            }\n\n"
            "            Integer outboxValue = dialogs_read_outbox_max.get(dialogId);\n"
            "            if (outboxValue == null) {\n"
            "                outboxValue = getMessagesStorage().getDialogReadMax(true, dialogId);\n"
            "                dialogs_read_outbox_max.put(dialogId, outboxValue);\n"
            "            }",
        ],
        (
            "            // colgram-cg44-async-read-max\n"
            "            Integer inboxValue = dialogs_read_inbox_max.get(dialogId);\n"
            "            Integer outboxValue = dialogs_read_outbox_max.get(dialogId);\n"
            "            TLRPC.Dialog colgramReadDlg = (inboxValue == null || outboxValue == null) ? dialogs_dict.get(dialogId) : null;\n"
            "            if (inboxValue == null) {\n"
            "                if (colgramReadDlg != null) {\n"
            "                    inboxValue = colgramReadDlg.read_inbox_max_id;\n"
            "                    dialogs_read_inbox_max.put(dialogId, inboxValue);\n"
            "                } else {\n"
            "                    inboxValue = 0;\n"
            "                    Utilities.globalQueue.postRunnable(() -> {\n"
            "                        int dbInbox = getMessagesStorage().getDialogReadMax(false, dialogId);\n"
            "                        dialogs_read_inbox_max.putIfAbsent(dialogId, dbInbox);\n"
            "                    });\n"
            "                }\n"
            "            }\n"
            "            if (outboxValue == null) {\n"
            "                if (colgramReadDlg != null) {\n"
            "                    outboxValue = colgramReadDlg.read_outbox_max_id;\n"
            "                    dialogs_read_outbox_max.put(dialogId, outboxValue);\n"
            "                } else {\n"
            "                    outboxValue = 0;\n"
            "                    Utilities.globalQueue.postRunnable(() -> {\n"
            "                        int dbOutbox = getMessagesStorage().getDialogReadMax(true, dialogId);\n"
            "                        dialogs_read_outbox_max.putIfAbsent(dialogId, dbOutbox);\n"
            "                    });\n"
            "                }\n"
            "            }"
        ),
        "MessagesController avoid synchronous CountDownLatch getDialogReadMax on hot path (CG44)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg44-async-read-max",
    )
    changed |= _patch_eol_variants(
        path,
        [
            "            if (inboxValue == null) {\n"
            "                if (colgramReadDlg != null) {\n"
            "                    inboxValue = colgramReadDlg.read_inbox_max;\n"
            "                    dialogs_read_inbox_max.put(dialogId, inboxValue);\n"
            "                } else {\n"
            "                    inboxValue = 0;\n"
            "                    Utilities.globalQueue.postRunnable(() -> {\n"
            "                        int dbInbox = getMessagesStorage().getDialogReadMax(false, dialogId);\n"
            "                        dialogs_read_inbox_max.putIfAbsent(dialogId, dbInbox);\n"
            "                    });\n"
            "                }\n"
            "            }\n"
            "            if (outboxValue == null) {\n"
            "                if (colgramReadDlg != null) {\n"
            "                    outboxValue = colgramReadDlg.read_outbox_max;\n"
            "                    dialogs_read_outbox_max.put(dialogId, outboxValue);\n"
            "                } else {"
        ],
        (
            "            if (inboxValue == null) {\n"
            "                if (colgramReadDlg != null) {\n"
            "                    inboxValue = colgramReadDlg.read_inbox_max_id;\n"
            "                    dialogs_read_inbox_max.put(dialogId, inboxValue);\n"
            "                } else {\n"
            "                    inboxValue = 0;\n"
            "                    Utilities.globalQueue.postRunnable(() -> {\n"
            "                        int dbInbox = getMessagesStorage().getDialogReadMax(false, dialogId);\n"
            "                        dialogs_read_inbox_max.putIfAbsent(dialogId, dbInbox);\n"
            "                    });\n"
            "                }\n"
            "            }\n"
            "            if (outboxValue == null) {\n"
            "                if (colgramReadDlg != null) {\n"
            "                    outboxValue = colgramReadDlg.read_outbox_max_id;\n"
            "                    dialogs_read_outbox_max.put(dialogId, outboxValue);\n"
            "                } else {"
        ),
        "MessagesController use TLRPC.Dialog.read_inbox_max_id/read_outbox_max_id on async read max path (CG44)",
        eol_patch_fn=eol_patch_fn,
        marker="inboxValue = colgramReadDlg.read_inbox_max_id;",
    )

    # 5e. CG45: Replace blocking getDialogReadMax latches in loadFullChat with dialogs_dict + async storage lookup
    #     and marshal processUpdateArray onto Utilities.stageQueue cleanly.
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                if (ChatObject.isChannel(chat)) {\n"
                "                    Integer value = dialogs_read_inbox_max.get(dialogId);\n"
                "                    if (value == null) {\n"
                "                        value = getMessagesStorage().getDialogReadMax(false, dialogId);\n"
                "                    }\n\n"
                "                    dialogs_read_inbox_max.put(dialogId, Math.max(res.full_chat.read_inbox_max_id, value));\n"
                "                    if (res.full_chat.read_inbox_max_id > value) {\n"
                "                        ArrayList<TLRPC.Update> arrayList = new ArrayList<>();\n"
                "                        TL_update.TL_updateReadChannelInbox update = new TL_update.TL_updateReadChannelInbox();\n"
                "                        update.channel_id = chatId;\n"
                "                        update.max_id = res.full_chat.read_inbox_max_id;\n"
                "                        update.still_unread_count = res.full_chat.unread_count;\n"
                "                        arrayList.add(update);\n"
                "                        processUpdateArray(arrayList, null, null, false, 0);\n"
                "                    }\n\n"
                "                    value = dialogs_read_outbox_max.get(dialogId);\n"
                "                    if (value == null) {\n"
                "                        value = getMessagesStorage().getDialogReadMax(true, dialogId);\n"
                "                    }\n"
                "                    dialogs_read_outbox_max.put(dialogId, Math.max(res.full_chat.read_outbox_max_id, value));\n"
                "                    if (res.full_chat.read_outbox_max_id > value) {\n"
                "                        ArrayList<TLRPC.Update> arrayList = new ArrayList<>();\n"
                "                        TL_update.TL_updateReadChannelOutbox update = new TL_update.TL_updateReadChannelOutbox();\n"
                "                        update.channel_id = chatId;\n"
                "                        update.max_id = res.full_chat.read_outbox_max_id;\n"
                "                        arrayList.add(update);\n"
                "                        processUpdateArray(arrayList, null, null, false, 0);\n"
                "                    }\n"
                "                }"
            ),
        ],
        (
            "                if (ChatObject.isChannel(chat)) {\n"
            "                    // colgram-cg45-loadfullchat-async-read-max\n"
            "                    Integer value = dialogs_read_inbox_max.get(dialogId);\n"
            "                    TLRPC.Dialog colgramFullDlg = value == null ? dialogs_dict.get(dialogId) : null;\n"
            "                    if (value == null) {\n"
            "                        if (colgramFullDlg != null) {\n"
            "                            value = colgramFullDlg.read_inbox_max_id;\n"
            "                            dialogs_read_inbox_max.put(dialogId, value);\n"
            "                        } else {\n"
            "                            value = 0;\n"
            "                            Utilities.globalQueue.postRunnable(() -> {\n"
            "                                int dbInbox = getMessagesStorage().getDialogReadMax(false, dialogId);\n"
            "                                dialogs_read_inbox_max.putIfAbsent(dialogId, dbInbox);\n"
            "                            });\n"
            "                        }\n"
            "                    }\n\n"
            "                    dialogs_read_inbox_max.put(dialogId, Math.max(res.full_chat.read_inbox_max_id, value));\n"
            "                    if (res.full_chat.read_inbox_max_id > value) {\n"
            "                        ArrayList<TLRPC.Update> arrayList = new ArrayList<>();\n"
            "                        TL_update.TL_updateReadChannelInbox update = new TL_update.TL_updateReadChannelInbox();\n"
            "                        update.channel_id = chatId;\n"
            "                        update.max_id = res.full_chat.read_inbox_max_id;\n"
            "                        update.still_unread_count = res.full_chat.unread_count;\n"
            "                        arrayList.add(update);\n"
            "                        Utilities.stageQueue.postRunnable(() -> processUpdateArray(arrayList, null, null, false, 0));\n"
            "                    }\n\n"
            "                    value = dialogs_read_outbox_max.get(dialogId);\n"
            "                    if (value == null) {\n"
            "                        if (colgramFullDlg == null) {\n"
            "                            colgramFullDlg = dialogs_dict.get(dialogId);\n"
            "                        }\n"
            "                        if (colgramFullDlg != null) {\n"
            "                            value = colgramFullDlg.read_outbox_max_id;\n"
            "                            dialogs_read_outbox_max.put(dialogId, value);\n"
            "                        } else {\n"
            "                            value = 0;\n"
            "                            Utilities.globalQueue.postRunnable(() -> {\n"
            "                                int dbOutbox = getMessagesStorage().getDialogReadMax(true, dialogId);\n"
            "                                dialogs_read_outbox_max.putIfAbsent(dialogId, dbOutbox);\n"
            "                            });\n"
            "                        }\n"
            "                    }\n"
            "                    dialogs_read_outbox_max.put(dialogId, Math.max(res.full_chat.read_outbox_max_id, value));\n"
            "                    if (res.full_chat.read_outbox_max_id > value) {\n"
            "                        ArrayList<TLRPC.Update> arrayList = new ArrayList<>();\n"
            "                        TL_update.TL_updateReadChannelOutbox update = new TL_update.TL_updateReadChannelOutbox();\n"
            "                        update.channel_id = chatId;\n"
            "                        update.max_id = res.full_chat.read_outbox_max_id;\n"
            "                        arrayList.add(update);\n"
            "                        Utilities.stageQueue.postRunnable(() -> processUpdateArray(arrayList, null, null, false, 0));\n"
            "                    }\n"
            "                }"
        ),
        "MessagesController.loadFullChat avoid blocking getDialogReadMax latches and marshal updates to stageQueue (CG45)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg45-loadfullchat-async-read-max",
    )

    # 5f. CG45: Never write persistent dialogs pts for unjoined channels (News -> Channel poison fix)
    #     and eliminate blocking getChannelPtsSync + sync getChannelDifference during processLoadedMessages.
    changed |= _patch_eol_variants(
        path,
        [
            (
                "        boolean createDialog = false;\n"
                "        if (messagesRes instanceof TLRPC.TL_messages_channelMessages) {\n"
                "            long channelId = -dialogId;\n"
                "            if (mode == 0 && threadMessageId == 0) {\n"
                "                int channelPts = channelsPts.get(channelId);\n"
                "                if (channelPts == 0) {\n"
                "                    channelPts = getMessagesStorage().getChannelPtsSync(channelId);\n"
                "                    if (channelPts == 0) {\n"
                "                        channelsPts.put(channelId, messagesRes.pts);\n"
                "                        createDialog = true;\n"
                "                        if (needShortPollChannels.indexOfKey(channelId) >= 0 && shortPollChannels.indexOfKey(channelId) < 0) {\n"
                "                            getChannelDifference(channelId, 2, 0, null);\n"
                "                        } else {\n"
                "                            getChannelDifference(channelId);\n"
                "                        }\n"
                "                    }\n"
                "                }\n"
                "            }\n"
                "        }"
            ),
        ],
        (
            "        boolean createDialog = false;\n"
            "        if (messagesRes instanceof TLRPC.TL_messages_channelMessages) {\n"
            "            // colgram-cg45-unjoined-no-dialog-pts\n"
            "            long channelId = -dialogId;\n"
            "            if (mode == 0 && threadMessageId == 0) {\n"
            "                TLRPC.Chat colgramChannelChat = getChat(channelId);\n"
            "                boolean colgramNotInChannel = colgramChannelChat != null && ChatObject.isNotInChat(colgramChannelChat);\n"
            "                int channelPts = channelsPts.get(channelId);\n"
            "                TLRPC.Dialog colgramPtsDlg = channelPts == 0 ? dialogs_dict.get(dialogId) : null;\n"
            "                if (channelPts == 0 && colgramPtsDlg != null && colgramPtsDlg.pts != 0) {\n"
            "                    channelPts = colgramPtsDlg.pts;\n"
            "                    channelsPts.put(channelId, channelPts);\n"
            "                }\n"
            "                if (channelPts == 0) {\n"
            "                    final int colgramResPts = messagesRes.pts;\n"
            "                    if (colgramNotInChannel) {\n"
            "                        createDialog = false;\n"
            "                        if (colgramResPts != 0) {\n"
            "                            channelsPts.put(channelId, colgramResPts);\n"
            "                        }\n"
            "                        if (needShortPollChannels.indexOfKey(channelId) >= 0 && shortPollChannels.indexOfKey(channelId) < 0) {\n"
            "                            Utilities.stageQueue.postRunnable(() -> getChannelDifference(channelId, 2, 0, null));\n"
            "                        }\n"
            "                    } else {\n"
            "                        createDialog = colgramPtsDlg == null && colgramResPts != 0;\n"
            "                        Utilities.globalQueue.postRunnable(() -> {\n"
            "                            final int dbPts = getMessagesStorage().getChannelPtsSync(channelId);\n"
            "                            Utilities.stageQueue.postRunnable(() -> {\n"
            "                                if (dbPts != 0) {\n"
            "                                    channelsPts.put(channelId, dbPts);\n"
            "                                } else {\n"
            "                                    if (colgramResPts != 0) {\n"
            "                                        channelsPts.put(channelId, colgramResPts);\n"
            "                                    }\n"
            "                                    if (needShortPollChannels.indexOfKey(channelId) >= 0 && shortPollChannels.indexOfKey(channelId) < 0) {\n"
            "                                        getChannelDifference(channelId, 2, 0, null);\n"
            "                                    } else {\n"
            "                                        getChannelDifference(channelId);\n"
            "                                    }\n"
            "                                }\n"
            "                            });\n"
            "                        });\n"
            "                    }\n"
            "                }\n"
            "            }\n"
            "        }"
        ),
        "MessagesController.processLoadedMessages skip dialog pts creation for unjoined channels and remove blocking channel pts latches (CG45)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg45-unjoined-no-dialog-pts",
    )

    # 5g. CG45 (Finding U1): Fix min-channel chatId lookup loop, needGetChannelsDiff dropped first entry,
    #     processChannelsUpdatesQueue channelPts == 0 drop, and mainInterfacePaused short-poll stall.
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                        TLRPC.Chat existChat = getChat(chat.id);\n"
                "                        if (existChat == null || existChat.min) {\n"
                "                            TLRPC.Chat cacheChat = getMessagesStorage().getChatSync(updates.chat_id);\n"
                "                            putChat(cacheChat, true);\n"
                "                            existChat = cacheChat;\n"
                "                        }"
            ),
        ],
        (
            "                        TLRPC.Chat existChat = getChat(chat.id);\n"
            "                        if (existChat == null || existChat.min) {\n"
            "                            // colgram-cg45-min-channel-chat-id\n"
            "                            TLRPC.Chat cacheChat = getMessagesStorage().getChatSync(chat.id);\n"
            "                            if (cacheChat != null) {\n"
            "                                putChat(cacheChat, true);\n"
            "                                existChat = cacheChat;\n"
            "                            }\n"
            "                        }"
        ),
        "MessagesController.processUpdates lookup cacheChat using chat.id instead of updates.chat_id (0) for min channels (CG45)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg45-min-channel-chat-id",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                                if (!processUpdateArray(updatesNew.updates, updates.users, updates.chats, false, updates.date)) {\n"
                "                                    if (BuildVars.LOGS_ENABLED) {\n"
                "                                        FileLog.d(\"need get channel diff inner TL_updates, channel_id = \" + channelId);\n"
                "                                    }\n"
                "                                    if (needGetChannelsDiff == null) {\n"
                "                                        needGetChannelsDiff = new ArrayList<>();\n"
                "                                    } else if (!needGetChannelsDiff.contains(channelId)) {\n"
                "                                        needGetChannelsDiff.add(channelId);\n"
                "                                    }"
            ),
        ],
        (
            "                                if (!processUpdateArray(updatesNew.updates, updates.users, updates.chats, false, updates.date)) {\n"
            "                                    if (BuildVars.LOGS_ENABLED) {\n"
            "                                        FileLog.d(\"need get channel diff inner TL_updates, channel_id = \" + channelId);\n"
            "                                    }\n"
            "                                    // colgram-cg45-need-channels-diff-fix\n"
            "                                    if (needGetChannelsDiff == null) {\n"
            "                                        needGetChannelsDiff = new ArrayList<>();\n"
            "                                    }\n"
            "                                    if (!needGetChannelsDiff.contains(channelId)) {\n"
            "                                        needGetChannelsDiff.add(channelId);\n"
            "                                    }"
        ),
        "MessagesController.processUpdates always add first channelId to needGetChannelsDiff on processUpdateArray miss (CG45)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg45-need-channels-diff-fix",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                                } else {\n"
                "                                    if (needGetChannelsDiff == null) {\n"
                "                                        needGetChannelsDiff = new ArrayList<>();\n"
                "                                    } else if (!needGetChannelsDiff.contains(channelId)) {\n"
                "                                        needGetChannelsDiff.add(channelId);\n"
                "                                    }\n"
                "                                }"
            ),
        ],
        (
            "                                } else {\n"
            "                                    // colgram-cg45-need-channels-diff-hole-fix\n"
            "                                    if (needGetChannelsDiff == null) {\n"
            "                                        needGetChannelsDiff = new ArrayList<>();\n"
            "                                    }\n"
            "                                    if (!needGetChannelsDiff.contains(channelId)) {\n"
            "                                        needGetChannelsDiff.add(channelId);\n"
            "                                    }\n"
            "                                }"
        ),
        "MessagesController.processUpdates always add first channelId to needGetChannelsDiff on channel pts hole (CG45)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg45-need-channels-diff-hole-fix",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "        if (!fromQueue) {\n"
                "            for (int a = 0; a < updatesQueueChannels.size(); a++) {\n"
                "                long key = updatesQueueChannels.keyAt(a);\n"
                "                if (needGetChannelsDiff != null && needGetChannelsDiff.contains(key)) {\n"
                "                    getChannelDifference(key);\n"
                "                } else {\n"
                "                    processChannelsUpdatesQueue(key, 0);\n"
                "                }\n"
                "            }"
            ),
        ],
        (
            "        if (!fromQueue) {\n"
            "            for (int a = 0; a < updatesQueueChannels.size(); a++) {\n"
            "                long key = updatesQueueChannels.keyAt(a);\n"
            "                if (needGetChannelsDiff != null && needGetChannelsDiff.contains(key)) {\n"
            "                    getChannelDifference(key);\n"
            "                } else {\n"
            "                    processChannelsUpdatesQueue(key, 0);\n"
            "                }\n"
            "            }\n"
            "            // colgram-cg45-dispatch-untracked-channel-diffs\n"
            "            if (needGetChannelsDiff != null) {\n"
            "                for (int a = 0; a < needGetChannelsDiff.size(); a++) {\n"
            "                    long key = needGetChannelsDiff.get(a);\n"
            "                    if (updatesQueueChannels.indexOfKey(key) < 0) {\n"
            "                        getChannelDifference(key);\n"
            "                    }\n"
            "                }\n"
            "            }"
        ),
        "MessagesController.processUpdates dispatch needGetChannelsDiff even when not present in updatesQueueChannels (CG45)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg45-dispatch-untracked-channel-diffs",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "        int channelPts = channelsPts.get(channelId);\n"
                "        if (updatesQueue.isEmpty() || channelPts == 0) {\n"
                "            updatesQueueChannels.remove(channelId);\n"
                "            return;\n"
                "        }"
            ),
        ],
        (
            "        int channelPts = channelsPts.get(channelId);\n"
            "        if (updatesQueue.isEmpty()) {\n"
            "            updatesQueueChannels.remove(channelId);\n"
            "            return;\n"
            "        }\n"
            "        if (channelPts == 0) {\n"
            "            // colgram-cg45-channel-queue-pts0-recover\n"
            "            channelPts = getMessagesStorage().getChannelPtsSync(channelId);\n"
            "            if (channelPts != 0) {\n"
            "                channelsPts.put(channelId, channelPts);\n"
            "            } else {\n"
            "                TLRPC.Chat colgramQueueChat = getChat(channelId);\n"
            "                if (gettingDifferenceChannels.get(channelId, false) || gettingUnknownChannels.indexOfKey(channelId) >= 0) {\n"
            "                    return;\n"
            "                }\n"
            "                if (colgramQueueChat != null && !colgramQueueChat.min && colgramQueueChat.access_hash != 0) {\n"
            "                    getChannelDifference(channelId, 1, 0, null);\n"
            "                    return;\n"
            "                }\n"
            "                if (colgramQueueChat != null && (colgramQueueChat.access_hash != 0 || (colgramQueueChat.fromMessageDialogId != 0 && colgramQueueChat.fromMessageId != 0))) {\n"
            "                    loadUnknownChannel(colgramQueueChat, 0);\n"
            "                    return;\n"
            "                }\n"
            "                updatesQueueChannels.remove(channelId);\n"
            "                return;\n"
            "            }\n"
            "        }"
        ),
        "MessagesController.processChannelsUpdatesQueue recover via storage/getChannelDifference/loadUnknownChannel when channelPts == 0 instead of dropping queued posts (CG45)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg45-channel-queue-pts0-recover",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "        if (!ApplicationLoader.mainInterfacePaused && shortPollChannels.size() != 0) {\n"
                "            for (int a = 0; a < shortPollChannels.size(); a++) {"
            ),
            (
                "        if (shortPollChannels.size() != 0) {\n"
                "            for (int a = 0; a < shortPollChannels.size(); a++) {"
            ),
            (
                "        // colgram-cg45-responsive-short-poll\n"
                "        final boolean colgramPollActive = !ApplicationLoader.mainInterfacePaused\n"
                "                || org.colgram.core.ColgramUiBridge.isForegroundOrLaunching()\n"
                "                || (ApplicationLoader.isScreenOn && org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled());\n"
                "        if (colgramPollActive && shortPollChannels.size() != 0) {\n"
                "            for (int a = 0; a < shortPollChannels.size(); a++) {"
            ),
        ],
        (
            "        // colgram-cg45-responsive-short-poll\n"
            "        // colgram-cg47-short-poll-fg-only\n"
            "        final boolean colgramPollActive = !ApplicationLoader.mainInterfacePaused;\n"
            "        if (colgramPollActive && shortPollChannels.size() != 0) {\n"
            "            for (int a = 0; a < shortPollChannels.size(); a++) {"
        ),
        "MessagesController.updateTimerProc gate shortPollChannels strictly on !mainInterfacePaused (CG47)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg47-short-poll-fg-only",
    )

    # 6-8. Post-CG29 MessagesController upgrades (safe no-op on fresh CI until apply_post_cg29 runs after cg29_fixes_patches;
    #      also runs directly here on already-patched trees when cg36_chatload_patches.apply() is invoked standalone).
    changed |= _patch_messages_controller_post_cg29(repo_path, eol_patch_fn=eol_patch_fn)

    return changed


def _patch_messages_controller_post_cg29(repo_path: str, eol_patch_fn=None) -> bool:
    """Apply MessagesController watchdog upgrades that depend on CG29 fields (idempotent on both fresh CI and patched trees)."""
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "messenger",
        "MessagesController.java",
    )
    if not os.path.isfile(path):
        return False

    changed = False
    mc_cur_norm = _read_norm(path)[0]

    # 6. CG41+CG47+CG50: Eliminate 5-minute getDifference blackout, use exponential stall backoff (3s->6s->15s->30s->60s),
    #    and require 3 consecutive stalls before pausing bot getDifference for 5m (401 still trips immediately).
    if "if (colgramIsBot || colgramStalls >= 3)" in mc_cur_norm or "// colgram-cg41-no-5m-diff-stall-blackout" in mc_cur_norm:
        changed |= _patch_eol_variants(
            path,
            [
                "                int colgramStalls = ++colgramConsecutiveDiffStalls;\n"
                "                boolean colgramIsBot = getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot;\n"
                "                if (colgramIsBot || colgramStalls >= 3) {\n"
                "                    colgramDiffAuthRevokedAtMs = colgramWatchNow;\n"
                "                    FileLog.w(\"colgram: pausing getDifference retries for 5m after \" + colgramStalls\n"
                "                            + \" stalls (bot=\" + colgramIsBot + \", slot=\" + currentAccount + \")\");\n"
                "                } else {\n"
                "                    Utilities.stageQueue.postRunnable(this::getDifference, 600);\n"
                "                }",
                "                // colgram-cg41-no-5m-diff-stall-blackout\n"
                "                int colgramStalls = ++colgramConsecutiveDiffStalls;\n"
                "                boolean colgramIsBot = getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot;\n"
                "                if (colgramIsBot) {\n"
                "                    colgramDiffAuthRevokedAtMs = colgramWatchNow;\n"
                "                    FileLog.w(\"colgram: pausing bot getDifference retries for 5m after \" + colgramStalls\n"
                "                            + \" stalls (slot=\" + currentAccount + \")\");\n"
                "                } else {\n"
                "                    long colgramStallBackoffMs = colgramStalls <= 2 ? 600L : Math.min(15_000L, 3_000L * (colgramStalls - 1));\n"
                "                    Utilities.stageQueue.postRunnable(this::getDifference, colgramStallBackoffMs);\n"
                "                }",
                "                // colgram-cg41-no-5m-diff-stall-blackout\n"
                "                // colgram-cg47-getdiff-exp-backoff\n"
                "                int colgramStalls = ++colgramConsecutiveDiffStalls;\n"
                "                boolean colgramIsBot = getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot;\n"
                "                if (colgramIsBot) {\n"
                "                    colgramDiffAuthRevokedAtMs = colgramWatchNow;\n"
                "                    FileLog.w(\"colgram: pausing bot getDifference retries for 5m after \" + colgramStalls\n"
                "                            + \" stalls (slot=\" + currentAccount + \")\");\n"
                "                } else {\n"
                "                    long colgramStallBackoffMs = colgramStalls <= 1 ? 3_000L : (colgramStalls == 2 ? 6_000L : (colgramStalls == 3 ? 15_000L : (colgramStalls == 4 ? 30_000L : 60_000L)));\n"
                "                    Utilities.stageQueue.postRunnable(this::getDifference, colgramStallBackoffMs);\n"
                "                }",
            ],
            (
                "                // colgram-cg41-no-5m-diff-stall-blackout\n"
                "                // colgram-cg47-getdiff-exp-backoff\n"
                "                // colgram-cg50-bot-diff-3-stalls\n"
                "                int colgramStalls = ++colgramConsecutiveDiffStalls;\n"
                "                boolean colgramIsBot = getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot;\n"
                "                if (colgramIsBot && colgramStalls >= 3) {\n"
                "                    colgramDiffAuthRevokedAtMs = colgramWatchNow;\n"
                "                    FileLog.w(\"colgram: pausing bot getDifference retries for 5m after \" + colgramStalls\n"
                "                            + \" stalls (slot=\" + currentAccount + \")\");\n"
                "                } else {\n"
                "                    long colgramStallBackoffMs = colgramStalls <= 1 ? 3_000L : (colgramStalls == 2 ? 6_000L : (colgramStalls == 3 ? 15_000L : (colgramStalls == 4 ? 30_000L : 60_000L)));\n"
                "                    Utilities.stageQueue.postRunnable(this::getDifference, colgramStallBackoffMs);\n"
                "                }"
            ),
            "MessagesController exponential getDifference stall backoff 3s->6s->15s->30s->60s & require 3 stalls before 5m bot blackout (CG41+CG47+CG50)",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg50-bot-diff-3-stalls",
        )

    # 7. CG41: Serialize resetDialogs RPC callbacks onto Utilities.stageQueue so watchdog never races resetDialogsPinned/resetDialogsAll
    mc_cur_norm = _read_norm(path)[0]
    if "colgramResetDialogsGen" in mc_cur_norm:
        changed |= _patch_eol_variants(
            path,
            [
                "            TLRPC.TL_messages_getPinnedDialogs req = new TLRPC.TL_messages_getPinnedDialogs();\n"
                "            colgramResetPinnedReqId = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
                "                if (resetGen != colgramResetDialogsGen) {\n"
                "                    return;\n"
                "                }\n"
                "                colgramResetPinnedReqId = 0;\n"
                "                if (response != null) {\n"
                "                    resetDialogsPinned = (TLRPC.TL_messages_peerDialogs) response;\n"
                "                    for (int a = 0; a < resetDialogsPinned.dialogs.size(); a++) {\n"
                "                        TLRPC.Dialog d = resetDialogsPinned.dialogs.get(a);\n"
                "                        d.pinned = true;\n"
                "                    }\n"
                "                    resetDialogs(false, seq, newPts, date, qts);\n"
                "                } else {\n"
                "                    colgramResetDialogsGen++;\n"
                "                    int siblingReq = colgramResetAllReqId;\n"
                "                    colgramResetAllReqId = 0;\n"
                "                    if (siblingReq != 0) {\n"
                "                        getConnectionsManager().cancelRequest(siblingReq, true);\n"
                "                    }\n"
                "                    resetingDialogs = false;\n"
                "                    colgramResetDialogsSinceMs = 0L;\n"
                "                    resetDialogsPinned = null;\n"
                "                    resetDialogsAll = null;\n"
                "                    gettingDifference = false;\n"
                "                    colgramGettingDifferenceSinceMs = 0L;\n"
                "                    colgramGetDifferenceReqId = 0;\n"
                "                    getConnectionsManager().setIsUpdating(false);\n"
                "                    if (error == null || error.code != 401) {\n"
                "                        Utilities.stageQueue.postRunnable(this::getDifference, 2000);\n"
                "                    }\n"
                "                }\n"
                "            });\n"
                "            TLRPC.TL_messages_getDialogs req2 = new TLRPC.TL_messages_getDialogs();\n"
                "            req2.limit = 100;\n"
                "            req2.exclude_pinned = true;\n"
                "            req2.offset_peer = new TLRPC.TL_inputPeerEmpty();\n"
                "            colgramResetAllReqId = getConnectionsManager().sendRequest(req2, (response, error) -> {\n"
                "                if (resetGen != colgramResetDialogsGen) {\n"
                "                    return;\n"
                "                }\n"
                "                colgramResetAllReqId = 0;\n"
                "                if (error == null && response != null) {\n"
                "                    resetDialogsAll = (TLRPC.messages_Dialogs) response;\n"
                "                    resetDialogs(false, seq, newPts, date, qts);\n"
                "                } else {\n"
                "                    colgramResetDialogsGen++;\n"
                "                    int siblingReq = colgramResetPinnedReqId;\n"
                "                    colgramResetPinnedReqId = 0;\n"
                "                    if (siblingReq != 0) {\n"
                "                        getConnectionsManager().cancelRequest(siblingReq, true);\n"
                "                    }\n"
                "                    resetingDialogs = false;\n"
                "                    colgramResetDialogsSinceMs = 0L;\n"
                "                    resetDialogsPinned = null;\n"
                "                    resetDialogsAll = null;\n"
                "                    gettingDifference = false;\n"
                "                    colgramGettingDifferenceSinceMs = 0L;\n"
                "                    colgramGetDifferenceReqId = 0;\n"
                "                    getConnectionsManager().setIsUpdating(false);\n"
                "                    if (error == null || error.code != 401) {\n"
                "                        Utilities.stageQueue.postRunnable(this::getDifference, 2000);\n"
                "                    }\n"
                "                }\n"
                "            });",
            ],
            (
                "            // colgram-cg41-resetdialogs-stagequeue-sync\n"
                "            TLRPC.TL_messages_getPinnedDialogs req = new TLRPC.TL_messages_getPinnedDialogs();\n"
                "            colgramResetPinnedReqId = getConnectionsManager().sendRequest(req, (response, error) -> Utilities.stageQueue.postRunnable(() -> {\n"
                "                if (resetGen != colgramResetDialogsGen) {\n"
                "                    return;\n"
                "                }\n"
                "                colgramResetPinnedReqId = 0;\n"
                "                if (response != null) {\n"
                "                    TLRPC.TL_messages_peerDialogs pinnedRes = (TLRPC.TL_messages_peerDialogs) response;\n"
                "                    for (int a = 0; a < pinnedRes.dialogs.size(); a++) {\n"
                "                        TLRPC.Dialog d = pinnedRes.dialogs.get(a);\n"
                "                        d.pinned = true;\n"
                "                    }\n"
                "                    resetDialogsPinned = pinnedRes;\n"
                "                    resetDialogs(false, seq, newPts, date, qts);\n"
                "                } else {\n"
                "                    colgramResetDialogsGen++;\n"
                "                    int siblingReq = colgramResetAllReqId;\n"
                "                    colgramResetAllReqId = 0;\n"
                "                    if (siblingReq != 0) {\n"
                "                        getConnectionsManager().cancelRequest(siblingReq, true);\n"
                "                    }\n"
                "                    resetingDialogs = false;\n"
                "                    colgramResetDialogsSinceMs = 0L;\n"
                "                    resetDialogsPinned = null;\n"
                "                    resetDialogsAll = null;\n"
                "                    gettingDifference = false;\n"
                "                    colgramGettingDifferenceSinceMs = 0L;\n"
                "                    colgramGetDifferenceReqId = 0;\n"
                "                    getConnectionsManager().setIsUpdating(false);\n"
                "                    if (error == null || error.code != 401) {\n"
                "                        Utilities.stageQueue.postRunnable(this::getDifference, 2000);\n"
                "                    }\n"
                "                }\n"
                "            }));\n"
                "            TLRPC.TL_messages_getDialogs req2 = new TLRPC.TL_messages_getDialogs();\n"
                "            req2.limit = 100;\n"
                "            req2.exclude_pinned = true;\n"
                "            req2.offset_peer = new TLRPC.TL_inputPeerEmpty();\n"
                "            colgramResetAllReqId = getConnectionsManager().sendRequest(req2, (response, error) -> Utilities.stageQueue.postRunnable(() -> {\n"
                "                if (resetGen != colgramResetDialogsGen) {\n"
                "                    return;\n"
                "                }\n"
                "                colgramResetAllReqId = 0;\n"
                "                if (error == null && response != null) {\n"
                "                    resetDialogsAll = (TLRPC.messages_Dialogs) response;\n"
                "                    resetDialogs(false, seq, newPts, date, qts);\n"
                "                } else {\n"
                "                    colgramResetDialogsGen++;\n"
                "                    int siblingReq = colgramResetPinnedReqId;\n"
                "                    colgramResetPinnedReqId = 0;\n"
                "                    if (siblingReq != 0) {\n"
                "                        getConnectionsManager().cancelRequest(siblingReq, true);\n"
                "                    }\n"
                "                    resetingDialogs = false;\n"
                "                    colgramResetDialogsSinceMs = 0L;\n"
                "                    resetDialogsPinned = null;\n"
                "                    resetDialogsAll = null;\n"
                "                    gettingDifference = false;\n"
                "                    colgramGettingDifferenceSinceMs = 0L;\n"
                "                    colgramGetDifferenceReqId = 0;\n"
                "                    getConnectionsManager().setIsUpdating(false);\n"
                "                    if (error == null || error.code != 401) {\n"
                "                        Utilities.stageQueue.postRunnable(this::getDifference, 2000);\n"
                "                    }\n"
                "                }\n"
                "            }));"
            ),
            "MessagesController serialize resetDialogs callbacks onto Utilities.stageQueue (CG41)",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg41-resetdialogs-stagequeue-sync",
        )

    # 8. CG43 + CG63: Fast-unwedge silent getDifference stalls after 12s (instead of waiting 35s)
    #    when Main-DC has had zero RX within 8s, AND reap wedged interactive flows / discard stale
    #    tgnet sockets in V2 before retrying getDifference() so retries never re-enter the same wedged socket.
    mc_cur_norm = _read_norm(path)[0]
    if (
        "colgramGettingDifferenceSinceMs" in mc_cur_norm
        and (
            "colgramWatchNow - colgramGettingDifferenceSinceMs >= 35_000L" in mc_cur_norm
            or "// colgram-cg43-fast-unwedge-getdiff-12s" in mc_cur_norm
        )
    ):
        changed |= _patch_eol_variants(
            path,
            [
                "            long colgramWatchNow = SystemClock.elapsedRealtime();\n"
                "            // colgram-cg43-fast-unwedge-getdiff-12s\n"
                "            long colgramDiffElapsedMs = colgramGettingDifferenceSinceMs > 0L\n"
                "                    ? (colgramWatchNow - colgramGettingDifferenceSinceMs)\n"
                "                    : 0L;\n"
                "            boolean colgramDiffFastSilentStall = false;\n"
                "            if (gettingDifference && !resetingDialogs && colgramDiffElapsedMs >= 12_000L && colgramDiffElapsedMs < 35_000L\n"
                "                    && getConnectionsManager().getConnectionState() == ConnectionsManager.ConnectionStateUpdating) {\n"
                "                try {\n"
                "                    colgramDiffFastSilentStall = !org.colgram.core.ColgramDpiBypass.hasRecentMainDcRxWithin(8_000L);\n"
                "                } catch (Throwable ignored) {}\n"
                "            }\n"
                "            if (gettingDifference && !resetingDialogs && colgramGettingDifferenceSinceMs > 0L\n"
                "                    && getConnectionsManager().getConnectionState() == ConnectionsManager.ConnectionStateUpdating\n"
                "                    && (colgramDiffElapsedMs >= 35_000L || colgramDiffFastSilentStall)) {\n"
                "                int staleReqId = colgramGetDifferenceReqId;\n"
                "                colgramGetDifferenceReqId = 0;\n"
                "                colgramGettingDifferenceSinceMs = 0L;\n"
                "                gettingDifference = false;\n"
                "                if (staleReqId != 0) {\n"
                "                    getConnectionsManager().cancelRequest(staleReqId, true);\n"
                "                }\n"
                "                getConnectionsManager().setIsUpdating(false);\n"
                "                if (colgramDiffFastSilentStall) {\n"
                "                    FileLog.w(\"colgram: recovered stalled getDifference (>12s silent Main-DC RX in Updating)\");\n"
                "                } else {\n"
                "                    FileLog.w(\"colgram: recovered stalled getDifference (>35s in Updating)\");\n"
                "                }",
                "            long colgramWatchNow = SystemClock.elapsedRealtime();\n"
                "            if (gettingDifference && !resetingDialogs && colgramGettingDifferenceSinceMs > 0L\n"
                "                    && getConnectionsManager().getConnectionState() == ConnectionsManager.ConnectionStateUpdating\n"
                "                    && colgramWatchNow - colgramGettingDifferenceSinceMs >= 35_000L) {\n"
                "                int staleReqId = colgramGetDifferenceReqId;\n"
                "                colgramGetDifferenceReqId = 0;\n"
                "                colgramGettingDifferenceSinceMs = 0L;\n"
                "                gettingDifference = false;\n"
                "                if (staleReqId != 0) {\n"
                "                    getConnectionsManager().cancelRequest(staleReqId, true);\n"
                "                }\n"
                "                getConnectionsManager().setIsUpdating(false);\n"
                "                FileLog.w(\"colgram: recovered stalled getDifference (>35s in Updating)\");",
            ],
            (
                "            long colgramWatchNow = SystemClock.elapsedRealtime();\n"
                "            // colgram-cg43-fast-unwedge-getdiff-12s\n"
                "            // colgram-cg63-v2-getdiff-reap-discard\n"
                "            long colgramDiffElapsedMs = colgramGettingDifferenceSinceMs > 0L\n"
                "                    ? (colgramWatchNow - colgramGettingDifferenceSinceMs)\n"
                "                    : 0L;\n"
                "            boolean colgramDiffFastSilentStall = false;\n"
                "            if (gettingDifference && !resetingDialogs && colgramDiffElapsedMs >= 12_000L && colgramDiffElapsedMs < 35_000L\n"
                "                    && getConnectionsManager().getConnectionState() == ConnectionsManager.ConnectionStateUpdating) {\n"
                "                try {\n"
                "                    colgramDiffFastSilentStall = !org.colgram.core.ColgramDpiBypass.hasRecentMainDcRxWithin(8_000L);\n"
                "                } catch (Throwable ignored) {}\n"
                "            }\n"
                "            if (gettingDifference && !resetingDialogs && colgramGettingDifferenceSinceMs > 0L\n"
                "                    && getConnectionsManager().getConnectionState() == ConnectionsManager.ConnectionStateUpdating\n"
                "                    && (colgramDiffElapsedMs >= 35_000L || colgramDiffFastSilentStall)) {\n"
                "                int staleReqId = colgramGetDifferenceReqId;\n"
                "                colgramGetDifferenceReqId = 0;\n"
                "                colgramGettingDifferenceSinceMs = 0L;\n"
                "                gettingDifference = false;\n"
                "                if (staleReqId != 0) {\n"
                "                    getConnectionsManager().cancelRequest(staleReqId, true);\n"
                "                }\n"
                "                getConnectionsManager().setIsUpdating(false);\n"
                "                try {\n"
                "                    if (!org.colgram.core.ColgramDpiBypass.isOverlayVpnActive()) {\n"
                "                        if (org.colgram.core.ColgramDpiBypass.isNetPulseV2Active()) {\n"
                "                            org.colgram.core.net.MasqueH2Engine.reapWedgedInteractiveFlows(8_000L);\n"
                "                            ConnectionsManager.native_discardConnection(currentAccount, Integer.MAX_VALUE, ConnectionsManager.ConnectionTypeGeneric);\n"
                "                        } else if (colgramDiffFastSilentStall || !org.colgram.core.ColgramDpiBypass.hasRecentMainDcRxWithin(8_000L)) {\n"
                "                            org.colgram.core.ColgramDpiBypass.reapWedgedUpdatingMainDcSessions(8_000L);\n"
                "                        }\n"
                "                        getConnectionsManager().checkConnection();\n"
                "                    }\n"
                "                } catch (Throwable ignored) {}\n"
                "                if (colgramDiffFastSilentStall) {\n"
                "                    FileLog.w(\"colgram: recovered stalled getDifference (>12s silent Main-DC RX in Updating)\");\n"
                "                } else {\n"
                "                    FileLog.w(\"colgram: recovered stalled getDifference (>35s in Updating)\");\n"
                "                }"
            ),
            "MessagesController.updateTimerProc fast-unwedge silent getDifference stalls after 12s & reap/discard wedged V2 sockets (CG43+CG63)",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg63-v2-getdiff-reap-discard",
        )

    return changed


def _patch_messages_storage(repo_path: str, eol_patch_fn=None) -> bool:
    """CG42 RC-1: Zero messagesCount whenever res.messages.clear() discards cached rows."""
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "messenger",
        "MessagesStorage.java",
    )
    if not os.path.isfile(path):
        return False

    changed = False

    # 1. Zero messagesCount alongside res.messages.clear() on LOAD_AROUND_MESSAGE / LOAD_AROUND_DATE /
    #    LOAD_FROM_UNREAD cache miss and single-message discard so processLoadedMessages sees resCount == 0
    #    and immediately fires loadMessagesInternal(..., fromCache = false).
    changed |= _patch_eol_variants(
        path,
        [
            "                    if ((load_type == 3 || load_type == 4 || load_type == 2 && queryFromServer && !unreadCountIsLocal) && !res.messages.isEmpty()) {\n"
            "                        if (!(minId <= max_id_query && maxId >= max_id_query)) {\n"
            "                            usersToLoad.clear();\n"
            "                            chatsToLoad.clear();\n"
            "                            res.messages.clear();\n"
            "                        }\n"
            "                    }\n"
            "                    if ((load_type == 4 || load_type == 3) && res.messages.size() == 1) {\n"
            "                        res.messages.clear();\n"
            "                    }",
        ],
        (
            "                    if ((load_type == 3 || load_type == 4 || load_type == 2 && queryFromServer && !unreadCountIsLocal) && !res.messages.isEmpty()) {\n"
            "                        if (!(minId <= max_id_query && maxId >= max_id_query)) {\n"
            "                            usersToLoad.clear();\n"
            "                            chatsToLoad.clear();\n"
            "                            res.messages.clear();\n"
            "                            // colgram-cg42-rc1-zero-messages-count\n"
            "                            messagesCount = 0;\n"
            "                        }\n"
            "                    }\n"
            "                    if ((load_type == 4 || load_type == 3) && res.messages.size() == 1) {\n"
            "                        res.messages.clear();\n"
            "                        messagesCount = 0;\n"
            "                    }"
        ),
        "MessagesStorage zero messagesCount when discarding LOAD_AROUND cache rows (CG42 RC-1)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg42-rc1-zero-messages-count",
    )

    # 2. Zero messagesCount inside catch (Exception e) alongside res.messages.clear()
    changed |= _patch_eol_variants(
        path,
        [
            "        } catch (Exception e) {\n"
            "            res.messages.clear();\n"
            "            res.chats.clear();\n"
            "            res.users.clear();\n"
            "            res.animatedEmoji = null;\n"
            "            checkSQLException(e);",
        ],
        (
            "        } catch (Exception e) {\n"
            "            res.messages.clear();\n"
            "            // colgram-cg42-rc1-catch-zero-messages-count\n"
            "            messagesCount = 0;\n"
            "            res.chats.clear();\n"
            "            res.users.clear();\n"
            "            res.animatedEmoji = null;\n"
            "            checkSQLException(e);"
        ),
        "MessagesStorage zero messagesCount in getMessagesInternal catch block (CG42 RC-1)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg42-rc1-catch-zero-messages-count",
    )

    # 3. Belt-and-suspenders guard on finalMessagesCount when processMessages && res.messages.isEmpty()
    changed |= _patch_eol_variants(
        path,
        [
            "        int finalMessagesCount = scheduled ? res.messages.size() : messagesCount;\n"
            "        return () -> getMessagesController().processLoadedMessages(res, finalMessagesCount, dialogId, mergeDialogId, countQueryFinal, maxIdOverrideFinal, offset_date, true, classGuid, minUnreadIdFinal, lastMessageIdFinal, countUnreadFinal, maxUnreadDateFinal, load_type, isEndFinal, mode, threadMessageId, loadIndex, queryFromServerFinal, mentionsUnreadFinal, processMessages, isTopic, loaderLogger);",
        ],
        (
            "        // colgram-cg42-rc1-final-messages-count-guard\n"
            "        int finalMessagesCount = (scheduled || (processMessages && res.messages.isEmpty())) ? res.messages.size() : messagesCount;\n"
            "        return () -> getMessagesController().processLoadedMessages(res, finalMessagesCount, dialogId, mergeDialogId, countQueryFinal, maxIdOverrideFinal, offset_date, true, classGuid, minUnreadIdFinal, lastMessageIdFinal, countUnreadFinal, maxUnreadDateFinal, load_type, isEndFinal, mode, threadMessageId, loadIndex, queryFromServerFinal, mentionsUnreadFinal, processMessages, isTopic, loaderLogger);"
        ),
        "MessagesStorage guard finalMessagesCount when processMessages yields empty res.messages (CG42 RC-1)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg42-rc1-final-messages-count-guard",
    )

    return changed


def _patch_chat_activity(repo_path: str, eol_patch_fn=None) -> bool:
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

    # 1. Add retry-on-connect & empty-load recovery fields + helpers (CG36 + CG40 + CG41 + CG42)
    if "// colgram-cg36-chatload-recovery-fields" in _read_norm(path)[0]:
        changed |= _patch_eol_variants(
            path,
            [
                "    // colgram-cg36-chatload-recovery-fields\n"
                "    // colgram-cg40-chatload-recovery-fields-v3\n"
                "    // colgram-cg41-ninesec-runnable-field\n"
                "    private boolean colgramRetryHistoryOnConnect;\n"
                "    private boolean colgramAroundFallbackTried;\n"
                "    private int colgramEmptyLoadRetryCount;\n"
                "    private long colgramShimmerStartElapsedMs;\n"
                "    private Runnable colgramEmptyRetryRunnable;\n"
                "    private Runnable colgramShimmerCapRunnable;\n"
                "    private Runnable colgramNineSecRunnable;\n"
                "    private int initialMessagesSize;",
                "    // colgram-cg36-chatload-recovery-fields\n"
                "    // colgram-cg40-chatload-recovery-fields-v3\n"
                "    private boolean colgramRetryHistoryOnConnect;\n"
                "    private boolean colgramAroundFallbackTried;\n"
                "    private int colgramEmptyLoadRetryCount;\n"
                "    private long colgramShimmerStartElapsedMs;\n"
                "    private Runnable colgramEmptyRetryRunnable;\n"
                "    private Runnable colgramShimmerCapRunnable;\n"
                "    private int initialMessagesSize;",
                "    // colgram-cg36-chatload-recovery-fields\n"
                "    private boolean colgramRetryHistoryOnConnect;\n"
                "    private boolean colgramAroundFallbackTried;\n"
                "    private int colgramEmptyLoadRetryCount;\n"
                "    private Runnable colgramEmptyRetryRunnable;\n"
                "    private int initialMessagesSize;",
                "    // colgram-cg36-chatload-recovery-fields\n"
                "    // colgram-cg40-chatload-recovery-fields-v3\n"
                "    // colgram-cg41-ninesec-runnable-field\n"
                "    // colgram-cg42-cache-around-field\n"
                "    // colgram-cg46-channel-resolve-fields\n"
                "    private boolean colgramRetryHistoryOnConnect;\n"
                "    private boolean colgramAroundFallbackTried;\n"
                "    private boolean colgramCacheAroundServerDispatched;\n"
                "    private volatile boolean colgramAwaitingChannelAccessHash;\n"
                "    private boolean colgramRetryChannelResolveOnConnect;\n"
                "    private boolean colgramChannelResolveInFlight;\n"
                "    private String colgramPendingChannelUsername;\n"
                "    private int colgramEmptyLoadRetryCount;\n"
                "    private int colgramHealthyRxDeferCount;\n"
                "    private long colgramShimmerStartElapsedMs;\n"
                "    private Runnable colgramEmptyRetryRunnable;\n"
                "    private Runnable colgramShimmerCapRunnable;\n"
                "    private Runnable colgramNineSecRunnable;\n"
                "    private int initialMessagesSize;",
                "    // colgram-cg36-chatload-recovery-fields\n"
                "    // colgram-cg40-chatload-recovery-fields-v3\n"
                "    // colgram-cg41-ninesec-runnable-field\n"
                "    // colgram-cg42-cache-around-field\n"
                "    private boolean colgramRetryHistoryOnConnect;\n"
                "    private boolean colgramAroundFallbackTried;\n"
                "    private boolean colgramCacheAroundServerDispatched;\n"
                "    private int colgramEmptyLoadRetryCount;\n"
                "    private long colgramShimmerStartElapsedMs;\n"
                "    private Runnable colgramEmptyRetryRunnable;\n"
                "    private Runnable colgramShimmerCapRunnable;\n"
                "    private Runnable colgramNineSecRunnable;\n"
                "    private int initialMessagesSize;",
            ],
            (
                "    // colgram-cg36-chatload-recovery-fields\n"
                "    // colgram-cg40-chatload-recovery-fields-v3\n"
                "    // colgram-cg41-ninesec-runnable-field\n"
                "    // colgram-cg42-cache-around-field\n"
                "    // colgram-cg46-channel-resolve-fields\n"
                "    // colgram-cg46-channel-resolve-fields-v2\n"
                "    private boolean colgramRetryHistoryOnConnect;\n"
                "    private boolean colgramAroundFallbackTried;\n"
                "    private boolean colgramCacheAroundServerDispatched;\n"
                "    private volatile boolean colgramAwaitingChannelAccessHash;\n"
                "    private boolean colgramRetryChannelResolveOnConnect;\n"
                "    private boolean colgramChannelResolveInFlight;\n"
                "    private boolean colgramForceNetworkResolve;\n"
                "    private int colgramChannelResolveGen;\n"
                "    private int colgramChannelResolveRetryCount;\n"
                "    private Runnable colgramChannelResolveRetryRunnable;\n"
                "    private String colgramPendingChannelUsername;\n"
                "    private MessageObject colgramNewsPreviewMessage;\n"
                "    private View colgramNewsPreviewCard;\n"
                "    private int colgramEmptyLoadRetryCount;\n"
                "    private int colgramHealthyRxDeferCount;\n"
                "    private long colgramShimmerStartElapsedMs;\n"
                "    private long colgramLastConnectRetryMs;\n"
                "    private Runnable colgramEmptyRetryRunnable;\n"
                "    private Runnable colgramShimmerCapRunnable;\n"
                "    private Runnable colgramNineSecRunnable;\n"
                "    private int initialMessagesSize;"
            ),
            "ChatActivity add CG40/CG41/CG42/CG46/CG48 recovery & safe channel resolve fields",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg46-channel-resolve-fields-v2",
        )
        _has_cg46_fields = False
        if os.path.isfile(path):
            with open(path, "r", encoding="utf-8", errors="ignore") as _cf:
                _c_txt = _cf.read()
                _has_cg46_fields = "private long colgramShimmerStartElapsedMs;" in _c_txt and "private long colgramLastConnectRetryMs;" not in _c_txt
        if _has_cg46_fields:
            changed |= _patch_eol_variants(
                path,
                [
                    "    private long colgramShimmerStartElapsedMs;\n"
                    "    private Runnable colgramEmptyRetryRunnable;"
                ],
                (
                    "    private long colgramShimmerStartElapsedMs;\n"
                    "    private long colgramLastConnectRetryMs;\n"
                    "    private Runnable colgramEmptyRetryRunnable;"
                ),
                "ChatActivity add colgramLastConnectRetryMs reconnect cooldown field (CG48)",
                eol_patch_fn=eol_patch_fn,
                marker="private long colgramLastConnectRetryMs;",
            )
        changed |= _patch_eol_variants(
            path,
            [
                "    private void colgramCancelEmptyRetry() {\n"
                "        // colgram-cg41-cancel-ninesec-runnable\n"
                "        if (colgramEmptyRetryRunnable != null) {\n"
                "            AndroidUtilities.cancelRunOnUIThread(colgramEmptyRetryRunnable);\n"
                "            colgramEmptyRetryRunnable = null;\n"
                "        }\n"
                "        if (colgramShimmerCapRunnable != null) {\n"
                "            AndroidUtilities.cancelRunOnUIThread(colgramShimmerCapRunnable);\n"
                "            colgramShimmerCapRunnable = null;\n"
                "        }\n"
                "        if (colgramNineSecRunnable != null) {\n"
                "            AndroidUtilities.cancelRunOnUIThread(colgramNineSecRunnable);\n"
                "            colgramNineSecRunnable = null;\n"
                "        }\n"
                "    }\n\n"
                "    private void colgramExitShimmerCap() {\n"
                "        colgramCancelEmptyRetry();\n"
                "        if (finishing || !messages.isEmpty()) {\n"
                "            return;\n"
                "        }\n"
                "        firstLoading = false;\n"
                "        loading = false;\n"
                "        showProgressView(false);\n"
                "        checkDispatchHideSkeletons(true);\n"
                "        if (chatListView != null) {\n"
                "            createEmptyView(false);\n"
                "            chatListView.setEmptyView(emptyViewContainer);\n"
                "        }\n"
                "        if (chatAdapter != null) {\n"
                "            chatAdapter.notifyDataSetChanged(true);\n"
                "        }\n"
                "    }\n\n"
                "    private void colgramScheduleEmptyChatHistoryReload(boolean immediate) {\n"
                "        colgramScheduleEmptyChatHistoryReload(immediate, false);\n"
                "    }\n\n"
                "    private void colgramScheduleEmptyChatHistoryReload(boolean immediate, boolean forceReset) {\n"
                "        // colgram-cg40-safe-empty-reload\n"
                "        // colgram-cg42-force-reset-rotate-guid\n"
                "        colgramCancelEmptyRetry();\n"
                "        if (finishing || forceHistoryEmpty || !messages.isEmpty()\n"
                "                || currentEncryptedChat != null\n"
                "                || (chatMode != 0 && chatMode != MODE_SAVED)) {\n"
                "            return;\n"
                "        }\n"
                "        TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
                "        if (colgramMe != null && colgramMe.bot) {\n"
                "            return;\n"
                "        }\n"
                "        final Runnable trigger = () -> {\n"
                "            colgramEmptyRetryRunnable = null;\n"
                "            // colgram-cg36-chatload-recovery-fields-v2\n"
                "            if (finishing || forceHistoryEmpty || !messages.isEmpty() || getParentActivity() == null || fragmentView == null) {\n"
                "                return;\n"
                "            }\n"
                "            if (!forceReset && !waitingForLoad.isEmpty()) {\n"
                "                return;\n"
                "            }\n"
                "            colgramRetryHistoryOnConnect = false;\n"
                "            getMessagesController().colgramClearServerQueryCooldown(dialog_id, threadMessageId);\n"
                "            if (forceReset) {\n"
                "                try {\n"
                "                    getConnectionsManager().cancelRequestsForGuid(classGuid);\n"
                "                } catch (Throwable ignored) {}\n"
                "                try {\n"
                "                    getMessagesStorage().cancelTasksForGuid(classGuid);\n"
                "                } catch (Throwable ignored) {}\n"
                "                classGuid = ConnectionsManager.generateClassGuid();\n"
                "                historyPreloaded = false;\n"
                "                colgramCacheAroundServerDispatched = false;\n"
                "                if (colgramEmptyLoadRetryCount >= 1 && startLoadFromMessageId != 0) {\n"
                "                    startLoadFromMessageId = 0;\n"
                "                    showScrollToMessageError = false;\n"
                "                }\n"
                "                waitingForLoad.clear();\n"
                "            }\n"
                "            historyPreloaded = false;\n"
                "            firstMessagesLoaded = false;\n"
                "            loading = true;\n"
                "            firstLoading = true;\n"
                "            first = true;\n"
                "            endReached[0] = endReached[1] = false;\n"
                "            forwardEndReached[0] = forwardEndReached[1] = false;\n"
                "            cacheEndReached[0] = cacheEndReached[1] = false;\n"
                "            if (chatListView != null) {\n"
                "                chatListView.setEmptyView(null);\n"
                "            }\n"
                "            if (emptyViewContainer != null) {\n"
                "                emptyViewContainer.setVisibility(View.INVISIBLE);\n"
                "            }\n"
                "            showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "            firstLoadMessages();\n"
                "        };\n"
                "        if (immediate) {\n"
                "            trigger.run();\n"
                "        } else {\n"
                "            colgramEmptyRetryRunnable = trigger;\n"
                "            long delayMs = Math.min(4500L, 1200L * Math.max(1, colgramEmptyLoadRetryCount));\n"
                "            AndroidUtilities.runOnUIThread(colgramEmptyRetryRunnable, delayMs);\n"
                "        }\n"
                "    }",
                "    private void colgramCancelEmptyRetry() {\n"
                "        // colgram-cg41-cancel-ninesec-runnable\n"
                "        if (colgramEmptyRetryRunnable != null) {\n"
                "            AndroidUtilities.cancelRunOnUIThread(colgramEmptyRetryRunnable);\n"
                "            colgramEmptyRetryRunnable = null;\n"
                "        }\n"
                "        if (colgramShimmerCapRunnable != null) {\n"
                "            AndroidUtilities.cancelRunOnUIThread(colgramShimmerCapRunnable);\n"
                "            colgramShimmerCapRunnable = null;\n"
                "        }\n"
                "        if (colgramNineSecRunnable != null) {\n"
                "            AndroidUtilities.cancelRunOnUIThread(colgramNineSecRunnable);\n"
                "            colgramNineSecRunnable = null;\n"
                "        }\n"
                "    }\n\n"
                "    private void colgramExitShimmerCap() {\n"
                "        colgramCancelEmptyRetry();\n"
                "        if (finishing || !messages.isEmpty()) {\n"
                "            return;\n"
                "        }\n"
                "        firstLoading = false;\n"
                "        loading = false;\n"
                "        showProgressView(false);\n"
                "        checkDispatchHideSkeletons(true);\n"
                "        if (chatListView != null) {\n"
                "            createEmptyView(false);\n"
                "            chatListView.setEmptyView(emptyViewContainer);\n"
                "        }\n"
                "        if (chatAdapter != null) {\n"
                "            chatAdapter.notifyDataSetChanged(true);\n"
                "        }\n"
                "    }\n\n"
                "    private void colgramScheduleEmptyChatHistoryReload(boolean immediate) {\n"
                "        colgramScheduleEmptyChatHistoryReload(immediate, false);\n"
                "    }\n\n"
                "    private void colgramScheduleEmptyChatHistoryReload(boolean immediate, boolean forceReset) {\n"
                "        // colgram-cg40-safe-empty-reload\n"
                "        colgramCancelEmptyRetry();\n"
                "        if (finishing || forceHistoryEmpty || !messages.isEmpty()\n"
                "                || currentEncryptedChat != null\n"
                "                || (chatMode != 0 && chatMode != MODE_SAVED)) {\n"
                "            return;\n"
                "        }\n"
                "        TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
                "        if (colgramMe != null && colgramMe.bot) {\n"
                "            return;\n"
                "        }\n"
                "        final Runnable trigger = () -> {\n"
                "            colgramEmptyRetryRunnable = null;\n"
                "            // colgram-cg36-chatload-recovery-fields-v2\n"
                "            if (finishing || forceHistoryEmpty || !messages.isEmpty() || getParentActivity() == null || fragmentView == null) {\n"
                "                return;\n"
                "            }\n"
                "            if (!forceReset && !waitingForLoad.isEmpty()) {\n"
                "                return;\n"
                "            }\n"
                "            colgramRetryHistoryOnConnect = false;\n"
                "            getMessagesController().colgramClearServerQueryCooldown(dialog_id, threadMessageId);\n"
                "            if (forceReset) {\n"
                "                try {\n"
                "                    getConnectionsManager().cancelRequestsForGuid(classGuid);\n"
                "                } catch (Throwable ignored) {}\n"
                "                waitingForLoad.clear();\n"
                "            }\n"
                "            firstMessagesLoaded = false;\n"
                "            loading = true;\n"
                "            firstLoading = true;\n"
                "            first = true;\n"
                "            endReached[0] = endReached[1] = false;\n"
                "            forwardEndReached[0] = forwardEndReached[1] = false;\n"
                "            cacheEndReached[0] = cacheEndReached[1] = false;\n"
                "            if (chatListView != null) {\n"
                "                chatListView.setEmptyView(null);\n"
                "            }\n"
                "            if (emptyViewContainer != null) {\n"
                "                emptyViewContainer.setVisibility(View.INVISIBLE);\n"
                "            }\n"
                "            showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "            firstLoadMessages();\n"
                "        };\n"
                "        if (immediate) {\n"
                "            trigger.run();\n"
                "        } else {\n"
                "            colgramEmptyRetryRunnable = trigger;\n"
                "            long delayMs = Math.min(4500L, 1200L * Math.max(1, colgramEmptyLoadRetryCount));\n"
                "            AndroidUtilities.runOnUIThread(colgramEmptyRetryRunnable, delayMs);\n"
                "        }\n"
                "    }",
                "    private void colgramCancelEmptyRetry() {\n"
                "        if (colgramEmptyRetryRunnable != null) {\n"
                "            AndroidUtilities.cancelRunOnUIThread(colgramEmptyRetryRunnable);\n"
                "            colgramEmptyRetryRunnable = null;\n"
                "        }\n"
                "        if (colgramShimmerCapRunnable != null) {\n"
                "            AndroidUtilities.cancelRunOnUIThread(colgramShimmerCapRunnable);\n"
                "            colgramShimmerCapRunnable = null;\n"
                "        }\n"
                "    }\n\n"
                "    private void colgramExitShimmerCap() {\n"
                "        colgramCancelEmptyRetry();\n"
                "        if (finishing || !messages.isEmpty()) {\n"
                "            return;\n"
                "        }\n"
                "        firstLoading = false;\n"
                "        loading = false;\n"
                "        showProgressView(false);\n"
                "        checkDispatchHideSkeletons(true);\n"
                "        if (chatListView != null) {\n"
                "            createEmptyView(false);\n"
                "            chatListView.setEmptyView(emptyViewContainer);\n"
                "        }\n"
                "        if (chatAdapter != null) {\n"
                "            chatAdapter.notifyDataSetChanged(true);\n"
                "        }\n"
                "    }\n\n"
                "    private void colgramScheduleEmptyChatHistoryReload(boolean immediate) {\n"
                "        colgramScheduleEmptyChatHistoryReload(immediate, false);\n"
                "    }\n\n"
                "    private void colgramScheduleEmptyChatHistoryReload(boolean immediate, boolean forceReset) {\n"
                "        // colgram-cg40-safe-empty-reload\n"
                "        colgramCancelEmptyRetry();\n"
                "        if (finishing || forceHistoryEmpty || !messages.isEmpty()\n"
                "                || currentEncryptedChat != null\n"
                "                || (chatMode != 0 && chatMode != MODE_SAVED)) {\n"
                "            return;\n"
                "        }\n"
                "        TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
                "        if (colgramMe != null && colgramMe.bot) {\n"
                "            return;\n"
                "        }\n"
                "        final Runnable trigger = () -> {\n"
                "            colgramEmptyRetryRunnable = null;\n"
                "            // colgram-cg36-chatload-recovery-fields-v2\n"
                "            if (finishing || forceHistoryEmpty || !messages.isEmpty() || getParentActivity() == null || fragmentView == null) {\n"
                "                return;\n"
                "            }\n"
                "            if (!forceReset && !waitingForLoad.isEmpty()) {\n"
                "                return;\n"
                "            }\n"
                "            colgramRetryHistoryOnConnect = false;\n"
                "            getMessagesController().colgramClearServerQueryCooldown(dialog_id);\n"
                "            if (forceReset) {\n"
                "                try {\n"
                "                    getConnectionsManager().cancelRequestsForGuid(classGuid);\n"
                "                } catch (Throwable ignored) {}\n"
                "                waitingForLoad.clear();\n"
                "            }\n"
                "            firstMessagesLoaded = false;\n"
                "            loading = true;\n"
                "            firstLoading = true;\n"
                "            first = true;\n"
                "            endReached[0] = endReached[1] = false;\n"
                "            forwardEndReached[0] = forwardEndReached[1] = false;\n"
                "            cacheEndReached[0] = cacheEndReached[1] = false;\n"
                "            if (chatListView != null) {\n"
                "                chatListView.setEmptyView(null);\n"
                "            }\n"
                "            if (emptyViewContainer != null) {\n"
                "                emptyViewContainer.setVisibility(View.INVISIBLE);\n"
                "            }\n"
                "            showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "            firstLoadMessages();\n"
                "        };\n"
                "        if (immediate) {\n"
                "            trigger.run();\n"
                "        } else {\n"
                "            colgramEmptyRetryRunnable = trigger;\n"
                "            long delayMs = Math.min(4500L, 1200L * Math.max(1, colgramEmptyLoadRetryCount));\n"
                "            AndroidUtilities.runOnUIThread(colgramEmptyRetryRunnable, delayMs);\n"
                "        }\n"
                "    }",
                "    private void colgramCancelEmptyRetry() {\n"
                "        if (colgramEmptyRetryRunnable != null) {\n"
                "            AndroidUtilities.cancelRunOnUIThread(colgramEmptyRetryRunnable);\n"
                "            colgramEmptyRetryRunnable = null;\n"
                "        }\n"
                "    }\n\n"
                "    private void colgramScheduleEmptyChatHistoryReload(boolean immediate) {\n"
                "        colgramCancelEmptyRetry();\n"
                "        if (finishing || forceHistoryEmpty || !messages.isEmpty()\n"
                "                || currentEncryptedChat != null\n"
                "                || (chatMode != 0 && chatMode != MODE_SAVED)) {\n"
                "            return;\n"
                "        }\n"
                "        TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
                "        if (colgramMe != null && colgramMe.bot) {\n"
                "            return;\n"
                "        }\n"
                "        final Runnable trigger = () -> {\n"
                "            colgramEmptyRetryRunnable = null;\n"
                "            // colgram-cg36-chatload-recovery-fields-v2\n"
                "            if (finishing || forceHistoryEmpty || !messages.isEmpty() || getParentActivity() == null || fragmentView == null) {\n"
                "                return;\n"
                "            }\n"
                "            colgramRetryHistoryOnConnect = false;\n"
                "            getMessagesController().colgramClearServerQueryCooldown(dialog_id);\n"
                "            waitingForLoad.clear();\n"
                "            firstMessagesLoaded = false;\n"
                "            loading = true;\n"
                "            firstLoading = true;\n"
                "            first = true;\n"
                "            endReached[0] = endReached[1] = false;\n"
                "            forwardEndReached[0] = forwardEndReached[1] = false;\n"
                "            cacheEndReached[0] = cacheEndReached[1] = false;\n"
                "            if (chatListView != null) {\n"
                "                chatListView.setEmptyView(null);\n"
                "            }\n"
                "            if (emptyViewContainer != null) {\n"
                "                emptyViewContainer.setVisibility(View.INVISIBLE);\n"
                "            }\n"
                "            showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "            firstLoadMessages();\n"
                "        };\n"
                "        if (immediate) {\n"
                "            trigger.run();\n"
                "        } else {\n"
                "            colgramEmptyRetryRunnable = trigger;\n"
                "            long delayMs = Math.min(4500L, 1200L * Math.max(1, colgramEmptyLoadRetryCount));\n"
                "            AndroidUtilities.runOnUIThread(colgramEmptyRetryRunnable, delayMs);\n"
                "        }\n"
                "    }",
                "    private void colgramCancelEmptyRetry() {\n"
                "        if (colgramEmptyRetryRunnable != null) {\n"
                "            AndroidUtilities.cancelRunOnUIThread(colgramEmptyRetryRunnable);\n"
                "            colgramEmptyRetryRunnable = null;\n"
                "        }\n"
                "    }\n\n"
                "    private void colgramScheduleEmptyChatHistoryReload(boolean immediate) {\n"
                "        colgramCancelEmptyRetry();\n"
                "        if (finishing || forceHistoryEmpty || !messages.isEmpty()\n"
                "                || currentEncryptedChat != null\n"
                "                || (chatMode != 0 && chatMode != MODE_SAVED)) {\n"
                "            return;\n"
                "        }\n"
                "        TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
                "        if (colgramMe != null && colgramMe.bot) {\n"
                "            return;\n"
                "        }\n"
                "        final Runnable trigger = () -> {\n"
                "            colgramEmptyRetryRunnable = null;\n"
                "            if (finishing || forceHistoryEmpty || !messages.isEmpty()) {\n"
                "                return;\n"
                "            }\n"
                "            colgramRetryHistoryOnConnect = false;\n"
                "            getMessagesController().colgramClearServerQueryCooldown(dialog_id);\n"
                "            waitingForLoad.clear();\n"
                "            firstMessagesLoaded = false;\n"
                "            loading = true;\n"
                "            firstLoading = true;\n"
                "            first = true;\n"
                "            endReached[0] = endReached[1] = false;\n"
                "            forwardEndReached[0] = forwardEndReached[1] = false;\n"
                "            cacheEndReached[0] = cacheEndReached[1] = false;\n"
                "            if (chatListView != null) {\n"
                "                chatListView.setEmptyView(null);\n"
                "            }\n"
                "            if (emptyViewContainer != null) {\n"
                "                emptyViewContainer.setVisibility(View.INVISIBLE);\n"
                "            }\n"
                "            showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "            firstLoadMessages();\n"
                "        };\n"
                "        if (immediate) {\n"
                "            trigger.run();\n"
                "        } else {\n"
                "            colgramEmptyRetryRunnable = trigger;\n"
                "            long delayMs = Math.min(4500L, 1200L * Math.max(1, colgramEmptyLoadRetryCount));\n"
                "            AndroidUtilities.runOnUIThread(colgramEmptyRetryRunnable, delayMs);\n"
                "        }\n"
                "    }",
            ],
            (
                "    private void colgramHideNewsPreviewCard() {\n"
                "        if (colgramNewsPreviewCard != null) {\n"
                "            try {\n"
                "                if (colgramNewsPreviewCard.getParent() instanceof android.view.ViewGroup) {\n"
                "                    ((android.view.ViewGroup) colgramNewsPreviewCard.getParent()).removeView(colgramNewsPreviewCard);\n"
                "                }\n"
                "            } catch (Throwable ignored) {}\n"
                "            colgramNewsPreviewCard = null;\n"
                "        }\n"
                "        colgramNewsPreviewMessage = null;\n"
                "    }\n\n"
                "    private void colgramCancelEmptyRetry() {\n"
                "        // colgram-cg41-cancel-ninesec-runnable\n"
                "        if (colgramEmptyRetryRunnable != null) {\n"
                "            AndroidUtilities.cancelRunOnUIThread(colgramEmptyRetryRunnable);\n"
                "            colgramEmptyRetryRunnable = null;\n"
                "        }\n"
                "        if (colgramShimmerCapRunnable != null) {\n"
                "            AndroidUtilities.cancelRunOnUIThread(colgramShimmerCapRunnable);\n"
                "            colgramShimmerCapRunnable = null;\n"
                "        }\n"
                "        if (colgramNineSecRunnable != null) {\n"
                "            AndroidUtilities.cancelRunOnUIThread(colgramNineSecRunnable);\n"
                "            colgramNineSecRunnable = null;\n"
                "        }\n"
                "        if (colgramChannelResolveRetryRunnable != null) {\n"
                "            AndroidUtilities.cancelRunOnUIThread(colgramChannelResolveRetryRunnable);\n"
                "            colgramChannelResolveRetryRunnable = null;\n"
                "        }\n"
                "    }\n\n"
                "    private void colgramExitShimmerCap() {\n"
                "        colgramCancelEmptyRetry();\n"
                "        colgramAwaitingChannelAccessHash = false;\n"
                "        colgramRetryChannelResolveOnConnect = false;\n"
                "        colgramHideNewsPreviewCard();\n"
                "        if (finishing || !messages.isEmpty()) {\n"
                "            return;\n"
                "        }\n"
                "        firstLoading = false;\n"
                "        loading = false;\n"
                "        showProgressView(false);\n"
                "        checkDispatchHideSkeletons(true);\n"
                "        if (chatListView != null) {\n"
                "            createEmptyView(false);\n"
                "            chatListView.setEmptyView(emptyViewContainer);\n"
                "        }\n"
                "        if (chatAdapter != null) {\n"
                "            chatAdapter.notifyDataSetChanged(true);\n"
                "        }\n"
                "    }\n\n"
                "    private void colgramScheduleEmptyChatHistoryReload(boolean immediate) {\n"
                "        colgramScheduleEmptyChatHistoryReload(immediate, false);\n"
                "    }\n\n"
                "    private void colgramScheduleEmptyChatHistoryReload(boolean immediate, boolean forceReset) {\n"
                "        // colgram-cg40-safe-empty-reload\n"
                "        // colgram-cg42-force-reset-rotate-guid\n"
                "        // colgram-cg46-force-reset-resolve-unlock\n"
                "        colgramCancelEmptyRetry();\n"
                "        if (finishing || forceHistoryEmpty || !messages.isEmpty()\n"
                "                || currentEncryptedChat != null\n"
                "                || (chatMode != 0 && chatMode != MODE_SAVED)) {\n"
                "            return;\n"
                "        }\n"
                "        TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
                "        if (colgramMe != null && colgramMe.bot) {\n"
                "            return;\n"
                "        }\n"
                "        final Runnable trigger = () -> {\n"
                "            colgramEmptyRetryRunnable = null;\n"
                "            // colgram-cg36-chatload-recovery-fields-v2\n"
                "            if (finishing || forceHistoryEmpty || !messages.isEmpty() || getParentActivity() == null || fragmentView == null) {\n"
                "                return;\n"
                "            }\n"
                "            if (!forceReset && !waitingForLoad.isEmpty()) {\n"
                "                return;\n"
                "            }\n"
                "            colgramRetryHistoryOnConnect = false;\n"
                "            getMessagesController().colgramClearServerQueryCooldown(dialog_id, threadMessageId);\n"
                "            if (forceReset) {\n"
                "                try {\n"
                "                    getConnectionsManager().cancelRequestsForGuid(classGuid);\n"
                "                } catch (Throwable ignored) {}\n"
                "                try {\n"
                "                    getMessagesStorage().cancelTasksForGuid(classGuid);\n"
                "                } catch (Throwable ignored) {}\n"
                "                classGuid = ConnectionsManager.generateClassGuid();\n"
                "                historyPreloaded = false;\n"
                "                colgramCacheAroundServerDispatched = false;\n"
                "                if (colgramChannelResolveRetryRunnable != null) {\n"
                "                    AndroidUtilities.cancelRunOnUIThread(colgramChannelResolveRetryRunnable);\n"
                "                    colgramChannelResolveRetryRunnable = null;\n"
                "                }\n"
                "                colgramChannelResolveInFlight = false;\n"
                "                colgramChannelResolveGen++;\n"
                "                if (colgramEmptyLoadRetryCount >= 1 && startLoadFromMessageId != 0) {\n"
                "                    startLoadFromMessageId = 0;\n"
                "                    showScrollToMessageError = false;\n"
                "                }\n"
                "                waitingForLoad.clear();\n"
                "            }\n"
                "            historyPreloaded = false;\n"
                "            firstMessagesLoaded = false;\n"
                "            loading = true;\n"
                "            firstLoading = true;\n"
                "            first = true;\n"
                "            endReached[0] = endReached[1] = false;\n"
                "            forwardEndReached[0] = forwardEndReached[1] = false;\n"
                "            cacheEndReached[0] = cacheEndReached[1] = false;\n"
                "            if (chatListView != null) {\n"
                "                chatListView.setEmptyView(null);\n"
                "            }\n"
                "            if (emptyViewContainer != null) {\n"
                "                emptyViewContainer.setVisibility(View.INVISIBLE);\n"
                "            }\n"
                "            showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "            firstLoadMessages();\n"
                "        };\n"
                "        if (immediate) {\n"
                "            trigger.run();\n"
                "        } else {\n"
                "            colgramEmptyRetryRunnable = trigger;\n"
                "            long delayMs = Math.min(4500L, 1200L * Math.max(1, colgramEmptyLoadRetryCount));\n"
                "            AndroidUtilities.runOnUIThread(colgramEmptyRetryRunnable, delayMs);\n"
                "        }\n"
                "    }"
            ),
            "ChatActivity rotate classGuid, cancel storage tasks, unlock resolveInFlight+gen, reset historyPreloaded & drop stale msgId on forceReset reload (CG40+CG41+CG42+CG46)",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg46-force-reset-resolve-unlock",
        )
    else:
        changed |= _patch_eol_variants(
            path,
            [
                "    private boolean waitingForGetDifference;\n"
                "    private int initialMessagesSize;",
            ],
            (
                "    private boolean waitingForGetDifference;\n"
                "    // colgram-cg36-chatload-recovery-fields\n"
                "    // colgram-cg40-chatload-recovery-fields-v3\n"
                "    // colgram-cg41-ninesec-runnable-field\n"
                "    // colgram-cg42-cache-around-field\n"
                "    // colgram-cg46-channel-resolve-fields\n"
                "    // colgram-cg46-channel-resolve-fields-v2\n"
                "    private boolean colgramRetryHistoryOnConnect;\n"
                "    private boolean colgramAroundFallbackTried;\n"
                "    private boolean colgramCacheAroundServerDispatched;\n"
                "    private volatile boolean colgramAwaitingChannelAccessHash;\n"
                "    private boolean colgramRetryChannelResolveOnConnect;\n"
                "    private boolean colgramChannelResolveInFlight;\n"
                "    private boolean colgramForceNetworkResolve;\n"
                "    private int colgramChannelResolveGen;\n"
                "    private int colgramChannelResolveRetryCount;\n"
                "    private Runnable colgramChannelResolveRetryRunnable;\n"
                "    private String colgramPendingChannelUsername;\n"
                "    private MessageObject colgramNewsPreviewMessage;\n"
                "    private View colgramNewsPreviewCard;\n"
                "    private int colgramEmptyLoadRetryCount;\n"
                "    private int colgramHealthyRxDeferCount;\n"
                "    private long colgramShimmerStartElapsedMs;\n"
                "    private long colgramLastConnectRetryMs;\n"
                "    private Runnable colgramEmptyRetryRunnable;\n"
                "    private Runnable colgramShimmerCapRunnable;\n"
                "    private Runnable colgramNineSecRunnable;\n"
                "    private int initialMessagesSize;\n\n"
                "    private static boolean colgramIsPermanentHistoryError(TLRPC.TL_error err) {\n"
                "        if (err == null || TextUtils.isEmpty(err.text)) {\n"
                "            return false;\n"
                "        }\n"
                "        String t = err.text;\n"
                "        return \"CHANNEL_PRIVATE\".equals(t)\n"
                "                || \"CHANNEL_INVALID\".equals(t)\n"
                "                || \"CHANNEL_PUBLIC_GROUP_NA\".equals(t)\n"
                "                || \"USER_BANNED_IN_CHANNEL\".equals(t)\n"
                "                || \"PEER_ID_INVALID\".equals(t)\n"
                "                || \"CHAT_ID_INVALID\".equals(t)\n"
                "                || \"USER_ID_INVALID\".equals(t)\n"
                "                || \"INPUT_USER_DEACTIVATED\".equals(t)\n"
                "                || \"BOT_METHOD_INVALID\".equals(t)\n"
                "                || \"FROZEN_METHOD_INVALID\".equals(t)\n"
                "                || \"MSG_ID_INVALID\".equals(t)\n"
                "                || \"CHANNEL_MONOFORUM_UNSUPPORTED\".equals(t);\n"
                "    }\n\n"
                "    private void colgramHideNewsPreviewCard() {\n"
                "        if (colgramNewsPreviewCard != null) {\n"
                "            try {\n"
                "                if (colgramNewsPreviewCard.getParent() instanceof android.view.ViewGroup) {\n"
                "                    ((android.view.ViewGroup) colgramNewsPreviewCard.getParent()).removeView(colgramNewsPreviewCard);\n"
                "                }\n"
                "            } catch (Throwable ignored) {}\n"
                "            colgramNewsPreviewCard = null;\n"
                "        }\n"
                "        colgramNewsPreviewMessage = null;\n"
                "    }\n\n"
                "    private void colgramCancelEmptyRetry() {\n"
                "        // colgram-cg41-cancel-ninesec-runnable\n"
                "        if (colgramEmptyRetryRunnable != null) {\n"
                "            AndroidUtilities.cancelRunOnUIThread(colgramEmptyRetryRunnable);\n"
                "            colgramEmptyRetryRunnable = null;\n"
                "        }\n"
                "        if (colgramShimmerCapRunnable != null) {\n"
                "            AndroidUtilities.cancelRunOnUIThread(colgramShimmerCapRunnable);\n"
                "            colgramShimmerCapRunnable = null;\n"
                "        }\n"
                "        if (colgramNineSecRunnable != null) {\n"
                "            AndroidUtilities.cancelRunOnUIThread(colgramNineSecRunnable);\n"
                "            colgramNineSecRunnable = null;\n"
                "        }\n"
                "        if (colgramChannelResolveRetryRunnable != null) {\n"
                "            AndroidUtilities.cancelRunOnUIThread(colgramChannelResolveRetryRunnable);\n"
                "            colgramChannelResolveRetryRunnable = null;\n"
                "        }\n"
                "    }\n\n"
                "    private void colgramExitShimmerCap() {\n"
                "        colgramCancelEmptyRetry();\n"
                "        colgramAwaitingChannelAccessHash = false;\n"
                "        colgramRetryChannelResolveOnConnect = false;\n"
                "        colgramHideNewsPreviewCard();\n"
                "        if (finishing || !messages.isEmpty()) {\n"
                "            return;\n"
                "        }\n"
                "        firstLoading = false;\n"
                "        loading = false;\n"
                "        showProgressView(false);\n"
                "        checkDispatchHideSkeletons(true);\n"
                "        if (chatListView != null) {\n"
                "            createEmptyView(false);\n"
                "            chatListView.setEmptyView(emptyViewContainer);\n"
                "        }\n"
                "        if (chatAdapter != null) {\n"
                "            chatAdapter.notifyDataSetChanged(true);\n"
                "        }\n"
                "    }\n\n"
                "    private void colgramScheduleEmptyChatHistoryReload(boolean immediate) {\n"
                "        colgramScheduleEmptyChatHistoryReload(immediate, false);\n"
                "    }\n\n"
                "    private void colgramScheduleEmptyChatHistoryReload(boolean immediate, boolean forceReset) {\n"
                "        // colgram-cg40-safe-empty-reload\n"
                "        // colgram-cg42-force-reset-rotate-guid\n"
                "        // colgram-cg46-force-reset-resolve-unlock\n"
                "        colgramCancelEmptyRetry();\n"
                "        if (finishing || forceHistoryEmpty || !messages.isEmpty()\n"
                "                || currentEncryptedChat != null\n"
                "                || (chatMode != 0 && chatMode != MODE_SAVED)) {\n"
                "            return;\n"
                "        }\n"
                "        TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
                "        if (colgramMe != null && colgramMe.bot) {\n"
                "            return;\n"
                "        }\n"
                "        final Runnable trigger = () -> {\n"
                "            colgramEmptyRetryRunnable = null;\n"
                "            // colgram-cg36-chatload-recovery-fields-v2\n"
                "            if (finishing || forceHistoryEmpty || !messages.isEmpty() || getParentActivity() == null || fragmentView == null) {\n"
                "                return;\n"
                "            }\n"
                "            if (!forceReset && !waitingForLoad.isEmpty()) {\n"
                "                return;\n"
                "            }\n"
                "            colgramRetryHistoryOnConnect = false;\n"
                "            getMessagesController().colgramClearServerQueryCooldown(dialog_id, threadMessageId);\n"
                "            if (forceReset) {\n"
                "                try {\n"
                "                    getConnectionsManager().cancelRequestsForGuid(classGuid);\n"
                "                } catch (Throwable ignored) {}\n"
                "                try {\n"
                "                    getMessagesStorage().cancelTasksForGuid(classGuid);\n"
                "                } catch (Throwable ignored) {}\n"
                "                classGuid = ConnectionsManager.generateClassGuid();\n"
                "                historyPreloaded = false;\n"
                "                colgramCacheAroundServerDispatched = false;\n"
                "                if (colgramChannelResolveRetryRunnable != null) {\n"
                "                    AndroidUtilities.cancelRunOnUIThread(colgramChannelResolveRetryRunnable);\n"
                "                    colgramChannelResolveRetryRunnable = null;\n"
                "                }\n"
                "                colgramChannelResolveInFlight = false;\n"
                "                colgramChannelResolveGen++;\n"
                "                if (colgramEmptyLoadRetryCount >= 1 && startLoadFromMessageId != 0) {\n"
                "                    startLoadFromMessageId = 0;\n"
                "                    showScrollToMessageError = false;\n"
                "                }\n"
                "                waitingForLoad.clear();\n"
                "            }\n"
                "            historyPreloaded = false;\n"
                "            firstMessagesLoaded = false;\n"
                "            loading = true;\n"
                "            firstLoading = true;\n"
                "            first = true;\n"
                "            endReached[0] = endReached[1] = false;\n"
                "            forwardEndReached[0] = forwardEndReached[1] = false;\n"
                "            cacheEndReached[0] = cacheEndReached[1] = false;\n"
                "            if (chatListView != null) {\n"
                "                chatListView.setEmptyView(null);\n"
                "            }\n"
                "            if (emptyViewContainer != null) {\n"
                "                emptyViewContainer.setVisibility(View.INVISIBLE);\n"
                "            }\n"
                "            showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "            firstLoadMessages();\n"
                "        };\n"
                "        if (immediate) {\n"
                "            trigger.run();\n"
                "        } else {\n"
                "            colgramEmptyRetryRunnable = trigger;\n"
                "            long delayMs = Math.min(4500L, 1200L * Math.max(1, colgramEmptyLoadRetryCount));\n"
                "            AndroidUtilities.runOnUIThread(colgramEmptyRetryRunnable, delayMs);\n"
                "        }\n"
                "    }"
            ),
            "ChatActivity add empty-chat history load recovery helpers (CG36+CG40+CG41+CG42+CG46)",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg46-force-reset-resolve-unlock",
        )

    # 1b. CG43: In ChatActivity.onFragmentCreate(), hydrate userInfo synchronously from memory cache
    #     and dispatch firstLoadMessages() BEFORE queuing loadBotKeyboard / loadPeerSettings / loadUserInfo
    #     (and before loadBotInfo), so chat history isn't serialized behind auxiliary user-info RPCs.
    changed |= _patch_eol_variants(
        path,
        [
            "        if (isThreadChat() && !isTopic) {\n"
            "            if (highlightMessageId == startLoadFromMessageId) {\n"
            "                needSelectFromMessageId = true;\n"
            "            }\n"
            "        } else {\n"
            "            getMessagesController().setLastCreatedDialogId(dialog_id, chatMode == MODE_SCHEDULED, true);\n"
            "            if (chatMode == 0 || chatMode == MODE_SAVED) {\n"
            "                if (currentEncryptedChat == null) {\n"
            "                    getMediaDataController().loadBotKeyboard(MessagesStorage.TopicKey.of(dialog_id, getTopicId()));\n"
            "                }\n"
            "                getMessagesController().loadPeerSettings(currentUser, currentChat);\n"
            "\n"
            "                if (startLoadFromMessageId == 0) {\n"
            "                    SharedPreferences sharedPreferences = MessagesController.getNotificationsSettings(currentAccount);\n"
            "                    int messageId = sharedPreferences.getInt(\"diditem\" + NotificationsController.getSharedPrefKey(dialog_id, getTopicId()), 0);\n"
            "                    if (messageId != 0) {\n"
            "                        wasManualScroll = true;\n"
            "                        loadingFromOldPosition = true;\n"
            "                        startLoadFromMessageOffset = sharedPreferences.getInt(\"diditemo\" + NotificationsController.getSharedPrefKey(dialog_id, getTopicId()), 0);\n"
            "                        startLoadFromMessageId = messageId;\n"
            "                    }\n"
            "                } else {\n"
            "                    showScrollToMessageError = true;\n"
            "                    needSelectFromMessageId = true;\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "\n"
            "        loadInfo = false;\n"
            "        if (currentChat != null) {\n"
            "            chatInfo = getMessagesController().getChatFull(currentChat.id);\n"
            "            groupCall = getMessagesController().getGroupCall(currentChat.id, true);\n"
            "            if (ChatObject.isChannel(currentChat) && !getMessagesController().isChannelAdminsLoaded(currentChat.id) && !ChatObject.isMonoForum(currentChat)) {\n"
            "                getMessagesController().loadChannelAdmins(currentChat.id, true);\n"
            "            }\n"
            "            fillInviterId(false);\n"
            "            if (chatMode != MODE_PINNED) {\n"
            "                getMessagesStorage().loadChatInfo(currentChat.id, ChatObject.isChannel(currentChat), null, true, false, startLoadFromMessageId);\n"
            "            }\n"
            "            if (chatMode == 0 && chatInfo != null && ChatObject.isChannel(currentChat) && chatInfo.migrated_from_chat_id != 0 && !isThreadChat()) {\n"
            "                mergeDialogId = -chatInfo.migrated_from_chat_id;\n"
            "                maxMessageId[1] = chatInfo.migrated_from_max_id;\n"
            "            }\n"
            "            loadInfo = chatInfo == null;\n"
            "            checkGroupCallJoin(false);\n"
            "            gotChatInfo();\n"
            "        } else if (currentUser != null) {\n"
            "            if (chatMode != MODE_PINNED) {\n"
            "                getMessagesController().loadUserInfo(currentUser, true, classGuid, startLoadFromMessageId);\n"
            "            }\n"
            "            loadInfo = userInfo == null;\n"
            "        }\n"
            "\n"
            "        if (forceHistoryEmpty) {\n"
            "            endReached[0] = endReached[1] = true;\n"
            "            forwardEndReached[0] = forwardEndReached[1] = true;\n"
            "            firstLoading = false;\n"
            "            loading = false;\n"
            "            checkDispatchHideSkeletons(false);\n"
            "        }\n"
            "        if (chatMode != MODE_PINNED && !forceHistoryEmpty) {\n"
            "            if (SharedConfig.deviceIsHigh()) {\n"
            "                initialMessagesSize = (isThreadChat() && !isTopic) ? 30 : 25;\n"
            "            } else {\n"
            "                initialMessagesSize = (isThreadChat() && !isTopic) ? 20 : 15;\n"
            "            }\n"
            "            if (!waitingForGetDifference) {\n"
            "                firstLoadMessages();\n"
            "            }\n"
            "        }",
            (
                "        boolean colgramPendingAuxLoads = false;\n"
                "        if (isThreadChat() && !isTopic) {\n"
                "            if (highlightMessageId == startLoadFromMessageId) {\n"
                "                needSelectFromMessageId = true;\n"
                "            }\n"
                "        } else {\n"
                "            getMessagesController().setLastCreatedDialogId(dialog_id, chatMode == MODE_SCHEDULED, true);\n"
                "            if (chatMode == 0 || chatMode == MODE_SAVED) {\n"
                "                colgramPendingAuxLoads = true;\n"
                "\n"
                "                if (startLoadFromMessageId == 0) {\n"
                "                    SharedPreferences sharedPreferences = MessagesController.getNotificationsSettings(currentAccount);\n"
                "                    int messageId = sharedPreferences.getInt(\"diditem\" + NotificationsController.getSharedPrefKey(dialog_id, getTopicId()), 0);\n"
                "                    if (messageId != 0) {\n"
                "                        wasManualScroll = true;\n"
                "                        loadingFromOldPosition = true;\n"
                "                        startLoadFromMessageOffset = sharedPreferences.getInt(\"diditemo\" + NotificationsController.getSharedPrefKey(dialog_id, getTopicId()), 0);\n"
                "                        startLoadFromMessageId = messageId;\n"
                "                    }\n"
                "                } else {\n"
                "                    showScrollToMessageError = true;\n"
                "                    needSelectFromMessageId = true;\n"
                "                }\n"
                "            }\n"
                "        }\n"
                "\n"
                "        final int colgramInitStartLoadMsgId = startLoadFromMessageId;\n"
                "        loadInfo = false;\n"
                "        if (currentChat != null) {\n"
                "            chatInfo = getMessagesController().getChatFull(currentChat.id);\n"
                "            groupCall = getMessagesController().getGroupCall(currentChat.id, true);\n"
                "            if (ChatObject.isChannel(currentChat) && !getMessagesController().isChannelAdminsLoaded(currentChat.id) && !ChatObject.isMonoForum(currentChat)) {\n"
                "                getMessagesController().loadChannelAdmins(currentChat.id, true);\n"
                "            }\n"
                "            fillInviterId(false);\n"
                "            if (chatMode != MODE_PINNED) {\n"
                "                getMessagesStorage().loadChatInfo(currentChat.id, ChatObject.isChannel(currentChat), null, true, false, startLoadFromMessageId);\n"
                "            }\n"
                "            if (chatMode == 0 && chatInfo != null && ChatObject.isChannel(currentChat) && chatInfo.migrated_from_chat_id != 0 && !isThreadChat()) {\n"
                "                mergeDialogId = -chatInfo.migrated_from_chat_id;\n"
                "                maxMessageId[1] = chatInfo.migrated_from_max_id;\n"
                "            }\n"
                "            loadInfo = chatInfo == null;\n"
                "            checkGroupCallJoin(false);\n"
                "            gotChatInfo();\n"
                "        } else if (currentUser != null) {\n"
                "            // colgram-cg43-history-first-user-chat\n"
                "            userInfo = getMessagesController().getUserFull(currentUser.id);\n"
                "            loadInfo = userInfo == null;\n"
                "        }\n"
                "\n"
                "        if (forceHistoryEmpty) {\n"
                "            endReached[0] = endReached[1] = true;\n"
                "            forwardEndReached[0] = forwardEndReached[1] = true;\n"
                "            firstLoading = false;\n"
                "            loading = false;\n"
                "            checkDispatchHideSkeletons(false);\n"
                "        }\n"
                "        if (chatMode != MODE_PINNED && !forceHistoryEmpty) {\n"
                "            if (SharedConfig.deviceIsHigh()) {\n"
                "                initialMessagesSize = (isThreadChat() && !isTopic) ? 30 : 25;\n"
                "            } else {\n"
                "                initialMessagesSize = (isThreadChat() && !isTopic) ? 20 : 15;\n"
                "            }\n"
                "            if (!waitingForGetDifference) {\n"
                "                firstLoadMessages();\n"
                "            }\n"
                "        }\n"
                "        if (colgramPendingAuxLoads) {\n"
                "            if (currentEncryptedChat == null) {\n"
                "                getMediaDataController().loadBotKeyboard(MessagesStorage.TopicKey.of(dialog_id, getTopicId()));\n"
                "            }\n"
                "            getMessagesController().loadPeerSettings(currentUser, currentChat);\n"
                "        }\n"
                "        if (currentChat == null && currentUser != null && chatMode != MODE_PINNED) {\n"
                "            getMessagesController().loadUserInfo(currentUser, true, classGuid, colgramInitStartLoadMsgId);\n"
                "        }"
            ),
        ],
        (
            "        boolean colgramPendingAuxLoads = false;\n"
            "        if (isThreadChat() && !isTopic) {\n"
            "            if (highlightMessageId == startLoadFromMessageId) {\n"
            "                needSelectFromMessageId = true;\n"
            "            }\n"
            "        } else {\n"
            "            getMessagesController().setLastCreatedDialogId(dialog_id, chatMode == MODE_SCHEDULED, true);\n"
            "            if (chatMode == 0 || chatMode == MODE_SAVED) {\n"
            "                colgramPendingAuxLoads = true;\n"
            "\n"
            "                if (startLoadFromMessageId == 0) {\n"
            "                    SharedPreferences sharedPreferences = MessagesController.getNotificationsSettings(currentAccount);\n"
            "                    int messageId = sharedPreferences.getInt(\"diditem\" + NotificationsController.getSharedPrefKey(dialog_id, getTopicId()), 0);\n"
            "                    if (messageId != 0) {\n"
            "                        wasManualScroll = true;\n"
            "                        loadingFromOldPosition = true;\n"
            "                        startLoadFromMessageOffset = sharedPreferences.getInt(\"diditemo\" + NotificationsController.getSharedPrefKey(dialog_id, getTopicId()), 0);\n"
            "                        startLoadFromMessageId = messageId;\n"
            "                    }\n"
            "                } else {\n"
            "                    showScrollToMessageError = true;\n"
            "                    needSelectFromMessageId = true;\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "\n"
            "        final int colgramInitStartLoadMsgId = startLoadFromMessageId;\n"
            "        // colgram-cg46-defer-aux-rpcs\n"
            "        boolean colgramDeferAdmins = false;\n"
            "        loadInfo = false;\n"
            "        if (currentChat != null) {\n"
            "            chatInfo = colgramAwaitingChannelAccessHash ? null : getMessagesController().getChatFull(currentChat.id);\n"
            "            groupCall = colgramAwaitingChannelAccessHash ? null : getMessagesController().getGroupCall(currentChat.id, true);\n"
            "            colgramDeferAdmins = !colgramAwaitingChannelAccessHash && ChatObject.isChannel(currentChat) && !getMessagesController().isChannelAdminsLoaded(currentChat.id) && !ChatObject.isMonoForum(currentChat);\n"
            "            fillInviterId(false);\n"
            "            if (chatMode != MODE_PINNED && !colgramAwaitingChannelAccessHash) {\n"
            "                getMessagesStorage().loadChatInfo(currentChat.id, ChatObject.isChannel(currentChat), null, true, false, startLoadFromMessageId);\n"
            "            }\n"
            "            if (chatMode == 0 && chatInfo != null && ChatObject.isChannel(currentChat) && chatInfo.migrated_from_chat_id != 0 && !isThreadChat()) {\n"
            "                mergeDialogId = -chatInfo.migrated_from_chat_id;\n"
            "                maxMessageId[1] = chatInfo.migrated_from_max_id;\n"
            "            }\n"
            "            loadInfo = chatInfo == null;\n"
            "            checkGroupCallJoin(false);\n"
            "            gotChatInfo();\n"
            "        } else if (currentUser != null) {\n"
            "            // colgram-cg43-history-first-user-chat\n"
            "            userInfo = getMessagesController().getUserFull(currentUser.id);\n"
            "            loadInfo = userInfo == null;\n"
            "        }\n"
            "\n"
            "        if (forceHistoryEmpty) {\n"
            "            endReached[0] = endReached[1] = true;\n"
            "            forwardEndReached[0] = forwardEndReached[1] = true;\n"
            "            firstLoading = false;\n"
            "            loading = false;\n"
            "            checkDispatchHideSkeletons(false);\n"
            "        }\n"
            "        if (chatMode != MODE_PINNED && !forceHistoryEmpty) {\n"
            "            if (SharedConfig.deviceIsHigh()) {\n"
            "                initialMessagesSize = (isThreadChat() && !isTopic) ? 30 : 25;\n"
            "            } else {\n"
            "                initialMessagesSize = (isThreadChat() && !isTopic) ? 20 : 15;\n"
            "            }\n"
            "            if (!waitingForGetDifference) {\n"
            "                firstLoadMessages();\n"
            "            }\n"
            "        }\n"
            "        if (colgramPendingAuxLoads || colgramDeferAdmins) {\n"
            "            // colgram-cg46-defer-aux-rpcs-post\n"
            "            final boolean colgramShouldDeferAdmins = colgramDeferAdmins;\n"
            "            final boolean colgramShouldAux = colgramPendingAuxLoads;\n"
            "            AndroidUtilities.runOnUIThread(() -> {\n"
            "                if (finishing || getParentActivity() == null) {\n"
            "                    return;\n"
            "                }\n"
            "                if (colgramShouldDeferAdmins && currentChat != null && !colgramAwaitingChannelAccessHash) {\n"
            "                    getMessagesController().loadChannelAdmins(currentChat.id, true);\n"
            "                }\n"
            "                if (colgramShouldAux) {\n"
            "                    if (currentEncryptedChat == null) {\n"
            "                        getMediaDataController().loadBotKeyboard(MessagesStorage.TopicKey.of(dialog_id, getTopicId()));\n"
            "                    }\n"
            "                    if (!colgramAwaitingChannelAccessHash) {\n"
            "                        getMessagesController().loadPeerSettings(currentUser, currentChat);\n"
            "                    }\n"
            "                }\n"
            "            }, 150L);\n"
            "        }\n"
            "        if (currentChat == null && currentUser != null && chatMode != MODE_PINNED) {\n"
            "            getMessagesController().loadUserInfo(currentUser, true, classGuid, colgramInitStartLoadMsgId);\n"
            "        }"
        ),
        "ChatActivity.onFragmentCreate hydrate userInfo synchronously and defer auxiliary loads 150ms after firstLoadMessages (CG43+CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-defer-aux-rpcs-post",
    )

    # 1b2. CG45: Stop blocking firstLoadMessages() behind waitingForGetDifference = true for unjoined channels,
    #      and eliminate synchronous UI-thread CountDownLatch.await() when chatId dialog metadata exists.
    changed |= _patch_eol_variants(
        path,
        [
            (
                "        if (chatId != 0) {\n"
                "            currentChat = getMessagesController().getChat(chatId);\n"
                "            if (currentChat == null) {\n"
                "                final CountDownLatch countDownLatch = new CountDownLatch(1);\n"
                "                final MessagesStorage messagesStorage = getMessagesStorage();\n"
                "                messagesStorage.getStorageQueue().postRunnable(() -> {\n"
                "                    currentChat = messagesStorage.getChat(chatId);\n"
                "                    countDownLatch.countDown();\n"
                "                });\n"
                "                try {\n"
                "                    countDownLatch.await();\n"
                "                } catch (Exception e) {\n"
                "                    FileLog.e(e);\n"
                "                }\n"
                "                if (currentChat != null) {\n"
                "                    getMessagesController().putChat(currentChat, true);\n"
                "                } else {\n"
                "                    return false;\n"
                "                }\n"
                "            }\n"
                "            if (ChatObject.isMonoForum(currentChat)) {\n"
                "                chatMode = MODE_SUGGESTIONS;\n"
                "                isSubscriberSuggestions = !ChatObject.canManageMonoForum(currentAccount, currentChat);\n"
                "            }\n"
                "            dialog_id = -chatId;\n"
                "            if (ChatObject.isChannel(currentChat)) {\n"
                "                if (ChatObject.isNotInChat(currentChat) && !ChatObject.isMonoForum(currentChat) && !isThreadChat() && !isInScheduleMode()) {\n"
                "                    waitingForGetDifference = true;\n"
                "                    getMessagesController().startShortPoll(currentChat, classGuid, false, isGettingDifference -> {\n"
                "                        waitingForGetDifference = isGettingDifference;\n"
                "                        if (!waitingForGetDifference) {\n"
                "                            firstLoadMessages();\n"
                "                        }\n"
                "                    });\n"
                "                } else {\n"
                "                    getMessagesController().startShortPoll(currentChat, classGuid, false);\n"
                "                }\n"
                "            }"
            ),
            (
                "        if (chatId != 0) {\n"
                "            boolean colgramDeferredChatPoll = false;\n"
                "            currentChat = getMessagesController().getChat(chatId);\n"
                "            if (currentChat == null) {\n"
                "                // colgram-cg45-no-ui-latch-chat\n"
                "                final MessagesStorage messagesStorage = getMessagesStorage();\n"
                "                final TLRPC.Dialog colgramChatDlg = getMessagesController().dialogs_dict.get(-chatId);\n"
                "                if (colgramChatDlg != null) {\n"
                "                    final TLRPC.Chat colgramFallbackChat;\n"
                "                    if (colgramChatDlg.peer instanceof TLRPC.TL_peerChannel) {\n"
                "                        TLRPC.TL_channel colgramCh = new TLRPC.TL_channel();\n"
                "                        colgramCh.broadcast = true;\n"
                "                        colgramFallbackChat = colgramCh;\n"
                "                    } else {\n"
                "                        colgramFallbackChat = new TLRPC.TL_chat();\n"
                "                    }\n"
                "                    colgramFallbackChat.id = chatId;\n"
                "                    colgramFallbackChat.title = \"\";\n"
                "                    currentChat = colgramFallbackChat;\n"
                "                    getMessagesController().putChat(colgramFallbackChat, true);\n"
                "                    colgramDeferredChatPoll = true;\n"
                "                    messagesStorage.getStorageQueue().postRunnable(() -> {\n"
                "                        final TLRPC.Chat dbChat = messagesStorage.getChat(chatId);\n"
                "                        if (dbChat != null) {\n"
                "                            getMessagesController().putChat(dbChat, false);\n"
                "                            AndroidUtilities.runOnUIThread(() -> {\n"
                "                                if (finishing || currentChat != colgramFallbackChat) {\n"
                "                                    return;\n"
                "                                }\n"
                "                                currentChat = dbChat;\n"
                "                                if (ChatObject.isMonoForum(dbChat)) {\n"
                "                                    chatMode = MODE_SUGGESTIONS;\n"
                "                                    isSubscriberSuggestions = !ChatObject.canManageMonoForum(currentAccount, dbChat);\n"
                "                                }\n"
                "                                if (chatMode != MODE_PINNED) {\n"
                "                                    getMessagesStorage().loadChatInfo(dbChat.id, ChatObject.isChannel(dbChat), null, true, false, startLoadFromMessageId);\n"
                "                                }\n"
                "                                if (ChatObject.isChannel(dbChat)) {\n"
                "                                    if (!getMessagesController().isChannelAdminsLoaded(dbChat.id) && !ChatObject.isMonoForum(dbChat)) {\n"
                "                                        getMessagesController().loadChannelAdmins(dbChat.id, true);\n"
                "                                    }\n"
                "                                    getMessagesController().startShortPoll(dbChat, classGuid, false);\n"
                "                                }\n"
                "                                checkGroupCallJoin(false);\n"
                "                                gotChatInfo();\n"
                "                                if (fragmentView != null) {\n"
                "                                    updateTitle(false);\n"
                "                                    updateBottomOverlay();\n"
                "                                }\n"
                "                                getNotificationCenter().postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_NAME | MessagesController.UPDATE_MASK_AVATAR | MessagesController.UPDATE_MASK_CHAT_MEMBERS | MessagesController.UPDATE_MASK_CHAT);\n"
                "                            });\n"
                "                        }\n"
                "                    });\n"
                "                } else {\n"
                "                    final CountDownLatch countDownLatch = new CountDownLatch(1);\n"
                "                    messagesStorage.getStorageQueue().postRunnable(() -> {\n"
                "                        currentChat = messagesStorage.getChat(chatId);\n"
                "                        countDownLatch.countDown();\n"
                "                    });\n"
                "                    try {\n"
                "                        countDownLatch.await();\n"
                "                    } catch (Exception e) {\n"
                "                        FileLog.e(e);\n"
                "                    }\n"
                "                    if (currentChat != null) {\n"
                "                        getMessagesController().putChat(currentChat, true);\n"
                "                    } else {\n"
                "                        return false;\n"
                "                    }\n"
                "                }\n"
                "            }\n"
                "            if (ChatObject.isMonoForum(currentChat)) {\n"
                "                chatMode = MODE_SUGGESTIONS;\n"
                "                isSubscriberSuggestions = !ChatObject.canManageMonoForum(currentAccount, currentChat);\n"
                "            }\n"
                "            dialog_id = -chatId;\n"
                "            if (ChatObject.isChannel(currentChat) && !colgramDeferredChatPoll) {\n"
                "                // colgram-cg45-unblock-unjoined-channel-load\n"
                "                getMessagesController().startShortPoll(currentChat, classGuid, false);\n"
                "            }"
            ),
        ],
        (
            "        if (chatId != 0) {\n"
            "            boolean colgramDeferredChatPoll = false;\n"
            "            currentChat = getMessagesController().getChat(chatId);\n"
            "            colgramPendingChannelUsername = arguments.getString(\"colgram_channel_username\");\n"
            "            if (currentChat == null || currentChat.min || (ChatObject.isChannel(currentChat) && currentChat.access_hash == 0)) {\n"
            "                // colgram-cg46-safe-channel-resolve\n"
            "                final TLRPC.Chat colgramDisplayStub;\n"
            "                if (currentChat != null) {\n"
            "                    colgramDisplayStub = currentChat;\n"
            "                } else {\n"
            "                    final TLRPC.Dialog colgramChatDlg = getMessagesController().dialogs_dict.get(-chatId);\n"
            "                    final TLRPC.Chat colgramTemp;\n"
            "                    if (colgramChatDlg == null || colgramChatDlg.peer instanceof TLRPC.TL_peerChannel) {\n"
            "                        TLRPC.TL_channel colgramCh = new TLRPC.TL_channel();\n"
            "                        colgramCh.broadcast = true;\n"
            "                        colgramTemp = colgramCh;\n"
            "                    } else {\n"
            "                        colgramTemp = new TLRPC.TL_chat();\n"
            "                    }\n"
            "                    colgramTemp.id = chatId;\n"
            "                    colgramTemp.title = arguments.getString(\"colgram_channel_title\", \"\");\n"
            "                    if (!android.text.TextUtils.isEmpty(colgramPendingChannelUsername)) {\n"
            "                        colgramTemp.username = colgramPendingChannelUsername;\n"
            "                    }\n"
            "                    colgramDisplayStub = colgramTemp;\n"
            "                }\n"
            "                currentChat = colgramDisplayStub;\n"
            "                dialog_id = -chatId;\n"
            "                colgramDeferredChatPoll = true;\n"
            "                if (currentChat instanceof TLRPC.TL_channel || colgramDisplayStub.broadcast || colgramDisplayStub.megagroup) {\n"
            "                    colgramAwaitingChannelAccessHash = true;\n"
            "                    colgramStartSafeChannelAccessResolve(chatId);\n"
            "                } else {\n"
            "                    final MessagesStorage messagesStorage = getMessagesStorage();\n"
            "                    messagesStorage.getStorageQueue().postRunnable(() -> {\n"
            "                        final TLRPC.Chat dbChat = messagesStorage.getChat(chatId);\n"
            "                        AndroidUtilities.runOnUIThread(() -> {\n"
            "                            if (finishing) {\n"
            "                                return;\n"
            "                            }\n"
            "                            if (dbChat != null) {\n"
            "                                colgramFinishSafeChannelAccessResolve(dbChat);\n"
            "                            } else {\n"
            "                                colgramStartSafeChannelAccessResolve(chatId);\n"
            "                            }\n"
            "                        });\n"
            "                    });\n"
            "                }\n"
            "            }\n"
            "            if (ChatObject.isMonoForum(currentChat)) {\n"
            "                chatMode = MODE_SUGGESTIONS;\n"
            "                isSubscriberSuggestions = !ChatObject.canManageMonoForum(currentAccount, currentChat);\n"
            "            }\n"
            "            dialog_id = -chatId;\n"
            "            if (ChatObject.isChannel(currentChat) && !colgramDeferredChatPoll && !colgramAwaitingChannelAccessHash) {\n"
            "                // colgram-cg45-unblock-unjoined-channel-load\n"
            "                getMessagesController().startShortPoll(currentChat, classGuid, false);\n"
            "            }"
        ),
        "ChatActivity.onFragmentCreate never put synthetic access_hash==0 chat; resolve non-zero access_hash async before server getHistory (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-safe-channel-resolve",
    )

    # 1c. CG44: Avoid blocking the UI thread with synchronous CountDownLatch.await() on userId != 0
    #     when valid dialog-list metadata already exists; hydrate the real User async on storageQueue.
    changed |= _patch_eol_variants(
        path,
        [
            (
                "        } else if (userId != 0) {\n"
                "            currentUser = getMessagesController().getUser(userId);\n"
                "            if (currentUser == null) {\n"
                "                final MessagesStorage messagesStorage = getMessagesStorage();\n"
                "                final CountDownLatch countDownLatch = new CountDownLatch(1);\n"
                "                messagesStorage.getStorageQueue().postRunnable(() -> {\n"
                "                    currentUser = messagesStorage.getUser(userId);\n"
                "                    countDownLatch.countDown();\n"
                "                });\n"
                "                try {\n"
                "                    countDownLatch.await();\n"
                "                } catch (Exception e) {\n"
                "                    FileLog.e(e);\n"
                "                }\n"
                "                if (currentUser != null) {\n"
                "                    getMessagesController().putUser(currentUser, true);\n"
                "                } else {\n"
                "                    TLRPC.TL_user fallbackUser = new TLRPC.TL_user();\n"
                "                    fallbackUser.id = userId;\n"
                "                    fallbackUser.first_name = \"User \" + userId;\n"
                "                    fallbackUser.phone = \"\";\n"
                "                    currentUser = fallbackUser;\n"
                "                    getMessagesController().putUser(currentUser, true);\n"
                "                }\n"
                "            }"
            ),
        ],
        (
            "        } else if (userId != 0) {\n"
            "            currentUser = getMessagesController().getUser(userId);\n"
            "            if (currentUser == null) {\n"
            "                // colgram-cg44-no-ui-latch-user\n"
            "                final MessagesStorage messagesStorage = getMessagesStorage();\n"
            "                final TLRPC.Dialog colgramUserDlg = getMessagesController().dialogs_dict.get(userId);\n"
            "                if (colgramUserDlg != null && TextUtils.isEmpty(inlineQuery) && !(premiumInvoiceBot && !TextUtils.isEmpty(botUser))) {\n"
            "                    final TLRPC.TL_user colgramFallbackUser = new TLRPC.TL_user();\n"
            "                    colgramFallbackUser.id = userId;\n"
            "                    colgramFallbackUser.first_name = \"User \" + userId;\n"
            "                    colgramFallbackUser.phone = \"\";\n"
            "                    currentUser = colgramFallbackUser;\n"
            "                    getMessagesController().putUser(colgramFallbackUser, true);\n"
            "                    messagesStorage.getStorageQueue().postRunnable(() -> {\n"
            "                        final TLRPC.User dbUser = messagesStorage.getUser(userId);\n"
            "                        if (dbUser != null) {\n"
            "                            AndroidUtilities.runOnUIThread(() -> {\n"
            "                                getMessagesController().putUser(dbUser, false);\n"
            "                                if (currentUser == colgramFallbackUser) {\n"
            "                                    currentUser = dbUser;\n"
            "                                    updateTitle(false);\n"
            "                                    getNotificationCenter().postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_NAME | MessagesController.UPDATE_MASK_AVATAR);\n"
            "                                    if (chatMode == 0 && !dbUser.bot) {\n"
            "                                        QuickRepliesController.getInstance(currentAccount).load();\n"
            "                                    }\n"
            "                                }\n"
            "                            });\n"
            "                        }\n"
            "                    });\n"
            "                } else {\n"
            "                    final CountDownLatch countDownLatch = new CountDownLatch(1);\n"
            "                    messagesStorage.getStorageQueue().postRunnable(() -> {\n"
            "                        currentUser = messagesStorage.getUser(userId);\n"
            "                        countDownLatch.countDown();\n"
            "                    });\n"
            "                    try {\n"
            "                        countDownLatch.await();\n"
            "                    } catch (Exception e) {\n"
            "                        FileLog.e(e);\n"
            "                    }\n"
            "                    if (currentUser != null) {\n"
            "                        getMessagesController().putUser(currentUser, true);\n"
            "                    } else {\n"
            "                        TLRPC.TL_user fallbackUser = new TLRPC.TL_user();\n"
            "                        fallbackUser.id = userId;\n"
            "                        fallbackUser.first_name = \"User \" + userId;\n"
            "                        fallbackUser.phone = \"\";\n"
            "                        currentUser = fallbackUser;\n"
            "                        getMessagesController().putUser(currentUser, true);\n"
            "                    }\n"
            "                }\n"
            "            }"
        ),
        "ChatActivity.onFragmentCreate hydrate uncached dialog user async without blocking UI thread (CG44)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg44-no-ui-latch-user",
    )

    # 1d. CG44: Eliminate the 200-250ms invisible chat-open barrier in needDelayOpenAnimation()
    #     when messages are ready or cached dialog metadata exists in dialogs_dict.
    changed |= _patch_eol_variants(
        path,
        [
            (
                "    @Override\n"
                "    public boolean needDelayOpenAnimation() {\n"
                "        if (chatMode != MODE_SCHEDULED && getParentLayout() != null && getParentLayout().getFragmentStack().size() > 1) {\n"
                "            BaseFragment previousFragment = getParentLayout().getFragmentStack().get(getParentLayout().getFragmentStack().size() - 2);\n"
                "            if (previousFragment instanceof ChatActivity && ((ChatActivity) previousFragment).isKeyboardVisible()) {\n"
                "                return false;\n"
                "            }\n"
                "        }\n"
                "        return firstLoading;\n"
                "    }"
            ),
        ],
        (
            "    @Override\n"
            "    public boolean needDelayOpenAnimation() {\n"
            "        // colgram-cg44-fast-open-anim\n"
            "        if (!firstLoading || !messages.isEmpty()) {\n"
            "            return false;\n"
            "        }\n"
            "        if (chatMode == 0 && startLoadFromMessageId == 0 && getMessagesController().dialogs_dict.get(dialog_id) != null) {\n"
            "            return false;\n"
            "        }\n"
            "        if (chatMode != MODE_SCHEDULED && getParentLayout() != null && getParentLayout().getFragmentStack().size() > 1) {\n"
            "            BaseFragment previousFragment = getParentLayout().getFragmentStack().get(getParentLayout().getFragmentStack().size() - 2);\n"
            "            if (previousFragment instanceof ChatActivity && ((ChatActivity) previousFragment).isKeyboardVisible()) {\n"
            "                return false;\n"
            "            }\n"
            "        }\n"
            "        return firstLoading;\n"
            "    }"
        ),
        "ChatActivity.needDelayOpenAnimation start chat transition immediately when cached dialog/messages are ready (CG44)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg44-fast-open-anim",
    )

    # 2. Prevent 9s firstLoadMessages timeout from latching «Здесь ничего нет» prematurely while
    #    STRICTLY capping shimmer deferral (max 2 retries / 25s total cap even for channels!),
    #    running the first zombie-kick probe at 5s (while preserving the 9s empty-exit guard),
    #    fixing the CG42 contradictory dead-code guard so silent Main-DC zombies (!hasRecentMainDcRxWithin(4_000L)
    #    or Updating with 0 RX >= 6_000L) reap dead sessions + probe local WARP bridge + checkConnection()
    #    when !isOverlayVpnActive(), and preserving CG42 classGuid rotation & single-reload semantics!
    changed |= _patch_eol_variants(
        path,
        [
            "        // colgram-cg41-tracked-9s-runnable\n"
            "        // colgram-cg42-ninesec-no-global-nuke\n"
            "        if (colgramNineSecRunnable != null) {\n"
            "            AndroidUtilities.cancelRunOnUIThread(colgramNineSecRunnable);\n"
            "        }\n"
            "        colgramNineSecRunnable = () -> {\n"
            "            colgramNineSecRunnable = null;\n"
            "            if (!finishing && firstLoading && messages.isEmpty()) {\n"
            "                // colgram-cg36-no-premature-empty-9s\n"
            "                // colgram-cg36-no-premature-empty-9s-v2\n"
            "                // colgram-cg40-no-premature-empty-9s-v4\n"
            "                resumeDelayedFragmentAnimation();\n"
            "                long colgramNowMs = android.os.SystemClock.elapsedRealtime();\n"
            "                if (colgramShimmerStartElapsedMs == 0L || colgramNowMs < colgramShimmerStartElapsedMs) {\n"
            "                    colgramShimmerStartElapsedMs = Math.max(0L, colgramNowMs - 9_000L);\n"
            "                }\n"
            "                long colgramShimmerElapsedMs = Math.max(0L, colgramNowMs - colgramShimmerStartElapsedMs);\n"
            "                boolean colgramWithinCap = colgramShimmerElapsedMs < 25_000L;\n"
            "                TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
            "                boolean colgramBotLocal = colgramMe != null && colgramMe.bot;\n"
            "                int colgramConnState = ConnectionsManager.getInstance(currentAccount).getConnectionState();\n"
            "                boolean colgramCanRetry = !forceHistoryEmpty && !colgramBotLocal\n"
            "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED);\n"
            "                TLRPC.Dialog colgramDialog = getMessagesController().dialogs_dict.get(dialog_id);\n"
            "                boolean colgramKnownNonEmpty = (colgramDialog != null && colgramDialog.top_message > 0)\n"
            "                        || (currentChat != null && ChatObject.isChannel(currentChat));\n"
            "                boolean colgramWaitingConnect = colgramConnState != ConnectionsManager.ConnectionStateConnected;\n"
            "                boolean colgramCanKickRetry = colgramCanRetry\n"
            "                        && colgramWithinCap\n"
            "                        && colgramConnState == ConnectionsManager.ConnectionStateConnected\n"
            "                        && (!waitingForLoad.isEmpty() || colgramKnownNonEmpty)\n"
            "                        && colgramEmptyLoadRetryCount < 2;\n"
            "                boolean colgramDeferForConnect = colgramCanRetry && colgramWithinCap && colgramWaitingConnect;\n"
            "                if (colgramDeferForConnect || colgramCanKickRetry) {\n"
            "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
            "                    if (colgramCanKickRetry) {\n"
            "                        colgramEmptyLoadRetryCount++;\n"
            "                        final long colgramRetryDialogId = dialog_id;\n"
            "                        Utilities.globalQueue.postRunnable(() -> {\n"
            "                            boolean colgramNeedGlobalKick = false;\n"
            "                            try {\n"
            "                                colgramNeedGlobalKick = getConnectionsManager().getConnectionState() != ConnectionsManager.ConnectionStateConnected\n"
            "                                        && !org.colgram.core.ColgramDpiBypass.hasRecentMainDcRxWithin(6_000L);\n"
            "                            } catch (Throwable ignored) {}\n"
            "                            if (colgramNeedGlobalKick) {\n"
            "                                try {\n"
            "                                    if (!org.colgram.core.ColgramDpiBypass.isOverlayVpnActive()) {\n"
            "                                        org.colgram.core.ColgramDpiBypass.reapWedgedUpdatingMainDcSessions(6_000L);\n"
            "                                    }\n"
            "                                } catch (Throwable ignored) {}\n"
            "                                try {\n"
            "                                    getConnectionsManager().checkConnection();\n"
            "                                } catch (Throwable ignored) {}\n"
            "                            }\n"
            "                            AndroidUtilities.runOnUIThread(() -> {\n"
            "                                if (!finishing && !forceHistoryEmpty && messages.isEmpty()\n"
            "                                        && dialog_id == colgramRetryDialogId\n"
            "                                        && getParentActivity() != null && fragmentView != null) {\n"
            "                                    colgramScheduleEmptyChatHistoryReload(true, true);\n"
            "                                }\n"
            "                            });\n"
            "                        });\n"
            "                    } else if (colgramDeferForConnect) {\n"
            "                        colgramRetryHistoryOnConnect = true;\n"
            "                        if (colgramShimmerCapRunnable == null) {\n"
            "                            long colgramRemainCapMs = Math.max(1_000L, 25_000L - colgramShimmerElapsedMs);\n"
            "                            colgramShimmerCapRunnable = () -> {\n"
            "                                colgramShimmerCapRunnable = null;\n"
            "                                if (!finishing && firstLoading && messages.isEmpty()) {\n"
            "                                    colgramRetryHistoryOnConnect = true;\n"
            "                                    colgramExitShimmerCap();\n"
            "                                }\n"
            "                            };\n"
            "                            AndroidUtilities.runOnUIThread(colgramShimmerCapRunnable, colgramRemainCapMs);\n"
            "                        }\n"
            "                    }\n"
            "                    return;\n"
            "                }\n"
            "                if (colgramCanRetry) {\n"
            "                    colgramRetryHistoryOnConnect = true;\n"
            "                }\n"
            "                colgramExitShimmerCap();\n"
            "            }\n"
            "        };\n"
            "        AndroidUtilities.runOnUIThread(colgramNineSecRunnable, 9000);",
            "        // colgram-cg41-tracked-9s-runnable\n"
            "        if (colgramNineSecRunnable != null) {\n"
            "            AndroidUtilities.cancelRunOnUIThread(colgramNineSecRunnable);\n"
            "        }\n"
            "        colgramNineSecRunnable = () -> {\n"
            "            colgramNineSecRunnable = null;\n"
            "            if (!finishing && firstLoading && messages.isEmpty()) {\n"
            "                // colgram-cg36-no-premature-empty-9s\n"
            "                // colgram-cg36-no-premature-empty-9s-v2\n"
            "                // colgram-cg40-no-premature-empty-9s-v4\n"
            "                resumeDelayedFragmentAnimation();\n"
            "                long colgramNowMs = android.os.SystemClock.elapsedRealtime();\n"
            "                if (colgramShimmerStartElapsedMs == 0L || colgramNowMs < colgramShimmerStartElapsedMs) {\n"
            "                    colgramShimmerStartElapsedMs = Math.max(0L, colgramNowMs - 9_000L);\n"
            "                }\n"
            "                long colgramShimmerElapsedMs = Math.max(0L, colgramNowMs - colgramShimmerStartElapsedMs);\n"
            "                boolean colgramWithinCap = colgramShimmerElapsedMs < 25_000L;\n"
            "                TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
            "                boolean colgramBotLocal = colgramMe != null && colgramMe.bot;\n"
            "                int colgramConnState = ConnectionsManager.getInstance(currentAccount).getConnectionState();\n"
            "                boolean colgramCanRetry = !forceHistoryEmpty && !colgramBotLocal\n"
            "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED);\n"
            "                TLRPC.Dialog colgramDialog = getMessagesController().dialogs_dict.get(dialog_id);\n"
            "                boolean colgramKnownNonEmpty = (colgramDialog != null && colgramDialog.top_message > 0)\n"
            "                        || (currentChat != null && ChatObject.isChannel(currentChat));\n"
            "                boolean colgramWaitingConnect = colgramConnState != ConnectionsManager.ConnectionStateConnected;\n"
            "                boolean colgramCanKickRetry = colgramCanRetry\n"
            "                        && colgramWithinCap\n"
            "                        && colgramConnState == ConnectionsManager.ConnectionStateConnected\n"
            "                        && (!waitingForLoad.isEmpty() || colgramKnownNonEmpty)\n"
            "                        && colgramEmptyLoadRetryCount < 2;\n"
            "                boolean colgramDeferForConnect = colgramCanRetry && colgramWithinCap && colgramWaitingConnect;\n"
            "                if (colgramDeferForConnect || colgramCanKickRetry) {\n"
            "                    colgramRetryHistoryOnConnect = true;\n"
            "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
            "                    if (colgramCanKickRetry) {\n"
            "                        colgramEmptyLoadRetryCount++;\n"
            "                        final long colgramRetryDialogId = dialog_id;\n"
            "                        Utilities.globalQueue.postRunnable(() -> {\n"
            "                            try {\n"
            "                                if (!org.colgram.core.ColgramDpiBypass.isOverlayVpnActive()\n"
            "                                        && !org.colgram.core.ColgramDpiBypass.hasRecentMainDcRxWithin(6_000L)) {\n"
            "                                    org.colgram.core.ColgramDpiBypass.reapWedgedUpdatingMainDcSessions(6_000L);\n"
            "                                }\n"
            "                            } catch (Throwable ignored) {}\n"
            "                            try {\n"
            "                                getConnectionsManager().checkConnection();\n"
            "                            } catch (Throwable ignored) {}\n"
            "                            AndroidUtilities.runOnUIThread(() -> {\n"
            "                                if (!finishing && !forceHistoryEmpty && messages.isEmpty()\n"
            "                                        && dialog_id == colgramRetryDialogId\n"
            "                                        && getParentActivity() != null && fragmentView != null) {\n"
            "                                    colgramScheduleEmptyChatHistoryReload(true, true);\n"
            "                                }\n"
            "                            });\n"
            "                        });\n"
            "                    } else if (colgramDeferForConnect && colgramShimmerCapRunnable == null) {\n"
            "                        long colgramRemainCapMs = Math.max(1_000L, 25_000L - colgramShimmerElapsedMs);\n"
            "                        colgramShimmerCapRunnable = () -> {\n"
            "                            colgramShimmerCapRunnable = null;\n"
            "                            if (!finishing && firstLoading && messages.isEmpty()) {\n"
            "                                colgramRetryHistoryOnConnect = true;\n"
            "                                colgramExitShimmerCap();\n"
            "                            }\n"
            "                        };\n"
            "                        AndroidUtilities.runOnUIThread(colgramShimmerCapRunnable, colgramRemainCapMs);\n"
            "                    }\n"
            "                    return;\n"
            "                }\n"
            "                if (colgramCanRetry) {\n"
            "                    colgramRetryHistoryOnConnect = true;\n"
            "                }\n"
            "                colgramExitShimmerCap();\n"
            "            }\n"
            "        };\n"
            "        AndroidUtilities.runOnUIThread(colgramNineSecRunnable, 9000);",
            "        AndroidUtilities.runOnUIThread(() -> {\n"
            "            if (!finishing && firstLoading && messages.isEmpty()) {\n"
            "                // colgram-cg36-no-premature-empty-9s\n"
            "                // colgram-cg36-no-premature-empty-9s-v2\n"
            "                // colgram-cg40-no-premature-empty-9s-v4\n"
            "                resumeDelayedFragmentAnimation();\n"
            "                long colgramNowMs = android.os.SystemClock.elapsedRealtime();\n"
            "                if (colgramShimmerStartElapsedMs == 0L || colgramNowMs < colgramShimmerStartElapsedMs) {\n"
            "                    colgramShimmerStartElapsedMs = Math.max(0L, colgramNowMs - 9_000L);\n"
            "                }\n"
            "                long colgramShimmerElapsedMs = Math.max(0L, colgramNowMs - colgramShimmerStartElapsedMs);\n"
            "                boolean colgramWithinCap = colgramShimmerElapsedMs < 25_000L;\n"
            "                TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
            "                boolean colgramBotLocal = colgramMe != null && colgramMe.bot;\n"
            "                int colgramConnState = ConnectionsManager.getInstance(currentAccount).getConnectionState();\n"
            "                boolean colgramCanRetry = !forceHistoryEmpty && !colgramBotLocal\n"
            "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED);\n"
            "                TLRPC.Dialog colgramDialog = getMessagesController().dialogs_dict.get(dialog_id);\n"
            "                boolean colgramKnownNonEmpty = (colgramDialog != null && colgramDialog.top_message > 0)\n"
            "                        || (currentChat != null && ChatObject.isChannel(currentChat));\n"
            "                boolean colgramWaitingConnect = colgramConnState != ConnectionsManager.ConnectionStateConnected;\n"
            "                boolean colgramCanKickRetry = colgramCanRetry\n"
            "                        && colgramWithinCap\n"
            "                        && colgramConnState == ConnectionsManager.ConnectionStateConnected\n"
            "                        && (!waitingForLoad.isEmpty() || colgramKnownNonEmpty)\n"
            "                        && colgramEmptyLoadRetryCount < 2;\n"
            "                boolean colgramDeferForConnect = colgramCanRetry && colgramWithinCap && colgramWaitingConnect;\n"
            "                if (colgramDeferForConnect || colgramCanKickRetry) {\n"
            "                    colgramRetryHistoryOnConnect = true;\n"
            "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
            "                    if (colgramCanKickRetry) {\n"
            "                        colgramEmptyLoadRetryCount++;\n"
            "                        final long colgramRetryDialogId = dialog_id;\n"
            "                        Utilities.globalQueue.postRunnable(() -> {\n"
            "                            try {\n"
            "                                if (!org.colgram.core.ColgramDpiBypass.isOverlayVpnActive()\n"
            "                                        && !org.colgram.core.ColgramDpiBypass.hasRecentMainDcRxWithin(6_000L)) {\n"
            "                                    org.colgram.core.ColgramDpiBypass.reapWedgedUpdatingMainDcSessions(6_000L);\n"
            "                                }\n"
            "                            } catch (Throwable ignored) {}\n"
            "                            try {\n"
            "                                getConnectionsManager().checkConnection();\n"
            "                            } catch (Throwable ignored) {}\n"
            "                            AndroidUtilities.runOnUIThread(() -> {\n"
            "                                if (!finishing && !forceHistoryEmpty && messages.isEmpty()\n"
            "                                        && dialog_id == colgramRetryDialogId\n"
            "                                        && getParentActivity() != null && fragmentView != null) {\n"
            "                                    colgramScheduleEmptyChatHistoryReload(true, true);\n"
            "                                }\n"
            "                            });\n"
            "                        });\n"
            "                    } else if (colgramDeferForConnect && colgramShimmerCapRunnable == null) {\n"
            "                        long colgramRemainCapMs = Math.max(1_000L, 25_000L - colgramShimmerElapsedMs);\n"
            "                        colgramShimmerCapRunnable = () -> {\n"
            "                            colgramShimmerCapRunnable = null;\n"
            "                            if (!finishing && firstLoading && messages.isEmpty()) {\n"
            "                                colgramRetryHistoryOnConnect = true;\n"
            "                                colgramExitShimmerCap();\n"
            "                            }\n"
            "                        };\n"
            "                        AndroidUtilities.runOnUIThread(colgramShimmerCapRunnable, colgramRemainCapMs);\n"
            "                    }\n"
            "                    return;\n"
            "                }\n"
            "                if (colgramCanRetry) {\n"
            "                    colgramRetryHistoryOnConnect = true;\n"
            "                }\n"
            "                colgramExitShimmerCap();\n"
            "            }\n"
            "        }, 9000);",
            "        AndroidUtilities.runOnUIThread(() -> {\n"
            "            if (!finishing && firstLoading && messages.isEmpty()) {\n"
            "                // colgram-cg36-no-premature-empty-9s\n"
            "                // colgram-cg36-no-premature-empty-9s-v2\n"
            "                // colgram-cg39-no-premature-empty-9s-v3\n"
            "                resumeDelayedFragmentAnimation();\n"
            "                TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
            "                boolean colgramBotLocal = colgramMe != null && colgramMe.bot;\n"
            "                int colgramConnState = ConnectionsManager.getInstance(currentAccount).getConnectionState();\n"
            "                boolean colgramCanRetry = !forceHistoryEmpty && !colgramBotLocal\n"
            "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED);\n"
            "                TLRPC.Dialog colgramDialog = getMessagesController().dialogs_dict.get(dialog_id);\n"
            "                boolean colgramKnownNonEmpty = (colgramDialog != null && colgramDialog.top_message > 0)\n"
            "                        || (currentChat != null && ChatObject.isChannel(currentChat));\n"
            "                boolean colgramWaitingConnect = colgramConnState != ConnectionsManager.ConnectionStateConnected;\n"
            "                boolean colgramCanKickRetry = colgramCanRetry\n"
            "                        && colgramConnState == ConnectionsManager.ConnectionStateConnected\n"
            "                        && (!waitingForLoad.isEmpty() || colgramKnownNonEmpty)\n"
            "                        && colgramEmptyLoadRetryCount < 5;\n"
            "                if (colgramCanRetry && (colgramWaitingConnect || colgramCanKickRetry || colgramKnownNonEmpty)) {\n"
            "                    colgramRetryHistoryOnConnect = true;\n"
            "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
            "                    if (colgramCanKickRetry) {\n"
            "                        colgramEmptyLoadRetryCount++;\n"
            "                        final long colgramRetryDialogId = dialog_id;\n"
            "                        Utilities.globalQueue.postRunnable(() -> {\n"
            "                            try {\n"
            "                                org.colgram.core.ColgramDpiBypass.reapWedgedUpdatingMainDcSessions(6_000L);\n"
            "                            } catch (Throwable ignored) {}\n"
            "                            try {\n"
            "                                getConnectionsManager().checkConnection();\n"
            "                            } catch (Throwable ignored) {}\n"
            "                            AndroidUtilities.runOnUIThread(() -> {\n"
            "                                if (!finishing && !forceHistoryEmpty && messages.isEmpty()\n"
            "                                        && dialog_id == colgramRetryDialogId\n"
            "                                        && getParentActivity() != null && fragmentView != null) {\n"
            "                                    colgramScheduleEmptyChatHistoryReload(true);\n"
            "                                }\n"
            "                            });\n"
            "                        });\n"
            "                    }\n"
            "                    return;\n"
            "                }\n"
            "                firstLoading = false;\n"
            "                showProgressView(false);\n"
            "                checkDispatchHideSkeletons(true);\n"
            "                if (chatListView != null) {\n"
            "                    createEmptyView(false);\n"
            "                    chatListView.setEmptyView(emptyViewContainer);\n"
            "                }\n"
            "                if (chatAdapter != null) {\n"
            "                    chatAdapter.notifyDataSetChanged(true);\n"
            "                }\n"
            "            }\n"
            "        }, 9000);",
            "        AndroidUtilities.runOnUIThread(() -> {\n"
            "            if (!finishing && firstLoading && messages.isEmpty()) {\n"
            "                // colgram-cg36-no-premature-empty-9s\n"
            "                // colgram-cg36-no-premature-empty-9s-v2\n"
            "                resumeDelayedFragmentAnimation();\n"
            "                TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
            "                boolean colgramBotLocal = colgramMe != null && colgramMe.bot;\n"
            "                int colgramConnState = ConnectionsManager.getInstance(currentAccount).getConnectionState();\n"
            "                boolean colgramCanRetry = !forceHistoryEmpty && !colgramBotLocal\n"
            "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED);\n"
            "                boolean colgramWaitingConnect = colgramConnState != ConnectionsManager.ConnectionStateConnected;\n"
            "                boolean colgramCanKickRetry = colgramConnState == ConnectionsManager.ConnectionStateConnected\n"
            "                        && !waitingForLoad.isEmpty() && colgramEmptyLoadRetryCount < 2;\n"
            "                if (colgramCanRetry && (colgramWaitingConnect || colgramCanKickRetry)) {\n"
            "                    colgramRetryHistoryOnConnect = true;\n"
            "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
            "                    if (colgramCanKickRetry) {\n"
            "                        colgramEmptyLoadRetryCount++;\n"
            "                        colgramScheduleEmptyChatHistoryReload(true);\n"
            "                    }\n"
            "                    return;\n"
            "                }\n"
            "                firstLoading = false;\n"
            "                showProgressView(false);\n"
            "                checkDispatchHideSkeletons(true);\n"
            "                if (chatListView != null) {\n"
            "                    createEmptyView(false);\n"
            "                    chatListView.setEmptyView(emptyViewContainer);\n"
            "                }\n"
            "                if (chatAdapter != null) {\n"
            "                    chatAdapter.notifyDataSetChanged(true);\n"
            "                }\n"
            "            }\n"
            "        }, 9000);",
            "        AndroidUtilities.runOnUIThread(() -> {\n"
            "            if (!finishing && firstLoading && messages.isEmpty()) {\n"
            "                // colgram-cg36-no-premature-empty-9s\n"
            "                resumeDelayedFragmentAnimation();\n"
            "                TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
            "                boolean colgramBotLocal = colgramMe != null && colgramMe.bot;\n"
            "                int colgramConnState = ConnectionsManager.getInstance(currentAccount).getConnectionState();\n"
            "                boolean colgramCanRetry = !forceHistoryEmpty && !colgramBotLocal\n"
            "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED);\n"
            "                if (colgramCanRetry && (colgramConnState != ConnectionsManager.ConnectionStateConnected || !waitingForLoad.isEmpty())) {\n"
            "                    colgramRetryHistoryOnConnect = true;\n"
            "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
            "                    if (colgramConnState == ConnectionsManager.ConnectionStateConnected && colgramEmptyLoadRetryCount < 2) {\n"
            "                        colgramEmptyLoadRetryCount++;\n"
            "                        colgramScheduleEmptyChatHistoryReload(true);\n"
            "                    }\n"
            "                    return;\n"
            "                }\n"
            "                firstLoading = false;\n"
            "                showProgressView(false);\n"
            "                checkDispatchHideSkeletons(true);\n"
            "                if (chatListView != null) {\n"
            "                    createEmptyView(false);\n"
            "                    chatListView.setEmptyView(emptyViewContainer);\n"
            "                }\n"
            "                if (chatAdapter != null) {\n"
            "                    chatAdapter.notifyDataSetChanged(true);\n"
            "                }\n"
            "            }\n"
            "        }, 9000);",
            "        AndroidUtilities.runOnUIThread(() -> {\n"
            "            if (!finishing && firstLoading && messages.isEmpty()) {\n"
            "                // Colgram: keep waitingForLoad/endReached intact so delayed Saved Messages responses still render.\n"
            "                firstLoading = false;\n"
            "                showProgressView(false);\n"
            "                checkDispatchHideSkeletons(true);\n"
            "                if (chatListView != null) {\n"
            "                    createEmptyView(false);\n"
            "                    chatListView.setEmptyView(emptyViewContainer);\n"
            "                }\n"
            "                if (chatAdapter != null) {\n"
            "                    chatAdapter.notifyDataSetChanged(true);\n"
            "                }\n"
            "                resumeDelayedFragmentAnimation();\n"
            "            }\n"
            "        }, 9000);",
            "        AndroidUtilities.runOnUIThread(() -> {\n"
            "            if (!finishing && firstLoading && messages.isEmpty()) {\n"
            "                waitingForLoad.clear();\n"
            "                loading = false;\n"
            "                firstLoading = false;\n"
            "                endReached[0] = endReached[1] = true;\n"
            "                forwardEndReached[0] = forwardEndReached[1] = true;\n"
            "                showProgressView(false);\n"
            "                checkDispatchHideSkeletons(true);\n"
            "                if (chatListView != null) {\n"
            "                    createEmptyView(false);\n"
            "                    chatListView.setEmptyView(emptyViewContainer);\n"
            "                }\n"
            "                if (chatAdapter != null) {\n"
            "                    chatAdapter.notifyDataSetChanged(true);\n"
            "                }\n"
            "                resumeDelayedFragmentAnimation();\n"
            "            }\n"
            "        }, 9000);",
            (
                "        // colgram-cg41-tracked-9s-runnable\n"
                "        // colgram-cg42-ninesec-no-global-nuke\n"
                "        // colgram-cg43-ninesec-5s-zombie-probe\n"
                "        if (colgramNineSecRunnable != null) {\n"
                "            AndroidUtilities.cancelRunOnUIThread(colgramNineSecRunnable);\n"
                "        }\n"
                "        if (colgramEmptyLoadRetryCount == 0 || colgramShimmerStartElapsedMs == 0L) {\n"
                "            colgramShimmerStartElapsedMs = android.os.SystemClock.elapsedRealtime();\n"
                "        }\n"
                "        colgramNineSecRunnable = () -> {\n"
                "            colgramNineSecRunnable = null;\n"
                "            if (!finishing && firstLoading && messages.isEmpty()) {\n"
                "                // colgram-cg36-no-premature-empty-9s\n"
                "                // colgram-cg36-no-premature-empty-9s-v2\n"
                "                // colgram-cg40-no-premature-empty-9s-v4\n"
                "                resumeDelayedFragmentAnimation();\n"
                "                long colgramNowMs = android.os.SystemClock.elapsedRealtime();\n"
                "                if (colgramShimmerStartElapsedMs == 0L || colgramNowMs < colgramShimmerStartElapsedMs) {\n"
                "                    colgramShimmerStartElapsedMs = Math.max(0L, colgramNowMs - 5_000L);\n"
                "                }\n"
                "                long colgramShimmerElapsedMs = Math.max(0L, colgramNowMs - colgramShimmerStartElapsedMs);\n"
                "                boolean colgramWithinCap = colgramShimmerElapsedMs < 25_000L;\n"
                "                TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
                "                boolean colgramBotLocal = colgramMe != null && colgramMe.bot;\n"
                "                int colgramConnState = ConnectionsManager.getInstance(currentAccount).getConnectionState();\n"
                "                boolean colgramCanRetry = !forceHistoryEmpty && !colgramBotLocal\n"
                "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED);\n"
                "                TLRPC.Dialog colgramDialog = getMessagesController().dialogs_dict.get(dialog_id);\n"
                "                boolean colgramKnownNonEmpty = (colgramDialog != null && colgramDialog.top_message > 0)\n"
                "                        || (currentChat != null && ChatObject.isChannel(currentChat));\n"
                "                boolean colgramNoRecentMainDcRx6s = false;\n"
                "                try {\n"
                "                    colgramNoRecentMainDcRx6s = !org.colgram.core.ColgramDpiBypass.hasRecentMainDcRxWithin(6_000L);\n"
                "                } catch (Throwable ignored) {}\n"
                "                boolean colgramStalledUpdating = colgramConnState == ConnectionsManager.ConnectionStateUpdating\n"
                "                        && colgramNoRecentMainDcRx6s;\n"
                "                boolean colgramWaitingConnect = colgramConnState != ConnectionsManager.ConnectionStateConnected\n"
                "                        && !colgramStalledUpdating;\n"
                "                boolean colgramCanKickRetry = colgramCanRetry\n"
                "                        && colgramWithinCap\n"
                "                        && (colgramConnState == ConnectionsManager.ConnectionStateConnected || colgramStalledUpdating)\n"
                "                        && (!waitingForLoad.isEmpty() || colgramKnownNonEmpty)\n"
                "                        && colgramEmptyLoadRetryCount < 2;\n"
                "                boolean colgramDeferForConnect = colgramCanRetry && colgramWithinCap && colgramWaitingConnect;\n"
                "                if (colgramDeferForConnect || colgramCanKickRetry) {\n"
                "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "                    if (colgramCanKickRetry) {\n"
                "                        colgramEmptyLoadRetryCount++;\n"
                "                        final long colgramRetryDialogId = dialog_id;\n"
                "                        Utilities.globalQueue.postRunnable(() -> {\n"
                "                            boolean colgramNeedGlobalKick = false;\n"
                "                            try {\n"
                "                                int colgramLiveState = getConnectionsManager().getConnectionState();\n"
                "                                colgramNeedGlobalKick = !org.colgram.core.ColgramDpiBypass.hasRecentMainDcRxWithin(4_000L)\n"
                "                                        || (colgramLiveState == ConnectionsManager.ConnectionStateUpdating\n"
                "                                                && !org.colgram.core.ColgramDpiBypass.hasRecentMainDcRxWithin(6_000L));\n"
                "                            } catch (Throwable ignored) {}\n"
                "                            if (colgramNeedGlobalKick) {\n"
                "                                try {\n"
                "                                    org.colgram.core.ColgramDpiBypass.reapSilentWriteDeadSessions();\n"
                "                                } catch (Throwable ignored) {}\n"
                "                                try {\n"
                "                                    if (org.colgram.core.ColgramWarpMasqueTunnel.isLocalSocksBridgeActive()) {\n"
                "                                        org.colgram.core.ColgramWarpMasqueTunnel.probeLocalBridgeLivenessOnWakeAsync(1_500L);\n"
                "                                    }\n"
                "                                } catch (Throwable ignored) {}\n"
                "                                try {\n"
                "                                    if (!org.colgram.core.ColgramDpiBypass.isOverlayVpnActive()) {\n"
                "                                        if (!org.colgram.core.ColgramDpiBypass.hasRecentMainDcRxWithin(6_000L)) {\n"
                "                                            org.colgram.core.ColgramDpiBypass.reapWedgedUpdatingMainDcSessions(6_000L);\n"
                "                                        }\n"
                "                                        getConnectionsManager().checkConnection();\n"
                "                                    }\n"
                "                                } catch (Throwable ignored) {}\n"
                "                            }\n"
                "                            AndroidUtilities.runOnUIThread(() -> {\n"
                "                                if (!finishing && !forceHistoryEmpty && messages.isEmpty()\n"
                "                                        && dialog_id == colgramRetryDialogId\n"
                "                                        && getParentActivity() != null && fragmentView != null) {\n"
                "                                    colgramScheduleEmptyChatHistoryReload(true, true);\n"
                "                                }\n"
                "                            });\n"
                "                        });\n"
                "                    } else if (colgramDeferForConnect) {\n"
                "                        colgramRetryHistoryOnConnect = true;\n"
                "                        if (colgramShimmerCapRunnable == null) {\n"
                "                            long colgramRemainCapMs = Math.max(1_000L, 25_000L - colgramShimmerElapsedMs);\n"
                "                            colgramShimmerCapRunnable = () -> {\n"
                "                                colgramShimmerCapRunnable = null;\n"
                "                                if (!finishing && firstLoading && messages.isEmpty()) {\n"
                "                                    colgramRetryHistoryOnConnect = true;\n"
                "                                    colgramExitShimmerCap();\n"
                "                                }\n"
                "                            };\n"
                "                            AndroidUtilities.runOnUIThread(colgramShimmerCapRunnable, colgramRemainCapMs);\n"
                "                        }\n"
                "                    }\n"
                "                    return;\n"
                "                }\n"
                "                if (colgramShimmerElapsedMs < 9_000L) {\n"
                "                    long colgramRemainNineSecMs = Math.max(500L, 9_000L - colgramShimmerElapsedMs);\n"
                "                    colgramNineSecRunnable = () -> {\n"
                "                        colgramNineSecRunnable = null;\n"
                "                        if (!finishing && firstLoading && messages.isEmpty()) {\n"
                "                            if (colgramCanRetry) {\n"
                "                                colgramRetryHistoryOnConnect = true;\n"
                "                            }\n"
                "                            colgramExitShimmerCap();\n"
                "                        }\n"
                "                    };\n"
                "                    AndroidUtilities.runOnUIThread(colgramNineSecRunnable, colgramRemainNineSecMs);\n"
                "                    return;\n"
                "                }\n"
                "                if (colgramCanRetry) {\n"
                "                    colgramRetryHistoryOnConnect = true;\n"
                "                }\n"
                "                colgramExitShimmerCap();\n"
                "            }\n"
                "        };\n"
                "        AndroidUtilities.runOnUIThread(colgramNineSecRunnable, 5_000L);"
            ),
        (
            "        // colgram-cg41-tracked-9s-runnable\n"
            "        // colgram-cg42-ninesec-no-global-nuke\n"
            "        // colgram-cg43-ninesec-5s-zombie-probe\n"
            "        // colgram-cg45-ninesec-no-global-reap\n"
            "        if (colgramNineSecRunnable != null) {\n"
            "            AndroidUtilities.cancelRunOnUIThread(colgramNineSecRunnable);\n"
            "        }\n"
            "        if (colgramEmptyLoadRetryCount == 0 || colgramShimmerStartElapsedMs == 0L) {\n"
            "            colgramShimmerStartElapsedMs = android.os.SystemClock.elapsedRealtime();\n"
            "        }\n"
            "        colgramNineSecRunnable = () -> {\n"
            "            colgramNineSecRunnable = null;\n"
            "            if (!finishing && firstLoading && messages.isEmpty()) {\n"
            "                // colgram-cg36-no-premature-empty-9s\n"
            "                // colgram-cg36-no-premature-empty-9s-v2\n"
            "                // colgram-cg40-no-premature-empty-9s-v4\n"
            "                resumeDelayedFragmentAnimation();\n"
            "                long colgramNowMs = android.os.SystemClock.elapsedRealtime();\n"
            "                if (colgramShimmerStartElapsedMs == 0L || colgramNowMs < colgramShimmerStartElapsedMs) {\n"
            "                    colgramShimmerStartElapsedMs = Math.max(0L, colgramNowMs - 5_000L);\n"
            "                }\n"
            "                long colgramShimmerElapsedMs = Math.max(0L, colgramNowMs - colgramShimmerStartElapsedMs);\n"
            "                boolean colgramWithinCap = colgramShimmerElapsedMs < 25_000L;\n"
            "                TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
            "                boolean colgramBotLocal = colgramMe != null && colgramMe.bot;\n"
            "                int colgramConnState = ConnectionsManager.getInstance(currentAccount).getConnectionState();\n"
            "                boolean colgramCanRetry = !forceHistoryEmpty && !colgramBotLocal\n"
            "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED);\n"
            "                TLRPC.Dialog colgramDialog = getMessagesController().dialogs_dict.get(dialog_id);\n"
            "                boolean colgramKnownNonEmpty = (colgramDialog != null && colgramDialog.top_message > 0)\n"
            "                        || (currentChat != null && ChatObject.isChannel(currentChat));\n"
            "                boolean colgramNoRecentMainDcRx6s = false;\n"
            "                try {\n"
            "                    colgramNoRecentMainDcRx6s = !org.colgram.core.ColgramDpiBypass.hasRecentMainDcRxWithin(6_000L);\n"
            "                } catch (Throwable ignored) {}\n"
            "                boolean colgramStalledUpdating = colgramConnState == ConnectionsManager.ConnectionStateUpdating\n"
            "                        && colgramNoRecentMainDcRx6s;\n"
            "                boolean colgramWaitingConnect = colgramConnState != ConnectionsManager.ConnectionStateConnected\n"
            "                        && !colgramStalledUpdating;\n"
            "                boolean colgramCanKickRetry = colgramCanRetry\n"
            "                        && colgramWithinCap\n"
            "                        && (colgramConnState == ConnectionsManager.ConnectionStateConnected || colgramStalledUpdating)\n"
            "                        && (!waitingForLoad.isEmpty() || colgramKnownNonEmpty)\n"
            "                        && colgramEmptyLoadRetryCount < 2;\n"
            "                boolean colgramDeferForConnect = colgramCanRetry && colgramWithinCap && colgramWaitingConnect;\n"
            "                if (colgramDeferForConnect || colgramCanKickRetry) {\n"
            "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
            "                    if (colgramCanKickRetry) {\n"
            "                        colgramEmptyLoadRetryCount++;\n"
            "                        final long colgramRetryDialogId = dialog_id;\n"
            "                        Utilities.globalQueue.postRunnable(() -> {\n"
            "                            boolean colgramNeedGlobalKick = false;\n"
            "                            try {\n"
            "                                int colgramLiveState = getConnectionsManager().getConnectionState();\n"
            "                                colgramNeedGlobalKick = !org.colgram.core.ColgramDpiBypass.hasRecentMainDcRxWithin(4_000L)\n"
            "                                        || (colgramLiveState == ConnectionsManager.ConnectionStateUpdating\n"
            "                                                && !org.colgram.core.ColgramDpiBypass.hasRecentMainDcRxWithin(6_000L));\n"
            "                            } catch (Throwable ignored) {}\n"
            "                            if (colgramNeedGlobalKick) {\n"
            "                                try {\n"
            "                                    if (org.colgram.core.ColgramWarpMasqueTunnel.isLocalSocksBridgeActive()) {\n"
            "                                        org.colgram.core.ColgramWarpMasqueTunnel.probeLocalBridgeLivenessOnWakeAsync(1_500L);\n"
            "                                    }\n"
            "                                } catch (Throwable ignored) {}\n"
            "                                try {\n"
            "                                    if (!org.colgram.core.ColgramDpiBypass.isOverlayVpnActive()) {\n"
            "                                        getConnectionsManager().checkConnection();\n"
            "                                    }\n"
            "                                } catch (Throwable ignored) {}\n"
            "                            }\n"
            "                            AndroidUtilities.runOnUIThread(() -> {\n"
            "                                if (!finishing && !forceHistoryEmpty && messages.isEmpty()\n"
            "                                        && dialog_id == colgramRetryDialogId\n"
            "                                        && getParentActivity() != null && fragmentView != null) {\n"
            "                                    colgramScheduleEmptyChatHistoryReload(true, true);\n"
            "                                }\n"
            "                            });\n"
            "                        });\n"
            "                    } else if (colgramDeferForConnect) {\n"
            "                        colgramRetryHistoryOnConnect = true;\n"
            "                        if (colgramShimmerCapRunnable == null) {\n"
            "                            long colgramRemainCapMs = Math.max(1_000L, 25_000L - colgramShimmerElapsedMs);\n"
            "                            colgramShimmerCapRunnable = () -> {\n"
            "                                colgramShimmerCapRunnable = null;\n"
            "                                if (!finishing && firstLoading && messages.isEmpty()) {\n"
            "                                    colgramRetryHistoryOnConnect = true;\n"
            "                                    colgramExitShimmerCap();\n"
            "                                }\n"
            "                            };\n"
            "                            AndroidUtilities.runOnUIThread(colgramShimmerCapRunnable, colgramRemainCapMs);\n"
            "                        }\n"
            "                    }\n"
            "                    return;\n"
            "                }\n"
            "                if (colgramShimmerElapsedMs < 9_000L) {\n"
            "                    long colgramRemainNineSecMs = Math.max(500L, 9_000L - colgramShimmerElapsedMs);\n"
            "                    colgramNineSecRunnable = () -> {\n"
            "                        colgramNineSecRunnable = null;\n"
            "                        if (!finishing && firstLoading && messages.isEmpty()) {\n"
            "                            if (colgramCanRetry) {\n"
            "                                colgramRetryHistoryOnConnect = true;\n"
            "                            }\n"
            "                            colgramExitShimmerCap();\n"
            "                        }\n"
            "                    };\n"
            "                    AndroidUtilities.runOnUIThread(colgramNineSecRunnable, colgramRemainNineSecMs);\n"
            "                    return;\n"
            "                }\n"
            "                if (colgramCanRetry) {\n"
            "                    colgramRetryHistoryOnConnect = true;\n"
            "                }\n"
            "                colgramExitShimmerCap();\n"
            "            }\n"
            "        };\n"
            "        AndroidUtilities.runOnUIThread(colgramNineSecRunnable, 5_000L);"
            ),
            (
            "        // colgram-cg41-tracked-9s-runnable\n"
            "        // colgram-cg42-ninesec-no-global-nuke\n"
            "        // colgram-cg43-ninesec-5s-zombie-probe\n"
            "        // colgram-cg45-ninesec-no-global-reap\n"
            "        // colgram-cg46-ninesec-healthy-rx-guard\n"
            "        if (colgramNineSecRunnable != null) {\n"
            "            AndroidUtilities.cancelRunOnUIThread(colgramNineSecRunnable);\n"
            "        }\n"
            "        if (colgramEmptyLoadRetryCount == 0 || colgramShimmerStartElapsedMs == 0L) {\n"
            "            colgramShimmerStartElapsedMs = android.os.SystemClock.elapsedRealtime();\n"
            "        }\n"
            "        colgramNineSecRunnable = () -> {\n"
            "            colgramNineSecRunnable = null;\n"
            "            if (!finishing && firstLoading && messages.isEmpty()) {\n"
            "                // colgram-cg36-no-premature-empty-9s\n"
            "                // colgram-cg36-no-premature-empty-9s-v2\n"
            "                // colgram-cg40-no-premature-empty-9s-v4\n"
            "                resumeDelayedFragmentAnimation();\n"
            "                long colgramNowMs = android.os.SystemClock.elapsedRealtime();\n"
            "                if (colgramShimmerStartElapsedMs == 0L || colgramNowMs < colgramShimmerStartElapsedMs) {\n"
            "                    colgramShimmerStartElapsedMs = Math.max(0L, colgramNowMs - 5_000L);\n"
            "                }\n"
            "                long colgramShimmerElapsedMs = Math.max(0L, colgramNowMs - colgramShimmerStartElapsedMs);\n"
            "                boolean colgramWithinCap = colgramShimmerElapsedMs < 25_000L;\n"
            "                TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
            "                boolean colgramBotLocal = colgramMe != null && colgramMe.bot;\n"
            "                int colgramConnState = ConnectionsManager.getInstance(currentAccount).getConnectionState();\n"
            "                boolean colgramCanRetry = !forceHistoryEmpty && !colgramBotLocal\n"
            "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED);\n"
            "                TLRPC.Dialog colgramDialog = getMessagesController().dialogs_dict.get(dialog_id);\n"
            "                boolean colgramKnownNonEmpty = (colgramDialog != null && colgramDialog.top_message > 0)\n"
            "                        || (currentChat != null && ChatObject.isChannel(currentChat));\n"
            "                boolean colgramHasRecentMainRx6s = false;\n"
            "                try {\n"
            "                    colgramHasRecentMainRx6s = org.colgram.core.ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(6_000L);\n"
            "                } catch (Throwable ignored) {}\n"
            "                boolean colgramNoRecentMainDcRx6s = !colgramHasRecentMainRx6s;\n"
            "                if ((colgramAwaitingChannelAccessHash || !waitingForLoad.isEmpty())\n"
            "                        && colgramConnState == ConnectionsManager.ConnectionStateConnected\n"
            "                        && colgramHasRecentMainRx6s\n"
            "                        && colgramWithinCap\n"
            "                        && colgramHealthyRxDeferCount < 2) {\n"
            "                    colgramHealthyRxDeferCount++;\n"
            "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
            "                    colgramNineSecRunnable = () -> {\n"
            "                        colgramNineSecRunnable = null;\n"
            "                        if (!finishing && firstLoading && messages.isEmpty()) {\n"
            "                            if (colgramAwaitingChannelAccessHash) {\n"
            "                                colgramStartSafeChannelAccessResolve(-dialog_id);\n"
            "                                return;\n"
            "                            }\n"
            "                            if (colgramCanRetry) {\n"
            "                                colgramRetryHistoryOnConnect = true;\n"
            "                            }\n"
            "                            colgramExitShimmerCap();\n"
            "                        }\n"
            "                    };\n"
            "                    AndroidUtilities.runOnUIThread(colgramNineSecRunnable, 5_000L);\n"
            "                    return;\n"
            "                }\n"
            "                boolean colgramStalledUpdating = colgramConnState == ConnectionsManager.ConnectionStateUpdating\n"
            "                        && colgramNoRecentMainDcRx6s;\n"
            "                boolean colgramWaitingConnect = colgramConnState != ConnectionsManager.ConnectionStateConnected\n"
            "                        && !colgramStalledUpdating;\n"
            "                boolean colgramCanKickRetry = !colgramAwaitingChannelAccessHash && colgramCanRetry\n"
            "                        && colgramWithinCap\n"
            "                        && (colgramConnState == ConnectionsManager.ConnectionStateConnected || colgramStalledUpdating)\n"
            "                        && (!waitingForLoad.isEmpty() || colgramKnownNonEmpty)\n"
            "                        && colgramEmptyLoadRetryCount < 2;\n"
            "                boolean colgramDeferForConnect = colgramCanRetry && colgramWithinCap && colgramWaitingConnect;\n"
            "                if (colgramDeferForConnect || colgramCanKickRetry) {\n"
            "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
            "                    if (colgramCanKickRetry) {\n"
            "                        colgramEmptyLoadRetryCount++;\n"
            "                        final long colgramRetryDialogId = dialog_id;\n"
            "                        Utilities.globalQueue.postRunnable(() -> {\n"
            "                            boolean colgramNeedGlobalKick = false;\n"
            "                            try {\n"
            "                                int colgramLiveState = getConnectionsManager().getConnectionState();\n"
            "                                colgramNeedGlobalKick = !org.colgram.core.ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(4_000L)\n"
            "                                        || (colgramLiveState == ConnectionsManager.ConnectionStateUpdating\n"
            "                                                && !org.colgram.core.ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(6_000L));\n"
            "                            } catch (Throwable ignored) {}\n"
            "                            if (colgramNeedGlobalKick) {\n"
            "                                try {\n"
            "                                    if (org.colgram.core.ColgramWarpMasqueTunnel.isLocalSocksBridgeActive()) {\n"
            "                                        org.colgram.core.ColgramWarpMasqueTunnel.probeLocalBridgeLivenessOnWakeAsync(1_500L);\n"
            "                                    }\n"
            "                                } catch (Throwable ignored) {}\n"
            "                                try {\n"
            "                                    if (!org.colgram.core.ColgramDpiBypass.isOverlayVpnActive()) {\n"
            "                                        getConnectionsManager().checkConnection();\n"
            "                                    }\n"
            "                                } catch (Throwable ignored) {}\n"
            "                            }\n"
            "                            AndroidUtilities.runOnUIThread(() -> {\n"
            "                                if (!finishing && !forceHistoryEmpty && messages.isEmpty()\n"
            "                                        && dialog_id == colgramRetryDialogId\n"
            "                                        && getParentActivity() != null && fragmentView != null) {\n"
            "                                    colgramScheduleEmptyChatHistoryReload(true, true);\n"
            "                                }\n"
            "                            });\n"
            "                        });\n"
            "                    } else if (colgramDeferForConnect) {\n"
            "                        colgramRetryHistoryOnConnect = true;\n"
            "                        if (colgramShimmerCapRunnable == null) {\n"
            "                            long colgramRemainCapMs = Math.max(1_000L, 25_000L - colgramShimmerElapsedMs);\n"
            "                            colgramShimmerCapRunnable = () -> {\n"
            "                                colgramShimmerCapRunnable = null;\n"
            "                                if (!finishing && firstLoading && messages.isEmpty()) {\n"
            "                                    colgramRetryHistoryOnConnect = true;\n"
            "                                    colgramExitShimmerCap();\n"
            "                                }\n"
            "                            };\n"
            "                            AndroidUtilities.runOnUIThread(colgramShimmerCapRunnable, colgramRemainCapMs);\n"
            "                        }\n"
            "                    }\n"
            "                    return;\n"
            "                }\n"
            "                if (colgramShimmerElapsedMs < 9_000L) {\n"
            "                    long colgramRemainNineSecMs = Math.max(500L, 9_000L - colgramShimmerElapsedMs);\n"
            "                    colgramNineSecRunnable = () -> {\n"
            "                        colgramNineSecRunnable = null;\n"
            "                        if (!finishing && firstLoading && messages.isEmpty()) {\n"
            "                            if (colgramCanRetry) {\n"
            "                                colgramRetryHistoryOnConnect = true;\n"
            "                            }\n"
            "                            colgramExitShimmerCap();\n"
            "                        }\n"
            "                    };\n"
            "                    AndroidUtilities.runOnUIThread(colgramNineSecRunnable, colgramRemainNineSecMs);\n"
            "                    return;\n"
            "                }\n"
            "                if (colgramCanRetry) {\n"
            "                    colgramRetryHistoryOnConnect = true;\n"
            "                }\n"
            "                colgramExitShimmerCap();\n"
            "            }\n"
            "        };\n"
            "        AndroidUtilities.runOnUIThread(colgramNineSecRunnable, 5_000L);"
            ),
        ],
        (
            "        // colgram-cg41-tracked-9s-runnable\n"
            "        // colgram-cg42-ninesec-no-global-nuke\n"
            "        // colgram-cg43-ninesec-5s-zombie-probe\n"
            "        // colgram-cg45-ninesec-no-global-reap\n"
            "        // colgram-cg46-ninesec-healthy-rx-guard\n"
            "        // colgram-cg46-shimmer-14s-cap\n"
            "        if (colgramNineSecRunnable != null) {\n"
            "            AndroidUtilities.cancelRunOnUIThread(colgramNineSecRunnable);\n"
            "        }\n"
            "        if (colgramEmptyLoadRetryCount == 0 || colgramShimmerStartElapsedMs == 0L) {\n"
            "            colgramShimmerStartElapsedMs = android.os.SystemClock.elapsedRealtime();\n"
            "        }\n"
            "        colgramNineSecRunnable = () -> {\n"
            "            colgramNineSecRunnable = null;\n"
            "            if (!finishing && firstLoading && messages.isEmpty()) {\n"
            "                // colgram-cg36-no-premature-empty-9s\n"
            "                // colgram-cg36-no-premature-empty-9s-v2\n"
            "                // colgram-cg40-no-premature-empty-9s-v4\n"
            "                resumeDelayedFragmentAnimation();\n"
            "                long colgramNowMs = android.os.SystemClock.elapsedRealtime();\n"
            "                if (colgramShimmerStartElapsedMs == 0L || colgramNowMs < colgramShimmerStartElapsedMs) {\n"
            "                    colgramShimmerStartElapsedMs = Math.max(0L, colgramNowMs - 5_000L);\n"
            "                }\n"
            "                long colgramShimmerElapsedMs = Math.max(0L, colgramNowMs - colgramShimmerStartElapsedMs);\n"
            "                boolean colgramWithinCap = colgramShimmerElapsedMs < 25_000L;\n"
            "                if (colgramAwaitingChannelAccessHash) {\n"
            "                    if (colgramShimmerElapsedMs >= 14_000L) {\n"
            "                        colgramAwaitingChannelAccessHash = false;\n"
            "                        colgramRetryChannelResolveOnConnect = false;\n"
            "                        colgramExitShimmerCap();\n"
            "                        return;\n"
            "                    }\n"
            "                    if (colgramShimmerCapRunnable == null) {\n"
            "                        long colgramResolveCapMs = Math.max(500L, 14_000L - colgramShimmerElapsedMs);\n"
            "                        colgramShimmerCapRunnable = () -> {\n"
            "                            colgramShimmerCapRunnable = null;\n"
            "                            if (!finishing && firstLoading && messages.isEmpty()) {\n"
            "                                colgramAwaitingChannelAccessHash = false;\n"
            "                                colgramRetryChannelResolveOnConnect = false;\n"
            "                                colgramExitShimmerCap();\n"
            "                            }\n"
            "                        };\n"
            "                        AndroidUtilities.runOnUIThread(colgramShimmerCapRunnable, colgramResolveCapMs);\n"
            "                    }\n"
            "                }\n"
            "                TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
            "                boolean colgramBotLocal = colgramMe != null && colgramMe.bot;\n"
            "                int colgramConnState = ConnectionsManager.getInstance(currentAccount).getConnectionState();\n"
            "                boolean colgramCanRetry = !forceHistoryEmpty && !colgramBotLocal\n"
            "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED);\n"
            "                TLRPC.Dialog colgramDialog = getMessagesController().dialogs_dict.get(dialog_id);\n"
            "                boolean colgramKnownNonEmpty = (colgramDialog != null && colgramDialog.top_message > 0)\n"
            "                        || (currentChat != null && ChatObject.isChannel(currentChat));\n"
            "                boolean colgramHasRecentMainRx6s = false;\n"
            "                try {\n"
            "                    colgramHasRecentMainRx6s = org.colgram.core.ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(6_000L);\n"
            "                } catch (Throwable ignored) {}\n"
            "                boolean colgramNoRecentMainDcRx6s = !colgramHasRecentMainRx6s;\n"
            "                if ((colgramAwaitingChannelAccessHash || !waitingForLoad.isEmpty())\n"
            "                        && colgramConnState == ConnectionsManager.ConnectionStateConnected\n"
            "                        && colgramHasRecentMainRx6s\n"
            "                        && colgramWithinCap\n"
            "                        && colgramHealthyRxDeferCount < 2) {\n"
            "                    colgramHealthyRxDeferCount++;\n"
            "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
            "                    colgramNineSecRunnable = () -> {\n"
            "                        colgramNineSecRunnable = null;\n"
            "                        if (!finishing && firstLoading && messages.isEmpty()) {\n"
            "                            if (colgramAwaitingChannelAccessHash) {\n"
            "                                long colgramInnerElapsedMs = Math.max(0L, android.os.SystemClock.elapsedRealtime() - colgramShimmerStartElapsedMs);\n"
            "                                if (colgramInnerElapsedMs >= 14_000L) {\n"
            "                                    colgramAwaitingChannelAccessHash = false;\n"
            "                                    colgramRetryChannelResolveOnConnect = false;\n"
            "                                    colgramExitShimmerCap();\n"
            "                                    return;\n"
            "                                }\n"
            "                                colgramStartSafeChannelAccessResolve(-dialog_id);\n"
            "                                if (colgramShimmerCapRunnable == null) {\n"
            "                                    long colgramRemainResolveMs = Math.max(500L, 14_000L - colgramInnerElapsedMs);\n"
            "                                    colgramShimmerCapRunnable = () -> {\n"
            "                                        colgramShimmerCapRunnable = null;\n"
            "                                        if (!finishing && firstLoading && messages.isEmpty()) {\n"
            "                                            colgramAwaitingChannelAccessHash = false;\n"
            "                                            colgramRetryChannelResolveOnConnect = false;\n"
            "                                            colgramExitShimmerCap();\n"
            "                                        }\n"
            "                                    };\n"
            "                                    AndroidUtilities.runOnUIThread(colgramShimmerCapRunnable, colgramRemainResolveMs);\n"
            "                                }\n"
            "                                return;\n"
            "                            }\n"
            "                            if (colgramCanRetry) {\n"
            "                                colgramRetryHistoryOnConnect = true;\n"
            "                            }\n"
            "                            colgramExitShimmerCap();\n"
            "                        }\n"
            "                    };\n"
            "                    AndroidUtilities.runOnUIThread(colgramNineSecRunnable, 5_000L);\n"
            "                    return;\n"
            "                }\n"
            "                boolean colgramStalledUpdating = colgramConnState == ConnectionsManager.ConnectionStateUpdating\n"
            "                        && colgramNoRecentMainDcRx6s;\n"
            "                boolean colgramWaitingConnect = colgramConnState != ConnectionsManager.ConnectionStateConnected\n"
            "                        && !colgramStalledUpdating;\n"
            "                boolean colgramCanKickRetry = !colgramAwaitingChannelAccessHash && colgramCanRetry\n"
            "                        && colgramWithinCap\n"
            "                        && (colgramConnState == ConnectionsManager.ConnectionStateConnected || colgramStalledUpdating)\n"
            "                        && (!waitingForLoad.isEmpty() || colgramKnownNonEmpty)\n"
            "                        && colgramEmptyLoadRetryCount < 2;\n"
            "                boolean colgramDeferForConnect = colgramCanRetry && colgramWithinCap && colgramWaitingConnect;\n"
            "                if (colgramDeferForConnect || colgramCanKickRetry) {\n"
            "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
            "                    if (colgramCanKickRetry) {\n"
            "                        colgramEmptyLoadRetryCount++;\n"
            "                        final long colgramRetryDialogId = dialog_id;\n"
            "                        Utilities.globalQueue.postRunnable(() -> {\n"
            "                            boolean colgramNeedGlobalKick = false;\n"
            "                            try {\n"
            "                                int colgramLiveState = getConnectionsManager().getConnectionState();\n"
            "                                colgramNeedGlobalKick = !org.colgram.core.ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(4_000L)\n"
            "                                        || (colgramLiveState == ConnectionsManager.ConnectionStateUpdating\n"
            "                                                && !org.colgram.core.ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(6_000L));\n"
            "                            } catch (Throwable ignored) {}\n"
            "                            if (colgramNeedGlobalKick) {\n"
            "                                try {\n"
            "                                    if (org.colgram.core.ColgramWarpMasqueTunnel.isLocalSocksBridgeActive()) {\n"
            "                                        org.colgram.core.ColgramWarpMasqueTunnel.probeLocalBridgeLivenessOnWakeAsync(1_500L);\n"
            "                                    }\n"
            "                                } catch (Throwable ignored) {}\n"
            "                                try {\n"
            "                                    if (!org.colgram.core.ColgramDpiBypass.isOverlayVpnActive()) {\n"
            "                                        getConnectionsManager().checkConnection();\n"
            "                                    }\n"
            "                                } catch (Throwable ignored) {}\n"
            "                            }\n"
            "                            AndroidUtilities.runOnUIThread(() -> {\n"
            "                                if (!finishing && !forceHistoryEmpty && messages.isEmpty()\n"
            "                                        && dialog_id == colgramRetryDialogId\n"
            "                                        && getParentActivity() != null && fragmentView != null) {\n"
            "                                    colgramScheduleEmptyChatHistoryReload(true, true);\n"
            "                                }\n"
            "                            });\n"
            "                        });\n"
            "                    } else if (colgramDeferForConnect) {\n"
            "                        colgramRetryHistoryOnConnect = true;\n"
            "                        if (colgramShimmerCapRunnable == null) {\n"
            "                            long colgramRemainCapMs = Math.max(1_000L, 25_000L - colgramShimmerElapsedMs);\n"
            "                            colgramShimmerCapRunnable = () -> {\n"
            "                                colgramShimmerCapRunnable = null;\n"
            "                                if (!finishing && firstLoading && messages.isEmpty()) {\n"
            "                                    colgramRetryHistoryOnConnect = true;\n"
            "                                    colgramAwaitingChannelAccessHash = false;\n"
            "                                    colgramRetryChannelResolveOnConnect = false;\n"
            "                                    colgramExitShimmerCap();\n"
            "                                }\n"
            "                            };\n"
            "                            AndroidUtilities.runOnUIThread(colgramShimmerCapRunnable, colgramRemainCapMs);\n"
            "                        }\n"
            "                    }\n"
            "                    return;\n"
            "                }\n"
            "                if (colgramShimmerElapsedMs < 9_000L) {\n"
            "                    long colgramRemainNineSecMs = Math.max(500L, 9_000L - colgramShimmerElapsedMs);\n"
            "                    colgramNineSecRunnable = () -> {\n"
            "                        colgramNineSecRunnable = null;\n"
            "                        if (!finishing && firstLoading && messages.isEmpty()) {\n"
            "                            if (colgramCanRetry) {\n"
            "                                colgramRetryHistoryOnConnect = true;\n"
            "                            }\n"
            "                            colgramExitShimmerCap();\n"
            "                        }\n"
            "                    };\n"
            "                    AndroidUtilities.runOnUIThread(colgramNineSecRunnable, colgramRemainNineSecMs);\n"
            "                    return;\n"
            "                }\n"
            "                if (colgramCanRetry) {\n"
            "                    colgramRetryHistoryOnConnect = true;\n"
            "                }\n"
            "                colgramExitShimmerCap();\n"
            "            }\n"
            "        };\n"
            "        AndroidUtilities.runOnUIThread(colgramNineSecRunnable, 5_000L);"
        ),
        "ChatActivity 5s check protects healthy in-flight Main-DC getHistory requests and enforces 14s hard cap on channel resolve shimmer (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-shimmer-14s-cap",
    )

    # 2b. CG51 + CG63: Under NetPulse-Mobile V2, ChatActivity's 9s/5s stalled-load kick reaps wedged
    #     interactive flows (when Main-DC RX is silent) + wakes MasqueH2Engine + triggers checkConnection()
    #     instead of being a no-op whenever H2 PINGs are alive.
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                            if (colgramNeedGlobalKick) {\n"
                "                                // colgram-cg51-netpulse-v2-chat9s\n"
                "                                if (org.colgram.core.ColgramConfig.isNetPulseMobileV2Enabled()) {\n"
                "                                    try {\n"
                "                                        org.colgram.core.net.MasqueH2Engine.onWakePulse();\n"
                "                                    } catch (Throwable ignored) {}\n"
                "                                } else {\n"
                "                                    try {\n"
                "                                        if (org.colgram.core.ColgramWarpMasqueTunnel.isLocalSocksBridgeActive()) {\n"
                "                                            org.colgram.core.ColgramWarpMasqueTunnel.probeLocalBridgeLivenessOnWakeAsync(1_500L);\n"
                "                                        }\n"
                "                                    } catch (Throwable ignored) {}\n"
                "                                    try {\n"
                "                                        if (!org.colgram.core.ColgramDpiBypass.isOverlayVpnActive()) {\n"
                "                                            getConnectionsManager().checkConnection();\n"
                "                                        }\n"
                "                                    } catch (Throwable ignored) {}\n"
                "                                }\n"
                "                            }"
            ),
            (
                "                            if (colgramNeedGlobalKick) {\n"
                "                                try {\n"
                "                                    if (org.colgram.core.ColgramWarpMasqueTunnel.isLocalSocksBridgeActive()) {\n"
                "                                        org.colgram.core.ColgramWarpMasqueTunnel.probeLocalBridgeLivenessOnWakeAsync(1_500L);\n"
                "                                    }\n"
                "                                } catch (Throwable ignored) {}\n"
                "                                try {\n"
                "                                    if (!org.colgram.core.ColgramDpiBypass.isOverlayVpnActive()) {\n"
                "                                        getConnectionsManager().checkConnection();\n"
                "                                    }\n"
                "                                } catch (Throwable ignored) {}\n"
                "                            }"
            ),
            (
                "                            if (colgramNeedGlobalKick) {\n"
                "                                try {\n"
                "                                    if (org.colgram.core.ColgramWarpMasqueTunnel.isLocalSocksBridgeActive()) {\n"
                "                                        org.colgram.core.ColgramWarpMasqueTunnel.probeLocalBridgeLivenessOnWakeAsync(1_500L);\n"
                "                                    }\n"
                "                                } catch (Throwable ignored) {}\n"
                "                                try {\n"
                "                                    if (!org.colgram.core.ColgramDpiBypass.isOverlayVpnActive()) {\n"
                "                                        if (!org.colgram.core.ColgramDpiBypass.hasRecentMainDcRxWithin(6_000L)) {\n"
                "                                            org.colgram.core.ColgramDpiBypass.reapWedgedUpdatingMainDcSessions(6_000L);\n"
                "                                        }\n"
                "                                        getConnectionsManager().checkConnection();\n"
                "                                    }\n"
                "                                } catch (Throwable ignored) {}\n"
                "                            }"
            ),
        ],
        (
            "                            if (colgramNeedGlobalKick) {\n"
            "                                // colgram-cg51-netpulse-v2-chat9s\n"
            "                                // colgram-cg63-v2-chat9s-reap-check\n"
            "                                if (org.colgram.core.ColgramDpiBypass.isNetPulseV2Active()) {\n"
            "                                    try {\n"
            "                                        if (!org.colgram.core.ColgramDpiBypass.isOverlayVpnActive()) {\n"
            "                                            if (!org.colgram.core.net.MasqueH2Engine.hasRecentMainDcFlowRxWithin(6_000L)) {\n"
            "                                                org.colgram.core.net.MasqueH2Engine.reapWedgedInteractiveFlows(6_000L);\n"
            "                                            }\n"
            "                                            org.colgram.core.net.MasqueH2Engine.onWakePulse();\n"
            "                                            getConnectionsManager().checkConnection();\n"
            "                                        } else {\n"
            "                                            org.colgram.core.net.MasqueH2Engine.onWakePulse();\n"
            "                                        }\n"
            "                                    } catch (Throwable ignored) {}\n"
            "                                } else {\n"
            "                                    try {\n"
            "                                        if (org.colgram.core.ColgramWarpMasqueTunnel.isLocalSocksBridgeActive()) {\n"
            "                                            org.colgram.core.ColgramWarpMasqueTunnel.probeLocalBridgeLivenessOnWakeAsync(1_500L);\n"
            "                                        }\n"
            "                                    } catch (Throwable ignored) {}\n"
            "                                    try {\n"
            "                                        if (!org.colgram.core.ColgramDpiBypass.isOverlayVpnActive()) {\n"
            "                                            getConnectionsManager().checkConnection();\n"
            "                                        }\n"
            "                                    } catch (Throwable ignored) {}\n"
            "                                }\n"
            "                            }"
        ),
        "ChatActivity 9s/5s stalled-load kick reaps wedged V2 interactive flows + checkConnection() under NetPulse-Mobile V2 (CG51+CG63)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg63-v2-chat9s-reap-check",
    )

    # 3. Clean up retry runnable in onFragmentDestroy
    changed |= _patch_eol_variants(
        path,
        [
            "    @Override\n"
            "    public void onFragmentDestroy() {\n"
            "        // colgram-cg36-destroy-cancel-retry\n"
            "        colgramCancelEmptyRetry();\n"
            "        colgramRetryHistoryOnConnect = false;\n"
            "        super.onFragmentDestroy();",
            "    @Override\n"
            "    public void onFragmentDestroy() {\n"
            "        super.onFragmentDestroy();",
        ],
        (
            "    @Override\n"
            "    public void onFragmentDestroy() {\n"
            "        // colgram-cg36-destroy-cancel-retry\n"
            "        // colgram-cg46-destroy-hide-preview\n"
            "        colgramCancelEmptyRetry();\n"
            "        colgramHideNewsPreviewCard();\n"
            "        colgramRetryHistoryOnConnect = false;\n"
            "        super.onFragmentDestroy();"
        ),
        "ChatActivity cancel pending empty-chat retry and clear preview card in onFragmentDestroy (CG36+CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-destroy-hide-preview",
    )

    # 4. Hoist colgramDeferEmptyView into outer messagesDidLoad scope so line 22504 can guard showProgressView(false)
    changed |= _patch_eol_variants(
        path,
        [
            "        if (forwardEndReached[loadIndex] && loadIndex != 1) {\n"
            "            first_unread_id = 0;\n"
            "            last_message_id = 0;\n"
            "            createUnreadMessageAfterId = 0;\n"
            "        }\n\n"
            "        if (load_type == 1) {",
        ],
        (
            "        if (forwardEndReached[loadIndex] && loadIndex != 1) {\n"
            "            first_unread_id = 0;\n"
            "            last_message_id = 0;\n"
            "            createUnreadMessageAfterId = 0;\n"
            "        }\n\n"
            "        // colgram-cg40-defer-progress-guard\n"
            "        boolean colgramDeferEmptyView = false;\n"
            "        if (load_type == 1) {"
        ),
        "ChatActivity hoist colgramDeferEmptyView before load_type branch (CG40)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg40-defer-progress-guard",
    )

    # 4b. In didReceivedNotification_messagesDidLoad:
    #     a) If LOAD_AROUND_MESSAGE (!isCache) returned 0 messages (e.g. deleted News post),
    #        automatically fall back to loading latest channel posts (load_type = 2) instead of «Здесь ничего нет».
    #     b) CG39 RC5: Defer emptyViewContainer on ANY empty cache delivery
    #        (first && messages.isEmpty() && isCache && !isEnd && !forceHistoryEmpty) REGARDLESS of
    #        colgramConnState — NEVER flash «Здесь ничего нет» on a cache miss before server RPC returns!
    #     c) Clear retry flags & shimmer timestamp once real messages arrive.
    if "// colgram-cg36-messagesdidload-empty-guard" in _read_norm(path)[0]:
        changed |= _patch_eol_variants(
            path,
            [
                "                // colgram-cg36-messagesdidload-empty-guard\n"
                "                // colgram-cg40-reset-shimmer-ts\n"
                "                if (!messages.isEmpty()) {\n"
                "                    colgramRetryHistoryOnConnect = false;\n"
                "                    colgramEmptyLoadRetryCount = 0;\n"
                "                    colgramShimmerStartElapsedMs = 0L;\n"
                "                    colgramCancelEmptyRetry();\n"
                "                }",
                "                // colgram-cg36-messagesdidload-empty-guard\n"
                "                if (!messages.isEmpty()) {\n"
                "                    colgramRetryHistoryOnConnect = false;\n"
                "                    colgramEmptyLoadRetryCount = 0;\n"
                "                    colgramCancelEmptyRetry();\n"
                "                }",
            ],
            (
                "                // colgram-cg36-messagesdidload-empty-guard\n"
                "                // colgram-cg40-reset-shimmer-ts\n"
                "                // colgram-cg42-reset-cache-around-flag\n"
                "                if (!messages.isEmpty()) {\n"
                "                    colgramRetryHistoryOnConnect = false;\n"
                "                    colgramEmptyLoadRetryCount = 0;\n"
                "                    colgramShimmerStartElapsedMs = 0L;\n"
                "                    colgramCacheAroundServerDispatched = false;\n"
                "                    colgramCancelEmptyRetry();\n"
                "                }"
            ),
            "ChatActivity reset shimmer timestamp & cache-around dispatch flag when messages arrive (CG40+CG42)",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg42-reset-cache-around-flag",
        )
        changed |= _patch_eol_variants(
            path,
            [
                "                if (first && !colgramDeferEmptyView) {\n"
                "                    if (chatListView != null) {\n"
                "                        AndroidUtilities.runOnUIThread(() -> {\n"
                "                            if (finishing || colgramRetryHistoryOnConnect || !messages.isEmpty()) {\n"
                "                                return;\n"
                "                            }",
            ],
            (
                "                if (first && !colgramDeferEmptyView) {\n"
                "                    if (chatListView != null) {\n"
                "                        AndroidUtilities.runOnUIThread(() -> {\n"
                "                            // colgram-cg36-messagesdidload-empty-guard-v2\n"
                "                            if (finishing || chatListView == null || getParentActivity() == null || colgramRetryHistoryOnConnect || !messages.isEmpty()) {\n"
                "                                return;\n"
                "                            }"
            ),
            "ChatActivity guard messagesDidLoad delayed empty view against null chatListView/parent (CG36 v2 upgrade)",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg36-messagesdidload-empty-guard-v2",
        )
        changed |= _patch_eol_variants(
            path,
            [
                "                boolean colgramDeferEmptyView = false;\n"
                "                if (first && messages.isEmpty() && isCache && !isEnd && !forceHistoryEmpty\n"
                "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED)) {\n"
                "                    // colgram-cg39-defer-empty-cache-any-state\n"
                "                    TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
                "                    boolean colgramBotLocal = colgramMe != null && colgramMe.bot;\n"
                "                    if (!colgramBotLocal) {\n"
                "                        colgramDeferEmptyView = true;\n"
                "                        colgramRetryHistoryOnConnect = true;\n"
                "                        endReached[0] = endReached[1] = false;\n"
                "                        loading = true;\n"
                "                        showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "                    }\n"
                "                }",
                "                boolean colgramDeferEmptyView = false;\n"
                "                if (first && messages.isEmpty() && isCache && !isEnd && !forceHistoryEmpty\n"
                "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED)) {\n"
                "                    TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
                "                    boolean colgramBotLocal = colgramMe != null && colgramMe.bot;\n"
                "                    int colgramConnState = ConnectionsManager.getInstance(currentAccount).getConnectionState();\n"
                "                    if (!colgramBotLocal && colgramConnState != ConnectionsManager.ConnectionStateConnected) {\n"
                "                        colgramDeferEmptyView = true;\n"
                "                        colgramRetryHistoryOnConnect = true;\n"
                "                        endReached[0] = endReached[1] = false;\n"
                "                        loading = true;\n"
                "                        showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "                    }\n"
                "                }",
            ],
            (
                "                // colgram-cg40-defer-empty-no-shadow\n"
                "                colgramDeferEmptyView = false;\n"
                "                if (first && messages.isEmpty() && isCache && !isEnd && !forceHistoryEmpty\n"
                "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED)) {\n"
                "                    // colgram-cg39-defer-empty-cache-any-state\n"
                "                    TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
                "                    boolean colgramBotLocal = colgramMe != null && colgramMe.bot;\n"
                "                    if (!colgramBotLocal) {\n"
                "                        colgramDeferEmptyView = true;\n"
                "                        colgramRetryHistoryOnConnect = true;\n"
                "                        endReached[0] = endReached[1] = false;\n"
                "                        loading = true;\n"
                "                        showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "                    }\n"
                "                }"
            ),
            "ChatActivity assign hoisted colgramDeferEmptyView on empty cache miss (CG39+CG40)",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg40-defer-empty-no-shadow",
        )
        changed |= _patch_eol_variants(
            path,
            [
                (
                    "                } else if (!isCache && load_type == MessagesController.LOAD_AROUND_MESSAGE\n"
                    "                        && startLoadFromMessageId != 0 && !colgramAroundFallbackTried\n"
                    "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED)) {\n"
                    "                    colgramAroundFallbackTried = true;\n"
                    "                    startLoadFromMessageId = 0;\n"
                    "                    showScrollToMessageError = false;\n"
                    "                    endReached[0] = endReached[1] = false;\n"
                    "                    forwardEndReached[0] = forwardEndReached[1] = false;\n"
                    "                    loading = true;\n"
                    "                    firstLoading = true;\n"
                    "                    waitingForLoad.add(lastLoadIndex);\n"
                    "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                    "                    getMessagesController().loadMessages(dialog_id, mergeDialogId, loadInfo, initialMessagesSize, 0, 0, false, 0, classGuid, 2, 0, chatMode, threadMessageId, replyMaxReadId, lastLoadIndex++, isTopic);\n"
                    "                    return;\n"
                    "                } else if (isCache && load_type == MessagesController.LOAD_AROUND_MESSAGE\n"
                    "                        && messages.isEmpty() && waitingForLoad.isEmpty()\n"
                    "                        && !forceHistoryEmpty && !colgramCacheAroundServerDispatched\n"
                    "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED)) {\n"
                    "                    // colgram-cg42-cache-around-empty-fallback\n"
                    "                    TLRPC.User colgramMeAround = getUserConfig().getCurrentUser();\n"
                    "                    boolean colgramBotAround = colgramMeAround != null && colgramMeAround.bot;\n"
                    "                    if (!colgramBotAround) {\n"
                    "                        colgramCacheAroundServerDispatched = true;\n"
                    "                        int colgramAroundTargetId = startLoadFromMessageId;\n"
                    "                        int colgramFallbackLoadType = colgramAroundTargetId != 0 ? MessagesController.LOAD_AROUND_MESSAGE : 2;\n"
                    "                        showScrollToMessageError = false;\n"
                    "                        endReached[0] = endReached[1] = false;\n"
                    "                        forwardEndReached[0] = forwardEndReached[1] = false;\n"
                    "                        cacheEndReached[0] = cacheEndReached[1] = false;\n"
                    "                        loading = true;\n"
                    "                        firstLoading = true;\n"
                    "                        colgramDeferEmptyView = true;\n"
                    "                        waitingForLoad.add(lastLoadIndex);\n"
                    "                        showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                    "                        getMessagesController().colgramClearServerQueryCooldown(dialog_id, threadMessageId);\n"
                    "                        getMessagesController().loadMessages(dialog_id, mergeDialogId, loadInfo, initialMessagesSize, colgramAroundTargetId, 0, false, 0, classGuid, colgramFallbackLoadType, 0, chatMode, threadMessageId, replyMaxReadId, lastLoadIndex++, isTopic);\n"
                    "                        return;\n"
                    "                    }\n"
                    "                } else if (!isCache) {\n"
                    "                    // colgram-cg41-clear-retry-confirmed-empty\n"
                    "                    colgramRetryHistoryOnConnect = false;\n"
                    "                    colgramEmptyLoadRetryCount = 0;\n"
                    "                    colgramShimmerStartElapsedMs = 0L;\n"
                    "                    colgramCancelEmptyRetry();\n"
                    "                }\n"
                    "                // colgram-cg40-defer-empty-no-shadow"
                ),
                (
                    "                } else if (!isCache && load_type == MessagesController.LOAD_AROUND_MESSAGE\n"
                    "                        && startLoadFromMessageId != 0 && !colgramAroundFallbackTried\n"
                    "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED)) {\n"
                    "                    colgramAroundFallbackTried = true;\n"
                    "                    startLoadFromMessageId = 0;\n"
                    "                    showScrollToMessageError = false;\n"
                    "                    endReached[0] = endReached[1] = false;\n"
                    "                    forwardEndReached[0] = forwardEndReached[1] = false;\n"
                    "                    loading = true;\n"
                    "                    firstLoading = true;\n"
                    "                    waitingForLoad.add(lastLoadIndex);\n"
                    "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                    "                    getMessagesController().loadMessages(dialog_id, mergeDialogId, loadInfo, initialMessagesSize, 0, 0, false, 0, classGuid, 2, 0, chatMode, threadMessageId, replyMaxReadId, lastLoadIndex++, isTopic);\n"
                    "                    return;\n"
                    "                } else if (!isCache) {\n"
                    "                    // colgram-cg41-clear-retry-confirmed-empty\n"
                    "                    colgramRetryHistoryOnConnect = false;\n"
                    "                    colgramEmptyLoadRetryCount = 0;\n"
                    "                    colgramShimmerStartElapsedMs = 0L;\n"
                    "                    colgramCancelEmptyRetry();\n"
                    "                }\n"
                    "                // colgram-cg40-defer-empty-no-shadow"
                ),
                (
                    "                } else if (!isCache && load_type == MessagesController.LOAD_AROUND_MESSAGE\n"
                    "                        && startLoadFromMessageId != 0 && !colgramAroundFallbackTried\n"
                    "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED)) {\n"
                    "                    colgramAroundFallbackTried = true;\n"
                    "                    startLoadFromMessageId = 0;\n"
                    "                    showScrollToMessageError = false;\n"
                    "                    endReached[0] = endReached[1] = false;\n"
                    "                    forwardEndReached[0] = forwardEndReached[1] = false;\n"
                    "                    loading = true;\n"
                    "                    firstLoading = true;\n"
                    "                    waitingForLoad.add(lastLoadIndex);\n"
                    "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                    "                    getMessagesController().loadMessages(dialog_id, mergeDialogId, loadInfo, initialMessagesSize, 0, 0, false, 0, classGuid, 2, 0, chatMode, threadMessageId, replyMaxReadId, lastLoadIndex++, isTopic);\n"
                    "                    return;\n"
                    "                }\n"
                    "                // colgram-cg40-defer-empty-no-shadow"
                ),
            ],
            (
                "                } else if (!isCache && load_type == MessagesController.LOAD_AROUND_MESSAGE\n"
                "                        && startLoadFromMessageId != 0 && !colgramAroundFallbackTried\n"
                "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED)) {\n"
                "                    colgramAroundFallbackTried = true;\n"
                "                    startLoadFromMessageId = 0;\n"
                "                    showScrollToMessageError = false;\n"
                "                    endReached[0] = endReached[1] = false;\n"
                "                    forwardEndReached[0] = forwardEndReached[1] = false;\n"
                "                    loading = true;\n"
                "                    firstLoading = true;\n"
                "                    colgramDeferEmptyView = true;\n"
                "                    waitingForLoad.add(lastLoadIndex);\n"
                "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "                    getMessagesController().colgramClearServerQueryCooldown(dialog_id, threadMessageId);\n"
                "                    getMessagesController().loadMessages(dialog_id, mergeDialogId, loadInfo, initialMessagesSize, 0, 0, false, 0, classGuid, 2, 0, chatMode, threadMessageId, replyMaxReadId, lastLoadIndex++, isTopic);\n"
                "                    return;\n"
                "                } else if (isCache && load_type == MessagesController.LOAD_AROUND_MESSAGE\n"
                "                        && messages.isEmpty() && !waitingForLoad.contains(0)\n"
                "                        && !forceHistoryEmpty && !colgramCacheAroundServerDispatched\n"
                "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED)) {\n"
                "                    // colgram-cg42-cache-around-empty-fallback\n"
                "                    TLRPC.User colgramMeAround = getUserConfig().getCurrentUser();\n"
                "                    boolean colgramBotAround = colgramMeAround != null && colgramMeAround.bot;\n"
                "                    if (!colgramBotAround) {\n"
                "                        colgramCacheAroundServerDispatched = true;\n"
                "                        int colgramAroundTargetId = startLoadFromMessageId;\n"
                "                        int colgramFallbackLoadType = colgramAroundTargetId != 0 ? MessagesController.LOAD_AROUND_MESSAGE : 2;\n"
                "                        showScrollToMessageError = false;\n"
                "                        endReached[0] = endReached[1] = false;\n"
                "                        forwardEndReached[0] = forwardEndReached[1] = false;\n"
                "                        cacheEndReached[0] = cacheEndReached[1] = false;\n"
                "                        loading = true;\n"
                "                        firstLoading = true;\n"
                "                        colgramDeferEmptyView = true;\n"
                "                        waitingForLoad.add(lastLoadIndex);\n"
                "                        showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "                        getMessagesController().colgramClearServerQueryCooldown(dialog_id, threadMessageId);\n"
                "                        getMessagesController().loadMessages(dialog_id, mergeDialogId, loadInfo, initialMessagesSize, colgramAroundTargetId, 0, false, 0, classGuid, colgramFallbackLoadType, 0, chatMode, threadMessageId, replyMaxReadId, lastLoadIndex++, isTopic);\n"
                "                        return;\n"
                "                    }\n"
                "                } else if (!isCache) {\n"
                "                    // colgram-cg41-clear-retry-confirmed-empty\n"
                "                    // colgram-cg45-around-transient-retry\n"
                "                    final int colgramConnNow = ConnectionsManager.getInstance(currentAccount).getConnectionState();\n"
                "                    final boolean colgramBotEmpty = getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot;\n"
                "                    final boolean colgramTransientEmpty = !forceHistoryEmpty && !colgramBotEmpty\n"
                "                            && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED)\n"
                "                            && (colgramConnNow != ConnectionsManager.ConnectionStateConnected\n"
                "                                    || (colgramAroundFallbackTried && colgramEmptyLoadRetryCount < 2));\n"
                "                    if (colgramTransientEmpty) {\n"
                "                        colgramDeferEmptyView = true;\n"
                "                        colgramRetryHistoryOnConnect = true;\n"
                "                        endReached[0] = endReached[1] = false;\n"
                "                        loading = true;\n"
                "                        showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "                        if (colgramConnNow == ConnectionsManager.ConnectionStateConnected) {\n"
                "                            colgramEmptyLoadRetryCount++;\n"
                "                            colgramScheduleEmptyChatHistoryReload(false, true);\n"
                "                        }\n"
                "                        return;\n"
                "                    }\n"
                "                    colgramRetryHistoryOnConnect = false;\n"
                "                    colgramEmptyLoadRetryCount = 0;\n"
                "                    colgramShimmerStartElapsedMs = 0L;\n"
                "                    colgramCancelEmptyRetry();\n"
                "                }\n"
                "                // colgram-cg40-defer-empty-no-shadow"
            ),
            "ChatActivity ignore pending MODE_SCHEDULED in LOAD_AROUND cache fallback and defer transient empty fallback slices (CG41+CG42+CG45)",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg45-around-transient-retry",
        )
    else:
        changed |= _patch_eol_variants(
            path,
            [
                "                if (first) {\n"
                "                    if (chatListView != null) {\n"
                "                        AndroidUtilities.runOnUIThread(() -> {\n"
                "                            createEmptyView(false);\n"
                "                            if (!fragmentBeginToShow) {\n"
                "                                chatListView.setAnimateEmptyView(false, 0);\n"
                "                                chatListView.setEmptyView(emptyViewContainer);\n"
                "                                chatListView.setAnimateEmptyView(true, RecyclerListView.EMPTY_VIEW_ANIMATION_TYPE_ALPHA_SCALE);\n"
                "                            } else {\n"
                "                                chatListView.setEmptyView(emptyViewContainer);\n"
                "                            }\n"
                "                        });\n"
                "                    }\n"
                "                }",
            ],
            (
                "                // colgram-cg36-messagesdidload-empty-guard\n"
                "                // colgram-cg40-reset-shimmer-ts\n"
                "                // colgram-cg42-reset-cache-around-flag\n"
                "                // colgram-cg46-around-empty-fallback\n"
                "                if (!messages.isEmpty()) {\n"
                "                    colgramRetryHistoryOnConnect = false;\n"
                "                    colgramEmptyLoadRetryCount = 0;\n"
                "                    colgramHealthyRxDeferCount = 0;\n"
                "                    colgramShimmerStartElapsedMs = 0L;\n"
                "                    colgramCacheAroundServerDispatched = false;\n"
                "                    colgramCancelEmptyRetry();\n"
                "                } else if (!isCache && (load_type == MessagesController.LOAD_AROUND_MESSAGE || loaded_max_id != 0)\n"
                "                        && startLoadFromMessageId != 0 && !colgramAroundFallbackTried\n"
                "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED)) {\n"
                "                    colgramAroundFallbackTried = true;\n"
                "                    startLoadFromMessageId = 0;\n"
                "                    needSelectFromMessageId = false;\n"
                "                    showScrollToMessageError = false;\n"
                "                    endReached[0] = endReached[1] = false;\n"
                "                    forwardEndReached[0] = forwardEndReached[1] = false;\n"
                "                    loading = true;\n"
                "                    firstLoading = true;\n"
                "                    colgramDeferEmptyView = true;\n"
                "                    waitingForLoad.add(lastLoadIndex);\n"
                "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "                    getMessagesController().colgramClearServerQueryCooldown(dialog_id, threadMessageId);\n"
                "                    getMessagesController().loadMessages(dialog_id, mergeDialogId, loadInfo, initialMessagesSize, 0, 0, false, 0, classGuid, 2, 0, chatMode, threadMessageId, replyMaxReadId, lastLoadIndex++, isTopic);\n"
                "                    return;\n"
                "                } else if (isCache && load_type == MessagesController.LOAD_AROUND_MESSAGE\n"
                "                        && messages.isEmpty() && !waitingForLoad.contains(0)\n"
                "                        && !forceHistoryEmpty && !colgramCacheAroundServerDispatched\n"
                "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED)) {\n"
                "                    // colgram-cg42-cache-around-empty-fallback\n"
                "                    TLRPC.User colgramMeAround = getUserConfig().getCurrentUser();\n"
                "                    boolean colgramBotAround = colgramMeAround != null && colgramMeAround.bot;\n"
                "                    if (!colgramBotAround) {\n"
                "                        colgramCacheAroundServerDispatched = true;\n"
                "                        int colgramAroundTargetId = startLoadFromMessageId;\n"
                "                        int colgramFallbackLoadType = colgramAroundTargetId != 0 ? MessagesController.LOAD_AROUND_MESSAGE : 2;\n"
                "                        showScrollToMessageError = false;\n"
                "                        endReached[0] = endReached[1] = false;\n"
                "                        forwardEndReached[0] = forwardEndReached[1] = false;\n"
                "                        cacheEndReached[0] = cacheEndReached[1] = false;\n"
                "                        loading = true;\n"
                "                        firstLoading = true;\n"
                "                        colgramDeferEmptyView = true;\n"
                "                        waitingForLoad.add(lastLoadIndex);\n"
                "                        showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "                        getMessagesController().colgramClearServerQueryCooldown(dialog_id, threadMessageId);\n"
                "                        getMessagesController().loadMessages(dialog_id, mergeDialogId, loadInfo, initialMessagesSize, colgramAroundTargetId, 0, false, 0, classGuid, colgramFallbackLoadType, 0, chatMode, threadMessageId, replyMaxReadId, lastLoadIndex++, isTopic);\n"
                "                        return;\n"
                "                    }\n"
                "                } else if (!isCache) {\n"
                "                    // colgram-cg41-clear-retry-confirmed-empty\n"
                "                    // colgram-cg45-around-transient-retry\n"
                "                    final int colgramConnNow = ConnectionsManager.getInstance(currentAccount).getConnectionState();\n"
                "                    final boolean colgramBotEmpty = getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot;\n"
                "                    final boolean colgramTransientEmpty = !forceHistoryEmpty && !colgramBotEmpty\n"
                "                            && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED)\n"
                "                            && (colgramConnNow != ConnectionsManager.ConnectionStateConnected\n"
                "                                    || (colgramAroundFallbackTried && colgramEmptyLoadRetryCount < 2));\n"
                "                    if (colgramTransientEmpty) {\n"
                "                        colgramDeferEmptyView = true;\n"
                "                        colgramRetryHistoryOnConnect = true;\n"
                "                        endReached[0] = endReached[1] = false;\n"
                "                        loading = true;\n"
                "                        showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "                        if (colgramConnNow == ConnectionsManager.ConnectionStateConnected) {\n"
                "                            colgramEmptyLoadRetryCount++;\n"
                "                            colgramScheduleEmptyChatHistoryReload(false, true);\n"
                "                        }\n"
                "                        return;\n"
                "                    }\n"
                "                    colgramRetryHistoryOnConnect = false;\n"
                "                    colgramEmptyLoadRetryCount = 0;\n"
                "                    colgramShimmerStartElapsedMs = 0L;\n"
                "                    colgramCancelEmptyRetry();\n"
                "                }\n"
                "                // colgram-cg40-defer-empty-no-shadow\n"
                "                colgramDeferEmptyView = false;\n"
                "                if (first && messages.isEmpty() && isCache && !isEnd && !forceHistoryEmpty\n"
                "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED)) {\n"
                "                    // colgram-cg39-defer-empty-cache-any-state\n"
                "                    TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
                "                    boolean colgramBotLocal = colgramMe != null && colgramMe.bot;\n"
                "                    if (!colgramBotLocal) {\n"
                "                        colgramDeferEmptyView = true;\n"
                "                        colgramRetryHistoryOnConnect = true;\n"
                "                        endReached[0] = endReached[1] = false;\n"
                "                        loading = true;\n"
                "                        showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "                    }\n"
                "                }\n"
                "                if (first && !colgramDeferEmptyView) {\n"
                "                    if (chatListView != null) {\n"
                "                        AndroidUtilities.runOnUIThread(() -> {\n"
                "                            // colgram-cg36-messagesdidload-empty-guard-v2\n"
                "                            if (finishing || chatListView == null || getParentActivity() == null || colgramRetryHistoryOnConnect || !messages.isEmpty()) {\n"
                "                                return;\n"
                "                            }\n"
                "                            createEmptyView(false);\n"
                "                            if (!fragmentBeginToShow) {\n"
                "                                chatListView.setAnimateEmptyView(false, 0);\n"
                "                                chatListView.setEmptyView(emptyViewContainer);\n"
                "                                chatListView.setAnimateEmptyView(true, RecyclerListView.EMPTY_VIEW_ANIMATION_TYPE_ALPHA_SCALE);\n"
                "                            } else {\n"
                "                                chatListView.setEmptyView(emptyViewContainer);\n"
                "                            }\n"
                "                        });\n"
                "                    }\n"
                "                }"
            ),
            "ChatActivity guard messagesDidLoad empty view, defer transient empty fallback slices, and ignore MODE_SCHEDULED in LOAD_AROUND cache fallback (CG36+CG39+CG40+CG41+CG42+CG45)",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg45-around-transient-retry",
        )

    # 4c. Guard showProgressView(false) at ChatActivity.java:22504 so deferred empty caches never flicker/cancel progress
    changed |= _patch_eol_variants(
        path,
        [
            "        if (newRowsCount == 0 && (mergeDialogId != 0 && loadIndex == 0 || currentEncryptedChat != null && !endReached[0])) {\n"
            "            first = true;\n"
            "            if (chatListView != null) {\n"
            "                chatListView.setEmptyView(null);\n"
            "            }\n"
            "            if (emptyViewContainer != null) {\n"
            "                emptyViewContainer.setVisibility(View.INVISIBLE);\n"
            "            }\n"
            "        } else {\n"
            "            showProgressView(false);\n"
            "        }",
        ],
        (
            "        if (newRowsCount == 0 && (mergeDialogId != 0 && loadIndex == 0 || currentEncryptedChat != null && !endReached[0])) {\n"
            "            first = true;\n"
            "            if (chatListView != null) {\n"
            "                chatListView.setEmptyView(null);\n"
            "            }\n"
            "            if (emptyViewContainer != null) {\n"
            "                emptyViewContainer.setVisibility(View.INVISIBLE);\n"
            "            }\n"
            "        } else if (!colgramDeferEmptyView) {\n"
            "            // colgram-cg40-guard-show-progress-false\n"
            "            showProgressView(false);\n"
            "        }"
        ),
        "ChatActivity guard showProgressView(false) with !colgramDeferEmptyView (CG40)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg40-guard-show-progress-false",
    )

    # 5. In NotificationCenter.loadingMessagesFailed: never latch endReached=true / «Здесь ничего нет» on transient errors
    #    CG40: Cancel old classGuid requests before clearing waitingForLoad and cap retries at 2.
    #    CG41: Pass threadMessageId to colgramClearServerQueryCooldown for Saved Messages sub-chats.
    changed |= _patch_eol_variants(
        path,
        [
            "                // colgram-cg36-transient-load-retry\n"
            "                // colgram-cg40-transient-load-retry-v2\n"
            "                TLRPC.TL_error colgramFailErr = (args.length > 2 && args[2] instanceof TLRPC.TL_error) ? (TLRPC.TL_error) args[2] : null;\n"
            "                TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
            "                boolean colgramBotLocal = colgramMe != null && colgramMe.bot;\n"
            "                if (!colgramIsPermanentHistoryError(colgramFailErr)\n"
            "                        && !forceHistoryEmpty && !colgramBotLocal\n"
            "                        && currentEncryptedChat == null\n"
            "                        && (chatMode == 0 || chatMode == MODE_SAVED)\n"
            "                        && colgramEmptyLoadRetryCount < 2) {\n"
            "                    getMessagesController().colgramClearServerQueryCooldown(dialog_id);",
            "                // colgram-cg36-transient-load-retry\n"
            "                TLRPC.TL_error colgramFailErr = (args.length > 2 && args[2] instanceof TLRPC.TL_error) ? (TLRPC.TL_error) args[2] : null;\n"
            "                TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
            "                boolean colgramBotLocal = colgramMe != null && colgramMe.bot;\n"
            "                if (!colgramIsPermanentHistoryError(colgramFailErr)\n"
            "                        && !forceHistoryEmpty && !colgramBotLocal\n"
            "                        && currentEncryptedChat == null\n"
            "                        && (chatMode == 0 || chatMode == MODE_SAVED)) {\n"
            "                    getMessagesController().colgramClearServerQueryCooldown(dialog_id);\n"
            "                    waitingForLoad.clear();\n"
            "                    loading = true;\n"
            "                    firstLoading = true;\n"
            "                    endReached[0] = endReached[1] = false;\n"
            "                    forwardEndReached[0] = forwardEndReached[1] = false;\n"
            "                    colgramRetryHistoryOnConnect = true;\n"
            "                    if (chatListView != null) {\n"
            "                        chatListView.setEmptyView(null);\n"
            "                    }\n"
            "                    if (emptyViewContainer != null) {\n"
            "                        emptyViewContainer.setVisibility(View.INVISIBLE);\n"
            "                    }\n"
            "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
            "                    resumeDelayedFragmentAnimation();\n"
            "                    int colgramConnState = ConnectionsManager.getInstance(currentAccount).getConnectionState();\n"
            "                    if (colgramConnState == ConnectionsManager.ConnectionStateConnected && colgramEmptyLoadRetryCount < 4) {\n"
            "                        colgramEmptyLoadRetryCount++;\n"
            "                        colgramScheduleEmptyChatHistoryReload(false);\n"
            "                    }\n"
            "                    return;\n"
            "                }",
            "                if (!messages.isEmpty()) {\n"
            "                    loading = false;\n"
            "                    firstLoading = false;\n"
            "                    showProgressView(false);\n"
            "                    checkDispatchHideSkeletons(true);\n"
            "                    resumeDelayedFragmentAnimation();\n"
            "                    return;\n"
            "                }\n"
            "                waitingForLoad.clear();\n"
            "                loading = false;\n"
            "                firstLoading = false;\n"
            "                endReached[0] = endReached[1] = true;\n"
            "                forwardEndReached[0] = forwardEndReached[1] = true;\n"
            "                showProgressView(false);\n"
            "                checkDispatchHideSkeletons(true);\n"
            "                if (chatListView != null) {\n"
            "                    createEmptyView(false);\n"
            "                    chatListView.setEmptyView(emptyViewContainer);\n"
            "                }\n"
            "                if (chatAdapter != null) {\n"
            "                    chatAdapter.notifyDataSetChanged(true);\n"
            "                }\n"
            "                resumeDelayedFragmentAnimation();",
        ],
        (
            "                // colgram-cg36-transient-load-retry\n"
            "                // colgram-cg40-transient-load-retry-v2\n"
            "                // colgram-cg41-transient-load-clear-thread\n"
            "                TLRPC.TL_error colgramFailErr = (args.length > 2 && args[2] instanceof TLRPC.TL_error) ? (TLRPC.TL_error) args[2] : null;\n"
            "                TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
            "                boolean colgramBotLocal = colgramMe != null && colgramMe.bot;\n"
            "                if (!colgramIsPermanentHistoryError(colgramFailErr)\n"
            "                        && !forceHistoryEmpty && !colgramBotLocal\n"
            "                        && currentEncryptedChat == null\n"
            "                        && (chatMode == 0 || chatMode == MODE_SAVED)\n"
            "                        && colgramEmptyLoadRetryCount < 2) {\n"
            "                    getMessagesController().colgramClearServerQueryCooldown(dialog_id, threadMessageId);"
        ) if "// colgram-cg40-transient-load-retry-v2" in _read_norm(path)[0] else (
            (
                "                // colgram-cg36-transient-load-retry\n"
                "                // colgram-cg40-transient-load-retry-v2\n"
                "                // colgram-cg41-transient-load-clear-thread\n"
                "                // colgram-cg46-failed-around-and-hash-recovery\n"
                "                TLRPC.TL_error colgramFailErr = (args.length > 2 && args[2] instanceof TLRPC.TL_error) ? (TLRPC.TL_error) args[2] : null;\n"
                "                if (colgramFailErr != null && \"CHANNEL_HASH_MISSING\".equals(colgramFailErr.text) && dialog_id < 0 && !forceHistoryEmpty) {\n"
                "                    waitingForLoad.clear();\n"
                "                    loading = true;\n"
                "                    firstLoading = true;\n"
                "                    colgramAwaitingChannelAccessHash = true;\n"
                "                    if (chatListView != null) {\n"
                "                        chatListView.setEmptyView(null);\n"
                "                    }\n"
                "                    if (emptyViewContainer != null) {\n"
                "                        emptyViewContainer.setVisibility(View.INVISIBLE);\n"
                "                    }\n"
                "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "                    colgramStartSafeChannelAccessResolve(-dialog_id);\n"
                "                    return;\n"
                "                }\n"
                "                if (colgramFailErr != null && startLoadFromMessageId != 0 && !colgramAroundFallbackTried\n"
                "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED)\n"
                "                        && (\"MSG_ID_INVALID\".equals(colgramFailErr.text) || \"MESSAGE_ID_INVALID\".equals(colgramFailErr.text))) {\n"
                "                    colgramAroundFallbackTried = true;\n"
                "                    startLoadFromMessageId = 0;\n"
                "                    needSelectFromMessageId = false;\n"
                "                    showScrollToMessageError = false;\n"
                "                    waitingForLoad.clear();\n"
                "                    loading = true;\n"
                "                    firstLoading = true;\n"
                "                    endReached[0] = endReached[1] = false;\n"
                "                    forwardEndReached[0] = forwardEndReached[1] = false;\n"
                "                    if (chatListView != null) {\n"
                "                        chatListView.setEmptyView(null);\n"
                "                    }\n"
                "                    if (emptyViewContainer != null) {\n"
                "                        emptyViewContainer.setVisibility(View.INVISIBLE);\n"
                "                    }\n"
                "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "                    firstLoadMessages();\n"
                "                    return;\n"
                "                }\n"
                "                TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
                "                boolean colgramBotLocal = colgramMe != null && colgramMe.bot;\n"
                "                if (!colgramIsPermanentHistoryError(colgramFailErr)\n"
                "                        && !forceHistoryEmpty && !colgramBotLocal\n"
                "                        && currentEncryptedChat == null\n"
                "                        && (chatMode == 0 || chatMode == MODE_SAVED)\n"
                "                        && colgramEmptyLoadRetryCount < 2) {\n"
                "                    getMessagesController().colgramClearServerQueryCooldown(dialog_id, threadMessageId);\n"
                "                    try {\n"
                "                        getConnectionsManager().cancelRequestsForGuid(classGuid);\n"
                "                    } catch (Throwable ignored) {}\n"
                "                    waitingForLoad.clear();\n"
                "                    loading = true;\n"
                "                    firstLoading = true;\n"
                "                    endReached[0] = endReached[1] = false;\n"
                "                    forwardEndReached[0] = forwardEndReached[1] = false;\n"
                "                    colgramRetryHistoryOnConnect = true;\n"
                "                    if (chatListView != null) {\n"
                "                        chatListView.setEmptyView(null);\n"
                "                    }\n"
                "                    if (emptyViewContainer != null) {\n"
                "                        emptyViewContainer.setVisibility(View.INVISIBLE);\n"
                "                    }\n"
                "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "                    resumeDelayedFragmentAnimation();\n"
                "                    int colgramConnState = ConnectionsManager.getInstance(currentAccount).getConnectionState();\n"
                "                    if (colgramConnState == ConnectionsManager.ConnectionStateConnected) {\n"
                "                        colgramEmptyLoadRetryCount++;\n"
                "                        colgramScheduleEmptyChatHistoryReload(false, true);\n"
                "                    }\n"
                "                    return;\n"
                "                }"
            ) if "// colgram-cg36-transient-load-retry" in _read_norm(path)[0] else (
                "                if (!messages.isEmpty()) {\n"
                "                    loading = false;\n"
                "                    firstLoading = false;\n"
                "                    showProgressView(false);\n"
                "                    checkDispatchHideSkeletons(true);\n"
                "                    resumeDelayedFragmentAnimation();\n"
                "                    return;\n"
                "                }\n"
                "                // colgram-cg36-transient-load-retry\n"
                "                // colgram-cg40-transient-load-retry-v2\n"
                "                // colgram-cg41-transient-load-clear-thread\n"
                "                TLRPC.TL_error colgramFailErr = (args.length > 2 && args[2] instanceof TLRPC.TL_error) ? (TLRPC.TL_error) args[2] : null;\n"
                "                TLRPC.User colgramMe = getUserConfig().getCurrentUser();\n"
                "                boolean colgramBotLocal = colgramMe != null && colgramMe.bot;\n"
                "                if (!colgramIsPermanentHistoryError(colgramFailErr)\n"
                "                        && !forceHistoryEmpty && !colgramBotLocal\n"
                "                        && currentEncryptedChat == null\n"
                "                        && (chatMode == 0 || chatMode == MODE_SAVED)\n"
                "                        && colgramEmptyLoadRetryCount < 2) {\n"
                "                    getMessagesController().colgramClearServerQueryCooldown(dialog_id, threadMessageId);\n"
                "                    try {\n"
                "                        getConnectionsManager().cancelRequestsForGuid(classGuid);\n"
                "                    } catch (Throwable ignored) {}\n"
                "                    waitingForLoad.clear();\n"
                "                    loading = true;\n"
                "                    firstLoading = true;\n"
                "                    endReached[0] = endReached[1] = false;\n"
                "                    forwardEndReached[0] = forwardEndReached[1] = false;\n"
                "                    colgramRetryHistoryOnConnect = true;\n"
                "                    if (chatListView != null) {\n"
                "                        chatListView.setEmptyView(null);\n"
                "                    }\n"
                "                    if (emptyViewContainer != null) {\n"
                "                        emptyViewContainer.setVisibility(View.INVISIBLE);\n"
                "                    }\n"
                "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "                    resumeDelayedFragmentAnimation();\n"
                "                    int colgramConnState = ConnectionsManager.getInstance(currentAccount).getConnectionState();\n"
                "                    if (colgramConnState == ConnectionsManager.ConnectionStateConnected) {\n"
                "                        colgramEmptyLoadRetryCount++;\n"
                "                        colgramScheduleEmptyChatHistoryReload(false, true);\n"
                "                    }\n"
                "                    return;\n"
                "                }\n"
                "                waitingForLoad.clear();\n"
                "                loading = false;\n"
                "                firstLoading = false;\n"
                "                endReached[0] = endReached[1] = true;\n"
                "                forwardEndReached[0] = forwardEndReached[1] = true;\n"
                "                showProgressView(false);\n"
                "                checkDispatchHideSkeletons(true);\n"
                "                if (chatListView != null) {\n"
                "                    createEmptyView(false);\n"
                "                    chatListView.setEmptyView(emptyViewContainer);\n"
                "                }\n"
                "                if (chatAdapter != null) {\n"
                "                    chatAdapter.notifyDataSetChanged(true);\n"
                "                }\n"
                "                resumeDelayedFragmentAnimation();"
            )
        ),
        "ChatActivity keep bounded loading state, FIFO cancel, and threadMessageId cooldown clear on loadingMessagesFailed (CG36+CG40+CG41)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg41-transient-load-clear-thread",
    )

    # 6. Upgrade NotificationCenter.didUpdateConnectionState to auto-retry empty uncached chats upon Connected (CG36+CG47+CG48)
    changed |= _patch_eol_variants(
        path,
        [
            "        } else if (id == NotificationCenter.didUpdateConnectionState) {\n"
            "            int state = ConnectionsManager.getInstance(account).getConnectionState();\n"
            "            // colgram-cg36-retry-on-connect\n"
            "            // colgram-cg47-seal-retry-on-connect\n"
            "            if (state == ConnectionsManager.ConnectionStateConnected\n"
            "                    && !finishing && !forceHistoryEmpty\n"
            "                    && colgramAwaitingChannelAccessHash\n"
            "                    && (colgramRetryChannelResolveOnConnect || !colgramChannelResolveInFlight)\n"
            "                    && dialog_id < 0) {\n"
            "                colgramRetryChannelResolveOnConnect = false;\n"
            "                colgramChannelResolveRetryCount = 0;\n"
            "                colgramStartSafeChannelAccessResolve(-dialog_id);\n"
            "            }\n"
            "            if (state == ConnectionsManager.ConnectionStateConnected\n"
            "                    && !finishing && !forceHistoryEmpty\n"
            "                    && messages.isEmpty()\n"
            "                    && currentEncryptedChat == null\n"
            "                    && (chatMode == 0 || chatMode == MODE_SAVED)\n"
            "                    && (colgramRetryHistoryOnConnect || (endReached[0] && loadsCount == 0) || (loading && waitingForLoad.isEmpty()))) {\n"
            "                boolean colgramForceResetStale = !colgramAwaitingChannelAccessHash && colgramRetryHistoryOnConnect && !waitingForLoad.isEmpty();\n"
            "                colgramEmptyLoadRetryCount = 0;\n"
            "                colgramScheduleEmptyChatHistoryReload(true, colgramForceResetStale);\n"
            "            }\n"
            "        } else if (id == NotificationCenter.chatOnlineCountDidLoad) {",
            "        } else if (id == NotificationCenter.didUpdateConnectionState) {\n"
            "            int state = ConnectionsManager.getInstance(account).getConnectionState();\n"
            "            // colgram-cg36-retry-on-connect\n"
            "            if (state == ConnectionsManager.ConnectionStateConnected\n"
            "                    && !finishing && !forceHistoryEmpty\n"
            "                    && colgramAwaitingChannelAccessHash && colgramRetryChannelResolveOnConnect\n"
            "                    && dialog_id < 0) {\n"
            "                colgramRetryChannelResolveOnConnect = false;\n"
            "                colgramStartSafeChannelAccessResolve(-dialog_id);\n"
            "            }\n"
            "            if (state == ConnectionsManager.ConnectionStateConnected\n"
            "                    && !finishing && !forceHistoryEmpty\n"
            "                    && messages.isEmpty()\n"
            "                    && currentEncryptedChat == null\n"
            "                    && (chatMode == 0 || chatMode == MODE_SAVED)\n"
            "                    && (colgramRetryHistoryOnConnect || (endReached[0] && loadsCount == 0) || (loading && waitingForLoad.isEmpty()))) {\n"
            "                colgramEmptyLoadRetryCount = 0;\n"
            "                colgramScheduleEmptyChatHistoryReload(true);\n"
            "            }\n"
            "        } else if (id == NotificationCenter.chatOnlineCountDidLoad) {",
            "        } else if (id == NotificationCenter.didUpdateConnectionState) {\n"
            "            int state = ConnectionsManager.getInstance(account).getConnectionState();\n"
            "            // colgram-cg36-retry-on-connect\n"
            "            if (state == ConnectionsManager.ConnectionStateConnected\n"
            "                    && !finishing && !forceHistoryEmpty\n"
            "                    && messages.isEmpty()\n"
            "                    && currentEncryptedChat == null\n"
            "                    && (chatMode == 0 || chatMode == MODE_SAVED)\n"
            "                    && (colgramRetryHistoryOnConnect || (endReached[0] && loadsCount == 0) || (loading && waitingForLoad.isEmpty()))) {\n"
            "                colgramEmptyLoadRetryCount = 0;\n"
            "                colgramScheduleEmptyChatHistoryReload(true);\n"
            "            }\n"
            "        } else if (id == NotificationCenter.chatOnlineCountDidLoad) {",
            "        } else if (id == NotificationCenter.didUpdateConnectionState) {\n"
            "            int state = ConnectionsManager.getInstance(account).getConnectionState();\n"
            "        } else if (id == NotificationCenter.chatOnlineCountDidLoad) {",
        ],
        (
            "        } else if (id == NotificationCenter.didUpdateConnectionState) {\n"
            "            int state = ConnectionsManager.getInstance(account).getConnectionState();\n"
            "            // colgram-cg36-retry-on-connect\n"
            "            // colgram-cg47-seal-retry-on-connect\n"
            "            // colgram-cg48-connect-retry-cooldown\n"
            "            if (state == ConnectionsManager.ConnectionStateConnected && !finishing && !forceHistoryEmpty) {\n"
            "                long colgramNowConnectMs = android.os.SystemClock.elapsedRealtime();\n"
            "                boolean colgramConnectCooldownOk = colgramLastConnectRetryMs == 0L\n"
            "                        || (colgramNowConnectMs - colgramLastConnectRetryMs) >= 5_000L;\n"
            "                boolean colgramDidConnectRetry = false;\n"
            "                if (colgramConnectCooldownOk\n"
            "                        && colgramAwaitingChannelAccessHash\n"
            "                        && colgramRetryChannelResolveOnConnect\n"
            "                        && dialog_id < 0) {\n"
            "                    colgramRetryChannelResolveOnConnect = false;\n"
            "                    colgramChannelResolveRetryCount = 0;\n"
            "                    colgramDidConnectRetry = true;\n"
            "                    colgramStartSafeChannelAccessResolve(-dialog_id);\n"
            "                }\n"
            "                if (colgramConnectCooldownOk\n"
            "                        && messages.isEmpty()\n"
            "                        && currentEncryptedChat == null\n"
            "                        && (chatMode == 0 || chatMode == MODE_SAVED)\n"
            "                        && colgramRetryHistoryOnConnect) {\n"
            "                    boolean colgramForceResetStale = !colgramAwaitingChannelAccessHash && !waitingForLoad.isEmpty();\n"
            "                    colgramEmptyLoadRetryCount = 0;\n"
            "                    colgramDidConnectRetry = true;\n"
            "                    colgramScheduleEmptyChatHistoryReload(true, colgramForceResetStale);\n"
            "                }\n"
            "                if (colgramDidConnectRetry) {\n"
            "                    colgramLastConnectRetryMs = colgramNowConnectMs;\n"
            "                }\n"
            "            }\n"
            "        } else if (id == NotificationCenter.chatOnlineCountDidLoad) {"
        ),
        "ChatActivity auto-retry empty chat history on ConnectionStateConnected with 5s cooldown (CG36+CG47+CG48)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg48-connect-retry-cooldown",
    )

    return changed


def _patch_connections_manager(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "tgnet",
        "ConnectionsManager.java",
    )
    if not os.path.isfile(path):
        return False

    changed = False

    # 1. CG40+CG42+CG43: Keep history AND read RPCs (TL_*_read*) strictly FIFO on Utilities.stageQueue,
    #    while dispatching TL_messages_sendMedia immediately alongside interactive sends (eliminates
    #    stageQueue head-of-line delay on sticker/photo/GIF sends after media upload completes).
    changed |= _patch_eol_variants(
        path,
        [
            (
                "    private static boolean colgramIsInstantSendRequest(TLObject object) {\n"
                "        // colgram-cg40-fifo-history-rpcs\n"
                "        // colgram-cg42-fifo-read-rpcs\n"
                "        // colgram-cg43-instant-send-media\n"
                "        return object instanceof TLRPC.TL_messages_sendMessage\n"
                "                || object instanceof TLRPC.TL_messages_sendMedia\n"
                "                || object instanceof TLRPC.TL_messages_forwardMessages\n"
                "                || object instanceof TLRPC.TL_messages_editMessage\n"
                "                || object instanceof TLRPC.TL_messages_sendReaction\n"
                "                || object instanceof TLRPC.TL_messages_sendInlineBotResult\n"
                "                || object instanceof TLRPC.TL_messages_sendVote\n"
                "                || object instanceof TLRPC.TL_messages_addPollAnswer\n"
                "                || object instanceof TLRPC.TL_messages_deletePollAnswer\n"
                "                || object instanceof TLRPC.TL_messages_toggleTodoCompleted\n"
                "                || object instanceof TLRPC.TL_messages_getBotCallbackAnswer;\n"
                "    }"
            ),
            (
                "    private static boolean colgramIsInstantSendRequest(TLObject object) {\n"
                "        // colgram-cg40-fifo-history-rpcs\n"
                "        // colgram-cg42-fifo-read-rpcs\n"
                "        return object instanceof TLRPC.TL_messages_sendMessage\n"
                "                || object instanceof TLRPC.TL_messages_forwardMessages\n"
                "                || object instanceof TLRPC.TL_messages_editMessage\n"
                "                || object instanceof TLRPC.TL_messages_sendReaction\n"
                "                || object instanceof TLRPC.TL_messages_sendInlineBotResult\n"
                "                || object instanceof TLRPC.TL_messages_sendVote\n"
                "                || object instanceof TLRPC.TL_messages_addPollAnswer\n"
                "                || object instanceof TLRPC.TL_messages_deletePollAnswer\n"
                "                || object instanceof TLRPC.TL_messages_toggleTodoCompleted\n"
                "                || object instanceof TLRPC.TL_messages_getBotCallbackAnswer;\n"
                "    }"
            ),
            (
                "    private static boolean colgramIsInstantSendRequest(TLObject object) {\n"
                "        // colgram-cg40-fifo-history-rpcs\n"
                "        return object instanceof TLRPC.TL_messages_sendMessage\n"
                "                || object instanceof TLRPC.TL_messages_forwardMessages\n"
                "                || object instanceof TLRPC.TL_messages_editMessage\n"
                "                || object instanceof TLRPC.TL_messages_sendReaction\n"
                "                || object instanceof TLRPC.TL_messages_sendInlineBotResult\n"
                "                || object instanceof TLRPC.TL_messages_sendVote\n"
                "                || object instanceof TLRPC.TL_messages_addPollAnswer\n"
                "                || object instanceof TLRPC.TL_messages_deletePollAnswer\n"
                "                || object instanceof TLRPC.TL_messages_toggleTodoCompleted\n"
                "                || object instanceof TLRPC.TL_messages_getBotCallbackAnswer\n"
                "                || object instanceof TLRPC.TL_messages_readHistory\n"
                "                || object instanceof TLRPC.TL_channels_readHistory\n"
                "                || object instanceof TLRPC.TL_messages_readDiscussion\n"
                "                || object instanceof TLRPC.TL_messages_readSavedHistory\n"
                "                || object instanceof TLRPC.TL_messages_readMessageContents\n"
                "                || object instanceof TLRPC.TL_channels_readMessageContents\n"
                "                || object instanceof TLRPC.TL_messages_readMentions\n"
                "                || object instanceof TLRPC.TL_messages_readReactions\n"
                "                || object instanceof TLRPC.TL_messages_readPollVotes\n"
                "                || object instanceof TLRPC.TL_messages_readEncryptedHistory;\n"
                "    }"
            ),
            (
                "    private static boolean colgramIsInstantSendRequest(TLObject object) {\n"
                "        // colgram-cg39-instant-history-rpcs\n"
                "        return object instanceof TLRPC.TL_messages_sendMessage\n"
                "                || object instanceof TLRPC.TL_messages_forwardMessages\n"
                "                || object instanceof TLRPC.TL_messages_editMessage\n"
                "                || object instanceof TLRPC.TL_messages_sendReaction\n"
                "                || object instanceof TLRPC.TL_messages_sendInlineBotResult\n"
                "                || object instanceof TLRPC.TL_messages_sendVote\n"
                "                || object instanceof TLRPC.TL_messages_addPollAnswer\n"
                "                || object instanceof TLRPC.TL_messages_deletePollAnswer\n"
                "                || object instanceof TLRPC.TL_messages_toggleTodoCompleted\n"
                "                || object instanceof TLRPC.TL_messages_getBotCallbackAnswer\n"
                "                || object instanceof TLRPC.TL_messages_getHistory\n"
                "                || object instanceof TLRPC.TL_messages_getPeerDialogs\n"
                "                || object instanceof TLRPC.TL_messages_getReplies\n"
                "                || object instanceof TLRPC.TL_messages_getSavedHistory\n"
                "                || object instanceof TLRPC.TL_messages_readHistory\n"
                "                || object instanceof TLRPC.TL_channels_readHistory\n"
                "                || object instanceof TLRPC.TL_messages_readDiscussion\n"
                "                || object instanceof TLRPC.TL_messages_readSavedHistory\n"
                "                || object instanceof TLRPC.TL_messages_readMessageContents\n"
                "                || object instanceof TLRPC.TL_channels_readMessageContents\n"
                "                || object instanceof TLRPC.TL_messages_readMentions\n"
                "                || object instanceof TLRPC.TL_messages_readReactions\n"
                "                || object instanceof TLRPC.TL_messages_readPollVotes\n"
                "                || object instanceof TLRPC.TL_messages_readEncryptedHistory;\n"
                "    }"
            ),
            (
                "    private static boolean colgramIsInstantSendRequest(TLObject object) {\n"
                "        return object instanceof TLRPC.TL_messages_sendMessage\n"
                "                || object instanceof TLRPC.TL_messages_forwardMessages\n"
                "                || object instanceof TLRPC.TL_messages_editMessage\n"
                "                || object instanceof TLRPC.TL_messages_sendReaction\n"
                "                || object instanceof TLRPC.TL_messages_sendInlineBotResult\n"
                "                || object instanceof TLRPC.TL_messages_sendVote\n"
                "                || object instanceof TLRPC.TL_messages_addPollAnswer\n"
                "                || object instanceof TLRPC.TL_messages_deletePollAnswer\n"
                "                || object instanceof TLRPC.TL_messages_toggleTodoCompleted\n"
                "                || object instanceof TLRPC.TL_messages_getBotCallbackAnswer\n"
                "                || object instanceof TLRPC.TL_messages_readHistory\n"
                "                || object instanceof TLRPC.TL_channels_readHistory\n"
                "                || object instanceof TLRPC.TL_messages_readDiscussion\n"
                "                || object instanceof TLRPC.TL_messages_readSavedHistory\n"
                "                || object instanceof TLRPC.TL_messages_readMessageContents\n"
                "                || object instanceof TLRPC.TL_channels_readMessageContents\n"
                "                || object instanceof TLRPC.TL_messages_readMentions\n"
                "                || object instanceof TLRPC.TL_messages_readReactions\n"
                "                || object instanceof TLRPC.TL_messages_readPollVotes\n"
                "                || object instanceof TLRPC.TL_messages_readEncryptedHistory;\n"
                "    }"
            ),
            (
                "    private static boolean colgramIsInstantSendRequest(TLObject object) {\n"
                "        return object instanceof TLRPC.TL_messages_sendMessage\n"
                "                || object instanceof TLRPC.TL_messages_forwardMessages\n"
                "                || object instanceof TLRPC.TL_messages_editMessage\n"
                "                || object instanceof TLRPC.TL_messages_sendReaction\n"
                "                || object instanceof TLRPC.TL_messages_sendInlineBotResult\n"
                "                || object instanceof TLRPC.TL_messages_sendVote\n"
                "                || object instanceof TLRPC.TL_messages_addPollAnswer\n"
                "                || object instanceof TLRPC.TL_messages_deletePollAnswer\n"
                "                || object instanceof TLRPC.TL_messages_toggleTodoCompleted\n"
                "                || object instanceof TLRPC.TL_messages_getBotCallbackAnswer;\n"
                "    }"
            ),
            (
                "    // colgram-cg44-instant-callback-executor\n"
                "    private static final java.util.concurrent.ExecutorService colgramInstantCallbackExecutor =\n"
                "            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {\n"
                "                Thread t = new Thread(r, \"colgram-instant-rpc\");\n"
                "                t.setDaemon(true);\n"
                "                t.setPriority(Thread.NORM_PRIORITY + 2);\n"
                "                return t;\n"
                "            });\n\n"
                "    private static boolean colgramIsInstantSendRequest(TLObject object) {\n"
                "        // colgram-cg42-fifo-read-rpcs\n"
                "        // colgram-cg43-instant-send-media\n"
                "        // colgram-cg44-instant-media-chat-rpcs\n"
                "        return object instanceof TLRPC.TL_messages_sendMessage\n"
                "                || object instanceof TLRPC.TL_messages_sendMedia\n"
                "                || object instanceof TLRPC.TL_messages_sendMultiMedia\n"
                "                || object instanceof TLRPC.TL_messages_sendEncrypted\n"
                "                || object instanceof TLRPC.TL_messages_sendEncryptedService\n"
                "                || object instanceof TLRPC.TL_messages_sendEncryptedFile\n"
                "                || object instanceof TLRPC.TL_messages_forwardMessages\n"
                "                || object instanceof TLRPC.TL_messages_editMessage\n"
                "                || object instanceof TLRPC.TL_messages_sendReaction\n"
                "                || object instanceof TLRPC.TL_messages_sendInlineBotResult\n"
                "                || object instanceof TLRPC.TL_messages_sendVote\n"
                "                || object instanceof TLRPC.TL_messages_addPollAnswer\n"
                "                || object instanceof TLRPC.TL_messages_deletePollAnswer\n"
                "                || object instanceof TLRPC.TL_messages_toggleTodoCompleted\n"
                "                || object instanceof TLRPC.TL_messages_getBotCallbackAnswer\n"
                "                || object instanceof TLRPC.TL_messages_getHistory\n"
                "                || object instanceof TLRPC.TL_messages_getPeerDialogs\n"
                "                || object instanceof TLRPC.TL_messages_getReplies\n"
                "                || object instanceof TLRPC.TL_users_getFullUser\n"
                "                || object instanceof TLRPC.TL_channels_getFullChannel;\n"
                "    }"
            ),
            (
                "    // colgram-cg44-instant-callback-executor\n"
                "    // colgram-cg45-safe-instant-callback-helper\n"
                "    private static final java.util.concurrent.ExecutorService colgramInstantCallbackExecutor =\n"
                "            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {\n"
                "                Thread t = new Thread(r, \"colgram-instant-rpc\");\n"
                "                t.setDaemon(true);\n"
                "                t.setPriority(Thread.NORM_PRIORITY + 2);\n"
                "                return t;\n"
                "            });\n\n"
                "    private static boolean colgramIsInstantSendRequest(TLObject object) {\n"
                "        // colgram-cg42-fifo-read-rpcs\n"
                "        // colgram-cg43-instant-send-media\n"
                "        // colgram-cg44-instant-media-chat-rpcs\n"
                "        return object instanceof TLRPC.TL_messages_sendMessage\n"
                "                || object instanceof TLRPC.TL_messages_sendMedia\n"
                "                || object instanceof TLRPC.TL_messages_sendMultiMedia\n"
                "                || object instanceof TLRPC.TL_messages_sendEncrypted\n"
                "                || object instanceof TLRPC.TL_messages_sendEncryptedService\n"
                "                || object instanceof TLRPC.TL_messages_sendEncryptedFile\n"
                "                || object instanceof TLRPC.TL_messages_forwardMessages\n"
                "                || object instanceof TLRPC.TL_messages_editMessage\n"
                "                || object instanceof TLRPC.TL_messages_sendReaction\n"
                "                || object instanceof TLRPC.TL_messages_sendInlineBotResult\n"
                "                || object instanceof TLRPC.TL_messages_sendVote\n"
                "                || object instanceof TLRPC.TL_messages_addPollAnswer\n"
                "                || object instanceof TLRPC.TL_messages_deletePollAnswer\n"
                "                || object instanceof TLRPC.TL_messages_toggleTodoCompleted\n"
                "                || object instanceof TLRPC.TL_messages_getBotCallbackAnswer\n"
                "                || object instanceof TLRPC.TL_messages_getHistory\n"
                "                || object instanceof TLRPC.TL_messages_getPeerDialogs\n"
                "                || object instanceof TLRPC.TL_messages_getReplies\n"
                "                || object instanceof TLRPC.TL_users_getFullUser\n"
                "                || object instanceof TLRPC.TL_channels_getFullChannel;\n"
                "    }\n\n"
                "    private static boolean colgramIsSafeInstantCallbackRequest(TLObject object) {\n"
                "        return object instanceof TLRPC.TL_messages_sendMessage\n"
                "                || object instanceof TLRPC.TL_messages_editMessage\n"
                "                || object instanceof TLRPC.TL_messages_addPollAnswer\n"
                "                || object instanceof TLRPC.TL_messages_deletePollAnswer\n"
                "                || object instanceof TLRPC.TL_messages_getBotCallbackAnswer;\n"
                "    }"
            ),
        ],
        (
            "    // colgram-cg44-instant-callback-executor\n"
            "    // colgram-cg45-safe-instant-callback-helper\n"
            "    // colgram-cg57-stagequeue-callback-safety\n"
            "    private static final java.util.concurrent.ExecutorService colgramInstantCallbackExecutor =\n"
            "            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {\n"
            "                Thread t = new Thread(r, \"colgram-instant-rpc\");\n"
            "                t.setDaemon(true);\n"
            "                t.setPriority(Thread.NORM_PRIORITY + 2);\n"
            "                return t;\n"
            "            });\n\n"
            "    private static boolean colgramIsInstantSendRequest(TLObject object) {\n"
            "        // colgram-cg42-fifo-read-rpcs\n"
            "        // colgram-cg43-instant-send-media\n"
            "        // colgram-cg44-instant-media-chat-rpcs\n"
            "        return object instanceof TLRPC.TL_messages_sendMessage\n"
            "                || object instanceof TLRPC.TL_messages_sendMedia\n"
            "                || object instanceof TLRPC.TL_messages_sendMultiMedia\n"
            "                || object instanceof TLRPC.TL_messages_sendEncrypted\n"
            "                || object instanceof TLRPC.TL_messages_sendEncryptedService\n"
            "                || object instanceof TLRPC.TL_messages_sendEncryptedFile\n"
            "                || object instanceof TLRPC.TL_messages_forwardMessages\n"
            "                || object instanceof TLRPC.TL_messages_editMessage\n"
            "                || object instanceof TLRPC.TL_messages_sendReaction\n"
            "                || object instanceof TLRPC.TL_messages_sendInlineBotResult\n"
            "                || object instanceof TLRPC.TL_messages_sendVote\n"
            "                || object instanceof TLRPC.TL_messages_addPollAnswer\n"
            "                || object instanceof TLRPC.TL_messages_deletePollAnswer\n"
            "                || object instanceof TLRPC.TL_messages_toggleTodoCompleted\n"
            "                || object instanceof TLRPC.TL_messages_getBotCallbackAnswer\n"
            "                || object instanceof TLRPC.TL_messages_getHistory\n"
            "                || object instanceof TLRPC.TL_messages_getPeerDialogs\n"
            "                || object instanceof TLRPC.TL_messages_getReplies\n"
            "                || object instanceof TLRPC.TL_users_getFullUser\n"
            "                || object instanceof TLRPC.TL_channels_getFullChannel;\n"
            "    }\n\n"
            "    private static boolean colgramIsSafeInstantCallbackRequest(TLObject object) {\n"
            "        return false;\n"
            "    }"
        ),
        "ConnectionsManager keep fast outbound instant wake and route all RPC response callbacks onto Utilities.stageQueue (CG42+CG43+CG44+CG45+CG57)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg57-stagequeue-callback-safety",
    )

    # 1b. CG45: Marshal MessagesController/SendMessagesHelper/SecretChatHelper mutating RPC callbacks
    #     back onto Utilities.stageQueue while keeping safe UI-bound send/edit/callback RPCs instant.
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                    final TLObject finalResponse = resp;\n"
                "                    final TLRPC.TL_error finalError = error;\n"
                "                    Utilities.stageQueue.postRunnable(() -> {\n"
                "                        if (onComplete != null) {\n"
                "                            onComplete.run(finalResponse, finalError);\n"
                "                        } else if (onCompleteTimestamp != null) {\n"
                "                            onCompleteTimestamp.run(finalResponse, finalError, timestamp);\n"
                "                        } else if (finalResponse instanceof TLRPC.Updates) {\n"
                "                            KeepAliveJob.finishJob();\n"
                "                            AccountInstance.getInstance(currentAccount).getMessagesController().processUpdates((TLRPC.Updates) finalResponse, false);\n"
                "                        }\n"
                "                        if (finalResponse != null) {\n"
                "                            finalResponse.freeResources();\n"
                "                        }\n"
                "                        if (colgramTriggersOnline && finalError == null && org.colgram.core.ColgramHookHandler.shouldStayOffline()) {\n"
                "                            AccountInstance.getInstance(currentAccount).getMessagesController().scheduleGhostOfflineAfterActivity();\n"
                "                        }\n"
                "                    });"
            ),
            (
                "                    final TLObject finalResponse = resp;\n"
                "                    final TLRPC.TL_error finalError = error;\n"
                "                    final boolean colgramInstantDispatch = colgramIsInstantSendRequest(object) || (flags & RequestFlagNeedQuickAck) != 0;\n"
                "                    final Runnable colgramDispatchResponse = () -> {\n"
                "                        if (onComplete != null) {\n"
                "                            onComplete.run(finalResponse, finalError);\n"
                "                        } else if (onCompleteTimestamp != null) {\n"
                "                            onCompleteTimestamp.run(finalResponse, finalError, timestamp);\n"
                "                        } else if (finalResponse instanceof TLRPC.Updates) {\n"
                "                            KeepAliveJob.finishJob();\n"
                "                            AccountInstance.getInstance(currentAccount).getMessagesController().processUpdates((TLRPC.Updates) finalResponse, false);\n"
                "                        }\n"
                "                        if (finalResponse != null) {\n"
                "                            finalResponse.freeResources();\n"
                "                        }\n"
                "                        if (colgramTriggersOnline && finalError == null && org.colgram.core.ColgramHookHandler.shouldStayOffline()) {\n"
                "                            AccountInstance.getInstance(currentAccount).getMessagesController().scheduleGhostOfflineAfterActivity();\n"
                "                        }\n"
                "                    };\n"
                "                    // colgram-cg44-bypass-stagequeue-callback\n"
                "                    if (colgramInstantDispatch) {\n"
                "                        colgramInstantCallbackExecutor.execute(colgramDispatchResponse);\n"
                "                    } else {\n"
                "                        Utilities.stageQueue.postRunnable(colgramDispatchResponse);\n"
                "                    }"
            ),
        ],
        (
            "                    final TLObject finalResponse = resp;\n"
            "                    final TLRPC.TL_error finalError = error;\n"
            "                    // colgram-cg45-safe-instant-dispatch\n"
            "                    final boolean colgramInstantDispatch = colgramIsSafeInstantCallbackRequest(object);\n"
            "                    final Runnable colgramDispatchResponse = () -> {\n"
            "                        if (onComplete != null) {\n"
            "                            onComplete.run(finalResponse, finalError);\n"
            "                        } else if (onCompleteTimestamp != null) {\n"
            "                            onCompleteTimestamp.run(finalResponse, finalError, timestamp);\n"
            "                        } else if (finalResponse instanceof TLRPC.Updates) {\n"
            "                            KeepAliveJob.finishJob();\n"
            "                            AccountInstance.getInstance(currentAccount).getMessagesController().processUpdates((TLRPC.Updates) finalResponse, false);\n"
            "                        }\n"
            "                        if (finalResponse != null) {\n"
            "                            finalResponse.freeResources();\n"
            "                        }\n"
            "                        if (colgramTriggersOnline && finalError == null && org.colgram.core.ColgramHookHandler.shouldStayOffline()) {\n"
            "                            AccountInstance.getInstance(currentAccount).getMessagesController().scheduleGhostOfflineAfterActivity();\n"
            "                        }\n"
            "                    };\n"
            "                    // colgram-cg44-bypass-stagequeue-callback\n"
            "                    if (colgramInstantDispatch) {\n"
            "                        colgramInstantCallbackExecutor.execute(colgramDispatchResponse);\n"
            "                    } else {\n"
            "                        Utilities.stageQueue.postRunnable(colgramDispatchResponse);\n"
            "                    }"
        ),
        "ConnectionsManager route MessagesController/SecretChat/multiMedia callbacks back onto Utilities.stageQueue while keeping safe send/edit/callback RPCs instant (CG44+CG45)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg45-safe-instant-dispatch",
    )

    # 2. CG42: Dispatch native_bindRequestToGuid on Utilities.stageQueue so
    #    cancelRequestsForGuid -> sendRequest -> bindRequestToGuid are strictly FIFO.
    changed |= _patch_eol_variants(
        path,
        [
            "    public void bindRequestToGuid(int requestToken, int guid) {\n"
            "        if (guid == 0) {\n"
            "            return;\n"
            "        }\n"
            "        native_bindRequestToGuid(currentAccount, requestToken, guid);\n"
            "    }",
        ],
        (
            "    public void bindRequestToGuid(int requestToken, int guid) {\n"
            "        if (guid == 0) {\n"
            "            return;\n"
            "        }\n"
            "        // colgram-cg42-bind-request-fifo-stagequeue\n"
            "        Utilities.stageQueue.postRunnable(() -> {\n"
            "            native_bindRequestToGuid(currentAccount, requestToken, guid);\n"
            "        });\n"
            "    }"
        ),
        "ConnectionsManager dispatch native_bindRequestToGuid via Utilities.stageQueue for strict FIFO ordering (CG42)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg42-bind-request-fifo-stagequeue",
    )

    # 3. CG42: Deduplicate redundant native_setPushConnectionEnabled(acc, true) calls to avoid
    #    thread-unsafe C++ ConnectionsManager::setPushConnectionEnabled data races.
    changed |= _patch_eol_variants(
        path,
        [
            "    public void setPushConnectionEnabled(boolean value) {\n"
            "        if (!value && org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()) {\n"
            "            value = true;\n"
            "        }\n"
            "        native_setPushConnectionEnabled(currentAccount, value);\n"
            "    }",
            "    public void setPushConnectionEnabled(boolean value) {\n"
            "        native_setPushConnectionEnabled(currentAccount, value);\n"
            "    }",
        ],
        (
            "    // colgram-cg42-push-dedup\n"
            "    private volatile int colgramLastPushEnabledState = -1;\n\n"
            "    private void colgramEnsurePushConnectionEnabled(boolean value) {\n"
            "        int nextState = value ? 1 : 0;\n"
            "        if (colgramLastPushEnabledState == nextState) {\n"
            "            return;\n"
            "        }\n"
            "        colgramLastPushEnabledState = nextState;\n"
            "        native_setPushConnectionEnabled(currentAccount, value);\n"
            "    }\n\n"
            "    public void setPushConnectionEnabled(boolean value) {\n"
            "        if (!value && org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()) {\n"
            "            value = true;\n"
            "        }\n"
            "        colgramEnsurePushConnectionEnabled(value);\n"
            "    }"
        ),
        "ConnectionsManager deduplicate redundant native_setPushConnectionEnabled calls (CG42)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg42-push-dedup",
    )

    # 4. CG42: Record effectivePush initialized by native_init instead of firing a redundant
    #    post-init native_setPushConnectionEnabled(currentAccount, true).
    if "if (effectivePush) {\n            native_setPushConnectionEnabled(currentAccount, true);\n        }" in _read_norm(path)[0]:
        changed |= _patch_eol_variants(
            path,
            [
                "        if (effectivePush) {\n"
                "            native_setPushConnectionEnabled(currentAccount, true);\n"
                "        }\n"
                "        checkConnection();",
            ],
            (
                "        // colgram-cg42-init-push-state\n"
                "        colgramLastPushEnabledState = effectivePush ? 1 : 0;\n"
                "        checkConnection();"
            ),
            "ConnectionsManager record native_init effectivePush state without redundant native_setPushConnectionEnabled (CG42)",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg42-init-push-state",
        )

    # 5. CG42+CG43: In setAppPaused, stamp lastPauseTime ONLY when actually calling native_pauseNetwork
    #    (prevents colgramPrepareInstantSend resumeNetworkMaybe churn while colgramKeepGenericAlive is active),
    #    route all push-connection enables through colgramEnsurePushConnectionEnabled(true),
    #    and extend colgramKeepGenericAlive with isBackgroundBroadcastActive() bypassing byScreenState/throttle.
    changed |= _patch_eol_variants(
        path,
        [
            (
                "        // colgram-cg42-setapppaused-safe-push\n"
                "        if (appResumeCount == 0 && !value && byScreenState) {\n"
                "            android.content.Context colgramWakeCtx = ApplicationLoader.applicationContext;\n"
                "            boolean colgramAlwaysBgWake = org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled();\n"
                "            boolean colgramThrottleWake = colgramWakeCtx != null && org.colgram.core.ColgramPowerGuard.shouldThrottle(colgramWakeCtx);\n"
                "            if (colgramAlwaysBgWake && !colgramThrottleWake) {\n"
                "                try {\n"
                "                    colgramEnsurePushConnectionEnabled(true);\n"
                "                } catch (Throwable ignored) {}\n"
                "                native_resumeNetwork(currentAccount, false);\n"
                "                checkConnection();\n"
                "                return;\n"
                "            }\n"
                "        }\n"
                "        if (appResumeCount == 0) {\n"
                "            if (!value && byScreenState) {\n"
                "                if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
                "                    try {\n"
                "                        colgramEnsurePushConnectionEnabled(true);\n"
                "                    } catch (Throwable ignored) {}\n"
                "                }\n"
                "                resumeNetworkMaybe();\n"
                "                checkConnection();\n"
                "                return;\n"
                "            }\n"
                "            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
                "                try {\n"
                "                    colgramEnsurePushConnectionEnabled(true);\n"
                "                } catch (Throwable ignored) {}\n"
                "            }\n"
                "            android.content.Context colgramPauseCtx = ApplicationLoader.applicationContext;\n"
                "            // colgram-cg43-broadcast-keepalive\n"
                "            boolean colgramKeepGenericAlive = (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()\n"
                "                    && !byScreenState\n"
                "                    && ApplicationLoader.isScreenOn\n"
                "                    && (colgramPauseCtx == null || !org.colgram.core.ColgramPowerGuard.shouldThrottle(colgramPauseCtx)))\n"
                "                    || org.colgram.core.ColgramColemailerEngine.isBackgroundBroadcastActive();\n"
                "            if (!colgramKeepGenericAlive) {\n"
                "                if (lastPauseTime == 0) {\n"
                "                    lastPauseTime = System.currentTimeMillis();\n"
                "                }\n"
                "                native_pauseNetwork(currentAccount);\n"
                "            }\n"
                "        } else {\n"
                "            if (appPaused) {\n"
                "                return;\n"
                "            }\n"
                "            if (BuildVars.LOGS_ENABLED) {\n"
                "                FileLog.d(\"reset app pause time\");\n"
                "            }\n"
                "            if (lastPauseTime != 0 && System.currentTimeMillis() - lastPauseTime > 5000) {\n"
                "                getContactsController().checkContacts();\n"
                "            }\n"
                "            lastPauseTime = 0;\n"
                "            native_resumeNetwork(currentAccount, false);\n"
                "            checkConnection();\n"
                "            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
                "                try {\n"
                "                    colgramEnsurePushConnectionEnabled(true);\n"
                "                } catch (Throwable ignored) {}\n"
                "            }\n"
                "        }"
            ),
            (
                "        // colgram-cg42-setapppaused-safe-push\n"
                "        if (appResumeCount == 0 && !value && byScreenState) {\n"
                "            android.content.Context colgramWakeCtx = ApplicationLoader.applicationContext;\n"
                "            boolean colgramAlwaysBgWake = org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled();\n"
                "            boolean colgramThrottleWake = colgramWakeCtx != null && org.colgram.core.ColgramPowerGuard.shouldThrottle(colgramWakeCtx);\n"
                "            if (colgramAlwaysBgWake && !colgramThrottleWake) {\n"
                "                try {\n"
                "                    colgramEnsurePushConnectionEnabled(true);\n"
                "                } catch (Throwable ignored) {}\n"
                "                native_resumeNetwork(currentAccount, false);\n"
                "                checkConnection();\n"
                "                return;\n"
                "            }\n"
                "        }\n"
                "        if (appResumeCount == 0) {\n"
                "            if (!value && byScreenState) {\n"
                "                if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
                "                    try {\n"
                "                        colgramEnsurePushConnectionEnabled(true);\n"
                "                    } catch (Throwable ignored) {}\n"
                "                }\n"
                "                resumeNetworkMaybe();\n"
                "                checkConnection();\n"
                "                return;\n"
                "            }\n"
                "            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
                "                try {\n"
                "                    colgramEnsurePushConnectionEnabled(true);\n"
                "                } catch (Throwable ignored) {}\n"
                "            }\n"
                "            android.content.Context colgramPauseCtx = ApplicationLoader.applicationContext;\n"
                "            boolean colgramKeepGenericAlive = org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()\n"
                "                    && !byScreenState\n"
                "                    && ApplicationLoader.isScreenOn\n"
                "                    && (colgramPauseCtx == null || !org.colgram.core.ColgramPowerGuard.shouldThrottle(colgramPauseCtx));\n"
                "            if (!colgramKeepGenericAlive) {\n"
                "                if (lastPauseTime == 0) {\n"
                "                    lastPauseTime = System.currentTimeMillis();\n"
                "                }\n"
                "                native_pauseNetwork(currentAccount);\n"
                "            }\n"
                "        } else {\n"
                "            if (appPaused) {\n"
                "                return;\n"
                "            }\n"
                "            if (BuildVars.LOGS_ENABLED) {\n"
                "                FileLog.d(\"reset app pause time\");\n"
                "            }\n"
                "            if (lastPauseTime != 0 && System.currentTimeMillis() - lastPauseTime > 5000) {\n"
                "                getContactsController().checkContacts();\n"
                "            }\n"
                "            lastPauseTime = 0;\n"
                "            native_resumeNetwork(currentAccount, false);\n"
                "            checkConnection();\n"
                "            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
                "                try {\n"
                "                    colgramEnsurePushConnectionEnabled(true);\n"
                "                } catch (Throwable ignored) {}\n"
                "            }\n"
                "        }"
            ),
            (
                "        if (appResumeCount == 0 && !value && byScreenState) {\n"
                "            android.content.Context colgramWakeCtx = ApplicationLoader.applicationContext;\n"
                "            boolean colgramAlwaysBgWake = org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled();\n"
                "            boolean colgramThrottleWake = colgramWakeCtx != null && org.colgram.core.ColgramPowerGuard.shouldThrottle(colgramWakeCtx);\n"
                "            if (colgramAlwaysBgWake && !colgramThrottleWake) {\n"
                "                try {\n"
                "                    native_setPushConnectionEnabled(currentAccount, true);\n"
                "                } catch (Throwable ignored) {}\n"
                "                native_resumeNetwork(currentAccount, false);\n"
                "                checkConnection();\n"
                "                return;\n"
                "            }\n"
                "        }\n"
                "        if (appResumeCount == 0) {\n"
                "            if (!value && byScreenState) {\n"
                "                if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
                "                    try {\n"
                "                        native_setPushConnectionEnabled(currentAccount, true);\n"
                "                    } catch (Throwable ignored) {}\n"
                "                }\n"
                "                resumeNetworkMaybe();\n"
                "                checkConnection();\n"
                "                return;\n"
                "            }\n"
                "            if (lastPauseTime == 0) {\n"
                "                lastPauseTime = System.currentTimeMillis();\n"
                "            }\n"
                "            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
                "                try {\n"
                "                    native_setPushConnectionEnabled(currentAccount, true);\n"
                "                } catch (Throwable ignored) {}\n"
                "            }\n"
                "            android.content.Context colgramPauseCtx = ApplicationLoader.applicationContext;\n"
                "            // colgram-cg43-broadcast-keepalive\n"
                "            boolean colgramKeepGenericAlive = (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()\n"
                "                    && !byScreenState\n"
                "                    && ApplicationLoader.isScreenOn\n"
                "                    && (colgramPauseCtx == null || !org.colgram.core.ColgramPowerGuard.shouldThrottle(colgramPauseCtx)))\n"
                "                    || org.colgram.core.ColgramColemailerEngine.isBackgroundBroadcastActive();\n"
                "            if (!colgramKeepGenericAlive) {\n"
                "                native_pauseNetwork(currentAccount);\n"
                "            }\n"
                "        } else {\n"
                "            if (appPaused) {\n"
                "                return;\n"
                "            }\n"
                "            if (BuildVars.LOGS_ENABLED) {\n"
                "                FileLog.d(\"reset app pause time\");\n"
                "            }\n"
                "            if (lastPauseTime != 0 && System.currentTimeMillis() - lastPauseTime > 5000) {\n"
                "                getContactsController().checkContacts();\n"
                "            }\n"
                "            lastPauseTime = 0;\n"
                "            native_resumeNetwork(currentAccount, false);\n"
                "            checkConnection();\n"
                "            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
                "                try {\n"
                "                    native_setPushConnectionEnabled(currentAccount, true);\n"
                "                } catch (Throwable ignored) {}\n"
                "            }\n"
                "        }"
            ),
            (
                "        if (appResumeCount == 0 && !value && byScreenState) {\n"
                "            android.content.Context colgramWakeCtx = ApplicationLoader.applicationContext;\n"
                "            boolean colgramAlwaysBgWake = org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled();\n"
                "            boolean colgramThrottleWake = colgramWakeCtx != null && org.colgram.core.ColgramPowerGuard.shouldThrottle(colgramWakeCtx);\n"
                "            if (colgramAlwaysBgWake && !colgramThrottleWake) {\n"
                "                try {\n"
                "                    native_setPushConnectionEnabled(currentAccount, true);\n"
                "                } catch (Throwable ignored) {}\n"
                "                native_resumeNetwork(currentAccount, false);\n"
                "                checkConnection();\n"
                "                return;\n"
                "            }\n"
                "        }\n"
                "        if (appResumeCount == 0) {\n"
                "            if (!value && byScreenState) {\n"
                "                if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
                "                    try {\n"
                "                        native_setPushConnectionEnabled(currentAccount, true);\n"
                "                    } catch (Throwable ignored) {}\n"
                "                }\n"
                "                resumeNetworkMaybe();\n"
                "                checkConnection();\n"
                "                return;\n"
                "            }\n"
                "            if (lastPauseTime == 0) {\n"
                "                lastPauseTime = System.currentTimeMillis();\n"
                "            }\n"
                "            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
                "                try {\n"
                "                    native_setPushConnectionEnabled(currentAccount, true);\n"
                "                } catch (Throwable ignored) {}\n"
                "            }\n"
                "            android.content.Context colgramPauseCtx = ApplicationLoader.applicationContext;\n"
                "            boolean colgramKeepGenericAlive = org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()\n"
                "                    && !byScreenState\n"
                "                    && ApplicationLoader.isScreenOn\n"
                "                    && (colgramPauseCtx == null || !org.colgram.core.ColgramPowerGuard.shouldThrottle(colgramPauseCtx));\n"
                "            if (!colgramKeepGenericAlive) {\n"
                "                native_pauseNetwork(currentAccount);\n"
                "            }\n"
                "        } else {\n"
                "            if (appPaused) {\n"
                "                return;\n"
                "            }\n"
                "            if (BuildVars.LOGS_ENABLED) {\n"
                "                FileLog.d(\"reset app pause time\");\n"
                "            }\n"
                "            if (lastPauseTime != 0 && System.currentTimeMillis() - lastPauseTime > 5000) {\n"
                "                getContactsController().checkContacts();\n"
                "            }\n"
                "            lastPauseTime = 0;\n"
                "            native_resumeNetwork(currentAccount, false);\n"
                "            checkConnection();\n"
                "            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
                "                try {\n"
                "                    native_setPushConnectionEnabled(currentAccount, true);\n"
                "                } catch (Throwable ignored) {}\n"
                "            }\n"
                "        }"
            ),
            (
                "        if (appResumeCount == 0) {\n"
                "            if (!value && byScreenState) {\n"
                "                if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
                "                    try {\n"
                "                        native_setPushConnectionEnabled(currentAccount, true);\n"
                "                    } catch (Throwable ignored) {}\n"
                "                }\n"
                "                resumeNetworkMaybe();\n"
                "                checkConnection();\n"
                "                return;\n"
                "            }\n"
                "            if (lastPauseTime == 0) {\n"
                "                lastPauseTime = System.currentTimeMillis();\n"
                "            }\n"
                "            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
                "                try {\n"
                "                    native_setPushConnectionEnabled(currentAccount, true);\n"
                "                } catch (Throwable ignored) {}\n"
                "            }\n"
                "            native_pauseNetwork(currentAccount);\n"
                "        } else {\n"
                "            if (appPaused) {\n"
                "                return;\n"
                "            }\n"
                "            if (BuildVars.LOGS_ENABLED) {\n"
                "                FileLog.d(\"reset app pause time\");\n"
                "            }\n"
                "            if (lastPauseTime != 0 && System.currentTimeMillis() - lastPauseTime > 5000) {\n"
                "                getContactsController().checkContacts();\n"
                "            }\n"
                "            lastPauseTime = 0;\n"
                "            native_resumeNetwork(currentAccount, false);\n"
                "            checkConnection();\n"
                "            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
                "                try {\n"
                "                    native_setPushConnectionEnabled(currentAccount, true);\n"
                "                } catch (Throwable ignored) {}\n"
                "            }\n"
                "        }"
            ),
        (
            "        // colgram-cg42-setapppaused-safe-push\n"
            "        // colgram-cg43-setapppaused-broadcast-safe-push\n"
            "        if (appResumeCount == 0 && !value && byScreenState) {\n"
            "            android.content.Context colgramWakeCtx = ApplicationLoader.applicationContext;\n"
            "            boolean colgramAlwaysBgWake = org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled();\n"
            "            boolean colgramThrottleWake = colgramWakeCtx != null && org.colgram.core.ColgramPowerGuard.shouldThrottle(colgramWakeCtx);\n"
            "            if (colgramAlwaysBgWake && !colgramThrottleWake) {\n"
            "                try {\n"
            "                    colgramEnsurePushConnectionEnabled(true);\n"
            "                } catch (Throwable ignored) {}\n"
            "                native_resumeNetwork(currentAccount, false);\n"
            "                checkConnection();\n"
            "                return;\n"
            "            }\n"
            "        }\n"
            "        if (appResumeCount == 0) {\n"
            "            if (!value && byScreenState) {\n"
            "                if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
            "                    try {\n"
            "                        colgramEnsurePushConnectionEnabled(true);\n"
            "                    } catch (Throwable ignored) {}\n"
            "                }\n"
            "                resumeNetworkMaybe();\n"
            "                checkConnection();\n"
            "                return;\n"
            "            }\n"
            "            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
            "                try {\n"
            "                    colgramEnsurePushConnectionEnabled(true);\n"
            "                } catch (Throwable ignored) {}\n"
            "            }\n"
            "            android.content.Context colgramPauseCtx = ApplicationLoader.applicationContext;\n"
            "            // colgram-cg43-broadcast-keepalive\n"
            "            boolean colgramKeepGenericAlive = (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()\n"
            "                    && !byScreenState\n"
            "                    && ApplicationLoader.isScreenOn\n"
            "                    && (colgramPauseCtx == null || !org.colgram.core.ColgramPowerGuard.shouldThrottle(colgramPauseCtx)))\n"
            "                    || org.colgram.core.ColgramColemailerEngine.isBackgroundBroadcastActive();\n"
            "            if (!colgramKeepGenericAlive) {\n"
            "                if (lastPauseTime == 0) {\n"
            "                    lastPauseTime = System.currentTimeMillis();\n"
            "                }\n"
            "                native_pauseNetwork(currentAccount);\n"
            "            }\n"
            "        } else {\n"
            "            if (appPaused) {\n"
            "                return;\n"
            "            }\n"
            "            if (BuildVars.LOGS_ENABLED) {\n"
            "                FileLog.d(\"reset app pause time\");\n"
            "            }\n"
            "            if (lastPauseTime != 0 && System.currentTimeMillis() - lastPauseTime > 5000) {\n"
            "                getContactsController().checkContacts();\n"
            "            }\n"
            "            lastPauseTime = 0;\n"
            "            native_resumeNetwork(currentAccount, false);\n"
            "            checkConnection();\n"
            "            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
            "                try {\n"
            "                    colgramEnsurePushConnectionEnabled(true);\n"
            "                } catch (Throwable ignored) {}\n"
            "            }\n"
            "        }"
        ),
        (
            "        // colgram-cg44-raw-bg-pause\n"
            "        if (appResumeCount == 0 && !value && byScreenState) {\n"
            "            android.content.Context colgramWakeCtx = ApplicationLoader.applicationContext;\n"
            "            boolean colgramBroadcastWake = org.colgram.core.ColgramColemailerEngine.isBackgroundBroadcastActive();\n"
            "            boolean colgramWakeHasBots = (getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot)\n"
            "                    || (colgramWakeCtx != null && org.colgram.core.ColgramBotSync.getBotToken(colgramWakeCtx, currentAccount) != null);\n"
            "            boolean colgramAlwaysBgWake = org.colgram.core.ColgramOptimizer.shouldKeepBackgroundNetwork(\n"
            "                    colgramWakeCtx, colgramWakeHasBots, colgramBroadcastWake);\n"
            "            if (colgramAlwaysBgWake) {\n"
            "                if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
            "                    try {\n"
            "                        native_setPushConnectionEnabled(currentAccount, true);\n"
            "                    } catch (Throwable ignored) {}\n"
            "                }\n"
            "                native_resumeNetwork(currentAccount, false);\n"
            "                checkConnection();\n"
            "            } else if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
            "                try {\n"
            "                    native_setPushConnectionEnabled(currentAccount, true);\n"
            "                } catch (Throwable ignored) {}\n"
            "            }\n"
            "            return;\n"
            "        }\n"
            "        if (appResumeCount == 0) {\n"
            "            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
            "                try {\n"
            "                    native_setPushConnectionEnabled(currentAccount, true);\n"
            "                } catch (Throwable ignored) {}\n"
            "            }\n"
            "            android.content.Context colgramPauseCtx = ApplicationLoader.applicationContext;\n"
            "            boolean colgramBroadcastActive = org.colgram.core.ColgramColemailerEngine.isBackgroundBroadcastActive();\n"
            "            boolean colgramHasBots = (getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot)\n"
            "                    || (colgramPauseCtx != null && org.colgram.core.ColgramBotSync.getBotToken(colgramPauseCtx, currentAccount) != null);\n"
            "            // colgram-cg43-broadcast-keepalive\n"
            "            boolean colgramKeepGenericAlive = org.colgram.core.ColgramOptimizer.shouldKeepBackgroundNetwork(\n"
            "                    colgramPauseCtx, colgramHasBots, colgramBroadcastActive)\n"
            "                    && (colgramBroadcastActive || (!byScreenState && ApplicationLoader.isScreenOn));\n"
            "            if (!colgramKeepGenericAlive) {\n"
            "                if (lastPauseTime == 0) {\n"
            "                    lastPauseTime = System.currentTimeMillis();\n"
            "                }\n"
            "                native_pauseNetwork(currentAccount);\n"
            "            }\n"
            "        } else {\n"
            "            if (appPaused) {\n"
            "                return;\n"
            "            }\n"
            "            if (BuildVars.LOGS_ENABLED) {\n"
            "                FileLog.d(\"reset app pause time\");\n"
            "            }\n"
            "            if (lastPauseTime != 0 && System.currentTimeMillis() - lastPauseTime > 5000) {\n"
            "                getContactsController().checkContacts();\n"
            "            }\n"
            "            lastPauseTime = 0;\n"
            "            native_resumeNetwork(currentAccount, false);\n"
            "            checkConnection();\n"
            "            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
            "                try {\n"
            "                    native_setPushConnectionEnabled(currentAccount, true);\n"
            "                } catch (Throwable ignored) {}\n"
            "            }\n"
            "        }"
        ),
        (
            "        // colgram-cg44-raw-bg-pause\n"
            "        if (appResumeCount == 0 && !value && byScreenState) {\n"
            "            android.content.Context colgramWakeCtx = ApplicationLoader.applicationContext;\n"
            "            boolean colgramBroadcastWake = org.colgram.core.ColgramColemailerEngine.isBackgroundBroadcastActive();\n"
            "            boolean colgramWakeHasBots = (getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot)\n"
            "                    || (colgramWakeCtx != null && org.colgram.core.ColgramBotSync.getBotToken(colgramWakeCtx, currentAccount) != null);\n"
            "            boolean colgramAlwaysBgWake = org.colgram.core.ColgramOptimizer.shouldKeepBackgroundNetwork(\n"
            "                    colgramWakeCtx, colgramWakeHasBots, colgramBroadcastWake);\n"
            "            if (colgramAlwaysBgWake) {\n"
            "                if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
            "                    try {\n"
            "                        native_setPushConnectionEnabled(currentAccount, true);\n"
            "                    } catch (Throwable ignored) {}\n"
            "                }\n"
            "                native_resumeNetwork(currentAccount, false);\n"
            "                checkConnection();\n"
            "            } else if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
            "                try {\n"
            "                    native_setPushConnectionEnabled(currentAccount, true);\n"
            "                } catch (Throwable ignored) {}\n"
            "            }\n"
            "            return;\n"
            "        }\n"
            "        if (appResumeCount == 0) {\n"
            "            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
            "                try {\n"
            "                    native_setPushConnectionEnabled(currentAccount, true);\n"
            "                } catch (Throwable ignored) {}\n"
            "            }\n"
            "            android.content.Context colgramPauseCtx = ApplicationLoader.applicationContext;\n"
            "            boolean colgramBroadcastActive = org.colgram.core.ColgramColemailerEngine.isBackgroundBroadcastActive();\n"
            "            boolean colgramHasBots = (getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot)\n"
            "                    || (colgramPauseCtx != null && org.colgram.core.ColgramBotSync.getBotToken(colgramPauseCtx, currentAccount) != null);\n"
            "            // colgram-cg46-screenon-alwaysbg-keepalive\n"
            "            boolean colgramScreenOnAlwaysBg = ApplicationLoader.isScreenOn\n"
            "                    && org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()\n"
            "                    && !org.colgram.core.ColgramPowerGuard.shouldThrottle(colgramPauseCtx);\n"
            "            boolean colgramKeepGenericAlive = colgramScreenOnAlwaysBg\n"
            "                    || (org.colgram.core.ColgramOptimizer.shouldKeepBackgroundNetwork(\n"
            "                            colgramPauseCtx, colgramHasBots, colgramBroadcastActive)\n"
            "                        && (colgramBroadcastActive || (!byScreenState && ApplicationLoader.isScreenOn)));\n"
            "            if (!colgramKeepGenericAlive) {\n"
            "                if (lastPauseTime == 0) {\n"
            "                    lastPauseTime = System.currentTimeMillis();\n"
            "                }\n"
            "                native_pauseNetwork(currentAccount);\n"
            "            }\n"
            "        } else {\n"
            "            if (appPaused) {\n"
            "                return;\n"
            "            }\n"
            "            if (BuildVars.LOGS_ENABLED) {\n"
            "                FileLog.d(\"reset app pause time\");\n"
            "            }\n"
            "            if (lastPauseTime != 0 && System.currentTimeMillis() - lastPauseTime > 5000) {\n"
            "                getContactsController().checkContacts();\n"
            "            }\n"
            "            lastPauseTime = 0;\n"
            "            native_resumeNetwork(currentAccount, false);\n"
            "            checkConnection();\n"
            "            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
            "                try {\n"
            "                    native_setPushConnectionEnabled(currentAccount, true);\n"
            "                } catch (Throwable ignored) {}\n"
            "            }\n"
            "        }"
        ),
        ],
        (
            "        // colgram-cg42-setapppaused-safe-push\n"
            "        // colgram-cg43-setapppaused-broadcast-safe-push\n"
            "        // colgram-cg44-smart-bg-pause\n"
            "        // colgram-cg47-nonempty-bot-token\n"
            "        if (appResumeCount == 0 && !value && byScreenState) {\n"
            "            android.content.Context colgramWakeCtx = ApplicationLoader.applicationContext;\n"
            "            boolean colgramBroadcastWake = org.colgram.core.ColgramColemailerEngine.isBackgroundBroadcastActive();\n"
            "            boolean colgramWakeHasBots = (getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot)\n"
            "                    || (colgramWakeCtx != null && !android.text.TextUtils.isEmpty(org.colgram.core.ColgramBotSync.getBotToken(colgramWakeCtx, currentAccount)));\n"
            "            boolean colgramAlwaysBgWake = org.colgram.core.ColgramOptimizer.shouldKeepBackgroundNetwork(\n"
            "                    colgramWakeCtx, colgramWakeHasBots, colgramBroadcastWake);\n"
            "            if (colgramAlwaysBgWake) {\n"
            "                if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
            "                    try {\n"
            "                        colgramEnsurePushConnectionEnabled(true);\n"
            "                    } catch (Throwable ignored) {}\n"
            "                }\n"
            "                // colgram-cg64-screenon-partial-wake\n"
            "                boolean colgramWakePartial = !colgramBroadcastWake && !colgramWakeHasBots;\n"
            "                native_resumeNetwork(currentAccount, colgramWakePartial);\n"
            "                checkConnection();\n"
            "            } else if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
            "                try {\n"
            "                    colgramEnsurePushConnectionEnabled(true);\n"
            "                } catch (Throwable ignored) {}\n"
            "            }\n"
            "            return;\n"
            "        }\n"
            "        if (appResumeCount == 0) {\n"
            "            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
            "                try {\n"
            "                    colgramEnsurePushConnectionEnabled(true);\n"
            "                } catch (Throwable ignored) {}\n"
            "            }\n"
            "            android.content.Context colgramPauseCtx = ApplicationLoader.applicationContext;\n"
            "            boolean colgramBroadcastActive = org.colgram.core.ColgramColemailerEngine.isBackgroundBroadcastActive();\n"
            "            boolean colgramHasBots = (getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot)\n"
            "                    || (colgramPauseCtx != null && !android.text.TextUtils.isEmpty(org.colgram.core.ColgramBotSync.getBotToken(colgramPauseCtx, currentAccount)));\n"
            "            // colgram-cg47-pause-generic-in-bg (superseded by cg50)\n"
            "            // colgram-cg50-alwaysbg-keep-generic-alive\n"
            "            // colgram-cg64-push-armed-adaptive-pause\n"
            "            boolean colgramScreenOffPause = byScreenState && value || !ApplicationLoader.isScreenOn;\n"
            "            boolean colgramMustKeepGeneric = colgramBroadcastActive\n"
            "                    || (colgramHasBots\n"
            "                        && org.colgram.core.ColgramOptimizer.shouldKeepBackgroundNetwork(\n"
            "                                colgramPauseCtx, true, false));\n"
            "            boolean colgramKeepGenericAlive = colgramMustKeepGeneric\n"
            "                    || (!colgramScreenOffPause && !byScreenState && ApplicationLoader.isScreenOn\n"
            "                        && org.colgram.core.ColgramOptimizer.shouldKeepBackgroundNetwork(\n"
            "                                colgramPauseCtx, colgramHasBots, colgramBroadcastActive));\n"
            "            if (colgramScreenOffPause && !colgramMustKeepGeneric) {\n"
            "                org.telegram.messenger.AndroidUtilities.cancelRunOnUIThread(colgramGracePauseRunnable);\n"
            "                if (lastPauseTime == 0) {\n"
            "                    lastPauseTime = System.currentTimeMillis();\n"
            "                }\n"
            "                native_pauseNetwork(currentAccount);\n"
            "            } else if (!colgramKeepGenericAlive) {\n"
            "                org.telegram.messenger.AndroidUtilities.cancelRunOnUIThread(colgramGracePauseRunnable);\n"
            "                if (lastPauseTime == 0) {\n"
            "                    lastPauseTime = System.currentTimeMillis();\n"
            "                }\n"
            "                native_pauseNetwork(currentAccount);\n"
            "            } else if (!colgramMustKeepGeneric) {\n"
            "                // Screen-ON in another app: keep Generic briefly (50s grace) to avoid CG50 quick-switch drop,\n"
            "                // then pause Generic while keeping ConnectionTypePush armed for <1s instant pushes.\n"
            "                org.telegram.messenger.AndroidUtilities.cancelRunOnUIThread(colgramGracePauseRunnable);\n"
            "                org.telegram.messenger.AndroidUtilities.runOnUIThread(colgramGracePauseRunnable, 50_000L);\n"
            "            } else if (lastPauseTime != 0) {\n"
            "                org.telegram.messenger.AndroidUtilities.cancelRunOnUIThread(colgramGracePauseRunnable);\n"
            "                lastPauseTime = 0;\n"
            "                native_resumeNetwork(currentAccount, false);\n"
            "            }\n"
            "        } else {\n"
            "            org.telegram.messenger.AndroidUtilities.cancelRunOnUIThread(colgramGracePauseRunnable);\n"
            "            if (appPaused) {\n"
            "                return;\n"
            "            }\n"
            "            if (BuildVars.LOGS_ENABLED) {\n"
            "                FileLog.d(\"reset app pause time\");\n"
            "            }\n"
            "            if (lastPauseTime != 0 && System.currentTimeMillis() - lastPauseTime > 5000) {\n"
            "                getContactsController().checkContacts();\n"
            "            }\n"
            "            lastPauseTime = 0;\n"
            "            native_resumeNetwork(currentAccount, false);\n"
            "            checkConnection();\n"
            "            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
            "                try {\n"
            "                    colgramEnsurePushConnectionEnabled(true);\n"
            "                } catch (Throwable ignored) {}\n"
            "            }\n"
            "        }"
        ),
        "ConnectionsManager set lastPauseTime only when calling native_pauseNetwork, deduplicate push enables & gate background wake/pause via ColgramOptimizer (CG42+CG43+CG44)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg44-smart-bg-pause",
    )
    changed |= _patch_eol_variants(
        path,
        [
            "            boolean colgramWakeHasBots = (getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot)\n"
            "                    || (colgramWakeCtx != null && org.colgram.core.ColgramBotSync.getBotToken(colgramWakeCtx, currentAccount) != null);",
        ],
        (
            "            boolean colgramWakeHasBots = (getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot)\n"
            "                    || (colgramWakeCtx != null && !android.text.TextUtils.isEmpty(org.colgram.core.ColgramBotSync.getBotToken(colgramWakeCtx, currentAccount)));"
        ),
        "ConnectionsManager fix wake getBotToken != null bug -> !TextUtils.isEmpty (CG47)",
        eol_patch_fn=eol_patch_fn,
        marker="!android.text.TextUtils.isEmpty(org.colgram.core.ColgramBotSync.getBotToken(colgramWakeCtx",
    )
    changed |= _patch_eol_variants(
        path,
        [
            "            boolean colgramHasBots = (getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot)\n"
            "                    || (colgramPauseCtx != null && org.colgram.core.ColgramBotSync.getBotToken(colgramPauseCtx, currentAccount) != null);",
        ],
        (
            "            boolean colgramHasBots = (getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot)\n"
            "                    || (colgramPauseCtx != null && !android.text.TextUtils.isEmpty(org.colgram.core.ColgramBotSync.getBotToken(colgramPauseCtx, currentAccount)));"
        ),
        "ConnectionsManager fix pause getBotToken != null bug -> !TextUtils.isEmpty (CG47)",
        eol_patch_fn=eol_patch_fn,
        marker="!android.text.TextUtils.isEmpty(org.colgram.core.ColgramBotSync.getBotToken(colgramPauseCtx",
    )

    return changed


def _patch_media_data_controller(repo_path: str, eol_patch_fn=None) -> bool:
    """Emit messagesDidLoad right after local SQLite reply resolution without waiting on network replies/stories (CG44)."""
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "messenger",
        "MediaDataController.java",
    )
    if not os.path.isfile(path):
        return False

    return _patch_eol_variants(
        path,
        [
            (
                "            AtomicInteger requestsCount = new AtomicInteger(2);\n"
                "            getMessagesStorage().getStorageQueue().postRunnable(() -> {\n"
                "                Timer.done(t4);\n"
                "                try {\n"
                "                    getMessagesController().getStoriesController().fillMessagesWithStories(finalMessagesWithUnknownStories, () -> {\n"
                "                        if (requestsCount.decrementAndGet() == 0) {\n"
                "                            if (callback != null) {\n"
                "                                AndroidUtilities.runOnUIThread(callback);\n"
                "                            }\n"
                "                        }\n"
                "                    }, classGuid, logLogger);\n"
                "                    if (replyMessageOwners.isEmpty()) {\n"
                "                        Timer.log(logLogger, \"loadReplyMessagesForMessages: empty replyMessageOwners\");\n"
                "                        if (requestsCount.decrementAndGet() == 0) {\n"
                "                            if (callback != null) {\n"
                "                                AndroidUtilities.runOnUIThread(callback);\n"
                "                            }\n"
                "                        }\n"
                "                        return;\n"
                "                    }\n\n"
                "                    Timer.Task t5 = Timer.start(logLogger, \"loadReplyMessagesForMessages: getting reply messages\");\n\n"
                "                    ArrayList<TLRPC.Message> result = new ArrayList<>();\n"
                "                    ArrayList<TLRPC.User> users = new ArrayList<>();\n"
                "                    ArrayList<TLRPC.Chat> chats = new ArrayList<>();\n"
                "                    ArrayList<Long> usersToLoad = new ArrayList<>();\n"
                "                    ArrayList<Long> chatsToLoad = new ArrayList<>();\n\n"
                "                    for (int b = 0, N2 = replyMessageOwners.size(); b < N2; b++) {\n"
                "                        long did = replyMessageOwners.keyAt(b);\n"
                "                        SparseArray<ArrayList<MessageObject>> owners = replyMessageOwners.valueAt(b);\n"
                "                        ArrayList<Integer> ids = dialogReplyMessagesIds.get(-did);\n"
                "                        if (ids == null) {\n"
                "                            continue;\n"
                "                        }\n"
                "                        for (int i = 0; i < 2; i++) {\n"
                "                            if (i == 1 && !scheduled) {\n"
                "                                continue;\n"
                "                            }\n"
                "                            boolean findInScheduled = i == 1;\n"
                "                            SQLiteCursor cursor;\n"
                "                            if (findInScheduled) {\n"
                "                                cursor = getMessagesStorage().getDatabase().queryFinalized(String.format(Locale.US, \"SELECT data, mid, date, uid FROM scheduled_messages_v2 WHERE mid IN(%s) AND uid = %d\", TextUtils.join(\",\", ids), dialogId));\n"
                "                            } else {\n"
                "                                cursor = getMessagesStorage().getDatabase().queryFinalized(String.format(Locale.US, \"SELECT data, mid, date, uid FROM messages_v2 WHERE mid IN(%s) AND uid = %d\", TextUtils.join(\",\", ids), dialogId));\n"
                "                            }\n"
                "                            while (cursor.next()) {\n"
                "                                NativeByteBuffer data = cursor.byteBufferValue(0);\n"
                "                                if (data != null) {\n"
                "                                    TLRPC.Message message = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);\n"
                "                                    message.readAttachPath(data, getUserConfig().clientUserId);\n"
                "                                    data.reuse();\n"
                "                                    message.id = cursor.intValue(1);\n"
                "                                    message.date = cursor.intValue(2);\n"
                "                                    message.dialog_id = dialogId;\n"
                "                                    MessagesStorage.addUsersAndChatsFromMessage(message, usersToLoad, chatsToLoad, null);\n"
                "                                    result.add(message);\n\n"
                "                                    long channelId = message.peer_id != null ? message.peer_id.channel_id : 0;\n"
                "                                    ArrayList<Integer> mids = dialogReplyMessagesIds.get(channelId);\n"
                "                                    if (mids != null) {\n"
                "                                        mids.remove((Integer) message.id);\n"
                "                                        if (mids.isEmpty()) {\n"
                "                                            dialogReplyMessagesIds.remove(channelId);\n"
                "                                        }\n"
                "                                    }\n"
                "                                }\n"
                "                            }\n"
                "                            cursor.dispose();\n"
                "                        }\n\n"
                "                        ArrayList<Integer> ephemeralIds = new ArrayList<>();\n"
                "                        for (int msgId: ids) {\n"
                "                            if (MessageObject.isEphemeralMessageId(msgId)) {\n"
                "                                ephemeralIds.add(MessageObject.ephemeralMessageIdUnpack(msgId));\n"
                "                            }\n"
                "                        }\n"
                "                        if (!ephemeralIds.isEmpty()) {\n"
                "                            ArrayList<TL_ephemeral.EphemeralMessage> ephemeralMessages = getMessagesStorage().getEphemeralMessagesInternal(dialogId, ephemeralIds);\n"
                "                            if (ephemeralMessages != null) {\n"
                "                                for (TL_ephemeral.EphemeralMessage ephemeralMessage : ephemeralMessages) {\n"
                "                                    TLRPC.Message convetedEphemeralMessage = EphemeralMessagesHelper.convertEphemeralToFakeDefault(ephemeralMessage);\n"
                "                                    MessagesStorage.addUsersAndChatsFromMessage(convetedEphemeralMessage, usersToLoad, chatsToLoad, null);\n"
                "                                    result.add(convetedEphemeralMessage);\n"
                "                                }\n"
                "                            }\n"
                "                        }\n"
                "                    }\n\n"
                "                    if (!usersToLoad.isEmpty()) {\n"
                "                        getMessagesStorage().getUsersInternal(usersToLoad, users);\n"
                "                    }\n"
                "                    if (!chatsToLoad.isEmpty()) {\n"
                "                        getMessagesStorage().getChatsInternal(TextUtils.join(\",\", chatsToLoad), chats);\n"
                "                    }\n"
                "                    broadcastReplyMessages(result, replyMessageOwners, users, chats, dialogId, true);\n\n"
                "                    if (!dialogReplyMessagesIds.isEmpty()) {\n"
                "                        Timer.done(t5);\n"
                "                        for (int a = 0, N = dialogReplyMessagesIds.size(); a < N; a++) {\n"
                "                            long channelId = dialogReplyMessagesIds.keyAt(a);\n"
                "                            if (scheduled) {\n"
                "                                Timer.Task t6 = Timer.start(logLogger, \"loadReplyMessagesForMessages: load scheduled\");\n"
                "                                TLRPC.TL_messages_getScheduledMessages req = new TLRPC.TL_messages_getScheduledMessages();\n"
                "                                req.peer = getMessagesController().getInputPeer(dialogId);\n"
                "                                req.id = dialogReplyMessagesIds.valueAt(a);\n"
                "                                int reqId = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
                "                                    Timer.done(t6);\n"
                "                                    if (error == null) {\n"
                "                                        TLRPC.messages_Messages messagesRes = (TLRPC.messages_Messages) response;\n"
                "                                        for (int i = 0; i < messagesRes.messages.size(); i++) {\n"
                "                                            TLRPC.Message message = messagesRes.messages.get(i);\n"
                "                                            if (message instanceof TLRPC.TL_messageEmpty) {\n"
                "                                                messagesRes.messages.remove(i);\n"
                "                                                i--;\n"
                "                                            }\n"
                "                                        }\n"
                "                                        if (messagesRes.messages.size() < req.id.size()) {\n"
                "                                            TLObject req2;\n"
                "                                            if (channelId != 0) {\n"
                "                                                TLRPC.TL_channels_getMessages reqInner = new TLRPC.TL_channels_getMessages();\n"
                "                                                reqInner.channel = getMessagesController().getInputChannel(channelId);\n"
                "                                                reqInner.id = req.id;\n"
                "                                                req2 = reqInner;\n"
                "                                            } else {\n"
                "                                                TLRPC.TL_messages_getMessages reqInner = new TLRPC.TL_messages_getMessages();\n"
                "                                                reqInner.id = req.id;\n"
                "                                                req2 = reqInner;\n"
                "                                            }\n"
                "                                            getConnectionsManager().sendRequest(req2, (response2, error2) -> {\n"
                "                                                if (error == null) {\n"
                "                                                    TLRPC.messages_Messages messagesRes2 = (TLRPC.messages_Messages) response2;\n"
                "                                                    messagesRes.messages.addAll(messagesRes2.messages);\n"
                "                                                    messagesRes.users.addAll(messagesRes2.users);\n"
                "                                                    messagesRes.chats.addAll(messagesRes2.chats);\n"
                "                                                    for (int i = 0; i < messagesRes.messages.size(); i++) {\n"
                "                                                        TLRPC.Message message = messagesRes.messages.get(i);\n"
                "                                                        if (message.dialog_id == 0) {\n"
                "                                                            message.dialog_id = dialogId;\n"
                "                                                        }\n"
                "                                                    }\n"
                "                                                    MessageObject.fixMessagePeer(messagesRes.messages, channelId);\n"
                "                                                    ImageLoader.saveMessagesThumbs(messagesRes.messages);\n"
                "                                                    broadcastReplyMessages(messagesRes.messages, replyMessageOwners, messagesRes.users, messagesRes.chats, dialogId, false);\n"
                "                                                    getMessagesStorage().putUsersAndChats(messagesRes.users, messagesRes.chats, true, true);\n"
                "                                                    saveReplyMessages(replyMessageOwners, messagesRes.messages, scheduled);\n"
                "                                                }\n"
                "                                            });\n"
                "                                        } else {\n"
                "                                            for (int i = 0; i < messagesRes.messages.size(); i++) {\n"
                "                                                TLRPC.Message message = messagesRes.messages.get(i);\n"
                "                                                if (message.dialog_id == 0) {\n"
                "                                                    message.dialog_id = dialogId;\n"
                "                                                }\n"
                "                                            }\n"
                "                                            MessageObject.fixMessagePeer(messagesRes.messages, channelId);\n"
                "                                            ImageLoader.saveMessagesThumbs(messagesRes.messages);\n"
                "                                            broadcastReplyMessages(messagesRes.messages, replyMessageOwners, messagesRes.users, messagesRes.chats, dialogId, false);\n"
                "                                            getMessagesStorage().putUsersAndChats(messagesRes.users, messagesRes.chats, true, true);\n"
                "                                            saveReplyMessages(replyMessageOwners, messagesRes.messages, scheduled);\n"
                "                                        }\n"
                "                                    } else {\n"
                "                                        Timer.log(logLogger, \"getScheduledMessages error: \" + error.code + \" \" + error.text);\n"
                "                                    }\n"
                "                                    if (requestsCount.decrementAndGet() == 0) {\n"
                "                                        if (callback != null) {\n"
                "                                            AndroidUtilities.runOnUIThread(callback);\n"
                "                                        }\n"
                "                                    }\n"
                "                                });\n"
                "                                if (classGuid != 0) {\n"
                "                                    getConnectionsManager().bindRequestToGuid(reqId, classGuid);\n"
                "                                }\n"
                "                            } else if (channelId != 0) {\n"
                "                                Timer.Task t6 = Timer.start(logLogger, \"loadReplyMessagesForMessages: load channel messages\");\n"
                "                                TLRPC.TL_channels_getMessages req = new TLRPC.TL_channels_getMessages();\n"
                "                                req.channel = getMessagesController().getInputChannel(channelId);\n"
                "                                req.id = dialogReplyMessagesIds.valueAt(a);\n"
                "                                int reqId = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
                "                                    Timer.done(t6);\n"
                "                                    if (error == null) {\n"
                "                                        TLRPC.messages_Messages messagesRes = (TLRPC.messages_Messages) response;\n"
                "                                        for (int i = 0; i < messagesRes.messages.size(); i++) {\n"
                "                                            TLRPC.Message message = messagesRes.messages.get(i);\n"
                "                                            if (message.dialog_id == 0) {\n"
                "                                                message.dialog_id = dialogId;\n"
                "                                            }\n"
                "                                        }\n"
                "                                        MessageObject.fixMessagePeer(messagesRes.messages, channelId);\n"
                "                                        ImageLoader.saveMessagesThumbs(messagesRes.messages);\n"
                "                                        broadcastReplyMessages(messagesRes.messages, replyMessageOwners, messagesRes.users, messagesRes.chats, dialogId, false);\n"
                "                                        getMessagesStorage().putUsersAndChats(messagesRes.users, messagesRes.chats, true, true);\n"
                "                                        saveReplyMessages(replyMessageOwners, messagesRes.messages, scheduled);\n"
                "                                    } else {\n"
                "                                        Timer.log(logLogger, \"channels.getMessages error: \" + error.code + \" \" + error.text);\n"
                "                                    }\n"
                "                                    if (requestsCount.decrementAndGet() == 0) {\n"
                "                                        if (callback != null) {\n"
                "                                            AndroidUtilities.runOnUIThread(callback);\n"
                "                                        }\n"
                "                                    }\n"
                "                                });\n"
                "                                if (classGuid != 0) {\n"
                "                                    getConnectionsManager().bindRequestToGuid(reqId, classGuid);\n"
                "                                }\n"
                "                            } else {\n"
                "                                Timer.Task t6 = Timer.start(logLogger, \"loadReplyMessagesForMessages: load messages\");\n"
                "                                TLRPC.TL_messages_getMessages req = new TLRPC.TL_messages_getMessages();\n"
                "                                req.id = dialogReplyMessagesIds.valueAt(a);\n"
                "                                int reqId = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
                "                                    Timer.done(t6);\n"
                "                                    if (error == null) {\n"
                "                                        TLRPC.messages_Messages messagesRes = (TLRPC.messages_Messages) response;\n"
                "                                        for (int i = 0; i < messagesRes.messages.size(); i++) {\n"
                "                                            TLRPC.Message message = messagesRes.messages.get(i);\n"
                "                                            if (message.dialog_id == 0) {\n"
                "                                                message.dialog_id = dialogId;\n"
                "                                            }\n"
                "                                        }\n"
                "                                        ImageLoader.saveMessagesThumbs(messagesRes.messages);\n"
                "                                        broadcastReplyMessages(messagesRes.messages, replyMessageOwners, messagesRes.users, messagesRes.chats, dialogId, false);\n"
                "                                        getMessagesStorage().putUsersAndChats(messagesRes.users, messagesRes.chats, true, true);\n"
                "                                        saveReplyMessages(replyMessageOwners, messagesRes.messages, scheduled);\n"
                "                                    } else {\n"
                "                                        Timer.log(logLogger, \"messages.getMessages error: \" + error.code + \" \" + error.text);\n"
                "                                    }\n"
                "                                    if (requestsCount.decrementAndGet() == 0) {\n"
                "                                        if (callback != null) {\n"
                "                                            AndroidUtilities.runOnUIThread(callback);\n"
                "                                        }\n"
                "                                    }\n"
                "                                });\n"
                "                                if (classGuid != 0) {\n"
                "                                    getConnectionsManager().bindRequestToGuid(reqId, classGuid);\n"
                "                                }\n"
                "                            }\n"
                "                        }\n"
                "                    } else {\n"
                "                        Timer.done(t5);\n"
                "                        if (requestsCount.decrementAndGet() == 0) {\n"
                "                            if (callback != null) {\n"
                "                                AndroidUtilities.runOnUIThread(callback);\n"
                "                            }\n"
                "                        }\n"
                "                    }\n"
                "                } catch (Exception e) {\n"
                "                    if (callback != null) {\n"
                "                        AndroidUtilities.runOnUIThread(callback);\n"
                "                    }\n"
                "                    FileLog.e(e);\n"
                "                }"
            ),
        ],
        (
            "            // colgram-cg44-nonblocking-replies\n"
            "            final java.util.concurrent.atomic.AtomicBoolean colgramCallbackDispatched = new java.util.concurrent.atomic.AtomicBoolean(false);\n"
            "            final Runnable colgramDispatchCallbackOnce = () -> {\n"
            "                if (colgramCallbackDispatched.compareAndSet(false, true) && callback != null) {\n"
            "                    AndroidUtilities.runOnUIThread(callback);\n"
            "                }\n"
            "            };\n"
            "            AtomicInteger requestsCount = new AtomicInteger(2);\n"
            "            getMessagesStorage().getStorageQueue().postRunnable(() -> {\n"
            "                Timer.done(t4);\n"
            "                try {\n"
            "                    getMessagesController().getStoriesController().fillMessagesWithStories(finalMessagesWithUnknownStories, () -> {\n"
            "                        if (colgramCallbackDispatched.get()) {\n"
            "                            AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.replyMessagesDidLoad, dialogId, new ArrayList<MessageObject>(), null));\n"
            "                        } else if (requestsCount.decrementAndGet() == 0) {\n"
            "                            colgramDispatchCallbackOnce.run();\n"
            "                        }\n"
            "                    }, classGuid, logLogger);\n"
            "                    if (replyMessageOwners.isEmpty()) {\n"
            "                        Timer.log(logLogger, \"loadReplyMessagesForMessages: empty replyMessageOwners\");\n"
            "                        colgramDispatchCallbackOnce.run();\n"
            "                        return;\n"
            "                    }\n\n"
            "                    Timer.Task t5 = Timer.start(logLogger, \"loadReplyMessagesForMessages: getting reply messages\");\n\n"
            "                    ArrayList<TLRPC.Message> result = new ArrayList<>();\n"
            "                    ArrayList<TLRPC.User> users = new ArrayList<>();\n"
            "                    ArrayList<TLRPC.Chat> chats = new ArrayList<>();\n"
            "                    ArrayList<Long> usersToLoad = new ArrayList<>();\n"
            "                    ArrayList<Long> chatsToLoad = new ArrayList<>();\n\n"
            "                    for (int b = 0, N2 = replyMessageOwners.size(); b < N2; b++) {\n"
            "                        long did = replyMessageOwners.keyAt(b);\n"
            "                        SparseArray<ArrayList<MessageObject>> owners = replyMessageOwners.valueAt(b);\n"
            "                        ArrayList<Integer> ids = dialogReplyMessagesIds.get(-did);\n"
            "                        if (ids == null) {\n"
            "                            continue;\n"
            "                        }\n"
            "                        for (int i = 0; i < 2; i++) {\n"
            "                            if (i == 1 && !scheduled) {\n"
            "                                continue;\n"
            "                            }\n"
            "                            boolean findInScheduled = i == 1;\n"
            "                            SQLiteCursor cursor;\n"
            "                            if (findInScheduled) {\n"
            "                                cursor = getMessagesStorage().getDatabase().queryFinalized(String.format(Locale.US, \"SELECT data, mid, date, uid FROM scheduled_messages_v2 WHERE mid IN(%s) AND uid = %d\", TextUtils.join(\",\", ids), dialogId));\n"
            "                            } else {\n"
            "                                cursor = getMessagesStorage().getDatabase().queryFinalized(String.format(Locale.US, \"SELECT data, mid, date, uid FROM messages_v2 WHERE mid IN(%s) AND uid = %d\", TextUtils.join(\",\", ids), dialogId));\n"
            "                            }\n"
            "                            while (cursor.next()) {\n"
            "                                NativeByteBuffer data = cursor.byteBufferValue(0);\n"
            "                                if (data != null) {\n"
            "                                    TLRPC.Message message = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);\n"
            "                                    message.readAttachPath(data, getUserConfig().clientUserId);\n"
            "                                    data.reuse();\n"
            "                                    message.id = cursor.intValue(1);\n"
            "                                    message.date = cursor.intValue(2);\n"
            "                                    message.dialog_id = dialogId;\n"
            "                                    MessagesStorage.addUsersAndChatsFromMessage(message, usersToLoad, chatsToLoad, null);\n"
            "                                    result.add(message);\n\n"
            "                                    long channelId = message.peer_id != null ? message.peer_id.channel_id : 0;\n"
            "                                    ArrayList<Integer> mids = dialogReplyMessagesIds.get(channelId);\n"
            "                                    if (mids != null) {\n"
            "                                        mids.remove((Integer) message.id);\n"
            "                                        if (mids.isEmpty()) {\n"
            "                                            dialogReplyMessagesIds.remove(channelId);\n"
            "                                        }\n"
            "                                    }\n"
            "                                }\n"
            "                            }\n"
            "                            cursor.dispose();\n"
            "                        }\n\n"
            "                        ArrayList<Integer> ephemeralIds = new ArrayList<>();\n"
            "                        for (int msgId: ids) {\n"
            "                            if (MessageObject.isEphemeralMessageId(msgId)) {\n"
            "                                ephemeralIds.add(MessageObject.ephemeralMessageIdUnpack(msgId));\n"
            "                            }\n"
            "                        }\n"
            "                        if (!ephemeralIds.isEmpty()) {\n"
            "                            ArrayList<TL_ephemeral.EphemeralMessage> ephemeralMessages = getMessagesStorage().getEphemeralMessagesInternal(dialogId, ephemeralIds);\n"
            "                            if (ephemeralMessages != null) {\n"
            "                                for (TL_ephemeral.EphemeralMessage ephemeralMessage : ephemeralMessages) {\n"
            "                                    TLRPC.Message convetedEphemeralMessage = EphemeralMessagesHelper.convertEphemeralToFakeDefault(ephemeralMessage);\n"
            "                                    MessagesStorage.addUsersAndChatsFromMessage(convetedEphemeralMessage, usersToLoad, chatsToLoad, null);\n"
            "                                    result.add(convetedEphemeralMessage);\n"
            "                                }\n"
            "                            }\n"
            "                        }\n"
            "                    }\n\n"
            "                    if (!usersToLoad.isEmpty()) {\n"
            "                        getMessagesStorage().getUsersInternal(usersToLoad, users);\n"
            "                    }\n"
            "                    if (!chatsToLoad.isEmpty()) {\n"
            "                        getMessagesStorage().getChatsInternal(TextUtils.join(\",\", chatsToLoad), chats);\n"
            "                    }\n"
            "                    broadcastReplyMessages(result, replyMessageOwners, users, chats, dialogId, true);\n"
            "                    colgramDispatchCallbackOnce.run();\n\n"
            "                    if (!dialogReplyMessagesIds.isEmpty()) {\n"
            "                        Timer.done(t5);\n"
            "                        for (int a = 0, N = dialogReplyMessagesIds.size(); a < N; a++) {\n"
            "                            long channelId = dialogReplyMessagesIds.keyAt(a);\n"
            "                            if (scheduled) {\n"
            "                                Timer.Task t6 = Timer.start(logLogger, \"loadReplyMessagesForMessages: load scheduled\");\n"
            "                                TLRPC.TL_messages_getScheduledMessages req = new TLRPC.TL_messages_getScheduledMessages();\n"
            "                                req.peer = getMessagesController().getInputPeer(dialogId);\n"
            "                                req.id = dialogReplyMessagesIds.valueAt(a);\n"
            "                                int reqId = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "                                    Timer.done(t6);\n"
            "                                    if (error == null) {\n"
            "                                        TLRPC.messages_Messages messagesRes = (TLRPC.messages_Messages) response;\n"
            "                                        for (int i = 0; i < messagesRes.messages.size(); i++) {\n"
            "                                            TLRPC.Message message = messagesRes.messages.get(i);\n"
            "                                            if (message instanceof TLRPC.TL_messageEmpty) {\n"
            "                                                messagesRes.messages.remove(i);\n"
            "                                                i--;\n"
            "                                            }\n"
            "                                        }\n"
            "                                        if (messagesRes.messages.size() < req.id.size()) {\n"
            "                                            TLObject req2;\n"
            "                                            if (channelId != 0) {\n"
            "                                                TLRPC.TL_channels_getMessages reqInner = new TLRPC.TL_channels_getMessages();\n"
            "                                                reqInner.channel = getMessagesController().getInputChannel(channelId);\n"
            "                                                reqInner.id = req.id;\n"
            "                                                req2 = reqInner;\n"
            "                                            } else {\n"
            "                                                TLRPC.TL_messages_getMessages reqInner = new TLRPC.TL_messages_getMessages();\n"
            "                                                reqInner.id = req.id;\n"
            "                                                req2 = reqInner;\n"
            "                                            }\n"
            "                                            getConnectionsManager().sendRequest(req2, (response2, error2) -> {\n"
            "                                                if (error == null) {\n"
            "                                                    TLRPC.messages_Messages messagesRes2 = (TLRPC.messages_Messages) response2;\n"
            "                                                    messagesRes.messages.addAll(messagesRes2.messages);\n"
            "                                                    messagesRes.users.addAll(messagesRes2.users);\n"
            "                                                    messagesRes.chats.addAll(messagesRes2.chats);\n"
            "                                                    for (int i = 0; i < messagesRes.messages.size(); i++) {\n"
            "                                                        TLRPC.Message message = messagesRes.messages.get(i);\n"
            "                                                        if (message.dialog_id == 0) {\n"
            "                                                            message.dialog_id = dialogId;\n"
            "                                                        }\n"
            "                                                    }\n"
            "                                                    MessageObject.fixMessagePeer(messagesRes.messages, channelId);\n"
            "                                                    ImageLoader.saveMessagesThumbs(messagesRes.messages);\n"
            "                                                    broadcastReplyMessages(messagesRes.messages, replyMessageOwners, messagesRes.users, messagesRes.chats, dialogId, false);\n"
            "                                                    getMessagesStorage().putUsersAndChats(messagesRes.users, messagesRes.chats, true, true);\n"
            "                                                    saveReplyMessages(replyMessageOwners, messagesRes.messages, scheduled);\n"
            "                                                }\n"
            "                                            });\n"
            "                                        } else {\n"
            "                                            for (int i = 0; i < messagesRes.messages.size(); i++) {\n"
            "                                                TLRPC.Message message = messagesRes.messages.get(i);\n"
            "                                                if (message.dialog_id == 0) {\n"
            "                                                    message.dialog_id = dialogId;\n"
            "                                                }\n"
            "                                            }\n"
            "                                            MessageObject.fixMessagePeer(messagesRes.messages, channelId);\n"
            "                                            ImageLoader.saveMessagesThumbs(messagesRes.messages);\n"
            "                                            broadcastReplyMessages(messagesRes.messages, replyMessageOwners, messagesRes.users, messagesRes.chats, dialogId, false);\n"
            "                                            getMessagesStorage().putUsersAndChats(messagesRes.users, messagesRes.chats, true, true);\n"
            "                                            saveReplyMessages(replyMessageOwners, messagesRes.messages, scheduled);\n"
            "                                        }\n"
            "                                    } else {\n"
            "                                        Timer.log(logLogger, \"getScheduledMessages error: \" + error.code + \" \" + error.text);\n"
            "                                    }\n"
            "                                    if (requestsCount.decrementAndGet() == 0) {\n"
            "                                        colgramDispatchCallbackOnce.run();\n"
            "                                    }\n"
            "                                });\n"
            "                                if (classGuid != 0) {\n"
            "                                    getConnectionsManager().bindRequestToGuid(reqId, classGuid);\n"
            "                                }\n"
            "                            } else if (channelId != 0) {\n"
            "                                Timer.Task t6 = Timer.start(logLogger, \"loadReplyMessagesForMessages: load channel messages\");\n"
            "                                TLRPC.TL_channels_getMessages req = new TLRPC.TL_channels_getMessages();\n"
            "                                req.channel = getMessagesController().getInputChannel(channelId);\n"
            "                                req.id = dialogReplyMessagesIds.valueAt(a);\n"
            "                                int reqId = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "                                    Timer.done(t6);\n"
            "                                    if (error == null) {\n"
            "                                        TLRPC.messages_Messages messagesRes = (TLRPC.messages_Messages) response;\n"
            "                                        for (int i = 0; i < messagesRes.messages.size(); i++) {\n"
            "                                            TLRPC.Message message = messagesRes.messages.get(i);\n"
            "                                            if (message.dialog_id == 0) {\n"
            "                                                message.dialog_id = dialogId;\n"
            "                                            }\n"
            "                                        }\n"
            "                                        MessageObject.fixMessagePeer(messagesRes.messages, channelId);\n"
            "                                        ImageLoader.saveMessagesThumbs(messagesRes.messages);\n"
            "                                        broadcastReplyMessages(messagesRes.messages, replyMessageOwners, messagesRes.users, messagesRes.chats, dialogId, false);\n"
            "                                        getMessagesStorage().putUsersAndChats(messagesRes.users, messagesRes.chats, true, true);\n"
            "                                        saveReplyMessages(replyMessageOwners, messagesRes.messages, scheduled);\n"
            "                                    } else {\n"
            "                                        Timer.log(logLogger, \"channels.getMessages error: \" + error.code + \" \" + error.text);\n"
            "                                    }\n"
            "                                    if (requestsCount.decrementAndGet() == 0) {\n"
            "                                        colgramDispatchCallbackOnce.run();\n"
            "                                    }\n"
            "                                });\n"
            "                                if (classGuid != 0) {\n"
            "                                    getConnectionsManager().bindRequestToGuid(reqId, classGuid);\n"
            "                                }\n"
            "                            } else {\n"
            "                                Timer.Task t6 = Timer.start(logLogger, \"loadReplyMessagesForMessages: load messages\");\n"
            "                                TLRPC.TL_messages_getMessages req = new TLRPC.TL_messages_getMessages();\n"
            "                                req.id = dialogReplyMessagesIds.valueAt(a);\n"
            "                                int reqId = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "                                    Timer.done(t6);\n"
            "                                    if (error == null) {\n"
            "                                        TLRPC.messages_Messages messagesRes = (TLRPC.messages_Messages) response;\n"
            "                                        for (int i = 0; i < messagesRes.messages.size(); i++) {\n"
            "                                            TLRPC.Message message = messagesRes.messages.get(i);\n"
            "                                            if (message.dialog_id == 0) {\n"
            "                                                message.dialog_id = dialogId;\n"
            "                                            }\n"
            "                                        }\n"
            "                                        ImageLoader.saveMessagesThumbs(messagesRes.messages);\n"
            "                                        broadcastReplyMessages(messagesRes.messages, replyMessageOwners, messagesRes.users, messagesRes.chats, dialogId, false);\n"
            "                                        getMessagesStorage().putUsersAndChats(messagesRes.users, messagesRes.chats, true, true);\n"
            "                                        saveReplyMessages(replyMessageOwners, messagesRes.messages, scheduled);\n"
            "                                    } else {\n"
            "                                        Timer.log(logLogger, \"messages.getMessages error: \" + error.code + \" \" + error.text);\n"
            "                                    }\n"
            "                                    if (requestsCount.decrementAndGet() == 0) {\n"
            "                                        colgramDispatchCallbackOnce.run();\n"
            "                                    }\n"
            "                                });\n"
            "                                if (classGuid != 0) {\n"
            "                                    getConnectionsManager().bindRequestToGuid(reqId, classGuid);\n"
            "                                }\n"
            "                            }\n"
            "                        }\n"
            "                    } else {\n"
            "                        Timer.done(t5);\n"
            "                        if (requestsCount.decrementAndGet() == 0) {\n"
            "                            colgramDispatchCallbackOnce.run();\n"
            "                        }\n"
            "                    }\n"
            "                } catch (Exception e) {\n"
            "                    colgramDispatchCallbackOnce.run();\n"
            "                    FileLog.e(e);\n"
            "                }"
        ),
        "MediaDataController emit messagesDidLoad right after SQLite reply lookup without blocking on uncached network replies/stories (CG44)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg44-nonblocking-replies",
    )


def _patch_cg46_connections_manager(repo_path: str, eol_patch_fn=None) -> bool:
    """CG46: Instant internal push wakeup + Main-DC health callback wiring on ConnectionsManager."""
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "tgnet", "ConnectionsManager.java"
    )
    if not os.path.exists(path):
        return False
    changed = False
    changed |= _patch_eol_variants(
        path,
        [
            (
                "    private static final java.util.concurrent.atomic.AtomicBoolean colgramMainDcHealthHooked = new java.util.concurrent.atomic.AtomicBoolean(false);\n\n"
                "    private static void colgramEnsureMainDcHealthCallback() {\n"
                "        // colgram-cg46-main-dc-health-callback\n"
                "        if (!colgramMainDcHealthHooked.compareAndSet(false, true)) {\n"
                "            return;\n"
                "        }\n"
                "        try {\n"
                "            org.colgram.core.ColgramDpiBypass.setMainDcHealthCallback(() -> {\n"
                "                if (ColgramGuestProxyService.inProbeProcess()) {\n"
                "                    return;\n"
                "                }\n"
                "                for (int acc = 0; acc < org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT; acc++) {\n"
                "                    final org.telegram.messenger.UserConfig uc = org.telegram.messenger.UserConfig.getInstance(acc);\n"
                "                    if (uc == null || !uc.isClientActivated()) {\n"
                "                        continue;\n"
                "                    }\n"
                "                    final int targetAcc = acc;\n"
                "                    final ConnectionsManager cm = getInstance(targetAcc);\n"
                "                    cm.resumeNetworkMaybe();\n"
                "                    if (cm.getConnectionState() != ConnectionStateConnected) {\n"
                "                        cm.checkConnection();\n"
                "                    }\n"
                "                    final TLRPC.User me = uc.getCurrentUser();\n"
                "                    final TLObject keepaliveProbe = (me != null && me.bot)\n"
                "                            ? new TLRPC.TL_help_getNearestDc()\n"
                "                            : new TLRPC.TL_updates_getState();\n"
                "                    cm.sendRequest(\n"
                "                            keepaliveProbe,\n"
                "                            (response, error) -> {\n"
                "                                if (error != null && \"CONNECTION_TIMEOUT\".equals(error.text)) {\n"
                "                                    cm.checkConnection();\n"
                "                                }\n"
                "                            },\n"
                "                            null,\n"
                "                            null,\n"
                "                            RequestFlagFailOnServerErrors | RequestFlagDoNotWaitFloodWait,\n"
                "                            DEFAULT_DATACENTER_ID,\n"
                "                            ConnectionTypeGeneric,\n"
                "                            true);\n"
                "                    org.telegram.messenger.Utilities.stageQueue.postRunnable(() -> {\n"
                "                        if (org.telegram.messenger.UserConfig.getInstance(targetAcc).isClientActivated()) {\n"
                "                            org.telegram.messenger.MessagesController mc = org.telegram.messenger.MessagesController.getInstance(targetAcc);\n"
                "                            mc.getDifference();\n"
                "                            mc.colgramKickActiveShortPollChannels();\n"
                "                        }\n"
                "                    });\n"
                "                }\n"
                "            });\n"
                "        } catch (Throwable ignored) {\n"
                "            colgramMainDcHealthHooked.set(false);\n"
                "        }\n"
                "    }\n\n"
                "    public static void onInternalPushReceived(final int currentAccount) {\n"
                "        if (ColgramGuestProxyService.inProbeProcess()) return;\n"
                "        // colgram-cg46-instant-internal-push-wakeup\n"
                "        KeepAliveJob.startJob();\n"
                "        if (org.telegram.messenger.UserConfig.getInstance(currentAccount).isClientActivated()) {\n"
                "            final ConnectionsManager cm = getInstance(currentAccount);\n"
                "            cm.resumeNetworkMaybe();\n"
                "            cm.checkConnection();\n"
                "            org.telegram.messenger.Utilities.stageQueue.postRunnable(() -> {\n"
                "                if (org.telegram.messenger.UserConfig.getInstance(currentAccount).isClientActivated()) {\n"
                "                    org.telegram.messenger.MessagesController mc = org.telegram.messenger.MessagesController.getInstance(currentAccount);\n"
                "                    mc.getDifference();\n"
                "                    mc.colgramKickActiveShortPollChannels();\n"
                "                }\n"
                "            });\n"
                "        }\n"
                "    }"
            ),
            (
                "    public static void onInternalPushReceived(final int currentAccount) {\n"
                "        if (ColgramGuestProxyService.inProbeProcess()) return;\n"
                "        KeepAliveJob.startJob();\n"
                "    }"
            ),
        ],
        (
            "    private static final java.util.concurrent.atomic.AtomicBoolean colgramMainDcHealthHooked = new java.util.concurrent.atomic.AtomicBoolean(false);\n"
            "    private static final java.util.concurrent.atomic.AtomicLongArray colgramLastInternalPushMs = new java.util.concurrent.atomic.AtomicLongArray(org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT);\n"
            "    private static final java.util.concurrent.atomic.AtomicLongArray colgramLastIdlePingMs = new java.util.concurrent.atomic.AtomicLongArray(org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT);\n\n"
            "    private static void colgramEnsureMainDcHealthCallback() {\n"
            "        // colgram-cg46-main-dc-health-callback\n"
            "        // colgram-cg46-scoped-push-health-v2\n"
            "        if (!colgramMainDcHealthHooked.compareAndSet(false, true)) {\n"
            "            return;\n"
            "        }\n"
            "        try {\n"
            "            org.colgram.core.ColgramDpiBypass.setMainDcHealthCallback(() -> {\n"
            "                if (ColgramGuestProxyService.inProbeProcess()) {\n"
            "                    return;\n"
            "                }\n"
            "                boolean colgramFoundStalled = false;\n"
            "                for (int acc = 0; acc < org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT; acc++) {\n"
            "                    final org.telegram.messenger.UserConfig uc = org.telegram.messenger.UserConfig.getInstance(acc);\n"
            "                    if (uc == null || !uc.isClientActivated()) {\n"
            "                        continue;\n"
            "                    }\n"
            "                    final ConnectionsManager cm = getInstance(acc);\n"
            "                    if (cm.getConnectionState() != ConnectionStateConnected) {\n"
            "                        colgramFoundStalled = true;\n"
            "                        colgramProbeSingleAccountHealth(acc, uc, cm, false);\n"
            "                    }\n"
            "                }\n"
            "                if (!colgramFoundStalled) {\n"
            "                    // colgram-cg50-multi-idle-keepalive\n"
            "                    for (int acc = 0; acc < org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT; acc++) {\n"
            "                        final org.telegram.messenger.UserConfig uc = org.telegram.messenger.UserConfig.getInstance(acc);\n"
            "                        if (uc == null || !uc.isClientActivated()) {\n"
            "                            continue;\n"
            "                        }\n"
            "                        final ConnectionsManager cm = getInstance(acc);\n"
            "                        if (cm.getConnectionState() == ConnectionStateConnected) {\n"
            "                            colgramProbeSingleAccountHealth(acc, uc, cm, true);\n"
            "                        }\n"
            "                    }\n"
            "                }\n"
            "            });\n"
            "        } catch (Throwable ignored) {\n"
            "            colgramMainDcHealthHooked.set(false);\n"
            "        }\n"
            "    }\n\n"
            "    private static void colgramProbeSingleAccountHealth(final int targetAcc, final org.telegram.messenger.UserConfig uc, final ConnectionsManager cm, final boolean idleKeepalive) {\n"
            "        // colgram-cg47-idle-keepalive-no-getdiff\n"
            "        // colgram-cg50-idle-keepalive-ping\n"
            "        if (idleKeepalive && cm.getConnectionState() == ConnectionStateConnected) {\n"
            "            if (targetAcc >= 0 && targetAcc < colgramLastIdlePingMs.length()) {\n"
            "                long colgramNowMs = android.os.SystemClock.elapsedRealtime();\n"
            "                long colgramPrevMs = colgramLastIdlePingMs.get(targetAcc);\n"
            "                if (colgramPrevMs <= 0L || colgramNowMs < colgramPrevMs || (colgramNowMs - colgramPrevMs) >= 30_000L) {\n"
            "                    if (colgramLastIdlePingMs.compareAndSet(targetAcc, colgramPrevMs, colgramNowMs)) {\n"
            "                        // Triggers native TL_ping_delay_disconnect on ConnectionTypeGeneric\n"
            "                        // (colgram-cg43-wake-ping-main-dc) without getDifference() spam or\n"
            "                        // leaking a Java TL_ping in runningRequests (TL_pong is consumed natively).\n"
            "                        cm.lastPauseTime = 0;\n"
            "                        native_resumeNetwork(targetAcc, false);\n"
            "                    }\n"
            "                }\n"
            "            }\n"
            "            return;\n"
            "        }\n"
            "        cm.resumeNetworkMaybe();\n"
            "        if (cm.getConnectionState() != ConnectionStateConnected) {\n"
            "            cm.checkConnection();\n"
            "        }\n"
            "        final TLRPC.User me = uc.getCurrentUser();\n"
            "        final TLObject keepaliveProbe = (me != null && me.bot)\n"
            "                ? new TLRPC.TL_help_getNearestDc()\n"
            "                : new TLRPC.TL_updates_getState();\n"
            "        cm.sendRequest(\n"
            "                keepaliveProbe,\n"
            "                (response, error) -> {\n"
            "                    if (error != null && \"CONNECTION_TIMEOUT\".equals(error.text)) {\n"
            "                        cm.checkConnection();\n"
            "                    }\n"
            "                },\n"
            "                null,\n"
            "                null,\n"
            "                RequestFlagFailOnServerErrors | RequestFlagDoNotWaitFloodWait,\n"
            "                DEFAULT_DATACENTER_ID,\n"
            "                ConnectionTypeGeneric,\n"
            "                true);\n"
            "        org.telegram.messenger.Utilities.stageQueue.postRunnable(() -> {\n"
            "            if (org.telegram.messenger.UserConfig.getInstance(targetAcc).isClientActivated()) {\n"
            "                org.telegram.messenger.MessagesController mc = org.telegram.messenger.MessagesController.getInstance(targetAcc);\n"
            "                mc.getDifference();\n"
            "                if (!idleKeepalive && !ApplicationLoader.mainInterfacePaused) {\n"
            "                    mc.colgramKickActiveShortPollChannels();\n"
            "                }\n"
            "            }\n"
            "        });\n"
            "    }\n\n"
            "    public static void onInternalPushReceived(final int currentAccount) {\n"
            "        if (ColgramGuestProxyService.inProbeProcess()) return;\n"
            "        // colgram-cg46-instant-internal-push-wakeup\n"
            "        KeepAliveJob.startJob();\n"
            "        if (currentAccount >= 0 && currentAccount < org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT\n"
            "                && org.telegram.messenger.UserConfig.getInstance(currentAccount).isClientActivated()) {\n"
            "            final ConnectionsManager cm = getInstance(currentAccount);\n"
            "            boolean colgramHealthy = cm.getConnectionState() == ConnectionStateConnected\n"
            "                    && org.colgram.core.ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(6_000L);\n"
            "            long colgramNowMs = android.os.SystemClock.elapsedRealtime();\n"
            "            long colgramPrevMs = colgramLastInternalPushMs.get(currentAccount);\n"
            "            boolean colgramCooldownOk = colgramPrevMs <= 0L || colgramNowMs < colgramPrevMs || (colgramNowMs - colgramPrevMs) >= 5_000L;\n"
            "            if (!colgramHealthy) {\n"
            "                cm.resumeNetworkMaybe();\n"
            "                cm.checkConnection();\n"
            "            }\n"
            "            if (!colgramHealthy || colgramCooldownOk) {\n"
            "                colgramLastInternalPushMs.set(currentAccount, colgramNowMs);\n"
            "                org.telegram.messenger.Utilities.stageQueue.postRunnable(() -> {\n"
            "                    if (org.telegram.messenger.UserConfig.getInstance(currentAccount).isClientActivated()) {\n"
            "                        org.telegram.messenger.MessagesController mc = org.telegram.messenger.MessagesController.getInstance(currentAccount);\n"
            "                        mc.getDifference();\n"
            "                        if (!ApplicationLoader.mainInterfacePaused) {\n"
            "                            mc.colgramKickActiveShortPollChannels();\n"
            "                        }\n"
            "                    }\n"
            "                });\n"
            "            }\n"
            "        }\n"
            "    }"
        ),
        "ConnectionsManager scoped Main-DC health callback + guarded internal push wakeup (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-scoped-push-health-v2",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "            long colgramNowMs = android.os.SystemClock.elapsedRealtime();\n"
                "            long colgramPrevMs = colgramLastInternalPushMs.get(currentAccount);\n"
                "            boolean colgramCooldownOk = colgramPrevMs <= 0L || colgramNowMs < colgramPrevMs || (colgramNowMs - colgramPrevMs) >= 5_000L;\n"
                "            if (!colgramHealthy) {\n"
                "                cm.resumeNetworkMaybe();\n"
                "                cm.checkConnection();\n"
                "            }\n"
                "            if (!colgramHealthy || colgramCooldownOk) {\n"
                "                colgramLastInternalPushMs.set(currentAccount, colgramNowMs);\n"
                "                org.telegram.messenger.Utilities.stageQueue.postRunnable(() -> {\n"
                "                    if (org.telegram.messenger.UserConfig.getInstance(currentAccount).isClientActivated()) {\n"
                "                        org.telegram.messenger.MessagesController mc = org.telegram.messenger.MessagesController.getInstance(currentAccount);\n"
                "                        mc.getDifference();\n"
                "                        if (!ApplicationLoader.mainInterfacePaused) {\n"
                "                            mc.colgramKickActiveShortPollChannels();\n"
                "                        }\n"
                "                    }\n"
                "                });\n"
                "            }"
            ),
        ],
        (
            "            long colgramNowMs = android.os.SystemClock.elapsedRealtime();\n"
            "            long colgramPrevMs = colgramLastInternalPushMs.get(currentAccount);\n"
            "            // colgram-cg47-push-wake-1s\n"
            "            boolean colgramFirstAfterIdle = colgramPrevMs <= 0L || colgramNowMs < colgramPrevMs || (colgramNowMs - colgramPrevMs) >= 5_000L;\n"
            "            boolean colgramCooldownOk = colgramPrevMs <= 0L || colgramNowMs < colgramPrevMs || (colgramNowMs - colgramPrevMs) >= 1_000L;\n"
            "            if (!colgramHealthy) {\n"
            "                cm.resumeNetworkMaybe();\n"
            "                cm.checkConnection();\n"
            "            } else if (colgramFirstAfterIdle) {\n"
            "                cm.resumeNetworkMaybe();\n"
            "            }\n"
            "            if (!colgramHealthy || colgramCooldownOk) {\n"
            "                colgramLastInternalPushMs.set(currentAccount, colgramNowMs);\n"
            "                org.telegram.messenger.Utilities.stageQueue.postRunnable(() -> {\n"
            "                    if (org.telegram.messenger.UserConfig.getInstance(currentAccount).isClientActivated()) {\n"
            "                        org.telegram.messenger.MessagesController mc = org.telegram.messenger.MessagesController.getInstance(currentAccount);\n"
            "                        mc.getDifference();\n"
            "                        if (!ApplicationLoader.mainInterfacePaused) {\n"
            "                            mc.colgramKickActiveShortPollChannels();\n"
            "                        }\n"
            "                    }\n"
            "                });\n"
            "            }"
        ),
        "ConnectionsManager instant first push wake (0ms), 1s back-to-back throttle (CG47+CG64; anti-delete downloads triggered on real DB writes)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg47-push-wake-1s",
    )
    # NOTE: On a fresh CI checkout, colgram-cg47-push-wake-1s emits the clean
    # onInternalPushReceived block without the old speculative 3x SQLite scan.
    # Only strip that scan when upgrading an already-patched tree that contains it.
    if os.path.isfile(path):
        with open(path, "r", encoding="utf-8", errors="replace") as _fh:
            _cm_txt = _fh.read()
        if "colgram-cg64-no-speculative-push-antidelete-scan" not in _cm_txt and (
            "isPreserveAntiDeleteMedia(ApplicationLoader.applicationContext)" in _cm_txt
        ):
            changed |= _patch_eol_variants(
                path,
                [
                    (
                        "                        if (!ApplicationLoader.mainInterfacePaused) {\n"
                        "                            mc.colgramKickActiveShortPollChannels();\n"
                        "                        } else if (org.colgram.core.ColgramConfig.isAntiDeleteEnabled()\n"
                        "                                && org.colgram.core.ColgramTrafficSaver.isPreserveAntiDeleteMedia(ApplicationLoader.applicationContext)) {\n"
                        "                            org.telegram.messenger.AndroidUtilities.runOnUIThread(() -> {\n"
                        "                                org.telegram.messenger.DownloadController.getInstance(currentAccount).colgramTriggerAntiDeleteDownloads(\n"
                        "                                        org.telegram.messenger.DownloadController.AUTODOWNLOAD_TYPE_PHOTO\n"
                        "                                                | org.telegram.messenger.DownloadController.AUTODOWNLOAD_TYPE_AUDIO\n"
                        "                                                | org.telegram.messenger.DownloadController.AUTODOWNLOAD_TYPE_VIDEO);\n"
                        "                            });\n"
                        "                        }"
                    ),
                    (
                        "                        if (!ApplicationLoader.mainInterfacePaused) {\n"
                        "                            mc.colgramKickActiveShortPollChannels();\n"
                        "                        } else if (org.colgram.core.ColgramConfig.isAntiDeleteEnabled()\n"
                        "                                && org.colgram.core.ColgramTrafficSaver.isPreserveAntiDeleteMedia(ApplicationLoader.applicationContext)) {\n"
                        "                            org.telegram.messenger.AndroidUtilities.runOnUIThread(() -> {\n"
                        "                                org.telegram.messenger.DownloadController.getInstance(currentAccount).newDownloadObjectsAvailable(\n"
                        "                                        org.telegram.messenger.DownloadController.AUTODOWNLOAD_TYPE_PHOTO\n"
                        "                                                | org.telegram.messenger.DownloadController.AUTODOWNLOAD_TYPE_AUDIO\n"
                        "                                                | org.telegram.messenger.DownloadController.AUTODOWNLOAD_TYPE_VIDEO);\n"
                        "                            });\n"
                        "                        }"
                    ),
                ],
                (
                    "                        // colgram-cg64-no-speculative-push-antidelete-scan\n"
                    "                        if (!ApplicationLoader.mainInterfacePaused) {\n"
                    "                            mc.colgramKickActiveShortPollChannels();\n"
                    "                        }"
                ),
                "ConnectionsManager.onInternalPushReceived remove speculative 3x SQLite anti-delete download scan (moved to MessagesStorage.putMessagesInternal) (CG64)",
                eol_patch_fn=eol_patch_fn,
                marker="// colgram-cg64-no-speculative-push-antidelete-scan",
            )
    changed |= _patch_eol_variants(
        path,
        [
            "    private static void colgramProbeSingleAccountHealth(final int targetAcc, final org.telegram.messenger.UserConfig uc, final ConnectionsManager cm, final boolean idleKeepalive) {\n"
            "        cm.resumeNetworkMaybe();",
        ],
        (
            "    private static void colgramProbeSingleAccountHealth(final int targetAcc, final org.telegram.messenger.UserConfig uc, final ConnectionsManager cm, final boolean idleKeepalive) {\n"
            "        // colgram-cg47-idle-keepalive-no-getdiff\n"
            "        if (idleKeepalive && cm.getConnectionState() == ConnectionStateConnected) {\n"
            "            return;\n"
            "        }\n"
            "        cm.resumeNetworkMaybe();"
        ),
        "ConnectionsManager skip idleKeepalive getDifference/resumeNetworkMaybe when already connected (CG47)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg47-idle-keepalive-no-getdiff",
    )
    changed |= _patch_eol_variants(
        path,
        [
            "    private static final java.util.concurrent.atomic.AtomicLongArray colgramLastInternalPushMs = new java.util.concurrent.atomic.AtomicLongArray(org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT);",
        ],
        (
            "    private static final java.util.concurrent.atomic.AtomicLongArray colgramLastInternalPushMs = new java.util.concurrent.atomic.AtomicLongArray(org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT);\n"
            "    private static final java.util.concurrent.atomic.AtomicLongArray colgramLastIdlePingMs = new java.util.concurrent.atomic.AtomicLongArray(org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT);"
        ),
        "ConnectionsManager add per-account idle keepalive ping rate-limit array (CG50)",
        eol_patch_fn=eol_patch_fn,
        marker="colgramLastIdlePingMs",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                boolean colgramFoundStalled = false;\n"
                "                int colgramFallbackAcc = -1;\n"
                "                int colgramSelectedAcc = org.telegram.messenger.UserConfig.selectedAccount;\n"
                "                for (int acc = 0; acc < org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT; acc++) {\n"
                "                    final org.telegram.messenger.UserConfig uc = org.telegram.messenger.UserConfig.getInstance(acc);\n"
                "                    if (uc == null || !uc.isClientActivated()) {\n"
                "                        continue;\n"
                "                    }\n"
                "                    if (colgramFallbackAcc < 0 || acc == colgramSelectedAcc) {\n"
                "                        colgramFallbackAcc = acc;\n"
                "                    }\n"
                "                    final ConnectionsManager cm = getInstance(acc);\n"
                "                    if (cm.getConnectionState() != ConnectionStateConnected) {\n"
                "                        colgramFoundStalled = true;\n"
                "                        colgramProbeSingleAccountHealth(acc, uc, cm, false);\n"
                "                    }\n"
                "                }\n"
                "                if (!colgramFoundStalled && colgramFallbackAcc >= 0) {\n"
                "                    final org.telegram.messenger.UserConfig uc = org.telegram.messenger.UserConfig.getInstance(colgramFallbackAcc);\n"
                "                    if (uc != null && uc.isClientActivated()) {\n"
                "                        colgramProbeSingleAccountHealth(colgramFallbackAcc, uc, getInstance(colgramFallbackAcc), true);\n"
                "                    }\n"
                "                }"
            ),
        ],
        (
            "                boolean colgramFoundStalled = false;\n"
            "                for (int acc = 0; acc < org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT; acc++) {\n"
            "                    final org.telegram.messenger.UserConfig uc = org.telegram.messenger.UserConfig.getInstance(acc);\n"
            "                    if (uc == null || !uc.isClientActivated()) {\n"
            "                        continue;\n"
            "                    }\n"
            "                    final ConnectionsManager cm = getInstance(acc);\n"
            "                    if (cm.getConnectionState() != ConnectionStateConnected) {\n"
            "                        colgramFoundStalled = true;\n"
            "                        colgramProbeSingleAccountHealth(acc, uc, cm, false);\n"
            "                    }\n"
            "                }\n"
            "                if (!colgramFoundStalled) {\n"
            "                    // colgram-cg50-multi-idle-keepalive\n"
            "                    for (int acc = 0; acc < org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT; acc++) {\n"
            "                        final org.telegram.messenger.UserConfig uc = org.telegram.messenger.UserConfig.getInstance(acc);\n"
            "                        if (uc == null || !uc.isClientActivated()) {\n"
            "                            continue;\n"
            "                        }\n"
            "                        final ConnectionsManager cm = getInstance(acc);\n"
            "                        if (cm.getConnectionState() == ConnectionStateConnected) {\n"
            "                            colgramProbeSingleAccountHealth(acc, uc, cm, true);\n"
            "                        }\n"
            "                    }\n"
            "                }"
        ),
        "ConnectionsManager send idle keepalive ping across all connected activated accounts (CG50)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg50-multi-idle-keepalive",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "        // colgram-cg47-idle-keepalive-no-getdiff\n"
                "        if (idleKeepalive && cm.getConnectionState() == ConnectionStateConnected) {\n"
                "            return;\n"
                "        }"
            ),
        ],
        (
            "        // colgram-cg47-idle-keepalive-no-getdiff\n"
            "        // colgram-cg50-idle-keepalive-ping\n"
            "        if (idleKeepalive && cm.getConnectionState() == ConnectionStateConnected) {\n"
            "            if (targetAcc >= 0 && targetAcc < colgramLastIdlePingMs.length()) {\n"
            "                long colgramNowMs = android.os.SystemClock.elapsedRealtime();\n"
            "                long colgramPrevMs = colgramLastIdlePingMs.get(targetAcc);\n"
            "                if (colgramPrevMs <= 0L || colgramNowMs < colgramPrevMs || (colgramNowMs - colgramPrevMs) >= 30_000L) {\n"
            "                    if (colgramLastIdlePingMs.compareAndSet(targetAcc, colgramPrevMs, colgramNowMs)) {\n"
            "                        // Triggers native TL_ping_delay_disconnect on ConnectionTypeGeneric\n"
            "                        // (colgram-cg43-wake-ping-main-dc) without getDifference() spam or\n"
            "                        // leaking a Java TL_ping in runningRequests (TL_pong is consumed natively).\n"
            "                        cm.lastPauseTime = 0;\n"
            "                        native_resumeNetwork(targetAcc, false);\n"
            "                    }\n"
            "                }\n"
            "            }\n"
            "            return;\n"
            "        }"
        ),
        "ConnectionsManager send rate-limited (>=30s) native MTProto keepalive ping when idleKeepalive && connected (CG50)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg50-idle-keepalive-ping",
    )
    changed |= _patch_eol_variants(
        path,
        [
            "        native_init(currentAccount, version, layer, apiId, deviceModel, systemVersion, appVersion, langCode, systemLangCode, configPath, logPath, regId, cFingerprint, installer, packageId, timezoneOffset, userId, userPremium, effectivePush, ApplicationLoader.isNetworkOnline(), ApplicationLoader.getCurrentNetworkType(), perfClass);",
        ],
        (
            "        native_init(currentAccount, version, layer, apiId, deviceModel, systemVersion, appVersion, langCode, systemLangCode, configPath, logPath, regId, cFingerprint, installer, packageId, timezoneOffset, userId, userPremium, effectivePush, ApplicationLoader.isNetworkOnline(), ApplicationLoader.getCurrentNetworkType(), perfClass);\n"
            "        colgramEnsureMainDcHealthCallback();"
        ),
        "ConnectionsManager wire Main-DC health callback during init() (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="        colgramEnsureMainDcHealthCallback();",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "            // colgram-cg43-broadcast-keepalive\n"
                "            boolean colgramKeepGenericAlive = org.colgram.core.ColgramOptimizer.shouldKeepBackgroundNetwork(\n"
                "                    colgramPauseCtx, colgramHasBots, colgramBroadcastActive)\n"
                "                    && (colgramBroadcastActive || (!byScreenState && ApplicationLoader.isScreenOn));"
            ),
            (
                "            // colgram-cg46-screenon-alwaysbg-keepalive\n"
                "            boolean colgramScreenOnAlwaysBg = ApplicationLoader.isScreenOn\n"
                "                    && org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()\n"
                "                    && !org.colgram.core.ColgramPowerGuard.shouldThrottle(colgramPauseCtx);\n"
                "            boolean colgramKeepGenericAlive = colgramScreenOnAlwaysBg\n"
                "                    || (org.colgram.core.ColgramOptimizer.shouldKeepBackgroundNetwork(\n"
                "                            colgramPauseCtx, colgramHasBots, colgramBroadcastActive)\n"
                "                        && (colgramBroadcastActive || (!byScreenState && ApplicationLoader.isScreenOn)));"
            ),
        ],
        (
            "            // colgram-cg47-pause-generic-in-bg (superseded by cg50)\n"
            "            // colgram-cg50-alwaysbg-keep-generic-alive\n"
            "            boolean colgramAlwaysBgKeep = org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()\n"
            "                    && (colgramPauseCtx == null\n"
            "                        || !org.colgram.core.ColgramOptimizer.shouldThrottleBackgroundNetwork(colgramPauseCtx));\n"
            "            boolean colgramKeepGenericAlive = org.colgram.core.ColgramOptimizer.shouldKeepBackgroundNetwork(\n"
            "                            colgramPauseCtx, colgramHasBots, colgramBroadcastActive)\n"
            "                    || colgramAlwaysBgKeep\n"
            "                    || (!byScreenState && ApplicationLoader.isScreenOn\n"
            "                        && (colgramPauseCtx == null\n"
            "                            || !org.colgram.core.ColgramOptimizer.shouldThrottleBackgroundNetwork(colgramPauseCtx)));"
        ),
        "ConnectionsManager setAppPaused honor always-background and screen-on transient pauses (CG50)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg47-pause-generic-in-bg",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "            // colgram-cg47-pause-generic-in-bg (superseded by cg50)\n"
                "            // colgram-cg50-alwaysbg-keep-generic-alive\n"
                "            boolean colgramAlwaysBgKeep = org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()\n"
                "                    && (colgramPauseCtx == null\n"
                "                        || !org.colgram.core.ColgramOptimizer.shouldThrottleBackgroundNetwork(colgramPauseCtx));\n"
                "            boolean colgramKeepGenericAlive = org.colgram.core.ColgramOptimizer.shouldKeepBackgroundNetwork(\n"
                "                            colgramPauseCtx, colgramHasBots, colgramBroadcastActive)\n"
                "                    || colgramAlwaysBgKeep\n"
                "                    || (!byScreenState && ApplicationLoader.isScreenOn\n"
                "                        && (colgramPauseCtx == null\n"
                "                            || !org.colgram.core.ColgramOptimizer.shouldThrottleBackgroundNetwork(colgramPauseCtx)));\n"
                "            if (!colgramKeepGenericAlive) {\n"
                "                if (lastPauseTime == 0) {\n"
                "                    lastPauseTime = System.currentTimeMillis();\n"
                "                }\n"
                "                native_pauseNetwork(currentAccount);\n"
                "            } else if (lastPauseTime != 0) {\n"
                "                lastPauseTime = 0;\n"
                "                native_resumeNetwork(currentAccount, false);\n"
                "            }\n"
                "        } else {\n"
                "            if (appPaused) {"
            ),
            (
                "            // colgram-cg47-pause-generic-in-bg\n"
                "            boolean colgramKeepGenericAlive = colgramBroadcastActive\n"
                "                    || (colgramHasBots\n"
                "                        && org.colgram.core.ColgramOptimizer.shouldKeepBackgroundNetwork(\n"
                "                                colgramPauseCtx, true, false));\n"
                "            if (!colgramKeepGenericAlive) {\n"
                "                if (lastPauseTime == 0) {\n"
                "                    lastPauseTime = System.currentTimeMillis();\n"
                "                }\n"
                "                native_pauseNetwork(currentAccount);\n"
                "            }\n"
                "        } else {\n"
                "            if (appPaused) {"
            ),
        ],
        (
            "            // colgram-cg47-pause-generic-in-bg (superseded by cg50)\n"
            "            // colgram-cg50-alwaysbg-keep-generic-alive\n"
            "            // colgram-cg64-push-armed-adaptive-pause\n"
            "            boolean colgramScreenOffPause = byScreenState && value || !ApplicationLoader.isScreenOn;\n"
            "            boolean colgramMustKeepGeneric = colgramBroadcastActive\n"
            "                    || (colgramHasBots\n"
            "                        && org.colgram.core.ColgramOptimizer.shouldKeepBackgroundNetwork(\n"
            "                                colgramPauseCtx, true, false));\n"
            "            boolean colgramKeepGenericAlive = colgramMustKeepGeneric\n"
            "                    || (!colgramScreenOffPause && !byScreenState && ApplicationLoader.isScreenOn\n"
            "                        && org.colgram.core.ColgramOptimizer.shouldKeepBackgroundNetwork(\n"
            "                                colgramPauseCtx, colgramHasBots, colgramBroadcastActive));\n"
            "            if (colgramScreenOffPause && !colgramMustKeepGeneric) {\n"
            "                org.telegram.messenger.AndroidUtilities.cancelRunOnUIThread(colgramGracePauseRunnable);\n"
            "                if (lastPauseTime == 0) {\n"
            "                    lastPauseTime = System.currentTimeMillis();\n"
            "                }\n"
            "                native_pauseNetwork(currentAccount);\n"
            "            } else if (!colgramKeepGenericAlive) {\n"
            "                org.telegram.messenger.AndroidUtilities.cancelRunOnUIThread(colgramGracePauseRunnable);\n"
            "                if (lastPauseTime == 0) {\n"
            "                    lastPauseTime = System.currentTimeMillis();\n"
            "                }\n"
            "                native_pauseNetwork(currentAccount);\n"
            "            } else if (!colgramMustKeepGeneric) {\n"
            "                org.telegram.messenger.AndroidUtilities.cancelRunOnUIThread(colgramGracePauseRunnable);\n"
            "                org.telegram.messenger.AndroidUtilities.runOnUIThread(colgramGracePauseRunnable, 50_000L);\n"
            "            } else if (lastPauseTime != 0) {\n"
            "                org.telegram.messenger.AndroidUtilities.cancelRunOnUIThread(colgramGracePauseRunnable);\n"
            "                lastPauseTime = 0;\n"
            "                native_resumeNetwork(currentAccount, false);\n"
            "            }\n"
            "        } else {\n"
            "            org.telegram.messenger.AndroidUtilities.cancelRunOnUIThread(colgramGracePauseRunnable);\n"
            "            if (appPaused) {"
        ),
        "ConnectionsManager upgrade setAppPaused to CG64 Push-Armed Adaptive Pause (screen-off immediate Push-only pause, screen-ON 50s grace)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg64-push-armed-adaptive-pause",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "            if (colgramAlwaysBgWake) {\n"
                "                if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
                "                    try {\n"
                "                        colgramEnsurePushConnectionEnabled(true);\n"
                "                    } catch (Throwable ignored) {}\n"
                "                }\n"
                "                native_resumeNetwork(currentAccount, false);\n"
                "                checkConnection();\n"
                "            } else if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {"
            ),
        ],
        (
            "            if (colgramAlwaysBgWake) {\n"
            "                if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
            "                    try {\n"
            "                        colgramEnsurePushConnectionEnabled(true);\n"
            "                    } catch (Throwable ignored) {}\n"
            "                }\n"
            "                // colgram-cg64-screenon-partial-wake\n"
            "                boolean colgramWakePartial = !colgramBroadcastWake && !colgramWakeHasBots;\n"
            "                native_resumeNetwork(currentAccount, colgramWakePartial);\n"
            "                checkConnection();\n"
            "            } else if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {"
        ),
        "ConnectionsManager setAppPaused screen-ON background wake uses partial=true when no bot/broadcast active (CG64)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg64-screenon-partial-wake",
    )
    changed |= _patch_eol_variants(
        path,
        [
            "    private int appResumeCount;",
        ],
        (
            "    private int appResumeCount;\n"
            "    // colgram-cg64-grace-pause-helper\n"
            "    private final Runnable colgramGracePauseRunnable = () -> {\n"
            "        if (appResumeCount != 0 || !appPaused) {\n"
            "            return;\n"
            "        }\n"
            "        android.content.Context colgramCtx = ApplicationLoader.applicationContext;\n"
            "        boolean colgramBroadcastActive = org.colgram.core.ColgramColemailerEngine.isBackgroundBroadcastActive();\n"
            "        boolean colgramHasBots = (getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot)\n"
            "                || (colgramCtx != null && !android.text.TextUtils.isEmpty(org.colgram.core.ColgramBotSync.getBotToken(colgramCtx, currentAccount)));\n"
            "        if (colgramBroadcastActive || (colgramHasBots && org.colgram.core.ColgramOptimizer.shouldKeepBackgroundNetwork(colgramCtx, true, false))) {\n"
            "            return;\n"
            "        }\n"
            "        if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
            "            try {\n"
            "                colgramEnsurePushConnectionEnabled(true);\n"
            "            } catch (Throwable ignored) {}\n"
            "        }\n"
            "        if (lastPauseTime == 0) {\n"
            "            lastPauseTime = System.currentTimeMillis();\n"
            "        }\n"
            "        native_pauseNetwork(currentAccount);\n"
            "    };\n"
            "\n"
            "    public boolean colgramPauseIfStillResumed() {\n"
            "        if (appResumeCount > 0) {\n"
            "            setAppPaused(true, false);\n"
            "            return true;\n"
            "        }\n"
            "        return false;\n"
            "    }"
        ),
        "ConnectionsManager add CG64 screen-ON 50s grace pause runnable and colgramPauseIfStillResumed helper",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg64-grace-pause-helper",
    )
    changed |= _patch_eol_variants(
        path,
        [
            "    public void resumeNetworkMaybe() {\n"
            "        native_resumeNetwork(currentAccount, true);\n"
            "    }",
            "    public void resumeNetworkMaybe() {\n"
            "        colgramEnsureMainDcHealthCallback();\n"
            "        native_resumeNetwork(currentAccount, true);\n"
            "    }",
            (
                "    private volatile long colgramLastFullResumeMs = 0L;\n\n"
                "    public void resumeNetworkMaybe() {\n"
                "        colgramEnsureMainDcHealthCallback();\n"
                "        // colgram-cg50-resume-full-when-alwaysbg\n"
                "        android.content.Context colgramCtx = ApplicationLoader.applicationContext;\n"
                "        boolean colgramAlwaysBg = org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()\n"
                "                && (colgramCtx == null\n"
                "                    || !org.colgram.core.ColgramOptimizer.shouldThrottleBackgroundNetwork(colgramCtx));\n"
                "        boolean colgramFullResume = false;\n"
                "        if (colgramAlwaysBg) {\n"
                "            long colgramNowMs = android.os.SystemClock.elapsedRealtime();\n"
                "            long colgramPrevMs = colgramLastFullResumeMs;\n"
                "            if (lastPauseTime != 0 || colgramPrevMs <= 0L || colgramNowMs < colgramPrevMs || (colgramNowMs - colgramPrevMs) >= 10_000L) {\n"
                "                colgramLastFullResumeMs = colgramNowMs;\n"
                "                lastPauseTime = 0;\n"
                "                colgramFullResume = true;\n"
                "            }\n"
                "        }\n"
                "        native_resumeNetwork(currentAccount, !colgramFullResume);\n"
                "    }"
            ),
        ],
        (
            "    private volatile long colgramLastFullResumeMs = 0L;\n\n"
            "    public void resumeNetworkMaybe() {\n"
            "        colgramEnsureMainDcHealthCallback();\n"
            "        // colgram-cg50-resume-full-when-alwaysbg\n"
            "        // colgram-cg64-partial-resume-in-bg\n"
            "        boolean colgramBroadcastActive = org.colgram.core.ColgramColemailerEngine.isBackgroundBroadcastActive();\n"
            "        if (ApplicationLoader.mainInterfacePaused && !colgramBroadcastActive) {\n"
            "            native_resumeNetwork(currentAccount, true);\n"
            "            return;\n"
            "        }\n"
            "        android.content.Context colgramCtx = ApplicationLoader.applicationContext;\n"
            "        boolean colgramAlwaysBg = org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()\n"
            "                && (colgramCtx == null\n"
            "                    || !org.colgram.core.ColgramOptimizer.shouldThrottleBackgroundNetwork(colgramCtx));\n"
            "        boolean colgramFullResume = false;\n"
            "        if (colgramAlwaysBg) {\n"
            "            long colgramNowMs = android.os.SystemClock.elapsedRealtime();\n"
            "            long colgramPrevMs = colgramLastFullResumeMs;\n"
            "            if (lastPauseTime != 0 || colgramPrevMs <= 0L || colgramNowMs < colgramPrevMs || (colgramNowMs - colgramPrevMs) >= 10_000L) {\n"
            "                colgramLastFullResumeMs = colgramNowMs;\n"
            "                lastPauseTime = 0;\n"
            "                colgramFullResume = true;\n"
            "            }\n"
            "        }\n"
            "        native_resumeNetwork(currentAccount, !colgramFullResume);\n"
            "    }"
        ),
        "ConnectionsManager resumeNetworkMaybe use partial=true when mainInterfacePaused && !colgramBroadcastActive (CG46+CG50+CG64)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg64-partial-resume-in-bg",
    )
    # Also ensure colgramProbeSingleAccountHealth idle keepalive does not permanently clear lastPauseTime when paused in background
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                        // Triggers native TL_ping_delay_disconnect on ConnectionTypeGeneric\n"
                "                        // (colgram-cg43-wake-ping-main-dc) without getDifference() spam or\n"
                "                        // leaking a Java TL_ping in runningRequests (TL_pong is consumed natively).\n"
                "                        cm.lastPauseTime = 0;\n"
                "                        native_resumeNetwork(targetAcc, false);"
            ),
        ],
        (
            "                        // Triggers native TL_ping_delay_disconnect on ConnectionTypeGeneric\n"
            "                        // (colgram-cg43-wake-ping-main-dc) without getDifference() spam or\n"
            "                        // leaking a Java TL_ping in runningRequests (TL_pong is consumed natively).\n"
            "                        // colgram-cg64-idle-keepalive-partial-bg\n"
            "                        boolean colgramPartialIdle = ApplicationLoader.mainInterfacePaused\n"
            "                                && !org.colgram.core.ColgramColemailerEngine.isBackgroundBroadcastActive();\n"
            "                        if (!colgramPartialIdle) {\n"
            "                            cm.lastPauseTime = 0;\n"
            "                        }\n"
            "                        native_resumeNetwork(targetAcc, colgramPartialIdle);"
        ),
        "ConnectionsManager keep idleKeepalive ping partial while mainInterfacePaused (CG64)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg64-idle-keepalive-partial-bg",
    )
    # CG64.4: Stop KeepAliveJob.startJob() storm on internal pushes when FGS or socket is already alive,
    # coalesce getDifference() >= 15s per account, and skip resumeNetworkMaybe() when already connected.
    changed |= _patch_eol_variants(
        path,
        [
            (
                "    public static void onInternalPushReceived(final int currentAccount) {\n"
                "        if (ColgramGuestProxyService.inProbeProcess()) return;\n"
                "        // colgram-cg46-instant-internal-push-wakeup\n"
                "        KeepAliveJob.startJob();\n"
                "        if (currentAccount >= 0 && currentAccount < org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT\n"
                "                && org.telegram.messenger.UserConfig.getInstance(currentAccount).isClientActivated()) {\n"
                "            final ConnectionsManager cm = getInstance(currentAccount);\n"
                "            boolean colgramHealthy = cm.getConnectionState() == ConnectionStateConnected\n"
                "                    && org.colgram.core.ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(6_000L);\n"
                "            long colgramNowMs = android.os.SystemClock.elapsedRealtime();\n"
                "            long colgramPrevMs = colgramLastInternalPushMs.get(currentAccount);\n"
                "            // colgram-cg47-push-wake-1s\n"
                "            boolean colgramFirstAfterIdle = colgramPrevMs <= 0L || colgramNowMs < colgramPrevMs || (colgramNowMs - colgramPrevMs) >= 5_000L;\n"
                "            boolean colgramCooldownOk = colgramPrevMs <= 0L || colgramNowMs < colgramPrevMs || (colgramNowMs - colgramPrevMs) >= 1_000L;\n"
                "            if (!colgramHealthy) {\n"
                "                cm.resumeNetworkMaybe();\n"
                "                cm.checkConnection();\n"
                "            } else if (colgramFirstAfterIdle) {\n"
                "                cm.resumeNetworkMaybe();\n"
                "            }\n"
                "            if (!colgramHealthy || colgramCooldownOk) {\n"
                "                colgramLastInternalPushMs.set(currentAccount, colgramNowMs);\n"
                "                org.telegram.messenger.Utilities.stageQueue.postRunnable(() -> {\n"
                "                    if (org.telegram.messenger.UserConfig.getInstance(currentAccount).isClientActivated()) {\n"
                "                        org.telegram.messenger.MessagesController mc = org.telegram.messenger.MessagesController.getInstance(currentAccount);\n"
                "                        mc.getDifference();\n"
                "                        // colgram-cg64-no-speculative-push-antidelete-scan\n"
                "                        if (!ApplicationLoader.mainInterfacePaused) {\n"
                "                            mc.colgramKickActiveShortPollChannels();\n"
                "                        }\n"
                "                    }\n"
                "                });\n"
                "            }\n"
                "        }\n"
                "    }"
            ),
            (
                "    public static void onInternalPushReceived(final int currentAccount) {\n"
                "        if (ColgramGuestProxyService.inProbeProcess()) return;\n"
                "        // colgram-cg46-instant-internal-push-wakeup\n"
                "        KeepAliveJob.startJob();\n"
                "        if (currentAccount >= 0 && currentAccount < org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT\n"
                "                && org.telegram.messenger.UserConfig.getInstance(currentAccount).isClientActivated()) {\n"
                "            final ConnectionsManager cm = getInstance(currentAccount);\n"
                "            boolean colgramHealthy = cm.getConnectionState() == ConnectionStateConnected\n"
                "                    && org.colgram.core.ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(6_000L);\n"
                "            long colgramNowMs = android.os.SystemClock.elapsedRealtime();\n"
                "            long colgramPrevMs = colgramLastInternalPushMs.get(currentAccount);\n"
                "            // colgram-cg47-push-wake-1s\n"
                "            boolean colgramFirstAfterIdle = colgramPrevMs <= 0L || colgramNowMs < colgramPrevMs || (colgramNowMs - colgramPrevMs) >= 5_000L;\n"
                "            boolean colgramCooldownOk = colgramPrevMs <= 0L || colgramNowMs < colgramPrevMs || (colgramNowMs - colgramPrevMs) >= 1_000L;\n"
                "            if (!colgramHealthy) {\n"
                "                cm.resumeNetworkMaybe();\n"
                "                cm.checkConnection();\n"
                "            } else if (colgramFirstAfterIdle) {\n"
                "                cm.resumeNetworkMaybe();\n"
                "            }\n"
                "            if (!colgramHealthy || colgramCooldownOk) {\n"
                "                colgramLastInternalPushMs.set(currentAccount, colgramNowMs);\n"
                "                org.telegram.messenger.Utilities.stageQueue.postRunnable(() -> {\n"
                "                    if (org.telegram.messenger.UserConfig.getInstance(currentAccount).isClientActivated()) {\n"
                "                        org.telegram.messenger.MessagesController mc = org.telegram.messenger.MessagesController.getInstance(currentAccount);\n"
                "                        mc.getDifference();\n"
                "                        if (!ApplicationLoader.mainInterfacePaused) {\n"
                "                            mc.colgramKickActiveShortPollChannels();\n"
                "                        }\n"
                "                    }\n"
                "                });\n"
                "            }\n"
                "        }\n"
                "    }"
            ),
            (
                "    public static void onInternalPushReceived(final int currentAccount) {\n"
                "        if (ColgramGuestProxyService.inProbeProcess()) return;\n"
                "        // colgram-cg46-instant-internal-push-wakeup\n"
                "        KeepAliveJob.startJob();\n"
                "        if (currentAccount >= 0 && currentAccount < org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT\n"
                "                && org.telegram.messenger.UserConfig.getInstance(currentAccount).isClientActivated()) {\n"
                "            final ConnectionsManager cm = getInstance(currentAccount);\n"
                "            boolean colgramHealthy = cm.getConnectionState() == ConnectionStateConnected\n"
                "                    && org.colgram.core.ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(6_000L);\n"
                "            long colgramNowMs = android.os.SystemClock.elapsedRealtime();\n"
                "            long colgramPrevMs = colgramLastInternalPushMs.get(currentAccount);\n"
                "            boolean colgramCooldownOk = colgramPrevMs <= 0L || colgramNowMs < colgramPrevMs || (colgramNowMs - colgramPrevMs) >= 5_000L;\n"
                "            if (!colgramHealthy) {\n"
                "                cm.resumeNetworkMaybe();\n"
                "                cm.checkConnection();\n"
                "            }\n"
                "            if (!colgramHealthy || colgramCooldownOk) {\n"
                "                colgramLastInternalPushMs.set(currentAccount, colgramNowMs);\n"
                "                org.telegram.messenger.Utilities.stageQueue.postRunnable(() -> {\n"
                "                    if (org.telegram.messenger.UserConfig.getInstance(currentAccount).isClientActivated()) {\n"
                "                        org.telegram.messenger.MessagesController mc = org.telegram.messenger.MessagesController.getInstance(currentAccount);\n"
                "                        mc.getDifference();\n"
                "                        if (!ApplicationLoader.mainInterfacePaused) {\n"
                "                            mc.colgramKickActiveShortPollChannels();\n"
                "                        }\n"
                "                    }\n"
                "                });\n"
                "            }\n"
                "        }\n"
                "    }"
            ),
        ],
        (
            "    public static void onInternalPushReceived(final int currentAccount) {\n"
            "        if (ColgramGuestProxyService.inProbeProcess()) return;\n"
            "        // colgram-cg46-instant-internal-push-wakeup\n"
            "        // colgram-cg47-push-wake-1s (superseded by cg644)\n"
            "        // colgram-cg644-push-coalesce-no-jobstorm\n"
            "        if (currentAccount < 0 || currentAccount >= org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT\n"
            "                || !org.telegram.messenger.UserConfig.getInstance(currentAccount).isClientActivated()) {\n"
            "            return;\n"
            "        }\n"
            "        final ConnectionsManager cm = getInstance(currentAccount);\n"
            "        final boolean colgramConnected = cm.getConnectionState() == ConnectionStateConnected;\n"
            "        final boolean colgramFgsAlive = org.colgram.core.ColgramForegroundService.isServiceRunning();\n"
            "        if (!colgramFgsAlive && !colgramConnected) {\n"
            "            KeepAliveJob.startJob();\n"
            "        }\n"
            "        boolean colgramHealthy = colgramConnected\n"
            "                && org.colgram.core.ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(6_000L);\n"
            "        long colgramNowMs = android.os.SystemClock.elapsedRealtime();\n"
            "        long colgramPrevMs = colgramLastInternalPushMs.get(currentAccount);\n"
            "        boolean colgramCooldownOk = colgramPrevMs <= 0L || colgramNowMs < colgramPrevMs || (colgramNowMs - colgramPrevMs) >= 15_000L;\n"
            "        if (!colgramHealthy) {\n"
            "            if (!colgramConnected) {\n"
            "                cm.resumeNetworkMaybe();\n"
            "            }\n"
            "            cm.checkConnection();\n"
            "        }\n"
            "        if (colgramCooldownOk) {\n"
            "            colgramLastInternalPushMs.set(currentAccount, colgramNowMs);\n"
            "            org.telegram.messenger.Utilities.stageQueue.postRunnable(() -> {\n"
            "                if (org.telegram.messenger.UserConfig.getInstance(currentAccount).isClientActivated()) {\n"
            "                    org.telegram.messenger.MessagesController mc = org.telegram.messenger.MessagesController.getInstance(currentAccount);\n"
            "                    mc.getDifference();\n"
            "                    // colgram-cg64-no-speculative-push-antidelete-scan\n"
            "                    if (!ApplicationLoader.mainInterfacePaused) {\n"
            "                        mc.colgramKickActiveShortPollChannels();\n"
            "                    }\n"
            "                }\n"
            "            });\n"
            "        }\n"
            "    }"
        ),
        "ConnectionsManager.onInternalPushReceived skip KeepAliveJob when FGS/connected, coalesce getDifference >=15s, skip resumeNetworkMaybe when connected (CG64.4)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg644-push-coalesce-no-jobstorm",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "        org.telegram.messenger.Utilities.stageQueue.postRunnable(() -> {\n"
                "            if (org.telegram.messenger.UserConfig.getInstance(targetAcc).isClientActivated()) {\n"
                "                org.telegram.messenger.MessagesController mc = org.telegram.messenger.MessagesController.getInstance(targetAcc);\n"
                "                mc.getDifference();\n"
                "                if (!idleKeepalive && !ApplicationLoader.mainInterfacePaused) {\n"
                "                    mc.colgramKickActiveShortPollChannels();\n"
                "                }\n"
                "            }\n"
                "        });"
            ),
        ],
        (
            "        // colgram-cg644-health-cb-no-screenoff-getdiff\n"
            "        if (!idleKeepalive && (ApplicationLoader.isScreenOn || !ApplicationLoader.mainInterfacePaused)) {\n"
            "            org.telegram.messenger.Utilities.stageQueue.postRunnable(() -> {\n"
            "                if (org.telegram.messenger.UserConfig.getInstance(targetAcc).isClientActivated()) {\n"
            "                    org.telegram.messenger.MessagesController mc = org.telegram.messenger.MessagesController.getInstance(targetAcc);\n"
            "                    mc.getDifference();\n"
            "                    if (!idleKeepalive && !ApplicationLoader.mainInterfacePaused) {\n"
            "                        mc.colgramKickActiveShortPollChannels();\n"
            "                    }\n"
            "                }\n"
            "            });\n"
            "        }"
        ),
        "ConnectionsManager.colgramProbeSingleAccountHealth skip getDifference while screen-off idle (CG64.4)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg644-health-cb-no-screenoff-getdiff",
    )
    return changed


def _patch_cg46_messages_controller(repo_path: str, eol_patch_fn=None) -> bool:
    """CG46: 250ms reactive hole check, non-dropping unknown channel msg, <=12s active poll, non-blocking pushes, getHistory flags & checkCanOpenChat error dismiss."""
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "MessagesController.java"
    )
    if not os.path.exists(path):
        return False
    changed = False
    changed |= _patch_eol_variants(
        path,
        [
            "    public void getDifference() {",
        ],
        (
            "    private final boolean[] colgramHoleCheckScheduled = new boolean[3];\n"
            "    private final LongSparseArray<Boolean> colgramChannelHoleCheckScheduled = new LongSparseArray<>();\n"
            "    private final LongSparseArray<Integer> colgramChannelFloodUntil = new LongSparseArray<>();\n\n"
            "    private void colgramScheduleHoleDiffCheck(final int type) {\n"
            "        // colgram-cg46-reactive-hole-diff-250ms\n"
            "        if (type < 0 || type >= colgramHoleCheckScheduled.length || colgramHoleCheckScheduled[type]) {\n"
            "            return;\n"
            "        }\n"
            "        colgramHoleCheckScheduled[type] = true;\n"
            "        Utilities.stageQueue.postRunnable(() -> {\n"
            "            colgramHoleCheckScheduled[type] = false;\n"
            "            processUpdatesQueue(type, 0);\n"
            "        }, 260L);\n"
            "    }\n\n"
            "    private void colgramScheduleChannelHoleDiffCheck(final long channelId) {\n"
            "        if (channelId == 0 || colgramChannelHoleCheckScheduled.get(channelId, false)) {\n"
            "            return;\n"
            "        }\n"
            "        colgramChannelHoleCheckScheduled.put(channelId, true);\n"
            "        Utilities.stageQueue.postRunnable(() -> {\n"
            "            colgramChannelHoleCheckScheduled.delete(channelId);\n"
            "            if (updatesQueueChannels.get(channelId) != null) {\n"
            "                processChannelsUpdatesQueue(channelId, 0);\n"
            "            }\n"
            "        }, 260L);\n"
            "    }\n\n"
            "    public void colgramKickActiveShortPollChannels() {\n"
            "        // colgram-cg46-kick-active-short-poll\n"
            "        // colgram-cg46-kick-flood-safe-v2\n"
            "        if (ApplicationLoader.mainInterfacePaused) {\n"
            "            return;\n"
            "        }\n"
            "        Utilities.stageQueue.postRunnable(() -> {\n"
            "            if (ApplicationLoader.mainInterfacePaused || needShortPollChannels.size() == 0) {\n"
            "                return;\n"
            "            }\n"
            "            int colgramNowSec = (int) (System.currentTimeMillis() / 1000);\n"
            "            for (int a = 0; a < needShortPollChannels.size(); a++) {\n"
            "                long channelId = needShortPollChannels.keyAt(a);\n"
            "                if (channelId != 0 && !gettingDifferenceChannels.get(channelId, false)) {\n"
            "                    int floodUntil = colgramChannelFloodUntil.get(channelId, 0);\n"
            "                    if (floodUntil > colgramNowSec) {\n"
            "                        continue;\n"
            "                    }\n"
            "                    if (floodUntil != 0) {\n"
            "                        colgramChannelFloodUntil.delete(channelId);\n"
            "                    }\n"
            "                    shortPollChannels.delete(channelId);\n"
            "                    getChannelDifference(channelId);\n"
            "                }\n"
            "            }\n"
            "        });\n"
            "    }\n\n"
            "    public void getDifference() {"
        ),
        "MessagesController reactive 250ms hole diff schedulers + FloodWait-safe active short-poll kick (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-reactive-hole-diff-250ms",
    )
    changed |= _patch_eol_variants(
        path,
        [
            "    private final LongSparseArray<Boolean> colgramChannelHoleCheckScheduled = new LongSparseArray<>();\n\n"
            "    private void colgramScheduleHoleDiffCheck",
        ],
        (
            "    private final LongSparseArray<Boolean> colgramChannelHoleCheckScheduled = new LongSparseArray<>();\n"
            "    private final LongSparseArray<Integer> colgramChannelFloodUntil = new LongSparseArray<>();\n\n"
            "    private void colgramScheduleHoleDiffCheck"
        ),
        "MessagesController add colgramChannelFloodUntil field (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="private final LongSparseArray<Integer> colgramChannelFloodUntil",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "    public void colgramKickActiveShortPollChannels() {\n"
                "        // colgram-cg46-kick-active-short-poll\n"
                "        Utilities.stageQueue.postRunnable(() -> {\n"
                "            if (needShortPollChannels.size() == 0) {\n"
                "                return;\n"
                "            }\n"
                "            for (int a = 0; a < needShortPollChannels.size(); a++) {\n"
                "                long channelId = needShortPollChannels.keyAt(a);\n"
                "                if (channelId != 0 && !gettingDifferenceChannels.get(channelId, false)) {\n"
                "                    shortPollChannels.delete(channelId);\n"
                "                    getChannelDifference(channelId);\n"
                "                }\n"
                "            }\n"
                "        });\n"
                "    }"
            ),
        ],
        (
            "    public void colgramKickActiveShortPollChannels() {\n"
            "        // colgram-cg46-kick-active-short-poll\n"
            "        // colgram-cg46-kick-flood-safe-v2\n"
            "        if (ApplicationLoader.mainInterfacePaused) {\n"
            "            return;\n"
            "        }\n"
            "        Utilities.stageQueue.postRunnable(() -> {\n"
            "            if (ApplicationLoader.mainInterfacePaused || needShortPollChannels.size() == 0) {\n"
            "                return;\n"
            "            }\n"
            "            int colgramNowSec = (int) (System.currentTimeMillis() / 1000);\n"
            "            for (int a = 0; a < needShortPollChannels.size(); a++) {\n"
            "                long channelId = needShortPollChannels.keyAt(a);\n"
            "                if (channelId != 0 && !gettingDifferenceChannels.get(channelId, false)) {\n"
            "                    int floodUntil = colgramChannelFloodUntil.get(channelId, 0);\n"
            "                    if (floodUntil > colgramNowSec) {\n"
            "                        continue;\n"
            "                    }\n"
            "                    if (floodUntil != 0) {\n"
            "                        colgramChannelFloodUntil.delete(channelId);\n"
            "                    }\n"
            "                    shortPollChannels.delete(channelId);\n"
            "                    getChannelDifference(channelId);\n"
            "                }\n"
            "            }\n"
            "        });\n"
            "    }"
        ),
        "MessagesController upgrade colgramKickActiveShortPollChannels with FloodWait + background guard (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-kick-flood-safe-v2",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                if (updatesStartWaitTime == 0) {\n"
                "                    updatesStartWaitTimeChannels.put(channelId, System.currentTimeMillis());\n"
                "                }"
            ),
        ],
        (
            "                if (updatesStartWaitTime == 0) {\n"
            "                    updatesStartWaitTimeChannels.put(channelId, System.currentTimeMillis());\n"
            "                    colgramScheduleChannelHoleDiffCheck(channelId);\n"
            "                }"
        ),
        "MessagesController reactive channel hole check in processNewChannelDifferenceParams (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="updatesStartWaitTimeChannels.put(channelId, System.currentTimeMillis());\n                    colgramScheduleChannelHoleDiffCheck(channelId);",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                                    if (updatesStartWaitTime == 0) {\n"
                "                                        updatesStartWaitTimeChannels.put(channelId, System.currentTimeMillis());\n"
                "                                    }"
            ),
        ],
        (
            "                                    if (updatesStartWaitTime == 0) {\n"
            "                                        updatesStartWaitTimeChannels.put(channelId, System.currentTimeMillis());\n"
            "                                        colgramScheduleChannelHoleDiffCheck(channelId);\n"
            "                                    }"
        ),
        "MessagesController reactive channel hole check in processUpdates (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="updatesStartWaitTimeChannels.put(channelId, System.currentTimeMillis());\n                                        colgramScheduleChannelHoleDiffCheck(channelId);",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                    if (updatesStartWaitTimePts == 0) {\n"
                "                        updatesStartWaitTimePts = System.currentTimeMillis();\n"
                "                    }\n"
                "                    UserActionUpdatesPts updates = new UserActionUpdatesPts();"
            ),
        ],
        (
            "                    if (updatesStartWaitTimePts == 0) {\n"
            "                        updatesStartWaitTimePts = System.currentTimeMillis();\n"
            "                        colgramScheduleHoleDiffCheck(0);\n"
            "                    }\n"
            "                    UserActionUpdatesPts updates = new UserActionUpdatesPts();"
        ),
        "MessagesController reactive pts hole check in processNewDifferenceParams (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="                    if (updatesStartWaitTimePts == 0) {\n                        updatesStartWaitTimePts = System.currentTimeMillis();\n                        colgramScheduleHoleDiffCheck(0);",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                        if (updatesStartWaitTimePts == 0) {\n"
                "                            updatesStartWaitTimePts = System.currentTimeMillis();\n"
                "                        }\n"
                "                        if (BuildVars.LOGS_ENABLED) {\n"
                "                            FileLog.d(\"add to queue\");\n"
                "                        }\n"
                "                        updatesQueuePts.add(updates);"
            ),
        ],
        (
            "                        if (updatesStartWaitTimePts == 0) {\n"
            "                            updatesStartWaitTimePts = System.currentTimeMillis();\n"
            "                            colgramScheduleHoleDiffCheck(0);\n"
            "                        }\n"
            "                        if (BuildVars.LOGS_ENABLED) {\n"
            "                            FileLog.d(\"add to queue\");\n"
            "                        }\n"
            "                        updatesQueuePts.add(updates);"
        ),
        "MessagesController reactive pts hole check #1 in processUpdates (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="                        if (updatesStartWaitTimePts == 0) {\n                            updatesStartWaitTimePts = System.currentTimeMillis();\n                            colgramScheduleHoleDiffCheck(0);",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                                if (updatesStartWaitTimePts == 0) {\n"
                "                                    updatesStartWaitTimePts = System.currentTimeMillis();\n"
                "                                }\n"
                "                                if (BuildVars.LOGS_ENABLED) {\n"
                "                                    FileLog.d(\"add to queue\");\n"
                "                                }\n"
                "                                updatesQueuePts.add(updatesNew);"
            ),
        ],
        (
            "                                if (updatesStartWaitTimePts == 0) {\n"
            "                                    updatesStartWaitTimePts = System.currentTimeMillis();\n"
            "                                    colgramScheduleHoleDiffCheck(0);\n"
            "                                }\n"
            "                                if (BuildVars.LOGS_ENABLED) {\n"
            "                                    FileLog.d(\"add to queue\");\n"
            "                                }\n"
            "                                updatesQueuePts.add(updatesNew);"
        ),
        "MessagesController reactive pts hole check #2 in processUpdates (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="                                if (updatesStartWaitTimePts == 0) {\n                                    updatesStartWaitTimePts = System.currentTimeMillis();\n                                    colgramScheduleHoleDiffCheck(0);",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                                if (updatesStartWaitTimeQts == 0) {\n"
                "                                    updatesStartWaitTimeQts = System.currentTimeMillis();\n"
                "                                }"
            ),
        ],
        (
            "                                if (updatesStartWaitTimeQts == 0) {\n"
            "                                    updatesStartWaitTimeQts = System.currentTimeMillis();\n"
            "                                    colgramScheduleHoleDiffCheck(1);\n"
            "                                }"
        ),
        "MessagesController reactive qts hole check in processUpdates (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="                                if (updatesStartWaitTimeQts == 0) {\n                                    updatesStartWaitTimeQts = System.currentTimeMillis();\n                                    colgramScheduleHoleDiffCheck(1);",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                    if (updatesStartWaitTimeSeq == 0) {\n"
                "                        updatesStartWaitTimeSeq = System.currentTimeMillis();\n"
                "                    }\n"
                "                    UserActionUpdatesSeq updates = new UserActionUpdatesSeq();"
            ),
        ],
        (
            "                    if (updatesStartWaitTimeSeq == 0) {\n"
            "                        updatesStartWaitTimeSeq = System.currentTimeMillis();\n"
            "                        colgramScheduleHoleDiffCheck(2);\n"
            "                    }\n"
            "                    UserActionUpdatesSeq updates = new UserActionUpdatesSeq();"
        ),
        "MessagesController reactive seq hole check in processNewDifferenceParams (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="                    if (updatesStartWaitTimeSeq == 0) {\n                        updatesStartWaitTimeSeq = System.currentTimeMillis();\n                        colgramScheduleHoleDiffCheck(2);",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                        if (updatesStartWaitTimeSeq == 0) {\n"
                "                            updatesStartWaitTimeSeq = System.currentTimeMillis();\n"
                "                        }\n"
                "                        if (BuildVars.LOGS_ENABLED) {\n"
                "                            FileLog.d(\"add TL_updates/Combined to queue\");\n"
                "                        }"
            ),
        ],
        (
            "                        if (updatesStartWaitTimeSeq == 0) {\n"
            "                            updatesStartWaitTimeSeq = System.currentTimeMillis();\n"
            "                            colgramScheduleHoleDiffCheck(2);\n"
            "                        }\n"
            "                        if (BuildVars.LOGS_ENABLED) {\n"
            "                            FileLog.d(\"add TL_updates/Combined to queue\");\n"
            "                        }"
        ),
        "MessagesController reactive seq hole check in processUpdates (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="                        if (updatesStartWaitTimeSeq == 0) {\n                            updatesStartWaitTimeSeq = System.currentTimeMillis();\n                            colgramScheduleHoleDiffCheck(2);",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                    } else if (getUpdateType(update) == 2) {\n"
                "                        long channelId = getUpdateChannelId(update);\n"
                "                        boolean skipUpdate = false;\n"
                "                        int channelPts = channelsPts.get(channelId);\n"
                "                        if (channelPts == 0) {\n"
                "                            channelPts = getMessagesStorage().getChannelPtsSync(channelId);\n"
                "                            if (channelPts == 0) {\n"
                "                                for (int c = 0; c < updates.chats.size(); c++) {\n"
                "                                    TLRPC.Chat chat = updates.chats.get(c);\n"
                "                                    if (chat.id == channelId) {\n"
                "                                        loadUnknownChannel(chat, 0);\n"
                "                                        skipUpdate = true;\n"
                "                                        break;\n"
                "                                    }\n"
                "                                }\n"
                "                            } else {\n"
                "                                channelsPts.put(channelId, channelPts);\n"
                "                            }\n"
                "                        }"
            ),
        ],
        (
            "                    } else if (getUpdateType(update) == 2) {\n"
            "                        long channelId = getUpdateChannelId(update);\n"
            "                        boolean skipUpdate = false;\n"
            "                        int channelPts = channelsPts.get(channelId);\n"
            "                        if (channelPts == 0) {\n"
            "                            channelPts = getMessagesStorage().getChannelPtsSync(channelId);\n"
            "                            if (channelPts == 0) {\n"
            "                                for (int c = 0; c < updates.chats.size(); c++) {\n"
            "                                    TLRPC.Chat chat = updates.chats.get(c);\n"
            "                                    if (chat.id == channelId) {\n"
            "                                        loadUnknownChannel(chat, 0);\n"
            "                                        // colgram-cg46-no-drop-unknown-channel-live-msg\n"
            "                                        TLRPC.Message colgramLiveMsg = null;\n"
            "                                        if (update instanceof TL_update.TL_updateNewChannelMessage) {\n"
            "                                            colgramLiveMsg = ((TL_update.TL_updateNewChannelMessage) update).message;\n"
            "                                        } else if (update instanceof TL_update.TL_updateEditChannelMessage) {\n"
            "                                            colgramLiveMsg = ((TL_update.TL_updateEditChannelMessage) update).message;\n"
            "                                        }\n"
            "                                        int colgramUpdPts = getUpdatePts(update);\n"
            "                                        int colgramUpdPtsCount = getUpdatePtsCount(update);\n"
            "                                        if (colgramLiveMsg != null && colgramUpdPts > 0 && colgramUpdPts >= colgramUpdPtsCount && !chat.min && chat.access_hash != 0) {\n"
            "                                            int colgramSeedPts = Math.max(0, colgramUpdPts - colgramUpdPtsCount);\n"
            "                                            if (colgramSeedPts > 0) {\n"
            "                                                channelPts = colgramSeedPts;\n"
            "                                                channelsPts.put(channelId, channelPts);\n"
            "                                            }\n"
            "                                            getChannelDifference(channelId, 1, 0, getInputChannel(chat));\n"
            "                                            skipUpdate = false;\n"
            "                                        } else {\n"
            "                                            skipUpdate = true;\n"
            "                                        }\n"
            "                                        break;\n"
            "                                    }\n"
            "                                }\n"
            "                            } else {\n"
            "                                channelsPts.put(channelId, channelPts);\n"
            "                            }\n"
            "                        }"
        ),
        "MessagesController stop silently dropping live unknown-channel message on channelPts==0 (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-no-drop-unknown-channel-live-msg",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                // colgram-cg46-short-poll-fast-clamp\n"
                "                TLRPC.InputChannel colgramPollIn = !chat.min && chat.access_hash != 0 ? getInputChannel(chat) : null;\n"
                "                if (shortPollChannels.indexOfKey(chat.id) < 0) {\n"
                "                    if (needPollConsumer != null) {\n"
                "                        AndroidUtilities.runOnUIThread(() -> {\n"
                "                            needPollConsumer.accept(true);\n"
                "                        });\n"
                "                    }\n"
                "                    getChannelDifference(chat.id, 3, 0, colgramPollIn);\n"
                "                } else {\n"
                "                    int colgramNowSec = (int) (System.currentTimeMillis() / 1000);\n"
                "                    int colgramDeadSec = shortPollChannels.get(chat.id);\n"
                "                    if (colgramDeadSec - colgramNowSec > 12) {\n"
                "                        shortPollChannels.put(chat.id, colgramNowSec + 12);\n"
                "                        if (!gettingDifferenceChannels.get(chat.id, false) && dialogs_dict.get(-chat.id) != null) {\n"
                "                            getChannelDifference(chat.id, 3, 0, colgramPollIn);\n"
                "                        }\n"
                "                    }\n"
                "                    if (needPollConsumer != null) {\n"
                "                        AndroidUtilities.runOnUIThread(() -> {\n"
                "                            needPollConsumer.accept(false);\n"
                "                        });\n"
                "                    }\n"
                "                }"
            ),
            (
                "                if (shortPollChannels.indexOfKey(chat.id) < 0) {\n"
                "                    if (needPollConsumer != null) {\n"
                "                        AndroidUtilities.runOnUIThread(() -> {\n"
                "                            needPollConsumer.accept(true);\n"
                "                        });\n"
                "                    }\n"
                "                    getChannelDifference(chat.id, 3, 0, null);\n"
                "                } else {\n"
                "                    if (needPollConsumer != null) {\n"
                "                        AndroidUtilities.runOnUIThread(() -> {\n"
                "                            needPollConsumer.accept(false);\n"
                "                        });\n"
                "                    }\n"
                "                }"
            ),
        ],
        (
            "                // colgram-cg46-short-poll-fast-clamp\n"
            "                // colgram-cg46-short-poll-flood-guard-v2\n"
            "                TLRPC.InputChannel colgramPollIn = !chat.min && chat.access_hash != 0 ? getInputChannel(chat) : null;\n"
            "                if (shortPollChannels.indexOfKey(chat.id) < 0) {\n"
            "                    if (needPollConsumer != null) {\n"
            "                        AndroidUtilities.runOnUIThread(() -> {\n"
            "                            needPollConsumer.accept(true);\n"
            "                        });\n"
            "                    }\n"
            "                    getChannelDifference(chat.id, 3, 0, colgramPollIn);\n"
            "                } else {\n"
            "                    int colgramNowSec = (int) (System.currentTimeMillis() / 1000);\n"
            "                    int colgramDeadSec = shortPollChannels.get(chat.id);\n"
            "                    int colgramFloodUntilSec = colgramChannelFloodUntil.get(chat.id, 0);\n"
            "                    if (colgramFloodUntilSec <= colgramNowSec) {\n"
            "                        if (colgramFloodUntilSec != 0) {\n"
            "                            colgramChannelFloodUntil.delete(chat.id);\n"
            "                        }\n"
            "                        if (colgramDeadSec - colgramNowSec > 12 && !ApplicationLoader.mainInterfacePaused) {\n"
            "                            shortPollChannels.put(chat.id, colgramNowSec + 12);\n"
            "                            if (!gettingDifferenceChannels.get(chat.id, false) && dialogs_dict.get(-chat.id) != null) {\n"
            "                                getChannelDifference(chat.id, 3, 0, colgramPollIn);\n"
            "                            }\n"
            "                        }\n"
            "                    }\n"
            "                    if (needPollConsumer != null) {\n"
            "                        AndroidUtilities.runOnUIThread(() -> {\n"
            "                            needPollConsumer.accept(false);\n"
            "                        });\n"
            "                    }\n"
            "                }"
        ),
        "MessagesController fast shortPollChannels startShortPoll clamp preserving FLOOD_WAIT backoff (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-short-poll-flood-guard-v2",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                        // colgram-cg46-short-poll-12s-cap\n"
                "                        if ((res.flags & 2) != 0) {\n"
                "                            int colgramTimeout = res.timeout;\n"
                "                            if (needShortPollChannels.indexOfKey(channelId) >= 0) {\n"
                "                                boolean colgramChannelFg = !ApplicationLoader.mainInterfacePaused\n"
                "                                        || org.colgram.core.ColgramUiBridge.isForegroundOrLaunching()\n"
                "                                        || (ApplicationLoader.isScreenOn && org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled());\n"
                "                                if (colgramChannelFg && colgramTimeout > 12) {\n"
                "                                    colgramTimeout = 12;\n"
                "                                }\n"
                "                            }\n"
                "                            shortPollChannels.put(channelId, (int) (System.currentTimeMillis() / 1000) + colgramTimeout);\n"
                "                        }"
            ),
            (
                "                        if ((res.flags & 2) != 0) {\n"
                "                            shortPollChannels.put(channelId, (int) (System.currentTimeMillis() / 1000) + res.timeout);\n"
                "                        }"
            ),
        ],
        (
            "                        // colgram-cg46-short-poll-12s-cap\n"
            "                        // colgram-cg46-short-poll-bg-uncap-v2\n"
            "                        if ((res.flags & 2) != 0) {\n"
            "                            colgramChannelFloodUntil.delete(channelId);\n"
            "                            int colgramTimeout = res.timeout;\n"
            "                            if (needShortPollChannels.indexOfKey(channelId) >= 0 && !ApplicationLoader.mainInterfacePaused && colgramTimeout > 12) {\n"
            "                                colgramTimeout = 12;\n"
            "                            }\n"
            "                            shortPollChannels.put(channelId, (int) (System.currentTimeMillis() / 1000) + colgramTimeout);\n"
            "                        }"
        ),
        "MessagesController cap active foreground shortPollChannels <= 12s and drop cap while mainInterfacePaused (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-short-poll-bg-uncap-v2",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "            } else if (error != null) {\n"
                "                // colgram-cg46-channel-diff-flood-safe\n"
                "                // colgram-cg46-channel-diff-flood-map-v2\n"
                "                if (error.text != null && error.text.startsWith(\"FLOOD_WAIT_\")) {\n"
                "                    int colgramFloodSec = Utilities.parseInt(error.text);\n"
                "                    if (colgramFloodSec > 0) {\n"
                "                        int colgramFloodUntilSec = (int) (System.currentTimeMillis() / 1000) + Math.min(300, Math.max(12, colgramFloodSec));\n"
                "                        colgramChannelFloodUntil.put(channelId, colgramFloodUntilSec);\n"
                "                        shortPollChannels.put(channelId, colgramFloodUntilSec);\n"
                "                    }\n"
                "                }\n"
                "                AndroidUtilities.runOnUIThread(() -> {\n"
                "                    checkChannelError(error.text, channelId);\n"
                "                    NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.onReceivedChannelDifference, channelId);\n"
                "                });\n"
                "                gettingDifferenceChannels.delete(channelId);"
            ),
            (
                "            } else if (error != null) {\n"
                "                // colgram-cg46-channel-diff-flood-safe\n"
                "                if (error.text != null && error.text.startsWith(\"FLOOD_WAIT_\")) {\n"
                "                    int colgramFloodSec = Utilities.parseInt(error.text);\n"
                "                    if (colgramFloodSec > 0) {\n"
                "                        shortPollChannels.put(channelId, (int) (System.currentTimeMillis() / 1000) + Math.min(300, Math.max(12, colgramFloodSec)));\n"
                "                    }\n"
                "                }\n"
                "                AndroidUtilities.runOnUIThread(() -> {\n"
                "                    checkChannelError(error.text, channelId);\n"
                "                    NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.onReceivedChannelDifference, channelId);\n"
                "                });\n"
                "                gettingDifferenceChannels.delete(channelId);"
            ),
            (
                "            } else if (error != null) {\n"
                "                AndroidUtilities.runOnUIThread(() -> {\n"
                "                    checkChannelError(error.text, channelId);\n"
                "                    NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.onReceivedChannelDifference, channelId);\n"
                "                });\n"
                "                gettingDifferenceChannels.delete(channelId);"
            ),
        ],
        (
            "            } else if (error != null) {\n"
            "                // colgram-cg46-channel-diff-flood-safe\n"
            "                // colgram-cg46-channel-diff-flood-map-v2\n"
            "                // colgram-cg57-check-channel-error-call-guard\n"
            "                if (error.text != null && error.text.startsWith(\"FLOOD_WAIT_\")) {\n"
            "                    int colgramFloodSec = Utilities.parseInt(error.text);\n"
            "                    if (colgramFloodSec > 0) {\n"
            "                        int colgramFloodUntilSec = (int) (System.currentTimeMillis() / 1000) + Math.min(300, Math.max(12, colgramFloodSec));\n"
            "                        colgramChannelFloodUntil.put(channelId, colgramFloodUntilSec);\n"
            "                        shortPollChannels.put(channelId, colgramFloodUntilSec);\n"
            "                    }\n"
            "                }\n"
            "                AndroidUtilities.runOnUIThread(() -> {\n"
            "                    if (error.text != null) {\n"
            "                        checkChannelError(error.text, channelId);\n"
            "                    }\n"
            "                    NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.onReceivedChannelDifference, channelId);\n"
            "                });\n"
            "                gettingDifferenceChannels.delete(channelId);"
        ),
        "MessagesController track FLOOD_WAIT deadline and null-guard error.text before checkChannelError (CG46+CG57)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg57-check-channel-error-call-guard",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "    private void checkChannelError(String text, long channelId) {\n"
                "        switch (text) {"
            ),
        ],
        (
            "    private void checkChannelError(String text, long channelId) {\n"
            "        // colgram-cg57-check-channel-error-null\n"
            "        if (text == null) {\n"
            "            return;\n"
            "        }\n"
            "        switch (text) {"
        ),
        "MessagesController null-guard text inside checkChannelError (CG57)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg57-check-channel-error-null",
    )
    # Atomic top+bottom update in getChannelDifference so empty msgUpdates bypasses storageQueue
    _mc_raw, _mc_eol = _read_norm(path)
    if "// colgram-cg46-skip-empty-msgupd-storage-hop" not in _mc_raw:
        old_gch_top = (
            "                getMessagesStorage().getStorageQueue().postRunnable(() -> {\n"
            "                    if (!msgUpdates.isEmpty()) {\n"
            "                        SparseArray<long[]> corrected = new SparseArray<>();\n"
            "                        for (TL_update.TL_updateMessageID update : msgUpdates) {\n"
            "                            long[] ids = getMessagesStorage().updateMessageStateAndId(update.random_id, -channelId, null, update.id, 0, false, -1, 0);\n"
            "                            if (ids != null) {\n"
            "                                corrected.put(update.id, ids);\n"
            "                            }\n"
            "                        }\n\n"
            "                        if (corrected.size() != 0) {\n"
            "                            AndroidUtilities.runOnUIThread(() -> {\n"
            "                                for (int a = 0; a < corrected.size(); a++) {\n"
            "                                    int newId = corrected.keyAt(a);\n"
            "                                    long[] ids = corrected.valueAt(a);\n"
            "                                    getSendMessagesHelper().processSentMessage((int) ids[1]);\n"
            "                                    getNotificationCenter().postNotificationName(NotificationCenter.messageReceivedByServer, (int) ids[1], newId, null, ids[0], 0L, -1, false);\n"
            "                                    getNotificationCenter().postNotificationName(NotificationCenter.messageReceivedByServer2, (int) ids[1], newId, null, ids[0], 0L, -1, false);\n"
            "                                }\n"
            "                            });\n"
            "                        }\n"
            "                    }\n\n"
            "                    Utilities.stageQueue.postRunnable(() -> {"
        )
        new_gch_top = (
            "                // colgram-cg46-skip-empty-msgupd-storage-hop\n"
            "                final Runnable colgramChannelDiffStage = () -> Utilities.stageQueue.postRunnable(() -> {"
        )
        old_gch_bot = (
            "                    });\n"
            "                });\n"
            "            } else if (error != null) {"
        )
        new_gch_bot = (
            "                });\n"
            "                if (msgUpdates.isEmpty()) {\n"
            "                    colgramChannelDiffStage.run();\n"
            "                } else {\n"
            "                    getMessagesStorage().getStorageQueue().postRunnable(() -> {\n"
            "                        SparseArray<long[]> corrected = new SparseArray<>();\n"
            "                        for (TL_update.TL_updateMessageID update : msgUpdates) {\n"
            "                            long[] ids = getMessagesStorage().updateMessageStateAndId(update.random_id, -channelId, null, update.id, 0, false, -1, 0);\n"
            "                            if (ids != null) {\n"
            "                                corrected.put(update.id, ids);\n"
            "                            }\n"
            "                        }\n\n"
            "                        if (corrected.size() != 0) {\n"
            "                            AndroidUtilities.runOnUIThread(() -> {\n"
            "                                for (int a = 0; a < corrected.size(); a++) {\n"
            "                                    int newId = corrected.keyAt(a);\n"
            "                                    long[] ids = corrected.valueAt(a);\n"
            "                                    getSendMessagesHelper().processSentMessage((int) ids[1]);\n"
            "                                    getNotificationCenter().postNotificationName(NotificationCenter.messageReceivedByServer, (int) ids[1], newId, null, ids[0], 0L, -1, false);\n"
            "                                    getNotificationCenter().postNotificationName(NotificationCenter.messageReceivedByServer2, (int) ids[1], newId, null, ids[0], 0L, -1, false);\n"
            "                                }\n"
            "                            });\n"
            "                        }\n"
            "                        colgramChannelDiffStage.run();\n"
            "                    });\n"
            "                }\n"
            "            // colgram-cg46-channel-diff-flood-safe-tail\n"
            "            } else if (error != null) {"
        )
        if old_gch_top in _mc_raw and old_gch_bot in _mc_raw:
            _mc_next = _mc_raw.replace(old_gch_top, new_gch_top, 1).replace(old_gch_bot, new_gch_bot, 1)
            changed |= _write_if_changed(path, _mc_raw, _mc_next, _mc_eol)
            print(" [+] Patched MessagesController.java getChannelDifference bypass empty storageQueue hop (CG46)")
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                                getMessagesStorage().getStorageQueue().postRunnable(() -> {\n"
                "                                    if (!pushMessages.isEmpty()) {\n"
                "                                        ColgramNativeColemailerBridge.preFilterIncomingMessageObjects(currentAccount, pushMessages);\n"
                "                                        AndroidUtilities.runOnUIThread(() -> getNotificationsController().processNewMessages(pushMessages, true, false, null));\n"
                "                                    }\n"
                "                                    getMessagesStorage().putMessages(res.new_messages, true, false, false, getDownloadController().getAutodownloadMask(), 0, 0);\n"
                "                                });"
            ),
        ],
        (
            "                                // colgram-cg46-nonblocking-channel-diff-push\n"
            "                                if (!pushMessages.isEmpty()) {\n"
            "                                    ColgramNativeColemailerBridge.preFilterIncomingMessageObjects(currentAccount, pushMessages);\n"
            "                                    AndroidUtilities.runOnUIThread(() -> getNotificationsController().processNewMessages(pushMessages, true, false, null));\n"
            "                                }\n"
            "                                getMessagesStorage().getStorageQueue().postRunnable(() -> {\n"
            "                                    getMessagesStorage().putMessages(res.new_messages, true, false, false, getDownloadController().getAutodownloadMask(), 0, 0);\n"
            "                                });"
        ),
        "MessagesController non-blocking push dispatch in getChannelDifference (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-nonblocking-channel-diff-push",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                                // colgram-cg46-nonblocking-diff-dispatch\n"
                "                                if (!pushMessages.isEmpty()) {\n"
                "                                    ColgramNativeColemailerBridge.preFilterIncomingMessageObjects(currentAccount, pushMessages);\n"
                "                                    AndroidUtilities.runOnUIThread(() -> getNotificationsController().processNewMessages(pushMessages, !(res instanceof TLRPC.TL_updates_differenceSlice), false, null));\n"
                "                                }\n"
                "                                AndroidUtilities.runOnUIThread(() -> {\n"
                "                                    for (int a = 0; a < messages.size(); a++) {\n"
                "                                        long dialogId = messages.keyAt(a);\n"
                "                                        ArrayList<MessageObject> arr = messages.valueAt(a);\n"
                "                                        updateInterfaceWithMessages(dialogId, arr, 0);\n"
                "                                    }\n"
                "                                    getNotificationCenter().postNotificationName(NotificationCenter.dialogsNeedReload);\n"
                "                                });\n"
                "                                getMessagesStorage().getStorageQueue().postRunnable(() -> {\n"
                "                                    getMessagesStorage().putMessages(res.new_messages, true, false, false, getDownloadController().getAutodownloadMask(), 0, 0);\n\n"
                "                                    for (int a = 0; a < messages.size(); a++) {\n"
                "                                        long dialogId = messages.keyAt(a);\n"
                "                                        ArrayList<MessageObject> arr = messages.valueAt(a);\n"
                "                                        boolean colgramHasReplies = false;\n"
                "                                        for (int ri = 0, rn = arr.size(); ri < rn; ri++) {\n"
                "                                            if (arr.get(ri).messageOwner != null && arr.get(ri).messageOwner.reply_to != null) {\n"
                "                                                colgramHasReplies = true;\n"
                "                                                break;\n"
                "                                            }\n"
                "                                        }\n"
                "                                        if (colgramHasReplies) {\n"
                "                                            getMediaDataController().loadReplyMessagesForMessages(arr, dialogId, 0, 0, () -> {\n"
                "                                                AndroidUtilities.runOnUIThread(() -> {\n"
                "                                                    updateInterfaceWithMessages(dialogId, arr, 0);\n"
                "                                                    getNotificationCenter().postNotificationName(NotificationCenter.dialogsNeedReload);\n"
                "                                                });\n"
                "                                            }, 0, null);\n"
                "                                        }\n"
                "                                    }\n"
                "                                });"
            ),
            (
                "                                getMessagesStorage().getStorageQueue().postRunnable(() -> {\n"
                "                                    if (!pushMessages.isEmpty()) {\n"
                "                                        ColgramNativeColemailerBridge.preFilterIncomingMessageObjects(currentAccount, pushMessages);\n"
                "                                        AndroidUtilities.runOnUIThread(() -> getNotificationsController().processNewMessages(pushMessages, !(res instanceof TLRPC.TL_updates_differenceSlice), false, null));\n"
                "                                    }\n"
                "                                    getMessagesStorage().putMessages(res.new_messages, true, false, false, getDownloadController().getAutodownloadMask(), 0, 0);\n\n"
                "                                    for (int a = 0; a < messages.size(); a++) {\n"
                "                                        long dialogId = messages.keyAt(a);\n"
                "                                        ArrayList<MessageObject> arr = messages.valueAt(a);\n"
                "                                        getMediaDataController().loadReplyMessagesForMessages(arr, dialogId, 0, 0, () -> {\n"
                "                                            AndroidUtilities.runOnUIThread(() -> {\n"
                "                                                updateInterfaceWithMessages(dialogId, arr, 0);\n"
                "                                                getNotificationCenter().postNotificationName(NotificationCenter.dialogsNeedReload);\n"
                "                                            });\n"
                "                                        }, 0, null);\n"
                "                                    }\n"
                "                                });"
            ),
        ],
        (
            "                                // colgram-cg46-nonblocking-diff-dispatch\n"
            "                                // colgram-cg46-nonblocking-diff-snapshot-v2\n"
            "                                if (!pushMessages.isEmpty()) {\n"
            "                                    ColgramNativeColemailerBridge.preFilterIncomingMessageObjects(currentAccount, pushMessages);\n"
            "                                    final ArrayList<MessageObject> colgramPushSnap = new ArrayList<>(pushMessages);\n"
            "                                    AndroidUtilities.runOnUIThread(() -> getNotificationsController().processNewMessages(colgramPushSnap, !(res instanceof TLRPC.TL_updates_differenceSlice), false, null));\n"
            "                                }\n"
            "                                final LongSparseArray<ArrayList<MessageObject>> colgramUiMessagesSnap = new LongSparseArray<>(messages.size());\n"
            "                                for (int a = 0; a < messages.size(); a++) {\n"
            "                                    colgramUiMessagesSnap.put(messages.keyAt(a), new ArrayList<>(messages.valueAt(a)));\n"
            "                                }\n"
            "                                AndroidUtilities.runOnUIThread(() -> {\n"
            "                                    for (int a = 0; a < colgramUiMessagesSnap.size(); a++) {\n"
            "                                        long dialogId = colgramUiMessagesSnap.keyAt(a);\n"
            "                                        ArrayList<MessageObject> colgramUiArr = new ArrayList<>(colgramUiMessagesSnap.valueAt(a));\n"
            "                                        updateInterfaceWithMessages(dialogId, colgramUiArr, 0);\n"
            "                                    }\n"
            "                                    getNotificationCenter().postNotificationName(NotificationCenter.dialogsNeedReload);\n"
            "                                });\n"
            "                                getMessagesStorage().getStorageQueue().postRunnable(() -> {\n"
            "                                    getMessagesStorage().putMessages(res.new_messages, true, false, false, getDownloadController().getAutodownloadMask(), 0, 0);\n\n"
            "                                    for (int a = 0; a < messages.size(); a++) {\n"
            "                                        long dialogId = messages.keyAt(a);\n"
            "                                        ArrayList<MessageObject> arr = messages.valueAt(a);\n"
            "                                        boolean colgramHasReplies = false;\n"
            "                                        for (int ri = 0, rn = arr.size(); ri < rn; ri++) {\n"
            "                                            if (arr.get(ri).messageOwner != null && arr.get(ri).messageOwner.reply_to != null) {\n"
            "                                                colgramHasReplies = true;\n"
            "                                                break;\n"
            "                                            }\n"
            "                                        }\n"
            "                                        if (colgramHasReplies) {\n"
            "                                            final ArrayList<MessageObject> colgramReplyArr = new ArrayList<>(arr);\n"
            "                                            getMediaDataController().loadReplyMessagesForMessages(colgramReplyArr, dialogId, 0, 0, () -> {\n"
            "                                                final ArrayList<MessageObject> colgramReplyUiSnap = new ArrayList<>(colgramReplyArr);\n"
            "                                                AndroidUtilities.runOnUIThread(() -> {\n"
            "                                                    updateInterfaceWithMessages(dialogId, colgramReplyUiSnap, 0);\n"
            "                                                    getNotificationCenter().postNotificationName(NotificationCenter.dialogsNeedReload);\n"
            "                                                });\n"
            "                                            }, 0, null);\n"
            "                                        }\n"
            "                                    }\n"
            "                                });"
        ),
        "MessagesController snapshot getDifference message lists for thread-safe UI dispatch (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-nonblocking-diff-snapshot-v2",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "        if (pushMessages != null) {\n"
                "            ArrayList<MessageObject> pushMessagesFinal = pushMessages;\n"
                "            ColgramNativeColemailerBridge.preFilterIncomingMessageObjects(currentAccount, pushMessagesFinal);\n"
                "            getMessagesStorage().getStorageQueue().postRunnable(() -> AndroidUtilities.runOnUIThread(() -> getNotificationsController().processNewMessages(pushMessagesFinal, true, false, null)));\n"
                "        }"
            ),
        ],
        (
            "        // colgram-cg46-nonblocking-update-array-push\n"
            "        if (pushMessages != null) {\n"
            "            ArrayList<MessageObject> pushMessagesFinal = pushMessages;\n"
            "            ColgramNativeColemailerBridge.preFilterIncomingMessageObjects(currentAccount, pushMessagesFinal);\n"
            "            AndroidUtilities.runOnUIThread(() -> getNotificationsController().processNewMessages(pushMessagesFinal, true, false, null));\n"
            "        }"
        ),
        "MessagesController dispatch live pushMessages directly without storageQueue hop (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-nonblocking-update-array-push",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "            LongSparseArray<ArrayList<MessageObject>> editingMessagesFinal = editingMessages;\n"
                "            getMessagesStorage().getStorageQueue().postRunnable(() -> AndroidUtilities.runOnUIThread(() -> {\n"
                "                getNotificationsController().processEditedMessages(editingMessagesFinal);\n"
                "                getTopicsController().processEditedMessages(editingMessagesFinal);\n"
                "            }));"
            ),
        ],
        (
            "            // colgram-cg46-nonblocking-edit-push\n"
            "            LongSparseArray<ArrayList<MessageObject>> editingMessagesFinal = editingMessages;\n"
            "            AndroidUtilities.runOnUIThread(() -> {\n"
            "                getNotificationsController().processEditedMessages(editingMessagesFinal);\n"
            "                getTopicsController().processEditedMessages(editingMessagesFinal);\n"
            "            });"
        ),
        "MessagesController dispatch edited messages directly without storageQueue hop (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-nonblocking-edit-push",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                    // colgram-cg36-peer-dialogs-bind-and-clear\n"
                "                    int colgramPeerDialogsReqId = getConnectionsManager().sendRequest(peerReq, (response, error) -> {\n"
                "                        if (response != null) {\n"
                "                            TLRPC.TL_messages_peerDialogs res = (TLRPC.TL_messages_peerDialogs) response;\n"
                "                            if (!res.dialogs.isEmpty()) {\n"
                "                                TLRPC.Dialog dialog = res.dialogs.get(0);\n"
                "                                colgramPeerDialogRef.set(dialog);\n"
                "                                dialogs_read_inbox_max.put(dialogId, dialog.read_inbox_max_id);\n"
                "                                dialogs_read_outbox_max.put(dialogId, dialog.read_outbox_max_id);\n\n"
                "                                if (dialog.top_message != 0) {\n"
                "                                    TLRPC.TL_messages_dialogs dialogs = new TLRPC.TL_messages_dialogs();\n"
                "                                    dialogs.chats = res.chats;\n"
                "                                    dialogs.users = res.users;\n"
                "                                    dialogs.dialogs = res.dialogs;\n"
                "                                    dialogs.messages = res.messages;\n"
                "                                    getMessagesStorage().putDialogs(dialogs, 2);\n"
                "                                }\n\n"
                "                                if (colgramHistoryFinished.get() && (!colgramHistorySucceeded.get() || (load_type == LOAD_FROM_UNREAD && max_id == 0 && dialog.top_message > 0 && dialog.top_message > colgramHistoryTopMsgId.get()))) {\n"
                "                                    Utilities.stageQueue.postRunnable(() -> loadMessagesInternal(dialogId, mergeDialogId, loadInfo, count, max_id, offset_date, false, minDate, classGuid, load_type, dialog.top_message, 0, threadMessageId, loadIndex, first_unread, dialog.unread_count, last_date, queryFromServer, dialog.unread_mentions_count, false, processMessages, isTopic, null, 0L));\n"
                "                                }\n"
                "                            } else if (colgramHistoryFinished.get() && !colgramHistorySucceeded.get()) {\n"
                "                                Utilities.stageQueue.postRunnable(() -> loadMessagesInternal(dialogId, mergeDialogId, loadInfo, count, max_id, offset_date, false, minDate, classGuid, load_type, 0, 0, threadMessageId, loadIndex, first_unread, unread_count, last_date, queryFromServer, mentionsCount, false, processMessages, isTopic, null, 0L));\n"
                "                            }\n"
                "                        } else if (colgramHistoryFinished.get() && !colgramHistorySucceeded.get()) {\n"
                "                            // colgram-cg41-peer-dialogs-clear-thread\n"
                "                            colgramClearServerQueryCooldown(dialogId, threadMessageId);\n"
                "                            if (colgramFailureEmitted.compareAndSet(false, true)) {\n"
                "                                AndroidUtilities.runOnUIThread(() -> {\n"
                "                                    getNotificationCenter().postNotificationName(NotificationCenter.loadingMessagesFailed, classGuid, peerReq, error);\n"
                "                                });\n"
                "                            }\n"
                "                        }\n"
                "                    });\n"
                "                    getConnectionsManager().bindRequestToGuid(colgramPeerDialogsReqId, classGuid);\n"
                "                }"
            ),
        ],
        (
            "                    // colgram-cg36-peer-dialogs-bind-and-clear\n"
            "                    // colgram-cg46-peer-dialogs-failfast-flags\n"
            "                    if (inputPeer instanceof TLRPC.TL_inputPeerChannel && ((TLRPC.TL_inputPeerChannel) inputPeer).access_hash == 0 && dialogId < 0) {\n"
            "                        TLRPC.Chat colgramDbPeerCh = getMessagesStorage().getChatSync(-dialogId);\n"
            "                        if (colgramDbPeerCh != null && !colgramDbPeerCh.min && colgramDbPeerCh.access_hash != 0) {\n"
            "                            putChat(colgramDbPeerCh, true);\n"
            "                            ((TLRPC.TL_inputPeerChannel) inputPeer).access_hash = colgramDbPeerCh.access_hash;\n"
            "                        }\n"
            "                    }\n"
            "                    if (!(inputPeer instanceof TLRPC.TL_inputPeerChannel && ((TLRPC.TL_inputPeerChannel) inputPeer).access_hash == 0)) {\n"
            "                        int colgramPeerDialogsReqId = getConnectionsManager().sendRequest(peerReq, (response, error) -> {\n"
            "                            if (response != null) {\n"
            "                                TLRPC.TL_messages_peerDialogs res = (TLRPC.TL_messages_peerDialogs) response;\n"
            "                                if (!res.dialogs.isEmpty()) {\n"
            "                                    TLRPC.Dialog dialog = res.dialogs.get(0);\n"
            "                                    colgramPeerDialogRef.set(dialog);\n"
            "                                    dialogs_read_inbox_max.put(dialogId, dialog.read_inbox_max_id);\n"
            "                                    dialogs_read_outbox_max.put(dialogId, dialog.read_outbox_max_id);\n\n"
            "                                    if (dialog.top_message != 0) {\n"
            "                                        TLRPC.TL_messages_dialogs dialogs = new TLRPC.TL_messages_dialogs();\n"
            "                                        dialogs.chats = res.chats;\n"
            "                                        dialogs.users = res.users;\n"
            "                                        dialogs.dialogs = res.dialogs;\n"
            "                                        dialogs.messages = res.messages;\n"
            "                                        getMessagesStorage().putDialogs(dialogs, 2);\n"
            "                                    }\n\n"
            "                                    if (colgramHistoryFinished.get() && (!colgramHistorySucceeded.get() || (load_type == LOAD_FROM_UNREAD && max_id == 0 && dialog.top_message > 0 && dialog.top_message > colgramHistoryTopMsgId.get()))) {\n"
            "                                        Utilities.stageQueue.postRunnable(() -> loadMessagesInternal(dialogId, mergeDialogId, loadInfo, count, max_id, offset_date, false, minDate, classGuid, load_type, dialog.top_message, 0, threadMessageId, loadIndex, first_unread, dialog.unread_count, last_date, queryFromServer, dialog.unread_mentions_count, false, processMessages, isTopic, null, 0L));\n"
            "                                    }\n"
            "                                } else if (colgramHistoryFinished.get() && !colgramHistorySucceeded.get()) {\n"
            "                                    Utilities.stageQueue.postRunnable(() -> loadMessagesInternal(dialogId, mergeDialogId, loadInfo, count, max_id, offset_date, false, minDate, classGuid, load_type, 0, 0, threadMessageId, loadIndex, first_unread, unread_count, last_date, queryFromServer, mentionsCount, false, processMessages, isTopic, null, 0L));\n"
            "                                }\n"
            "                            } else if (colgramHistoryFinished.get() && !colgramHistorySucceeded.get()) {\n"
            "                                // colgram-cg41-peer-dialogs-clear-thread\n"
            "                                colgramClearServerQueryCooldown(dialogId, threadMessageId);\n"
            "                                if (colgramFailureEmitted.compareAndSet(false, true)) {\n"
            "                                    AndroidUtilities.runOnUIThread(() -> {\n"
            "                                        getNotificationCenter().postNotificationName(NotificationCenter.loadingMessagesFailed, classGuid, peerReq, error);\n"
            "                                    });\n"
            "                                }\n"
            "                            }\n"
            "                        // colgram-cg47-seal-no-dnw-floodwait\n"
            "                        }, ConnectionsManager.RequestFlagFailOnServerErrors);\n"
            "                        getConnectionsManager().bindRequestToGuid(colgramPeerDialogsReqId, classGuid);\n"
            "                    }\n"
            "                }"
        ),
        "MessagesController add fail-fast flags and zero-access_hash guard to getPeerDialogs (CG46+CG47)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-peer-dialogs-failfast-flags",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();\n"
                "                req.peer = getInputPeer(dialogId);"
            ),
        ],
        (
            "                // colgram-cg46-gethistory-no-zero-accesshash\n"
            "                TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();\n"
            "                req.peer = getInputPeer(dialogId);\n"
            "                if (req.peer instanceof TLRPC.TL_inputPeerChannel && ((TLRPC.TL_inputPeerChannel) req.peer).access_hash == 0 && dialogId < 0) {\n"
            "                    TLRPC.Chat colgramDbHistCh = getMessagesStorage().getChatSync(-dialogId);\n"
            "                    if (colgramDbHistCh != null && !colgramDbHistCh.min && colgramDbHistCh.access_hash != 0) {\n"
            "                        putChat(colgramDbHistCh, true);\n"
            "                        req.peer = getInputPeer(dialogId);\n"
            "                    }\n"
            "                    if (req.peer instanceof TLRPC.TL_inputPeerChannel && ((TLRPC.TL_inputPeerChannel) req.peer).access_hash == 0) {\n"
            "                        colgramClearServerQueryCooldown(dialogId, threadMessageId);\n"
            "                        TLRPC.TL_error colgramHashErr = new TLRPC.TL_error();\n"
            "                        colgramHashErr.code = 400;\n"
            "                        colgramHashErr.text = \"CHANNEL_HASH_MISSING\";\n"
            "                        AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.loadingMessagesFailed, classGuid, req, colgramHashErr));\n"
            "                        return;\n"
            "                    }\n"
            "                }"
        ),
        "MessagesController never send TL_messages_getHistory with access_hash==0 (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-gethistory-no-zero-accesshash",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "//                req.hash = hash;\n"
                "                int reqId = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
                "                    if (response != null) {"
            ),
        ],
        (
            "//                req.hash = hash;\n"
            "                // colgram-cg46-gethistory-failfast-flags\n"
            "                int reqId = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "                    if (response != null) {"
        ),
        None,
    )
    # Attach RequestFlagFailOnServerErrors | RequestFlagDoNotWaitFloodWait to TL_messages_getHistory callback cleanly
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                        if (!colgramParallelPeerDialogs || colgramFailureEmitted.compareAndSet(false, true)) {\n"
                "                            AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.loadingMessagesFailed, classGuid, req, error));\n"
                "                        }\n"
                "                    }\n"
                "                }, ConnectionsManager.RequestFlagFailOnServerErrors | ConnectionsManager.RequestFlagDoNotWaitFloodWait);\n"
                "                getConnectionsManager().bindRequestToGuid(reqId, classGuid);"
            ),
            (
                "                        if (!colgramParallelPeerDialogs || colgramFailureEmitted.compareAndSet(false, true)) {\n"
                "                            AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.loadingMessagesFailed, classGuid, req, error));\n"
                "                        }\n"
                "                    }\n"
                "                });\n"
                "                getConnectionsManager().bindRequestToGuid(reqId, classGuid);"
            ),
        ],
        (
            "                        if (!colgramParallelPeerDialogs || colgramFailureEmitted.compareAndSet(false, true)) {\n"
            "                            AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.loadingMessagesFailed, classGuid, req, error));\n"
            "                        }\n"
            "                    }\n"
            "                }, ConnectionsManager.RequestFlagFailOnServerErrors);\n"
            "                getConnectionsManager().bindRequestToGuid(reqId, classGuid);"
        ),
        "MessagesController pass RequestFlagFailOnServerErrors on TL_messages_getHistory (CG46+CG47)",
        eol_patch_fn=eol_patch_fn,
        marker="}, ConnectionsManager.RequestFlagFailOnServerErrors);\n                getConnectionsManager().bindRequestToGuid(reqId, classGuid);",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                int reqId = getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {\n"
                "                    // colgram-cg46-check-can-open-chat-error-dismiss\n"
                "                    try {\n"
                "                        if (progressDialog != null) {\n"
                "                            progressDialog.dismiss();\n"
                "                        }\n"
                "                        if (progress != null) {\n"
                "                            progress.end();\n"
                "                        }\n"
                "                    } catch (Exception e) {\n"
                "                        FileLog.e(e);\n"
                "                    }\n"
                "                    fragment.setVisibleDialog(null);\n"
                "                    if (response != null) {\n"
                "                        TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;\n"
                "                        putUsers(res.users, false);\n"
                "                        putChats(res.chats, false);\n"
                "                        getMessagesStorage().putUsersAndChats(res.users, res.chats, true, true);\n"
                "                        fragment.presentFragment(new ChatActivity(bundle), true);\n"
                "                    } else if (fragment.getParentActivity() != null) {\n"
                "                        try {\n"
                "                            Bundle colgramFallbackArgs = new Bundle(bundle);\n"
                "                            colgramFallbackArgs.remove(\"message_id\");\n"
                "                            fragment.presentFragment(new ChatActivity(colgramFallbackArgs), false);\n"
                "                        } catch (Exception e) {\n"
                "                            FileLog.e(e);\n"
                "                        }\n"
                "                    }\n"
                "                }), ConnectionsManager.RequestFlagFailOnServerErrors | ConnectionsManager.RequestFlagDoNotWaitFloodWait);"
            ),
            (
                "                int reqId = getConnectionsManager().sendRequest(req, (response, error) -> {\n"
                "                    if (response != null) {\n"
                "                        AndroidUtilities.runOnUIThread(() -> {\n"
                "                            try {\n"
                "                                if (progressDialog != null) {\n"
                "                                    progressDialog.dismiss();\n"
                "                                }\n"
                "                                if (progress != null) {\n"
                "                                    progress.end();\n"
                "                                }\n"
                "                            } catch (Exception e) {\n"
                "                                FileLog.e(e);\n"
                "                            }\n"
                "                            TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;\n"
                "                            putUsers(res.users, false);\n"
                "                            putChats(res.chats, false);\n"
                "                            getMessagesStorage().putUsersAndChats(res.users, res.chats, true, true);\n"
                "                            fragment.presentFragment(new ChatActivity(bundle), true);\n"
                "                        });\n"
                "                    }\n"
                "                });"
            ),
        ],
        (
            "                int reqId = getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {\n"
            "                    // colgram-cg46-check-can-open-chat-error-dismiss\n"
            "                    // colgram-cg46-check-can-open-chat-safe-v2\n"
            "                    try {\n"
            "                        if (progressDialog != null) {\n"
            "                            progressDialog.dismiss();\n"
            "                        }\n"
            "                        if (progress != null) {\n"
            "                            progress.end();\n"
            "                        }\n"
            "                    } catch (Exception e) {\n"
            "                        FileLog.e(e);\n"
            "                    }\n"
            "                    if (progressDialog != null && fragment.getVisibleDialog() == progressDialog) {\n"
            "                        fragment.setVisibleDialog(null);\n"
            "                    }\n"
            "                    if (response != null) {\n"
            "                        TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;\n"
            "                        putUsers(res.users, false);\n"
            "                        putChats(res.chats, false);\n"
            "                        getMessagesStorage().putUsersAndChats(res.users, res.chats, true, true);\n"
            "                        if (!fragment.isFinished && fragment.getParentActivity() != null) {\n"
            "                            fragment.presentFragment(new ChatActivity(bundle), true);\n"
            "                        }\n"
            "                    } else if (!fragment.isFinished && fragment.getParentActivity() != null) {\n"
            "                        String colgramErrText = (error != null && error.text != null) ? error.text : \"\";\n"
            "                        boolean colgramTerminalAuthErr = \"CHANNEL_PRIVATE\".equals(colgramErrText)\n"
            "                                || \"USER_BANNED_IN_CHANNEL\".equals(colgramErrText)\n"
            "                                || \"CHANNEL_INVALID\".equals(colgramErrText)\n"
            "                                || \"CHANNEL_PUBLIC_GROUP_NA\".equals(colgramErrText)\n"
            "                                || \"INVITE_HASH_INVALID\".equals(colgramErrText)\n"
            "                                || \"INVITE_HASH_EXPIRED\".equals(colgramErrText)\n"
            "                                || \"PEER_ID_INVALID\".equals(colgramErrText);\n"
            "                        if (!colgramTerminalAuthErr) {\n"
            "                            try {\n"
            "                                Bundle colgramFallbackArgs = new Bundle(bundle);\n"
            "                                colgramFallbackArgs.remove(\"message_id\");\n"
            "                                fragment.presentFragment(new ChatActivity(colgramFallbackArgs), false);\n"
            "                            } catch (Exception e) {\n"
            "                                FileLog.e(e);\n"
            "                            }\n"
            "                        }\n"
            "                    }\n"
            "                }), ConnectionsManager.RequestFlagFailOnServerErrors | ConnectionsManager.RequestFlagDoNotWaitFloodWait);"
        ),
        "MessagesController checkCanOpenChat guard isFinished, visibleDialog identity, and terminal auth errors (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-check-can-open-chat-safe-v2",
    )
    return changed


def _patch_cg46_notifications_controller(repo_path: str, eol_patch_fn=None) -> bool:
    """CG46: Bypass +1s/+3s notification delay when screen is ON or app active."""
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "NotificationsController.java"
    )
    if not os.path.exists(path):
        return False
    changed = False
    changed |= _patch_eol_variants(
        path,
        [
            (
                "    private void scheduleNotificationDelay(boolean onlineReason) {\n"
                "        if (!isAccountNotificationAllowed()) {\n"
                "            delayedPushMessages.clear();\n"
                "            hideNotificationsInternal();\n"
                "            return;\n"
                "        }"
            ),
        ],
        (
            "    private void scheduleNotificationDelay(boolean onlineReason) {\n"
            "        if (!isAccountNotificationAllowed()) {\n"
            "            delayedPushMessages.clear();\n"
            "            hideNotificationsInternal();\n"
            "            return;\n"
            "        }\n"
            "        // colgram-cg46-instant-notification-bypass\n"
            "        if (ApplicationLoader.isScreenOn || !ApplicationLoader.mainInterfacePaused || org.colgram.core.ColgramUiBridge.isForegroundOrLaunching()) {\n"
            "            delayedPushMessages.clear();\n"
            "            showOrUpdateNotification(notifyCheck);\n"
            "            return;\n"
            "        }"
        ),
        "NotificationsController bypass 1s/3s scheduleNotificationDelay when screen ON or app active (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-instant-notification-bypass",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                } else if (!notifyCheck) {\n"
                "                    delayedPushMessages.clear();\n"
                "                    showOrUpdateNotification(notifyCheck);\n"
                "                } else {\n"
                "                    scheduleNotificationDelay(lastOnlineFromOtherDevice > getConnectionsManager().getCurrentTime());\n"
                "                }"
            ),
        ],
        (
            "                } else if (!notifyCheck || ApplicationLoader.isScreenOn || !ApplicationLoader.mainInterfacePaused || org.colgram.core.ColgramUiBridge.isForegroundOrLaunching()) {\n"
            "                    delayedPushMessages.clear();\n"
            "                    showOrUpdateNotification(notifyCheck);\n"
            "                } else {\n"
            "                    scheduleNotificationDelay(lastOnlineFromOtherDevice > getConnectionsManager().getCurrentTime());\n"
            "                }"
        ),
        "NotificationsController direct showOrUpdateNotification fast-path on processNewMessages when active (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="} else if (!notifyCheck || ApplicationLoader.isScreenOn || !ApplicationLoader.mainInterfacePaused",
    )
    return changed


def _patch_cg46_notification_center(repo_path: str, eol_patch_fn=None) -> bool:
    """CG46: Keep data-mutation events out of global allowDuringAnimation (rely on per-fragment alowedNotifications)."""
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "NotificationCenter.java"
    )
    if not os.path.exists(path):
        return False
    return _patch_eol_variants(
        path,
        [
            (
                "        // colgram-cg46-allow-transition-notifs\n"
                "        boolean allowDuringAnimation = id == startAllHeavyOperations || id == stopAllHeavyOperations || id == didReplacedPhotoInMemCache || id == closeChats || id == invalidateMotionBackground || id == needCheckSystemBarColors || id == messageReceivedByServer2 || id == didReceiveNewMessages || id == messagesDidLoad || id == updateInterfaces || id == chatInfoDidLoad || id == userInfoDidLoad || id == pinnedInfoDidLoad;"
            ),
            "        boolean allowDuringAnimation = id == startAllHeavyOperations || id == stopAllHeavyOperations || id == didReplacedPhotoInMemCache || id == closeChats || id == invalidateMotionBackground || id == needCheckSystemBarColors || id == messageReceivedByServer2;",
        ],
        (
            "        // colgram-cg46-scoped-transition-notifs\n"
            "        boolean allowDuringAnimation = id == startAllHeavyOperations || id == stopAllHeavyOperations || id == didReplacedPhotoInMemCache || id == closeChats || id == invalidateMotionBackground || id == needCheckSystemBarColors || id == messageReceivedByServer2;"
        ),
        "NotificationCenter keep data-mutation events out of global allowDuringAnimation (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-scoped-transition-notifs",
    )


def _patch_cg46_messages_storage(repo_path: str, eol_patch_fn=None) -> bool:
    """CG46: Fast-skip colgramPreFilterSpamMentions on non-mention/post/outgoing messages."""
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "MessagesStorage.java"
    )
    if not os.path.exists(path):
        return False
    return _patch_eol_variants(
        path,
        [
            (
                "            for (int a = 0, n = messages.size(); a < n; a++) {\n"
                "                TLRPC.Message m = messages.get(a);\n"
                "                if (m == null) {\n"
                "                    continue;\n"
                "                }\n"
                "                MessageObject.getDialogId(m);\n"
                "                ColgramNativeColemailerBridge.interceptIncomingSpamPing(currentAccount, m);\n"
                "            }"
            ),
        ],
        (
            "            // colgram-cg46-fast-spam-prefilter\n"
            "            for (int a = 0, n = messages.size(); a < n; a++) {\n"
            "                TLRPC.Message m = messages.get(a);\n"
            "                if (m == null || m.out || m.post) {\n"
            "                    continue;\n"
            "                }\n"
            "                MessageObject.getDialogId(m);\n"
            "                if (m.dialog_id >= 0L && !m.mentioned) {\n"
            "                    continue;\n"
            "                }\n"
            "                ColgramNativeColemailerBridge.interceptIncomingSpamPing(currentAccount, m);\n"
            "            }"
        ),
        "MessagesStorage fast-skip outgoing, channel post & unmentioned DM spam checks on storageQueue (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-fast-spam-prefilter",
    )


def _patch_cg46_chat_activity(repo_path: str, eol_patch_fn=None) -> bool:
    """CG46: ChatActivity transition allow-list, async channel hash resolution, healthy-RX 5s guard, aux RPC defer."""
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "ChatActivity.java"
    )
    if not os.path.exists(path):
        return False
    changed = False
    changed |= _patch_eol_variants(
        path,
        [
            (
                "            int[] alowedNotifications = new int[]{NotificationCenter.messagesDidLoad, NotificationCenter.chatInfoDidLoad, NotificationCenter.groupCallUpdated, NotificationCenter.dialogsNeedReload, NotificationCenter.scheduledMessagesUpdated,\n"
                "                    NotificationCenter.closeChats, NotificationCenter.botKeyboardDidLoad, NotificationCenter.userInfoDidLoad, NotificationCenter.pinnedInfoDidLoad, NotificationCenter.needDeleteDialog/*, NotificationCenter.botInfoDidLoad*/};"
            ),
        ],
        (
            "            // colgram-cg46-chat-allowed-notifs-init\n"
            "            int[] alowedNotifications = new int[]{NotificationCenter.didReceiveNewMessages, NotificationCenter.messagesDidLoad, NotificationCenter.updateInterfaces, NotificationCenter.chatInfoDidLoad, NotificationCenter.groupCallUpdated, NotificationCenter.dialogsNeedReload, NotificationCenter.scheduledMessagesUpdated,\n"
            "                    NotificationCenter.closeChats, NotificationCenter.botKeyboardDidLoad, NotificationCenter.userInfoDidLoad, NotificationCenter.pinnedInfoDidLoad, NotificationCenter.needDeleteDialog/*, NotificationCenter.botInfoDidLoad*/};"
        ),
        "ChatActivity include didReceiveNewMessages and updateInterfaces in open transition allowed notifications (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-chat-allowed-notifs-init",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "            if (transitionAnimationIndex == 0) {\n"
                "                alowedNotifications = new int[]{\n"
                "                        NotificationCenter.dialogsNeedReload, NotificationCenter.closeChats,\n"
                "                        NotificationCenter.botKeyboardDidLoad, NotificationCenter.needDeleteDialog,\n"
                "                        NotificationCenter.messagesDidLoad\n"
                "                };\n"
                "            } else {\n"
                "                alowedNotifications = new int[]{\n"
                "                        NotificationCenter.dialogsNeedReload, NotificationCenter.closeChats,\n"
                "                        NotificationCenter.botKeyboardDidLoad, NotificationCenter.needDeleteDialog\n"
                "                };\n"
                "            }"
            ),
        ],
        (
            "            // colgram-cg46-chat-transition-notifs\n"
            "            if (transitionAnimationIndex == 0) {\n"
            "                alowedNotifications = new int[]{\n"
            "                        NotificationCenter.dialogsNeedReload, NotificationCenter.closeChats,\n"
            "                        NotificationCenter.botKeyboardDidLoad, NotificationCenter.needDeleteDialog,\n"
            "                        NotificationCenter.didReceiveNewMessages, NotificationCenter.messagesDidLoad,\n"
            "                        NotificationCenter.updateInterfaces, NotificationCenter.chatInfoDidLoad,\n"
            "                        NotificationCenter.userInfoDidLoad, NotificationCenter.pinnedInfoDidLoad\n"
            "                };\n"
            "            } else {\n"
            "                alowedNotifications = new int[]{\n"
            "                        NotificationCenter.dialogsNeedReload, NotificationCenter.closeChats,\n"
            "                        NotificationCenter.botKeyboardDidLoad, NotificationCenter.needDeleteDialog,\n"
            "                        NotificationCenter.didReceiveNewMessages, NotificationCenter.messagesDidLoad,\n"
            "                        NotificationCenter.updateInterfaces, NotificationCenter.chatInfoDidLoad,\n"
            "                        NotificationCenter.userInfoDidLoad, NotificationCenter.pinnedInfoDidLoad\n"
            "                };\n"
            "            }"
        ),
        "ChatActivity allow all core live message/info notifications on fragment resume transition (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-chat-transition-notifs",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "    @Override\n"
                "    public void didReceivedNotification(int id, int account, final Object... args) {\n"
                "        if (id == NotificationCenter.messagesDidLoad) {"
            ),
        ],
        (
            "    @Override\n"
            "    public void didReceivedNotification(int id, int account, final Object... args) {\n"
            "        // colgram-cg46-chat-notif-detached-guard\n"
            "        if ((finishing || fragmentView == null) && (id == NotificationCenter.didReceiveNewMessages\n"
            "                || id == NotificationCenter.messagesDidLoad\n"
            "                || id == NotificationCenter.updateInterfaces\n"
            "                || id == NotificationCenter.chatInfoDidLoad\n"
            "                || id == NotificationCenter.userInfoDidLoad\n"
            "                || id == NotificationCenter.pinnedInfoDidLoad)) {\n"
            "            return;\n"
            "        }\n"
            "        if (id == NotificationCenter.messagesDidLoad) {"
        ),
        "ChatActivity guard per-fragment transition notifications against detached/finishing views (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-chat-notif-detached-guard",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                // colgram-cg46-safe-channel-resolve\n"
                "                final TLRPC.Chat colgramDisplayStub;\n"
                "                if (currentChat != null) {\n"
                "                    colgramDisplayStub = currentChat;\n"
                "                } else {\n"
                "                    final TLRPC.Dialog colgramChatDlg = getMessagesController().dialogs_dict.get(-chatId);\n"
                "                    final TLRPC.Chat colgramTemp;\n"
                "                    if (colgramChatDlg == null || colgramChatDlg.peer instanceof TLRPC.TL_peerChannel) {\n"
                "                        TLRPC.TL_channel colgramCh = new TLRPC.TL_channel();\n"
                "                        colgramCh.broadcast = true;\n"
                "                        colgramTemp = colgramCh;\n"
                "                    } else {\n"
                "                        colgramTemp = new TLRPC.TL_chat();\n"
                "                    }\n"
                "                    colgramTemp.id = chatId;\n"
                "                    colgramTemp.title = arguments.getString(\"colgram_channel_title\", \"\");\n"
                "                    if (!android.text.TextUtils.isEmpty(colgramPendingChannelUsername)) {\n"
                "                        colgramTemp.username = colgramPendingChannelUsername;\n"
                "                    }\n"
                "                    colgramDisplayStub = colgramTemp;\n"
                "                }"
            ),
        ],
        (
            "                // colgram-cg46-safe-channel-resolve\n"
            "                // colgram-cg46-news-ram-handoff\n"
            "                final ColgramNewsFeedActivity.OpenHandoff colgramHandoff = arguments.getBoolean(\"colgram_from_news_feed\", false)\n"
            "                        ? ColgramNewsFeedActivity.consumeOpenHandoff(currentAccount, chatId)\n"
            "                        : null;\n"
            "                if (colgramHandoff != null && colgramHandoff.previewMessage != null) {\n"
            "                    colgramNewsPreviewMessage = colgramHandoff.previewMessage;\n"
            "                }\n"
            "                final TLRPC.Chat colgramDisplayStub;\n"
            "                if (currentChat != null && (colgramHandoff == null || colgramHandoff.chat == null || currentChat.photo != null)) {\n"
            "                    colgramDisplayStub = currentChat;\n"
            "                } else if (colgramHandoff != null && colgramHandoff.chat != null && colgramHandoff.chat.id == chatId) {\n"
            "                    colgramDisplayStub = colgramHandoff.chat;\n"
            "                } else {\n"
            "                    final TLRPC.Dialog colgramChatDlg = getMessagesController().dialogs_dict.get(-chatId);\n"
            "                    final TLRPC.Chat colgramTemp;\n"
            "                    if (colgramChatDlg == null || colgramChatDlg.peer instanceof TLRPC.TL_peerChannel) {\n"
            "                        TLRPC.TL_channel colgramCh = new TLRPC.TL_channel();\n"
            "                        colgramCh.broadcast = true;\n"
            "                        colgramTemp = colgramCh;\n"
            "                    } else {\n"
            "                        colgramTemp = new TLRPC.TL_chat();\n"
            "                    }\n"
            "                    colgramTemp.id = chatId;\n"
            "                    colgramTemp.title = arguments.getString(\"colgram_channel_title\", \"\");\n"
            "                    if (!android.text.TextUtils.isEmpty(colgramPendingChannelUsername)) {\n"
            "                        colgramTemp.username = colgramPendingChannelUsername;\n"
            "                    }\n"
            "                    colgramDisplayStub = colgramTemp;\n"
            "                }"
        ),
        "ChatActivity consume bounded News Feed RAM handoff for Frame-0 avatar and preview text (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-news-ram-handoff",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "        progressView = new FrameLayout(context);\n"
                "        progressView.setVisibility(View.INVISIBLE);\n"
                "        contentView.addView(progressView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.TOP | Gravity.LEFT));"
            ),
        ],
        (
            "        progressView = new FrameLayout(context);\n"
            "        progressView.setVisibility(View.INVISIBLE);\n"
            "        contentView.addView(progressView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.TOP | Gravity.LEFT));\n"
            "        // colgram-cg46-news-preview-card\n"
            "        if (colgramNewsPreviewMessage != null && messages.isEmpty()\n"
            "                && colgramNewsPreviewMessage.messageText != null\n"
            "                && colgramNewsPreviewMessage.messageText.length() > 0) {\n"
            "            android.widget.LinearLayout colgramCard = new android.widget.LinearLayout(context);\n"
            "            colgramCard.setOrientation(android.widget.LinearLayout.VERTICAL);\n"
            "            colgramCard.setClickable(false);\n"
            "            colgramCard.setFocusable(false);\n"
            "            colgramCard.setPadding(dp(14), dp(10), dp(14), dp(10));\n"
            "            colgramCard.setBackground(Theme.createRoundRectDrawable(dp(14), Theme.getColor(Theme.key_chat_inBubble, themeDelegate)));\n"
            "            android.widget.TextView colgramPreviewTv = new android.widget.TextView(context);\n"
            "            colgramPreviewTv.setText(colgramNewsPreviewMessage.messageText);\n"
            "            colgramPreviewTv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 15);\n"
            "            colgramPreviewTv.setTextColor(Theme.getColor(Theme.key_chat_messageTextIn, themeDelegate));\n"
            "            colgramPreviewTv.setMaxLines(10);\n"
            "            colgramPreviewTv.setEllipsize(android.text.TextUtils.TruncateAt.END);\n"
            "            colgramCard.addView(colgramPreviewTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));\n"
            "            colgramNewsPreviewCard = colgramCard;\n"
            "            contentView.addView(colgramCard, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM | Gravity.LEFT, 12, 0, 12, 68));\n"
            "        }"
        ),
        "ChatActivity render News Feed RAM handoff preview text card on Frame 0 until real messages load (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-news-preview-card",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "            // colgram-cg46-defer-mode-scheduled\n"
                "            if ((chatMode == 0 || chatMode == MODE_SAVED && getSavedDialogId() == getUserConfig().getClientUserId()) && (!isThreadChat() || isTopic) && !colgramAwaitingChannelAccessHash) {\n"
                "                AndroidUtilities.runOnUIThread(() -> {\n"
                "                    if (finishing || getParentActivity() == null || colgramAwaitingChannelAccessHash) {\n"
                "                        return;\n"
                "                    }\n"
                "                    waitingForLoad.add(lastLoadIndex);\n"
                "                    getMessagesController().loadMessages(dialog_id, mergeDialogId, false, 1, 0, 0, true, 0, classGuid, 2, 0, MODE_SCHEDULED, chatMode == MODE_SAVED ? 0 : threadMessageId, replyMaxReadId, lastLoadIndex++, isTopic);\n"
                "                }, 150L);\n"
                "            }"
            ),
            (
                "            if ((chatMode == 0 || chatMode == MODE_SAVED && getSavedDialogId() == getUserConfig().getClientUserId()) && (!isThreadChat() || isTopic)) {\n"
                "                waitingForLoad.add(lastLoadIndex);\n"
                "                getMessagesController().loadMessages(dialog_id, mergeDialogId, false, 1, 0, 0, true, 0, classGuid, 2, 0, MODE_SCHEDULED, chatMode == MODE_SAVED ? 0 : threadMessageId, replyMaxReadId, lastLoadIndex++, isTopic);\n"
                "            }"
            ),
        ],
        (
            "            // colgram-cg46-defer-mode-scheduled\n"
            "            // colgram-cg46-defer-mode-scheduled-guard-v2\n"
            "            if ((chatMode == 0 || chatMode == MODE_SAVED && getSavedDialogId() == getUserConfig().getClientUserId()) && (!isThreadChat() || isTopic) && !colgramAwaitingChannelAccessHash) {\n"
            "                AndroidUtilities.runOnUIThread(() -> {\n"
            "                    if (finishing || getParentActivity() == null || fragmentView == null || dialog_id == 0 || colgramAwaitingChannelAccessHash) {\n"
            "                        return;\n"
            "                    }\n"
            "                    waitingForLoad.add(lastLoadIndex);\n"
            "                    getMessagesController().loadMessages(dialog_id, mergeDialogId, false, 1, 0, 0, true, 0, classGuid, 2, 0, MODE_SCHEDULED, chatMode == MODE_SAVED ? 0 : threadMessageId, replyMaxReadId, lastLoadIndex++, isTopic);\n"
            "                }, 150L);\n"
            "            }"
        ),
        "ChatActivity defer MODE_SCHEDULED probe with fragmentView/dialog_id/finishing guards (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-defer-mode-scheduled-guard-v2",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                if (!messages.isEmpty()) {\n"
                "                    colgramRetryHistoryOnConnect = false;\n"
                "                    colgramEmptyLoadRetryCount = 0;\n"
                "                    colgramShimmerStartElapsedMs = 0L;\n"
                "                    colgramCacheAroundServerDispatched = false;\n"
                "                    colgramCancelEmptyRetry();\n"
                "                } else if (!isCache && load_type == MessagesController.LOAD_AROUND_MESSAGE\n"
                "                        && startLoadFromMessageId != 0 && !colgramAroundFallbackTried\n"
                "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED)) {\n"
                "                    colgramAroundFallbackTried = true;\n"
                "                    startLoadFromMessageId = 0;\n"
                "                    showScrollToMessageError = false;\n"
                "                    endReached[0] = endReached[1] = false;\n"
                "                    forwardEndReached[0] = forwardEndReached[1] = false;\n"
                "                    loading = true;\n"
                "                    firstLoading = true;\n"
                "                    colgramDeferEmptyView = true;\n"
                "                    waitingForLoad.add(lastLoadIndex);\n"
                "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "                    getMessagesController().colgramClearServerQueryCooldown(dialog_id, threadMessageId);\n"
                "                    getMessagesController().loadMessages(dialog_id, mergeDialogId, loadInfo, initialMessagesSize, 0, 0, false, 0, classGuid, 2, 0, chatMode, threadMessageId, replyMaxReadId, lastLoadIndex++, isTopic);\n"
                "                    return;\n"
                "                }"
            ),
        ],
        (
            "                // colgram-cg46-around-empty-fallback\n"
            "                if (!messages.isEmpty()) {\n"
            "                    colgramRetryHistoryOnConnect = false;\n"
            "                    colgramEmptyLoadRetryCount = 0;\n"
            "                    colgramHealthyRxDeferCount = 0;\n"
            "                    colgramShimmerStartElapsedMs = 0L;\n"
            "                    colgramCacheAroundServerDispatched = false;\n"
            "                    colgramCancelEmptyRetry();\n"
            "                } else if (!isCache && (load_type == MessagesController.LOAD_AROUND_MESSAGE || loaded_max_id != 0)\n"
            "                        && startLoadFromMessageId != 0 && !colgramAroundFallbackTried\n"
            "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED)) {\n"
            "                    colgramAroundFallbackTried = true;\n"
            "                    startLoadFromMessageId = 0;\n"
            "                    needSelectFromMessageId = false;\n"
            "                    showScrollToMessageError = false;\n"
            "                    endReached[0] = endReached[1] = false;\n"
            "                    forwardEndReached[0] = forwardEndReached[1] = false;\n"
            "                    loading = true;\n"
            "                    firstLoading = true;\n"
            "                    colgramDeferEmptyView = true;\n"
            "                    waitingForLoad.add(lastLoadIndex);\n"
            "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
            "                    getMessagesController().colgramClearServerQueryCooldown(dialog_id, threadMessageId);\n"
            "                    getMessagesController().loadMessages(dialog_id, mergeDialogId, loadInfo, initialMessagesSize, 0, 0, false, 0, classGuid, 2, 0, chatMode, threadMessageId, replyMaxReadId, lastLoadIndex++, isTopic);\n"
            "                    return;\n"
            "                }"
        ),
        "ChatActivity fall back cleanly from missed News around-message load without premature empty view (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-around-empty-fallback",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                // colgram-cg36-transient-load-retry\n"
                "                // colgram-cg40-transient-load-retry-v2\n"
                "                // colgram-cg41-transient-load-clear-thread\n"
                "                TLRPC.TL_error colgramFailErr = (args.length > 2 && args[2] instanceof TLRPC.TL_error) ? (TLRPC.TL_error) args[2] : null;\n"
                "                TLRPC.User colgramMe = getUserConfig().getCurrentUser();"
            ),
        ],
        (
            "                // colgram-cg36-transient-load-retry\n"
            "                // colgram-cg40-transient-load-retry-v2\n"
            "                // colgram-cg41-transient-load-clear-thread\n"
            "                // colgram-cg46-failed-around-and-hash-recovery\n"
            "                TLRPC.TL_error colgramFailErr = (args.length > 2 && args[2] instanceof TLRPC.TL_error) ? (TLRPC.TL_error) args[2] : null;\n"
            "                if (colgramFailErr != null && \"CHANNEL_HASH_MISSING\".equals(colgramFailErr.text) && dialog_id < 0 && !forceHistoryEmpty) {\n"
            "                    waitingForLoad.clear();\n"
            "                    loading = true;\n"
            "                    firstLoading = true;\n"
            "                    colgramAwaitingChannelAccessHash = true;\n"
            "                    if (chatListView != null) {\n"
            "                        chatListView.setEmptyView(null);\n"
            "                    }\n"
            "                    if (emptyViewContainer != null) {\n"
            "                        emptyViewContainer.setVisibility(View.INVISIBLE);\n"
            "                    }\n"
            "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
            "                    colgramStartSafeChannelAccessResolve(-dialog_id);\n"
            "                    return;\n"
            "                }\n"
            "                if (colgramFailErr != null && startLoadFromMessageId != 0 && !colgramAroundFallbackTried\n"
            "                        && currentEncryptedChat == null && (chatMode == 0 || chatMode == MODE_SAVED)\n"
            "                        && (\"MSG_ID_INVALID\".equals(colgramFailErr.text) || \"MESSAGE_ID_INVALID\".equals(colgramFailErr.text))) {\n"
            "                    colgramAroundFallbackTried = true;\n"
            "                    startLoadFromMessageId = 0;\n"
            "                    needSelectFromMessageId = false;\n"
            "                    showScrollToMessageError = false;\n"
            "                    waitingForLoad.clear();\n"
            "                    loading = true;\n"
            "                    firstLoading = true;\n"
            "                    endReached[0] = endReached[1] = false;\n"
            "                    forwardEndReached[0] = forwardEndReached[1] = false;\n"
            "                    if (chatListView != null) {\n"
            "                        chatListView.setEmptyView(null);\n"
            "                    }\n"
            "                    if (emptyViewContainer != null) {\n"
            "                        emptyViewContainer.setVisibility(View.INVISIBLE);\n"
            "                    }\n"
            "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
            "                    getMessagesController().colgramClearServerQueryCooldown(dialog_id, threadMessageId);\n"
            "                    firstLoadMessages();\n"
            "                    return;\n"
            "                }\n"
            "                TLRPC.User colgramMe = getUserConfig().getCurrentUser();"
        ),
        "ChatActivity recover CHANNEL_HASH_MISSING and MSG_ID_INVALID cleanly in loadingMessagesFailed (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-failed-around-and-hash-recovery",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                // colgram-cg46-around-empty-fallback\n"
                "                if (!messages.isEmpty()) {\n"
                "                    colgramRetryHistoryOnConnect = false;\n"
                "                    colgramEmptyLoadRetryCount = 0;\n"
                "                    colgramHealthyRxDeferCount = 0;\n"
                "                    colgramShimmerStartElapsedMs = 0L;\n"
                "                    colgramCacheAroundServerDispatched = false;\n"
                "                    colgramCancelEmptyRetry();\n"
                "                }"
            ),
        ],
        (
            "                // colgram-cg46-around-empty-fallback\n"
            "                // colgram-cg46-hide-preview-on-messages\n"
            "                if (!messages.isEmpty()) {\n"
            "                    colgramRetryHistoryOnConnect = false;\n"
            "                    colgramEmptyLoadRetryCount = 0;\n"
            "                    colgramHealthyRxDeferCount = 0;\n"
            "                    colgramShimmerStartElapsedMs = 0L;\n"
            "                    colgramCacheAroundServerDispatched = false;\n"
            "                    colgramCancelEmptyRetry();\n"
            "                    colgramHideNewsPreviewCard();\n"
            "                }"
        ),
        "ChatActivity dismiss News preview card as soon as messages arrive (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-hide-preview-on-messages",
    )
    changed |= _patch_eol_variants(
        path,
        [
            (
                "                if (colgramFailErr != null && \"CHANNEL_HASH_MISSING\".equals(colgramFailErr.text) && dialog_id < 0 && !forceHistoryEmpty) {\n"
                "                    waitingForLoad.clear();\n"
                "                    loading = true;\n"
                "                    firstLoading = true;\n"
                "                    colgramAwaitingChannelAccessHash = true;\n"
                "                    if (chatListView != null) {\n"
                "                        chatListView.setEmptyView(null);\n"
                "                    }\n"
                "                    if (emptyViewContainer != null) {\n"
                "                        emptyViewContainer.setVisibility(View.INVISIBLE);\n"
                "                    }\n"
                "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "                    colgramStartSafeChannelAccessResolve(-dialog_id);\n"
                "                    return;\n"
                "                }"
            ),
        ],
        (
            "                if (colgramFailErr != null && \"CHANNEL_HASH_MISSING\".equals(colgramFailErr.text) && dialog_id < 0 && !forceHistoryEmpty) {\n"
            "                    // colgram-cg46-force-net-hash-missing\n"
            "                    waitingForLoad.clear();\n"
            "                    loading = true;\n"
            "                    firstLoading = true;\n"
            "                    colgramAwaitingChannelAccessHash = true;\n"
            "                    colgramForceNetworkResolve = true;\n"
            "                    colgramChannelResolveRetryCount = 0;\n"
            "                    colgramChannelResolveInFlight = false;\n"
            "                    colgramChannelResolveGen++;\n"
            "                    if (chatListView != null) {\n"
            "                        chatListView.setEmptyView(null);\n"
            "                    }\n"
            "                    if (emptyViewContainer != null) {\n"
            "                        emptyViewContainer.setVisibility(View.INVISIBLE);\n"
            "                    }\n"
            "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
            "                    colgramStartSafeChannelAccessResolve(-dialog_id);\n"
            "                    return;\n"
            "                }"
        ),
        "ChatActivity force 1-shot network resolve on CHANNEL_HASH_MISSING (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-force-net-hash-missing",
    )
    _cg46_safe_resolve_new = (
        "    private void colgramStartSafeChannelAccessResolve(final long chatId) {\n"
        "        // colgram-cg46-safe-channel-resolve-helper\n"
        "        // colgram-cg46-safe-channel-resolve-v2\n"
        "        if (finishing || chatId == 0 || colgramChannelResolveInFlight) {\n"
        "            return;\n"
        "        }\n"
        "        colgramChannelResolveInFlight = true;\n"
        "        final int resolveGen = ++colgramChannelResolveGen;\n"
        "        final boolean forceNet = colgramForceNetworkResolve;\n"
        "        colgramForceNetworkResolve = false;\n"
        "        getMessagesStorage().getStorageQueue().postRunnable(() -> {\n"
        "            final TLRPC.Chat dbChat = getMessagesStorage().getChatSync(chatId);\n"
        "            AndroidUtilities.runOnUIThread(() -> {\n"
        "                if (finishing || resolveGen != colgramChannelResolveGen) {\n"
        "                    return;\n"
        "                }\n"
        "                if (!forceNet && dbChat != null && !dbChat.min && (!ChatObject.isChannel(dbChat) || dbChat.access_hash != 0)) {\n"
        "                    colgramChannelResolveInFlight = false;\n"
        "                    colgramFinishSafeChannelAccessResolve(dbChat);\n"
        "                    return;\n"
        "                }\n"
        "                colgramResolveChannelAccessHashFromNetwork(chatId, dbChat, resolveGen, forceNet);\n"
        "            });\n"
        "        });\n"
        "    }\n\n"
        "    private void colgramHandleTransientChannelResolveError(final long chatId, final int resolveGen) {\n"
        "        if (finishing || resolveGen != colgramChannelResolveGen) {\n"
        "            return;\n"
        "        }\n"
        "        int connState = ConnectionsManager.getInstance(currentAccount).getConnectionState();\n"
        "        if (connState == ConnectionsManager.ConnectionStateConnected && colgramChannelResolveRetryCount < 2) {\n"
        "            colgramChannelResolveRetryCount++;\n"
        "            colgramRetryChannelResolveOnConnect = false;\n"
        "            if (colgramChannelResolveRetryRunnable != null) {\n"
        "                AndroidUtilities.cancelRunOnUIThread(colgramChannelResolveRetryRunnable);\n"
        "            }\n"
        "            colgramChannelResolveRetryRunnable = () -> {\n"
        "                colgramChannelResolveRetryRunnable = null;\n"
        "                if (!finishing && colgramAwaitingChannelAccessHash && dialog_id == -chatId && resolveGen == colgramChannelResolveGen) {\n"
        "                    colgramStartSafeChannelAccessResolve(chatId);\n"
        "                }\n"
        "            };\n"
        "            AndroidUtilities.runOnUIThread(colgramChannelResolveRetryRunnable, 2_000L);\n"
        "        } else if (connState != ConnectionsManager.ConnectionStateConnected) {\n"
        "            colgramRetryChannelResolveOnConnect = true;\n"
        "        } else {\n"
        "            colgramRetryChannelResolveOnConnect = false;\n"
        "            colgramAwaitingChannelAccessHash = false;\n"
        "            colgramExitShimmerCap();\n"
        "        }\n"
        "    }\n\n"
        "    private void colgramResolveChannelAccessHashFromNetwork(final long chatId, final TLRPC.Chat dbChat, final int resolveGen, final boolean forceNet) {\n"
        "        if (finishing || chatId == 0 || resolveGen != colgramChannelResolveGen) {\n"
        "            return;\n"
        "        }\n"
        "        final String uname = !android.text.TextUtils.isEmpty(colgramPendingChannelUsername)\n"
        "                ? colgramPendingChannelUsername\n"
        "                : (dbChat != null && !android.text.TextUtils.isEmpty(dbChat.username) ? dbChat.username : null);\n"
        "        if (!android.text.TextUtils.isEmpty(uname)) {\n"
        "            TLRPC.TL_contacts_resolveUsername req = new TLRPC.TL_contacts_resolveUsername();\n"
        "            req.username = uname.startsWith(\"@\") ? uname.substring(1) : uname;\n"
        "            int reqId = getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {\n"
        "                if (resolveGen != colgramChannelResolveGen) {\n"
        "                    return;\n"
        "                }\n"
        "                colgramChannelResolveInFlight = false;\n"
        "                if (finishing) {\n"
        "                    return;\n"
        "                }\n"
        "                TLRPC.Chat resolved = null;\n"
        "                if (response instanceof TLRPC.TL_contacts_resolvedPeer) {\n"
        "                    TLRPC.TL_contacts_resolvedPeer res = (TLRPC.TL_contacts_resolvedPeer) response;\n"
        "                    getMessagesController().putUsers(res.users, false);\n"
        "                    getMessagesController().putChats(res.chats, false);\n"
        "                    getMessagesStorage().putUsersAndChats(res.users, res.chats, true, true);\n"
        "                    if (res.chats != null) {\n"
        "                        for (int a = 0; a < res.chats.size(); a++) {\n"
        "                            TLRPC.Chat c = res.chats.get(a);\n"
        "                            if (c != null && c.id == chatId && !c.min && c.access_hash != 0) {\n"
        "                                resolved = c;\n"
        "                                break;\n"
        "                            }\n"
        "                        }\n"
        "                    }\n"
        "                }\n"
        "                if (resolved == null && (!forceNet || response != null)) {\n"
        "                    TLRPC.Chat memChat = getMessagesController().getChat(chatId);\n"
        "                    if (memChat != null && !memChat.min && memChat.access_hash != 0) {\n"
        "                        resolved = memChat;\n"
        "                    }\n"
        "                }\n"
        "                if (resolved != null) {\n"
        "                    colgramChannelResolveRetryCount = 0;\n"
        "                    colgramFinishSafeChannelAccessResolve(resolved);\n"
        "                } else if (error != null && (\"USERNAME_NOT_OCCUPIED\".equals(error.text) || \"USERNAME_INVALID\".equals(error.text) || \"CHANNEL_PRIVATE\".equals(error.text))) {\n"
        "                    colgramAwaitingChannelAccessHash = false;\n"
        "                    colgramRetryChannelResolveOnConnect = false;\n"
        "                    colgramExitShimmerCap();\n"
        "                } else {\n"
        "                    colgramHandleTransientChannelResolveError(chatId, resolveGen);\n"
        "                }\n"
        "            }), ConnectionsManager.RequestFlagFailOnServerErrors | ConnectionsManager.RequestFlagDoNotWaitFloodWait);\n"
        "            getConnectionsManager().bindRequestToGuid(reqId, classGuid);\n"
        "            return;\n"
        "        }\n"
        "        TLRPC.Chat existing = dbChat != null ? dbChat : getMessagesController().getChat(chatId);\n"
        "        if (existing != null && existing.access_hash != 0) {\n"
        "            TLRPC.TL_channels_getChannels chReq = new TLRPC.TL_channels_getChannels();\n"
        "            TLRPC.TL_inputChannel inCh = new TLRPC.TL_inputChannel();\n"
        "            inCh.channel_id = chatId;\n"
        "            inCh.access_hash = existing.access_hash;\n"
        "            chReq.id.add(inCh);\n"
        "            int chReqId = getConnectionsManager().sendRequest(chReq, (response, error) -> AndroidUtilities.runOnUIThread(() -> {\n"
        "                if (resolveGen != colgramChannelResolveGen) {\n"
        "                    return;\n"
        "                }\n"
        "                colgramChannelResolveInFlight = false;\n"
        "                if (finishing) {\n"
        "                    return;\n"
        "                }\n"
        "                TLRPC.Chat resolved = null;\n"
        "                if (response instanceof TLRPC.messages_Chats) {\n"
        "                    TLRPC.messages_Chats res = (TLRPC.messages_Chats) response;\n"
        "                    getMessagesController().putChats(res.chats, false);\n"
        "                    getMessagesStorage().putUsersAndChats(null, res.chats, true, true);\n"
        "                    for (int a = 0; a < res.chats.size(); a++) {\n"
        "                        TLRPC.Chat c = res.chats.get(a);\n"
        "                        if (c != null && c.id == chatId && !c.min && c.access_hash != 0) {\n"
        "                            resolved = c;\n"
        "                            break;\n"
        "                        }\n"
        "                    }\n"
        "                }\n"
        "                if (resolved != null) {\n"
        "                    colgramChannelResolveRetryCount = 0;\n"
        "                    colgramFinishSafeChannelAccessResolve(resolved);\n"
        "                } else if (error != null && (\"CHANNEL_INVALID\".equals(error.text) || \"CHANNEL_PRIVATE\".equals(error.text))) {\n"
        "                    colgramAwaitingChannelAccessHash = false;\n"
        "                    colgramRetryChannelResolveOnConnect = false;\n"
        "                    colgramExitShimmerCap();\n"
        "                } else {\n"
        "                    colgramHandleTransientChannelResolveError(chatId, resolveGen);\n"
        "                }\n"
        "            }), ConnectionsManager.RequestFlagFailOnServerErrors | ConnectionsManager.RequestFlagDoNotWaitFloodWait);\n"
        "            getConnectionsManager().bindRequestToGuid(chReqId, classGuid);\n"
        "            return;\n"
        "        }\n"
        "        if (existing != null && existing.fromMessageDialogId != 0 && existing.fromMessageId != 0) {\n"
        "            TLRPC.TL_messages_getPeerDialogs pdReq = new TLRPC.TL_messages_getPeerDialogs();\n"
        "            TLRPC.TL_inputDialogPeer idp = new TLRPC.TL_inputDialogPeer();\n"
        "            TLRPC.TL_inputPeerChannelFromMessage pfMsg = new TLRPC.TL_inputPeerChannelFromMessage();\n"
        "            pfMsg.channel_id = chatId;\n"
        "            pfMsg.peer = getMessagesController().getInputPeer(existing.fromMessageDialogId);\n"
        "            pfMsg.msg_id = existing.fromMessageId;\n"
        "            idp.peer = pfMsg;\n"
        "            pdReq.peers.add(idp);\n"
        "            int pdReqId = getConnectionsManager().sendRequest(pdReq, (response, error) -> AndroidUtilities.runOnUIThread(() -> {\n"
        "                if (resolveGen != colgramChannelResolveGen) {\n"
        "                    return;\n"
        "                }\n"
        "                colgramChannelResolveInFlight = false;\n"
        "                if (finishing) {\n"
        "                    return;\n"
        "                }\n"
        "                TLRPC.Chat resolved = null;\n"
        "                if (response instanceof TLRPC.TL_messages_peerDialogs) {\n"
        "                    TLRPC.TL_messages_peerDialogs res = (TLRPC.TL_messages_peerDialogs) response;\n"
        "                    getMessagesController().putUsers(res.users, false);\n"
        "                    getMessagesController().putChats(res.chats, false);\n"
        "                    getMessagesStorage().putUsersAndChats(res.users, res.chats, true, true);\n"
        "                    for (int a = 0; a < res.chats.size(); a++) {\n"
        "                        TLRPC.Chat c = res.chats.get(a);\n"
        "                        if (c != null && c.id == chatId && !c.min && c.access_hash != 0) {\n"
        "                            resolved = c;\n"
        "                            break;\n"
        "                        }\n"
        "                    }\n"
        "                }\n"
        "                if (resolved != null) {\n"
        "                    colgramChannelResolveRetryCount = 0;\n"
        "                    colgramFinishSafeChannelAccessResolve(resolved);\n"
        "                } else {\n"
        "                    colgramAwaitingChannelAccessHash = false;\n"
        "                    colgramRetryChannelResolveOnConnect = false;\n"
        "                    colgramExitShimmerCap();\n"
        "                }\n"
        "            }), ConnectionsManager.RequestFlagFailOnServerErrors | ConnectionsManager.RequestFlagDoNotWaitFloodWait);\n"
        "            getConnectionsManager().bindRequestToGuid(pdReqId, classGuid);\n"
        "            return;\n"
        "        }\n"
        "        if (resolveGen == colgramChannelResolveGen) {\n"
        "            colgramChannelResolveInFlight = false;\n"
        "        }\n"
        "        colgramAwaitingChannelAccessHash = false;\n"
        "        colgramRetryChannelResolveOnConnect = false;\n"
        "        // colgram-cg54-hash-missing-exit\n"
        "        colgramExitShimmerCap();\n"
        "    }\n\n"
        "    private void colgramFinishSafeChannelAccessResolve(final TLRPC.Chat resolved) {\n"
        "        if (finishing || resolved == null || dialog_id >= 0 || resolved.id != -dialog_id || (ChatObject.isChannel(resolved) && resolved.access_hash == 0)) {\n"
        "            return;\n"
        "        }\n"
        "        colgramAwaitingChannelAccessHash = false;\n"
        "        colgramRetryChannelResolveOnConnect = false;\n"
        "        colgramChannelResolveRetryCount = 0;\n"
        "        currentChat = resolved;\n"
        "        getMessagesController().putChat(resolved, true);\n"
        "        if (ChatObject.isChannel(resolved)) {\n"
        "            getMessagesController().startShortPoll(resolved, classGuid, false);\n"
        "        }\n"
        "        getMessagesStorage().loadChatInfo(resolved.id, ChatObject.isChannel(resolved), null, true, false, startLoadFromMessageId);\n"
        "        getNotificationCenter().postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_NAME | MessagesController.UPDATE_MASK_AVATAR | MessagesController.UPDATE_MASK_CHAT_MEMBERS | MessagesController.UPDATE_MASK_CHAT);\n"
        "        if (messages.isEmpty() && !forceHistoryEmpty) {\n"
        "            firstMessagesLoaded = false;\n"
        "            loading = true;\n"
        "            firstLoading = true;\n"
        "            first = true;\n"
        "            firstLoadMessages();\n"
        "        }\n"
        "    }"
    )
    _cg46_ca_raw, _cg46_ca_eol = _read_norm(path)
    if "// colgram-cg46-safe-channel-resolve-helper" in _cg46_ca_raw and "// colgram-cg46-safe-channel-resolve-v2" not in _cg46_ca_raw:
        _start = _cg46_ca_raw.find("    private void colgramStartSafeChannelAccessResolve(final long chatId) {")
        _end = _cg46_ca_raw.find("\n\n    public void firstLoadMessages() {", _start)
        if _start >= 0 and _end > _start:
            _next_ca = _cg46_ca_raw[:_start] + _cg46_safe_resolve_new + _cg46_ca_raw[_end:]
            changed |= _write_if_changed(path, _cg46_ca_raw, _next_ca, _cg46_ca_eol)
            print(" [+] Upgraded ChatActivity safe channel access_hash resolver to CG46 v2 (gen guard, forceNet, 2x 2s retry, id check)")
    changed |= _patch_eol_variants(
        path,
        [
            (
                "    public void firstLoadMessages() {"
            ),
        ],
        (
            _cg46_safe_resolve_new + "\n\n"
            "    public void firstLoadMessages() {\n"
            "        colgramHealthyRxDeferCount = 0;\n"
            "        if (colgramAwaitingChannelAccessHash) {\n"
            "            return;\n"
            "        }"
        ),
        "ChatActivity add safe async channel access_hash resolver v2 & guard firstLoadMessages against access_hash==0 (CG46)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg46-safe-channel-resolve-v2",
    )
    # CG54: upgrade v2 resolver no-path branch to colgramExitShimmerCap() (stop CHANNEL_HASH_MISSING infinite loop)
    _cg54_ca_now, _ = _read_norm(path)
    if "// colgram-cg46-safe-channel-resolve-v2" in _cg54_ca_now:
        changed |= _patch_eol_variants(
            path,
            [
                (
                    "        if (resolveGen == colgramChannelResolveGen) {\n"
                    "            colgramChannelResolveInFlight = false;\n"
                    "        }\n"
                    "        colgramAwaitingChannelAccessHash = false;\n"
                    "        colgramRetryChannelResolveOnConnect = false;\n"
                    "        if (messages.isEmpty() && !forceHistoryEmpty && getParentActivity() != null && fragmentView != null) {\n"
                    "            firstMessagesLoaded = false;\n"
                    "            firstLoadMessages();\n"
                    "        } else {\n"
                    "            colgramExitShimmerCap();\n"
                    "        }\n"
                    "    }"
                ),
            ],
            (
                "        if (resolveGen == colgramChannelResolveGen) {\n"
                "            colgramChannelResolveInFlight = false;\n"
                "        }\n"
                "        colgramAwaitingChannelAccessHash = false;\n"
                "        colgramRetryChannelResolveOnConnect = false;\n"
                "        // colgram-cg54-hash-missing-exit\n"
                "        colgramExitShimmerCap();\n"
                "    }"
            ),
            "ChatActivity exit shimmer cap instead of re-entering firstLoadMessages when no resolve path exists (CG54)",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg54-hash-missing-exit",
        )
    # CG54: bound CHANNEL_HASH_MISSING re-entry instead of resetting colgramChannelResolveRetryCount = 0
    if "// colgram-cg46-force-net-hash-missing" in _cg54_ca_now:
        changed |= _patch_eol_variants(
            path,
            [
                (
                    "                if (colgramFailErr != null && \"CHANNEL_HASH_MISSING\".equals(colgramFailErr.text) && dialog_id < 0 && !forceHistoryEmpty) {\n"
                    "                    // colgram-cg46-force-net-hash-missing\n"
                    "                    waitingForLoad.clear();\n"
                    "                    loading = true;\n"
                    "                    firstLoading = true;\n"
                    "                    colgramAwaitingChannelAccessHash = true;\n"
                    "                    colgramForceNetworkResolve = true;\n"
                    "                    colgramChannelResolveRetryCount = 0;\n"
                    "                    colgramChannelResolveInFlight = false;\n"
                    "                    colgramChannelResolveGen++;\n"
                    "                    if (chatListView != null) {\n"
                    "                        chatListView.setEmptyView(null);\n"
                    "                    }\n"
                    "                    if (emptyViewContainer != null) {\n"
                    "                        emptyViewContainer.setVisibility(View.INVISIBLE);\n"
                    "                    }\n"
                    "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                    "                    colgramStartSafeChannelAccessResolve(-dialog_id);\n"
                    "                    return;\n"
                    "                }"
                ),
            ],
            (
                "                TLRPC.Chat colgramHashChat = dialog_id < 0 ? getMessagesController().getChat(-dialog_id) : null;\n"
                "                boolean colgramHasResolvePath = !android.text.TextUtils.isEmpty(colgramPendingChannelUsername)\n"
                "                        || (colgramHashChat != null && (!android.text.TextUtils.isEmpty(colgramHashChat.username)\n"
                "                                || colgramHashChat.access_hash != 0\n"
                "                                || (colgramHashChat.fromMessageDialogId != 0 && colgramHashChat.fromMessageId != 0)));\n"
                "                if (colgramFailErr != null && \"CHANNEL_HASH_MISSING\".equals(colgramFailErr.text) && dialog_id < 0 && !forceHistoryEmpty\n"
                "                        && (colgramHasResolvePath || colgramChannelResolveRetryCount < 1)\n"
                "                        && colgramChannelResolveRetryCount < 2) {\n"
                "                    // colgram-cg46-force-net-hash-missing\n"
                "                    // colgram-cg54-hash-missing-bounded\n"
                "                    colgramChannelResolveRetryCount++;\n"
                "                    waitingForLoad.clear();\n"
                "                    loading = true;\n"
                "                    firstLoading = true;\n"
                "                    colgramAwaitingChannelAccessHash = true;\n"
                "                    colgramForceNetworkResolve = true;\n"
                "                    colgramChannelResolveInFlight = false;\n"
                "                    colgramChannelResolveGen++;\n"
                "                    if (chatListView != null) {\n"
                "                        chatListView.setEmptyView(null);\n"
                "                    }\n"
                "                    if (emptyViewContainer != null) {\n"
                "                        emptyViewContainer.setVisibility(View.INVISIBLE);\n"
                "                    }\n"
                "                    showProgressView(chatAdapter == null || chatAdapter.botInfoRow < 0);\n"
                "                    colgramStartSafeChannelAccessResolve(-dialog_id);\n"
                "                    return;\n"
                "                }\n"
                "                if (colgramFailErr != null && \"CHANNEL_HASH_MISSING\".equals(colgramFailErr.text) && dialog_id < 0 && !forceHistoryEmpty) {\n"
                "                    waitingForLoad.clear();\n"
                "                    colgramExitShimmerCap();\n"
                "                    return;\n"
                "                }"
            ),
            "ChatActivity bound CHANNEL_HASH_MISSING retry limit and resolve-path guard (CG54)",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg54-hash-missing-bounded",
        )
    # CG54: healthy-RX defer must kick empty history retry (up to 4 within 25s) and clear resolveInFlight before retry
    if "// colgram-cg46-shimmer-14s-cap" in _cg54_ca_now:
        changed |= _patch_eol_variants(
            path,
            [
                (
                    "                                colgramStartSafeChannelAccessResolve(-dialog_id);\n"
                    "                                if (colgramShimmerCapRunnable == null) {\n"
                    "                                    long colgramRemainResolveMs = Math.max(500L, 14_000L - colgramInnerElapsedMs);\n"
                    "                                    colgramShimmerCapRunnable = () -> {\n"
                    "                                        colgramShimmerCapRunnable = null;\n"
                    "                                        if (!finishing && firstLoading && messages.isEmpty()) {\n"
                    "                                            colgramAwaitingChannelAccessHash = false;\n"
                    "                                            colgramRetryChannelResolveOnConnect = false;\n"
                    "                                            colgramExitShimmerCap();\n"
                    "                                        }\n"
                    "                                    };\n"
                    "                                    AndroidUtilities.runOnUIThread(colgramShimmerCapRunnable, colgramRemainResolveMs);\n"
                    "                                }\n"
                    "                                return;\n"
                    "                            }\n"
                    "                            if (colgramCanRetry) {\n"
                    "                                colgramRetryHistoryOnConnect = true;\n"
                    "                            }\n"
                    "                            colgramExitShimmerCap();"
                ),
            ],
            (
                "                                // colgram-cg54-ninesec-kick-retry\n"
                "                                colgramChannelResolveGen++;\n"
                "                                colgramChannelResolveInFlight = false;\n"
                "                                colgramStartSafeChannelAccessResolve(-dialog_id);\n"
                "                                if (colgramShimmerCapRunnable == null) {\n"
                "                                    long colgramRemainResolveMs = Math.max(500L, 14_000L - colgramInnerElapsedMs);\n"
                "                                    colgramShimmerCapRunnable = () -> {\n"
                "                                        colgramShimmerCapRunnable = null;\n"
                "                                        if (!finishing && firstLoading && messages.isEmpty()) {\n"
                "                                            colgramAwaitingChannelAccessHash = false;\n"
                "                                            colgramRetryChannelResolveOnConnect = false;\n"
                "                                            colgramExitShimmerCap();\n"
                "                                        }\n"
                "                                    };\n"
                "                                    AndroidUtilities.runOnUIThread(colgramShimmerCapRunnable, colgramRemainResolveMs);\n"
                "                                }\n"
                "                                return;\n"
                "                            }\n"
                "                            if (!colgramAwaitingChannelAccessHash && colgramCanRetry && colgramEmptyLoadRetryCount < 4\n"
                "                                    && Math.max(0L, android.os.SystemClock.elapsedRealtime() - colgramShimmerStartElapsedMs) < 25_000L) {\n"
                "                                colgramEmptyLoadRetryCount++;\n"
                "                                colgramRetryHistoryOnConnect = true;\n"
                "                                colgramScheduleEmptyChatHistoryReload(true, true);\n"
                "                                return;\n"
                "                            }\n"
                "                            if (colgramCanRetry) {\n"
                "                                colgramRetryHistoryOnConnect = true;\n"
                "                            }\n"
                "                            colgramExitShimmerCap();"
            ),
            "ChatActivity kick empty chat reload before 10s shimmer exit and reset resolveInFlight on retry (CG54)",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg54-ninesec-kick-retry",
        )
    return changed


def _patch_cg46_post_cg29(repo_path: str, eol_patch_fn=None) -> bool:
    """CG46 post-CG29/attach-del: replace PRAGMA secure_delete = ON with OFF in MessagesStorage."""
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "MessagesStorage.java"
    )
    if not os.path.exists(path):
        return False
    raw, eol = _read_norm(path)
    target = 'database.executeFast("PRAGMA secure_delete = ON").stepThis().dispose();'
    if target not in raw:
        return False
    replacement = 'database.executeFast("PRAGMA secure_delete = OFF").stepThis().dispose(); // colgram-cg46-fast-sqlite-wal'
    updated = raw.replace(target, replacement)
    wrote = _write_if_changed(path, raw, updated, eol)
    if wrote:
        print(" [+] Replaced PRAGMA secure_delete = ON -> OFF in MessagesStorage.java (CG46)")
    return wrote


def apply_post_cg29(repo_path: str, eol_patch_fn=None) -> bool:
    """Apply MessagesController watchdog + MessagesStorage fast WAL upgrades after cg29_fixes_patches (CG41+CG43+CG46)."""
    changed = False
    changed |= _patch_messages_controller_post_cg29(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_cg46_post_cg29(repo_path, eol_patch_fn=eol_patch_fn)
    return changed


def apply_post_cg30(repo_path: str, eol_patch_fn=None) -> bool:
    """Apply CG46 NotificationsController instant-alert fast-path after cg30_account_notifications_patches."""
    changed = False
    changed |= _patch_cg46_notifications_controller(repo_path, eol_patch_fn=eol_patch_fn)
    return changed


def apply(repo_path: str, eol_patch_fn=None) -> bool:
    """Apply CG36..CG46 chat history load, incoming pipeline, MessagesStorage & tgnet FIFO patches idempotently."""
    changed = False
    changed |= _patch_messages_storage(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_cg46_messages_storage(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_messages_controller(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_cg46_messages_controller(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_media_data_controller(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_chat_activity(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_cg46_chat_activity(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_connections_manager(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_cg46_connections_manager(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_cg46_notification_center(repo_path, eol_patch_fn=eol_patch_fn)
    return changed
