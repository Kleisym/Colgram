# -*- coding: utf-8 -*-
"""CG85: Fix reactions (heart) and replies/mentions (@) badges reappearing on chat re-entry.

Strictly 2-pass idempotent, EOL-preserving, pure-LF patch module applied after CG84.
Preserves all prior CG34/CG65/CG68/CG74/CG81/CG82/CG84 markers and method order.

Patches:
1. MessagesController.java:
   - Non-destructive colgramClampDialogLocalRead(d, allowClearCaughtUp) keyed on
     ColgramLocalReadStore.isDialogObjectClamped(d) / markDialogObjectClamped(d) so
     repeated clamps and putDialogsInternal never wipe local read state; keeps the
     1-arg colgramClampDialogLocalRead(d) right after colgramFlushPendingLocalReadsIfGhostOff().
   - Pass allowClearCaughtUp=false on cache/duplicate clamp call sites.
   - Optional Ghost-Off flush for pending reaction reads when auto-flush is enabled.
   - Fix uid=0 bug in markMentionMessageAsRead & markMessageContentAsRead for basic groups/DMs
     and persist local mention read BEFORE posting to storageQueue.
   - Persist topic mentions in markMentionsAsRead; mark ghostDlg clamped in markDialogAsRead.
   - Upgrade markReactionsAsRead & markPollVotesAsRead (topic support, top_message==0 support,
     empty-peer guard, affectedHistory pts sync, clear local state on server OK).
   - Clamp server reload counts in checkUnreadReactionsInternal2 & checkUnreadPollVotesInternal2.
   - Strip locally-read unread reactions in TL_updateMessageReactions & editingMessagesFinal
     and call onServerReactionRemoved when unread reactions disappear.
   - Apply local content/mention/reaction read state in processLoadedMessages (both !isCache
     and cache paths).
   - Fix getNextReactionMentionInternal: clear only reaction_mentions.state=0 (don't wipe
     messages_v2 unread flag before ChatActivity loads it) and skip locally-read reactions
     on server fallback.
2. MessagesStorage.java:
   - Fix markMentionMessageAsRead uid=0 fallback (colgramEffUid) and uncached-row decrement.
   - Add colgramMarkReactionMentionRowStateZero helper.
   - Non-destructive putDialogsInternal via isDialogObjectClamped / clampServerUnread*Count.
   - Restore local mention & reaction read state in both putMessagesInternal overloads and
     skip locally-read mentions in the mention-count increment loop.
   - Non-clearing clamps on SQLite loaders (getMessagesInternal, getDialogs, getDialogsByIds,
     loadTopics, etc.).
3. TopicsController.java:
   - Non-destructive colgramClampTopicLocalRead(chatId, topic, allowClearCaughtUp) clamping
     topic mentions, reactions, and poll votes.
4. ChatActivity.java:
   - Non-clearing initial clamps for reactionsMentionCount & pollVotesMentionCount.
   - Per-message local reaction read recording & partial-count persistence in
     updateMessagesVisiblePart and dialogsUnreadReactionsCounterChanged.
   - Fallback consumption via colgramPendingReactionJumpMsgId in scrollToMessageId &
     onBindViewHolder.
   - Handle already-visible unread mention when jumping via scrollToMessageId(found=true).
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
    targets: Sequence[str],
    replacement: str,
    label: str,
    marker: str = "",
    eol_patch_fn: Optional[Callable[[str, str, str, str], bool]] = None,
) -> bool:
    if not os.path.isfile(path):
        if eol_patch_fn is not None:
            return bool(eol_patch_fn(path, targets[0], replacement, label))
        raise FileNotFoundError(f"CG85 missing file for {label}: {path}")
    norm, eol = _read_norm(path)
    repl_n = replacement.replace("\r\n", "\n")
    marker_n = marker.replace("\r\n", "\n") if marker else ""
    if (marker_n and marker_n in norm) or (repl_n and repl_n in norm):
        return False
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    if _tlm.is_replacement_present(norm, repl_n):
        return False
    for tgt in targets:
        tgt_n = tgt.replace("\r\n", "\n")
        matched = _tlm.find_matching_anchor(norm, tgt_n, repl_n)
        if matched is not None:
            m_old, m_new = matched
            if eol_patch_fn is not None:
                return bool(eol_patch_fn(path, m_old, m_new, label))
            return _write_norm(path, norm.replace(m_old, m_new, 1), eol)
    if eol_patch_fn is not None:
        return bool(eol_patch_fn(path, targets[0].replace("\r\n", "\n"), repl_n, label))
    raise RuntimeError(f"CG85 missing anchor for {label} in {path}")


def _patch_messages_controller(msg_dir: str, eol_patch_fn) -> int:
    path = os.path.join(msg_dir, "MessagesController.java")
    changed = 0

    # 1. Also flush pending reaction reads when Ghost Read is turned OFF with auto-flush ON.
    changed += int(_patch_once(
        path,
        [
            "        if (!org.colgram.core.ColgramLocalReadStore.hasPendingWatermarks(ApplicationLoader.applicationContext, currentAccount)\n"
            "                && !org.colgram.core.ColgramLocalReadStore.hasPendingMentionReads(ApplicationLoader.applicationContext, currentAccount)) {\n"
            "            return;\n"
            "        }",
        ],
        "        if (!org.colgram.core.ColgramLocalReadStore.hasPendingWatermarks(ApplicationLoader.applicationContext, currentAccount)\n"
        "                && !org.colgram.core.ColgramLocalReadStore.hasPendingMentionReads(ApplicationLoader.applicationContext, currentAccount)\n"
        "                && !org.colgram.core.ColgramLocalReadStore.hasPendingReactionReads(ApplicationLoader.applicationContext, currentAccount)) { // COLGRAM_CG85_FLUSH_REACT_CHECK = 1\n"
        "            return;\n"
        "        }",
        "MessagesController.colgramFlushPendingLocalReadsIfGhostOff check pending reactions (CG85)",
        marker="COLGRAM_CG85_FLUSH_REACT_CHECK = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                            colgramMentionFlushRetryAfterMs.put(mdid, SystemClock.elapsedRealtime() + mDelayMs);\n"
            "                        }\n"
            "                    }\n"
            "                });\n"
            "            }\n"
            "        });\n"
            "    }\n\n"
            "    private void colgramClampDialogLocalRead(TLRPC.Dialog d) {",
        ],
        "                            colgramMentionFlushRetryAfterMs.put(mdid, SystemClock.elapsedRealtime() + mDelayMs);\n"
        "                        }\n"
        "                    }\n"
        "                });\n"
        "            }\n"
        "            // COLGRAM_CG85_FLUSH_REACTIONS = 1\n"
        "            java.util.Set<Long> colgramPendingReacts = org.colgram.core.ColgramLocalReadStore.getPendingReactionFlushDialogs(\n"
        "                    ApplicationLoader.applicationContext, currentAccount);\n"
        "            for (Long rdidObj : colgramPendingReacts) {\n"
        "                final long rdid = rdidObj != null ? rdidObj : 0L;\n"
        "                if (rdid == 0L || DialogObject.isEncryptedDialog(rdid)) {\n"
        "                    continue;\n"
        "                }\n"
        "                TLRPC.InputPeer rPeer = getInputPeer(rdid);\n"
        "                if (rPeer == null || rPeer instanceof TLRPC.TL_inputPeerEmpty) {\n"
        "                    continue;\n"
        "                }\n"
        "                TLRPC.TL_messages_readReactions rrReq = new TLRPC.TL_messages_readReactions();\n"
        "                rrReq.peer = rPeer;\n"
        "                getConnectionsManager().sendRequest(rrReq, (rResp, rErr) -> {\n"
        "                    if (rErr == null) {\n"
        "                        org.colgram.core.ColgramLocalReadStore.clearReactionsIfCaughtUp(\n"
        "                                ApplicationLoader.applicationContext, currentAccount, rdid, 0L, 0);\n"
        "                        if (rResp instanceof TLRPC.TL_messages_affectedHistory && ((TLRPC.TL_messages_affectedHistory) rResp).pts > 0) {\n"
        "                            final TLRPC.TL_messages_affectedHistory ah = (TLRPC.TL_messages_affectedHistory) rResp;\n"
        "                            Utilities.stageQueue.postRunnable(() -> processNewDifferenceParams(-1, ah.pts, -1, ah.pts_count));\n"
        "                        }\n"
        "                    } else {\n"
        "                        String rErrText = rErr.text != null ? rErr.text.toUpperCase(java.util.Locale.US) : \"\";\n"
        "                        if ((rErr.code == 400 || rErr.code == 403)\n"
        "                                && (rErrText.contains(\"CHANNEL_PRIVATE\") || rErrText.contains(\"PEER_ID_INVALID\")\n"
        "                                        || rErrText.contains(\"CHANNEL_INVALID\") || rErrText.contains(\"CHAT_ID_INVALID\")\n"
        "                                        || rErrText.contains(\"USER_ID_INVALID\") || rErrText.contains(\"USER_DEACTIVATED\"))) {\n"
        "                            org.colgram.core.ColgramLocalReadStore.clearReactionsIfCaughtUp(\n"
        "                                    ApplicationLoader.applicationContext, currentAccount, rdid, 0L, 0);\n"
        "                        }\n"
        "                    }\n"
        "                });\n"
        "            }\n"
        "        });\n"
        "    }\n\n"
        "    private void colgramClampDialogLocalRead(TLRPC.Dialog d) {",
        "MessagesController.colgramFlushPendingLocalReadsIfGhostOff flush reactions on ghost off (CG85)",
        marker="COLGRAM_CG85_FLUSH_REACTIONS = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    # 2. Non-destructive colgramClampDialogLocalRead (1-arg delegates to 2-arg immediately below).
    changed += int(_patch_once(
        path,
        [
            "    private void colgramClampDialogLocalRead(TLRPC.Dialog d) {\n"
            "        if (d == null || DialogObject.isEncryptedDialog(d.id) || DialogObject.isFolderDialogId(d.id)) {\n"
            "            return;\n"
            "        }\n"
            "        // COLGRAM_CG82_CLAMP_INIT_DIALOG_ID = 1\n"
            "        if (d.id == 0L && d.peer != null) {\n"
            "            DialogObject.initDialog(d);\n"
            "            if (DialogObject.isEncryptedDialog(d.id) || DialogObject.isFolderDialogId(d.id)) {\n"
            "                return;\n"
            "            }\n"
            "        }\n"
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
            "        }\n"
            "        // COLGRAM_CG82_RECORD_SERVER_MENTIONS = 1\n"
            "        if (d.id < 0L && d.unread_mentions_count > 0) {\n"
            "            ColgramNativeColemailerBridge.recordServerUnreadMentions(currentAccount, d.id, d.unread_mentions_count);\n"
            "        }\n"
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
            "        }\n"
            "    }",
        ],
        "    private void colgramClampDialogLocalRead(TLRPC.Dialog d) {\n"
        "        if (d == null || DialogObject.isEncryptedDialog(d.id) || DialogObject.isFolderDialogId(d.id)) {\n"
        "            return;\n"
        "        }\n"
        "        colgramClampDialogLocalRead(d, true);\n"
        "    }\n\n"
        "    private void colgramClampDialogLocalRead(TLRPC.Dialog d, boolean allowClearCaughtUp) {\n"
        "        // COLGRAM_CG85_DIALOG_CLAMP_NON_DESTRUCTIVE = 1\n"
        "        if (d == null || DialogObject.isEncryptedDialog(d.id) || DialogObject.isFolderDialogId(d.id)) {\n"
        "            return;\n"
        "        }\n"
        "        // COLGRAM_CG82_CLAMP_INIT_DIALOG_ID = 1\n"
        "        if (d.id == 0L && d.peer != null) {\n"
        "            DialogObject.initDialog(d);\n"
        "            if (DialogObject.isEncryptedDialog(d.id) || DialogObject.isFolderDialogId(d.id)) {\n"
        "                return;\n"
        "            }\n"
        "        }\n"
        "        final boolean colgramCanClear = allowClearCaughtUp && !org.colgram.core.ColgramLocalReadStore.isDialogObjectClamped(d);\n"
        "        // colgram-cg34-clamp-dialog-mentions\n"
        "        // colgram-cg74-clamp-dialog-full\n"
        "        boolean colgramGhostOn = org.colgram.core.ColgramConfig.isGhostReadEnabled();\n"
        "        boolean colgramGhostOnly = org.colgram.core.ColgramLocalReadStore.isGhostOnlyDialog(ApplicationLoader.applicationContext, currentAccount, d.id);\n"
        "        int localMax = org.colgram.core.ColgramLocalReadStore.getLocalReadMax(ApplicationLoader.applicationContext, currentAccount, d.id);\n"
        "        if (localMax > 0) {\n"
        "            if (d.read_inbox_max_id >= localMax) {\n"
        "                if (colgramCanClear) {\n"
        "                    org.colgram.core.ColgramLocalReadStore.clearIfCaughtUp(ApplicationLoader.applicationContext, currentAccount, d.id, d.read_inbox_max_id);\n"
        "                }\n"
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
        "        d.unread_reactions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadReactionsCount(\n"
        "                ApplicationLoader.applicationContext, currentAccount, d.id, 0L, d.unread_reactions_count, d.top_message, colgramCanClear);\n"
        "        d.unread_poll_votes_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadPollVotesCount(\n"
        "                ApplicationLoader.applicationContext, currentAccount, d.id, 0L, d.unread_poll_votes_count, d.top_message, colgramCanClear);\n"
        "        // COLGRAM_CG82_RECORD_SERVER_MENTIONS = 1\n"
        "        if (colgramCanClear && d.id < 0L && d.unread_mentions_count > 0) {\n"
        "            ColgramNativeColemailerBridge.recordServerUnreadMentions(currentAccount, d.id, d.unread_mentions_count);\n"
        "        }\n"
        "        if (d.unread_mentions_count <= 0) {\n"
        "            if (colgramCanClear) {\n"
        "                org.colgram.core.ColgramLocalReadStore.clearMentionsIfCaughtUp(ApplicationLoader.applicationContext, currentAccount, d.id, 0);\n"
        "            }\n"
        "        } else if (org.colgram.core.ColgramLocalReadStore.hasLocalMentionState(ApplicationLoader.applicationContext, currentAccount, d.id)) {\n"
        "            // COLGRAM_CG65_ANTIPING_CLAMP_MENTIONS_ALWAYS = 1\n"
        "            d.unread_mentions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
        "                    ApplicationLoader.applicationContext, currentAccount, d.id,\n"
        "                    d.unread_mentions_count, d.top_message, -1, true, colgramCanClear);\n"
        "            if (!colgramGhostOn) {\n"
        "                colgramFlushPendingLocalReadsIfGhostOff();\n"
        "            }\n"
        "        }\n"
        "        org.colgram.core.ColgramLocalReadStore.markDialogObjectClamped(d);\n"
        "    }",
        "MessagesController.colgramClampDialogLocalRead non-destructive identity guard (CG85)",
        marker="COLGRAM_CG85_DIALOG_CLAMP_NON_DESTRUCTIVE = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    # 3. Cache / duplicate call sites pass allowClearCaughtUp=false.
    changed += int(_patch_once(
        path,
        [
            "                                // COLGRAM_CG65_ANTIPING_MERGED_DLG_CLAMP = 1\n"
            "                                colgramClampDialogLocalRead(colgramMergedDlg);",
        ],
        "                                // COLGRAM_CG65_ANTIPING_MERGED_DLG_CLAMP = 1\n"
        "                                colgramClampDialogLocalRead(colgramMergedDlg, false); // COLGRAM_CG85_CLAMP_MERGED_NO_CLEAR = 1",
        "MessagesController.colgramParallelPeerDialogs merged dlg non-clearing clamp (CG85)",
        marker="COLGRAM_CG85_CLAMP_MERGED_NO_CLEAR = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                    colgramClampDialogLocalRead(value); // colgram-cg74-clamp-complete-reset",
        ],
        "                    colgramClampDialogLocalRead(value, false); // colgram-cg74-clamp-complete-reset COLGRAM_CG85_COMPLETE_RESET_NO_CLEAR = 1",
        "MessagesController.completeDialogsReset non-clearing clamp (CG85)",
        marker="COLGRAM_CG85_COMPLETE_RESET_NO_CLEAR = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                colgramClampDialogLocalRead(d);\n"
            "                new_dialogs_dict.put(d.id, d);\n\n"
            "                if (allowCheck && loadType == DIALOGS_LOAD_TYPE_CACHE",
        ],
        "                colgramClampDialogLocalRead(d, !isCacheLoad); // COLGRAM_CG85_LOADED_DLGS_CACHE_GUARD = 1\n"
        "                new_dialogs_dict.put(d.id, d);\n\n"
        "                if (allowCheck && loadType == DIALOGS_LOAD_TYPE_CACHE",
        "MessagesController.processLoadedDialogs gate clear on !isCacheLoad (CG85)",
        marker="COLGRAM_CG85_LOADED_DLGS_CACHE_GUARD = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                    ArrayList<MessageObject> newMsgs = new_dialogMessage.get(value.id);\n"
            "                    colgramClampDialogLocalRead(value);",
        ],
        "                    ArrayList<MessageObject> newMsgs = new_dialogMessage.get(value.id);\n"
        "                    colgramClampDialogLocalRead(value, false); // COLGRAM_CG85_LOADED_DLGS_UI_NO_CLEAR = 1",
        "MessagesController.processLoadedDialogs UI loop non-clearing clamp (CG85)",
        marker="COLGRAM_CG85_LOADED_DLGS_UI_NO_CLEAR = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                // colgram-cg34-process-dialogs-update-clamp\n"
            "                colgramClampDialogLocalRead(d);",
        ],
        "                // colgram-cg34-process-dialogs-update-clamp\n"
        "                colgramClampDialogLocalRead(d, !fromCache); // COLGRAM_CG85_DIALOGS_UPD_CACHE_GUARD = 1",
        "MessagesController.processDialogsUpdate gate clear on !fromCache (CG85)",
        marker="COLGRAM_CG85_DIALOGS_UPD_CACHE_GUARD = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    # 4. Mark ghostDlg clamped in markDialogAsRead.
    changed += int(_patch_once(
        path,
        [
            "                if (ghostDlg != null) {\n"
            "                    if (colgramEffMaxId > ghostDlg.read_inbox_max_id) {\n"
            "                        ghostDlg.read_inbox_max_id = colgramEffMaxId;\n"
            "                    }\n"
            "                    ghostDlg.unread_mark = false;\n"
            "                }",
        ],
        "                if (ghostDlg != null) {\n"
        "                    if (colgramEffMaxId > ghostDlg.read_inbox_max_id) {\n"
        "                        ghostDlg.read_inbox_max_id = colgramEffMaxId;\n"
        "                    }\n"
        "                    ghostDlg.unread_mark = false;\n"
        "                    org.colgram.core.ColgramLocalReadStore.markDialogObjectClamped(ghostDlg); // COLGRAM_CG85_MARK_GHOST_DLG_CLAMPED = 1\n"
        "                }",
        "MessagesController.markDialogAsRead mark ghostDlg clamped (CG85)",
        marker="COLGRAM_CG85_MARK_GHOST_DLG_CLAMPED = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    # 5. markMentionsAsRead: also persist topic mentions and mark dialog clamped.
    changed += int(_patch_once(
        path,
        [
            "            if (topicId == 0) {\n"
            "                TLRPC.Dialog md = dialogs_dict.get(dialogId);\n"
            "                if (md != null && md.top_message > 0) {\n"
            "                    org.colgram.core.ColgramLocalReadStore.recordAllMentionsRead(ApplicationLoader.applicationContext, currentAccount, dialogId, md.top_message);\n"
            "                } else if (colgramPreventRead && !colgramAllowSpamMentionClear) {\n"
            "                    org.colgram.core.ColgramLocalReadStore.recordAllMentionsRead(ApplicationLoader.applicationContext, currentAccount, dialogId, Integer.MAX_VALUE);\n"
            "                }\n"
            "            }",
        ],
        "            // COLGRAM_CG85_MARK_TOPIC_MENTIONS_LOCAL = 1\n"
        "            TLRPC.Dialog md = dialogs_dict.get(dialogId);\n"
        "            if (md != null) {\n"
        "                org.colgram.core.ColgramLocalReadStore.markDialogObjectClamped(md);\n"
        "            }\n"
        "            if (topicId == 0) {\n"
        "                if (md != null && md.top_message > 0) {\n"
        "                    org.colgram.core.ColgramLocalReadStore.recordAllMentionsRead(ApplicationLoader.applicationContext, currentAccount, dialogId, md.top_message);\n"
        "                } else if (colgramPreventRead && !colgramAllowSpamMentionClear) {\n"
        "                    org.colgram.core.ColgramLocalReadStore.recordAllMentionsRead(ApplicationLoader.applicationContext, currentAccount, dialogId, Integer.MAX_VALUE);\n"
        "                }\n"
        "            } else {\n"
        "                TLRPC.TL_forumTopic colgramMt = topicsController != null ? topicsController.findTopic(-dialogId, topicId) : null;\n"
        "                int colgramTTop = colgramMt != null && colgramMt.top_message > 0 ? colgramMt.top_message : Integer.MAX_VALUE;\n"
        "                org.colgram.core.ColgramLocalReadStore.recordLocalTopicMentionsRead(ApplicationLoader.applicationContext, currentAccount, dialogId, topicId, colgramTTop);\n"
        "                if (colgramMt != null) {\n"
        "                    org.colgram.core.ColgramLocalReadStore.markDialogObjectClamped(colgramMt);\n"
        "                }\n"
        "            }",
        "MessagesController.markMentionsAsRead persist topic mentions & clamp dialog (CG85)",
        marker="COLGRAM_CG85_MARK_TOPIC_MENTIONS_LOCAL = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    # 6. Fix uid=0 bug in markMessageContentAsRead and markMentionMessageAsRead + eliminate race!
    changed += int(_patch_once(
        path,
        [
            "        if (messageObject.messageOwner.mentioned) {\n"
            "            if (colgramGhostContent) {\n"
            "                org.colgram.core.ColgramLocalReadStore.recordLocalMentionRead(ApplicationLoader.applicationContext, currentAccount, dialogId, messageObject.getId());\n"
            "            }\n"
            "            getMessagesStorage().markMentionMessageAsRead(-messageObject.messageOwner.peer_id.channel_id, messageObject.getId(), messageObject.getDialogId());\n"
            "        }",
        ],
        "        if (messageObject.messageOwner.mentioned) {\n"
        "            // COLGRAM_CG85_CONTENT_MENTION_UID = 1\n"
        "            if (colgramGhostContent) {\n"
        "                org.colgram.core.ColgramLocalReadStore.recordLocalMentionRead(ApplicationLoader.applicationContext, currentAccount, dialogId, messageObject.getId());\n"
        "                TLRPC.Dialog colgramMd = dialogs_dict.get(dialogId);\n"
        "                if (colgramMd != null) {\n"
        "                    org.colgram.core.ColgramLocalReadStore.markDialogObjectClamped(colgramMd);\n"
        "                }\n"
        "            }\n"
        "            long colgramMentionUid = messageObject.messageOwner.peer_id != null && messageObject.messageOwner.peer_id.channel_id != 0\n"
        "                    ? -messageObject.messageOwner.peer_id.channel_id : dialogId;\n"
        "            getMessagesStorage().markMentionMessageAsRead(colgramMentionUid, messageObject.getId(), dialogId);\n"
        "        }",
        "MessagesController.markMessageContentAsRead fix uid=0 for basic groups/DMs (CG85)",
        marker="COLGRAM_CG85_CONTENT_MENTION_UID = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "    public void markMentionMessageAsRead(int mid, long channelId, long did) {\n"
            "        getMessagesStorage().markMentionMessageAsRead(-channelId, mid, did);\n"
            "        if (org.colgram.core.ColgramHookHandler.shouldPreventReadReceipt(did)) {\n"
            "            // colgram-cg34-persist-single-mention-read\n"
            "            org.colgram.core.ColgramLocalReadStore.recordLocalMentionRead(ApplicationLoader.applicationContext, currentAccount, did, mid);\n"
            "            return;\n"
            "        }",
        ],
        "    public void markMentionMessageAsRead(int mid, long channelId, long did) {\n"
        "        // COLGRAM_CG85_SINGLE_MENTION_UID_ORDER = 1\n"
        "        final boolean colgramGhostMention = org.colgram.core.ColgramHookHandler.shouldPreventReadReceipt(did);\n"
        "        if (colgramGhostMention) {\n"
        "            // colgram-cg34-persist-single-mention-read\n"
        "            org.colgram.core.ColgramLocalReadStore.recordLocalMentionRead(ApplicationLoader.applicationContext, currentAccount, did, mid);\n"
        "            TLRPC.Dialog colgramMd = dialogs_dict.get(did);\n"
        "            if (colgramMd != null) {\n"
        "                org.colgram.core.ColgramLocalReadStore.markDialogObjectClamped(colgramMd);\n"
        "            }\n"
        "        }\n"
        "        long colgramStorageUid = channelId != 0 ? -channelId : did;\n"
        "        getMessagesStorage().markMentionMessageAsRead(colgramStorageUid, mid, did);\n"
        "        if (colgramGhostMention) {\n"
        "            return;\n"
        "        }",
        "MessagesController.markMentionMessageAsRead record before storageQueue & fix uid=0 (CG85)",
        marker="COLGRAM_CG85_SINGLE_MENTION_UID_ORDER = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    # 7. Upgrade markReactionsAsRead & markPollVotesAsRead.
    changed += int(_patch_once(
        path,
        [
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
            "        }\n"
            "        TLRPC.TL_messages_readReactions req = new TLRPC.TL_messages_readReactions();\n"
            "        req.peer = getInputPeer(dialogId);\n\n"
            "        if (topicId != 0) {\n"
            "            if (isMonoForum(dialogId)) {\n"
            "                req.saved_peer_id = getInputPeer(topicId);\n"
            "                req.flags |= 2;\n"
            "            } else {\n"
            "                req.top_msg_id = (int) topicId;\n"
            "                req.flags |= 1;\n"
            "            }\n"
            "        }\n"
            "        getConnectionsManager().sendRequest(req, (response, error) -> {\n\n"
            "        });\n"
            "        NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.updateInterfaces, UPDATE_MASK_REACTIONS_READ);\n"
            "    }",
        ],
        "    public void markReactionsAsRead(long dialogId, long topicId) {\n"
        "        // colgram-cg74-ghost-reactions\n"
        "        // COLGRAM_CG85_MARK_REACTIONS = 1\n"
        "        int colgramReactTopMsg = 0;\n"
        "        int colgramPrevReactions = 0;\n"
        "        if (topicId == 0) {\n"
        "            TLRPC.Dialog dialog = dialogs_dict.get(dialogId);\n"
        "            if (dialog != null) {\n"
        "                colgramReactTopMsg = Math.max(0, dialog.top_message);\n"
        "                colgramPrevReactions = Math.max(0, dialog.unread_reactions_count);\n"
        "                dialog.unread_reactions_count = 0;\n"
        "                org.colgram.core.ColgramLocalReadStore.markDialogObjectClamped(dialog);\n"
        "            }\n"
        "            if (isForum(dialogId) || isMonoForumWithManageRights(dialogId)) {\n"
        "                topicsController.markAllReactionsAsRead(-dialogId);\n"
        "            }\n"
        "        } else {\n"
        "            TLRPC.TL_forumTopic colgramRt = topicsController != null ? topicsController.findTopic(-dialogId, topicId) : null;\n"
        "            if (colgramRt != null) {\n"
        "                colgramReactTopMsg = Math.max(0, colgramRt.top_message);\n"
        "                colgramPrevReactions = Math.max(0, colgramRt.unread_reactions_count);\n"
        "                org.colgram.core.ColgramLocalReadStore.markDialogObjectClamped(colgramRt);\n"
        "            }\n"
        "            topicsController.markAllReactionsAsRead(-dialogId, topicId);\n"
        "        }\n"
        "        getMessagesStorage().updateUnreadReactionsCount(dialogId, topicId, 0);\n"
        "        if (org.colgram.core.ColgramHookHandler.shouldPreventReadReceipt(dialogId)) {\n"
        "            int colgramNowSec = getConnectionsManager().getCurrentTime();\n"
        "            org.colgram.core.ColgramLocalReadStore.recordLocalReactionsCleared(\n"
        "                    ApplicationLoader.applicationContext, currentAccount, dialogId, topicId,\n"
        "                    colgramPrevReactions, colgramNowSec, colgramReactTopMsg);\n"
        "            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.updateInterfaces, UPDATE_MASK_REACTIONS_READ);\n"
        "            return;\n"
        "        }\n"
        "        TLRPC.TL_messages_readReactions req = new TLRPC.TL_messages_readReactions();\n"
        "        req.peer = getInputPeer(dialogId);\n"
        "        if (req.peer == null || req.peer instanceof TLRPC.TL_inputPeerEmpty) {\n"
        "            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.updateInterfaces, UPDATE_MASK_REACTIONS_READ);\n"
        "            return;\n"
        "        }\n\n"
        "        if (topicId != 0) {\n"
        "            if (isMonoForum(dialogId)) {\n"
        "                req.saved_peer_id = getInputPeer(topicId);\n"
        "                req.flags |= 2;\n"
        "            } else {\n"
        "                req.top_msg_id = (int) topicId;\n"
        "                req.flags |= 1;\n"
        "            }\n"
        "        }\n"
        "        getConnectionsManager().sendRequest(req, (response, error) -> {\n"
        "            if (error == null) {\n"
        "                org.colgram.core.ColgramLocalReadStore.clearReactionsIfCaughtUp(\n"
        "                        ApplicationLoader.applicationContext, currentAccount, dialogId, topicId, 0);\n"
        "                if (response instanceof TLRPC.TL_messages_affectedHistory) {\n"
        "                    final TLRPC.TL_messages_affectedHistory ah = (TLRPC.TL_messages_affectedHistory) response;\n"
        "                    if (ah.pts > 0) {\n"
        "                        Utilities.stageQueue.postRunnable(() -> processNewDifferenceParams(-1, ah.pts, -1, ah.pts_count));\n"
        "                    }\n"
        "                }\n"
        "            }\n"
        "        });\n"
        "        NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.updateInterfaces, UPDATE_MASK_REACTIONS_READ);\n"
        "    }",
        "MessagesController.markReactionsAsRead full local/topic/server sync (CG85)",
        marker="COLGRAM_CG85_MARK_REACTIONS = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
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
            "        }\n"
            "        TLRPC.TL_messages_readPollVotes req = new TLRPC.TL_messages_readPollVotes();\n"
            "        req.peer = getInputPeer(dialogId);\n\n"
            "        if (topicId != 0) {\n"
            "            if (isMonoForum(dialogId)) {\n"
            "                //req.saved_peer_id = getInputPeer(topicId);\n"
            "                //req.flags |= 2;\n"
            "            } else {\n"
            "                req.top_msg_id = (int) topicId;\n"
            "                req.flags |= 1;\n"
            "            }\n"
            "        }\n"
            "        getConnectionsManager().sendRequest(req, (response, error) -> {});\n"
            "        NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.updateInterfaces, UPDATE_MASK_REACTIONS_READ);\n"
            "    }",
        ],
        "    public void markPollVotesAsRead(long dialogId, long topicId) {\n"
        "        // colgram-cg74-ghost-poll-votes\n"
        "        // COLGRAM_CG85_MARK_POLL_VOTES = 1\n"
        "        int colgramPollTopMsg = 0;\n"
        "        int colgramPrevPolls = 0;\n"
        "        if (topicId == 0) {\n"
        "            TLRPC.Dialog dialog = dialogs_dict.get(dialogId);\n"
        "            if (dialog != null) {\n"
        "                colgramPollTopMsg = Math.max(0, dialog.top_message);\n"
        "                colgramPrevPolls = Math.max(0, dialog.unread_poll_votes_count);\n"
        "                dialog.unread_poll_votes_count = 0;\n"
        "                org.colgram.core.ColgramLocalReadStore.markDialogObjectClamped(dialog);\n"
        "            }\n"
        "            if (isForum(dialogId) || isMonoForumWithManageRights(dialogId)) {\n"
        "                topicsController.markAllPollVotesAsRead(-dialogId);\n"
        "            }\n"
        "        } else {\n"
        "            TLRPC.TL_forumTopic colgramPt = topicsController != null ? topicsController.findTopic(-dialogId, topicId) : null;\n"
        "            if (colgramPt != null) {\n"
        "                colgramPollTopMsg = Math.max(0, colgramPt.top_message);\n"
        "                colgramPrevPolls = Math.max(0, colgramPt.unread_poll_votes_count);\n"
        "                org.colgram.core.ColgramLocalReadStore.markDialogObjectClamped(colgramPt);\n"
        "            }\n"
        "            topicsController.markAllPollVotesAsRead(-dialogId, topicId);\n"
        "        }\n"
        "        getMessagesStorage().updateUnreadPollVotesCount(dialogId, topicId, 0);\n"
        "        if (org.colgram.core.ColgramHookHandler.shouldPreventReadReceipt(dialogId)) {\n"
        "            // colgram-ghost-read-poll-votes\n"
        "            org.colgram.core.ColgramLocalReadStore.recordLocalPollVotesCleared(\n"
        "                    ApplicationLoader.applicationContext, currentAccount, dialogId, topicId,\n"
        "                    colgramPrevPolls, colgramPollTopMsg);\n"
        "            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.updateInterfaces, UPDATE_MASK_REACTIONS_READ);\n"
        "            return;\n"
        "        }\n"
        "        TLRPC.TL_messages_readPollVotes req = new TLRPC.TL_messages_readPollVotes();\n"
        "        req.peer = getInputPeer(dialogId);\n"
        "        if (req.peer == null || req.peer instanceof TLRPC.TL_inputPeerEmpty) {\n"
        "            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.updateInterfaces, UPDATE_MASK_REACTIONS_READ);\n"
        "            return;\n"
        "        }\n\n"
        "        if (topicId != 0) {\n"
        "            if (isMonoForum(dialogId)) {\n"
        "                //req.saved_peer_id = getInputPeer(topicId);\n"
        "                //req.flags |= 2;\n"
        "            } else {\n"
        "                req.top_msg_id = (int) topicId;\n"
        "                req.flags |= 1;\n"
        "            }\n"
        "        }\n"
        "        getConnectionsManager().sendRequest(req, (response, error) -> {\n"
        "            if (error == null) {\n"
        "                org.colgram.core.ColgramLocalReadStore.clearPollVotesIfCaughtUp(\n"
        "                        ApplicationLoader.applicationContext, currentAccount, dialogId, topicId, 0);\n"
        "                if (response instanceof TLRPC.TL_messages_affectedHistory) {\n"
        "                    final TLRPC.TL_messages_affectedHistory ah = (TLRPC.TL_messages_affectedHistory) response;\n"
        "                    if (ah.pts > 0) {\n"
        "                        Utilities.stageQueue.postRunnable(() -> processNewDifferenceParams(-1, ah.pts, -1, ah.pts_count));\n"
        "                    }\n"
        "                }\n"
        "            }\n"
        "        });\n"
        "        NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.updateInterfaces, UPDATE_MASK_REACTIONS_READ);\n"
        "    }",
        "MessagesController.markPollVotesAsRead full local/topic/server sync (CG85)",
        marker="COLGRAM_CG85_MARK_POLL_VOTES = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    # 8. Clamp server reload counts in checkUnreadReactionsInternal2 & checkUnreadPollVotesInternal2.
    changed += int(_patch_once(
        path,
        [
            "                        int count = dialogs.dialogs.size() == 0 ? 0 : dialogs.dialogs.get(0).unread_reactions_count;\n"
            "                        AndroidUtilities.runOnUIThread(() -> {\n"
            "                            TLRPC.Dialog dialog = dialogs_dict.get(dialogId);\n"
            "                            if (dialog == null) {\n"
            "                                getMessagesStorage().updateDialogUnreadReactions(dialogId, 0, count, false);\n"
            "                                return;\n"
            "                            }\n"
            "                            dialog.unread_reactions_count = count;\n"
            "                            getMessagesStorage().updateUnreadReactionsCount(dialogId, topicId, count);\n"
            "                            getNotificationCenter().postNotificationName(NotificationCenter.dialogsUnreadReactionsCounterChanged, dialogId, topicId, count, newUnreadMessages);\n"
            "                        });",
        ],
        "                        int colgramRawR = dialogs.dialogs.size() == 0 ? 0 : dialogs.dialogs.get(0).unread_reactions_count;\n"
        "                        int colgramTopR = dialogs.dialogs.size() == 0 ? 0 : dialogs.dialogs.get(0).top_message;\n"
        "                        AndroidUtilities.runOnUIThread(() -> {\n"
        "                            // COLGRAM_CG85_CLAMP_REACT_RELOAD_DLG = 1\n"
        "                            TLRPC.Dialog dialog = dialogs_dict.get(dialogId);\n"
        "                            int count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadReactionsCount(\n"
        "                                    ApplicationLoader.applicationContext, currentAccount, dialogId, 0L,\n"
        "                                    colgramRawR, colgramTopR > 0 ? colgramTopR : (dialog != null ? dialog.top_message : 0), true);\n"
        "                            if (dialog == null) {\n"
        "                                getMessagesStorage().updateDialogUnreadReactions(dialogId, 0, count, false);\n"
        "                                return;\n"
        "                            }\n"
        "                            dialog.unread_reactions_count = count;\n"
        "                            org.colgram.core.ColgramLocalReadStore.markDialogObjectClamped(dialog);\n"
        "                            getMessagesStorage().updateUnreadReactionsCount(dialogId, topicId, count);\n"
        "                            getNotificationCenter().postNotificationName(NotificationCenter.dialogsUnreadReactionsCounterChanged, dialogId, topicId, count, newUnreadMessages);\n"
        "                        });",
        "MessagesController.checkUnreadReactionsInternal2 clamp dialog reload (CG85)",
        marker="COLGRAM_CG85_CLAMP_REACT_RELOAD_DLG = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                        TLRPC.TL_messages_savedDialogs topics = (TLRPC.TL_messages_savedDialogs) response;\n"
            "                        int count = topics.dialogs.size() == 0 ? 0 : topics.dialogs.get(0).unread_reactions_count;\n"
            "                        AndroidUtilities.runOnUIThread(() -> {\n"
            "                            getMessagesController().getTopicsController().updateReactionsUnread(dialogId, topicId, count, false);\n"
            "                            getMessagesStorage().updateUnreadReactionsCount(dialogId, topicId, count);\n"
            "                            getNotificationCenter().postNotificationName(NotificationCenter.dialogsUnreadReactionsCounterChanged, dialogId, topicId, count, newUnreadMessages);\n"
            "                        });",
        ],
        "                        TLRPC.TL_messages_savedDialogs topics = (TLRPC.TL_messages_savedDialogs) response;\n"
        "                        int colgramRawR = topics.dialogs.size() == 0 ? 0 : topics.dialogs.get(0).unread_reactions_count;\n"
        "                        AndroidUtilities.runOnUIThread(() -> {\n"
        "                            // COLGRAM_CG85_CLAMP_REACT_RELOAD_SAVED = 1\n"
        "                            int count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadReactionsCount(\n"
        "                                    ApplicationLoader.applicationContext, currentAccount, dialogId, topicId, colgramRawR, 0, true);\n"
        "                            getMessagesController().getTopicsController().updateReactionsUnread(dialogId, topicId, count, false);\n"
        "                            getMessagesStorage().updateUnreadReactionsCount(dialogId, topicId, count);\n"
        "                            getNotificationCenter().postNotificationName(NotificationCenter.dialogsUnreadReactionsCounterChanged, dialogId, topicId, count, newUnreadMessages);\n"
        "                        });",
        "MessagesController.checkUnreadReactionsInternal2 clamp mono-forum reload (CG85)",
        marker="COLGRAM_CG85_CLAMP_REACT_RELOAD_SAVED = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                        TLRPC.TL_messages_forumTopics topics = (TLRPC.TL_messages_forumTopics) response;\n"
            "                        int count = topics.topics.size() == 0 ? 0 : topics.topics.get(0).unread_reactions_count;\n"
            "                        AndroidUtilities.runOnUIThread(() -> {\n"
            "                            getMessagesController().getTopicsController().updateReactionsUnread(dialogId, topicId, count, false);\n"
            "                            getMessagesStorage().updateUnreadReactionsCount(dialogId, topicId, count);\n"
            "                            getNotificationCenter().postNotificationName(NotificationCenter.dialogsUnreadReactionsCounterChanged, dialogId, topicId, count, newUnreadMessages);\n"
            "                        });",
        ],
        "                        TLRPC.TL_messages_forumTopics topics = (TLRPC.TL_messages_forumTopics) response;\n"
        "                        int colgramRawR = topics.topics.size() == 0 ? 0 : topics.topics.get(0).unread_reactions_count;\n"
        "                        int colgramTopR = topics.topics.size() == 0 ? 0 : topics.topics.get(0).top_message;\n"
        "                        AndroidUtilities.runOnUIThread(() -> {\n"
        "                            // COLGRAM_CG85_CLAMP_REACT_RELOAD_FORUM = 1\n"
        "                            int count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadReactionsCount(\n"
        "                                    ApplicationLoader.applicationContext, currentAccount, dialogId, topicId, colgramRawR, colgramTopR, true);\n"
        "                            getMessagesController().getTopicsController().updateReactionsUnread(dialogId, topicId, count, false);\n"
        "                            getMessagesStorage().updateUnreadReactionsCount(dialogId, topicId, count);\n"
        "                            getNotificationCenter().postNotificationName(NotificationCenter.dialogsUnreadReactionsCounterChanged, dialogId, topicId, count, newUnreadMessages);\n"
        "                        });",
        "MessagesController.checkUnreadReactionsInternal2 clamp forum topic reload (CG85)",
        marker="COLGRAM_CG85_CLAMP_REACT_RELOAD_FORUM = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                        int count = dialogs.dialogs.size() == 0 ? 0 : dialogs.dialogs.get(0).unread_poll_votes_count;\n"
            "                        AndroidUtilities.runOnUIThread(() -> {\n"
            "                            TLRPC.Dialog dialog = dialogs_dict.get(dialogId);\n"
            "                            if (dialog == null) {\n"
            "                                getMessagesStorage().updateDialogUnreadPollVotes(dialogId, 0, count, false);\n"
            "                                return;\n"
            "                            }\n"
            "                            dialog.unread_poll_votes_count = count;\n"
            "                            getMessagesStorage().updateUnreadPollVotesCount(dialogId, topicId, count);\n"
            "                            getNotificationCenter().postNotificationName(NotificationCenter.dialogsUnreadPollVotesCounterChanged, dialogId, topicId, count, newUnreadMessages);\n"
            "                        });",
        ],
        "                        int colgramRawP = dialogs.dialogs.size() == 0 ? 0 : dialogs.dialogs.get(0).unread_poll_votes_count;\n"
        "                        int colgramTopP = dialogs.dialogs.size() == 0 ? 0 : dialogs.dialogs.get(0).top_message;\n"
        "                        AndroidUtilities.runOnUIThread(() -> {\n"
        "                            // COLGRAM_CG85_CLAMP_POLL_RELOAD_DLG = 1\n"
        "                            TLRPC.Dialog dialog = dialogs_dict.get(dialogId);\n"
        "                            int count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadPollVotesCount(\n"
        "                                    ApplicationLoader.applicationContext, currentAccount, dialogId, 0L,\n"
        "                                    colgramRawP, colgramTopP > 0 ? colgramTopP : (dialog != null ? dialog.top_message : 0), true);\n"
        "                            if (dialog == null) {\n"
        "                                getMessagesStorage().updateDialogUnreadPollVotes(dialogId, 0, count, false);\n"
        "                                return;\n"
        "                            }\n"
        "                            dialog.unread_poll_votes_count = count;\n"
        "                            org.colgram.core.ColgramLocalReadStore.markDialogObjectClamped(dialog);\n"
        "                            getMessagesStorage().updateUnreadPollVotesCount(dialogId, topicId, count);\n"
        "                            getNotificationCenter().postNotificationName(NotificationCenter.dialogsUnreadPollVotesCounterChanged, dialogId, topicId, count, newUnreadMessages);\n"
        "                        });",
        "MessagesController.checkUnreadPollVotesInternal2 clamp dialog reload (CG85)",
        marker="COLGRAM_CG85_CLAMP_POLL_RELOAD_DLG = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                        TLRPC.TL_messages_forumTopics topics = (TLRPC.TL_messages_forumTopics) response;\n"
            "                        int count = topics.topics.size() == 0 ? 0 : topics.topics.get(0).unread_poll_votes_count;\n"
            "                        AndroidUtilities.runOnUIThread(() -> {\n"
            "                            getMessagesController().getTopicsController().updatePollVotesUnread(dialogId, topicId, count, false);\n"
            "                            getMessagesStorage().updateUnreadPollVotesCount(dialogId, topicId, count);\n"
            "                            getNotificationCenter().postNotificationName(NotificationCenter.dialogsUnreadPollVotesCounterChanged, dialogId, topicId, count, newUnreadMessages);\n"
            "                        });",
        ],
        "                        TLRPC.TL_messages_forumTopics topics = (TLRPC.TL_messages_forumTopics) response;\n"
        "                        int colgramRawP = topics.topics.size() == 0 ? 0 : topics.topics.get(0).unread_poll_votes_count;\n"
        "                        int colgramTopP = topics.topics.size() == 0 ? 0 : topics.topics.get(0).top_message;\n"
        "                        AndroidUtilities.runOnUIThread(() -> {\n"
        "                            // COLGRAM_CG85_CLAMP_POLL_RELOAD_FORUM = 1\n"
        "                            int count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadPollVotesCount(\n"
        "                                    ApplicationLoader.applicationContext, currentAccount, dialogId, topicId, colgramRawP, colgramTopP, true);\n"
        "                            getMessagesController().getTopicsController().updatePollVotesUnread(dialogId, topicId, count, false);\n"
        "                            getMessagesStorage().updateUnreadPollVotesCount(dialogId, topicId, count);\n"
        "                            getNotificationCenter().postNotificationName(NotificationCenter.dialogsUnreadPollVotesCounterChanged, dialogId, topicId, count, newUnreadMessages);\n"
        "                        });",
        "MessagesController.checkUnreadPollVotesInternal2 clamp forum topic reload (CG85)",
        marker="COLGRAM_CG85_CLAMP_POLL_RELOAD_FORUM = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    # 9. Strip locally-read unread reactions in TL_updateMessageReactions & editingMessagesFinal.
    changed += int(_patch_once(
        path,
        [
            "                getMessagesStorage().updateMessageReactions(dialogId, update.msg_id, update.reactions);\n\n"
            "                if (update.updateUnreadState) {\n"
            "                    SparseBooleanArray sparseBooleanArray = new SparseBooleanArray();\n"
            "                    sparseBooleanArray.put(update.msg_id, MessageObject.hasUnreadReactions(update.reactions));\n"
            "                    final long topicId = isMonoForum(dialogId) && ChatObject.canManageMonoForum(currentAccount, dialogId) ? DialogObject.getPeerDialogId(update.saved_peer_id) : update.top_msg_id;",
        ],
        "                // COLGRAM_CG85_UPDATE_REACTIONS_STRIP_LOCAL = 1\n"
        "                final long colgramReactTopicId = isMonoForum(dialogId) && ChatObject.canManageMonoForum(currentAccount, dialogId) ? DialogObject.getPeerDialogId(update.saved_peer_id) : update.top_msg_id;\n"
        "                if (!DialogObject.isEncryptedDialog(dialogId) && update.msg_id > 0 && update.reactions != null && update.reactions.recent_reactions != null) {\n"
        "                    for (int cri = 0; cri < update.reactions.recent_reactions.size(); cri++) {\n"
        "                        TLRPC.MessagePeerReaction cr = update.reactions.recent_reactions.get(cri);\n"
        "                        if (cr != null && cr.unread && org.colgram.core.ColgramLocalReadStore.isReactionLocallyRead(\n"
        "                                ApplicationLoader.applicationContext, currentAccount, dialogId, colgramReactTopicId, update.msg_id, cr.date, true)) {\n"
        "                            cr.unread = false;\n"
        "                        }\n"
        "                    }\n"
        "                    if (!MessageObject.hasUnreadReactions(update.reactions)) {\n"
        "                        org.colgram.core.ColgramLocalReadStore.onServerReactionRemoved(\n"
        "                                ApplicationLoader.applicationContext, currentAccount, dialogId, colgramReactTopicId, update.msg_id);\n"
        "                    }\n"
        "                }\n"
        "                getMessagesStorage().updateMessageReactions(dialogId, update.msg_id, update.reactions);\n\n"
        "                if (update.updateUnreadState) {\n"
        "                    SparseBooleanArray sparseBooleanArray = new SparseBooleanArray();\n"
        "                    sparseBooleanArray.put(update.msg_id, MessageObject.hasUnreadReactions(update.reactions));\n"
        "                    final long topicId = colgramReactTopicId;",
        "MessagesController.TL_updateMessageReactions strip locally-read reactions (CG85)",
        marker="COLGRAM_CG85_UPDATE_REACTIONS_STRIP_LOCAL = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                            unreadReactions.put(messageObject.getId(), MessageObject.hasUnreadReactions(messageObject.messageOwner));",
        ],
        "                            // COLGRAM_CG85_EDITING_REACTIONS_STRIP_LOCAL = 1\n"
        "                            colgramApplyLocalMessageReadState(dialogId, 0L, messageObject.messageOwner);\n"
        "                            unreadReactions.put(messageObject.getId(), MessageObject.hasUnreadReactions(messageObject.messageOwner));",
        "MessagesController.editingMessagesFinal strip locally-read reactions (CG85)",
        marker="COLGRAM_CG85_EDITING_REACTIONS_STRIP_LOCAL = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    # 10. Add colgramApplyLocalMessageReadState helper and call on both !isCache and cache paths in processLoadedMessages.
    changed += int(_patch_once(
        path,
        [
            "    // colgram-cg74-eff-inbox-max\n"
            "    private int colgramEffectiveInboxReadMax(long dialogId, int serverMax) {",
        ],
        "    // COLGRAM_CG85_APPLY_MSG_READ_HELPER = 1\n"
        "    private void colgramApplyLocalMessageReadState(long dialogId, long topicId, TLRPC.Message message) {\n"
        "        if (message == null || DialogObject.isEncryptedDialog(dialogId) || message.id <= 0) {\n"
        "            return;\n"
        "        }\n"
        "        if (message.media_unread && !message.out) {\n"
        "            if (org.colgram.core.ColgramLocalReadStore.isContentLocallyRead(\n"
        "                    ApplicationLoader.applicationContext, currentAccount, dialogId, message.id)\n"
        "                    || (message.mentioned && org.colgram.core.ColgramLocalReadStore.isMentionLocallyRead(\n"
        "                            ApplicationLoader.applicationContext, currentAccount, dialogId, message.id))) {\n"
        "                message.media_unread = false;\n"
        "            }\n"
        "        }\n"
        "        if (message.reactions != null && message.reactions.recent_reactions != null) {\n"
        "            for (int cri = 0; cri < message.reactions.recent_reactions.size(); cri++) {\n"
        "                TLRPC.MessagePeerReaction cr = message.reactions.recent_reactions.get(cri);\n"
        "                if (cr != null && cr.unread && org.colgram.core.ColgramLocalReadStore.isReactionLocallyRead(\n"
        "                        ApplicationLoader.applicationContext, currentAccount, dialogId, topicId, message.id, cr.date, false)) {\n"
        "                    cr.unread = false;\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "    }\n"
        "    // colgram-cg74-eff-inbox-max\n"
        "    private int colgramEffectiveInboxReadMax(long dialogId, int serverMax) {",
        "MessagesController add colgramApplyLocalMessageReadState helper (CG85)",
        marker="COLGRAM_CG85_APPLY_MSG_READ_HELPER = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                    // COLGRAM_CG81_CONTENT_READ_RESTORE_UI = 1\n"
            "                    if (message.media_unread && !message.out && !DialogObject.isEncryptedDialog(dialogId) && message.id > 0\n"
            "                            && org.colgram.core.ColgramLocalReadStore.isContentLocallyRead(\n"
            "                                    ApplicationLoader.applicationContext, currentAccount, dialogId, message.id)) {\n"
            "                        message.media_unread = false;\n"
            "                    }",
        ],
        "                    // COLGRAM_CG81_CONTENT_READ_RESTORE_UI = 1\n"
        "                    if (message.media_unread && !message.out && !DialogObject.isEncryptedDialog(dialogId) && message.id > 0\n"
        "                            && org.colgram.core.ColgramLocalReadStore.isContentLocallyRead(\n"
        "                                    ApplicationLoader.applicationContext, currentAccount, dialogId, message.id)) {\n"
        "                        message.media_unread = false;\n"
        "                    }\n"
        "                    colgramApplyLocalMessageReadState(dialogId, threadMessageId, message); // COLGRAM_CG85_RESTORE_LOADED_MSGS_NET = 1",
        "MessagesController.processLoadedMessages restore mentions & reactions (!isCache) (CG85)",
        marker="COLGRAM_CG85_RESTORE_LOADED_MSGS_NET = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "        for (int a = 0; a < size; a++) {\n"
            "            final TLRPC.Message message = messagesRes.messages.get(a);\n"
            "            message.dialog_id = dialogId;\n"
            "            if (dialogId == getUserConfig().getClientUserId()) {",
        ],
        "        for (int a = 0; a < size; a++) {\n"
        "            final TLRPC.Message message = messagesRes.messages.get(a);\n"
        "            message.dialog_id = dialogId;\n"
        "            colgramApplyLocalMessageReadState(dialogId, threadMessageId, message); // COLGRAM_CG85_RESTORE_LOADED_MSGS_ALL = 1\n"
        "            if (dialogId == getUserConfig().getClientUserId()) {",
        "MessagesController.processLoadedMessages restore mentions & reactions (all/cache) (CG85)",
        marker="COLGRAM_CG85_RESTORE_LOADED_MSGS_ALL = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    # 11. Fix getNextReactionMentionInternal: don't wipe messages_v2 unread before jump & skip locally-read on server fallback.
    changed += int(_patch_once(
        path,
        [
            "                if (messageId != 0) {\n"
            "                    if (isReactions) {\n"
            "                        getMessagesStorage().markMessageReactionsAsRead(dialogId, topicId, messageId);\n"
            "                    }\n"
            "                    if (isVotes) {\n"
            "                        getMessagesStorage().markMessagePollVotesAsRead(dialogId, topicId, messageId);\n"
            "                    }\n"
            "                    int finalMessageId = messageId;\n"
            "                    AndroidUtilities.runOnUIThread(() -> callback.accept(finalMessageId));\n"
            "                }\n\n"
            "            } catch (SQLiteException e) {\n"
            "                e.printStackTrace();\n"
            "            }\n"
            "            if (needRequest) {\n"
            "                final TLMethod<TLRPC.messages_Messages> request;\n"
            "                if (isReactions) {\n"
            "                    TLRPC.TL_messages_getUnreadReactions req = new TLRPC.TL_messages_getUnreadReactions();\n"
            "                    req.peer = getMessagesController().getInputPeer(dialogId);\n"
            "                    req.limit = 1;\n"
            "                    req.add_offset = count - 1;\n"
            "                    if (isMonoForum(dialogId) && topicId != 0) {\n"
            "                        req.saved_peer_id = getInputPeer(topicId);\n"
            "                        req.flags |= 2;\n"
            "                    }\n"
            "                    request = req;\n"
            "                } else  {\n"
            "                    TLRPC.TL_messages_getUnreadPollVotes req = new TLRPC.TL_messages_getUnreadPollVotes();\n"
            "                    req.peer = getMessagesController().getInputPeer(dialogId);\n"
            "                    req.limit = 1;\n"
            "                    req.add_offset = count - 1;\n"
            "                    request = req;\n"
            "                }\n"
            "                getConnectionsManager().sendRequestTyped(request, AndroidUtilities::runOnUIThread, (res, error) -> {\n"
            "                    int messageId = 0;\n"
            "                    if (error == null && res != null && res.messages != null && !res.messages.isEmpty()) {\n"
            "                        messageId = res.messages.get(0).id;\n"
            "                    }\n"
            "                    int finalMessageId = messageId;\n"
            "                    AndroidUtilities.runOnUIThread(() -> callback.accept(finalMessageId));\n"
            "                });\n"
            "            }",
            "                if (messageId != 0) {\n"
            "                    if (isReactions) {\n"
            "                        getMessagesStorage().markMessageReactionsAsRead(dialogId, topicId, messageId);\n"
            "                    }\n"
            "                    if (isVotes) {\n"
            "                        getMessagesStorage().markMessagePollVotesAsRead(dialogId, topicId, messageId);\n"
            "                    }\n"
            "                    int finalMessageId = messageId;\n"
            "                    AndroidUtilities.runOnUIThread(() -> callback.accept(finalMessageId));\n"
            "                }\n\n"
            "            } catch (SQLiteException e) {\n"
            "                e.printStackTrace();\n"
            "            }\n"
            "            if (needRequest) {\n"
            "                final TLMethod<TLGen_messages_Messages> request;\n"
            "                if (isReactions) {\n"
            "                    TLMethod_messages_getUnreadReactions req = new TLMethod_messages_getUnreadReactions();\n"
            "                    req.peer = getMessagesController().getInputPeer(dialogId);\n"
            "                    req.limit = 1;\n"
            "                    req.add_offset = count - 1;\n"
            "                    if (isMonoForum(dialogId) && topicId != 0) {\n"
            "                        req.saved_peer_id = getInputPeer(topicId);\n"
            "                    }\n"
            "                    request = req;\n"
            "                } else  {\n"
            "                    TLMethod_messages_getUnreadPollVotes req = new TLMethod_messages_getUnreadPollVotes();\n"
            "                    req.peer = getMessagesController().getInputPeer(dialogId);\n"
            "                    req.limit = 1;\n"
            "                    req.add_offset = count - 1;\n"
            "                    request = req;\n"
            "                }\n"
            "                getConnectionsManager().sendRequestTyped(request, AndroidUtilities::runOnUIThread, (res, error) -> {\n"
            "                    int messageId = 0;\n"
            "                    if (error == null && res != null && res.messages != null && !res.messages.isEmpty()) {\n"
            "                        messageId = res.messages.get(0).id;\n"
            "                    }\n"
            "                    int finalMessageId = messageId;\n"
            "                    AndroidUtilities.runOnUIThread(() -> callback.accept(finalMessageId));\n"
            "                });\n"
            "            }",
        ],
        "                if (messageId != 0) {\n"
        "                    // COLGRAM_CG85_NEXT_REACTION_KEEP_UNREAD = 1\n"
        "                    getMessagesStorage().colgramMarkReactionMentionRowStateZero(dialogId, topicId, messageId, isReactions);\n"
        "                    int finalMessageId = messageId;\n"
        "                    AndroidUtilities.runOnUIThread(() -> callback.accept(finalMessageId));\n"
        "                }\n\n"
        "            } catch (SQLiteException e) {\n"
        "                e.printStackTrace();\n"
        "            }\n"
        "            if (needRequest) {\n"
        "                final TLMethod<TLRPC.messages_Messages> request;\n"
        "                final boolean colgramFilterLocalReactions = isReactions\n"
        "                        && org.colgram.core.ColgramLocalReadStore.hasLocalReactionState(\n"
        "                                ApplicationLoader.applicationContext, currentAccount, dialogId, topicId);\n"
        "                if (isReactions) {\n"
        "                    TLRPC.TL_messages_getUnreadReactions req = new TLRPC.TL_messages_getUnreadReactions();\n"
        "                    req.peer = getMessagesController().getInputPeer(dialogId);\n"
        "                    if (colgramFilterLocalReactions) {\n"
        "                        req.limit = 20;\n"
        "                        req.add_offset = 0;\n"
        "                    } else {\n"
        "                        req.limit = 1;\n"
        "                        req.add_offset = Math.max(0, count - 1);\n"
        "                    }\n"
        "                    if (isMonoForum(dialogId) && topicId != 0) {\n"
        "                        req.saved_peer_id = getInputPeer(topicId);\n"
        "                    }\n"
        "                    request = req;\n"
        "                } else  {\n"
        "                    TLRPC.TL_messages_getUnreadPollVotes req = new TLRPC.TL_messages_getUnreadPollVotes();\n"
        "                    req.peer = getMessagesController().getInputPeer(dialogId);\n"
        "                    req.limit = 1;\n"
        "                    req.add_offset = Math.max(0, count - 1);\n"
        "                    request = req;\n"
        "                }\n"
        "                getConnectionsManager().sendRequestTyped(request, AndroidUtilities::runOnUIThread, (res, error) -> {\n"
        "                    int messageId = 0;\n"
        "                    if (error == null && res != null && res.messages != null && !res.messages.isEmpty()) {\n"
        "                        if (colgramFilterLocalReactions) {\n"
        "                            for (int ri = res.messages.size() - 1; ri >= 0; ri--) {\n"
        "                                TLRPC.Message rm = res.messages.get(ri);\n"
        "                                if (rm == null || rm.id <= 0 || rm.reactions == null || rm.reactions.recent_reactions == null) {\n"
        "                                    continue;\n"
        "                                }\n"
        "                                boolean hasUnreadUnseen = false;\n"
        "                                for (int rj = 0; rj < rm.reactions.recent_reactions.size(); rj++) {\n"
        "                                    TLRPC.MessagePeerReaction pr = rm.reactions.recent_reactions.get(rj);\n"
        "                                    if (pr != null && pr.unread && !org.colgram.core.ColgramLocalReadStore.isReactionLocallyRead(\n"
        "                                            ApplicationLoader.applicationContext, currentAccount, dialogId, topicId, rm.id, pr.date, false)) {\n"
        "                                        hasUnreadUnseen = true;\n"
        "                                        break;\n"
        "                                    }\n"
        "                                }\n"
        "                                if (hasUnreadUnseen) {\n"
        "                                    messageId = rm.id;\n"
        "                                    break;\n"
        "                                }\n"
        "                            }\n"
        "                        } else {\n"
        "                            messageId = res.messages.get(0).id;\n"
        "                        }\n"
        "                    }\n"
        "                    int finalMessageId = messageId;\n"
        "                    AndroidUtilities.runOnUIThread(() -> callback.accept(finalMessageId));\n"
        "                });\n"
        "            }",
        "MessagesController.getNextReactionMentionInternal keep unread flag & filter local reactions (CG85)",
        marker="COLGRAM_CG85_NEXT_REACTION_KEEP_UNREAD = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    return changed


def _patch_messages_storage(msg_dir: str, eol_patch_fn) -> int:
    path = os.path.join(msg_dir, "MessagesStorage.java")
    changed = 0

    # 1. Fix markMentionMessageAsRead uid=0 bug for basic groups/DMs and uncached-row decrement.
    changed += int(_patch_once(
        path,
        [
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
            "                    cursor = null;\n\n"
            "                    if (topicId != 0) {\n"
            "                        int topicMentionsCount = 0;\n"
            "                        cursor = database.queryFinalized(String.format(Locale.US, \"SELECT unread_mentions FROM topics WHERE did = %d AND topic_id = %d\", did, topicId));\n"
            "                        if (cursor.next()) {\n"
            "                            topicMentionsCount = Math.max(0, cursor.intValue(0) - 1);\n"
            "                        }\n"
            "                        cursor.dispose();\n"
            "                        cursor = null;\n\n"
            "                        database.executeFast(String.format(Locale.US, \"UPDATE topics SET unread_mentions = %d WHERE did = %d AND topic_id = %d\",topicMentionsCount, dialogId, topicId)).stepThis().dispose();\n\n"
            "                        getMessagesController().getTopicsController().updateMentionsUnread(dialogId, topicId, topicMentionsCount);\n"
            "                    }\n"
            "                }",
        ],
        "                // COLGRAM_CG65_ANTIPING_MARK_MENTION_GUARD = 1\n"
        "                // COLGRAM_CG65_ANTIPING_MARK_MENTION_GUARD_TOPICS = 1\n"
        "                // COLGRAM_CG85_MARK_MENTION_EFF_UID = 1\n"
        "                final long colgramEffUid = dialogId != 0L ? dialogId : did;\n"
        "                boolean colgramWasUnreadMention = false;\n"
        "                boolean colgramRowExists = false;\n"
        "                cursor = database.queryFinalized(String.format(Locale.US, \"SELECT mention, read_state FROM messages_v2 WHERE mid = %d AND uid = %d LIMIT 1\", messageId, colgramEffUid));\n"
        "                if (cursor.next()) {\n"
        "                    colgramRowExists = true;\n"
        "                    if (cursor.intValue(0) != 0 && (cursor.intValue(1) & 2) == 0) {\n"
        "                        colgramWasUnreadMention = true;\n"
        "                    }\n"
        "                }\n"
        "                cursor.dispose();\n"
        "                cursor = null;\n"
        "                if (!colgramWasUnreadMention) {\n"
        "                    cursor = database.queryFinalized(String.format(Locale.US, \"SELECT mention, read_state FROM messages_topics WHERE mid = %d AND uid = %d LIMIT 1\", messageId, colgramEffUid));\n"
        "                    if (cursor.next()) {\n"
        "                        colgramRowExists = true;\n"
        "                        if (cursor.intValue(0) != 0 && (cursor.intValue(1) & 2) == 0) {\n"
        "                            colgramWasUnreadMention = true;\n"
        "                        }\n"
        "                    }\n"
        "                    cursor.dispose();\n"
        "                    cursor = null;\n"
        "                }\n"
        "                database.executeFast(String.format(Locale.US, \"UPDATE messages_v2 SET read_state = read_state | 2 WHERE mid = %d AND uid = %d\", messageId, colgramEffUid)).stepThis().dispose();\n"
        "                boolean colgramIsLocalMention = org.colgram.core.ColgramLocalReadStore.isMentionLocallyRead(ApplicationLoader.applicationContext, currentAccount, did, messageId);\n"
        "                if (colgramWasUnreadMention || (!colgramRowExists && !colgramIsLocalMention)) {\n"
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
        "                } else if (colgramIsLocalMention) {\n"
        "                    // COLGRAM_CG81_MARK_MENTION_LOCAL_CLAMP = 1\n"
        "                    cursor = database.queryFinalized(\"SELECT unread_count_i FROM dialogs WHERE did = \" + did);\n"
        "                    int colgramCurMentions = 0;\n"
        "                    if (cursor.next()) {\n"
        "                        colgramCurMentions = cursor.intValue(0);\n"
        "                    }\n"
        "                    cursor.dispose();\n"
        "                    cursor = null;\n"
        "                    int colgramClampedMentions = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
        "                            ApplicationLoader.applicationContext, currentAccount, did, colgramCurMentions, 0, -1, true, false);\n"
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
        "                database.executeFast(String.format(Locale.US, \"UPDATE messages_topics SET read_state = read_state | 2 WHERE mid = %d AND uid = %d\", messageId, colgramEffUid)).stepThis().dispose();\n"
        "                if (colgramWasUnreadMention) {\n"
        "                    cursor = database.queryFinalized(String.format(Locale.US, \"SELECT data FROM messages_topics WHERE mid = %d AND uid = %d\", messageId, colgramEffUid));\n"
        "                    long topicId = 0;\n"
        "                    while (cursor.next()) {\n"
        "                        NativeByteBuffer data = cursor.byteBufferValue(0);\n"
        "                        if (data != null) {\n"
        "                            TLRPC.Message message = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);\n"
        "                            data.reuse();\n"
        "                            topicId = MessageObject.getTopicId(currentAccount, message, getForumTypeFlags(colgramEffUid));\n"
        "                        }\n"
        "                    }\n"
        "                    cursor.dispose();\n"
        "                    cursor = null;\n\n"
        "                    if (topicId != 0) {\n"
        "                        int topicMentionsCount = 0;\n"
        "                        cursor = database.queryFinalized(String.format(Locale.US, \"SELECT unread_mentions FROM topics WHERE did = %d AND topic_id = %d\", did, topicId));\n"
        "                        if (cursor.next()) {\n"
        "                            topicMentionsCount = Math.max(0, cursor.intValue(0) - 1);\n"
        "                        }\n"
        "                        cursor.dispose();\n"
        "                        cursor = null;\n\n"
        "                        database.executeFast(String.format(Locale.US, \"UPDATE topics SET unread_mentions = %d WHERE did = %d AND topic_id = %d\", topicMentionsCount, colgramEffUid, topicId)).stepThis().dispose();\n\n"
        "                        getMessagesController().getTopicsController().updateMentionsUnread(colgramEffUid, topicId, topicMentionsCount);\n"
        "                    }\n"
        "                }",
        "MessagesStorage.markMentionMessageAsRead fix uid=0 and uncached decrement (CG85)",
        marker="COLGRAM_CG85_MARK_MENTION_EFF_UID = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    # 2. Add colgramMarkReactionMentionRowStateZero helper.
    changed += int(_patch_once(
        path,
        [
            "    public void markMessageReactionsAsRead(long dialogId, long topicId, int messageId) {\n"
            "        executeInStorageQueue(() -> markMessageReactionsAsReadInternal(\"reaction_mentions\", \"reaction_mentions_topics\", dialogId, topicId, messageId, true));\n"
            "    }",
        ],
        "    // COLGRAM_CG85_REACT_ROW_ZERO = 1\n"
        "    public void colgramMarkReactionMentionRowStateZero(long dialogId, long topicId, int messageId, boolean isReactions) {\n"
        "        final String tableDialogs = isReactions ? \"reaction_mentions\" : \"poll_votes_mentions\";\n"
        "        final String tableTopics = isReactions ? \"reaction_mentions_topics\" : \"poll_votes_mentions_topics\";\n"
        "        executeInStorageQueue(() -> {\n"
        "            SQLitePreparedStatement state = null;\n"
        "            try {\n"
        "                state = database.executeFast(String.format(Locale.ENGLISH, \"UPDATE %s SET state = 0 WHERE message_id = ? AND dialog_id = ?\", tableDialogs));\n"
        "                state.bindInteger(1, messageId);\n"
        "                state.bindLong(2, dialogId);\n"
        "                state.step();\n"
        "                state.dispose();\n"
        "                state = null;\n"
        "                if (topicId != 0) {\n"
        "                    state = database.executeFast(String.format(Locale.ENGLISH, \"UPDATE %s SET state = 0 WHERE message_id = ? AND dialog_id = ? AND topic_id = ?\", tableTopics));\n"
        "                    state.bindInteger(1, messageId);\n"
        "                    state.bindLong(2, dialogId);\n"
        "                    state.bindLong(3, topicId);\n"
        "                    state.step();\n"
        "                    state.dispose();\n"
        "                    state = null;\n"
        "                }\n"
        "            } catch (SQLiteException e) {\n"
        "                checkSQLException(e);\n"
        "            } finally {\n"
        "                if (state != null) {\n"
        "                    state.dispose();\n"
        "                }\n"
        "            }\n"
        "        });\n"
        "    }\n\n"
        "    public void markMessageReactionsAsRead(long dialogId, long topicId, int messageId) {\n"
        "        executeInStorageQueue(() -> markMessageReactionsAsReadInternal(\"reaction_mentions\", \"reaction_mentions_topics\", dialogId, topicId, messageId, true));\n"
        "    }",
        "MessagesStorage add colgramMarkReactionMentionRowStateZero helper (CG85)",
        marker="COLGRAM_CG85_REACT_ROW_ZERO = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    # 3. Non-destructive putDialogsInternal clamp (guards clearIfCaughtUp/clearMentions/reactions/polls on already-clamped dialog).
    changed += int(_patch_once(
        path,
        [
            "                    int colgramLocalMax = !DialogObject.isEncryptedDialog(dialog.id)\n"
            "                            ? org.colgram.core.ColgramLocalReadStore.getLocalReadMax(ApplicationLoader.applicationContext, currentAccount, dialog.id)\n"
            "                            : 0;\n"
            "                    if (colgramLocalMax > 0) {\n"
            "                        if (dialog.read_inbox_max_id >= colgramLocalMax) {\n"
            "                            org.colgram.core.ColgramLocalReadStore.clearIfCaughtUp(ApplicationLoader.applicationContext, currentAccount, dialog.id, dialog.read_inbox_max_id);",
        ],
        "                    // COLGRAM_CG85_PUT_DIALOGS_NON_DESTRUCTIVE = 1\n"
        "                    final boolean colgramCanClear = !org.colgram.core.ColgramLocalReadStore.isDialogObjectClamped(dialog);\n"
        "                    int colgramLocalMax = !DialogObject.isEncryptedDialog(dialog.id)\n"
        "                            ? org.colgram.core.ColgramLocalReadStore.getLocalReadMax(ApplicationLoader.applicationContext, currentAccount, dialog.id)\n"
        "                            : 0;\n"
        "                    if (colgramLocalMax > 0) {\n"
        "                        if (dialog.read_inbox_max_id >= colgramLocalMax) {\n"
        "                            if (colgramCanClear) {\n"
        "                                org.colgram.core.ColgramLocalReadStore.clearIfCaughtUp(ApplicationLoader.applicationContext, currentAccount, dialog.id, dialog.read_inbox_max_id);\n"
        "                            }",
        "MessagesStorage.putDialogsInternal guard clearIfCaughtUp with isDialogObjectClamped (CG85)",
        marker="COLGRAM_CG85_PUT_DIALOGS_NON_DESTRUCTIVE = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                    // colgram-cg34-put-dialogs-clamp-mentions\n"
            "                    if (!DialogObject.isEncryptedDialog(dialog.id)) {\n"
            "                        if (dialog.unread_mentions_count <= 0) {\n"
            "                            org.colgram.core.ColgramLocalReadStore.clearMentionsIfCaughtUp(ApplicationLoader.applicationContext, currentAccount, dialog.id, 0);\n"
            "                        // COLGRAM_CG65_ANTIPING_PUT_DIALOGS_MENTION_CLAMP = 1",
        ],
        "                    // colgram-cg34-put-dialogs-clamp-mentions\n"
        "                    // COLGRAM_CG85_PUT_DIALOGS_MENTIONS_GUARD = 1\n"
        "                    if (!DialogObject.isEncryptedDialog(dialog.id)) {\n"
        "                        if (dialog.unread_mentions_count <= 0) {\n"
        "                            if (colgramCanClear) {\n"
        "                                org.colgram.core.ColgramLocalReadStore.clearMentionsIfCaughtUp(ApplicationLoader.applicationContext, currentAccount, dialog.id, 0);\n"
        "                            }\n"
        "                        // COLGRAM_CG65_ANTIPING_PUT_DIALOGS_MENTION_CLAMP = 1",
        "MessagesStorage.putDialogsInternal guard clearMentionsIfCaughtUp (CG85)",
        marker="COLGRAM_CG85_PUT_DIALOGS_MENTIONS_GUARD = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                            dialog.unread_mentions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
            "                                    ApplicationLoader.applicationContext, currentAccount, dialog.id,\n"
            "                                    dialog.unread_mentions_count, dialog.top_message, colgramDbUnreadMentions, colgramMentionHole);",
        ],
        "                            dialog.unread_mentions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
        "                                    ApplicationLoader.applicationContext, currentAccount, dialog.id,\n"
        "                                    dialog.unread_mentions_count, dialog.top_message, colgramDbUnreadMentions, colgramMentionHole, colgramCanClear); // COLGRAM_CG85_PUT_DIALOGS_M_ARG8 = 1",
        "MessagesStorage.putDialogsInternal pass colgramCanClear to mention clamp (CG85)",
        marker="COLGRAM_CG85_PUT_DIALOGS_M_ARG8 = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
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
            "                    }",
        ],
        "                    // colgram-cg74-put-dialogs-reactions-polls\n"
        "                    // COLGRAM_CG85_PUT_DIALOGS_REACT_POLL = 1\n"
        "                    if (!DialogObject.isEncryptedDialog(dialog.id)) {\n"
        "                        dialog.unread_reactions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadReactionsCount(\n"
        "                                ApplicationLoader.applicationContext, currentAccount, dialog.id, 0L,\n"
        "                                dialog.unread_reactions_count, dialog.top_message, colgramCanClear);\n"
        "                        dialog.unread_poll_votes_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadPollVotesCount(\n"
        "                                ApplicationLoader.applicationContext, currentAccount, dialog.id, 0L,\n"
        "                                dialog.unread_poll_votes_count, dialog.top_message, colgramCanClear);\n"
        "                        org.colgram.core.ColgramLocalReadStore.markDialogObjectClamped(dialog);\n"
        "                    }",
        "MessagesStorage.putDialogsInternal non-destructive reaction/poll clamp (CG85)",
        marker="COLGRAM_CG85_PUT_DIALOGS_REACT_POLL = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    # 4. Restore local mention & reaction read state in both putMessagesInternal overloads.
    changed += int(_patch_once(
        path,
        [
            "                    int messageId = message.id;\n"
            "                    MessageObject.getDialogId(message);\n"
            "                    long topicId = MessageObject.getTopicId(currentAccount, message, getForumTypeFlags(message.dialog_id));\n\n"
            "                    if (message.mentioned && message.media_unread) {",
        ],
        "                    int messageId = message.id;\n"
        "                    MessageObject.getDialogId(message);\n"
        "                    long topicId = MessageObject.getTopicId(currentAccount, message, getForumTypeFlags(message.dialog_id));\n"
        "                    // COLGRAM_CG85_PUT_MSG_SKIP_LOCAL_MENTION = 1\n"
        "                    if (message.mentioned && message.media_unread && !message.out && !DialogObject.isEncryptedDialog(message.dialog_id) && message.id > 0\n"
        "                            && org.colgram.core.ColgramLocalReadStore.isMentionLocallyRead(\n"
        "                                    ApplicationLoader.applicationContext, currentAccount, message.dialog_id, message.id)) {\n"
        "                        message.media_unread = false;\n"
        "                    }\n\n"
        "                    if (message.mentioned && message.media_unread) {",
        "MessagesStorage.putMessagesInternal(list) skip locally-read mention increment (CG85)",
        marker="COLGRAM_CG85_PUT_MSG_SKIP_LOCAL_MENTION = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                    // COLGRAM_CG81_CONTENT_READ_RESTORE_STORAGE = 1\n"
            "                    if (message.media_unread && !message.out && !DialogObject.isEncryptedDialog(message.dialog_id) && message.id > 0\n"
            "                            && org.colgram.core.ColgramLocalReadStore.isContentLocallyRead(\n"
            "                                    ApplicationLoader.applicationContext, currentAccount, message.dialog_id, message.id)) {\n"
            "                        message.media_unread = false;\n"
            "                    }",
        ],
        "                    // COLGRAM_CG81_CONTENT_READ_RESTORE_STORAGE = 1\n"
        "                    if (message.media_unread && !message.out && !DialogObject.isEncryptedDialog(message.dialog_id) && message.id > 0\n"
        "                            && org.colgram.core.ColgramLocalReadStore.isContentLocallyRead(\n"
        "                                    ApplicationLoader.applicationContext, currentAccount, message.dialog_id, message.id)) {\n"
        "                        message.media_unread = false;\n"
        "                    }\n"
        "                    // COLGRAM_CG85_PUT_MSG_LIST_RESTORE = 1\n"
        "                    if (!DialogObject.isEncryptedDialog(message.dialog_id) && message.id > 0) {\n"
        "                        if (message.media_unread && !message.out && message.mentioned\n"
        "                                && org.colgram.core.ColgramLocalReadStore.isMentionLocallyRead(\n"
        "                                        ApplicationLoader.applicationContext, currentAccount, message.dialog_id, message.id)) {\n"
        "                            message.media_unread = false;\n"
        "                        }\n"
        "                        if (message.reactions != null && message.reactions.recent_reactions != null) {\n"
        "                            for (int cri = 0; cri < message.reactions.recent_reactions.size(); cri++) {\n"
        "                                TLRPC.MessagePeerReaction cr = message.reactions.recent_reactions.get(cri);\n"
        "                                if (cr != null && cr.unread && org.colgram.core.ColgramLocalReadStore.isReactionLocallyRead(\n"
        "                                        ApplicationLoader.applicationContext, currentAccount, message.dialog_id, topicId, message.id, cr.date, false)) {\n"
        "                                    cr.unread = false;\n"
        "                                }\n"
        "                            }\n"
        "                        }\n"
        "                    }",
        "MessagesStorage.putMessagesInternal(list) restore local mention & reaction read flags (CG85)",
        marker="COLGRAM_CG85_PUT_MSG_LIST_RESTORE = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                        fixUnsupportedMedia(message);\n"
            "                        MessageObject.normalizeFlags(message);\n"
            "                        NativeByteBuffer data = new NativeByteBuffer(message.getObjectSize());",
        ],
        "                        fixUnsupportedMedia(message);\n"
        "                        // COLGRAM_CG85_PUT_MSG_RES_RESTORE = 1\n"
        "                        if (message != null && !DialogObject.isEncryptedDialog(dialogId) && message.id > 0) {\n"
        "                            if (message.media_unread && !message.out\n"
        "                                    && (org.colgram.core.ColgramLocalReadStore.isContentLocallyRead(\n"
        "                                            ApplicationLoader.applicationContext, currentAccount, dialogId, message.id)\n"
        "                                        || (message.mentioned && org.colgram.core.ColgramLocalReadStore.isMentionLocallyRead(\n"
        "                                            ApplicationLoader.applicationContext, currentAccount, dialogId, message.id)))) {\n"
        "                                message.media_unread = false;\n"
        "                            }\n"
        "                            if (message.reactions != null && message.reactions.recent_reactions != null) {\n"
        "                                for (int cri = 0; cri < message.reactions.recent_reactions.size(); cri++) {\n"
        "                                    TLRPC.MessagePeerReaction cr = message.reactions.recent_reactions.get(cri);\n"
        "                                    if (cr != null && cr.unread && org.colgram.core.ColgramLocalReadStore.isReactionLocallyRead(\n"
        "                                            ApplicationLoader.applicationContext, currentAccount, dialogId, threadMessageId, message.id, cr.date, false)) {\n"
        "                                        cr.unread = false;\n"
        "                                    }\n"
        "                                }\n"
        "                            }\n"
        "                        }\n"
        "                        MessageObject.normalizeFlags(message);\n"
        "                        NativeByteBuffer data = new NativeByteBuffer(message.getObjectSize());",
        "MessagesStorage.putMessagesInternal(res) restore local content, mention & reaction flags (CG85)",
        marker="COLGRAM_CG85_PUT_MSG_RES_RESTORE = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    # 5. Non-clearing SQLite loader clamps.
    changed += int(_patch_once(
        path,
        [
            "                                mentions_unread = cursor.intValue(3);\n"
            "                            }\n"
            "                            cursor.dispose();\n"
            "                            cursor = null;\n"
            "                        } else {\n"
            "                            cursor = database.queryFinalized(String.format(Locale.US, \"SELECT unread_count, unread_mentions FROM topics WHERE did = %d AND topic_id = %d\", dialogId, threadMessageId));\n"
            "                            if (cursor.next()) {\n"
            "                                count_unread = cursor.intValue(0);\n"
            "                                mentions_unread = cursor.intValue(1);\n"
            "                            }",
        ],
        "                                mentions_unread = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
        "                                        ApplicationLoader.applicationContext, currentAccount, dialogId, cursor.intValue(3), 0, -1, true, false); // COLGRAM_CG85_GETMSGS_M1 = 1\n"
        "                            }\n"
        "                            cursor.dispose();\n"
        "                            cursor = null;\n"
        "                        } else {\n"
        "                            cursor = database.queryFinalized(String.format(Locale.US, \"SELECT unread_count, unread_mentions FROM topics WHERE did = %d AND topic_id = %d\", dialogId, threadMessageId));\n"
        "                            if (cursor.next()) {\n"
        "                                count_unread = cursor.intValue(0);\n"
        "                                mentions_unread = org.colgram.core.ColgramLocalReadStore.clampServerTopicUnreadMentionsCount(\n"
        "                                        ApplicationLoader.applicationContext, currentAccount, dialogId, threadMessageId, cursor.intValue(1), 0, false);\n"
        "                            }",
        "MessagesStorage.getMessagesInternal clamp mentions_unread (LOAD_AROUND_MESSAGE) (CG85)",
        marker="COLGRAM_CG85_GETMSGS_M1 = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                                    mentions_unread = cursor.intValue(3);\n"
            "                                    queryFromServer = true;\n"
            "                                    if (dialogId == currentUserId) {\n"
            "                                        count_unread = 0;\n"
            "                                    }\n"
            "                                }\n"
            "                                cursor.dispose();\n"
            "                                cursor = null;\n"
            "                            } else {\n"
            "                                cursor = database.queryFinalized(String.format(Locale.US, \"SELECT max_read_id, unread_count, unread_mentions FROM topics WHERE did = %d AND topic_id = %d\", dialogId, threadMessageId));\n"
            "                                if (cursor.next()) {\n"
            "                                    messageMaxId = max_id_query = min_unread_id = Math.max(1, cursor.intValue(0));\n"
            "                                    count_unread = cursor.intValue(1);\n"
            "                                    mentions_unread = cursor.intValue(2);",
        ],
        "                                    mentions_unread = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
        "                                            ApplicationLoader.applicationContext, currentAccount, dialogId, cursor.intValue(3), 0, -1, true, false); // COLGRAM_CG85_GETMSGS_M2 = 1\n"
        "                                    queryFromServer = true;\n"
        "                                    if (dialogId == currentUserId) {\n"
        "                                        count_unread = 0;\n"
        "                                    }\n"
        "                                }\n"
        "                                cursor.dispose();\n"
        "                                cursor = null;\n"
        "                            } else {\n"
        "                                cursor = database.queryFinalized(String.format(Locale.US, \"SELECT max_read_id, unread_count, unread_mentions FROM topics WHERE did = %d AND topic_id = %d\", dialogId, threadMessageId));\n"
        "                                if (cursor.next()) {\n"
        "                                    messageMaxId = max_id_query = min_unread_id = Math.max(1, cursor.intValue(0));\n"
        "                                    count_unread = cursor.intValue(1);\n"
        "                                    mentions_unread = org.colgram.core.ColgramLocalReadStore.clampServerTopicUnreadMentionsCount(\n"
        "                                            ApplicationLoader.applicationContext, currentAccount, dialogId, threadMessageId, cursor.intValue(2), 0, false);",
        "MessagesStorage.getMessagesInternal clamp mentions_unread (LOAD_FROM_UNREAD) (CG85)",
        marker="COLGRAM_CG85_GETMSGS_M2 = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                        // COLGRAM_CG81_GET_DIALOGS_CLAMP_MENTIONS = 1\n"
            "                        if (!DialogObject.isEncryptedDialog(dialog.id) && dialog.unread_mentions_count > 0) {\n"
            "                            dialog.unread_mentions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
            "                                    ApplicationLoader.applicationContext, currentAccount, dialog.id,\n"
            "                                    dialog.unread_mentions_count, dialog.top_message, -1, true);\n"
            "                        }",
        ],
        "                        // COLGRAM_CG81_GET_DIALOGS_CLAMP_MENTIONS = 1\n"
        "                        // COLGRAM_CG85_GET_DIALOGS_CLAMP_ALL = 1\n"
        "                        if (!DialogObject.isEncryptedDialog(dialog.id) && dialog.unread_mentions_count > 0) {\n"
        "                            dialog.unread_mentions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
        "                                    ApplicationLoader.applicationContext, currentAccount, dialog.id,\n"
        "                                    dialog.unread_mentions_count, dialog.top_message, -1, true, false);\n"
        "                        }",
        "MessagesStorage.getDialogs non-clearing mention clamp (CG85)",
        marker="COLGRAM_CG85_GET_DIALOGS_CLAMP_ALL = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                        dialog.folder_id = cursor.intValue(17);\n"
            "                        dialog.unread_reactions_count = cursor.intValue(19);\n"
            "                        long groupMessagesId = cursor.longValue(20);\n"
            "                        if (groupMessagesId != 0) {\n"
            "                            dialogsToLoadGroupMessages.add(new Pair<>(dialogId, groupMessagesId));\n"
            "                        }\n"
            "                        dialog.ttl_period = cursor.intValue(21);\n"
            "                        dialog.unread_poll_votes_count = cursor.intValue(22);",
        ],
        "                        dialog.folder_id = cursor.intValue(17);\n"
        "                        dialog.unread_reactions_count = cursor.intValue(19);\n"
        "                        long groupMessagesId = cursor.longValue(20);\n"
        "                        if (groupMessagesId != 0) {\n"
        "                            dialogsToLoadGroupMessages.add(new Pair<>(dialogId, groupMessagesId));\n"
        "                        }\n"
        "                        dialog.ttl_period = cursor.intValue(21);\n"
        "                        dialog.unread_poll_votes_count = cursor.intValue(22);\n"
        "                        // COLGRAM_CG85_GET_DIALOGS_REACT_POLL_CLAMP = 1\n"
        "                        if (!DialogObject.isEncryptedDialog(dialog.id)) {\n"
        "                            dialog.unread_reactions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadReactionsCount(\n"
        "                                    ApplicationLoader.applicationContext, currentAccount, dialog.id, 0L,\n"
        "                                    dialog.unread_reactions_count, dialog.top_message, false);\n"
        "                            dialog.unread_poll_votes_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadPollVotesCount(\n"
        "                                    ApplicationLoader.applicationContext, currentAccount, dialog.id, 0L,\n"
        "                                    dialog.unread_poll_votes_count, dialog.top_message, false);\n"
        "                        }",
        "MessagesStorage.getDialogs non-clearing reaction/poll clamp (CG85)",
        marker="COLGRAM_CG85_GET_DIALOGS_REACT_POLL_CLAMP = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                dialog.folder_id = cursor.intValue(17);\n"
            "                dialog.unread_reactions_count = cursor.intValue(19);\n"
            "                long groupMessagesId = cursor.longValue(20);\n"
            "                if (groupMessagesId != 0) {\n"
            "                    groupsToLoad.append(dialogId, groupMessagesId);\n"
            "                }\n"
            "                dialog.ttl_period = cursor.intValue(21);\n"
            "                dialog.unread_poll_votes_count = cursor.intValue(22);",
        ],
        "                dialog.folder_id = cursor.intValue(17);\n"
        "                dialog.unread_reactions_count = cursor.intValue(19);\n"
        "                long groupMessagesId = cursor.longValue(20);\n"
        "                if (groupMessagesId != 0) {\n"
        "                    groupsToLoad.append(dialogId, groupMessagesId);\n"
        "                }\n"
        "                dialog.ttl_period = cursor.intValue(21);\n"
        "                dialog.unread_poll_votes_count = cursor.intValue(22);\n"
        "                // COLGRAM_CG85_LOAD_DLGS1_CLAMP = 1\n"
        "                if (!DialogObject.isEncryptedDialog(dialog.id)) {\n"
        "                    dialog.unread_mentions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
        "                            ApplicationLoader.applicationContext, currentAccount, dialog.id,\n"
        "                            dialog.unread_mentions_count, dialog.top_message, -1, true, false);\n"
        "                    dialog.unread_reactions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadReactionsCount(\n"
        "                            ApplicationLoader.applicationContext, currentAccount, dialog.id, 0L,\n"
        "                            dialog.unread_reactions_count, dialog.top_message, false);\n"
        "                    dialog.unread_poll_votes_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadPollVotesCount(\n"
        "                            ApplicationLoader.applicationContext, currentAccount, dialog.id, 0L,\n"
        "                            dialog.unread_poll_votes_count, dialog.top_message, false);\n"
        "                }",
        "MessagesStorage loader-1 non-clearing mention/reaction/poll clamp (CG85)",
        marker="COLGRAM_CG85_LOAD_DLGS1_CLAMP = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                dialog.folder_id = cursor.intValue(15);\n"
            "                dialog.unread_reactions_count = cursor.intValue(17);\n"
            "                long groupMessagesId = cursor.longValue(18);\n"
            "                if (groupMessagesId != 0) {\n"
            "                    groupsToLoad.put(dialogId, groupMessagesId);\n"
            "                }\n"
            "                dialog.ttl_period = cursor.intValue(19);\n"
            "                dialog.unread_poll_votes_count = cursor.intValue(20);",
        ],
        "                dialog.folder_id = cursor.intValue(15);\n"
        "                dialog.unread_reactions_count = cursor.intValue(17);\n"
        "                long groupMessagesId = cursor.longValue(18);\n"
        "                if (groupMessagesId != 0) {\n"
        "                    groupsToLoad.put(dialogId, groupMessagesId);\n"
        "                }\n"
        "                dialog.ttl_period = cursor.intValue(19);\n"
        "                dialog.unread_poll_votes_count = cursor.intValue(20);\n"
        "                // COLGRAM_CG85_LOAD_DLGS2_CLAMP = 1\n"
        "                if (!DialogObject.isEncryptedDialog(dialog.id)) {\n"
        "                    dialog.unread_mentions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
        "                            ApplicationLoader.applicationContext, currentAccount, dialog.id,\n"
        "                            dialog.unread_mentions_count, dialog.top_message, -1, true, false);\n"
        "                    dialog.unread_reactions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadReactionsCount(\n"
        "                            ApplicationLoader.applicationContext, currentAccount, dialog.id, 0L,\n"
        "                            dialog.unread_reactions_count, dialog.top_message, false);\n"
        "                    dialog.unread_poll_votes_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadPollVotesCount(\n"
        "                            ApplicationLoader.applicationContext, currentAccount, dialog.id, 0L,\n"
        "                            dialog.unread_poll_votes_count, dialog.top_message, false);\n"
        "                }",
        "MessagesStorage loader-2 non-clearing mention/reaction/poll clamp (CG85)",
        marker="COLGRAM_CG85_LOAD_DLGS2_CLAMP = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                    dialog.folder_id = cursor.intValue(17);\n"
            "                    dialog.unread_reactions_count = cursor.intValue(19);\n"
            "                    dialog.ttl_period = cursor.intValue(21);\n"
            "                    dialog.unread_poll_votes_count = cursor.intValue(22);",
        ],
        "                    dialog.folder_id = cursor.intValue(17);\n"
        "                    dialog.unread_reactions_count = cursor.intValue(19);\n"
        "                    dialog.ttl_period = cursor.intValue(21);\n"
        "                    dialog.unread_poll_votes_count = cursor.intValue(22);\n"
        "                    // COLGRAM_CG85_LOAD_DLGS3_CLAMP = 1\n"
        "                    if (!DialogObject.isEncryptedDialog(dialog.id)) {\n"
        "                        dialog.unread_mentions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
        "                                ApplicationLoader.applicationContext, currentAccount, dialog.id,\n"
        "                                dialog.unread_mentions_count, dialog.top_message, -1, true, false);\n"
        "                        dialog.unread_reactions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadReactionsCount(\n"
        "                                ApplicationLoader.applicationContext, currentAccount, dialog.id, 0L,\n"
        "                                dialog.unread_reactions_count, dialog.top_message, false);\n"
        "                        dialog.unread_poll_votes_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadPollVotesCount(\n"
        "                                ApplicationLoader.applicationContext, currentAccount, dialog.id, 0L,\n"
        "                                dialog.unread_poll_votes_count, dialog.top_message, false);\n"
        "                    }",
        "MessagesStorage loader-3 non-clearing mention/reaction/poll clamp (CG85)",
        marker="COLGRAM_CG85_LOAD_DLGS3_CLAMP = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                            // COLGRAM_CG68_ANTIPING_LOAD_TOPICS_CLAMP = 1\n"
            "                            if (topic.unread_mentions_count > 0\n"
            "                                    && org.colgram.core.ColgramLocalReadStore.hasLocalMentionState(ApplicationLoader.applicationContext, currentAccount, dialogId)) {\n"
            "                                topic.unread_mentions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
            "                                        ApplicationLoader.applicationContext, currentAccount, dialogId,\n"
            "                                        topic.unread_mentions_count, topic.top_message, -1, true);\n"
            "                            }\n"
            "                            topic.unread_reactions_count = cursor.intValue(6);\n"
            "                            topic.read_outbox_max_id = cursor.intValue(7);\n"
            "                            topic.pinnedOrder = cursor.intValue(8) - 1;\n"
            "                            topic.pinned = topic.pinnedOrder >= 0;\n"
            "                            topic.totalMessagesCount = cursor.intValue(9);\n"
            "                            topic.nopaid_messages_exception = cursor.intValue(10) != 0;\n"
            "                            topic.unread_poll_votes_count = cursor.intValue(11);",
        ],
        "                            // COLGRAM_CG68_ANTIPING_LOAD_TOPICS_CLAMP = 1\n"
        "                            // COLGRAM_CG85_LOAD_TOPICS_REACT_POLL = 1\n"
        "                            if (topic.unread_mentions_count > 0) {\n"
        "                                topic.unread_mentions_count = org.colgram.core.ColgramLocalReadStore.clampServerTopicUnreadMentionsCount(\n"
        "                                        ApplicationLoader.applicationContext, currentAccount, dialogId, topic.id,\n"
        "                                        topic.unread_mentions_count, topic.top_message, false);\n"
        "                            }\n"
        "                            topic.unread_reactions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadReactionsCount(\n"
        "                                    ApplicationLoader.applicationContext, currentAccount, dialogId, topic.id,\n"
        "                                    cursor.intValue(6), topic.top_message, false);\n"
        "                            topic.read_outbox_max_id = cursor.intValue(7);\n"
        "                            topic.pinnedOrder = cursor.intValue(8) - 1;\n"
        "                            topic.pinned = topic.pinnedOrder >= 0;\n"
        "                            topic.totalMessagesCount = cursor.intValue(9);\n"
        "                            topic.nopaid_messages_exception = cursor.intValue(10) != 0;\n"
        "                            topic.unread_poll_votes_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadPollVotesCount(\n"
        "                                    ApplicationLoader.applicationContext, currentAccount, dialogId, topic.id,\n"
        "                                    cursor.intValue(11), topic.top_message, false);",
        "MessagesStorage.loadTopics non-clearing mention/reaction/poll clamp (CG85)",
        marker="COLGRAM_CG85_LOAD_TOPICS_REACT_POLL = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    return changed


def _patch_topics_controller(msg_dir: str, eol_patch_fn) -> int:
    path = os.path.join(msg_dir, "TopicsController.java")
    changed = 0

    changed += int(_patch_once(
        path,
        [
            "    // colgram-cg74-clamp-topic-read\n"
            "    private void colgramClampTopicLocalRead(long chatId, TLRPC.TL_forumTopic topic) {\n"
            "        if (topic == null) {\n"
            "            return;\n"
            "        }\n"
            "        long dialogId = chatId > 0 ? -chatId : chatId;\n"
            "        // COLGRAM_CG81_TOPIC_CLAMP_MENTIONS = 1\n"
            "        if (topic.unread_mentions_count > 0) {\n"
            "            topic.unread_mentions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
            "                    ApplicationLoader.applicationContext, currentAccount, dialogId,\n"
            "                    topic.unread_mentions_count, topic.top_message, -1, true);\n"
            "        }\n"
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
            "    }",
        ],
        "    // colgram-cg74-clamp-topic-read\n"
        "    private void colgramClampTopicLocalRead(long chatId, TLRPC.TL_forumTopic topic) {\n"
        "        colgramClampTopicLocalRead(chatId, topic, true);\n"
        "    }\n\n"
        "    private void colgramClampTopicLocalRead(long chatId, TLRPC.TL_forumTopic topic, boolean allowClearCaughtUp) {\n"
        "        // COLGRAM_CG85_TOPIC_CLAMP_NON_DESTRUCTIVE = 1\n"
        "        if (topic == null) {\n"
        "            return;\n"
        "        }\n"
        "        long dialogId = chatId > 0 ? -chatId : chatId;\n"
        "        boolean colgramCanClear = allowClearCaughtUp && !org.colgram.core.ColgramLocalReadStore.isDialogObjectClamped(topic);\n"
        "        // COLGRAM_CG81_TOPIC_CLAMP_MENTIONS = 1\n"
        "        topic.unread_mentions_count = org.colgram.core.ColgramLocalReadStore.clampServerTopicUnreadMentionsCount(\n"
        "                ApplicationLoader.applicationContext, currentAccount, dialogId, topic.id,\n"
        "                topic.unread_mentions_count, topic.top_message, colgramCanClear);\n"
        "        topic.unread_reactions_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadReactionsCount(\n"
        "                ApplicationLoader.applicationContext, currentAccount, dialogId, topic.id,\n"
        "                topic.unread_reactions_count, topic.top_message, colgramCanClear);\n"
        "        topic.unread_poll_votes_count = org.colgram.core.ColgramLocalReadStore.clampServerUnreadPollVotesCount(\n"
        "                ApplicationLoader.applicationContext, currentAccount, dialogId, topic.id,\n"
        "                topic.unread_poll_votes_count, topic.top_message, colgramCanClear);\n"
        "        int localTopicMax = org.colgram.core.ColgramLocalReadStore.getLocalTopicReadMax(\n"
        "                ApplicationLoader.applicationContext, currentAccount, dialogId, topic.id);\n"
        "        if (localTopicMax > 0) {\n"
        "            if (topic.read_inbox_max_id >= localTopicMax) {\n"
        "                if (colgramCanClear) {\n"
        "                    org.colgram.core.ColgramLocalReadStore.clearTopicIfCaughtUp(\n"
        "                            ApplicationLoader.applicationContext, currentAccount, dialogId, topic.id, topic.read_inbox_max_id);\n"
        "                }\n"
        "            } else if (org.colgram.core.ColgramConfig.isGhostReadEnabled() || localTopicMax > 0) {\n"
        "                topic.read_inbox_max_id = localTopicMax;\n"
        "                if (topic.top_message > 0 && topic.top_message <= localTopicMax) {\n"
        "                    topic.unread_count = 0;\n"
        "                } else if (topic.top_message > localTopicMax) {\n"
        "                    topic.unread_count = Math.min(topic.unread_count, Math.max(0, topic.top_message - localTopicMax));\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        org.colgram.core.ColgramLocalReadStore.markDialogObjectClamped(topic);\n"
        "    }",
        "TopicsController.colgramClampTopicLocalRead non-destructive mention/reaction/poll clamp (CG85)",
        marker="COLGRAM_CG85_TOPIC_CLAMP_NON_DESTRUCTIVE = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                colgramClampTopicLocalRead(chatId, newTopic); // colgram-cg74-process-topics-clamp",
        ],
        "                colgramClampTopicLocalRead(chatId, newTopic, !fromCache); // colgram-cg74-process-topics-clamp COLGRAM_CG85_PROCESS_TOPICS_ARG = 1",
        "TopicsController.processTopics gate clear on !fromCache (CG85)",
        marker="COLGRAM_CG85_PROCESS_TOPICS_ARG = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                colgramClampTopicLocalRead(chatId, list.get(ti));",
        ],
        "                colgramClampTopicLocalRead(chatId, list.get(ti), false); // COLGRAM_CG85_SAVE_TOPICS_NO_CLEAR = 1",
        "TopicsController.saveTopics non-clearing clamp (CG85)",
        marker="COLGRAM_CG85_SAVE_TOPICS_NO_CLEAR = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                        colgramClampTopicLocalRead(-update.dialogId, topic); // colgram-cg74-update-topic-clamp",
        ],
        "                        colgramClampTopicLocalRead(-update.dialogId, topic, false); // colgram-cg74-update-topic-clamp COLGRAM_CG85_UPDATE_TOPIC_NO_CLEAR = 1",
        "TopicsController.processUpdate non-clearing clamp (CG85)",
        marker="COLGRAM_CG85_UPDATE_TOPIC_NO_CLEAR = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    return changed


def _patch_chat_activity(ui_dir: str, eol_patch_fn) -> int:
    path = os.path.join(ui_dir, "ChatActivity.java")
    changed = 0

    # 1. Helper fields and methods right beside colgramSpamMentionEmptyRetries.
    changed += int(_patch_once(
        path,
        [
            "    private int colgramSpamMentionEmptyRetries = 0;",
        ],
        "    private int colgramSpamMentionEmptyRetries = 0;\n"
        "    // COLGRAM_CG85_CHAT_HELPERS = 1\n"
        "    private int colgramPendingReactionJumpMsgId = 0;\n\n"
        "    private int colgramMaxUnreadReactionDate(MessageObject mo) {\n"
        "        int maxDate = 0;\n"
        "        if (mo != null && mo.messageOwner != null && mo.messageOwner.reactions != null && mo.messageOwner.reactions.recent_reactions != null) {\n"
        "            for (int i = 0; i < mo.messageOwner.reactions.recent_reactions.size(); i++) {\n"
        "                TLRPC.MessagePeerReaction pr = mo.messageOwner.reactions.recent_reactions.get(i);\n"
        "                if (pr != null && pr.unread && pr.date > maxDate) {\n"
        "                    maxDate = pr.date;\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        return maxDate > 0 ? maxDate : getConnectionsManager().getCurrentTime();\n"
        "    }\n\n"
        "    private void colgramSyncPartialReactionState(int msgId, int maxUnreadDate) {\n"
        "        if (msgId > 0 && org.colgram.core.ColgramHookHandler.shouldPreventReadReceipt(dialog_id)) {\n"
        "            org.colgram.core.ColgramLocalReadStore.recordLocalMessageReactionRead(\n"
        "                    ApplicationLoader.applicationContext, currentAccount, dialog_id, getTopicId(), msgId, maxUnreadDate);\n"
        "        }\n"
        "        if (reactionsMentionCount > 0) {\n"
        "            long tid = getTopicId();\n"
        "            if (tid == 0) {\n"
        "                TLRPC.Dialog dlg = getMessagesController().dialogs_dict.get(dialog_id);\n"
        "                if (dlg != null) {\n"
        "                    dlg.unread_reactions_count = reactionsMentionCount;\n"
        "                    org.colgram.core.ColgramLocalReadStore.markDialogObjectClamped(dlg);\n"
        "                }\n"
        "            } else {\n"
        "                getMessagesController().getTopicsController().updateReactionsUnread(dialog_id, tid, reactionsMentionCount, false);\n"
        "            }\n"
        "            getMessagesStorage().updateUnreadReactionsCount(dialog_id, tid, reactionsMentionCount);\n"
        "        }\n"
        "    }\n\n"
        "    private void colgramConsumePendingReactionJumpIfRead(MessageObject message) {\n"
        "        if (colgramPendingReactionJumpMsgId == 0 || message == null || message.getId() != colgramPendingReactionJumpMsgId) {\n"
        "            return;\n"
        "        }\n"
        "        if (MessageObject.hasUnreadReactions(message.messageOwner)) {\n"
        "            return;\n"
        "        }\n"
        "        colgramPendingReactionJumpMsgId = 0;\n"
        "        if (reactionsMentionCount > 0) {\n"
        "            reactionsMentionCount--;\n"
        "        }\n"
        "        colgramSyncPartialReactionState(message.getId(), colgramMaxUnreadReactionDate(message));\n"
        "        if (reactionsMentionCount <= 0) {\n"
        "            reactionsMentionCount = 0;\n"
        "            getMessagesController().markReactionsAsRead(dialog_id, getTopicId());\n"
        "        }\n"
        "        updateReactionsMentionButton(true);\n"
        "    }",
        "ChatActivity add reaction jump/partial-sync helpers (CG85)",
        marker="COLGRAM_CG85_CHAT_HELPERS = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    # 2. Non-clearing initial clamps for reactionsMentionCount & pollVotesMentionCount in createView.
    changed += int(_patch_once(
        path,
        [
            "        if (isTopic) {\n"
            "            reactionsMentionCount = forumTopic.unread_reactions_count;\n"
            "            pollVotesMentionCount = forumTopic.unread_poll_votes_count;\n"
            "            updateReactionsMentionButton(false);\n"
            "            updatePollVotesMentionButton(false);\n"
            "        } else {\n"
            "            TLRPC.Dialog dialog = getMessagesController().dialogs_dict.get(dialog_id);\n"
            "            if (dialog != null) {\n"
            "                reactionsMentionCount = dialog.unread_reactions_count;\n"
            "                pollVotesMentionCount = dialog.unread_poll_votes_count;\n"
            "                updateReactionsMentionButton(false);\n"
            "                updatePollVotesMentionButton(false);\n"
            "            }\n"
            "        }",
        ],
        "        // COLGRAM_CG85_CHAT_INIT_CLAMP = 1\n"
        "        if (isTopic) {\n"
        "            reactionsMentionCount = org.colgram.core.ColgramLocalReadStore.clampServerUnreadReactionsCount(\n"
        "                    ApplicationLoader.applicationContext, currentAccount, dialog_id, getTopicId(),\n"
        "                    forumTopic.unread_reactions_count, forumTopic.top_message, false);\n"
        "            pollVotesMentionCount = org.colgram.core.ColgramLocalReadStore.clampServerUnreadPollVotesCount(\n"
        "                    ApplicationLoader.applicationContext, currentAccount, dialog_id, getTopicId(),\n"
        "                    forumTopic.unread_poll_votes_count, forumTopic.top_message, false);\n"
        "            updateReactionsMentionButton(false);\n"
        "            updatePollVotesMentionButton(false);\n"
        "        } else {\n"
        "            TLRPC.Dialog dialog = getMessagesController().dialogs_dict.get(dialog_id);\n"
        "            if (dialog != null) {\n"
        "                reactionsMentionCount = org.colgram.core.ColgramLocalReadStore.clampServerUnreadReactionsCount(\n"
        "                        ApplicationLoader.applicationContext, currentAccount, dialog_id, 0L,\n"
        "                        dialog.unread_reactions_count, dialog.top_message, false);\n"
        "                pollVotesMentionCount = org.colgram.core.ColgramLocalReadStore.clampServerUnreadPollVotesCount(\n"
        "                        ApplicationLoader.applicationContext, currentAccount, dialog_id, 0L,\n"
        "                        dialog.unread_poll_votes_count, dialog.top_message, false);\n"
        "                updateReactionsMentionButton(false);\n"
        "                updatePollVotesMentionButton(false);\n"
        "            }\n"
        "        }",
        "ChatActivity.createView non-clearing initial reaction/poll clamp (CG85)",
        marker="COLGRAM_CG85_CHAT_INIT_CLAMP = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    # 3. Record per-message reaction read & persist partial count in updateMessagesVisiblePart (ChatMessageCell & ChatActionCell).
    changed += int(_patch_once(
        path,
        [
            "                if (messageObject != null && fragmentOpened && openAnimationEnded && (chatListItemAnimator == null || !chatListItemAnimator.isRunning()) && messageCell.checkUnreadReactions(clipTop, chatListView.getMeasuredHeight() - blurredViewBottomOffset)) {\n"
            "                    reactionsMentionCount--;\n"
            "                    getMessagesStorage().markMessageReactionsAsRead(getDialogId(), getTopicId(), messageObject.getId());\n"
            "                    if (reactionsMentionCount <= 0) {\n"
            "                        getMessagesController().markReactionsAsRead(dialog_id, getTopicId());\n"
            "                    }\n"
            "                    if (reactionsMentionCount >= 0) {\n"
            "                        TLRPC.MessagePeerReaction reaction = messageCell.getMessageObject().getRandomUnreadReaction();\n"
            "                        if (reaction != null) {\n"
            "                            ReactionsLayoutInBubble.VisibleReaction visibleReaction =  ReactionsLayoutInBubble.VisibleReaction.fromTL(reaction.reaction);\n"
            "                            ReactionsEffectOverlay.show(ChatActivity.this, null, messageCell, null, 0, 0, visibleReaction, currentAccount, reaction.big ? ReactionsEffectOverlay.LONG_ANIMATION : ReactionsEffectOverlay.SHORT_ANIMATION);\n"
            "                            ReactionsEffectOverlay.startAnimation();\n"
            "                        }\n"
            "                        messageCell.markReactionsAsRead();\n"
            "                    } else {\n"
            "                        messageCell.markReactionsAsRead();\n"
            "                        reactionsMentionCount = 0;\n"
            "                    }\n"
            "                    updateReactionsMentionButton(true);\n"
            "                }",
        ],
        "                if (messageObject != null && fragmentOpened && openAnimationEnded && (chatListItemAnimator == null || !chatListItemAnimator.isRunning()) && messageCell.checkUnreadReactions(clipTop, chatListView.getMeasuredHeight() - blurredViewBottomOffset)) {\n"
        "                    // COLGRAM_CG85_VISIBLE_REACT_CELL = 1\n"
        "                    int colgramMaxReactDate = colgramMaxUnreadReactionDate(messageObject);\n"
        "                    if (colgramPendingReactionJumpMsgId == messageObject.getId()) {\n"
        "                        colgramPendingReactionJumpMsgId = 0;\n"
        "                    }\n"
        "                    reactionsMentionCount = Math.max(0, reactionsMentionCount - 1);\n"
        "                    colgramSyncPartialReactionState(messageObject.getId(), colgramMaxReactDate);\n"
        "                    getMessagesStorage().markMessageReactionsAsRead(getDialogId(), getTopicId(), messageObject.getId());\n"
        "                    if (reactionsMentionCount <= 0) {\n"
        "                        getMessagesController().markReactionsAsRead(dialog_id, getTopicId());\n"
        "                    }\n"
        "                    TLRPC.MessagePeerReaction reaction = messageCell.getMessageObject().getRandomUnreadReaction();\n"
        "                    if (reaction != null) {\n"
        "                        ReactionsLayoutInBubble.VisibleReaction visibleReaction =  ReactionsLayoutInBubble.VisibleReaction.fromTL(reaction.reaction);\n"
        "                        ReactionsEffectOverlay.show(ChatActivity.this, null, messageCell, null, 0, 0, visibleReaction, currentAccount, reaction.big ? ReactionsEffectOverlay.LONG_ANIMATION : ReactionsEffectOverlay.SHORT_ANIMATION);\n"
        "                        ReactionsEffectOverlay.startAnimation();\n"
        "                    }\n"
        "                    messageCell.markReactionsAsRead();\n"
        "                    updateReactionsMentionButton(true);\n"
        "                }",
        "ChatActivity.updateMessagesVisiblePart persist per-message reaction read (ChatMessageCell) (CG85)",
        marker="COLGRAM_CG85_VISIBLE_REACT_CELL = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                if (messageObject != null && fragmentOpened && openAnimationEnded && (chatListItemAnimator == null || !chatListItemAnimator.isRunning()) && cell.checkUnreadReactions(clipTop, chatListView.getMeasuredHeight() - blurredViewBottomOffset)) {\n"
            "                    reactionsMentionCount--;\n"
            "                    getMessagesStorage().markMessageReactionsAsRead(getDialogId(), getTopicId(), messageObject.getId());\n"
            "                    if (reactionsMentionCount <= 0) {\n"
            "                        getMessagesController().markReactionsAsRead(dialog_id, getTopicId());\n"
            "                    }\n"
            "                    if (reactionsMentionCount >= 0) {\n"
            "                        TLRPC.MessagePeerReaction reaction = cell.getMessageObject().getRandomUnreadReaction();\n"
            "                        if (reaction != null) {\n"
            "                            ReactionsLayoutInBubble.VisibleReaction visibleReaction =  ReactionsLayoutInBubble.VisibleReaction.fromTL(reaction.reaction);\n"
            "                            ReactionsEffectOverlay.show(ChatActivity.this, null, cell, null, 0, 0, visibleReaction, currentAccount, reaction.big ? ReactionsEffectOverlay.LONG_ANIMATION : ReactionsEffectOverlay.SHORT_ANIMATION);\n"
            "                            ReactionsEffectOverlay.startAnimation();\n"
            "                        }\n"
            "                        cell.markReactionsAsRead();\n"
            "                    } else {\n"
            "                        reactionsMentionCount = 0;\n"
            "                    }\n"
            "                    updateReactionsMentionButton(true);\n"
            "                }",
        ],
        "                if (messageObject != null && fragmentOpened && openAnimationEnded && (chatListItemAnimator == null || !chatListItemAnimator.isRunning()) && cell.checkUnreadReactions(clipTop, chatListView.getMeasuredHeight() - blurredViewBottomOffset)) {\n"
        "                    // COLGRAM_CG85_VISIBLE_REACT_ACTION = 1\n"
        "                    int colgramMaxReactDate = colgramMaxUnreadReactionDate(messageObject);\n"
        "                    if (colgramPendingReactionJumpMsgId == messageObject.getId()) {\n"
        "                        colgramPendingReactionJumpMsgId = 0;\n"
        "                    }\n"
        "                    reactionsMentionCount = Math.max(0, reactionsMentionCount - 1);\n"
        "                    colgramSyncPartialReactionState(messageObject.getId(), colgramMaxReactDate);\n"
        "                    getMessagesStorage().markMessageReactionsAsRead(getDialogId(), getTopicId(), messageObject.getId());\n"
        "                    if (reactionsMentionCount <= 0) {\n"
        "                        getMessagesController().markReactionsAsRead(dialog_id, getTopicId());\n"
        "                    }\n"
        "                    TLRPC.MessagePeerReaction reaction = cell.getMessageObject().getRandomUnreadReaction();\n"
        "                    if (reaction != null) {\n"
        "                        ReactionsLayoutInBubble.VisibleReaction visibleReaction =  ReactionsLayoutInBubble.VisibleReaction.fromTL(reaction.reaction);\n"
        "                        ReactionsEffectOverlay.show(ChatActivity.this, null, cell, null, 0, 0, visibleReaction, currentAccount, reaction.big ? ReactionsEffectOverlay.LONG_ANIMATION : ReactionsEffectOverlay.SHORT_ANIMATION);\n"
        "                        ReactionsEffectOverlay.startAnimation();\n"
        "                    }\n"
        "                    cell.markReactionsAsRead();\n"
        "                    updateReactionsMentionButton(true);\n"
        "                }",
        "ChatActivity.updateMessagesVisiblePart persist per-message reaction read (ChatActionCell) (CG85)",
        marker="COLGRAM_CG85_VISIBLE_REACT_ACTION = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    # 4. Sync reaction reads in dialogsUnreadReactionsCounterChanged.
    changed += int(_patch_once(
        path,
        [
            "                        if (cell != null && reactionsMentionCount > 0) {\n"
            "                            reactionsMentionCount--;\n"
            "                            getMessagesStorage().markMessageReactionsAsRead(getDialogId(), getTopicId(), messageId);\n"
            "                            AndroidUtilities.runOnUIThread(() -> {\n"
            "                                playReactionAnimation(messageId);\n"
            "                            }, 200);\n"
            "                        }",
        ],
        "                        if (cell != null && reactionsMentionCount > 0) {\n"
        "                            // COLGRAM_CG85_LIVE_REACT_COUNTER_SYNC = 1\n"
        "                            reactionsMentionCount--;\n"
        "                            MessageObject colgramRmo = cell instanceof ChatMessageCell ? ((ChatMessageCell) cell).getMessageObject() : (cell instanceof ChatActionCell ? ((ChatActionCell) cell).getMessageObject() : null);\n"
        "                            colgramSyncPartialReactionState(messageId, colgramMaxUnreadReactionDate(colgramRmo));\n"
        "                            getMessagesStorage().markMessageReactionsAsRead(getDialogId(), getTopicId(), messageId);\n"
        "                            AndroidUtilities.runOnUIThread(() -> {\n"
        "                                playReactionAnimation(messageId);\n"
        "                            }, 200);\n"
        "                        }",
        "ChatActivity.dialogsUnreadReactionsCounterChanged persist local reaction read (CG85)",
        marker="COLGRAM_CG85_LIVE_REACT_COUNTER_SYNC = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    # 5. Track pending reaction jump ID when tapping BUTTON_REACTIONS.
    changed += int(_patch_once(
        path,
        [
            "                } else {\n"
            "                    updateReactionsMentionButton(true);\n"
            "                    scrollToMessageId(messageId, 0, false, 0, true, 0);\n"
            "                }",
        ],
        "                } else {\n"
        "                    colgramPendingReactionJumpMsgId = messageId; // COLGRAM_CG85_PENDING_REACT_JUMP = 1\n"
        "                    updateReactionsMentionButton(true);\n"
        "                    scrollToMessageId(messageId, 0, false, 0, true, 0);\n"
        "                }",
        "ChatActivity.BUTTON_REACTIONS record colgramPendingReactionJumpMsgId (CG85)",
        marker="COLGRAM_CG85_PENDING_REACT_JUMP = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    # 6. Handle already-visible unread mention & pending reaction jump in scrollToMessageId(found=true).
    changed += int(_patch_once(
        path,
        [
            "                boolean found = false;\n"
            "                int offsetY = 0;\n"
            "                int count = chatListView.getChildCount();\n"
            "                for (int a = 0; a < count; a++) {\n"
            "                    View view = chatListView.getChildAt(a);\n"
            "                    if (view instanceof ChatMessageCell) {\n"
            "                        ChatMessageCell cell = (ChatMessageCell) view;\n"
            "                        MessageObject messageObject = cell.getMessageObject();\n"
            "                        if (messageObject != null && messageObject.getId() == object.getId()) {\n"
            "                            found = true;\n"
            "                            view.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED);\n"
            "                            offsetY = scrollOffsetForQuote(messageObject);\n"
            "                        }\n"
            "                    } else if (view instanceof ChatActionCell) {\n"
            "                        ChatActionCell cell = (ChatActionCell) view;\n"
            "                        MessageObject messageObject = cell.getMessageObject();\n"
            "                        if (messageObject != null && messageObject.getId() == object.getId()) {\n"
            "                            found = true;\n"
            "                            view.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED);\n"
            "                        }\n"
            "                    }\n\n"
            "                    if (found) {",
        ],
        "                boolean found = false;\n"
        "                MessageObject colgramFoundMo = null; // COLGRAM_CG85_SCROLL_FOUND_READ = 1\n"
        "                int offsetY = 0;\n"
        "                int count = chatListView.getChildCount();\n"
        "                for (int a = 0; a < count; a++) {\n"
        "                    View view = chatListView.getChildAt(a);\n"
        "                    if (view instanceof ChatMessageCell) {\n"
        "                        ChatMessageCell cell = (ChatMessageCell) view;\n"
        "                        MessageObject messageObject = cell.getMessageObject();\n"
        "                        if (messageObject != null && messageObject.getId() == object.getId()) {\n"
        "                            found = true;\n"
        "                            colgramFoundMo = messageObject;\n"
        "                            view.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED);\n"
        "                            offsetY = scrollOffsetForQuote(messageObject);\n"
        "                        }\n"
        "                    } else if (view instanceof ChatActionCell) {\n"
        "                        ChatActionCell cell = (ChatActionCell) view;\n"
        "                        MessageObject messageObject = cell.getMessageObject();\n"
        "                        if (messageObject != null && messageObject.getId() == object.getId()) {\n"
        "                            found = true;\n"
        "                            colgramFoundMo = messageObject;\n"
        "                            view.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED);\n"
        "                        }\n"
        "                    }\n\n"
        "                    if (found) {\n"
        "                        if (colgramFoundMo != null && !inPreviewMode && chatMode == 0) {\n"
        "                            if (colgramFoundMo.messageOwner != null && colgramFoundMo.messageOwner.media_unread && colgramFoundMo.messageOwner.mentioned\n"
        "                                    && !colgramFoundMo.isVoice() && !colgramFoundMo.isRoundVideo()) {\n"
        "                                newMentionsCount--;\n"
        "                                if (newMentionsCount <= 0) {\n"
        "                                    newMentionsCount = 0;\n"
        "                                    hasAllMentionsLocal = true;\n"
        "                                    showMentionDownButton(false, true);\n"
        "                                } else {\n"
        "                                    sideControlsButtonsLayout.setButtonCount(ChatActivitySideControlsButtonsLayout.BUTTON_MENTION, newMentionsCount, true);\n"
        "                                }\n"
        "                                getMessagesController().markMentionMessageAsRead(colgramFoundMo.getId(), ChatObject.isChannel(currentChat) ? currentChat.id : 0, dialog_id);\n"
        "                                colgramFoundMo.setContentIsRead();\n"
        "                                if (view instanceof ChatMessageCell) {\n"
        "                                    ((ChatMessageCell) view).setHighlightedAnimated();\n"
        "                                }\n"
        "                            }\n"
        "                            colgramConsumePendingReactionJumpIfRead(colgramFoundMo);\n"
        "                        }",
        "ChatActivity.scrollToMessageId mark already-visible mention & pending reaction jump (CG85)",
        marker="COLGRAM_CG85_SCROLL_FOUND_READ = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    # 7. Consume pending reaction jump in onBindViewHolder if already marked unread=false.
    changed += int(_patch_once(
        path,
        [
            "                MessageObject message = messages.get(position - messagesStartRow);\n"
            "                View view = holder.itemView;\n"
            "                if (message != null && message.messageOwner != null && message.messageOwner.media_unread && message.messageOwner.mentioned) {",
        ],
        "                MessageObject message = messages.get(position - messagesStartRow);\n"
        "                View view = holder.itemView;\n"
        "                if (!inPreviewMode && chatMode == 0 && message != null) {\n"
        "                    colgramConsumePendingReactionJumpIfRead(message); // COLGRAM_CG85_BIND_REACT_JUMP = 1\n"
        "                }\n"
        "                if (message != null && message.messageOwner != null && message.messageOwner.media_unread && message.messageOwner.mentioned) {",
        "ChatActivity.onBindViewHolder consume pending reaction jump (CG85)",
        marker="COLGRAM_CG85_BIND_REACT_JUMP = 1",
        eol_patch_fn=eol_patch_fn,
    ))

    return changed


def apply(repo_path: str, eol_patch_fn=None) -> int:
    msg_dir = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger")
    ui_dir = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui")
    total = 0
    total += _patch_messages_controller(msg_dir, eol_patch_fn)
    total += _patch_messages_storage(msg_dir, eol_patch_fn)
    total += _patch_topics_controller(msg_dir, eol_patch_fn)
    total += _patch_chat_activity(ui_dir, eol_patch_fn)
    return total


if __name__ == "__main__":
    import sys

    target = sys.argv[1] if len(sys.argv) > 1 else os.path.join(
        os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "Telegram-Src"
    )
    print(f"cg85_reaction_mention_read_persist_patches: applied {apply(target)} changes to {target}")
