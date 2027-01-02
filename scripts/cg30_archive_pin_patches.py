# -*- coding: utf-8 -*-
"""CG30 Archive-Escape, Local-Pin Isolation & Sync Recovery Patches.

Exports:
    def apply_cg30_archive_pin_patches(repo_path: str, patch_file_eol=None) -> None

Fixes implemented (audits #1012 and #1015):
1. Per-folder colgramLocalPins ("colgramLocalPins_f0" / "colgramLocalPins_f1") +
   one-time legacy "colgramLocalPins" wipe ("colgramLocalPinsMigratedV2").
2. Clear local pin from BOTH f0 & f1 via colgramClearLocalPin(dialogId) on
   addDialogToFolder(), applyFoldersUpdates(), deleteDialog(), and pinDialog(false).
3. Restrict local pin creation strictly to PINNED_DIALOGS_TOO_MUCH overflow
   (plus bot accounts & secret chats) — never on generic RPC/network timeout.
4. Per-folder colgramReapplyLocalPins() & loadPinnedDialogs(folderId):
   - Require >= serverPinCap(folderId) server-pinned dialogs before applying non-secret
     overflow; shift pinnedNum only within folderId; never touch unknownDialogsIds.
   - Prune all non-secret IDs from colgramLocalPins_f{folderId} when below serverPinCap.
   - Folder-isolated colgramSaveLocalPinOrder(folderId, orderedDids).
5. Fix reorderPinnedDialogs():
   - Archive serverPinCap = 100/200 (Main = 5/10).
   - Never include dialogs with wrong folder_id, local-only overflow IDs, or
     unresolved unknown dialogs in req.order (force=true cannot promote them).
6. Fix DialogsActivity.java missing `else` so pinning inside a Custom Folder tab
   never triggers main-list reorderPinnedDialogs(folderId, null, 0).
7. Fix loadUnknownDialog() & processLoadedDialogs():
   - Keep pending task & retry with capped backoff on transient errors; only remove
     pending task on response != null or permanent error.code == 400.
   - Propagate value.folder_id onto existing currentDialog for DIALOGS_LOAD_TYPE_UNKNOWN
     and DIALOGS_LOAD_TYPE_ALL (not only migrate).
8. Fix Custom Folder pins (FilterCreateActivity, MessagesController, DialogsAdapter):
   - Use dialogFiltersPinnedLimitDefault/Premium (100/200 real server cap, never 5/10).
   - colgramApplyFolderLocalPins(): skip & prune non-secret local IDs below serverCap;
     never add archived dialogs into alwaysShow when DIALOG_FILTER_FLAG_EXCLUDE_ARCHIVED.
   - DialogsAdapter.moveDialogs(): check filter.pinnedDialogs.indexOfKey(d.id) >= 0 and
     normalize indices ascending (0, 1, 2, ...).
9. Harden MessagesStorage.resetDialogs() & completeDialogsReset():
   - Concurrent unknownDialogsIds + isUnknownDialog(long) accessor.
   - Guard lastMessage == null, recover UI/Updating state on storage exception via
     colgramRecoverResetDialogsStorageError(), never copy folder 0 offset to folder 1,
     and re-hydrate Archive (loadDialogs(1, 0, 100, false)) when hasArchivedChats.

Strictly 2-pass idempotent across live Telegram-Src and pristine f2908b14 + 010.
Preserves all CG24 S2 & _SUPERSEDED_PERF_MARKERS tokens for Pass-2 convergence.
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


def _eol_replace(path: str, old: str, new: str, label: str, patch_file_eol=None, marker: str = "") -> bool:
    if not os.path.isfile(path):
        return False
    norm, eol = _read_norm(path)
    new_norm = new.replace("\r\n", "\n")
    old_norm = old.replace("\r\n", "\n")
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    if (marker and marker in norm) or _tlm.is_replacement_present(norm, new_norm):
        return False
    matched = _tlm.find_matching_anchor(norm, old_norm, new_norm)
    if matched is None:
        if patch_file_eol is not None:
            return bool(patch_file_eol(path, old, new, label))
        raise RuntimeError(f"cg30_archive_pin_patches: anchor missing for {label} in {path}")
    m_old, m_new = matched
    if patch_file_eol is not None:
        return bool(patch_file_eol(path, m_old, m_new, label))
    return _write_if_changed(path, norm, norm.replace(m_old, m_new, 1), eol)


def _upgrade_or_patch(
    path: str,
    legacy_variants,
    raw_old: str,
    new: str,
    label: str,
    patch_file_eol=None,
    marker: str = "",
) -> bool:
    if not os.path.isfile(path):
        return False
    norm, eol = _read_norm(path)
    new_norm = new.replace("\r\n", "\n")
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    if (marker and marker in norm) or _tlm.is_replacement_present(norm, new_norm):
        return False
    for legacy in legacy_variants:
        if not legacy:
            continue
        leg_norm = legacy.replace("\r\n", "\n")
        matched = _tlm.find_matching_anchor(norm, leg_norm, new_norm)
        if matched is not None:
            m_old, m_new = matched
            if patch_file_eol is not None:
                return bool(patch_file_eol(path, m_old, m_new, label))
            return _write_if_changed(path, norm, norm.replace(m_old, m_new, 1), eol)
    return _eol_replace(path, raw_old, new, label, patch_file_eol=patch_file_eol, marker=marker)


def _patch_messages_storage(repo_path: str, patch_file_eol=None) -> None:
    ms_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "MessagesStorage.java"
    )
    if not os.path.isfile(ms_path):
        return

    # 1. Make unknownDialogsIds thread-safe and expose public isUnknownDialog(long) accessor
    _eol_replace(
        ms_path,
        "    private final LongSparseArray<Boolean> unknownDialogsIds = new LongSparseArray<>();",
        (
            "    private final java.util.concurrent.ConcurrentHashMap<Long, Boolean> unknownDialogsIds = new java.util.concurrent.ConcurrentHashMap<>();\n\n"
            "    public boolean isUnknownDialog(long dialogId) {\n"
            "        return unknownDialogsIds.containsKey(dialogId);\n"
            "    }"
        ),
        "MessagesStorage make unknownDialogsIds concurrent & expose isUnknownDialog (CG30)",
        patch_file_eol=patch_file_eol,
        marker="public boolean isUnknownDialog(long dialogId)",
    )

    # 2. Harden resetDialogs(): guard lastMessage == null, do not copy folder 0 offset into folder 1,
    #    and recover UI/Updating state on storage exception so "Updating..." never wedges permanently.
    _eol_replace(
        ms_path,
        (
            "                int totalDialogsLoadCount = getUserConfig().getTotalDialogsCount(0);\n"
            "                int dialogsLoadOffsetId;\n"
            "                int dialogsLoadOffsetDate;\n"
            "                long dialogsLoadOffsetChannelId = 0;\n"
            "                long dialogsLoadOffsetChatId = 0;\n"
            "                long dialogsLoadOffsetUserId = 0;\n"
            "                long dialogsLoadOffsetAccess = 0;\n"
            "\n"
            "                totalDialogsLoadCount += dialogsRes.dialogs.size();\n"
            "                dialogsLoadOffsetId = lastMessage.id;\n"
            "                dialogsLoadOffsetDate = lastMessage.date;\n"
            "                if (lastMessage.peer_id.channel_id != 0) {\n"
            "                    dialogsLoadOffsetChannelId = lastMessage.peer_id.channel_id;\n"
            "                    dialogsLoadOffsetChatId = 0;\n"
            "                    dialogsLoadOffsetUserId = 0;\n"
            "                    for (int a = 0; a < dialogsRes.chats.size(); a++) {\n"
            "                        TLRPC.Chat chat = dialogsRes.chats.get(a);\n"
            "                        if (chat.id == dialogsLoadOffsetChannelId) {\n"
            "                            dialogsLoadOffsetAccess = chat.access_hash;\n"
            "                            break;\n"
            "                        }\n"
            "                    }\n"
            "                } else if (lastMessage.peer_id.chat_id != 0) {\n"
            "                    dialogsLoadOffsetChatId = lastMessage.peer_id.chat_id;\n"
            "                    dialogsLoadOffsetChannelId = 0;\n"
            "                    dialogsLoadOffsetUserId = 0;\n"
            "                    for (int a = 0; a < dialogsRes.chats.size(); a++) {\n"
            "                        TLRPC.Chat chat = dialogsRes.chats.get(a);\n"
            "                        if (chat.id == dialogsLoadOffsetChatId) {\n"
            "                            dialogsLoadOffsetAccess = chat.access_hash;\n"
            "                            break;\n"
            "                        }\n"
            "                    }\n"
            "                } else if (lastMessage.peer_id.user_id != 0) {\n"
            "                    dialogsLoadOffsetUserId = lastMessage.peer_id.user_id;\n"
            "                    dialogsLoadOffsetChatId = 0;\n"
            "                    dialogsLoadOffsetChannelId = 0;\n"
            "                    for (int a = 0; a < dialogsRes.users.size(); a++) {\n"
            "                        TLRPC.User user = dialogsRes.users.get(a);\n"
            "                        if (user.id == dialogsLoadOffsetUserId) {\n"
            "                            dialogsLoadOffsetAccess = user.access_hash;\n"
            "                            break;\n"
            "                        }\n"
            "                    }\n"
            "                }\n"
            "                for (int a = 0; a < 2; a++) {\n"
            "                    getUserConfig().setDialogsLoadOffset(a,\n"
            "                            dialogsLoadOffsetId,\n"
            "                            dialogsLoadOffsetDate,\n"
            "                            dialogsLoadOffsetUserId,\n"
            "                            dialogsLoadOffsetChatId,\n"
            "                            dialogsLoadOffsetChannelId,\n"
            "                            dialogsLoadOffsetAccess);\n"
            "                    getUserConfig().setTotalDialogsCount(a, totalDialogsLoadCount);\n"
            "                }\n"
            "                getUserConfig().draftsLoaded = false;\n"
            "                getUserConfig().saveConfig(false);\n"
            "                getMessagesController().completeDialogsReset(dialogsRes, messagesCount, seq, newPts, date, qts, new_dialogs_dict, new_dialogMessage, lastMessage);\n"
            "            } catch (Exception e) {\n"
            "                checkSQLException(e);\n"
            "            } finally {"
        ),
        (
            "                int totalDialogsLoadCount = getUserConfig().getTotalDialogsCount(0);\n"
            "                int dialogsLoadOffsetId = 0;\n"
            "                int dialogsLoadOffsetDate = 0;\n"
            "                long dialogsLoadOffsetChannelId = 0;\n"
            "                long dialogsLoadOffsetChatId = 0;\n"
            "                long dialogsLoadOffsetUserId = 0;\n"
            "                long dialogsLoadOffsetAccess = 0;\n"
            "\n"
            "                totalDialogsLoadCount += dialogsRes.dialogs.size();\n"
            "                if (lastMessage != null) {\n"
            "                    dialogsLoadOffsetId = lastMessage.id;\n"
            "                    dialogsLoadOffsetDate = lastMessage.date;\n"
            "                    if (lastMessage.peer_id != null) {\n"
            "                        if (lastMessage.peer_id.channel_id != 0) {\n"
            "                            dialogsLoadOffsetChannelId = lastMessage.peer_id.channel_id;\n"
            "                            dialogsLoadOffsetChatId = 0;\n"
            "                            dialogsLoadOffsetUserId = 0;\n"
            "                            for (int a = 0; a < dialogsRes.chats.size(); a++) {\n"
            "                                TLRPC.Chat chat = dialogsRes.chats.get(a);\n"
            "                                if (chat.id == dialogsLoadOffsetChannelId) {\n"
            "                                    dialogsLoadOffsetAccess = chat.access_hash;\n"
            "                                    break;\n"
            "                                }\n"
            "                            }\n"
            "                        } else if (lastMessage.peer_id.chat_id != 0) {\n"
            "                            dialogsLoadOffsetChatId = lastMessage.peer_id.chat_id;\n"
            "                            dialogsLoadOffsetChannelId = 0;\n"
            "                            dialogsLoadOffsetUserId = 0;\n"
            "                            for (int a = 0; a < dialogsRes.chats.size(); a++) {\n"
            "                                TLRPC.Chat chat = dialogsRes.chats.get(a);\n"
            "                                if (chat.id == dialogsLoadOffsetChatId) {\n"
            "                                    dialogsLoadOffsetAccess = chat.access_hash;\n"
            "                                    break;\n"
            "                                }\n"
            "                            }\n"
            "                        } else if (lastMessage.peer_id.user_id != 0) {\n"
            "                            dialogsLoadOffsetUserId = lastMessage.peer_id.user_id;\n"
            "                            dialogsLoadOffsetChatId = 0;\n"
            "                            dialogsLoadOffsetChannelId = 0;\n"
            "                            for (int a = 0; a < dialogsRes.users.size(); a++) {\n"
            "                                TLRPC.User user = dialogsRes.users.get(a);\n"
            "                                if (user.id == dialogsLoadOffsetUserId) {\n"
            "                                    dialogsLoadOffsetAccess = user.access_hash;\n"
            "                                    break;\n"
            "                                }\n"
            "                            }\n"
            "                        }\n"
            "                    }\n"
            "                }\n"
            "                getUserConfig().setDialogsLoadOffset(0,\n"
            "                        dialogsLoadOffsetId,\n"
            "                        dialogsLoadOffsetDate,\n"
            "                        dialogsLoadOffsetUserId,\n"
            "                        dialogsLoadOffsetChatId,\n"
            "                        dialogsLoadOffsetChannelId,\n"
            "                        dialogsLoadOffsetAccess);\n"
            "                getUserConfig().setTotalDialogsCount(0, totalDialogsLoadCount);\n"
            "                getUserConfig().setDialogsLoadOffset(1, 0, 0, 0, 0, 0, 0);\n"
            "                getUserConfig().setTotalDialogsCount(1, 0);\n"
            "                getUserConfig().draftsLoaded = false;\n"
            "                getUserConfig().saveConfig(false);\n"
            "                getMessagesController().completeDialogsReset(dialogsRes, messagesCount, seq, newPts, date, qts, new_dialogs_dict, new_dialogMessage, lastMessage);\n"
            "            } catch (Exception e) {\n"
            "                checkSQLException(e);\n"
            "                getMessagesController().colgramRecoverResetDialogsStorageError();\n"
            "            } finally {"
        ),
        "MessagesStorage.resetDialogs guard lastMessage null, isolate folder 1 offset & recover Updating on catch (CG30)",
        patch_file_eol=patch_file_eol,
        marker="getMessagesController().colgramRecoverResetDialogsStorageError();",
    )

    # CG68: Never permanently delete Archive (folderId == 1) when folder 1 was merely wiped by resetDialogs()
    _eol_replace(
        ms_path,
        (
            "            if (isEmpty) {\n"
            "                AndroidUtilities.runOnUIThread(() -> getMessagesController().onFolderEmpty(folderId));\n"
            '                database.executeFast("DELETE FROM dialogs WHERE did = " + DialogObject.makeFolderDialogId(folderId)).stepThis().dispose();\n'
            "            }"
        ),
        (
            "            // COLGRAM_CG68_ARCHIVE_GUARD_EMPTY = 1\n"
            "            if (isEmpty) {\n"
            "                boolean colgramFolderFullyLoaded = true;\n"
            "                if (folderId == 1) {\n"
            "                    long[] colgramOffsets = getUserConfig().getDialogLoadOffsets(folderId);\n"
            "                    colgramFolderFullyLoaded = colgramOffsets != null\n"
            "                            && colgramOffsets.length > UserConfig.i_dialogsLoadOffsetId\n"
            "                            && colgramOffsets[UserConfig.i_dialogsLoadOffsetId] == Integer.MAX_VALUE;\n"
            "                }\n"
            "                if (colgramFolderFullyLoaded) {\n"
            "                    AndroidUtilities.runOnUIThread(() -> getMessagesController().onFolderEmpty(folderId));\n"
            '                    database.executeFast("DELETE FROM dialogs WHERE did = " + DialogObject.makeFolderDialogId(folderId)).stepThis().dispose();\n'
            "                }\n"
            "            }"
        ),
        "MessagesStorage.checkIfFolderEmptyInternal protect Archive folder 1 unless fully loaded (CG68)",
        patch_file_eol=patch_file_eol,
        marker="COLGRAM_CG68_ARCHIVE_GUARD_EMPTY = 1",
    )


    # CG78: Preserve SQLite dialogs.pinned across check=0/2/3 writes for both server-pinned
    #       (TL_dialog never carries pinnedNum) and locally pinned overflow dialogs.
    _upgrade_or_patch(
        ms_path,
        [
            (
                "                    } else if (check == 2) {\n"
                '                        cursor = database.queryFinalized("SELECT pinned FROM dialogs WHERE did = " + dialog.id);\n'
                "                        if (cursor.next()) {\n"
                "                            exists = true;\n"
                "                            if (dialog.pinned) {\n"
                "                                dialog.pinnedNum = cursor.intValue(0);\n"
                "                            }\n"
                "                        }\n"
                "                        cursor.dispose();\n"
                "                        cursor = null;\n"
                "                    } else if (check == 3) {\n"
                "                        int mid = 0;\n"
                '                        cursor = database.queryFinalized("SELECT last_mid FROM dialogs WHERE did = " + dialog.id);\n'
                "                        if (cursor.next()) {\n"
                "                            mid = cursor.intValue(0);\n"
                "                        }\n"
                "                        cursor.dispose();\n"
                "                        cursor = null;\n"
                "                        if (mid < 0) {\n"
                "                            continue;\n"
                "                        }\n"
                "                    }"
            ),
        ],
        (
            "                    } else if (check == 2) {\n"
            '                        cursor = database.queryFinalized("SELECT pinned FROM dialogs WHERE did = " + dialog.id);\n'
            "                        if (cursor.next()) {\n"
            "                            exists = true;\n"
            "                            if (dialog.pinned) {\n"
            "                                dialog.pinnedNum = cursor.intValue(0);\n"
            "                            }\n"
            "                        }\n"
            "                        cursor.dispose();\n"
            "                        cursor = null;\n"
            "                    } else if (check == 3) {\n"
            "                        int mid = 0;\n"
            '                        cursor = database.queryFinalized("SELECT last_mid FROM dialogs WHERE did = " + dialog.id);\n'
            "                        if (cursor.next()) {\n"
            "                            mid = cursor.intValue(0);\n"
            "                        }\n"
            "                        cursor.dispose();\n"
            "                        cursor = null;\n"
            "                        if (mid < 0) {\n"
            "                            continue;\n"
            "                        }\n"
            "                    }"
        ),
        (
            "                    } else if (check == 2) {\n"
            "                        // COLGRAM_CG78_KEEP_SQLITE_PIN = 1\n"
            '                        cursor = database.queryFinalized("SELECT pinned FROM dialogs WHERE did = " + dialog.id);\n'
            "                        if (cursor.next()) {\n"
            "                            exists = true;\n"
            "                            int colgramExistingPin = cursor.intValue(0);\n"
            "                            if (colgramExistingPin > 0 && (dialog.pinned || getMessagesController().colgramIsLocalPinned(dialog.folder_id, dialog.id))) {\n"
            "                                dialog.pinned = true;\n"
            "                                dialog.pinnedNum = colgramExistingPin;\n"
            "                            }\n"
            "                        }\n"
            "                        cursor.dispose();\n"
            "                        cursor = null;\n"
            "                    } else if (check == 3) {\n"
            "                        int mid = 0;\n"
            "                        int colgramExistingPin = 0;\n"
            '                        cursor = database.queryFinalized("SELECT last_mid, pinned FROM dialogs WHERE did = " + dialog.id);\n'
            "                        if (cursor.next()) {\n"
            "                            mid = cursor.intValue(0);\n"
            "                            colgramExistingPin = cursor.intValue(1);\n"
            "                        }\n"
            "                        cursor.dispose();\n"
            "                        cursor = null;\n"
            "                        if (mid < 0) {\n"
            "                            continue;\n"
            "                        }\n"
            "                        if (dialog.pinnedNum == 0 && colgramExistingPin > 0 && (dialog.pinned || getMessagesController().colgramIsLocalPinned(dialog.folder_id, dialog.id))) {\n"
            "                            dialog.pinned = true;\n"
            "                            dialog.pinnedNum = colgramExistingPin;\n"
            "                        }\n"
            "                    } else if (check == 0 && dialog.pinnedNum == 0 && (dialog.pinned || getMessagesController().colgramIsLocalPinned(dialog.folder_id, dialog.id))) {\n"
            '                        cursor = database.queryFinalized("SELECT pinned FROM dialogs WHERE did = " + dialog.id);\n'
            "                        if (cursor.next()) {\n"
            "                            int colgramExistingPin = cursor.intValue(0);\n"
            "                            if (colgramExistingPin > 0) {\n"
            "                                dialog.pinned = true;\n"
            "                                dialog.pinnedNum = colgramExistingPin;\n"
            "                            }\n"
            "                        }\n"
            "                        cursor.dispose();\n"
            "                        cursor = null;\n"
            "                    }"
        ),
        "MessagesStorage.putDialogsInternal preserve pinnedNum on check=0/2/3 (CG78)",
        patch_file_eol=patch_file_eol,
        marker="COLGRAM_CG78_KEEP_SQLITE_PIN = 1",
    )


def _patch_messages_controller(repo_path: str, patch_file_eol=None) -> None:
    mc_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "MessagesController.java"
    )
    if not os.path.isfile(mc_path):
        return

    # 1. Tracking maps for loadUnknownDialog retries + real server filter pin limits
    _eol_replace(
        mc_path,
        "    private LongSparseArray<Boolean> gettingUnknownDialogs = new LongSparseArray<>();",
        (
            "    private LongSparseArray<Boolean> gettingUnknownDialogs = new LongSparseArray<>();\n"
            "    private final java.util.concurrent.ConcurrentHashMap<Long, Integer> colgramUnknownDialogRetries = new java.util.concurrent.ConcurrentHashMap<>();\n"
            "    private final java.util.concurrent.ConcurrentHashMap<Long, Boolean> colgramPendingUnknownDialogs = new java.util.concurrent.ConcurrentHashMap<>();\n"
            "    private int colgramServerFilterPinLimitDefault = 100;\n"
            "    private int colgramServerFilterPinLimitPremium = 200;"
        ),
        "MessagesController add unknown-dialog retry & real server filter pin limit fields (CG30)",
        patch_file_eol=patch_file_eol,
        marker="colgramPendingUnknownDialogs = new java.util.concurrent.ConcurrentHashMap<>();",
    )

    # Upgrade pre-13.4.6 or CG72 colgramGetServerFolderPinCap() to read config.dialogFiltersChatsLimit*.get()
    _mc_cap_norm = _read_norm(mc_path)[0]
    if "public int colgramGetServerFolderPinCap()" in _mc_cap_norm and "COLGRAM_CG78_FOLDER_CAP_CHATS = 1" not in _mc_cap_norm:
        _upgrade_or_patch(
            mc_path,
            [
                "        int configured = getUserConfig().isPremium() ? config.dialogFiltersPinnedLimitPremium.get() : config.dialogFiltersPinnedLimitDefault.get();",
            ],
            "        int configured = getUserConfig().isPremium() ? dialogFiltersPinnedLimitPremium : dialogFiltersPinnedLimitDefault;",
            "        int configured = getUserConfig().isPremium() ? config.dialogFiltersChatsLimitPremium.get() : config.dialogFiltersChatsLimitDefault.get();",
            "MessagesController.colgramGetServerFolderPinCap use AppGlobalConfig (CG78)",
            patch_file_eol=patch_file_eol,
            marker="config.dialogFiltersChatsLimitPremium.get()",
        )

    # 2. Keep custom-folder server pin cap at 100/200 (dialog_filters_chats_limit_*), NOT 5/10
    #    (dialog_filters_pinned_limit_* is the All Chats limit in Telegram!).
    _mc_appcfg_norm, _ = _read_norm(mc_path)
    _mc_134_switch = (
        "            switch (value.key) {\n"
        '                case "lite_app_options": {'
    )
    _mc_134_cg30 = (
        "            switch (value.key) {\n"
        '                case "dialog_filters_pinned_limit_default": {\n'
        "                    if (value.value instanceof TLRPC.TL_jsonNumber) {\n"
        "                        TLRPC.TL_jsonNumber number = (TLRPC.TL_jsonNumber) value.value;\n"
        "                        int realLim = (int) number.value;\n"
        "                        if (realLim > 0 && realLim < 1000) {\n"
        "                            colgramServerFilterPinLimitDefault = realLim;\n"
        "                        }\n"
        '                        editor.putInt("dialogFiltersPinnedLimitDefault", 10000); // Colgram: keep unlimited pins\n'
        "                        changed = true;\n"
        "                    }\n"
        "                    break;\n"
        "                }\n"
        '                case "dialog_filters_pinned_limit_premium": {\n'
        "                    if (value.value instanceof TLRPC.TL_jsonNumber) {\n"
        "                        TLRPC.TL_jsonNumber number = (TLRPC.TL_jsonNumber) value.value;\n"
        "                        int realLim = (int) number.value;\n"
        "                        if (realLim > 0 && realLim < 1000) {\n"
        "                            colgramServerFilterPinLimitPremium = realLim;\n"
        "                        }\n"
        '                        editor.putInt("dialogFiltersPinnedLimitPremium", 10000); // Colgram: keep unlimited pins\n'
        "                        changed = true;\n"
        "                    }\n"
        "                    break;\n"
        "                }\n"
        '                case "lite_app_options": {'
    )
    _mc_134_cg78 = (
        "            switch (value.key) {\n"
        "                // COLGRAM_CG78_FOLDER_PIN_CAP = 1\n"
        '                case "dialog_filters_pinned_limit_default": {\n'
        "                    if (value.value instanceof TLRPC.TL_jsonNumber) {\n"
        '                        editor.putInt("dialogFiltersPinnedLimitDefault", 10000); // Colgram: keep unlimited pins\n'
        "                        changed = true;\n"
        "                    }\n"
        "                    break;\n"
        "                }\n"
        '                case "dialog_filters_pinned_limit_premium": {\n'
        "                    if (value.value instanceof TLRPC.TL_jsonNumber) {\n"
        '                        editor.putInt("dialogFiltersPinnedLimitPremium", 10000); // Colgram: keep unlimited pins\n'
        "                        changed = true;\n"
        "                    }\n"
        "                    break;\n"
        "                }\n"
        '                case "dialog_filters_chats_limit_default": {\n'
        "                    if (value.value instanceof TLRPC.TL_jsonNumber) {\n"
        "                        TLRPC.TL_jsonNumber number = (TLRPC.TL_jsonNumber) value.value;\n"
        "                        int realLim = (int) number.value;\n"
        "                        if (realLim >= 50 && realLim < 1000) {\n"
        "                            colgramServerFilterPinLimitDefault = realLim;\n"
        "                        }\n"
        "                    }\n"
        "                    break;\n"
        "                }\n"
        '                case "dialog_filters_chats_limit_premium": {\n'
        "                    if (value.value instanceof TLRPC.TL_jsonNumber) {\n"
        "                        TLRPC.TL_jsonNumber number = (TLRPC.TL_jsonNumber) value.value;\n"
        "                        int realLim = (int) number.value;\n"
        "                        if (realLim >= 50 && realLim < 1000) {\n"
        "                            colgramServerFilterPinLimitPremium = realLim;\n"
        "                        }\n"
        "                    }\n"
        "                    break;\n"
        "                }\n"
        '                case "lite_app_options": {'
    )
    if _mc_134_switch in _mc_appcfg_norm or _mc_134_cg30 in _mc_appcfg_norm or "COLGRAM_CG78_FOLDER_PIN_CAP = 1" in _mc_appcfg_norm:
        _upgrade_or_patch(
            mc_path,
            [_mc_134_cg30],
            _mc_134_switch,
            _mc_134_cg78,
            "MessagesController.loadAppConfig keep custom folder pin cap 100/200 (CG78)",
            patch_file_eol=patch_file_eol,
            marker="COLGRAM_CG78_FOLDER_PIN_CAP = 1",
        )
    else:
        _eol_replace(
            mc_path,
            (
                '                case "dialog_filters_pinned_limit_default": {\n'
                "                    if (value.value instanceof TLRPC.TL_jsonNumber) {\n"
                "                        TLRPC.TL_jsonNumber number = (TLRPC.TL_jsonNumber) value.value;\n"
                "                        if (number.value != dialogFiltersPinnedLimitDefault && dialogFiltersPinnedLimitDefault < 10000) { // Colgram: keep unlimited pins\n"
                "                            dialogFiltersPinnedLimitDefault = 10000;\n"
                '                            editor.putInt("dialogFiltersPinnedLimitDefault", dialogFiltersPinnedLimitDefault);\n'
                "                            changed = true;\n"
                "                        }\n"
                "                    }\n"
                "                    break;\n"
                "                }\n"
                '                case "dialog_filters_pinned_limit_premium": {\n'
                "                    if (value.value instanceof TLRPC.TL_jsonNumber) {\n"
                "                        TLRPC.TL_jsonNumber number = (TLRPC.TL_jsonNumber) value.value;\n"
                "                        if (number.value != dialogFiltersPinnedLimitPremium && dialogFiltersPinnedLimitPremium < 10000) { // Colgram: keep unlimited pins\n"
                "                            dialogFiltersPinnedLimitPremium = 10000;\n"
                '                            editor.putInt("dialogFiltersPinnedLimitPremium", dialogFiltersPinnedLimitPremium);\n'
                "                            changed = true;\n"
                "                        }\n"
                "                    }\n"
                "                    break;\n"
                "                }"
            ),
            (
                "                // COLGRAM_CG78_FOLDER_PIN_CAP = 1\n"
                '                case "dialog_filters_pinned_limit_default": {\n'
                "                    if (value.value instanceof TLRPC.TL_jsonNumber) {\n"
                "                        TLRPC.TL_jsonNumber number = (TLRPC.TL_jsonNumber) value.value;\n"
                "                        if (number.value != dialogFiltersPinnedLimitDefault && dialogFiltersPinnedLimitDefault < 10000) { // Colgram: keep unlimited pins\n"
                "                            dialogFiltersPinnedLimitDefault = 10000;\n"
                '                            editor.putInt("dialogFiltersPinnedLimitDefault", dialogFiltersPinnedLimitDefault);\n'
                "                            changed = true;\n"
                "                        }\n"
                "                    }\n"
                "                    break;\n"
                "                }\n"
                '                case "dialog_filters_pinned_limit_premium": {\n'
                "                    if (value.value instanceof TLRPC.TL_jsonNumber) {\n"
                "                        TLRPC.TL_jsonNumber number = (TLRPC.TL_jsonNumber) value.value;\n"
                "                        if (number.value != dialogFiltersPinnedLimitPremium && dialogFiltersPinnedLimitPremium < 10000) { // Colgram: keep unlimited pins\n"
                "                            dialogFiltersPinnedLimitPremium = 10000;\n"
                '                            editor.putInt("dialogFiltersPinnedLimitPremium", dialogFiltersPinnedLimitPremium);\n'
                "                            changed = true;\n"
                "                        }\n"
                "                    }\n"
                "                    break;\n"
                "                }"
            ),
            "MessagesController.loadAppConfig keep custom folder pin cap 100/200 (CG78)",
            patch_file_eol=patch_file_eol,
            marker="COLGRAM_CG78_FOLDER_PIN_CAP = 1",
        )

    # 3. Clear unknown-dialog retry tracking in cleanup()
    _eol_replace(
        mc_path,
        "            gettingUnknownDialogs.clear();",
        (
            "            gettingUnknownDialogs.clear();\n"
            "            colgramUnknownDialogRetries.clear();\n"
            "            colgramPendingUnknownDialogs.clear();"
        ),
        "MessagesController.cleanup clear unknown-dialog retry maps (CG30)",
        patch_file_eol=patch_file_eol,
        marker="colgramPendingUnknownDialogs.clear();",
    )

    # 4. Clear local pin on deleteDialog() (full dialog delete, not clear-history)
    _eol_replace(
        mc_path,
        (
            "        if (onlyHistory == 0 || onlyHistory == 3) {\n"
            "            getMediaDataController().uninstallShortcut(did, MediaDataController.SHORTCUT_TYPE_USER_OR_CHAT);\n"
            "        }"
        ),
        (
            "        if (onlyHistory == 0 || onlyHistory == 3) {\n"
            "            colgramClearLocalPin(did);\n"
            "            getMediaDataController().uninstallShortcut(did, MediaDataController.SHORTCUT_TYPE_USER_OR_CHAT);\n"
            "        }"
        ),
        "MessagesController.deleteDialog clear local pin from f0 & f1 (CG30)",
        patch_file_eol=patch_file_eol,
        marker="colgramClearLocalPin(did);\n            getMediaDataController().uninstallShortcut(",
    )

    # 5. Clear local pin on addDialogToFolder() only when NOT restoring a pin (pinnedNum == 0)
    _upgrade_or_patch(
        mc_path,
        [
            (
                "                added = true;\n"
                "                colgramClearLocalPin(dialogId);\n"
                "                dialog.folder_id = folderId;\n"
                "                if (pinnedNum > 0) {"
            ),
        ],
        (
            "                added = true;\n"
            "                dialog.folder_id = folderId;\n"
            "                if (pinnedNum > 0) {"
        ),
        (
            "                added = true;\n"
            "                if (pinnedNum <= 0) {\n"
            "                    colgramClearLocalPin(dialogId);\n"
            "                }\n"
            "                dialog.folder_id = folderId;\n"
            "                if (pinnedNum > 0) {"
        ),
        "MessagesController.addDialogToFolder preserve pin on Undo restore (CG78)",
        patch_file_eol=patch_file_eol,
        marker="if (pinnedNum <= 0) {\n                    colgramClearLocalPin(dialogId);",
    )
    # Track undo-restored pinned dialogs so SQLite & server keep the restored pin after setDialogsFolderId
    _eol_replace(
        mc_path,
        (
            "            getMessagesStorage().setDialogsFolderId(null, req.folder_peers, 0, folderId);\n"
            "        }\n"
            "        return folderCreated == null ? 0 : (folderCreated[0] ? 2 : 1);"
        ),
        (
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
            "        }\n"
            "        return folderCreated == null ? 0 : (folderCreated[0] ? 2 : 1);"
        ),
        "MessagesController.addDialogToFolder restore SQLite & server pin on Undo swipe-archive (CG78)",
        patch_file_eol=patch_file_eol,
        marker="COLGRAM_CG78_UNDO_RESTORE_PIN = 1",
    )
    _eol_replace(
        mc_path,
        (
            "        } else {\n"
            "            req.folder_peers = peers;\n"
            "            newTaskId = taskId;\n"
            "        }\n"
            "        if (!req.folder_peers.isEmpty()) {"
        ),
        (
            "        } else {\n"
            "            req.folder_peers = peers;\n"
            "            newTaskId = taskId;\n"
            "            if (peers != null) {\n"
            "                for (int a = 0, N = peers.size(); a < N; a++) {\n"
            "                    TLRPC.TL_inputFolderPeer fp = peers.get(a);\n"
            "                    if (fp != null && fp.peer != null) {\n"
            "                        colgramClearLocalPin(DialogObject.getPeerDialogId(fp.peer));\n"
            "                    }\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "        if (!req.folder_peers.isEmpty()) {"
        ),
        "MessagesController.addDialogToFolder clear local pin on pending-task replay (CG30)",
        patch_file_eol=patch_file_eol,
        marker="colgramClearLocalPin(DialogObject.getPeerDialogId(fp.peer));",
    )

    # 6. Fix loadUnknownDialog(): keep pending task & retry with capped backoff on transient errors;
    #    only removePendingTask on response != null or permanent error.code == 400.
    _eol_replace(
        mc_path,
        (
            "    protected void loadUnknownDialog(final TLRPC.InputPeer peer, long taskId) {\n"
            "        if (peer == null) {\n"
            "            return;\n"
            "        }\n"
            "        long dialogId = DialogObject.getPeerDialogId(peer);\n"
            "        if (gettingUnknownDialogs.indexOfKey(dialogId) >= 0) {\n"
            "            return;\n"
            "        }\n"
            "        gettingUnknownDialogs.put(dialogId, true);\n"
            "        if (BuildVars.LOGS_ENABLED) {\n"
            '            FileLog.d("load unknown dialog " + dialogId);\n'
            "        }\n"
            "\n"
            "        TLRPC.TL_messages_getPeerDialogs req = new TLRPC.TL_messages_getPeerDialogs();\n"
            "        TLRPC.TL_inputDialogPeer inputDialogPeer = new TLRPC.TL_inputDialogPeer();\n"
            "        inputDialogPeer.peer = peer;\n"
            "        req.peers.add(inputDialogPeer);\n"
            "        long newTaskId;\n"
            "        if (taskId == 0) {\n"
            "            NativeByteBuffer data = null;\n"
            "            try {\n"
            "                data = new NativeByteBuffer(4 + peer.getObjectSize());\n"
            "                data.writeInt32(15);\n"
            "                peer.serializeToStream(data);\n"
            "            } catch (Exception e) {\n"
            "                FileLog.e(e);\n"
            "            }\n"
            "            newTaskId = getMessagesStorage().createPendingTask(data);\n"
            "        } else {\n"
            "            newTaskId = taskId;\n"
            "        }\n"
            "\n"
            "        getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "            if (response != null) {\n"
            "                TLRPC.TL_messages_peerDialogs res = (TLRPC.TL_messages_peerDialogs) response;\n"
            "                if (!res.dialogs.isEmpty()) {\n"
            "                    TLRPC.TL_dialog dialog = (TLRPC.TL_dialog) res.dialogs.get(0);\n"
            "                    TLRPC.TL_messages_dialogs dialogs = new TLRPC.TL_messages_dialogs();\n"
            "                    dialogs.dialogs.addAll(res.dialogs);\n"
            "                    dialogs.messages.addAll(res.messages);\n"
            "                    dialogs.users.addAll(res.users);\n"
            "                    dialogs.chats.addAll(res.chats);\n"
            "                    processLoadedDialogs(dialogs, null, null, dialog.folder_id, 0, 1, DIALOGS_LOAD_TYPE_UNKNOWN, false, false, false);\n"
            "                }\n"
            "            }\n"
            "            if (newTaskId != 0) {\n"
            "                getMessagesStorage().removePendingTask(newTaskId);\n"
            "            }\n"
            "            gettingUnknownDialogs.delete(dialogId);\n"
            "        });\n"
            "    }"
        ),
        (
            "    protected void loadUnknownDialog(final TLRPC.InputPeer peer, long taskId) {\n"
            "        if (peer == null) {\n"
            "            return;\n"
            "        }\n"
            "        long dialogId = DialogObject.getPeerDialogId(peer);\n"
            "        if (dialogId == 0) {\n"
            "            if (taskId != 0) {\n"
            "                getMessagesStorage().removePendingTask(taskId);\n"
            "            }\n"
            "            return;\n"
            "        }\n"
            "        if (gettingUnknownDialogs.indexOfKey(dialogId) >= 0) {\n"
            "            return;\n"
            "        }\n"
            "        gettingUnknownDialogs.put(dialogId, true);\n"
            "        colgramPendingUnknownDialogs.put(dialogId, Boolean.TRUE);\n"
            "        if (BuildVars.LOGS_ENABLED) {\n"
            '            FileLog.d("load unknown dialog " + dialogId);\n'
            "        }\n"
            "\n"
            "        TLRPC.TL_messages_getPeerDialogs req = new TLRPC.TL_messages_getPeerDialogs();\n"
            "        TLRPC.TL_inputDialogPeer inputDialogPeer = new TLRPC.TL_inputDialogPeer();\n"
            "        inputDialogPeer.peer = peer;\n"
            "        req.peers.add(inputDialogPeer);\n"
            "        final long newTaskId;\n"
            "        if (taskId == 0) {\n"
            "            NativeByteBuffer data = null;\n"
            "            try {\n"
            "                data = new NativeByteBuffer(4 + peer.getObjectSize());\n"
            "                data.writeInt32(15);\n"
            "                peer.serializeToStream(data);\n"
            "            } catch (Exception e) {\n"
            "                FileLog.e(e);\n"
            "            }\n"
            "            newTaskId = getMessagesStorage().createPendingTask(data);\n"
            "        } else {\n"
            "            newTaskId = taskId;\n"
            "        }\n"
            "\n"
            "        getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "            boolean permanentError = error != null && error.code == 400;\n"
            "            if (response != null) {\n"
            "                TLRPC.TL_messages_peerDialogs res = (TLRPC.TL_messages_peerDialogs) response;\n"
            "                if (!res.dialogs.isEmpty() && res.dialogs.get(0) instanceof TLRPC.TL_dialog) {\n"
            "                    TLRPC.TL_dialog dialog = (TLRPC.TL_dialog) res.dialogs.get(0);\n"
            "                    TLRPC.TL_messages_dialogs dialogs = new TLRPC.TL_messages_dialogs();\n"
            "                    dialogs.dialogs.addAll(res.dialogs);\n"
            "                    dialogs.messages.addAll(res.messages);\n"
            "                    dialogs.users.addAll(res.users);\n"
            "                    dialogs.chats.addAll(res.chats);\n"
            "                    processLoadedDialogs(dialogs, null, null, dialog.folder_id, 0, 1, DIALOGS_LOAD_TYPE_UNKNOWN, false, false, false);\n"
            "                }\n"
            "            }\n"
            "            if (response != null || permanentError) {\n"
            "                if (newTaskId != 0) {\n"
            "                    getMessagesStorage().removePendingTask(newTaskId);\n"
            "                }\n"
            "                colgramUnknownDialogRetries.remove(dialogId);\n"
            "                colgramPendingUnknownDialogs.remove(dialogId);\n"
            "                gettingUnknownDialogs.delete(dialogId);\n"
            "            } else {\n"
            "                gettingUnknownDialogs.delete(dialogId);\n"
            "                Integer prevAttemptObj = colgramUnknownDialogRetries.get(dialogId);\n"
            "                int attempt = prevAttemptObj != null ? prevAttemptObj + 1 : 1;\n"
            "                if (attempt <= 6 && getUserConfig().isClientActivated() && (error == null || error.code != 401)) {\n"
            "                    colgramUnknownDialogRetries.put(dialogId, attempt);\n"
            "                    long delayMs = Math.min(30_000L, 1_500L << Math.min(attempt - 1, 4));\n"
            "                    Utilities.stageQueue.postRunnable(() -> {\n"
            "                        if (getUserConfig().isClientActivated()) {\n"
            "                            loadUnknownDialog(peer, newTaskId);\n"
            "                        }\n"
            "                    }, delayMs);\n"
            "                } else {\n"
            "                    colgramUnknownDialogRetries.remove(dialogId);\n"
            "                }\n"
            "            }\n"
            "        });\n"
            "    }"
        ),
        "MessagesController.loadUnknownDialog keep pendingTask & retry with capped backoff on transient errors (CG30)",
        patch_file_eol=patch_file_eol,
        marker="boolean permanentError = error != null && error.code == 400;",
    )

    # 7. Re-hydrate Archive in completeDialogsReset() when hasArchivedChats (even if paused)
    _upgrade_or_patch(
        mc_path,
        [
            (
                "                dialogsEndReached.put(1, !hasArchivedChats);\n"
                "                serverDialogsEndReached.put(1, false);\n"
                "\n"
                "                int totalDialogsLoadCount = getUserConfig().getTotalDialogsCount(0);\n"
                "                long[] dialogsLoadOffset = getUserConfig().getDialogLoadOffsets(0);\n"
                "                if (totalDialogsLoadCount < 400 && dialogsLoadOffset[UserConfig.i_dialogsLoadOffsetId] != -1 && dialogsLoadOffset[UserConfig.i_dialogsLoadOffsetId] != Integer.MAX_VALUE) {\n"
                "                    loadDialogs(0, 0, 100, false);\n"
                "                }\n"
                "                if (hasArchivedChats) {\n"
                "                    loadDialogs(1, 0, 100, false);\n"
                "                }\n"
                "                getNotificationCenter().postNotificationName(NotificationCenter.dialogsNeedReload);"
            ),
        ],
        (
            "                dialogsEndReached.put(1, true);\n"
            "                serverDialogsEndReached.put(1, false);\n"
            "\n"
            "                int totalDialogsLoadCount = getUserConfig().getTotalDialogsCount(0);\n"
            "                long[] dialogsLoadOffset = getUserConfig().getDialogLoadOffsets(0);\n"
            "                if (totalDialogsLoadCount < 400 && dialogsLoadOffset[UserConfig.i_dialogsLoadOffsetId] != -1 && dialogsLoadOffset[UserConfig.i_dialogsLoadOffsetId] != Integer.MAX_VALUE) {\n"
            "                    loadDialogs(0, 0, 100, false);\n"
            "                }\n"
            "                getNotificationCenter().postNotificationName(NotificationCenter.dialogsNeedReload);"
        ),
        (
            "                // COLGRAM_CG68_ARCHIVE_COMPLETE_RESET = 1\n"
            "                boolean colgramHasArchive = hasArchivedChats\n"
            "                        || dialogs_dict.get(DialogObject.makeFolderDialogId(1)) != null;\n"
            "                if (!colgramHasArchive) {\n"
            "                    for (int a = 0, sz = allDialogs.size(); a < sz; a++) {\n"
            "                        TLRPC.Dialog d = allDialogs.get(a);\n"
            "                        if (d != null && (d instanceof TLRPC.TL_dialogFolder || d.folder_id == 1)) {\n"
            "                            colgramHasArchive = true;\n"
            "                            break;\n"
            "                        }\n"
            "                    }\n"
            "                }\n"
            "                hasArchivedChats = colgramHasArchive;\n"
            "                dialogsEndReached.put(1, !hasArchivedChats);\n"
            "                serverDialogsEndReached.put(1, false);\n"
            "\n"
            "                int totalDialogsLoadCount = getUserConfig().getTotalDialogsCount(0);\n"
            "                long[] dialogsLoadOffset = getUserConfig().getDialogLoadOffsets(0);\n"
            "                if (totalDialogsLoadCount < 400 && dialogsLoadOffset[UserConfig.i_dialogsLoadOffsetId] != -1 && dialogsLoadOffset[UserConfig.i_dialogsLoadOffsetId] != Integer.MAX_VALUE) {\n"
            "                    loadDialogs(0, 0, 100, false);\n"
            "                }\n"
            "                if (hasArchivedChats) {\n"
            "                    loadDialogs(1, 0, 100, false);\n"
            "                }\n"
            "                getNotificationCenter().postNotificationName(NotificationCenter.dialogsNeedReload);"
        ),
        "MessagesController.completeDialogsReset re-hydrate Archive folder 1 reliably even when paused (CG68)",
        patch_file_eol=patch_file_eol,
        marker="COLGRAM_CG68_ARCHIVE_COMPLETE_RESET = 1",
    )
    # CG68: Fix fetchFolderInLoadedPinnedDialogs IndexOutOfBoundsException & preserve Archive when stories exist
    _eol_replace(
        mc_path,
        (
            "                if (dialogFolder.top_message == 0 || folderTopDialogId == 0) {\n"
            "                    res.dialogs.remove(dialogFolder);\n"
            "                    continue;\n"
            "                }"
        ),
        (
            "                // COLGRAM_CG68_FETCH_FOLDER_SAFE_REMOVE = 1\n"
            "                if (dialogFolder.top_message == 0 || folderTopDialogId == 0) {\n"
            "                    if (!getStoriesController().hasHiddenStories()) {\n"
            "                        res.dialogs.remove(a);\n"
            "                        a--;\n"
            "                        N--;\n"
            "                    }\n"
            "                    continue;\n"
            "                }"
        ),
        "MessagesController.fetchFolderInLoadedPinnedDialogs fix loop bounds on remove (CG68)",
        patch_file_eol=patch_file_eol,
        marker="COLGRAM_CG68_FETCH_FOLDER_SAFE_REMOVE = 1",
    )
    # CG68/CG78: Reapply local pins even when paused & keep hasArchivedChats accurate
    _upgrade_or_patch(
        mc_path,
        [
            (
                "    public void sortDialogs(LongSparseArray<TLRPC.Chat> chatsDict) {\n"
                "        // COLGRAM_CG68_SORT_DIALOGS_ARCHIVE_PAUSED = 1\n"
                "        if (chatsDict == null && ApplicationLoader.mainInterfacePaused) {\n"
                "            if (dialogs_dict.get(DialogObject.makeFolderDialogId(1)) != null) {\n"
                "                hasArchivedChats = true;\n"
                "            }\n"
                "            return;\n"
                "        }\n"
                "        colgramReapplyLocalPins();"
            ),
        ],
        (
            "    public void sortDialogs(LongSparseArray<TLRPC.Chat> chatsDict) {\n"
            "        if (chatsDict == null && ApplicationLoader.mainInterfacePaused) {\n"
            "            return;\n"
            "        }\n"
            "        colgramReapplyLocalPins();"
        ),
        (
            "    public void sortDialogs(LongSparseArray<TLRPC.Chat> chatsDict) {\n"
            "        // COLGRAM_CG68_SORT_DIALOGS_ARCHIVE_PAUSED = 1\n"
            "        // COLGRAM_CG78_REAPPLY_PINS_BEFORE_PAUSE = 1\n"
            "        colgramReapplyLocalPins();\n"
            "        if (chatsDict == null && ApplicationLoader.mainInterfacePaused) {\n"
            "            if (dialogs_dict.get(DialogObject.makeFolderDialogId(1)) != null) {\n"
            "                hasArchivedChats = true;\n"
            "            }\n"
            "            return;\n"
            "        }"
        ),
        "MessagesController.sortDialogs reapply local pins before paused early-return (CG78)",
        patch_file_eol=patch_file_eol,
        marker="COLGRAM_CG78_REAPPLY_PINS_BEFORE_PAUSE = 1",
    )
    # CG78: Preserve existing pinnedNum in processLoadedDialogs and processLoadedDialogFilters
    _eol_replace(
        mc_path,
        (
            "                        currentDialog.pinned = value.pinned;\n"
            "                        currentDialog.pinnedNum = value.pinnedNum;"
        ),
        (
            "                        // COLGRAM_CG78_PROC_DIALOGS_KEEP_PIN = 1\n"
            "                        if (value.pinned) {\n"
            "                            currentDialog.pinned = true;\n"
            "                            if (value.pinnedNum > 0) {\n"
            "                                currentDialog.pinnedNum = value.pinnedNum;\n"
            "                            }\n"
            "                        } else if (!colgramIsLocalPinned(currentDialog.folder_id, key)) {\n"
            "                            currentDialog.pinned = false;\n"
            "                            currentDialog.pinnedNum = 0;\n"
            "                        }"
        ),
        "MessagesController.processLoadedDialogs preserve pinnedNum & local pins (CG78)",
        patch_file_eol=patch_file_eol,
        marker="COLGRAM_CG78_PROC_DIALOGS_KEEP_PIN = 1",
    )
    _eol_replace(
        mc_path,
        (
            "                            currentDialog.pinned = newDialog.pinned;\n"
            "                            currentDialog.pinnedNum = newDialog.pinnedNum;"
        ),
        (
            "                            // COLGRAM_CG78_FILTERS_KEEP_PIN = 1\n"
            "                            if (newDialog.pinned) {\n"
            "                                currentDialog.pinned = true;\n"
            "                                if (newDialog.pinnedNum > 0) {\n"
            "                                    currentDialog.pinnedNum = newDialog.pinnedNum;\n"
            "                                }\n"
            "                            } else if (!colgramIsLocalPinned(currentDialog.folder_id, key)) {\n"
            "                                currentDialog.pinned = false;\n"
            "                                currentDialog.pinnedNum = 0;\n"
            "                            }"
        ),
        "MessagesController.processLoadedDialogFilters preserve pinnedNum & local pins (CG78)",
        patch_file_eol=patch_file_eol,
        marker="COLGRAM_CG78_FILTERS_KEEP_PIN = 1",
    )

    # 8. Define DIALOGS_LOAD_TYPE_ALL = 0 & propagate value.folder_id onto currentDialog in processLoadedDialogs()
    _eol_replace(
        mc_path,
        "    private int DIALOGS_LOAD_TYPE_CACHE = 1;",
        (
            "    private static final int DIALOGS_LOAD_TYPE_ALL = 0;\n"
            "    private int DIALOGS_LOAD_TYPE_CACHE = 1;"
        ),
        "MessagesController define DIALOGS_LOAD_TYPE_ALL = 0 (CG30)",
        patch_file_eol=patch_file_eol,
        marker="private static final int DIALOGS_LOAD_TYPE_ALL = 0;",
    )
    _eol_replace(
        mc_path,
        (
            "                    TLRPC.Dialog currentDialog = dialogs_dict.get(key);\n"
            "                    if (migrate && currentDialog != null) {\n"
            "                        currentDialog.folder_id = value.folder_id;\n"
            "                    }"
        ),
        (
            "                    TLRPC.Dialog currentDialog = dialogs_dict.get(key);\n"
            "                    if (currentDialog != null && (migrate || loadType == DIALOGS_LOAD_TYPE_UNKNOWN || loadType == DIALOGS_LOAD_TYPE_ALL)) {\n"
            "                        if (currentDialog.folder_id != value.folder_id) {\n"
            "                            colgramClearLocalPin(key);\n"
            "                        }\n"
            "                        currentDialog.folder_id = value.folder_id;\n"
            "                        if (value.folder_id == 1) {\n"
            "                            hasArchivedChats = true;\n"
            "                        }\n"
            "                    }"
        ),
        "MessagesController.processLoadedDialogs sync folder_id for UNKNOWN and ALL loads (CG30)",
        patch_file_eol=patch_file_eol,
        marker="if (currentDialog != null && (migrate || loadType == DIALOGS_LOAD_TYPE_UNKNOWN || loadType == DIALOGS_LOAD_TYPE_ALL))",
    )

    # 9. Fix reorderPinnedDialogs(): archive serverPinCap (100/200), folder_id & unknown guard,
    #    promote top serverPinCap valid dialogs into req.order, and pass exact serverOrderIds
    #    to colgramSaveLocalPinOrder() so local overflow and server pins never desync.
    _reorder_cg30_shape = (
        "            int size = 0;\n"
        "            ArrayList<Long> dids = new ArrayList<>();\n"
        "            ArrayList<Integer> pinned = new ArrayList<>();\n"
        "            int serverPinCap = colgramServerPinCap(folderId);\n"
        "            TLRPC.User meUser = getUserConfig().getCurrentUser();\n"
        "            boolean isBotUser = meUser != null && meUser.bot;\n"
        "            java.util.LinkedHashSet<Long> localOnlyPins = colgramLocalPinIds(folderId);\n"
        "            for (int a = 0, N = dialogs.size(); a < N; a++) {\n"
        "                TLRPC.Dialog dialog = dialogs.get(a);\n"
        "                if (dialog instanceof TLRPC.TL_dialogFolder) {\n"
        "                    continue;\n"
        "                }\n"
        "                if (!dialog.pinned) {\n"
        "                    if (dialog.id != promoDialogId) {\n"
        "                        break;\n"
        "                    }\n"
        "                    continue;\n"
        "                }\n"
        "                if (dialog.folder_id != folderId || colgramIsDialogUnknown(dialog.id)) {\n"
        "                    continue;\n"
        "                }\n"
        "                dids.add(dialog.id);\n"
        "                pinned.add(dialog.pinnedNum);\n"
        "                if (!isBotUser && !DialogObject.isEncryptedDialog(dialog.id)\n"
        "                        && !localOnlyPins.contains(dialog.id)\n"
        "                        && req.order.size() < serverPinCap) {\n"
        "                    TLRPC.InputPeer inputPeer = getInputPeer(dialog.id);\n"
        "                    TLRPC.Chat chat = getMessagesController().getChat(-dialog.id);\n"
        "                    if (ChatObject.isCommunity(chat)) {\n"
        "                        TLRPC.TL_inputDialogPeerCommunity inputDialogPeerCommunity = new TLRPC.TL_inputDialogPeerCommunity();\n"
        "                        inputDialogPeerCommunity.community = getMessagesController().getInputChannel(chat.id);\n"
        "                        req.order.add(inputDialogPeerCommunity);\n"
        "                        size += inputDialogPeerCommunity.getObjectSize();\n"
        "                    } else if (!(inputPeer instanceof TLRPC.TL_inputPeerEmpty)) {\n"
        "                        TLRPC.TL_inputDialogPeer inputDialogPeer = new TLRPC.TL_inputDialogPeer();\n"
        "                        inputDialogPeer.peer = inputPeer;\n"
        "                        req.order.add(inputDialogPeer);\n"
        "                        size += inputDialogPeer.getObjectSize();\n"
        "                    }\n"
        "                }\n"
        "            }\n"
        "            getMessagesStorage().setDialogsPinned(dids, pinned);\n"
        "            colgramSaveLocalPinOrder(folderId, dids);"
    )
    _reorder_cg78 = (
        "            // COLGRAM_CG78_REORDER_PROMOTE = 1\n"
        "            int size = 0;\n"
        "            ArrayList<Long> dids = new ArrayList<>();\n"
        "            ArrayList<Integer> pinned = new ArrayList<>();\n"
        "            java.util.HashSet<Long> colgramServerOrderIds = new java.util.HashSet<>();\n"
        "            int serverPinCap = colgramServerPinCap(folderId);\n"
        "            TLRPC.User meUser = getUserConfig().getCurrentUser();\n"
        "            boolean isBotUser = meUser != null && meUser.bot;\n"
        "            for (int a = 0, N = dialogs.size(); a < N; a++) {\n"
        "                TLRPC.Dialog dialog = dialogs.get(a);\n"
        "                if (dialog instanceof TLRPC.TL_dialogFolder) {\n"
        "                    continue;\n"
        "                }\n"
        "                if (!dialog.pinned) {\n"
        "                    if (dialog.id != promoDialogId) {\n"
        "                        break;\n"
        "                    }\n"
        "                    continue;\n"
        "                }\n"
        "                if (dialog.folder_id != folderId || colgramIsDialogUnknown(dialog.id)) {\n"
        "                    continue;\n"
        "                }\n"
        "                dids.add(dialog.id);\n"
        "                pinned.add(dialog.pinnedNum);\n"
        "                if (!isBotUser && !DialogObject.isEncryptedDialog(dialog.id)\n"
        "                        && req.order.size() < serverPinCap) {\n"
        "                    TLRPC.InputPeer inputPeer = getInputPeer(dialog.id);\n"
        "                    TLRPC.Chat chat = getMessagesController().getChat(-dialog.id);\n"
        "                    if (ChatObject.isCommunity(chat)) {\n"
        "                        TLRPC.TL_inputDialogPeerCommunity inputDialogPeerCommunity = new TLRPC.TL_inputDialogPeerCommunity();\n"
        "                        inputDialogPeerCommunity.community = getMessagesController().getInputChannel(chat.id);\n"
        "                        req.order.add(inputDialogPeerCommunity);\n"
        "                        colgramServerOrderIds.add(dialog.id);\n"
        "                        size += inputDialogPeerCommunity.getObjectSize();\n"
        "                    } else if (!(inputPeer instanceof TLRPC.TL_inputPeerEmpty)) {\n"
        "                        TLRPC.TL_inputDialogPeer inputDialogPeer = new TLRPC.TL_inputDialogPeer();\n"
        "                        inputDialogPeer.peer = inputPeer;\n"
        "                        req.order.add(inputDialogPeer);\n"
        "                        colgramServerOrderIds.add(dialog.id);\n"
        "                        size += inputDialogPeer.getObjectSize();\n"
        "                    }\n"
        "                }\n"
        "            }\n"
        "            getMessagesStorage().setDialogsPinned(dids, pinned);\n"
        "            colgramSaveLocalPinOrder(folderId, dids, colgramServerOrderIds);"
    )
    _upgrade_or_patch(
        mc_path,
        [_reorder_cg30_shape],
        (
            "            int size = 0;\n"
            "            ArrayList<Long> dids = new ArrayList<>();\n"
            "            ArrayList<Integer> pinned = new ArrayList<>();\n"
            "            int serverPinCap = getUserConfig().isPremium() ? 10 : 5;\n"
            "            TLRPC.User meUser = getUserConfig().getCurrentUser();\n"
            "            boolean isBotUser = meUser != null && meUser.bot;\n"
            "            for (int a = 0, N = dialogs.size(); a < N; a++) {\n"
            "                TLRPC.Dialog dialog = dialogs.get(a);\n"
            "                if (dialog instanceof TLRPC.TL_dialogFolder) {\n"
            "                    continue;\n"
            "                }\n"
            "                if (!dialog.pinned) {\n"
            "                    if (dialog.id != promoDialogId) {\n"
            "                        break;\n"
            "                    }\n"
            "                    continue;\n"
            "                }\n"
            "                dids.add(dialog.id);\n"
            "                pinned.add(dialog.pinnedNum);\n"
            "                if (!isBotUser && !DialogObject.isEncryptedDialog(dialog.id) && req.order.size() < serverPinCap) {\n"
            "                    TLRPC.InputPeer inputPeer = getInputPeer(dialog.id);\n"
            "                    TLRPC.Chat chat = getMessagesController().getChat(-dialog.id);\n"
            "                    if (ChatObject.isCommunity(chat)) {\n"
            "                        TLRPC.TL_inputDialogPeerCommunity inputDialogPeerCommunity = new TLRPC.TL_inputDialogPeerCommunity();\n"
            "                        inputDialogPeerCommunity.community = getMessagesController().getInputChannel(chat.id);\n"
            "                        req.order.add(inputDialogPeerCommunity);\n"
            "                        size += inputDialogPeerCommunity.getObjectSize();\n"
            "                    } else {\n"
            "                        TLRPC.TL_inputDialogPeer inputDialogPeer = new TLRPC.TL_inputDialogPeer();\n"
            "                        inputDialogPeer.peer = inputPeer;\n"
            "                        req.order.add(inputDialogPeer);\n"
            "                        size += inputDialogPeer.getObjectSize();\n"
            "                    }\n"
            "                }\n"
            "            }\n"
            "            getMessagesStorage().setDialogsPinned(dids, pinned);\n"
            "            colgramSaveLocalPinOrder(folderId, dids);"
        ),
        _reorder_cg78,
        "MessagesController.reorderPinnedDialogs promote top serverPinCap & sync serverOrderIds (CG78)",
        patch_file_eol=patch_file_eol,
        marker="COLGRAM_CG78_REORDER_PROMOTE = 1",
    )

    # 10. Per-folder colgramLocalPins_f0 / colgramLocalPins_f1 + one-time colgramLocalPinsMigratedV2 wipe +
    #     colgramClearLocalPin + folder-scoped colgramSaveLocalPinOrder.
    #     Keeps `colgramCachedLocalPins` field name (SparseArray<LinkedHashSet<Long>>) for perf #1 compatibility
    #     and preserves `// Colgram S2: overflow-only local pin order` for perf #4 & cg24 Pass-2 convergence.
    _local_pins_cg24_shape = (
        "    // Colgram: client-side pins that survive the server's 5/10 limit (main list, archive, bots, folders)\n"
        "    private final Object colgramLocalPinsLock = new Object();\n"
        "    private volatile java.util.LinkedHashSet<Long> colgramCachedLocalPins;\n"
        "    private final SparseArray<LongSparseIntArray> colgramCachedFolderPins = new SparseArray<>();\n"
        "    private static final LongSparseIntArray COLGRAM_EMPTY_FOLDER_PINS = new LongSparseIntArray(0);\n"
        "\n"
        "    private java.util.LinkedHashSet<Long> colgramLocalPinIds() {\n"
        "        java.util.LinkedHashSet<Long> cached = colgramCachedLocalPins;\n"
        "        if (cached != null) {\n"
        "            return cached;\n"
        "        }\n"
        "        synchronized (colgramLocalPinsLock) {\n"
        "            cached = colgramCachedLocalPins;\n"
        "            if (cached != null) {\n"
        "                return cached;\n"
        "            }\n"
        "            java.util.LinkedHashSet<Long> set = new java.util.LinkedHashSet<>();\n"
        "            if (mainPreferences != null) {\n"
        '                String raw = mainPreferences.getString("colgramLocalPins", "");\n'
        "                if (raw != null && !raw.isEmpty()) {\n"
        '                    for (String s : raw.split(",")) {\n'
        "                        try {\n"
        "                            set.add(Long.parseLong(s));\n"
        "                        } catch (Exception ignore) {\n"
        "                        }\n"
        "                    }\n"
        "                }\n"
        "            }\n"
        "            colgramCachedLocalPins = set;\n"
        "            return set;\n"
        "        }\n"
        "    }\n"
        "\n"
        "    private void colgramPersistLocalPins(java.util.LinkedHashSet<Long> pins) {\n"
        "        if (mainPreferences == null) {\n"
        "            return;\n"
        "        }\n"
        "        StringBuilder sb = new StringBuilder();\n"
        "        for (Long id : pins) {\n"
        "            if (sb.length() > 0) {\n"
        "                sb.append(',');\n"
        "            }\n"
        "            sb.append(id);\n"
        "        }\n"
        '        mainPreferences.edit().putString("colgramLocalPins", sb.toString()).apply();\n'
        "    }\n"
        "\n"
        "    private void colgramSetLocalPin(long dialogId, boolean add) {\n"
        "        synchronized (colgramLocalPinsLock) {\n"
        "            java.util.LinkedHashSet<Long> set = colgramLocalPinIds();\n"
        "            java.util.LinkedHashSet<Long> updated;\n"
        "            boolean changed;\n"
        "            if (add) {\n"
        "                if (!set.isEmpty() && set.iterator().next() == dialogId) {\n"
        "                    return;\n"
        "                }\n"
        "                // Insert newly pinned chat at the TOP (first in LinkedHashSet -> highest pinnedNum!)\n"
        "                updated = new java.util.LinkedHashSet<>(set.size() + 1);\n"
        "                updated.add(dialogId);\n"
        "                updated.addAll(set);\n"
        "                changed = !updated.equals(set);\n"
        "            } else {\n"
        "                if (!set.contains(dialogId)) {\n"
        "                    return;\n"
        "                }\n"
        "                updated = new java.util.LinkedHashSet<>(set);\n"
        "                changed = updated.remove(dialogId);\n"
        "            }\n"
        "            if (!changed) {\n"
        "                return;\n"
        "            }\n"
        "            colgramCachedLocalPins = updated;\n"
        "            colgramPersistLocalPins(updated);\n"
        "        }\n"
        "    }\n"
        "\n"
        "    private void colgramSaveLocalPinOrder(int folderId, ArrayList<Long> orderedDids) {\n"
        "        // Colgram S2: overflow-only local pin order\n"
        "        if (mainPreferences == null) {\n"
        "            return;\n"
        "        }\n"
        "        TLRPC.User mePinUser = getUserConfig().getCurrentUser();\n"
        "        boolean isBotPinUser = mePinUser != null && mePinUser.bot;\n"
        "        int serverPinCap = folderId == 1 ? (getUserConfig().isPremium() ? 200 : 100) : (getUserConfig().isPremium() ? 10 : 5);\n"
        "        synchronized (colgramLocalPinsLock) {\n"
        "            java.util.LinkedHashSet<Long> existingSet = colgramLocalPinIds();\n"
        "            java.util.LinkedHashSet<Long> merged = new java.util.LinkedHashSet<>();\n"
        "            int serverCount = 0;\n"
        "            if (orderedDids != null) {\n"
        "                for (int i = 0; i < orderedDids.size(); i++) {\n"
        "                    Long id = orderedDids.get(i);\n"
        "                    if (id == null) continue;\n"
        "                    if (isBotPinUser || DialogObject.isEncryptedDialog(id)) {\n"
        "                        merged.add(id);\n"
        "                    } else {\n"
        "                        serverCount++;\n"
        "                        if (serverCount > serverPinCap) {\n"
        "                            merged.add(id);\n"
        "                        }\n"
        "                    }\n"
        "                }\n"
        "            }\n"
        "            for (Long existing : existingSet) {\n"
        "                TLRPC.Dialog d = dialogs_dict.get(existing);\n"
        "                if (d != null && d.folder_id != folderId) {\n"
        "                    merged.add(existing);\n"
        "                }\n"
        "            }\n"
        "            if (merged.equals(existingSet)) {\n"
        "                return;\n"
        "            }\n"
        "            colgramCachedLocalPins = merged;\n"
        "            colgramPersistLocalPins(merged);\n"
        "        }\n"
        "    }"
    )

    _local_pins_perf4_shape = (
        "    // Colgram: client-side pins that survive the server's 5/10 limit (main list, archive, bots, folders)\n"
        "    private final Object colgramLocalPinsLock = new Object();\n"
        "    private volatile java.util.LinkedHashSet<Long> colgramCachedLocalPins;\n"
        "    private final SparseArray<LongSparseIntArray> colgramCachedFolderPins = new SparseArray<>();\n"
        "    private static final LongSparseIntArray COLGRAM_EMPTY_FOLDER_PINS = new LongSparseIntArray(0);\n"
        "\n"
        "    private java.util.LinkedHashSet<Long> colgramLocalPinIds() {\n"
        "        java.util.LinkedHashSet<Long> cached = colgramCachedLocalPins;\n"
        "        if (cached != null) {\n"
        "            return cached;\n"
        "        }\n"
        "        synchronized (colgramLocalPinsLock) {\n"
        "            cached = colgramCachedLocalPins;\n"
        "            if (cached != null) {\n"
        "                return cached;\n"
        "            }\n"
        "            java.util.LinkedHashSet<Long> set = new java.util.LinkedHashSet<>();\n"
        "            if (mainPreferences != null) {\n"
        '                String raw = mainPreferences.getString("colgramLocalPins", "");\n'
        "                if (raw != null && !raw.isEmpty()) {\n"
        '                    for (String s : raw.split(",")) {\n'
        "                        try {\n"
        "                            set.add(Long.parseLong(s));\n"
        "                        } catch (Exception ignore) {\n"
        "                        }\n"
        "                    }\n"
        "                }\n"
        "            }\n"
        "            colgramCachedLocalPins = set;\n"
        "            return set;\n"
        "        }\n"
        "    }\n"
        "\n"
        "    private void colgramPersistLocalPins(java.util.LinkedHashSet<Long> pins) {\n"
        "        if (mainPreferences == null) {\n"
        "            return;\n"
        "        }\n"
        "        StringBuilder sb = new StringBuilder();\n"
        "        for (Long id : pins) {\n"
        "            if (sb.length() > 0) {\n"
        "                sb.append(',');\n"
        "            }\n"
        "            sb.append(id);\n"
        "        }\n"
        '        mainPreferences.edit().putString("colgramLocalPins", sb.toString()).apply();\n'
        "    }\n"
        "\n"
        "    private void colgramSetLocalPin(long dialogId, boolean add) {\n"
        "        synchronized (colgramLocalPinsLock) {\n"
        "            java.util.LinkedHashSet<Long> set = colgramLocalPinIds();\n"
        "            java.util.LinkedHashSet<Long> updated;\n"
        "            boolean changed;\n"
        "            if (add) {\n"
        "                if (!set.isEmpty() && set.iterator().next() == dialogId) {\n"
        "                    return;\n"
        "                }\n"
        "                // Insert newly pinned chat at the TOP (first in LinkedHashSet -> highest pinnedNum!)\n"
        "                updated = new java.util.LinkedHashSet<>(set.size() + 1);\n"
        "                updated.add(dialogId);\n"
        "                updated.addAll(set);\n"
        "                changed = !updated.equals(set);\n"
        "            } else {\n"
        "                if (!set.contains(dialogId)) {\n"
        "                    return;\n"
        "                }\n"
        "                updated = new java.util.LinkedHashSet<>(set);\n"
        "                changed = updated.remove(dialogId);\n"
        "            }\n"
        "            if (!changed) {\n"
        "                return;\n"
        "            }\n"
        "            colgramCachedLocalPins = updated;\n"
        "            colgramPersistLocalPins(updated);\n"
        "        }\n"
        "    }\n"
        "\n"
        "    private void colgramSaveLocalPinOrder(int folderId, ArrayList<Long> orderedDids) {\n"
        "        // Colgram S2: overflow-only local pin order\n"
        "        if (mainPreferences == null) {\n"
        "            return;\n"
        "        }\n"
        "        synchronized (colgramLocalPinsLock) {\n"
        "            java.util.LinkedHashSet<Long> existingSet = colgramLocalPinIds();\n"
        "            // Preserve pins belonging to other folders (e.g., Archive folderId=1 when saving main folderId=0)\n"
        "            java.util.LinkedHashSet<Long> merged = new java.util.LinkedHashSet<>();\n"
        "            if (orderedDids != null) {\n"
        "                for (int i = 0; i < orderedDids.size(); i++) {\n"
        "                    Long id = orderedDids.get(i);\n"
        "                    if (id != null) merged.add(id);\n"
        "                }\n"
        "            }\n"
        "            for (Long existing : existingSet) {\n"
        "                TLRPC.Dialog d = dialogs_dict.get(existing);\n"
        "                if (d != null && d.folder_id != folderId) {\n"
        "                    merged.add(existing);\n"
        "                }\n"
        "            }\n"
        "            if (merged.equals(existingSet)) {\n"
        "                return;\n"
        "            }\n"
        "            colgramCachedLocalPins = merged;\n"
        "            colgramPersistLocalPins(merged);\n"
        "        }\n"
        "    }"
    )

    _local_pins_raw010_shape = (
        "    // Colgram: client-side pins that survive the server's 5/10 limit (main list, archive, bots, folders)\n"
        "    private java.util.LinkedHashSet<Long> colgramLocalPinIds() {\n"
        "        java.util.LinkedHashSet<Long> set = new java.util.LinkedHashSet<>();\n"
        '        String raw = mainPreferences.getString("colgramLocalPins", "");\n'
        "        if (raw != null && !raw.isEmpty()) {\n"
        '            for (String s : raw.split(",")) {\n'
        "                try {\n"
        "                    set.add(Long.parseLong(s));\n"
        "                } catch (Exception ignore) {\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        return set;\n"
        "    }\n"
        "\n"
        "    private void colgramSetLocalPin(long dialogId, boolean add) {\n"
        "        java.util.LinkedHashSet<Long> set = colgramLocalPinIds();\n"
        "        boolean changed;\n"
        "        if (add) {\n"
        "            // Insert newly pinned chat at the TOP (first in LinkedHashSet -> highest pinnedNum!)\n"
        "            java.util.LinkedHashSet<Long> updated = new java.util.LinkedHashSet<>();\n"
        "            updated.add(dialogId);\n"
        "            updated.addAll(set);\n"
        "            changed = !updated.equals(set);\n"
        "            set = updated;\n"
        "        } else {\n"
        "            changed = set.remove(dialogId);\n"
        "        }\n"
        "        if (!changed) {\n"
        "            return;\n"
        "        }\n"
        "        StringBuilder sb = new StringBuilder();\n"
        "        for (Long l : set) {\n"
        "            if (sb.length() > 0) {\n"
        "                sb.append(',');\n"
        "            }\n"
        "            sb.append(l);\n"
        "        }\n"
        '        mainPreferences.edit().putString("colgramLocalPins", sb.toString()).apply();\n'
        "    }\n"
        "\n"
        "    private void colgramSaveLocalPinOrder(int folderId, ArrayList<Long> orderedDids) {\n"
        "        if (mainPreferences == null) {\n"
        "            return;\n"
        "        }\n"
        "        // Preserve pins belonging to other folders (e.g., Archive folderId=1 when saving main folderId=0)\n"
        "        java.util.LinkedHashSet<Long> merged = new java.util.LinkedHashSet<>();\n"
        "        if (orderedDids != null) {\n"
        "            for (int i = 0; i < orderedDids.size(); i++) {\n"
        "                Long id = orderedDids.get(i);\n"
        "                if (id != null) merged.add(id);\n"
        "            }\n"
        "        }\n"
        "        for (Long existing : colgramLocalPinIds()) {\n"
        "            TLRPC.Dialog d = dialogs_dict.get(existing);\n"
        "            if (d != null && d.folder_id != folderId) {\n"
        "                merged.add(existing);\n"
        "            }\n"
        "        }\n"
        "        StringBuilder sb = new StringBuilder();\n"
        "        for (Long id : merged) {\n"
        "            if (sb.length() > 0) sb.append(',');\n"
        "            sb.append(id);\n"
        "        }\n"
        '        mainPreferences.edit().putString("colgramLocalPins", sb.toString()).apply();\n'
        "    }"
    )

    _local_pins_cg30 = (
        "    // Colgram CG30/CG78: folder-isolated local overflow pins (f0 Main / f1 Archive) with legacy migration\n"
        "    private final Object colgramLocalPinsLock = new Object();\n"
        "    private volatile SparseArray<java.util.LinkedHashSet<Long>> colgramCachedLocalPins;\n"
        "    private final SparseArray<LongSparseIntArray> colgramCachedFolderPins = new SparseArray<>();\n"
        "    private static final LongSparseIntArray COLGRAM_EMPTY_FOLDER_PINS = new LongSparseIntArray(0);\n"
        "\n"
        "    private static int colgramNormalizePinFolderId(int folderId) {\n"
        "        return folderId == 1 ? 1 : 0;\n"
        "    }\n"
        "\n"
        "    private static String colgramLocalPinsKey(int folderId) {\n"
        '        return folderId == 1 ? "colgramLocalPins_f1" : "colgramLocalPins_f0";\n'
        "    }\n"
        "\n"
        "    private int colgramServerPinCap(int folderId) {\n"
        "        return folderId == 1\n"
        "                ? (getUserConfig().isPremium() ? 200 : 100)\n"
        "                : (getUserConfig().isPremium() ? 10 : 5);\n"
        "    }\n"
        "\n"
        "    public int colgramGetServerFolderPinCap() {\n"
        "        // COLGRAM_CG78_FOLDER_CAP_CHATS = 1\n"
        "        int configured = getUserConfig().isPremium() ? config.dialogFiltersChatsLimitPremium.get() : config.dialogFiltersChatsLimitDefault.get();\n"
        "        if (configured >= 50 && configured < 1000) {\n"
        "            return configured;\n"
        "        }\n"
        "        return getUserConfig().isPremium() ? colgramServerFilterPinLimitPremium : colgramServerFilterPinLimitDefault;\n"
        "    }\n"
        "\n"
        "    public boolean colgramIsLocalPinned(int folderId, long dialogId) {\n"
        "        return colgramLocalPinIds(folderId).contains(dialogId);\n"
        "    }\n"
        "\n"
        "    private boolean colgramIsDialogUnknown(long dialogId) {\n"
        "        return getMessagesStorage().isUnknownDialog(dialogId) || colgramPendingUnknownDialogs.containsKey(dialogId);\n"
        "    }\n"
        "\n"
        "    private void colgramEnsureLocalPinsMigratedLocked() {\n"
        "        if (mainPreferences == null) {\n"
        "            return;\n"
        "        }\n"
        '        if (!mainPreferences.getBoolean("colgramLocalPinsMigratedV2", false)) {\n'
        "            SharedPreferences.Editor ed = mainPreferences.edit();\n"
        '            String legacy = mainPreferences.getString("colgramLocalPins", "");\n'
        '            String existingF0 = mainPreferences.getString("colgramLocalPins_f0", "");\n'
        "            if (legacy != null && !legacy.isEmpty() && (existingF0 == null || existingF0.isEmpty())) {\n"
        "                StringBuilder migrated = new StringBuilder();\n"
        '                for (String s : legacy.split(",")) {\n'
        "                    if (s == null || s.isEmpty()) continue;\n"
        "                    try {\n"
        "                        long lid = Long.parseLong(s.trim());\n"
        "                        if (lid != 0) {\n"
        "                            if (migrated.length() > 0) migrated.append(',');\n"
        "                            migrated.append(lid);\n"
        "                        }\n"
        "                    } catch (Exception ignore) {\n"
        "                    }\n"
        "                }\n"
        "                if (migrated.length() > 0) {\n"
        '                    ed.putString("colgramLocalPins_f0", migrated.toString());\n'
        "                }\n"
        "            }\n"
        '            ed.remove("colgramLocalPins").putBoolean("colgramLocalPinsMigratedV2", true).apply();\n'
        "        }\n"
        "    }\n"
        "\n"
        "    private void colgramUpdateCachedLocalPinsLocked(int normFolder, java.util.LinkedHashSet<Long> updated) {\n"
        "        SparseArray<java.util.LinkedHashSet<Long>> prev = colgramCachedLocalPins;\n"
        "        SparseArray<java.util.LinkedHashSet<Long>> next = new SparseArray<>(2);\n"
        "        if (prev != null) {\n"
        "            for (int i = 0; i < prev.size(); i++) {\n"
        "                next.put(prev.keyAt(i), prev.valueAt(i));\n"
        "            }\n"
        "        }\n"
        "        next.put(normFolder, updated);\n"
        "        colgramCachedLocalPins = next;\n"
        "    }\n"
        "\n"
        "    private java.util.LinkedHashSet<Long> colgramLocalPinIds(int folderId) {\n"
        "        int normFolder = colgramNormalizePinFolderId(folderId);\n"
        "        SparseArray<java.util.LinkedHashSet<Long>> byFolder = colgramCachedLocalPins;\n"
        "        if (byFolder != null) {\n"
        "            java.util.LinkedHashSet<Long> cached = byFolder.get(normFolder);\n"
        "            if (cached != null) {\n"
        "                return cached;\n"
        "            }\n"
        "        }\n"
        "        synchronized (colgramLocalPinsLock) {\n"
        "            colgramEnsureLocalPinsMigratedLocked();\n"
        "            byFolder = colgramCachedLocalPins;\n"
        "            if (byFolder != null) {\n"
        "                java.util.LinkedHashSet<Long> cached = byFolder.get(normFolder);\n"
        "                if (cached != null) {\n"
        "                    return cached;\n"
        "                }\n"
        "            }\n"
        "            java.util.LinkedHashSet<Long> set = new java.util.LinkedHashSet<>();\n"
        "            if (mainPreferences != null) {\n"
        '                String raw = mainPreferences.getString(colgramLocalPinsKey(normFolder), "");\n'
        "                if (raw != null && !raw.isEmpty()) {\n"
        '                    for (String s : raw.split(",")) {\n'
        "                        if (s == null || s.isEmpty()) continue;\n"
        "                        try {\n"
        "                            set.add(Long.parseLong(s));\n"
        "                        } catch (Exception ignore) {\n"
        "                        }\n"
        "                    }\n"
        "                }\n"
        "            }\n"
        "            colgramUpdateCachedLocalPinsLocked(normFolder, set);\n"
        "            return set;\n"
        "        }\n"
        "    }\n"
        "\n"
        "    private void colgramPersistLocalPins(int folderId, java.util.LinkedHashSet<Long> pins) {\n"
        "        if (mainPreferences == null) {\n"
        "            return;\n"
        "        }\n"
        "        String key = colgramLocalPinsKey(colgramNormalizePinFolderId(folderId));\n"
        "        if (pins == null || pins.isEmpty()) {\n"
        "            mainPreferences.edit().remove(key).apply();\n"
        "            return;\n"
        "        }\n"
        "        StringBuilder sb = new StringBuilder();\n"
        "        for (Long id : pins) {\n"
        "            if (sb.length() > 0) {\n"
        "                sb.append(',');\n"
        "            }\n"
        "            sb.append(id);\n"
        "        }\n"
        "        mainPreferences.edit().putString(key, sb.toString()).apply();\n"
        "    }\n"
        "\n"
        "    private void colgramClearLocalPin(long dialogId) {\n"
        "        synchronized (colgramLocalPinsLock) {\n"
        "            colgramEnsureLocalPinsMigratedLocked();\n"
        "            for (int f = 0; f <= 1; f++) {\n"
        "                java.util.LinkedHashSet<Long> set = colgramLocalPinIds(f);\n"
        "                if (!set.contains(dialogId)) {\n"
        "                    continue;\n"
        "                }\n"
        "                java.util.LinkedHashSet<Long> updated = new java.util.LinkedHashSet<>(set);\n"
        "                if (updated.remove(dialogId)) {\n"
        "                    colgramUpdateCachedLocalPinsLocked(f, updated);\n"
        "                    colgramPersistLocalPins(f, updated);\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "    }\n"
        "\n"
        "    private void colgramSetLocalPin(int folderId, long dialogId, boolean add) {\n"
        "        if (!add) {\n"
        "            colgramClearLocalPin(dialogId);\n"
        "            return;\n"
        "        }\n"
        "        int normFolder = colgramNormalizePinFolderId(folderId);\n"
        "        int otherFolder = normFolder == 1 ? 0 : 1;\n"
        "        synchronized (colgramLocalPinsLock) {\n"
        "            colgramEnsureLocalPinsMigratedLocked();\n"
        "            java.util.LinkedHashSet<Long> otherSet = colgramLocalPinIds(otherFolder);\n"
        "            if (otherSet.contains(dialogId)) {\n"
        "                java.util.LinkedHashSet<Long> cleanedOther = new java.util.LinkedHashSet<>(otherSet);\n"
        "                if (cleanedOther.remove(dialogId)) {\n"
        "                    colgramUpdateCachedLocalPinsLocked(otherFolder, cleanedOther);\n"
        "                    colgramPersistLocalPins(otherFolder, cleanedOther);\n"
        "                }\n"
        "            }\n"
        "            java.util.LinkedHashSet<Long> set = colgramLocalPinIds(normFolder);\n"
        "            if (!set.isEmpty() && set.iterator().next() == dialogId) {\n"
        "                return;\n"
        "            }\n"
        "            java.util.LinkedHashSet<Long> updated = new java.util.LinkedHashSet<>(set.size() + 1);\n"
        "            updated.add(dialogId);\n"
        "            updated.addAll(set);\n"
        "            if (updated.equals(set)) {\n"
        "                return;\n"
        "            }\n"
        "            colgramUpdateCachedLocalPinsLocked(normFolder, updated);\n"
        "            colgramPersistLocalPins(normFolder, updated);\n"
        "        }\n"
        "    }\n"
        "\n"
        "    private void colgramSaveLocalPinOrder(int folderId, ArrayList<Long> orderedDids) {\n"
        "        colgramSaveLocalPinOrder(folderId, orderedDids, null);\n"
        "    }\n"
        "\n"
        "    private void colgramSaveLocalPinOrder(int folderId, ArrayList<Long> orderedDids, java.util.Set<Long> serverOrderIds) {\n"
        "        // Colgram S2: overflow-only local pin order\n"
        "        if (mainPreferences == null) {\n"
        "            return;\n"
        "        }\n"
        "        int normFolder = colgramNormalizePinFolderId(folderId);\n"
        "        TLRPC.User mePinUser = getUserConfig().getCurrentUser();\n"
        "        boolean isBotPinUser = mePinUser != null && mePinUser.bot;\n"
        "        int serverPinCap = colgramServerPinCap(normFolder);\n"
        "        synchronized (colgramLocalPinsLock) {\n"
        "            colgramEnsureLocalPinsMigratedLocked();\n"
        "            java.util.LinkedHashSet<Long> existingSet = colgramLocalPinIds(normFolder);\n"
        "            java.util.LinkedHashSet<Long> updated = new java.util.LinkedHashSet<>();\n"
        "            int serverCount = 0;\n"
        "            if (orderedDids != null) {\n"
        "                for (int i = 0; i < orderedDids.size(); i++) {\n"
        "                    Long id = orderedDids.get(i);\n"
        "                    if (id == null) continue;\n"
        "                    if (colgramIsDialogUnknown(id)) continue;\n"
        "                    TLRPC.Dialog d = dialogs_dict.get(id);\n"
        "                    if (d != null && d.folder_id != normFolder) continue;\n"
        "                    if (isBotPinUser || DialogObject.isEncryptedDialog(id)) {\n"
        "                        updated.add(id);\n"
        "                    } else if (serverOrderIds != null) {\n"
        "                        if (!serverOrderIds.contains(id)) {\n"
        "                            updated.add(id);\n"
        "                        }\n"
        "                    } else {\n"
        "                        serverCount++;\n"
        "                        if (serverCount > serverPinCap) {\n"
        "                            updated.add(id);\n"
        "                        }\n"
        "                    }\n"
        "                }\n"
        "            }\n"
        "            if (updated.equals(existingSet)) {\n"
        "                return;\n"
        "            }\n"
        "            colgramUpdateCachedLocalPinsLocked(normFolder, updated);\n"
        "            colgramPersistLocalPins(normFolder, updated);\n"
        "        }\n"
        "    }"
    )

    _upgrade_or_patch(
        mc_path,
        [_local_pins_cg24_shape, _local_pins_perf4_shape],
        _local_pins_raw010_shape,
        _local_pins_cg30,
        "MessagesController per-folder colgramLocalPins_f0/f1 + V2 legacy migration + colgramClearLocalPin (CG78)",
        patch_file_eol=patch_file_eol,
        marker='mainPreferences.getBoolean("colgramLocalPinsMigratedV2", false)',
    )
    _mc_lp_norm, _ = _read_norm(mc_path)
    if "COLGRAM_CG78_FOLDER_CAP_CHATS = 1" not in _mc_lp_norm:
        _eol_replace(
            mc_path,
            (
                "    public int colgramGetServerFolderPinCap() {\n"
                "        int configured = getUserConfig().isPremium() ? config.dialogFiltersChatsLimitPremium.get() : config.dialogFiltersChatsLimitDefault.get();\n"
                "        if (configured > 0 && configured < 1000) {\n"
                "            return configured;\n"
                "        }\n"
                "        return getUserConfig().isPremium() ? colgramServerFilterPinLimitPremium : colgramServerFilterPinLimitDefault;\n"
                "    }\n"
                "\n"
                "    private boolean colgramIsDialogUnknown(long dialogId) {\n"
                "        return getMessagesStorage().isUnknownDialog(dialogId) || colgramPendingUnknownDialogs.containsKey(dialogId);\n"
                "    }\n"
                "\n"
                "    private void colgramEnsureLocalPinsMigratedLocked() {\n"
                "        if (mainPreferences == null) {\n"
                "            return;\n"
                "        }\n"
                '        if (!mainPreferences.getBoolean("colgramLocalPinsMigratedV2", false)) {\n'
                "            mainPreferences.edit()\n"
                '                    .remove("colgramLocalPins")\n'
                '                    .putBoolean("colgramLocalPinsMigratedV2", true)\n'
                "                    .apply();\n"
                "        }\n"
                "    }"
            ),
            (
                "    public int colgramGetServerFolderPinCap() {\n"
                "        // COLGRAM_CG78_FOLDER_CAP_CHATS = 1\n"
                "        int configured = getUserConfig().isPremium() ? config.dialogFiltersChatsLimitPremium.get() : config.dialogFiltersChatsLimitDefault.get();\n"
                "        if (configured >= 50 && configured < 1000) {\n"
                "            return configured;\n"
                "        }\n"
                "        return getUserConfig().isPremium() ? colgramServerFilterPinLimitPremium : colgramServerFilterPinLimitDefault;\n"
                "    }\n"
                "\n"
                "    public boolean colgramIsLocalPinned(int folderId, long dialogId) {\n"
                "        return colgramLocalPinIds(folderId).contains(dialogId);\n"
                "    }\n"
                "\n"
                "    private boolean colgramIsDialogUnknown(long dialogId) {\n"
                "        return getMessagesStorage().isUnknownDialog(dialogId) || colgramPendingUnknownDialogs.containsKey(dialogId);\n"
                "    }\n"
                "\n"
                "    private void colgramEnsureLocalPinsMigratedLocked() {\n"
                "        if (mainPreferences == null) {\n"
                "            return;\n"
                "        }\n"
                '        if (!mainPreferences.getBoolean("colgramLocalPinsMigratedV2", false)) {\n'
                "            SharedPreferences.Editor ed = mainPreferences.edit();\n"
                '            String legacy = mainPreferences.getString("colgramLocalPins", "");\n'
                '            String existingF0 = mainPreferences.getString("colgramLocalPins_f0", "");\n'
                "            if (legacy != null && !legacy.isEmpty() && (existingF0 == null || existingF0.isEmpty())) {\n"
                "                StringBuilder migrated = new StringBuilder();\n"
                '                for (String s : legacy.split(",")) {\n'
                "                    if (s == null || s.isEmpty()) continue;\n"
                "                    try {\n"
                "                        long lid = Long.parseLong(s.trim());\n"
                "                        if (lid != 0) {\n"
                "                            if (migrated.length() > 0) migrated.append(',');\n"
                "                            migrated.append(lid);\n"
                "                        }\n"
                "                    } catch (Exception ignore) {\n"
                "                    }\n"
                "                }\n"
                "                if (migrated.length() > 0) {\n"
                '                    ed.putString("colgramLocalPins_f0", migrated.toString());\n'
                "                }\n"
                "            }\n"
                '            ed.remove("colgramLocalPins").putBoolean("colgramLocalPinsMigratedV2", true).apply();\n'
                "        }\n"
                "    }"
            ),
            "MessagesController CG78 folder pin cap 100/200, colgramIsLocalPinned & legacy migration",
            patch_file_eol=patch_file_eol,
            marker="COLGRAM_CG78_FOLDER_CAP_CHATS = 1",
        )
    _eol_replace(
        mc_path,
        (
            "    private void colgramSaveLocalPinOrder(int folderId, ArrayList<Long> orderedDids) {\n"
            "        // Colgram S2: overflow-only local pin order\n"
            "        if (mainPreferences == null) {\n"
            "            return;\n"
            "        }\n"
            "        int normFolder = colgramNormalizePinFolderId(folderId);\n"
            "        TLRPC.User mePinUser = getUserConfig().getCurrentUser();\n"
            "        boolean isBotPinUser = mePinUser != null && mePinUser.bot;\n"
            "        int serverPinCap = colgramServerPinCap(normFolder);\n"
            "        synchronized (colgramLocalPinsLock) {\n"
            "            colgramEnsureLocalPinsMigratedLocked();\n"
            "            java.util.LinkedHashSet<Long> existingSet = colgramLocalPinIds(normFolder);\n"
            "            java.util.LinkedHashSet<Long> updated = new java.util.LinkedHashSet<>();\n"
            "            int serverCount = 0;\n"
            "            if (orderedDids != null) {\n"
            "                for (int i = 0; i < orderedDids.size(); i++) {\n"
            "                    Long id = orderedDids.get(i);\n"
            "                    if (id == null) continue;\n"
            "                    if (colgramIsDialogUnknown(id)) continue;\n"
            "                    TLRPC.Dialog d = dialogs_dict.get(id);\n"
            "                    if (d != null && d.folder_id != normFolder) continue;\n"
            "                    if (isBotPinUser || DialogObject.isEncryptedDialog(id)) {\n"
            "                        updated.add(id);\n"
            "                    } else {\n"
            "                        serverCount++;\n"
            "                        if (serverCount > serverPinCap) {\n"
            "                            updated.add(id);\n"
            "                        }\n"
            "                    }\n"
            "                }\n"
            "            }\n"
            "            if (updated.equals(existingSet)) {\n"
            "                return;\n"
            "            }\n"
            "            colgramUpdateCachedLocalPinsLocked(normFolder, updated);\n"
            "            colgramPersistLocalPins(normFolder, updated);\n"
            "        }\n"
            "    }"
        ),
        (
            "    private void colgramSaveLocalPinOrder(int folderId, ArrayList<Long> orderedDids) {\n"
            "        colgramSaveLocalPinOrder(folderId, orderedDids, null);\n"
            "    }\n"
            "\n"
            "    private void colgramSaveLocalPinOrder(int folderId, ArrayList<Long> orderedDids, java.util.Set<Long> serverOrderIds) {\n"
            "        // Colgram S2: overflow-only local pin order\n"
            "        if (mainPreferences == null) {\n"
            "            return;\n"
            "        }\n"
            "        int normFolder = colgramNormalizePinFolderId(folderId);\n"
            "        TLRPC.User mePinUser = getUserConfig().getCurrentUser();\n"
            "        boolean isBotPinUser = mePinUser != null && mePinUser.bot;\n"
            "        int serverPinCap = colgramServerPinCap(normFolder);\n"
            "        synchronized (colgramLocalPinsLock) {\n"
            "            colgramEnsureLocalPinsMigratedLocked();\n"
            "            java.util.LinkedHashSet<Long> existingSet = colgramLocalPinIds(normFolder);\n"
            "            java.util.LinkedHashSet<Long> updated = new java.util.LinkedHashSet<>();\n"
            "            int serverCount = 0;\n"
            "            if (orderedDids != null) {\n"
            "                for (int i = 0; i < orderedDids.size(); i++) {\n"
            "                    Long id = orderedDids.get(i);\n"
            "                    if (id == null) continue;\n"
            "                    if (colgramIsDialogUnknown(id)) continue;\n"
            "                    TLRPC.Dialog d = dialogs_dict.get(id);\n"
            "                    if (d != null && d.folder_id != normFolder) continue;\n"
            "                    if (isBotPinUser || DialogObject.isEncryptedDialog(id)) {\n"
            "                        updated.add(id);\n"
            "                    } else if (serverOrderIds != null) {\n"
            "                        if (!serverOrderIds.contains(id)) {\n"
            "                            updated.add(id);\n"
            "                        }\n"
            "                    } else {\n"
            "                        serverCount++;\n"
            "                        if (serverCount > serverPinCap) {\n"
            "                            updated.add(id);\n"
            "                        }\n"
            "                    }\n"
            "                }\n"
            "            }\n"
            "            if (updated.equals(existingSet)) {\n"
            "                return;\n"
            "            }\n"
            "            colgramUpdateCachedLocalPinsLocked(normFolder, updated);\n"
            "            colgramPersistLocalPins(normFolder, updated);\n"
            "        }\n"
            "    }"
        ),
        "MessagesController.colgramSaveLocalPinOrder align with exact serverOrderIds (CG78)",
        patch_file_eol=patch_file_eol,
        marker="private void colgramSaveLocalPinOrder(int folderId, ArrayList<Long> orderedDids, java.util.Set<Long> serverOrderIds)",
    )

    # 11. Per-folder colgramReapplyLocalPins(): cap-gated, folder-scoped shift, never touch unknown dialogs.
    #     Preserves `if (minServerPinned != Integer.MAX_VALUE && minServerPinned <= k) {` for cg24 Pass-2 convergence.
    _reapply_cg24_shape = (
        "    private void colgramReapplyLocalPins() {\n"
        "        java.util.LinkedHashSet<Long> set = colgramLocalPinIds();\n"
        "        if (set.isEmpty()) {\n"
        "            return;\n"
        "        }\n"
        "        java.util.ArrayList<TLRPC.Dialog> overflow = null;\n"
        "        for (Long id : set) {\n"
        "            TLRPC.Dialog d = dialogs_dict.get(id);\n"
        "            if (d != null && !(d instanceof TLRPC.TL_dialogFolder) && !d.pinned) {\n"
        "                if (overflow == null) overflow = new java.util.ArrayList<>();\n"
        "                overflow.add(d);\n"
        "            }\n"
        "        }\n"
        "        if (overflow == null || overflow.isEmpty()) {\n"
        "            return;\n"
        "        }\n"
        "        int k = overflow.size();\n"
        "        int minServerPinned = Integer.MAX_VALUE;\n"
        "        for (int i = 0, sz = allDialogs.size(); i < sz; i++) {\n"
        "            TLRPC.Dialog sd = allDialogs.get(i);\n"
        "            if (sd != null && sd.pinned && !(sd instanceof TLRPC.TL_dialogFolder) && sd.pinnedNum > 0) {\n"
        "                if (sd.pinnedNum < minServerPinned) minServerPinned = sd.pinnedNum;\n"
        "            }\n"
        "        }\n"
        "        if (minServerPinned != Integer.MAX_VALUE && minServerPinned <= k) {\n"
        "            int shift = (k + 1) - minServerPinned;\n"
        "            for (int i = 0, sz = allDialogs.size(); i < sz; i++) {\n"
        "                TLRPC.Dialog sd = allDialogs.get(i);\n"
        "                if (sd != null && sd.pinned && !(sd instanceof TLRPC.TL_dialogFolder)) {\n"
        "                    sd.pinnedNum += shift;\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        for (int i = 0; i < k; i++) {\n"
        "            TLRPC.Dialog od = overflow.get(i);\n"
        "            od.pinned = true;\n"
        "            od.pinnedNum = k - i;\n"
        "        }\n"
        "    }"
    )

    _reapply_perf5_shape = (
        "    private void colgramReapplyLocalPins() {\n"
        "        java.util.LinkedHashSet<Long> set = colgramLocalPinIds();\n"
        "        if (set.isEmpty()) {\n"
        "            return;\n"
        "        }\n"
        "        // Apply exact saved pinned ordering (first in set = highest pinnedNum -> top of list)\n"
        "        int total = set.size();\n"
        "        int idx = 0;\n"
        "        for (Long id : set) {\n"
        "            TLRPC.Dialog d = dialogs_dict.get(id);\n"
        "            int targetNum = total - idx;\n"
        "            if (d != null && !(d instanceof TLRPC.TL_dialogFolder)) {\n"
        "                if (!d.pinned || d.pinnedNum != targetNum) {\n"
        "                    d.pinned = true;\n"
        "                    d.pinnedNum = targetNum;\n"
        "                }\n"
        "            }\n"
        "            idx++;\n"
        "        }\n"
        "    }"
    )

    _reapply_raw010_shape = (
        "    private void colgramReapplyLocalPins() {\n"
        "        java.util.LinkedHashSet<Long> set = colgramLocalPinIds();\n"
        "        if (set.isEmpty()) {\n"
        "            return;\n"
        "        }\n"
        "        // Apply exact saved pinned ordering (first in set = highest pinnedNum -> top of list)\n"
        "        int total = set.size();\n"
        "        int idx = 0;\n"
        "        for (Long id : set) {\n"
        "            TLRPC.Dialog d = dialogs_dict.get(id);\n"
        "            if (d != null && !(d instanceof TLRPC.TL_dialogFolder)) {\n"
        "                d.pinned = true;\n"
        "                d.pinnedNum = total - idx;\n"
        "            }\n"
        "            idx++;\n"
        "        }\n"
        "    }"
    )

    _reapply_cg30 = (
        "    private void colgramReapplyLocalPins() {\n"
        "        colgramReapplyLocalPinsForFolder(0);\n"
        "        colgramReapplyLocalPinsForFolder(1);\n"
        "    }\n"
        "\n"
        "    private void colgramReapplyLocalPinsForFolder(int folderId) {\n"
        "        // COLGRAM_CG78_REAPPLY_NO_WIPE = 1\n"
        "        java.util.LinkedHashSet<Long> set = colgramLocalPinIds(folderId);\n"
        "        if (set.isEmpty()) {\n"
        "            return;\n"
        "        }\n"
        "        int minServerPinned = Integer.MAX_VALUE;\n"
        "        for (int i = 0, sz = allDialogs.size(); i < sz; i++) {\n"
        "            TLRPC.Dialog sd = allDialogs.get(i);\n"
        "            if (sd != null && sd.pinned && sd.folder_id == folderId && !(sd instanceof TLRPC.TL_dialogFolder)) {\n"
        "                if (sd.pinnedNum > 0 && sd.pinnedNum < minServerPinned) {\n"
        "                    minServerPinned = sd.pinnedNum;\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        java.util.ArrayList<TLRPC.Dialog> overflow = null;\n"
        "        for (Long id : set) {\n"
        "            if (id == null) continue;\n"
        "            if (colgramIsDialogUnknown(id)) continue;\n"
        "            TLRPC.Dialog d = dialogs_dict.get(id);\n"
        "            if (d != null && d.folder_id == folderId && !(d instanceof TLRPC.TL_dialogFolder) && !d.pinned) {\n"
        "                if (overflow == null) overflow = new java.util.ArrayList<>();\n"
        "                overflow.add(d);\n"
        "            }\n"
        "        }\n"
        "        if (overflow == null || overflow.isEmpty()) {\n"
        "            return;\n"
        "        }\n"
        "        int k = overflow.size();\n"
        "        ArrayList<Long> repairedDids = new ArrayList<>(k);\n"
        "        ArrayList<Integer> repairedNums = new ArrayList<>(k);\n"
        "        if (minServerPinned != Integer.MAX_VALUE && minServerPinned <= k) {\n"
        "            int shift = (k + 1) - minServerPinned;\n"
        "            for (int i = 0, sz = allDialogs.size(); i < sz; i++) {\n"
        "                TLRPC.Dialog sd = allDialogs.get(i);\n"
        "                if (sd != null && sd.pinned && sd.folder_id == folderId && !(sd instanceof TLRPC.TL_dialogFolder)) {\n"
        "                    sd.pinnedNum += shift;\n"
        "                    repairedDids.add(sd.id);\n"
        "                    repairedNums.add(sd.pinnedNum);\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        for (int i = 0; i < k; i++) {\n"
        "            TLRPC.Dialog od = overflow.get(i);\n"
        "            od.pinned = true;\n"
        "            od.pinnedNum = k - i;\n"
        "            repairedDids.add(od.id);\n"
        "            repairedNums.add(od.pinnedNum);\n"
        "        }\n"
        "        if (!repairedDids.isEmpty()) {\n"
        "            getMessagesStorage().setDialogsPinned(repairedDids, repairedNums);\n"
        "        }\n"
        "    }"
    )

    _reapply_cg30_prev = (
        "    private void colgramReapplyLocalPins() {\n"
        "        colgramReapplyLocalPinsForFolder(0);\n"
        "        colgramReapplyLocalPinsForFolder(1);\n"
        "    }\n"
        "\n"
        "    private void colgramReapplyLocalPinsForFolder(int folderId) {\n"
        "        java.util.LinkedHashSet<Long> set = colgramLocalPinIds(folderId);\n"
        "        if (set.isEmpty()) {\n"
        "            return;\n"
        "        }\n"
        "        TLRPC.User meUser = getUserConfig().getCurrentUser();\n"
        "        boolean isBotUser = meUser != null && meUser.bot;\n"
        "        int serverCap = colgramServerPinCap(folderId);\n"
        "        int serverPinnedCount = 0;\n"
        "        int minServerPinned = Integer.MAX_VALUE;\n"
        "        for (int i = 0, sz = allDialogs.size(); i < sz; i++) {\n"
        "            TLRPC.Dialog sd = allDialogs.get(i);\n"
        "            if (sd != null && sd.pinned && sd.folder_id == folderId && !(sd instanceof TLRPC.TL_dialogFolder)) {\n"
        "                if (!DialogObject.isEncryptedDialog(sd.id) && !set.contains(sd.id)) {\n"
        "                    serverPinnedCount++;\n"
        "                }\n"
        "                if (sd.pinnedNum > 0 && sd.pinnedNum < minServerPinned) {\n"
        "                    minServerPinned = sd.pinnedNum;\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        boolean allowNonSecretOverflow = isBotUser || serverPinnedCount >= serverCap;\n"
        "        java.util.ArrayList<TLRPC.Dialog> overflow = null;\n"
        "        for (Long id : set) {\n"
        "            if (id == null) continue;\n"
        "            if (colgramIsDialogUnknown(id)) continue;\n"
        "            boolean isSecret = DialogObject.isEncryptedDialog(id);\n"
        "            if (!isSecret && !allowNonSecretOverflow) {\n"
        "                continue;\n"
        "            }\n"
        "            TLRPC.Dialog d = dialogs_dict.get(id);\n"
        "            if (d != null && d.folder_id == folderId && !(d instanceof TLRPC.TL_dialogFolder) && !d.pinned) {\n"
        "                if (overflow == null) overflow = new java.util.ArrayList<>();\n"
        "                overflow.add(d);\n"
        "            }\n"
        "        }\n"
        "        if (overflow == null || overflow.isEmpty()) {\n"
        "            return;\n"
        "        }\n"
        "        int k = overflow.size();\n"
        "        if (minServerPinned != Integer.MAX_VALUE && minServerPinned <= k) {\n"
        "            int shift = (k + 1) - minServerPinned;\n"
        "            for (int i = 0, sz = allDialogs.size(); i < sz; i++) {\n"
        "                TLRPC.Dialog sd = allDialogs.get(i);\n"
        "                if (sd != null && sd.pinned && sd.folder_id == folderId && !(sd instanceof TLRPC.TL_dialogFolder)) {\n"
        "                    sd.pinnedNum += shift;\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        for (int i = 0; i < k; i++) {\n"
        "            TLRPC.Dialog od = overflow.get(i);\n"
        "            od.pinned = true;\n"
        "            od.pinnedNum = k - i;\n"
        "        }\n"
        "    }"
    )

    _upgrade_or_patch(
        mc_path,
        [_reapply_cg30_prev, _reapply_cg24_shape, _reapply_perf5_shape],
        _reapply_raw010_shape,
        _reapply_cg30,
        "MessagesController.colgramReapplyLocalPins always reapply & persist to SQLite (CG78)",
        patch_file_eol=patch_file_eol,
        marker="COLGRAM_CG78_REAPPLY_NO_WIPE = 1",
    )

    # 12. Fix custom folder pins: colgramSetFolderPinned & colgramApplyFolderLocalPins.
    #     Uses colgramGetServerFolderPinCap() (100/200), prunes non-secret below serverCap,
    #     and never injects archived dialogs into alwaysShow when DIALOG_FILTER_FLAG_EXCLUDE_ARCHIVED.
    #     Preserves both CG24 S2 markers for perf #5/#6 & cg24 Pass-2 convergence.
    _folder_pins_cg24_shape = (
        "    public void colgramSetFolderPinned(int filterId, LongSparseIntArray pinnedDialogs) {\n"
        "        // Colgram S2: overflow-only folder pins\n"
        "        if (mainPreferences == null) {\n"
        "            return;\n"
        "        }\n"
        "        TLRPC.User meUser = getUserConfig().getCurrentUser();\n"
        "        boolean isBotUser = meUser != null && meUser.bot;\n"
        "        int serverCap = getUserConfig().isPremium() ? 10 : 5;\n"
        "        LongSparseIntArray overflowOnly = new LongSparseIntArray();\n"
        "        if (pinnedDialogs != null && pinnedDialogs.size() > 0) {\n"
        "            int total = pinnedDialogs.size();\n"
        "            ArrayList<Long> nonEnc = new ArrayList<>(total);\n"
        "            for (int i = 0; i < total; i++) {\n"
        "                long did = pinnedDialogs.keyAt(i);\n"
        "                int pinIdx = pinnedDialogs.valueAt(i);\n"
        "                if (isBotUser || DialogObject.isEncryptedDialog(did)) {\n"
        "                    overflowOnly.put(did, pinIdx);\n"
        "                } else {\n"
        "                    nonEnc.add(did);\n"
        "                }\n"
        "            }\n"
        "            if (nonEnc.size() > serverCap) {\n"
        "                java.util.Collections.sort(nonEnc, (o1, o2) -> Integer.compare(pinnedDialogs.get(o1), pinnedDialogs.get(o2)));\n"
        "                for (int i = serverCap; i < nonEnc.size(); i++) {\n"
        "                    long overDid = nonEnc.get(i);\n"
        "                    overflowOnly.put(overDid, pinnedDialogs.get(overDid));\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        LongSparseIntArray existing = colgramGetFolderPins(filterId);\n"
        "        if (colgramFolderPinsEqual(existing, overflowOnly)) {\n"
        "            return;\n"
        "        }\n"
        '        String key = "colgramFolderPins_" + filterId;\n'
        "        if (overflowOnly.size() == 0) {\n"
        "            colgramCachedFolderPins.put(filterId, COLGRAM_EMPTY_FOLDER_PINS);\n"
        "            mainPreferences.edit().remove(key).apply();\n"
        "            return;\n"
        "        }\n"
        "        int n = overflowOnly.size();\n"
        "        LongSparseIntArray copy = new LongSparseIntArray(n);\n"
        "        StringBuilder sb = new StringBuilder();\n"
        "        for (int i = 0; i < n; i++) {\n"
        "            long did = overflowOnly.keyAt(i);\n"
        "            int pinIdx = overflowOnly.valueAt(i);\n"
        "            copy.put(did, pinIdx);\n"
        "            if (sb.length() > 0) sb.append(';');\n"
        "            sb.append(did).append(':').append(pinIdx);\n"
        "        }\n"
        "        colgramCachedFolderPins.put(filterId, copy);\n"
        "        mainPreferences.edit().putString(key, sb.toString()).apply();\n"
        "    }\n"
        "\n"
        "    public void colgramApplyFolderLocalPins(DialogFilter filter) {\n"
        "        // Colgram S2: overflow-only apply folder pins\n"
        "        if (filter == null || mainPreferences == null) {\n"
        "            return;\n"
        "        }\n"
        "        LongSparseIntArray cached = colgramGetFolderPins(filter.id);\n"
        "        int n = cached.size();\n"
        "        if (n == 0) {\n"
        "            return;\n"
        "        }\n"
        "        int maxServerIdx = 0;\n"
        "        for (int i = 0, sz = filter.pinnedDialogs.size(); i < sz; i++) {\n"
        "            int v = filter.pinnedDialogs.valueAt(i);\n"
        "            if (v > maxServerIdx) maxServerIdx = v;\n"
        "        }\n"
        "        for (int i = 0; i < n; i++) {\n"
        "            long did = cached.keyAt(i);\n"
        "            if (filter.pinnedDialogs.indexOfKey(did) < 0) {\n"
        "                filter.pinnedDialogs.put(did, ++maxServerIdx);\n"
        "                if (!filter.alwaysShow.contains(did)) {\n"
        "                    filter.alwaysShow.add(did);\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "    }"
    )

    _folder_pins_perf_shape = (
        "    public void colgramSetFolderPinned(int filterId, LongSparseIntArray pinnedDialogs) {\n"
        "        if (mainPreferences == null) {\n"
        "            return;\n"
        "        }\n"
        "        LongSparseIntArray existing = colgramGetFolderPins(filterId);\n"
        "        if (colgramFolderPinsEqual(existing, pinnedDialogs)) {\n"
        "            return;\n"
        "        }\n"
        '        String key = "colgramFolderPins_" + filterId;\n'
        "        if (pinnedDialogs == null || pinnedDialogs.size() == 0) {\n"
        "            colgramCachedFolderPins.put(filterId, COLGRAM_EMPTY_FOLDER_PINS);\n"
        "            mainPreferences.edit().remove(key).apply();\n"
        "            return;\n"
        "        }\n"
        "        int n = pinnedDialogs.size();\n"
        "        LongSparseIntArray copy = new LongSparseIntArray(n);\n"
        "        StringBuilder sb = new StringBuilder();\n"
        "        for (int i = 0; i < n; i++) {\n"
        "            long did = pinnedDialogs.keyAt(i);\n"
        "            int pinIdx = pinnedDialogs.valueAt(i);\n"
        "            copy.put(did, pinIdx);\n"
        "            if (sb.length() > 0) sb.append(';');\n"
        "            sb.append(did).append(':').append(pinIdx);\n"
        "        }\n"
        "        colgramCachedFolderPins.put(filterId, copy);\n"
        "        mainPreferences.edit().putString(key, sb.toString()).apply();\n"
        "    }\n"
        "\n"
        "    public void colgramApplyFolderLocalPins(DialogFilter filter) {\n"
        "        if (filter == null || mainPreferences == null) {\n"
        "            return;\n"
        "        }\n"
        "        LongSparseIntArray cached = colgramGetFolderPins(filter.id);\n"
        "        int n = cached.size();\n"
        "        if (n == 0) {\n"
        "            return;\n"
        "        }\n"
        "        for (int i = 0; i < n; i++) {\n"
        "            long did = cached.keyAt(i);\n"
        "            int pinIdx = cached.valueAt(i);\n"
        "            if (filter.pinnedDialogs.indexOfKey(did) < 0) {\n"
        "                filter.pinnedDialogs.put(did, pinIdx);\n"
        "                if (!filter.alwaysShow.contains(did)) {\n"
        "                    filter.alwaysShow.add(did);\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "    }"
    )

    _folder_pins_cg30 = (
        "    public void colgramSetFolderPinned(int filterId, LongSparseIntArray pinnedDialogs) {\n"
        "        // Colgram S2: overflow-only folder pins\n"
        "        if (mainPreferences == null) {\n"
        "            return;\n"
        "        }\n"
        "        TLRPC.User meUser = getUserConfig().getCurrentUser();\n"
        "        boolean isBotUser = meUser != null && meUser.bot;\n"
        "        int serverCap = colgramGetServerFolderPinCap();\n"
        "        LongSparseIntArray overflowOnly = new LongSparseIntArray();\n"
        "        if (pinnedDialogs != null && pinnedDialogs.size() > 0) {\n"
        "            int total = pinnedDialogs.size();\n"
        "            ArrayList<Long> nonEnc = new ArrayList<>(total);\n"
        "            for (int i = 0; i < total; i++) {\n"
        "                long did = pinnedDialogs.keyAt(i);\n"
        "                int pinIdx = pinnedDialogs.valueAt(i);\n"
        "                if (isBotUser || DialogObject.isEncryptedDialog(did)) {\n"
        "                    overflowOnly.put(did, pinIdx);\n"
        "                } else {\n"
        "                    nonEnc.add(did);\n"
        "                }\n"
        "            }\n"
        "            if (nonEnc.size() > serverCap) {\n"
        "                java.util.Collections.sort(nonEnc, (o1, o2) -> Integer.compare(pinnedDialogs.get(o1), pinnedDialogs.get(o2)));\n"
        "                for (int i = serverCap; i < nonEnc.size(); i++) {\n"
        "                    long overDid = nonEnc.get(i);\n"
        "                    overflowOnly.put(overDid, pinnedDialogs.get(overDid));\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        LongSparseIntArray existing = colgramGetFolderPins(filterId);\n"
        "        if (colgramFolderPinsEqual(existing, overflowOnly)) {\n"
        "            return;\n"
        "        }\n"
        '        String key = "colgramFolderPins_" + filterId;\n'
        "        if (overflowOnly.size() == 0) {\n"
        "            colgramCachedFolderPins.put(filterId, COLGRAM_EMPTY_FOLDER_PINS);\n"
        "            mainPreferences.edit().remove(key).apply();\n"
        "            return;\n"
        "        }\n"
        "        int n = overflowOnly.size();\n"
        "        LongSparseIntArray copy = new LongSparseIntArray(n);\n"
        "        StringBuilder sb = new StringBuilder();\n"
        "        for (int i = 0; i < n; i++) {\n"
        "            long did = overflowOnly.keyAt(i);\n"
        "            int pinIdx = overflowOnly.valueAt(i);\n"
        "            copy.put(did, pinIdx);\n"
        "            if (sb.length() > 0) sb.append(';');\n"
        "            sb.append(did).append(':').append(pinIdx);\n"
        "        }\n"
        "        colgramCachedFolderPins.put(filterId, copy);\n"
        "        mainPreferences.edit().putString(key, sb.toString()).apply();\n"
        "    }\n"
        "\n"
        "    public void colgramApplyFolderLocalPins(DialogFilter filter) {\n"
        "        // Colgram S2: overflow-only apply folder pins\n"
        "        if (filter == null || mainPreferences == null) {\n"
        "            return;\n"
        "        }\n"
        "        LongSparseIntArray cached = colgramGetFolderPins(filter.id);\n"
        "        int n = cached.size();\n"
        "        if (n == 0) {\n"
        "            return;\n"
        "        }\n"
        "        TLRPC.User meUser = getUserConfig().getCurrentUser();\n"
        "        boolean isBotUser = meUser != null && meUser.bot;\n"
        "        int serverCap = colgramGetServerFolderPinCap();\n"
        "        int serverPinCount = 0;\n"
        "        int maxServerIdx = 0;\n"
        "        for (int i = 0, sz = filter.pinnedDialogs.size(); i < sz; i++) {\n"
        "            long spDid = filter.pinnedDialogs.keyAt(i);\n"
        "            int v = filter.pinnedDialogs.valueAt(i);\n"
        "            if (v > maxServerIdx) maxServerIdx = v;\n"
        "            if (!DialogObject.isEncryptedDialog(spDid)) {\n"
        "                serverPinCount++;\n"
        "            }\n"
        "        }\n"
        "        // COLGRAM_CG78_FOLDER_APPLY_NO_PRUNE = 1\n"
        "        boolean excludeArchived = (filter.flags & DIALOG_FILTER_FLAG_EXCLUDE_ARCHIVED) != 0;\n"
        "        LongSparseIntArray remaining = null;\n"
        "        boolean pruned = false;\n"
        "        for (int i = 0; i < n; i++) {\n"
        "            long did = cached.keyAt(i);\n"
        "            int savedIdx = cached.valueAt(i);\n"
        "            if (filter.pinnedDialogs.indexOfKey(did) >= 0) {\n"
        "                pruned = true;\n"
        "                continue;\n"
        "            }\n"
        "            TLRPC.Dialog d = dialogs_dict.get(did);\n"
        "            if (excludeArchived && d != null && d.folder_id == 1) {\n"
        "                pruned = true;\n"
        "                continue;\n"
        "            }\n"
        "            if (filter.neverShow != null && filter.neverShow.contains(did)) {\n"
        "                pruned = true;\n"
        "                continue;\n"
        "            }\n"
        "            if (remaining == null) remaining = new LongSparseIntArray();\n"
        "            remaining.put(did, savedIdx);\n"
        "            filter.pinnedDialogs.put(did, ++maxServerIdx);\n"
        "            if (!filter.alwaysShow.contains(did) && (!excludeArchived || d == null || d.folder_id != 1)) {\n"
        "                filter.alwaysShow.add(did);\n"
        "            }\n"
        "        }\n"
        "        if (pruned) {\n"
        '            String key = "colgramFolderPins_" + filter.id;\n'
        "            if (remaining == null || remaining.size() == 0) {\n"
        "                colgramCachedFolderPins.put(filter.id, COLGRAM_EMPTY_FOLDER_PINS);\n"
        "                mainPreferences.edit().remove(key).apply();\n"
        "            } else {\n"
        "                int rCount = remaining.size();\n"
        "                LongSparseIntArray copy = new LongSparseIntArray(rCount);\n"
        "                StringBuilder sb = new StringBuilder();\n"
        "                for (int i = 0; i < rCount; i++) {\n"
        "                    long rDid = remaining.keyAt(i);\n"
        "                    int rIdx = remaining.valueAt(i);\n"
        "                    copy.put(rDid, rIdx);\n"
        "                    if (sb.length() > 0) sb.append(';');\n"
        "                    sb.append(rDid).append(':').append(rIdx);\n"
        "                }\n"
        "                colgramCachedFolderPins.put(filter.id, copy);\n"
        "                mainPreferences.edit().putString(key, sb.toString()).apply();\n"
        "            }\n"
        "        }\n"
        "    }"
    )

    _upgrade_or_patch(
        mc_path,
        [_folder_pins_cg24_shape],
        _folder_pins_perf_shape,
        _folder_pins_cg30,
        "MessagesController custom folder pins cap (100/200) & exclude-archived guard (CG78)",
        patch_file_eol=patch_file_eol,
        marker="boolean excludeArchived = (filter.flags & DIALOG_FILTER_FLAG_EXCLUDE_ARCHIVED) != 0;",
    )
    _eol_replace(
        mc_path,
        (
            "        boolean excludeArchived = (filter.flags & DIALOG_FILTER_FLAG_EXCLUDE_ARCHIVED) != 0;\n"
            "        boolean pruneNonSecret = !isBotUser && serverPinCount < serverCap;\n"
            "        LongSparseIntArray remaining = null;\n"
            "        boolean pruned = false;\n"
            "        for (int i = 0; i < n; i++) {\n"
            "            long did = cached.keyAt(i);\n"
            "            int savedIdx = cached.valueAt(i);\n"
            "            boolean isSecret = DialogObject.isEncryptedDialog(did);\n"
            "            if (filter.pinnedDialogs.indexOfKey(did) >= 0) {\n"
            "                pruned = true;\n"
            "                continue;\n"
            "            }\n"
            "            if (pruneNonSecret && !isSecret) {\n"
            "                pruned = true;\n"
            "                continue;\n"
            "            }"
        ),
        (
            "        // COLGRAM_CG78_FOLDER_APPLY_NO_PRUNE = 1\n"
            "        boolean excludeArchived = (filter.flags & DIALOG_FILTER_FLAG_EXCLUDE_ARCHIVED) != 0;\n"
            "        LongSparseIntArray remaining = null;\n"
            "        boolean pruned = false;\n"
            "        for (int i = 0; i < n; i++) {\n"
            "            long did = cached.keyAt(i);\n"
            "            int savedIdx = cached.valueAt(i);\n"
            "            if (filter.pinnedDialogs.indexOfKey(did) >= 0) {\n"
            "                pruned = true;\n"
            "                continue;\n"
            "            }"
        ),
        "MessagesController.colgramApplyFolderLocalPins remove cold-start pruneNonSecret wipe (CG78)",
        patch_file_eol=patch_file_eol,
        marker="COLGRAM_CG78_FOLDER_APPLY_NO_PRUNE = 1",
    )

    # 13. Fix pinDialog(): folder-scoped local pin for bots/secret chats, clear on unpin,
    #     and strictly PINNED_DIALOGS_TOO_MUCH in RPC callback (never on network/timeout error).
    #     Preserves both CG24 S2 markers for perf #7 & cg24 Pass-2 convergence.
    _upgrade_or_patch(
        mc_path,
        [
            (
                "        dialog.pinned = pin;\n"
                "        TLRPC.User colgramPinMe = getUserConfig().getCurrentUser();\n"
                "        boolean colgramPinLocalOnly = (colgramPinMe != null && colgramPinMe.bot) || DialogObject.isEncryptedDialog(dialogId);\n"
                "        if (!pin) {\n"
                "            colgramClearLocalPin(dialogId);\n"
                "        } else if (taskId != -1 && colgramPinLocalOnly) {\n"
                "            colgramSetLocalPin(folderId, dialogId, true);\n"
                "        }"
            ),
            (
                "        dialog.pinned = pin;\n"
                "        TLRPC.User colgramPinMe = getUserConfig().getCurrentUser();\n"
                "        boolean colgramPinLocalOnly = (colgramPinMe != null && colgramPinMe.bot) || DialogObject.isEncryptedDialog(dialogId);\n"
                "        if (!pin || (taskId != -1 && colgramPinLocalOnly)) {\n"
                "            colgramSetLocalPin(dialogId, pin);\n"
                "        }"
            ),
        ],
        (
            "        dialog.pinned = pin;\n"
            "        colgramSetLocalPin(dialogId, pin);"
        ),
        (
            "        dialog.pinned = pin;\n"
            "        TLRPC.User colgramPinMe = getUserConfig().getCurrentUser();\n"
            "        boolean colgramPinLocalOnly = (colgramPinMe != null && colgramPinMe.bot) || DialogObject.isEncryptedDialog(dialogId);\n"
            "        if (!pin) {\n"
            "            colgramClearLocalPin(dialogId);\n"
            "        } else if (colgramPinLocalOnly) {\n"
            "            colgramSetLocalPin(folderId, dialogId, true);\n"
            "        }"
        ),
        "MessagesController.pinDialog folder-scoped bot/secret local pin & clear on unpin (CG78)",
        patch_file_eol=patch_file_eol,
        marker="} else if (colgramPinLocalOnly) {\n            colgramSetLocalPin(folderId, dialogId, true);",
    )

    _upgrade_or_patch(
        mc_path,
        [
            (
                "                getConnectionsManager().sendRequest(req, (response, error) -> {\n"
                "                    // Colgram S2: clear local pin on server success; keep local pin only on overflow/RPC error\n"
                "                    if (error != null && pin) {\n"
                "                        AndroidUtilities.runOnUIThread(() -> colgramSetLocalPin(dialogId, true));\n"
                "                    } else if (error == null) {\n"
                "                        AndroidUtilities.runOnUIThread(() -> colgramSetLocalPin(dialogId, false));\n"
                "                    }\n"
                "                    if (newTaskId != 0) {\n"
                "                        getMessagesStorage().removePendingTask(newTaskId);\n"
                "                    }\n"
                "                });\n"
                "            }\n"
                "        }\n"
                "        if (!pin) {\n"
                "            colgramSetLocalPin(dialogId, false);\n"
                "        }"
            ),
            (
                "                getConnectionsManager().sendRequest(req, (response, error) -> {\n"
                "                    if ((error != null && pin) || (error == null && !pin)) {\n"
                "                        AndroidUtilities.runOnUIThread(() -> colgramSetLocalPin(dialogId, pin)); // Colgram: keep pin locally past server limit or on RPC error\n"
                "                    }\n"
                "                    if (newTaskId != 0) {\n"
                "                        getMessagesStorage().removePendingTask(newTaskId);\n"
                "                    }\n"
                "                });\n"
                "            }\n"
                "        }\n"
                "        if (!pin) {\n"
                "            colgramSetLocalPin(dialogId, false);\n"
                "        }"
            ),
        ],
        (
            "                getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "                    if (error != null && pin) {\n"
            "                        colgramSetLocalPin(dialogId, true); // Colgram: keep pin locally past server limit or on RPC error\n"
            "                    } else if (error == null && !pin) {\n"
            "                        colgramSetLocalPin(dialogId, false);\n"
            "                    }\n"
            "                    if (newTaskId != 0) {\n"
            "                        getMessagesStorage().removePendingTask(newTaskId);\n"
            "                    }\n"
            "                });\n"
            "            }\n"
            "        }\n"
            "        if (!pin) {\n"
            "            colgramSetLocalPin(dialogId, false);\n"
            "        }"
        ),
        (
            "                final int pinFolderId = folderId;\n"
            "                getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "                    // Colgram S2: clear local pin on server success; keep local pin strictly on PINNED_DIALOGS_TOO_MUCH\n"
            '                    if (error != null && pin && "PINNED_DIALOGS_TOO_MUCH".equals(error.text)) {\n'
            "                        AndroidUtilities.runOnUIThread(() -> {\n"
            "                            TLRPC.Dialog cur = dialogs_dict.get(dialogId);\n"
            "                            if (cur != null && cur.pinned && cur.folder_id == pinFolderId) {\n"
            "                                colgramSetLocalPin(pinFolderId, dialogId, true);\n"
            "                            }\n"
            "                        });\n"
            "                    } else if (error == null) {\n"
            "                        AndroidUtilities.runOnUIThread(() -> colgramClearLocalPin(dialogId));\n"
            "                    }\n"
            "                    if (newTaskId != 0) {\n"
            "                        getMessagesStorage().removePendingTask(newTaskId);\n"
            "                    }\n"
            "                });\n"
            "            }\n"
            "        }\n"
            "        if (!pin) {\n"
            "            colgramClearLocalPin(dialogId);\n"
            "        }"
        ),
        "MessagesController.pinDialog restrict local pin creation strictly to PINNED_DIALOGS_TOO_MUCH (CG30)",
        patch_file_eol=patch_file_eol,
        marker='if (error != null && pin && "PINNED_DIALOGS_TOO_MUCH".equals(error.text))',
    )

    # 14. Fix loadPinnedDialogs(folderId): prune non-secret local pins when serverPinnedCount < serverPinCap,
    #     skip unknown dialogs, and scope pinnedNum shifts to folderId.
    #     Preserves `// Colgram S2: prune server-owned pins from colgramLocalPins` for cg24 Pass-2 convergence.
    _load_pinned_cg24_shape = (
        "                    // Colgram S2: prune server-owned pins from colgramLocalPins and place true overflow pins strictly below server pins\n"
        "                    java.util.ArrayList<TLRPC.Dialog> overflowPinned = new java.util.ArrayList<>();\n"
        "                    for (Long localPinId : colgramLocalPinIds()) {\n"
        "                        if (pinnedDialogs.contains(localPinId)) {\n"
        "                            colgramSetLocalPin(localPinId, false);\n"
        "                            continue;\n"
        "                        }\n"
        "                        TLRPC.Dialog ld = dialogs_dict.get(localPinId);\n"
        "                        if (ld != null && ld.folder_id == folderId && !(ld instanceof TLRPC.TL_dialogFolder)) {\n"
        "                            overflowPinned.add(ld);\n"
        "                        }\n"
        "                    }\n"
        "                    if (!overflowPinned.isEmpty()) {\n"
        "                        int kOver = overflowPinned.size();\n"
        "                        for (int sIdx = 0; sIdx < pinnedDialogs.size(); sIdx++) {\n"
        "                            TLRPC.Dialog sd = dialogs_dict.get(pinnedDialogs.get(sIdx));\n"
        "                            if (sd != null && sd.pinned) {\n"
        "                                sd.pinnedNum += kOver;\n"
        "                                localDids.add(sd.id);\n"
        "                                localNums.add(sd.pinnedNum);\n"
        "                            }\n"
        "                        }\n"
        "                        for (int oIdx = 0; oIdx < kOver; oIdx++) {\n"
        "                            TLRPC.Dialog ld = overflowPinned.get(oIdx);\n"
        "                            pinnedDialogs.add(ld.id);\n"
        "                            ld.pinned = true;\n"
        "                            ld.pinnedNum = kOver - oIdx;\n"
        "                            localDids.add(ld.id);\n"
        "                            localNums.add(ld.pinnedNum);\n"
        "                            changed = true;\n"
        "                        }\n"
        "                    }"
    )

    _load_pinned_raw010_shape = (
        "                    // Colgram: preserve unlimited local pins across server syncs so SQLite doesn't wipe them\n"
        "                    int localNumCursor = maxPinnedNum + newPinnedDialogs.size();\n"
        "                    for (Long localPinId : colgramLocalPinIds()) {\n"
        "                        TLRPC.Dialog ld = dialogs_dict.get(localPinId);\n"
        "                        if (ld != null && ld.folder_id == folderId && !(ld instanceof TLRPC.TL_dialogFolder)) {\n"
        "                            if (!pinnedDialogs.contains(localPinId)) {\n"
        "                                pinnedDialogs.add(localPinId);\n"
        "                                ld.pinned = true;\n"
        "                                ld.pinnedNum = ++localNumCursor;\n"
        "                                localDids.add(localPinId);\n"
        "                                localNums.add(ld.pinnedNum);\n"
        "                                changed = true;\n"
        "                            }\n"
        "                        }\n"
        "                    }"
    )

    _load_pinned_cg30_prev = (
        "                    // Colgram S2: prune server-owned pins from colgramLocalPins and place true overflow pins strictly below server pins\n"
        "                    TLRPC.User colgramPinUser = getUserConfig().getCurrentUser();\n"
        "                    boolean colgramIsBotUser = colgramPinUser != null && colgramPinUser.bot;\n"
        "                    int colgramCap = colgramServerPinCap(folderId);\n"
        "                    int colgramServerPinnedCount = 0;\n"
        "                    for (int sIdx = 0; sIdx < pinnedDialogs.size(); sIdx++) {\n"
        "                        long spId = pinnedDialogs.get(sIdx);\n"
        "                        if (!DialogObject.isEncryptedDialog(spId)) {\n"
        "                            TLRPC.Dialog spd = dialogs_dict.get(spId);\n"
        "                            if (spd == null || !(spd instanceof TLRPC.TL_dialogFolder)) {\n"
        "                                colgramServerPinnedCount++;\n"
        "                            }\n"
        "                        }\n"
        "                    }\n"
        "                    java.util.ArrayList<TLRPC.Dialog> overflowPinned = new java.util.ArrayList<>();\n"
        "                    java.util.LinkedHashSet<Long> folderLocalPins = new java.util.LinkedHashSet<>(colgramLocalPinIds(folderId));\n"
        "                    if (!colgramIsBotUser && colgramServerPinnedCount < colgramCap) {\n"
        "                        for (Long localPinId : folderLocalPins) {\n"
        "                            if (localPinId == null) continue;\n"
        "                            if (!DialogObject.isEncryptedDialog(localPinId)) {\n"
        "                                colgramClearLocalPin(localPinId);\n"
        "                            } else if (!pinnedDialogs.contains(localPinId) && !colgramIsDialogUnknown(localPinId)) {\n"
        "                                TLRPC.Dialog ld = dialogs_dict.get(localPinId);\n"
        "                                if (ld != null && ld.folder_id == folderId && !(ld instanceof TLRPC.TL_dialogFolder)) {\n"
        "                                    overflowPinned.add(ld);\n"
        "                                }\n"
        "                            }\n"
        "                        }\n"
        "                    } else {\n"
        "                        for (Long localPinId : folderLocalPins) {\n"
        "                            if (localPinId == null) continue;\n"
        "                            if (pinnedDialogs.contains(localPinId)) {\n"
        "                                colgramClearLocalPin(localPinId);\n"
        "                                continue;\n"
        "                            }\n"
        "                            if (colgramIsDialogUnknown(localPinId)) {\n"
        "                                continue;\n"
        "                            }\n"
        "                            TLRPC.Dialog ld = dialogs_dict.get(localPinId);\n"
        "                            if (ld != null && ld.folder_id == folderId && !(ld instanceof TLRPC.TL_dialogFolder)) {\n"
        "                                overflowPinned.add(ld);\n"
        "                            }\n"
        "                        }\n"
        "                    }\n"
        "                    if (!overflowPinned.isEmpty()) {\n"
        "                        int kOver = overflowPinned.size();\n"
        "                        for (int sIdx = 0; sIdx < pinnedDialogs.size(); sIdx++) {\n"
        "                            TLRPC.Dialog sd = dialogs_dict.get(pinnedDialogs.get(sIdx));\n"
        "                            if (sd != null && sd.pinned && sd.folder_id == folderId) {\n"
        "                                sd.pinnedNum += kOver;\n"
        "                                localDids.add(sd.id);\n"
        "                                localNums.add(sd.pinnedNum);\n"
        "                            }\n"
        "                        }\n"
        "                        for (int oIdx = 0; oIdx < kOver; oIdx++) {\n"
        "                            TLRPC.Dialog ld = overflowPinned.get(oIdx);\n"
        "                            pinnedDialogs.add(ld.id);\n"
        "                            ld.pinned = true;\n"
        "                            ld.pinnedNum = kOver - oIdx;\n"
        "                            localDids.add(ld.id);\n"
        "                            localNums.add(ld.pinnedNum);\n"
        "                            changed = true;\n"
        "                        }\n"
        "                    }"
    )

    _load_pinned_cg78 = (
        "                    // Colgram S2: prune server-owned pins from colgramLocalPins and place true overflow pins strictly below server pins\n"
        "                    // COLGRAM_CG78_LOAD_PINNED_NO_WIPE = 1\n"
        "                    java.util.ArrayList<TLRPC.Dialog> overflowPinned = new java.util.ArrayList<>();\n"
        "                    java.util.ArrayList<Long> colgramKeepPinnedIds = new java.util.ArrayList<>(pinnedDialogs);\n"
        "                    java.util.LinkedHashSet<Long> folderLocalPins = new java.util.LinkedHashSet<>(colgramLocalPinIds(folderId));\n"
        "                    for (Long localPinId : folderLocalPins) {\n"
        "                        if (localPinId == null) continue;\n"
        "                        if (pinnedDialogs.contains(localPinId)) {\n"
        "                            colgramClearLocalPin(localPinId);\n"
        "                            continue;\n"
        "                        }\n"
        "                        if (!colgramKeepPinnedIds.contains(localPinId)) {\n"
        "                            colgramKeepPinnedIds.add(localPinId);\n"
        "                        }\n"
        "                        if (colgramIsDialogUnknown(localPinId)) {\n"
        "                            continue;\n"
        "                        }\n"
        "                        TLRPC.Dialog ld = dialogs_dict.get(localPinId);\n"
        "                        if (ld != null && ld.folder_id == folderId && !(ld instanceof TLRPC.TL_dialogFolder)) {\n"
        "                            overflowPinned.add(ld);\n"
        "                        }\n"
        "                    }\n"
        "                    if (!overflowPinned.isEmpty()) {\n"
        "                        int kOver = overflowPinned.size();\n"
        "                        for (int sIdx = 0; sIdx < pinnedDialogs.size(); sIdx++) {\n"
        "                            TLRPC.Dialog sd = dialogs_dict.get(pinnedDialogs.get(sIdx));\n"
        "                            if (sd != null && sd.pinned && sd.folder_id == folderId) {\n"
        "                                sd.pinnedNum += kOver;\n"
        "                                localDids.add(sd.id);\n"
        "                                localNums.add(sd.pinnedNum);\n"
        "                            }\n"
        "                        }\n"
        "                        for (int oIdx = 0; oIdx < kOver; oIdx++) {\n"
        "                            TLRPC.Dialog ld = overflowPinned.get(oIdx);\n"
        "                            pinnedDialogs.add(ld.id);\n"
        "                            ld.pinned = true;\n"
        "                            ld.pinnedNum = kOver - oIdx;\n"
        "                            localDids.add(ld.id);\n"
        "                            localNums.add(ld.pinnedNum);\n"
        "                            changed = true;\n"
        "                        }\n"
        "                    }"
    )

    _upgrade_or_patch(
        mc_path,
        [_load_pinned_cg30_prev, _load_pinned_cg24_shape],
        _load_pinned_raw010_shape,
        _load_pinned_cg78,
        "MessagesController.loadPinnedDialogs stop mass-wipe & protect unloaded local pins (CG78)",
        patch_file_eol=patch_file_eol,
        marker="COLGRAM_CG78_LOAD_PINNED_NO_WIPE = 1",
    )
    _eol_replace(
        mc_path,
        "                    getMessagesStorage().unpinAllDialogsExceptNew(pinnedDialogs, folderId);",
        "                    getMessagesStorage().unpinAllDialogsExceptNew(colgramKeepPinnedIds, folderId);",
        "MessagesController.loadPinnedDialogs pass colgramKeepPinnedIds to unpinAllDialogsExceptNew (CG78)",
        patch_file_eol=patch_file_eol,
        marker="unpinAllDialogsExceptNew(colgramKeepPinnedIds, folderId);",
    )

    # 15. Clear local pins in applyFoldersUpdates() whenever server moves a dialog between folders
    _eol_replace(
        mc_path,
        (
            "                TLRPC.Dialog dialog = dialogs_dict.get(dialogId);\n"
            "                if (dialog == null) {\n"
            "                    continue;\n"
            "                }\n"
            "                if (dialog.folder_id != folderPeer.folder_id) {\n"
            "                    dialog.pinned = false;\n"
            "                    dialog.pinnedNum = 0;\n"
            "                    dialog.folder_id = folderPeer.folder_id;\n"
            "                    hasArchivedChats = true;\n"
            "                    checkArchiveFolder();\n"
            "                }"
        ),
        (
            "                TLRPC.Dialog dialog = dialogs_dict.get(dialogId);\n"
            "                if (dialog == null) {\n"
            "                    colgramClearLocalPin(dialogId);\n"
            "                    continue;\n"
            "                }\n"
            "                if (dialog.folder_id != folderPeer.folder_id) {\n"
            "                    colgramClearLocalPin(dialogId);\n"
            "                    dialog.pinned = false;\n"
            "                    dialog.pinnedNum = 0;\n"
            "                    dialog.folder_id = folderPeer.folder_id;\n"
            "                    hasArchivedChats = true;\n"
            "                    checkArchiveFolder();\n"
            "                }"
        ),
        "MessagesController.applyFoldersUpdates clear local pin on folder change (CG30)",
        patch_file_eol=patch_file_eol,
        marker="if (dialog.folder_id != folderPeer.folder_id) {\n                    colgramClearLocalPin(dialogId);",
    )


def _patch_dialogs_activity(repo_path: str, patch_file_eol=None) -> None:
    da_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "DialogsActivity.java"
    )
    if not os.path.isfile(da_path):
        return

    # Fix missing `else` so pinning inside a Custom Folder tab never triggers main-list reorderPinnedDialogs(0, force=true)
    _eol_replace(
        da_path,
        (
            "                    if (filter != null) {\n"
            "                        FilterCreateActivity.saveFilterToServer(filter, filter.flags, filter.name, filter.entities, filter.title_noanimate, filter.color, filter.alwaysShow, filter.neverShow, filter.pinnedDialogs, false, false, true, true, false, DialogsActivity.this, null);\n"
            "                    }\n"
            "                    getMessagesController().reorderPinnedDialogs(folderId, null, 0);\n"
            "                    updateCounters(true);"
        ),
        (
            "                    if (filter != null) {\n"
            "                        FilterCreateActivity.saveFilterToServer(filter, filter.flags, filter.name, filter.entities, filter.title_noanimate, filter.color, filter.alwaysShow, filter.neverShow, filter.pinnedDialogs, false, false, true, true, false, DialogsActivity.this, null);\n"
            "                    } else {\n"
            "                        getMessagesController().reorderPinnedDialogs(folderId, null, 0);\n"
            "                    }\n"
            "                    updateCounters(true);"
        ),
        "DialogsActivity preview pin add missing else before reorderPinnedDialogs (CG30)",
        patch_file_eol=patch_file_eol,
        marker=(
            "FilterCreateActivity.saveFilterToServer(filter, filter.flags, filter.name, filter.entities, filter.title_noanimate, filter.color, filter.alwaysShow, filter.neverShow, filter.pinnedDialogs, false, false, true, true, false, DialogsActivity.this, null);\n"
            "                    } else {\n"
            "                        getMessagesController().reorderPinnedDialogs(folderId, null, 0);\n"
            "                    }\n"
            "                    updateCounters(true);"
        ),
    )


    # CG78: Fix inverted preview-menu pin guard inside Custom Folders
    _eol_replace(
        da_path,
        "                    if (filter != null && isDialogPinned(dialog)) {",
        "                    if (filter != null && !isDialogPinned(dialog)) {",
        "DialogsActivity preview pin fix inverted !isDialogPinned guard (CG78)",
        patch_file_eol=patch_file_eol,
        marker="if (filter != null && !isDialogPinned(dialog)) {",
    )


def _patch_filter_create_activity(repo_path: str, patch_file_eol=None) -> None:
    fc_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "FilterCreateActivity.java"
    )
    if not os.path.isfile(fc_path):
        return

    # Use real folder pinned limit (dialogFiltersChatsLimitDefault/Premium = 100/200, NOT 5/10!)
    _upgrade_or_patch(
        fc_path,
        [
            (
                "            int rawFolderPinLimit = fragment.getUserConfig().isPremium()\n"
                "                    ? messagesController.config.dialogFiltersPinnedLimitPremium.get()\n"
                "                    : messagesController.config.dialogFiltersPinnedLimitDefault.get();\n"
                "            int serverPinCap = (rawFolderPinLimit > 0 && rawFolderPinLimit < 1000)\n"
                "                    ? rawFolderPinLimit\n"
                "                    : messagesController.colgramGetServerFolderPinCap();\n"
                "            if (pinArray.size() > serverPinCap) {\n"
                "                pinArray = new ArrayList<>(pinArray.subList(0, serverPinCap));\n"
                "            }"
            ),
            (
                "            int rawFolderPinLimit = fragment.getUserConfig().isPremium()\n"
                "                    ? messagesController.dialogFiltersPinnedLimitPremium\n"
                "                    : messagesController.dialogFiltersPinnedLimitDefault;\n"
            ),
        ],
        (
            "            int serverPinCap = fragment.getUserConfig().isPremium() ? 10 : 5;\n"
            "            if (pinArray.size() > serverPinCap) {\n"
            "                pinArray = new ArrayList<>(pinArray.subList(0, serverPinCap));\n"
            "            }"
        ),
        (
            "            int rawFolderPinLimit = fragment.getUserConfig().isPremium()\n"
            "                    ? messagesController.config.dialogFiltersChatsLimitPremium.get()\n"
            "                    : messagesController.config.dialogFiltersChatsLimitDefault.get();\n"
            "            int serverPinCap = (rawFolderPinLimit >= 50 && rawFolderPinLimit < 1000)\n"
            "                    ? rawFolderPinLimit\n"
            "                    : messagesController.colgramGetServerFolderPinCap();\n"
            "            if (pinArray.size() > serverPinCap) {\n"
            "                pinArray = new ArrayList<>(pinArray.subList(0, serverPinCap));\n"
            "            }"
        ),
        "FilterCreateActivity.saveFilterToServer use real folder pin limit 100/200 (dialogFiltersChatsLimit*) (CG78)",
        patch_file_eol=patch_file_eol,
        marker="messagesController.config.dialogFiltersChatsLimitPremium.get()",
    )


def _patch_dialogs_adapter(repo_path: str, patch_file_eol=None) -> None:
    da_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Adapters", "DialogsAdapter.java"
    )
    if not os.path.isfile(da_path):
        return

    # Fix moveDialogs() for Custom Folders (dialogsType == 7 || 8):
    # - Check filter.pinnedDialogs.indexOfKey(d.id) >= 0 (NOT main d.pinned!)
    # - Normalize filter.pinnedDialogs indices ascending (0, 1, 2, ...) matching dialogDateComparator
    # NOTE: When wiring into scripts/apply-patches.py, add
    #   "DialogsAdapter.java perf #6": "// Colgram CG30: filter pinned moveDialogs",
    # to _SUPERSEDED_PERF_MARKERS so Pass 2 skips DialogsAdapter.java perf #6 cleanly.
    _move_perf6_shape = (
        "        if (fromDialog == null || toDialog == null || !fromDialog.pinned || !toDialog.pinned\n"
        "                || fromDialog instanceof TLRPC.TL_dialogFolder || toDialog instanceof TLRPC.TL_dialogFolder) {\n"
        "            return;\n"
        "        }\n"
        "        Collections.swap(dialogs, fromIndex, toIndex);\n"
        "        if (dialogsType == 7 || dialogsType == 8) {\n"
        "            MessagesController.DialogFilter filter = MessagesController.getInstance(currentAccount).selectedDialogFilter[dialogsType == 8 ? 1 : 0];\n"
        "            if (filter == null || filter.pinnedDialogs == null) {\n"
        "                return;\n"
        "            }\n"
        "            int fromVal = filter.pinnedDialogs.get(fromDialog.id, Integer.MIN_VALUE);\n"
        "            int toVal = filter.pinnedDialogs.get(toDialog.id, Integer.MIN_VALUE);\n"
        "            if (fromVal != toVal && fromVal != Integer.MIN_VALUE && toVal != Integer.MIN_VALUE) {\n"
        "                filter.pinnedDialogs.put(fromDialog.id, toVal);\n"
        "                filter.pinnedDialogs.put(toDialog.id, fromVal);\n"
        "            } else {\n"
        "                // Only normalize the leading pinned prefix instead of scanning all 1000+ unpinned chats.\n"
        "                int pCount = 0;\n"
        "                for (int i = 0, N = dialogs.size(); i < N; i++) {\n"
        "                    TLRPC.Dialog d = dialogs.get(i);\n"
        "                    if (d instanceof TLRPC.TL_dialogFolder) continue;\n"
        "                    if (d == null || !d.pinned) break;\n"
        "                    pCount++;\n"
        "                }\n"
        "                int nextIdx = pCount;\n"
        "                for (int i = 0, N = dialogs.size(); i < N && nextIdx > 0; i++) {\n"
        "                    TLRPC.Dialog d = dialogs.get(i);\n"
        "                    if (d instanceof TLRPC.TL_dialogFolder) continue;\n"
        "                    if (d == null || !d.pinned) break;\n"
        "                    filter.pinnedDialogs.put(d.id, nextIdx--);\n"
        "                }\n"
        "            }\n"
        "        } else {\n"
        "            if (fromDialog.pinnedNum != toDialog.pinnedNum && fromDialog.pinnedNum > 0 && toDialog.pinnedNum > 0) {\n"
        "                int tmp = fromDialog.pinnedNum;\n"
        "                fromDialog.pinnedNum = toDialog.pinnedNum;\n"
        "                toDialog.pinnedNum = tmp;\n"
        "            } else {\n"
        "                // Only normalize the leading pinned prefix instead of scanning all 1000+ unpinned chats.\n"
        "                int pinnedTotal = 0;\n"
        "                for (int i = 0, N = dialogs.size(); i < N; i++) {\n"
        "                    TLRPC.Dialog d = dialogs.get(i);\n"
        "                    if (d instanceof TLRPC.TL_dialogFolder) continue;\n"
        "                    if (d == null || !d.pinned) break;\n"
        "                    pinnedTotal++;\n"
        "                }\n"
        "                int nextNum = pinnedTotal;\n"
        "                for (int i = 0, N = dialogs.size(); i < N && nextNum > 0; i++) {\n"
        "                    TLRPC.Dialog d = dialogs.get(i);\n"
        "                    if (d instanceof TLRPC.TL_dialogFolder) continue;\n"
        "                    if (d == null || !d.pinned) break;\n"
        "                    d.pinnedNum = nextNum--;\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        if (fromPosition >= 0 && toPosition >= 0 && fromPosition < itemInternals.size() && toPosition < itemInternals.size()\n"
        "                && itemInternals.get(fromPosition).dialog == fromDialog && itemInternals.get(toPosition).dialog == toDialog) {\n"
        "            Collections.swap(itemInternals, fromPosition, toPosition);\n"
        "            notifyItemMoved(fromPosition, toPosition);\n"
        "        } else {\n"
        "            updateList(null);\n"
        "        }"
    )

    _move_raw010_shape = (
        "        if (fromDialog == null || toDialog == null || !fromDialog.pinned || !toDialog.pinned\n"
        "                || fromDialog instanceof TLRPC.TL_dialogFolder || toDialog instanceof TLRPC.TL_dialogFolder) {\n"
        "            return;\n"
        "        }\n"
        "        if (dialogsType == 7 || dialogsType == 8) {\n"
        "            MessagesController.DialogFilter filter = MessagesController.getInstance(currentAccount).selectedDialogFilter[dialogsType == 8 ? 1 : 0];\n"
        "            if (filter == null || filter.pinnedDialogs == null) {\n"
        "                return;\n"
        "            }\n"
        "            Collections.swap(dialogs, fromIndex, toIndex);\n"
        "            // Normalize monotonic descending pinnedDialogs indices so tied/zero entries reorder reliably\n"
        "            int pCount = 0;\n"
        "            for (int i = 0; i < dialogs.size(); i++) {\n"
        "                TLRPC.Dialog d = dialogs.get(i);\n"
        "                if (d != null && d.pinned && !(d instanceof TLRPC.TL_dialogFolder)) pCount++;\n"
        "            }\n"
        "            int nextIdx = pCount;\n"
        "            for (int i = 0; i < dialogs.size(); i++) {\n"
        "                TLRPC.Dialog d = dialogs.get(i);\n"
        "                if (d != null && d.pinned && !(d instanceof TLRPC.TL_dialogFolder)) {\n"
        "                    filter.pinnedDialogs.put(d.id, nextIdx--);\n"
        "                }\n"
        "            }\n"
        "        } else {\n"
        "            Collections.swap(dialogs, fromIndex, toIndex);\n"
        "            // Normalize strictly monotonic descending pinnedNum values so ties never snap order back on sort.\n"
        "            int pinnedTotal = 0;\n"
        "            for (int i = 0; i < dialogs.size(); i++) {\n"
        "                TLRPC.Dialog d = dialogs.get(i);\n"
        "                if (d != null && d.pinned && !(d instanceof TLRPC.TL_dialogFolder)) {\n"
        "                    pinnedTotal++;\n"
        "                }\n"
        "            }\n"
        "            int nextNum = pinnedTotal;\n"
        "            for (int i = 0; i < dialogs.size(); i++) {\n"
        "                TLRPC.Dialog d = dialogs.get(i);\n"
        "                if (d != null && d.pinned && !(d instanceof TLRPC.TL_dialogFolder)) {\n"
        "                    d.pinnedNum = nextNum--;\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        updateList(null);"
    )

    _move_cg30 = (
        "        if (fromDialog == null || toDialog == null\n"
        "                || fromDialog instanceof TLRPC.TL_dialogFolder || toDialog instanceof TLRPC.TL_dialogFolder) {\n"
        "            return;\n"
        "        }\n"
        "        // Colgram CG30: filter pinned moveDialogs\n"
        "        if (dialogsType == 7 || dialogsType == 8) {\n"
        "            MessagesController.DialogFilter filter = MessagesController.getInstance(currentAccount).selectedDialogFilter[dialogsType == 8 ? 1 : 0];\n"
        "            if (filter == null || filter.pinnedDialogs == null\n"
        "                    || filter.pinnedDialogs.indexOfKey(fromDialog.id) < 0\n"
        "                    || filter.pinnedDialogs.indexOfKey(toDialog.id) < 0) {\n"
        "                return;\n"
        "            }\n"
        "            Collections.swap(dialogs, fromIndex, toIndex);\n"
        "            int fromVal = filter.pinnedDialogs.get(fromDialog.id, Integer.MIN_VALUE);\n"
        "            int toVal = filter.pinnedDialogs.get(toDialog.id, Integer.MIN_VALUE);\n"
        "            if (fromVal != toVal && fromVal != Integer.MIN_VALUE && toVal != Integer.MIN_VALUE) {\n"
        "                filter.pinnedDialogs.put(fromDialog.id, toVal);\n"
        "                filter.pinnedDialogs.put(toDialog.id, fromVal);\n"
        "            } else {\n"
        "                // Normalize leading filter-pinned prefix ascending (0, 1, 2, ...) matching dialogDateComparator.\n"
        "                int nextIdx = 0;\n"
        "                for (int i = 0, N = dialogs.size(); i < N; i++) {\n"
        "                    TLRPC.Dialog d = dialogs.get(i);\n"
        "                    if (d instanceof TLRPC.TL_dialogFolder) continue;\n"
        "                    if (d == null || filter.pinnedDialogs.indexOfKey(d.id) < 0) break;\n"
        "                    filter.pinnedDialogs.put(d.id, nextIdx++);\n"
        "                }\n"
        "            }\n"
        "        } else {\n"
        "            if (!fromDialog.pinned || !toDialog.pinned) {\n"
        "                return;\n"
        "            }\n"
        "            Collections.swap(dialogs, fromIndex, toIndex);\n"
        "            if (fromDialog.pinnedNum != toDialog.pinnedNum && fromDialog.pinnedNum > 0 && toDialog.pinnedNum > 0) {\n"
        "                int tmp = fromDialog.pinnedNum;\n"
        "                fromDialog.pinnedNum = toDialog.pinnedNum;\n"
        "                toDialog.pinnedNum = tmp;\n"
        "            } else {\n"
        "                // Only normalize the leading pinned prefix instead of scanning all 1000+ unpinned chats.\n"
        "                int pinnedTotal = 0;\n"
        "                for (int i = 0, N = dialogs.size(); i < N; i++) {\n"
        "                    TLRPC.Dialog d = dialogs.get(i);\n"
        "                    if (d instanceof TLRPC.TL_dialogFolder) continue;\n"
        "                    if (d == null || !d.pinned) break;\n"
        "                    pinnedTotal++;\n"
        "                }\n"
        "                int nextNum = pinnedTotal;\n"
        "                for (int i = 0, N = dialogs.size(); i < N && nextNum > 0; i++) {\n"
        "                    TLRPC.Dialog d = dialogs.get(i);\n"
        "                    if (d instanceof TLRPC.TL_dialogFolder) continue;\n"
        "                    if (d == null || !d.pinned) break;\n"
        "                    d.pinnedNum = nextNum--;\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        if (fromPosition >= 0 && toPosition >= 0 && fromPosition < itemInternals.size() && toPosition < itemInternals.size()\n"
        "                && itemInternals.get(fromPosition).dialog == fromDialog && itemInternals.get(toPosition).dialog == toDialog) {\n"
        "            Collections.swap(itemInternals, fromPosition, toPosition);\n"
        "            notifyItemMoved(fromPosition, toPosition);\n"
        "        } else {\n"
        "            updateList(null);\n"
        "        }"
    )

    _upgrade_or_patch(
        da_path,
        [_move_perf6_shape],
        _move_raw010_shape,
        _move_cg30,
        "DialogsAdapter.moveDialogs check filter.pinnedDialogs & normalize ascending (CG30)",
        patch_file_eol=patch_file_eol,
        marker="// Colgram CG30: filter pinned moveDialogs",
    )


def _patch_launch_activity(repo_path: str, patch_file_eol=None) -> None:
    la_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "LaunchActivity.java"
    )
    if not os.path.isfile(la_path):
        return
    # CG68: If Archive folder stub exists in dialogs_dict but dialogsByFolder(1) is empty/missing on resume,
    # re-sort and refresh Archive folder so it never silently vanishes after background resets.
    _eol_replace(
        la_path,
        "        MessagesController.getInstance(currentAccount).sortDialogs(null);\n",
        (
            "        MessagesController colgramMc = MessagesController.getInstance(currentAccount);\n"
            "        colgramMc.sortDialogs(null);\n"
            "        // COLGRAM_CG68_LAUNCH_ARCHIVE_REFRESH = 1\n"
            "        long colgramArchiveId = org.telegram.messenger.DialogObject.makeFolderDialogId(1);\n"
            "        if (colgramMc.dialogs_dict.get(colgramArchiveId) != null\n"
            "                && (colgramMc.dialogsByFolder.get(1) == null || colgramMc.dialogsByFolder.get(1).isEmpty())) {\n"
            "            colgramMc.loadDialogs(1, 0, 100, false);\n"
            "        }\n"
        ),
        "LaunchActivity.onResume refresh Archive if dialogs_dict has folder 1 but dialogsByFolder(1) is empty (CG68)",
        patch_file_eol=patch_file_eol,
        marker="COLGRAM_CG68_LAUNCH_ARCHIVE_REFRESH = 1",
    )


def _patch_app_global_config(repo_path: str, patch_file_eol=None) -> None:
    agc_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "AppGlobalConfig.java"
    )
    if not os.path.isfile(agc_path):
        return
    # Re-apply the 4 unlimited-pin default overrides introduced in 13.4.6 AppGlobalConfig.
    _eol_replace(
        agc_path,
        (
            '    public final ConfigInt maxPinnedDialogsCountDefault = ConfigInt.builder().name("pinned_dialogs_count_max_default").storageKey("maxPinnedDialogsCountDefault").defaultValue(5).build(registry);\n'
            '    public final ConfigInt maxPinnedDialogsCountPremium = ConfigInt.builder().name("pinned_dialogs_count_max_premium").storageKey("maxPinnedDialogsCountPremium").defaultValue(5).build(registry);\n'
        ),
        (
            "    // COLGRAM_CG72_UNLIMITED_PINS_DEFAULT = 1\n"
            '    public final ConfigInt maxPinnedDialogsCountDefault = ConfigInt.builder().name("pinned_dialogs_count_max_default").storageKey("maxPinnedDialogsCountDefault").defaultValue(10000).build(registry);\n'
            '    public final ConfigInt maxPinnedDialogsCountPremium = ConfigInt.builder().name("pinned_dialogs_count_max_premium").storageKey("maxPinnedDialogsCountPremium").defaultValue(10000).build(registry);\n'
        ),
        "AppGlobalConfig unlimited maxPinnedDialogsCount defaults (CG72)",
        patch_file_eol=patch_file_eol,
        marker="COLGRAM_CG72_UNLIMITED_PINS_DEFAULT = 1",
    )
    _eol_replace(
        agc_path,
        (
            '    public final ConfigInt dialogFiltersPinnedLimitDefault = ConfigInt.builder().name("dialog_filters_pinned_limit_default").storageKey("dialogFiltersPinnedLimitDefault").defaultValue(5).build(registry);\n'
            '    public final ConfigInt dialogFiltersPinnedLimitPremium = ConfigInt.builder().name("dialog_filters_pinned_limit_premium").storageKey("dialogFiltersPinnedLimitPremium").defaultValue(10).build(registry);\n'
        ),
        (
            "    // COLGRAM_CG72_UNLIMITED_FILTER_PINS_DEFAULT = 1\n"
            '    public final ConfigInt dialogFiltersPinnedLimitDefault = ConfigInt.builder().name("dialog_filters_pinned_limit_default").storageKey("dialogFiltersPinnedLimitDefault").defaultValue(10000).build(registry);\n'
            '    public final ConfigInt dialogFiltersPinnedLimitPremium = ConfigInt.builder().name("dialog_filters_pinned_limit_premium").storageKey("dialogFiltersPinnedLimitPremium").defaultValue(10000).build(registry);\n'
        ),
        "AppGlobalConfig unlimited dialogFiltersPinnedLimit defaults (CG72)",
        patch_file_eol=patch_file_eol,
        marker="COLGRAM_CG72_UNLIMITED_FILTER_PINS_DEFAULT = 1",
    )


def apply_cg30_archive_pin_patches(repo_path: str, patch_file_eol=None) -> None:
    _patch_app_global_config(repo_path, patch_file_eol)
    _patch_messages_storage(repo_path, patch_file_eol)
    _patch_messages_controller(repo_path, patch_file_eol)
    _patch_dialogs_activity(repo_path, patch_file_eol)
    _patch_filter_create_activity(repo_path, patch_file_eol)
    _patch_dialogs_adapter(repo_path, patch_file_eol)
    _patch_launch_activity(repo_path, patch_file_eol)
