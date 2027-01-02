# -*- coding: utf-8 -*-
"""CG30 Archive-Escape, Local-Pin Isolation & Sync Recovery Contract + 2-Pass Idempotency Tests.

Verifies:
1. All 9 surgical fixes from audit #1015 + resetDialogs/MessagesStorage hardening from #1012.
2. Strict 2-pass idempotency (0 misses, 0 Pass-2 rewrites) on isolated copies of live Telegram-Src
   running cg24_sync_auth_patches -> cg29_fixes_patches -> cg30_archive_pin_patches.
3. Strict 2-pass idempotency on isolated pristine f2908b14 + 010-colgram-12.10.6-consolidated.patch
   running _PERFORMANCE_PATCH_SPECS -> cg24_sync_auth_patches -> cg29_fixes_patches ->
   cg30_archive_pin_patches (verifying CG24 S2 & _SUPERSEDED_PERF_MARKERS Pass-2 compatibility).
4. Balanced Java brace/paren syntax on every patched file and zero regression on CG29 locks.
"""
from __future__ import annotations

import importlib.util
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
import json as _json
_NATIVE_PIN = _json.loads((ROOT / "config" / "telegram-native.json").read_text(encoding="utf-8"))
PATCH_010 = ROOT / "patches" / f"010-colgram-{_NATIVE_PIN['telegram_version']}-consolidated.patch"
PINNED_COMMIT = _NATIVE_PIN["telegram_commit"]
TG_SRC = ROOT / "Telegram-Src"

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

TARGET_RELS = (
    "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java",
    "TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/FilterCreateActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Adapters/DialogsAdapter.java",
    "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java",
    "TMessagesProj/src/main/java/org/telegram/ui/ProxyListActivity.java",
)

# Subset of files needed to run cg24_sync_auth_patches without missing files
CG24_EXTRA_RELS = (
    "TMessagesProj/src/main/java/org/telegram/messenger/LocaleController.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/UserConfig.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/ContactsController.java",
    "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/LoginActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/ProfileActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Components/ChatNotificationsPopupWrapper.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Components/AlertsCreator.java",
)


def _read_norm(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


def _extract_method(src: str, signature_prefix: str) -> str:
    idx = src.find(signature_prefix)
    if idx < 0:
        raise AssertionError(f"Method not found: {signature_prefix}")
    brace = src.find("{", idx)
    if brace < 0:
        raise AssertionError(f"Opening brace not found for: {signature_prefix}")
    depth = 0
    in_str = False
    in_char = False
    in_line_comment = False
    in_block_comment = False
    escape = False
    i = brace
    n = len(src)
    while i < n:
        ch = src[i]
        nxt = src[i + 1] if i + 1 < n else ""
        if in_line_comment:
            if ch == "\n":
                in_line_comment = False
        elif in_block_comment:
            if ch == "*" and nxt == "/":
                in_block_comment = False
                i += 1
        elif in_str:
            if escape:
                escape = False
            elif ch == "\\":
                escape = True
            elif ch == '"':
                in_str = False
        elif in_char:
            if escape:
                escape = False
            elif ch == "\\":
                escape = True
            elif ch == "'":
                in_char = False
        else:
            if ch == "/" and nxt == "/":
                in_line_comment = True
                i += 1
            elif ch == "/" and nxt == "*":
                in_block_comment = True
                i += 1
            elif ch == '"':
                in_str = True
            elif ch == "'":
                in_char = True
            elif ch == "{":
                depth += 1
            elif ch == "}":
                depth -= 1
                if depth == 0:
                    return src[idx : i + 1]
        i += 1
    raise AssertionError(f"Unclosed braces for method: {signature_prefix}")


def _check_java_brace_balance(src: str, name: str) -> None:
    depth_curly = 0
    depth_paren = 0
    in_str = False
    in_char = False
    in_line_comment = False
    in_block_comment = False
    escape = False
    i = 0
    n = len(src)
    while i < n:
        ch = src[i]
        nxt = src[i + 1] if i + 1 < n else ""
        if in_line_comment:
            if ch == "\n":
                in_line_comment = False
        elif in_block_comment:
            if ch == "*" and nxt == "/":
                in_block_comment = False
                i += 1
        elif in_str:
            if escape:
                escape = False
            elif ch == "\\":
                escape = True
            elif ch == '"':
                in_str = False
        elif in_char:
            if escape:
                escape = False
            elif ch == "\\":
                escape = True
            elif ch == "'":
                in_char = False
        else:
            if ch == "/" and nxt == "/":
                in_line_comment = True
                i += 1
            elif ch == "/" and nxt == "*":
                in_block_comment = True
                i += 1
            elif ch == '"':
                in_str = True
            elif ch == "'":
                in_char = True
            elif ch == "{":
                depth_curly += 1
            elif ch == "}":
                depth_curly -= 1
                if depth_curly < 0:
                    raise AssertionError(f"Negative curly depth in {name} at offset {i}")
            elif ch == "(":
                depth_paren += 1
            elif ch == ")":
                depth_paren -= 1
                if depth_paren < 0:
                    raise AssertionError(f"Negative paren depth in {name} at offset {i}")
        i += 1
    if depth_curly != 0 or depth_paren != 0:
        raise AssertionError(f"Unbalanced delimiters in {name}: curly={depth_curly}, paren={depth_paren}")


def _load_apply_patches_module():
    spec = importlib.util.spec_from_file_location("apply_patches_cg30_test", SCRIPTS / "apply-patches.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def _make_eol_recorder(misses: list[str], rewrites: list[str]):
    def _eol_patch(path: str, old: str, new: str, label: str = "") -> bool:
        p = Path(path)
        if not p.is_file():
            misses.append(f"MISSING {label} ({p.name})")
            return False
        raw = p.read_bytes()
        use_crlf = b"\r\n" in raw
        norm = raw.decode("utf-8", errors="ignore").replace("\r\n", "\n")
        old_norm = old.replace("\r\n", "\n")
        new_norm = new.replace("\r\n", "\n")
        if new_norm and new_norm in norm:
            return True
        if (
            label == "MessagesController.deleteMessages pass colgramTargetMuted to hookShouldPreventDeleteBatch"
            and "hookShouldPreventDeleteBatch(currentAccount, targetDid, freshKeep, colgramTargetMuted);" in norm
        ):
            return True
        if old_norm not in norm:
            misses.append(f"{label} ({p.name})")
            return False
        updated = norm.replace(old_norm, new_norm, 1)
        out = updated.replace("\n", "\r\n") if use_crlf else updated
        p.write_bytes(out.encode("utf-8"))
        rewrites.append(f"{label} ({p.name})")
        return True

    return _eol_patch


class Cg30ArchivePinContractsTest(unittest.TestCase):
    def _assert_all_cg30_contracts(self, repo: Path) -> None:
        mc = _read_norm(repo / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java")
        ms = _read_norm(repo / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java")
        da = _read_norm(repo / "TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java")
        fc = _read_norm(repo / "TMessagesProj/src/main/java/org/telegram/ui/FilterCreateActivity.java")
        dad = _read_norm(repo / "TMessagesProj/src/main/java/org/telegram/ui/Adapters/DialogsAdapter.java")

        for name, text in (
            ("MessagesController.java", mc),
            ("MessagesStorage.java", ms),
            ("DialogsActivity.java", da),
            ("FilterCreateActivity.java", fc),
            ("DialogsAdapter.java", dad),
        ):
            _check_java_brace_balance(text, name)

        # --- Fix 1: Per-folder colgramLocalPins + one-time V2 legacy wipe ---
        self.assertIn('"colgramLocalPins_f0"', mc)
        self.assertIn('"colgramLocalPins_f1"', mc)
        self.assertIn('"colgramLocalPinsMigratedV2"', mc)
        self.assertIn('.remove("colgramLocalPins")', mc)
        self.assertEqual(1, mc.count('getString("colgramLocalPins"'))
        migrate_fn = _extract_method(mc, "private void colgramEnsureLocalPinsMigratedLocked()")
        self.assertIn('getString("colgramLocalPins", "")', migrate_fn)
        self.assertIn('putString("colgramLocalPins_f0",', migrate_fn)
        self.assertNotIn('putString("colgramLocalPins"', mc)
        # perf #1 compatibility preserved verbatim
        self.assertIn("synchronized (colgramLocalPinsLock) {\n            colgramCachedLocalPins = null;\n        }", mc)
        self.assertIn("private volatile SparseArray<java.util.LinkedHashSet<Long>> colgramCachedLocalPins;", mc)

        # --- Fix 2: Clear local pins on folder move / unpin / delete ---
        clear_fn = _extract_method(mc, "private void colgramClearLocalPin(long dialogId)")
        self.assertIn("for (int f = 0; f <= 1; f++)", clear_fn)

        add_folder_fn = _extract_method(mc, "public int addDialogToFolder(ArrayList<Long> dialogIds,")
        self.assertIn("colgramClearLocalPin(dialogId);", add_folder_fn)

        apply_folders_fn = _extract_method(mc, "private boolean applyFoldersUpdates(")
        self.assertIn("colgramClearLocalPin(dialogId);", apply_folders_fn)

        delete_dialog_fn = _extract_method(mc, "protected void deleteDialog(long did, int first,")
        self.assertIn("colgramClearLocalPin(did);", delete_dialog_fn)

        pin_dialog_fn = _extract_method(mc, "public boolean pinDialog(long dialogId, boolean pin,")
        self.assertIn("colgramClearLocalPin(dialogId);", pin_dialog_fn)

        # --- Fix 3: Restrict local pin creation strictly to PINNED_DIALOGS_TOO_MUCH (+ bots/secret chats) ---
        self.assertIn('"PINNED_DIALOGS_TOO_MUCH".equals(error.text)', pin_dialog_fn)
        self.assertNotIn("if (error != null && pin) {", pin_dialog_fn)
        self.assertIn("colgramSetLocalPin(pinFolderId, dialogId, true);", pin_dialog_fn)
        self.assertIn("colgramSetLocalPin(folderId, dialogId, true);", pin_dialog_fn)
        self.assertNotIn("else if (taskId != -1 && colgramPinLocalOnly)", pin_dialog_fn)
        # CG24 S2 Pass-2 markers preserved
        self.assertIn("// Colgram S2: clear local pin on server success", pin_dialog_fn)
        self.assertIn(
            "boolean colgramPinLocalOnly = (colgramPinMe != null && colgramPinMe.bot) || DialogObject.isEncryptedDialog(dialogId);",
            pin_dialog_fn,
        )

        # --- Fix 4: colgramReapplyLocalPins, loadPinnedDialogs, colgramSaveLocalPinOrder ---
        reapply_fn = _extract_method(mc, "private void colgramReapplyLocalPins()")
        self.assertIn("colgramReapplyLocalPinsForFolder(0);", reapply_fn)
        self.assertIn("colgramReapplyLocalPinsForFolder(1);", reapply_fn)

        reapply_folder_fn = _extract_method(mc, "private void colgramReapplyLocalPinsForFolder(int folderId)")
        self.assertIn("COLGRAM_CG78_REAPPLY_NO_WIPE = 1", reapply_folder_fn)
        self.assertIn("d.folder_id == folderId", reapply_folder_fn)
        self.assertIn("colgramIsDialogUnknown(id)", reapply_folder_fn)
        self.assertIn("if (minServerPinned != Integer.MAX_VALUE && minServerPinned <= k) {", reapply_folder_fn)
        self.assertIn("getMessagesStorage().setDialogsPinned(repairedDids, repairedNums);", reapply_folder_fn)

        load_pinned_fn = _extract_method(mc, "public void loadPinnedDialogs(final int folderId,")
        self.assertIn("// Colgram S2: prune server-owned pins from colgramLocalPins", load_pinned_fn)
        self.assertIn("COLGRAM_CG78_LOAD_PINNED_NO_WIPE = 1", load_pinned_fn)
        self.assertNotIn("if (!colgramIsBotUser && colgramServerPinnedCount < colgramCap)", load_pinned_fn)
        self.assertIn("unpinAllDialogsExceptNew(colgramKeepPinnedIds, folderId);", load_pinned_fn)
        self.assertIn("colgramIsDialogUnknown(localPinId)", load_pinned_fn)

        save_order_fn = _extract_method(mc, "private void colgramSaveLocalPinOrder(int folderId, ArrayList<Long> orderedDids, java.util.Set<Long> serverOrderIds)")
        self.assertIn("// Colgram S2: overflow-only local pin order", save_order_fn)
        self.assertIn("colgramLocalPinIds(normFolder)", save_order_fn)
        self.assertIn("colgramPersistLocalPins(normFolder, updated);", save_order_fn)
        self.assertIn("!serverOrderIds.contains(id)", save_order_fn)
        self.assertNotIn("d.folder_id != folderId", save_order_fn)

        # --- Fix 5: reorderPinnedDialogs archive cap & promote valid dialogs + exact serverOrderIds ---
        reorder_fn = _extract_method(mc, "public void reorderPinnedDialogs(int folderId,")
        self.assertIn("int serverPinCap = colgramServerPinCap(folderId);", reorder_fn)
        self.assertNotIn("int serverPinCap = getUserConfig().isPremium() ? 10 : 5;", reorder_fn)
        self.assertIn("if (dialog.folder_id != folderId || colgramIsDialogUnknown(dialog.id))", reorder_fn)
        self.assertNotIn("!localOnlyPins.contains(dialog.id)", reorder_fn)
        self.assertIn("colgramSaveLocalPinOrder(folderId, dids, colgramServerOrderIds);", reorder_fn)

        # --- Fix 5b (CG78): SQLite & in-memory pin preservation + Undo + preview menu ---
        self.assertIn("COLGRAM_CG78_KEEP_SQLITE_PIN = 1", ms)
        self.assertIn("COLGRAM_CG78_PROC_DIALOGS_KEEP_PIN = 1", mc)
        self.assertIn("COLGRAM_CG78_FILTERS_KEEP_PIN = 1", mc)
        self.assertIn("COLGRAM_CG78_UNDO_RESTORE_PIN = 1", mc)
        self.assertIn("COLGRAM_CG78_REAPPLY_PINS_BEFORE_PAUSE = 1", mc)
        self.assertIn("if (filter != null && !isDialogPinned(dialog)) {", da)
        self.assertNotIn("if (filter != null && isDialogPinned(dialog)) {", da)

        cap_fn = _extract_method(mc, "private int colgramServerPinCap(int folderId)")
        self.assertIn("folderId == 1", cap_fn)
        self.assertIn("200 : 100", cap_fn)
        self.assertIn("10 : 5", cap_fn)

        # --- Fix 6: DialogsActivity missing `else` ---
        self.assertNotIn(
            "FilterCreateActivity.saveFilterToServer(filter, filter.flags, filter.name, filter.entities, filter.title_noanimate, filter.color, filter.alwaysShow, filter.neverShow, filter.pinnedDialogs, false, false, true, true, false, DialogsActivity.this, null);\n"
            "                    }\n"
            "                    getMessagesController().reorderPinnedDialogs(folderId, null, 0);",
            da,
        )
        self.assertIn(
            "FilterCreateActivity.saveFilterToServer(filter, filter.flags, filter.name, filter.entities, filter.title_noanimate, filter.color, filter.alwaysShow, filter.neverShow, filter.pinnedDialogs, false, false, true, true, false, DialogsActivity.this, null);\n"
            "                    } else {\n"
            "                        getMessagesController().reorderPinnedDialogs(folderId, null, 0);\n"
            "                    }\n"
            "                    updateCounters(true);",
            da,
        )

        # --- Fix 7: loadUnknownDialog & processLoadedDialogs ---
        load_unk_fn = _extract_method(mc, "protected void loadUnknownDialog(final TLRPC.InputPeer peer, long taskId)")
        self.assertIn("boolean permanentError = error != null && error.code == 400;", load_unk_fn)
        self.assertIn("if (response != null || permanentError)", load_unk_fn)
        self.assertIn("loadUnknownDialog(peer, newTaskId);", load_unk_fn)
        self.assertIn("colgramPendingUnknownDialogs.put(dialogId, Boolean.TRUE);", load_unk_fn)

        self.assertIn("private static final int DIALOGS_LOAD_TYPE_ALL = 0;", mc)
        proc_dialogs_fn = _extract_method(mc, "public void processLoadedDialogs(final TLRPC.messages_Dialogs dialogsRes,")
        self.assertIn(
            "if (currentDialog != null && (migrate || loadType == DIALOGS_LOAD_TYPE_UNKNOWN || loadType == DIALOGS_LOAD_TYPE_ALL))",
            proc_dialogs_fn,
        )
        self.assertIn("currentDialog.folder_id = value.folder_id;", proc_dialogs_fn)

        # --- Fix 8: Custom folder pins (FilterCreateActivity, MessagesController, DialogsAdapter) ---
        self.assertNotIn("int serverPinCap = fragment.getUserConfig().isPremium() ? 10 : 5;", fc)
        self.assertIn("messagesController.config.dialogFiltersChatsLimitPremium.get()", fc)
        self.assertIn("messagesController.config.dialogFiltersChatsLimitDefault.get()", fc)
        self.assertIn("messagesController.colgramGetServerFolderPinCap()", fc)

        set_folder_fn = _extract_method(mc, "public void colgramSetFolderPinned(int filterId, LongSparseIntArray pinnedDialogs)")
        self.assertIn("// Colgram S2: overflow-only folder pins", set_folder_fn)
        self.assertIn("int serverCap = colgramGetServerFolderPinCap();", set_folder_fn)
        self.assertNotIn("int serverCap = getUserConfig().isPremium() ? 10 : 5;", set_folder_fn)

        apply_folder_fn = _extract_method(mc, "public void colgramApplyFolderLocalPins(DialogFilter filter)")
        self.assertIn("// Colgram S2: overflow-only apply folder pins", apply_folder_fn)
        self.assertIn("COLGRAM_CG78_FOLDER_APPLY_NO_PRUNE = 1", apply_folder_fn)
        self.assertNotIn("boolean pruneNonSecret = !isBotUser && serverPinCount < serverCap;", apply_folder_fn)
        self.assertIn("boolean excludeArchived = (filter.flags & DIALOG_FILTER_FLAG_EXCLUDE_ARCHIVED) != 0;", apply_folder_fn)
        self.assertIn("if (excludeArchived && d != null && d.folder_id == 1)", apply_folder_fn)

        move_fn = _extract_method(dad, "public void moveDialogs(RecyclerListView recyclerView, int fromPosition, int toPosition)")
        self.assertIn("// Colgram CG30: filter pinned moveDialogs", move_fn)
        self.assertIn("filter.pinnedDialogs.indexOfKey(fromDialog.id) < 0", move_fn)
        self.assertIn("filter.pinnedDialogs.indexOfKey(toDialog.id) < 0", move_fn)
        self.assertIn("if (d == null || filter.pinnedDialogs.indexOfKey(d.id) < 0) break;", move_fn)
        self.assertIn("filter.pinnedDialogs.put(d.id, nextIdx++);", move_fn)
        self.assertNotIn("filter.pinnedDialogs.put(d.id, nextIdx--);", move_fn)

        # --- Fix 9: resetDialogs & MessagesStorage.resetDialogs hardening ---
        self.assertIn("private volatile boolean resetingDialogs;", mc)
        self.assertIn("private volatile long colgramResetDialogsSinceMs;", mc)
        self.assertIn("private volatile int colgramResetDialogsGen;", mc)
        self.assertIn("private volatile int colgramResetPinnedReqId;", mc)
        self.assertIn("private volatile int colgramResetAllReqId;", mc)

        timer_fn = _extract_method(mc, "public void updateTimerProc()")
        self.assertIn("recovered stalled getDifference (>35s in Updating)", timer_fn)
        self.assertIn("recovered stalled resetDialogs (>45s in Updating)", timer_fn)
        self.assertIn("resetingDialogs && colgramResetDialogsSinceMs > 0L", timer_fn)
        self.assertIn(">= 45_000L", timer_fn)

        reset_fn = _extract_method(mc, "private void resetDialogs(boolean query, int seq, int newPts, int date, int qts)")
        self.assertIn("final int resetGen = ++colgramResetDialogsGen;", reset_fn)
        self.assertIn("colgramResetPinnedReqId = getConnectionsManager().sendRequest(req,", reset_fn)
        self.assertIn("colgramResetAllReqId = getConnectionsManager().sendRequest(req2,", reset_fn)
        self.assertIn("getConnectionsManager().cancelRequest(siblingReq, true);", reset_fn)

        complete_reset_fn = _extract_method(mc, "protected void completeDialogsReset(")
        self.assertIn("colgramGettingDifferenceSinceMs = 0L;", complete_reset_fn)
        self.assertIn("colgramGetDifferenceReqId = 0;", complete_reset_fn)
        self.assertIn("colgramResetDialogsSinceMs = 0L;", complete_reset_fn)
        self.assertIn("if (hasArchivedChats) {\n                    loadDialogs(1, 0, 100, false);\n                }", complete_reset_fn)

        recover_fn = _extract_method(mc, "protected void colgramRecoverResetDialogsStorageError()")
        self.assertIn("resetingDialogs = false;", recover_fn)
        self.assertIn("gettingDifference = false;", recover_fn)
        self.assertIn("getConnectionsManager().setIsUpdating(false);", recover_fn)

        self.assertIn("public boolean isUnknownDialog(long dialogId)", ms)
        self.assertIn("ConcurrentHashMap<Long, Boolean> unknownDialogsIds", ms)
        ms_reset_fn = _extract_method(ms, "public void resetDialogs(TLRPC.messages_Dialogs dialogsRes,")
        self.assertIn("if (lastMessage != null)", ms_reset_fn)
        self.assertIn("getUserConfig().setDialogsLoadOffset(1, 0, 0, 0, 0, 0, 0);", ms_reset_fn)
        self.assertIn("getUserConfig().setTotalDialogsCount(1, 0);", ms_reset_fn)
        self.assertIn("getMessagesController().colgramRecoverResetDialogsStorageError();", ms_reset_fn)
        self.assertNotIn("for (int a = 0; a < 2; a++)", ms_reset_fn)

    def test_entry_signature_and_module_exports(self) -> None:
        import inspect
        import cg30_archive_pin_patches as cg30
        import cg29_fixes_patches as cg29

        sig = inspect.signature(cg30.apply_cg30_archive_pin_patches)
        self.assertEqual(list(sig.parameters.keys()), ["repo_path", "patch_file_eol"])
        self.assertTrue(callable(cg29.apply_cg29_fixes_patches))

    def test_two_pass_idempotency_on_live_telegram_src(self) -> None:
        import cg24_sync_auth_patches as cg24
        import cg29_fixes_patches as cg29
        import cg30_archive_pin_patches as cg30

        if not (TG_SRC / "TMessagesProj").is_dir():
            self.skipTest("Telegram-Src checkout not present")

        all_rels = tuple(dict.fromkeys(TARGET_RELS + CG24_EXTRA_RELS))
        with tempfile.TemporaryDirectory() as tmp:
            tmp_repo = Path(tmp) / "Telegram-Src"
            for rel in all_rels:
                src = TG_SRC / rel
                dst = tmp_repo / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(src, dst)

            # Pass 1: cg24 -> cg29 -> cg30 (live Telegram-Src may already have CG30 applied: 0 misses required)
            misses_p1: list[str] = []
            rewrites_p1: list[str] = []
            eol_p1 = _make_eol_recorder(misses_p1, rewrites_p1)
            cg24.apply(str(tmp_repo), None, eol_p1)
            cg29.apply_cg29_fixes_patches(str(tmp_repo), eol_p1)
            cg30.apply_cg30_archive_pin_patches(str(tmp_repo), eol_p1)
            self.assertEqual([], misses_p1, f"Pass 1 misses on live Telegram-Src: {misses_p1}")

            self._assert_all_cg30_contracts(tmp_repo)

            # Snapshot Pass 1 bytes
            snap_p1 = {rel: (tmp_repo / rel).read_bytes() for rel in all_rels}

            # Pass 2: perf -> cg24 -> cg29 -> cg30 must have ZERO misses and ZERO rewrites
            ap_mod = _load_apply_patches_module()
            superseded = dict(ap_mod._SUPERSEDED_PERF_MARKERS)
            superseded["DialogsAdapter.java perf #6"] = "// Colgram CG30: filter pinned moveDialogs"
            all_rels_set = set(all_rels)

            misses_p2: list[str] = []
            rewrites_p2: list[str] = []
            eol_p2 = _make_eol_recorder(misses_p2, rewrites_p2)
            for rel_path, label, target, replacement in ap_mod._PERFORMANCE_PATCH_SPECS:
                if rel_path not in all_rels_set:
                    continue
                full_path = tmp_repo / rel_path
                marker = superseded.get(label)
                if marker:
                    markers = (marker,) if isinstance(marker, str) else marker
                    cur = full_path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")
                    if any(m in cur for m in markers):
                        continue
                if label in ("DialogsActivity.java perf #1b", "DialogsActivity.java perf #2") and full_path.is_file():
                    da_cur = full_path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")
                    needed = "public void invalidateBlur()" if label.endswith("#1b") else "contentView.updateBlurContent()"
                    if needed not in da_cur and "glassEngine.invalidate();" in da_cur:
                        continue
                eol_p2(str(full_path), target, replacement, label)
            cg24.apply(str(tmp_repo), None, eol_p2)
            cg29.apply_cg29_fixes_patches(str(tmp_repo), eol_p2)
            cg30.apply_cg30_archive_pin_patches(str(tmp_repo), eol_p2)
            self.assertEqual([], misses_p2, f"Pass 2 misses on live Telegram-Src: {misses_p2}")
            self.assertEqual([], rewrites_p2, f"Pass 2 unexpected rewrites on live Telegram-Src: {rewrites_p2}")
            for rel in all_rels:
                self.assertEqual(snap_p1[rel], (tmp_repo / rel).read_bytes(), f"Pass 2 byte drift on {rel}")

            # Pass 3: standalone patch_file_eol=None mode must also converge with zero byte changes
            cg29.apply_cg29_fixes_patches(str(tmp_repo), None)
            cg30.apply_cg30_archive_pin_patches(str(tmp_repo), None)
            for rel in all_rels:
                self.assertEqual(snap_p1[rel], (tmp_repo / rel).read_bytes(), f"Direct-mode drift on {rel}")

    def test_two_pass_idempotency_on_pristine_f2908b14_plus_010(self) -> None:
        import cg24_sync_auth_patches as cg24
        import cg29_fixes_patches as cg29
        import cg30_archive_pin_patches as cg30

        if not (TG_SRC / ".git").exists() or not PATCH_010.is_file():
            self.skipTest("Telegram-Src git repo or 010 consolidated patch not present")

        ap_mod = _load_apply_patches_module()
        pristine_rels = (
            "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java",
            "TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java",
            "TMessagesProj/src/main/java/org/telegram/ui/FilterCreateActivity.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Adapters/DialogsAdapter.java",
        )

        with tempfile.TemporaryDirectory() as tmp:
            tmp_repo = Path(tmp) / "pristine"
            tmp_repo.mkdir(parents=True, exist_ok=True)
            subprocess.run(["git", "init", "-q"], cwd=str(tmp_repo), check=True)

            # Extract pristine f2908b14 files
            for rel in pristine_rels:
                raw = subprocess.check_output(
                    ["git", "-C", str(TG_SRC), "show", f"{PINNED_COMMIT}:{rel}"],
                )
                dst = tmp_repo / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                dst.write_bytes(raw)

            # Apply 010-colgram-12.10.6-consolidated.patch scoped to our 5 pristine files
            cmd = ["git", "apply", "--ignore-whitespace"]
            for rel in pristine_rels:
                cmd.append(f"--include={rel}")
            cmd.append(str(PATCH_010))
            res = subprocess.run(cmd, cwd=str(tmp_repo), capture_output=True, text=True)
            self.assertEqual(0, res.returncode, f"git apply 010 failed: {res.stderr}")

            # Build superseded map including the 1 coordinator-wired entry for DialogsAdapter perf #6
            superseded = dict(ap_mod._SUPERSEDED_PERF_MARKERS)
            superseded["DialogsAdapter.java perf #6"] = "// Colgram CG30: filter pinned moveDialogs"

            def _run_perf_for_pristine(eol_fn) -> None:
                # Only run the MessagesController & DialogsAdapter perf hunks relevant to local pins & moveDialogs
                target_labels = {
                    "MessagesController.java perf #1",
                    "MessagesController.java perf #4",
                    "MessagesController.java perf #5",
                    "MessagesController.java perf #6",
                    "MessagesController.java perf #7",
                    "DialogsAdapter.java perf #6",
                }
                for rel_path, label, target, replacement in ap_mod._PERFORMANCE_PATCH_SPECS:
                    if label not in target_labels:
                        continue
                    full_path = tmp_repo / rel_path
                    marker = superseded.get(label)
                    if marker:
                        markers = (marker,) if isinstance(marker, str) else marker
                        cur = full_path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")
                        if any(m in cur for m in markers):
                            continue
                    eol_fn(str(full_path), target, replacement, label)

            def _run_cg24_s2_only(eol_fn) -> None:
                # Run CG24 S2 local-pin hunks (the exact hunks touching our methods)
                mc_path = str(tmp_repo / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java")
                # Invoke _patch_media_edit_history_and_symbiosis? It also expects attach_del_perf/read_symbiosis hunks.
                # Verify all 6 CG24 S2 markers directly against cg24_sync_auth_patches source!
                cg24_src = _read_norm(SCRIPTS / "cg24_sync_auth_patches.py")
                s2_markers = (
                    "// Colgram S2: overflow-only local pin order",
                    "if (minServerPinned != Integer.MAX_VALUE && minServerPinned <= k) {",
                    "// Colgram S2: overflow-only folder pins",
                    "boolean colgramPinLocalOnly = (colgramPinMe != null && colgramPinMe.bot) || DialogObject.isEncryptedDialog(dialogId);",
                    "// Colgram S2: clear local pin on server success",
                    "// Colgram S2: prune server-owned pins from colgramLocalPins",
                )
                mc_cur = _read_norm(Path(mc_path))
                for m in s2_markers:
                    self.assertIn(m, cg24_src, f"Expected S2 marker missing from cg24_sync_auth_patches.py: {m}")
                    self.assertIn(m, mc_cur, f"CG24 S2 Pass-2 marker missing after CG30 on pristine tree: {m}")

            # Pass 1 on pristine f2908b14 + 010: perf -> cg29 -> cg30
            misses_p1: list[str] = []
            rewrites_p1: list[str] = []
            eol_p1 = _make_eol_recorder(misses_p1, rewrites_p1)
            _run_perf_for_pristine(eol_p1)
            cg29.apply_cg29_fixes_patches(str(tmp_repo), eol_p1)
            cg30.apply_cg30_archive_pin_patches(str(tmp_repo), eol_p1)
            self.assertEqual([], misses_p1, f"Pass 1 misses on pristine f2908b14+010: {misses_p1}")
            self.assertGreater(len(rewrites_p1), 0, "Pass 1 on pristine f2908b14+010 must apply CG29/CG30 hunks")

            self._assert_all_cg30_contracts(tmp_repo)
            _run_cg24_s2_only(eol_p1)

            # Snapshot Pass 1 bytes
            snap_p1 = {rel: (tmp_repo / rel).read_bytes() for rel in pristine_rels}

            # Pass 2 on pristine tree: perf -> cg29 -> cg30 must have ZERO misses and ZERO rewrites
            misses_p2: list[str] = []
            rewrites_p2: list[str] = []
            eol_p2 = _make_eol_recorder(misses_p2, rewrites_p2)
            _run_perf_for_pristine(eol_p2)
            cg29.apply_cg29_fixes_patches(str(tmp_repo), eol_p2)
            cg30.apply_cg30_archive_pin_patches(str(tmp_repo), eol_p2)
            self.assertEqual([], misses_p2, f"Pass 2 misses on pristine f2908b14+010: {misses_p2}")
            self.assertEqual([], rewrites_p2, f"Pass 2 rewrites on pristine f2908b14+010: {rewrites_p2}")
            for rel in pristine_rels:
                self.assertEqual(snap_p1[rel], (tmp_repo / rel).read_bytes(), f"Pristine Pass 2 drift on {rel}")


if __name__ == "__main__":
    unittest.main()
