# -*- coding: utf-8 -*-
"""CG82 Anti-Ping Server-Side Clearing & Raw Mentions Reconciliation patch module.

Patches MessagesController.java with 2-pass idempotent, EOL-preserving hooks while
preserving all existing CG34/CG65/CG68/CG74/CG81 markers:
1. colgramClampDialogLocalRead(): init dialog.id if 0L and record raw pre-clamp server
   unread_mentions_count in ColgramNativeColemailerBridge before clamping.
2. colgramParallelPeerDialogs(): init dialog.id before clamping, capture raw server
   unread_mentions_count, and reconcile using raw count.
3. TL_updates_channelDifferenceTooLong: init colgramTooLongDialog.id if 0L and record
   raw server unread_mentions_count before clamping.
4. All 6 UI-thread dialog-loader reconcile loops: raise cap 12 -> 64 and reconcile
   using max(dialog.unread_mentions_count, getKnownServerUnreadMentions).
5. reloadMentionsCountForChannel(): record/clear raw server count before clamping and
   reconcile using raw count.
6. markMentionsAsRead(): guard empty InputPeer and clear tracked server count on success.
7. didUpdateConnectionState(): trigger reconcilePendingMentionsOnConnect on connect.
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
    description: str,
    marker: str,
    eol_patch_fn: Optional[Callable[[str, str, str, str], bool]] = None,
) -> bool:
    if not os.path.isfile(path):
        if eol_patch_fn is not None:
            return bool(eol_patch_fn(path, targets[0], replacement, description))
        raise FileNotFoundError(f"Missing target for {description}: {path}")
    norm, eol = _read_norm(path)
    if marker in norm:
        return False
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    _repl_n = replacement.replace("\r\n", "\n")
    for tgt in targets:
        tgt_n = tgt.replace("\r\n", "\n")
        matched = _tlm.find_matching_anchor(norm, tgt_n, _repl_n)
        if matched is not None:
            m_old, m_new = matched
            if eol_patch_fn is not None:
                return bool(eol_patch_fn(path, m_old, m_new, description))
            updated = norm.replace(m_old, m_new, 1)
            return _write_norm(path, updated, eol)
    if eol_patch_fn is not None:
        return bool(eol_patch_fn(path, targets[0], replacement, description))
    raise RuntimeError(f"CG82 patch anchor missed: {description} in {path}")


def _patch_messages_controller(repo_path: str, eol_patch_fn=None) -> int:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger",
        "MessagesController.java",
    )
    changed = 0

    # 1a. Initialize dialog.id inside colgramClampDialogLocalRead after the CG68 folder-dialog guard anchor.
    if _patch_once(
        path,
        [
            "    private void colgramClampDialogLocalRead(TLRPC.Dialog d) {\n"
            "        if (d == null || DialogObject.isEncryptedDialog(d.id) || DialogObject.isFolderDialogId(d.id)) {\n"
            "            return;\n"
            "        }\n"
            "        // colgram-cg34-clamp-dialog-mentions",
        ],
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
        "        // colgram-cg34-clamp-dialog-mentions",
        "MessagesController.colgramClampDialogLocalRead init dialog.id when 0 (CG82)",
        marker="COLGRAM_CG82_CLAMP_INIT_DIALOG_ID = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 1b. Record raw server unread_mentions_count BEFORE clamping to local state.
    if _patch_once(
        path,
        [
            "        if (d.unread_mentions_count <= 0) {\n"
            "            org.colgram.core.ColgramLocalReadStore.clearMentionsIfCaughtUp(ApplicationLoader.applicationContext, currentAccount, d.id, 0);",
        ],
        "        // COLGRAM_CG82_RECORD_SERVER_MENTIONS = 1\n"
        "        if (d.id < 0L && d.unread_mentions_count > 0) {\n"
        "            ColgramNativeColemailerBridge.recordServerUnreadMentions(currentAccount, d.id, d.unread_mentions_count);\n"
        "        }\n"
        "        if (d.unread_mentions_count <= 0) {\n"
        "            org.colgram.core.ColgramLocalReadStore.clearMentionsIfCaughtUp(ApplicationLoader.applicationContext, currentAccount, d.id, 0);",
        "MessagesController.colgramClampDialogLocalRead record raw server mentions before clamp (CG82)",
        marker="COLGRAM_CG82_RECORD_SERVER_MENTIONS = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 2. colgramParallelPeerDialogs: init dialog.id & reconcile using raw pre-clamp server count.
    if _patch_once(
        path,
        [
            "                                    TLRPC.Dialog dialog = res.dialogs.get(0);\n"
            "                                    // COLGRAM_CG65_ANTIPING_PEER_DIALOG_CLAMP = 1\n"
            "                                    colgramClampDialogLocalRead(dialog);\n"
            "                                    if (dialog.unread_mentions_count > 0) {\n"
            "                                        ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, dialog);\n"
            "                                    }",
        ],
        "                                    TLRPC.Dialog dialog = res.dialogs.get(0);\n"
        "                                    // COLGRAM_CG82_PEER_DIALOG_RAW_RECONCILE = 1\n"
        "                                    if (dialog.id == 0L) {\n"
        "                                        DialogObject.initDialog(dialog);\n"
        "                                        if (dialog.id == 0L) dialog.id = dialogId;\n"
        "                                    }\n"
        "                                    final int colgramPeerRawMentions = dialog.unread_mentions_count;\n"
        "                                    // COLGRAM_CG65_ANTIPING_PEER_DIALOG_CLAMP = 1\n"
        "                                    colgramClampDialogLocalRead(dialog);\n"
        "                                    if (dialog.id < 0L && colgramPeerRawMentions > 0) {\n"
        "                                        ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, dialog.id, colgramPeerRawMentions);\n"
        "                                    }",
        "MessagesController.colgramParallelPeerDialogs init id and reconcile raw server mentions (CG82)",
        marker="COLGRAM_CG82_PEER_DIALOG_RAW_RECONCILE = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 3. TL_updates_channelDifferenceTooLong: init dialog.id & record raw count before clamp.
    if _patch_once(
        path,
        [
            "                            final TLRPC.Dialog colgramTooLongDialog = ((TLRPC.TL_updates_channelDifferenceTooLong) res).dialog;\n"
            "                            colgramClampDialogLocalRead(colgramTooLongDialog); // colgram-cg74-clamp-chdiff-tl-dlg",
        ],
        "                            final TLRPC.Dialog colgramTooLongDialog = ((TLRPC.TL_updates_channelDifferenceTooLong) res).dialog;\n"
        "                            // COLGRAM_CG82_CHDIFF_TOOLONG_INIT_ID = 1\n"
        "                            if (colgramTooLongDialog != null) {\n"
        "                                if (colgramTooLongDialog.id == 0L) {\n"
        "                                    DialogObject.initDialog(colgramTooLongDialog);\n"
        "                                    if (colgramTooLongDialog.id == 0L) colgramTooLongDialog.id = -channelId;\n"
        "                                }\n"
        "                                if (colgramTooLongDialog.id < 0L && colgramTooLongDialog.unread_mentions_count > 0) {\n"
        "                                    ColgramNativeColemailerBridge.recordServerUnreadMentions(currentAccount, colgramTooLongDialog.id, colgramTooLongDialog.unread_mentions_count);\n"
        "                                }\n"
        "                            }\n"
        "                            colgramClampDialogLocalRead(colgramTooLongDialog); // colgram-cg74-clamp-chdiff-tl-dlg",
        "MessagesController.channelDifferenceTooLong init dialog.id and record raw mentions (CG82)",
        marker="COLGRAM_CG82_CHDIFF_TOOLONG_INIT_ID = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 4. Upgrade all 6 UI-thread dialog-loader reconcile loops: cap 12 -> 64 and include known server count.
    if _patch_once(
        path,
        [
            "                    // COLGRAM_CG81_FILTERS_RECONCILE = 1\n"
            "                    int colgramFilterReconciled = 0;\n"
            "                    for (int ri = 0, rn = new_dialogs_dict.size(); ri < rn && colgramFilterReconciled < 12; ri++) {\n"
            "                        TLRPC.Dialog colgramRd = new_dialogs_dict.valueAt(ri);\n"
            "                        if (colgramRd != null && colgramRd.id < 0L && colgramRd.unread_mentions_count > 0) {\n"
            "                            colgramFilterReconciled++;\n"
            "                            ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, colgramRd);\n"
            "                        }\n"
            "                    }",
        ],
        "                    // COLGRAM_CG81_FILTERS_RECONCILE = 1\n"
        "                    // COLGRAM_CG82_FILTERS_RECONCILE = 1\n"
        "                    int colgramFilterReconciled = 0;\n"
        "                    for (int ri = 0, rn = new_dialogs_dict.size(); ri < rn && colgramFilterReconciled < 64; ri++) {\n"
        "                        TLRPC.Dialog colgramRd = new_dialogs_dict.valueAt(ri);\n"
        "                        if (colgramRd != null && colgramRd.id < 0L) {\n"
        "                            int colgramSrvM = Math.max(colgramRd.unread_mentions_count, ColgramNativeColemailerBridge.getKnownServerUnreadMentions(currentAccount, colgramRd.id));\n"
        "                            if (colgramSrvM > 0) {\n"
        "                                colgramFilterReconciled++;\n"
        "                                ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, colgramRd.id, colgramSrvM);\n"
        "                            }\n"
        "                        }\n"
        "                    }",
        "MessagesController.processLoadedDialogFilters reconcile raw/known server mentions up to 64 (CG82)",
        marker="COLGRAM_CG82_FILTERS_RECONCILE = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                    int colgramReconciled = 0;\n"
            "                    for (int a = 0, n = colgramPeerRes.dialogs.size(); a < n && colgramReconciled < 12; a++) {\n"
            "                        TLRPC.Dialog colgramRd = colgramPeerRes.dialogs.get(a);\n"
            "                        if (colgramRd != null && colgramRd.id < 0L && colgramRd.unread_mentions_count > 0) {\n"
            "                            colgramReconciled++;\n"
            "                            ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, colgramRd);\n"
            "                        }\n"
            "                    }",
        ],
        "                    // COLGRAM_CG82_RELOAD_READ_RECONCILE = 1\n"
        "                    int colgramReconciled = 0;\n"
        "                    for (int a = 0, n = colgramPeerRes.dialogs.size(); a < n && colgramReconciled < 64; a++) {\n"
        "                        TLRPC.Dialog colgramRd = colgramPeerRes.dialogs.get(a);\n"
        "                        if (colgramRd != null && colgramRd.id < 0L) {\n"
        "                            int colgramSrvM = Math.max(colgramRd.unread_mentions_count, ColgramNativeColemailerBridge.getKnownServerUnreadMentions(currentAccount, colgramRd.id));\n"
        "                            if (colgramSrvM > 0) {\n"
        "                                colgramReconciled++;\n"
        "                                ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, colgramRd.id, colgramSrvM);\n"
        "                            }\n"
        "                        }\n"
        "                    }",
        "MessagesController.reloadDialogsReadValue reconcile raw/known server mentions up to 64 (CG82)",
        marker="COLGRAM_CG82_RELOAD_READ_RECONCILE = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                // COLGRAM_CG81_RESET_DIALOGS_RECONCILE = 1\n"
            "                int colgramResetReconciled = 0;\n"
            "                for (int ri = 0, rn = new_dialogs_dict.size(); ri < rn && colgramResetReconciled < 12; ri++) {\n"
            "                    TLRPC.Dialog colgramRd = new_dialogs_dict.valueAt(ri);\n"
            "                    if (colgramRd != null && colgramRd.id < 0L && colgramRd.unread_mentions_count > 0) {\n"
            "                        colgramResetReconciled++;\n"
            "                        ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, colgramRd);\n"
            "                    }\n"
            "                }",
        ],
        "                // COLGRAM_CG81_RESET_DIALOGS_RECONCILE = 1\n"
        "                // COLGRAM_CG82_RESET_DIALOGS_RECONCILE = 1\n"
        "                int colgramResetReconciled = 0;\n"
        "                for (int ri = 0, rn = new_dialogs_dict.size(); ri < rn && colgramResetReconciled < 64; ri++) {\n"
        "                    TLRPC.Dialog colgramRd = new_dialogs_dict.valueAt(ri);\n"
        "                    if (colgramRd != null && colgramRd.id < 0L) {\n"
        "                        int colgramSrvM = Math.max(colgramRd.unread_mentions_count, ColgramNativeColemailerBridge.getKnownServerUnreadMentions(currentAccount, colgramRd.id));\n"
        "                        if (colgramSrvM > 0) {\n"
        "                            colgramResetReconciled++;\n"
        "                            ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, colgramRd.id, colgramSrvM);\n"
        "                        }\n"
        "                    }\n"
        "                }",
        "MessagesController.completeDialogsReset reconcile raw/known server mentions up to 64 (CG82)",
        marker="COLGRAM_CG82_RESET_DIALOGS_RECONCILE = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                        if (colgramMentionsReconciled < 12 && dialogId < 0L && colgramDlg.unread_mentions_count > 0) {\n"
            "                            colgramMentionsReconciled++;\n"
            "                            ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, colgramDlg);\n"
            "                        }",
        ],
        "                        // COLGRAM_CG82_LOADED_DIALOGS_RECONCILE = 1\n"
        "                        if (colgramMentionsReconciled < 64 && dialogId < 0L) {\n"
        "                            int colgramSrvM = Math.max(colgramDlg.unread_mentions_count, ColgramNativeColemailerBridge.getKnownServerUnreadMentions(currentAccount, dialogId));\n"
        "                            if (colgramSrvM > 0) {\n"
        "                                colgramMentionsReconciled++;\n"
        "                                ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, dialogId, colgramSrvM);\n"
        "                            }\n"
        "                        }",
        "MessagesController.processLoadedDialogs reconcile raw/known server mentions up to 64 (CG82)",
        marker="COLGRAM_CG82_LOADED_DIALOGS_RECONCILE = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                // COLGRAM_CG81_DIALOGS_UPDATE_RECONCILE_UI = 1\n"
            "                int colgramUpdReconciled = 0;\n"
            "                for (int ri = 0, rn = new_dialogs_dict.size(); ri < rn && colgramUpdReconciled < 12; ri++) {\n"
            "                    TLRPC.Dialog colgramRd = new_dialogs_dict.valueAt(ri);\n"
            "                    if (colgramRd != null && colgramRd.id < 0L && colgramRd.unread_mentions_count > 0) {\n"
            "                        colgramUpdReconciled++;\n"
            "                        ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, colgramRd);\n"
            "                    }\n"
            "                }",
        ],
        "                // COLGRAM_CG81_DIALOGS_UPDATE_RECONCILE_UI = 1\n"
        "                // COLGRAM_CG82_DIALOGS_UPDATE_RECONCILE_UI = 1\n"
        "                int colgramUpdReconciled = 0;\n"
        "                for (int ri = 0, rn = new_dialogs_dict.size(); ri < rn && colgramUpdReconciled < 64; ri++) {\n"
        "                    TLRPC.Dialog colgramRd = new_dialogs_dict.valueAt(ri);\n"
        "                    if (colgramRd != null && colgramRd.id < 0L) {\n"
        "                        int colgramSrvM = Math.max(colgramRd.unread_mentions_count, ColgramNativeColemailerBridge.getKnownServerUnreadMentions(currentAccount, colgramRd.id));\n"
        "                        if (colgramSrvM > 0) {\n"
        "                            colgramUpdReconciled++;\n"
        "                            ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, colgramRd.id, colgramSrvM);\n"
        "                        }\n"
        "                    }\n"
        "                }",
        "MessagesController.processDialogsUpdate reconcile raw/known server mentions up to 64 (CG82)",
        marker="COLGRAM_CG82_DIALOGS_UPDATE_RECONCILE_UI = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "                            if (colgramPinUiReconciled < 12 && dialog.id < 0L && dialog.unread_mentions_count > 0) {\n"
            "                                colgramPinUiReconciled++;\n"
            "                                ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, dialog);\n"
            "                            }",
        ],
        "                            // COLGRAM_CG82_PINNED_RECONCILE_UI = 1\n"
        "                            if (colgramPinUiReconciled < 64 && dialog.id < 0L) {\n"
        "                                int colgramSrvM = Math.max(dialog.unread_mentions_count, ColgramNativeColemailerBridge.getKnownServerUnreadMentions(currentAccount, dialog.id));\n"
        "                                if (colgramSrvM > 0) {\n"
        "                                    colgramPinUiReconciled++;\n"
        "                                    ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, dialog.id, colgramSrvM);\n"
        "                                }\n"
        "                            }",
        "MessagesController.loadPinnedDialogs reconcile raw/known server mentions up to 64 (CG82)",
        marker="COLGRAM_CG82_PINNED_RECONCILE_UI = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 5. reloadMentionsCountForChannel: record/clear raw server count & reconcile on raw count.
    if _patch_once(
        path,
        [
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
        ],
        "                if (colgramMentDid != 0L) {\n"
        "                    // COLGRAM_CG82_RELOAD_MENTIONS_RAW = 1\n"
        "                    final int colgramRawServerMentions = newCount;\n"
        "                    if (colgramMentDid < 0L) {\n"
        "                        if (colgramRawServerMentions > 0) {\n"
        "                            ColgramNativeColemailerBridge.recordServerUnreadMentions(currentAccount, colgramMentDid, colgramRawServerMentions);\n"
        "                        } else {\n"
        "                            ColgramNativeColemailerBridge.clearServerUnreadMentions(currentAccount, colgramMentDid);\n"
        "                        }\n"
        "                    }\n"
        "                    TLRPC.Dialog colgramMentDlg = dialogs_dict.get(colgramMentDid);\n"
        "                    int colgramTopMsg = colgramMentDlg != null ? colgramMentDlg.top_message : 0;\n"
        "                    newCount = org.colgram.core.ColgramLocalReadStore.clampServerUnreadMentionsCount(\n"
        "                            ApplicationLoader.applicationContext, currentAccount, colgramMentDid,\n"
        "                            newCount, colgramTopMsg, -1, true);\n"
        "                    getMessagesStorage().resetMentionsCount(colgramMentDid, 0, newCount);\n"
        "                    if (colgramRawServerMentions > 0 && colgramMentDid < 0L) {\n"
        "                        ColgramNativeColemailerBridge.reconcileDialogMentionsIfNeeded(currentAccount, colgramMentDid, colgramRawServerMentions);\n"
        "                    }\n"
        "                }",
        "MessagesController.reloadMentionsCountForChannel reconcile on raw server count (CG82)",
        marker="COLGRAM_CG82_RELOAD_MENTIONS_RAW = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 6. markMentionsAsRead: guard empty InputPeer and clear tracked server count on success.
    if _patch_once(
        path,
        [
            "        TLRPC.TL_messages_readMentions req = new TLRPC.TL_messages_readMentions();\n"
            "        req.peer = getInputPeer(dialogId);\n"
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
        ],
        "        TLRPC.TL_messages_readMentions req = new TLRPC.TL_messages_readMentions();\n"
        "        req.peer = getInputPeer(dialogId);\n"
        "        // COLGRAM_CG82_MARK_MENTIONS_CLEAR_SRV = 1\n"
        "        if (req.peer == null || req.peer instanceof TLRPC.TL_inputPeerEmpty) {\n"
        "            return;\n"
        "        }\n"
        "        if (topicId != 0) {\n"
        "            req.top_msg_id = (int) topicId;\n"
        "            req.flags |= 1;\n"
        "        }\n"
        "        // COLGRAM_CG68_MARK_MENTIONS_PTS = 1\n"
        "        getConnectionsManager().sendRequest(req, (mResp, mErr) -> {\n"
        "            if (mErr == null) {\n"
        "                ColgramNativeColemailerBridge.clearServerUnreadMentions(currentAccount, dialogId);\n"
        "                if (mResp instanceof TLRPC.TL_messages_affectedHistory) {\n"
        "                    final TLRPC.TL_messages_affectedHistory ah = (TLRPC.TL_messages_affectedHistory) mResp;\n"
        "                    if (ah.pts > 0) {\n"
        "                        Utilities.stageQueue.postRunnable(() -> processNewDifferenceParams(-1, ah.pts, -1, ah.pts_count));\n"
        "                    }\n"
        "                }\n"
        "            }\n"
        "        });",
        "MessagesController.markMentionsAsRead guard empty peer and clear server count (CG82)",
        marker="COLGRAM_CG82_MARK_MENTIONS_CLEAR_SRV = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 7. didUpdateConnectionState: trigger connect-time heal sweep for suppressed server mentions.
    if _patch_once(
        path,
        [
            "                colgramDiffAuthRevokedAtMs = 0L;\n"
            "                colgramConsecutiveDiffStalls = 0;",
        ],
        "                colgramDiffAuthRevokedAtMs = 0L;\n"
        "                colgramConsecutiveDiffStalls = 0;\n"
        "                // COLGRAM_CG82_CONNECT_RECONCILE = 1\n"
        "                ColgramNativeColemailerBridge.reconcilePendingMentionsOnConnect(currentAccount);",
        "MessagesController.didUpdateConnectionState reconcile pending server mentions on connect (CG82)",
        marker="COLGRAM_CG82_CONNECT_RECONCILE = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    return changed


def apply(repo_path: str, eol_patch_fn=None) -> int:
    return _patch_messages_controller(repo_path, eol_patch_fn=eol_patch_fn)


if __name__ == "__main__":
    import sys

    target = sys.argv[1] if len(sys.argv) > 1 else os.path.join(
        os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "Telegram-Src"
    )
    count = apply(target)
    print(f"cg82_antiping_server_clear_patches: applied {count} changes to {target}")
