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

    # 6. CG41: Eliminate 5-minute getDifference incoming-message sync blackout on transient network stalls
    #    (keep 5m lockout strictly for actual 401 auth errors or bots; use bounded short backoff for network stalls)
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
            ],
            (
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
                "                }"
            ),
            "MessagesController avoid 5m getDifference blackout on transient network stalls (CG41)",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg41-no-5m-diff-stall-blackout",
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

    # 8. CG43: Fast-unwedge silent getDifference stalls after 12s (instead of waiting 35s)
    #    when Main-DC has had zero RX within 8s, preserving CG33/CG41 stall counter & no-5m-blackout.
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
                "                }"
            ),
            "MessagesController.updateTimerProc fast-unwedge silent getDifference stalls after 12s (CG43)",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg43-fast-unwedge-getdiff-12s",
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
            ],
            (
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
                "    private int initialMessagesSize;"
            ),
            "ChatActivity add CG40/CG41/CG42 recovery & cache-around fallback fields",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg42-cache-around-field",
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
                "    }"
            ),
            "ChatActivity rotate classGuid, cancel storage tasks, reset historyPreloaded & drop stale msgId on forceReset reload (CG40+CG41+CG42)",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg42-force-reset-rotate-guid",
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
                "    private boolean colgramRetryHistoryOnConnect;\n"
                "    private boolean colgramAroundFallbackTried;\n"
                "    private boolean colgramCacheAroundServerDispatched;\n"
                "    private int colgramEmptyLoadRetryCount;\n"
                "    private long colgramShimmerStartElapsedMs;\n"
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
                "    }"
            ),
            "ChatActivity add empty-chat history load recovery helpers (CG36+CG40+CG41+CG42)",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg42-force-reset-rotate-guid",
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
        "ChatActivity.onFragmentCreate hydrate userInfo synchronously and queue firstLoadMessages before auxiliary user loads (CG43)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg43-history-first-user-chat",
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
        ],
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
        "ChatActivity 5s zombie-kick probe, silent-RX dead-session reap & 9s empty-exit guard in colgramNineSecRunnable (CG40+CG41+CG42+CG43)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg43-ninesec-5s-zombie-probe",
    )

    # 3. Clean up retry runnable in onFragmentDestroy
    changed |= _patch_eol_variants(
        path,
        [
            "    @Override\n"
            "    public void onFragmentDestroy() {\n"
            "        super.onFragmentDestroy();",
        ],
        (
            "    @Override\n"
            "    public void onFragmentDestroy() {\n"
            "        // colgram-cg36-destroy-cancel-retry\n"
            "        colgramCancelEmptyRetry();\n"
            "        colgramRetryHistoryOnConnect = false;\n"
            "        super.onFragmentDestroy();"
        ),
        "ChatActivity cancel pending empty-chat retry in onFragmentDestroy (CG36)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg36-destroy-cancel-retry",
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
                "                    getMessagesController().loadMessages(dialog_id, mergeDialogId, loadInfo, initialMessagesSize, 0, 0, false, 0, classGuid, 2, 0, chatMode, threadMessageId, replyMaxReadId, lastLoadIndex++, isTopic);\n"
                "                    return;\n"
                "                } else if (!isCache) {\n"
                "                    // colgram-cg41-clear-retry-confirmed-empty\n"
                "                    colgramRetryHistoryOnConnect = false;\n"
                "                    colgramEmptyLoadRetryCount = 0;\n"
                "                    colgramShimmerStartElapsedMs = 0L;\n"
                "                    colgramCancelEmptyRetry();\n"
                "                }\n"
                "                // colgram-cg40-defer-empty-no-shadow",
                "                    getMessagesController().loadMessages(dialog_id, mergeDialogId, loadInfo, initialMessagesSize, 0, 0, false, 0, classGuid, 2, 0, chatMode, threadMessageId, replyMaxReadId, lastLoadIndex++, isTopic);\n"
                "                    return;\n"
                "                }\n"
                "                // colgram-cg40-defer-empty-no-shadow",
            ],
            (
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
            "ChatActivity add defensive LOAD_AROUND_MESSAGE empty-cache server fallback and clear retry on confirmed empty (CG41+CG42)",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg42-cache-around-empty-fallback",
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
            "ChatActivity guard messagesDidLoad empty view on cache miss, clear retry on confirmed empty, and add LOAD_AROUND_MESSAGE fallback (CG36+CG39+CG40+CG41+CG42)",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg42-cache-around-empty-fallback",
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

    # 6. Upgrade NotificationCenter.didUpdateConnectionState to auto-retry empty uncached chats upon Connected
    changed |= _patch_eol_variants(
        path,
        [
            "        } else if (id == NotificationCenter.didUpdateConnectionState) {\n"
            "            int state = ConnectionsManager.getInstance(account).getConnectionState();\n"
            "        } else if (id == NotificationCenter.chatOnlineCountDidLoad) {",
        ],
        (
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
            "        } else if (id == NotificationCenter.chatOnlineCountDidLoad) {"
        ),
        "ChatActivity auto-retry empty chat history on ConnectionStateConnected (CG36)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg36-retry-on-connect",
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
        ],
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
        "ConnectionsManager include TL_messages_sendMedia while keeping TL_*_read* and history RPCs FIFO on stageQueue (CG40+CG42+CG43)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg43-instant-send-media",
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
        ],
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
        "ConnectionsManager set lastPauseTime only when calling native_pauseNetwork, deduplicate push enables & keep generic alive for active broadcasts in setAppPaused (CG42+CG43)",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg43-setapppaused-broadcast-safe-push",
    )

    return changed


def apply_post_cg29(repo_path: str, eol_patch_fn=None) -> bool:
    """Apply MessagesController watchdog upgrades that run right after cg29_fixes_patches (CG41+CG43)."""
    return _patch_messages_controller_post_cg29(repo_path, eol_patch_fn=eol_patch_fn)


def apply(repo_path: str, eol_patch_fn=None) -> bool:
    """Apply CG36+CG39+CG40+CG41+CG42+CG43 chat history load, RC-1 MessagesStorage & tgnet FIFO patches idempotently."""
    changed = False
    changed |= _patch_messages_storage(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_messages_controller(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_chat_activity(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_connections_manager(repo_path, eol_patch_fn=eol_patch_fn)
    return changed
