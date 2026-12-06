# -*- coding: utf-8 -*-
"""
CG24 Workstream 1 — Contract & Isolated 2-Pass Idempotency Tests:
  - Pinned cross-workstream exports & mirror parity
  - Read-sync when Ghost Mode is OFF + paced viewer retry + instant read wake
  - Always Online mode (~240s keepalive, mutually exclusive with Ghost Offline)
  - Zero contact auto-sync unless opted-in
  - Encrypted single-account (.colgram-acc) + tgnet.dat / Telethon StringSession export & import
  - AyuGram-style reply to deleted messages (ColgramDeletedReplyPolicy + ChatActivity/SendMessagesHelper)
  - Per-user muted DM keep-deleted toggle across all 5 delete sites & 3 mute UI surfaces
"""

import os
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
CORE = ROOT / "colgram-core/src/main/java/org/colgram/core"
TEMPLATES = SCRIPTS / "templates"
TG_SRC = ROOT / "Telegram-Src"

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))


class Cg24SyncAuthContractsTest(unittest.TestCase):
    CORE_OWNED = (
        "ColgramConfig.java",
        "ColgramGhostMode.java",
        "ColgramLocalReadStore.java",
        "ColgramSessionHygiene.java",
        "ColgramHookHandler.java",
        "ColgramAccountManager.java",
        "ColgramAccountVaultPolicy.java",
        "ColgramBackupCodec.java",
        "ColgramDeletedReplyPolicy.java",
        "ColgramObservedPresenceStore.java",
    )

    TEMPLATE_OWNED = (
        "ColgramReadReceiptsHelper.java",
        "ColgramAccountSwitcherHelper.java",
    )

    UPSTREAM_PATCH_RELS = (
        "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java",
        "TMessagesProj/src/main/java/org/telegram/messenger/LocaleController.java",
        "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
        "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java",
        "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java",
        "TMessagesProj/src/main/java/org/telegram/messenger/UserConfig.java",
        "TMessagesProj/src/main/java/org/telegram/messenger/ContactsController.java",
        "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
        "TMessagesProj/src/main/java/org/telegram/ui/LoginActivity.java",
        "TMessagesProj/src/main/java/org/telegram/ui/ProfileActivity.java",
        "TMessagesProj/src/main/java/org/telegram/ui/Components/ChatNotificationsPopupWrapper.java",
        "TMessagesProj/src/main/java/org/telegram/ui/Components/AlertsCreator.java",
    )

    def test_pinned_exports_and_regression_locks(self) -> None:
        cfg = (CORE / "ColgramConfig.java").read_text(encoding="utf-8")
        for sym in (
            "public static boolean isAlwaysOnlineEnabled()",
            "public static void setAlwaysOnlineEnabled(boolean enabled)",
            "public static boolean isContactSyncOptInEnabled()",
            "public static void setContactSyncOptInEnabled(boolean enabled)",
            "public static boolean isKeepDeletedForMutedDm(long dialogId)",
            "public static void setKeepDeletedForMutedDm(long dialogId, boolean keep)",
            "public static boolean isColemailerCommandsEnabled()",
            "public static void setColemailerCommandsEnabled(boolean enabled)",
            "public static boolean isDefenderBackgroundHealEnabled()",
            "public static void setDefenderBackgroundHealEnabled(boolean enabled)",
            "keep_del_muted_dm_",
            "isGhostOnlineEnabled() || isGhostReadEnabled()",
        ):
            self.assertIn(sym, cfg)

        hh = (CORE / "ColgramHookHandler.java").read_text(encoding="utf-8")
        self.assertEqual(3, hh.count("THREAD_PRIORITY_BACKGROUND"))
        self.assertIn("public static boolean shouldPreserveDeletedForDialog(long dialogId, boolean isDialogMuted)", hh)
        self.assertIn("public static boolean shouldStayAlwaysOnline()", hh)
        self.assertIn('"/scan".equalsIgnoreCase(cmdToken)', hh)
        self.assertIn('"/fix".equalsIgnoreCase(cmdToken)', hh)
        self.assertIn('"/clean".equalsIgnoreCase(cmdToken)', hh)
        self.assertIn("ColgramNotificationCenter.notifyDeletedMessage(", hh)
        self.assertIn("ColgramNotificationCenter.notifyEditedMessage(", hh)
        disp_body = hh.split("private static void dispatchDefenderCommand(", 1)[1].split("public static int colgramSpamVerdict(", 1)[0]
        self.assertNotIn("Toast.makeText", disp_body)

        drp = (CORE / "ColgramDeletedReplyPolicy.java").read_text(encoding="utf-8")
        self.assertNotIn("import android.", drp)
        self.assertNotIn("import org.telegram.", drp)
        self.assertNotIn("import org.json.", drp)
        self.assertIn('REPLY_BAR_DELETED_SUBTITLE = "Ответ на удалённое сообщение"', drp)
        self.assertIn("public static ComposedReply composeDeletedReply(", drp)

        am = (CORE / "ColgramAccountManager.java").read_text(encoding="utf-8")
        self.assertIn("canOverwriteWrappedMasterKey(", am)
        self.assertIn("MAX_VAULT_BUNDLE_FIELD_BYTES", am)
        self.assertIn("Failed to unwrap existing vault master key", am)
        self.assertIn('fn.endsWith(".dat.bak")', am)

        bc = (CORE / "ColgramBackupCodec.java").read_text(encoding="utf-8")
        self.assertNotIn("import android.", bc)
        self.assertIn("encodeSingleAccountArchive(", bc)
        self.assertIn("decodeSingleAccountArchive(", bc)
        self.assertIn("parseTgnetDat(", bc)
        self.assertIn("toTelethonStringSession(", bc)
        self.assertIn("parseTelethonStringSession(", bc)

        rrh = (TEMPLATES / "ColgramReadReceiptsHelper.java").read_text(encoding="utf-8")
        self.assertIn("ColgramSessionHygiene.allowReadReceiptRpc(currentAccount)", rrh)
        self.assertIn("CACHE_TTL_MS = 15_000L;", rrh)
        self.assertIn("schedulePacedGroupRetry(", rrh)
        self.assertIn("schedulePacedPrivateRetry(", rrh)

        ash = (TEMPLATES / "ColgramAccountSwitcherHelper.java").read_text(encoding="utf-8")
        self.assertIn("public static void showAccountExportImportSheet(BaseFragment fragment)", ash)
        self.assertNotIn("backupNow(ctx, null)", ash)
        self.assertNotIn("Toast.makeText", ash)
        self.assertNotIn("AlertDialog.Builder", ash)

    def test_eol_and_mirror_hygiene(self) -> None:
        for name in self.TEMPLATE_OWNED:
            raw = (TEMPLATES / name).read_bytes()
            crlf = raw.count(b"\r\n")
            lf_only = raw.count(b"\n") - crlf
            if os.name == "nt":
                self.assertGreater(crlf, 0, f"{name} must use CRLF on Windows")
                self.assertEqual(0, lf_only, f"{name} has mixed EOL")
            else:
                self.assertTrue(crlf == 0 or lf_only == 0, f"{name} has mixed EOL")

        if (TG_SRC / "TMessagesProj").is_dir():
            tg_core = TG_SRC / "colgram-core/src/main/java/org/colgram/core"
            tg_ui = TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui"
            for name in self.CORE_OWNED:
                self.assertTrue((tg_core / name).is_file(), f"Missing mirror {name}")
                self.assertEqual(
                    (CORE / name).read_bytes(),
                    (tg_core / name).read_bytes(),
                    f"Mirror drift on {name}",
                )
            for name in self.TEMPLATE_OWNED:
                self.assertTrue((tg_ui / name).is_file(), f"Missing template mirror {name}")
                self.assertEqual(
                    (TEMPLATES / name).read_bytes(),
                    (tg_ui / name).read_bytes(),
                    f"Template mirror drift on {name}",
                )

    def test_two_pass_idempotency_on_isolated_copies(self) -> None:
        import cg24_sync_auth_patches as cg24_sync
        import read_symbiosis_patches as rsp

        if not (TG_SRC / "TMessagesProj").is_dir():
            return

        extra_rsp_rels = (
            "TMessagesProj/src/main/java/org/telegram/ui/PhotoViewer.java",
            "TMessagesProj/src/main/java/org/telegram/ui/TodoItemMenu.java",
            "TMessagesProj/src/main/java/org/telegram/ui/PollItemMenu.java",
            "TMessagesProj/src/main/java/org/telegram/ui/MessageSeenView.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Components/ReactedHeaderView.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Components/MessagePrivateSeenView.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Cells/DialogCell.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Cells/ChatMessageCell.java",
        )
        all_rels = tuple(dict.fromkeys(self.UPSTREAM_PATCH_RELS + extra_rsp_rels))

        with tempfile.TemporaryDirectory() as tmp:
            tmp_repo = Path(tmp) / "Telegram-Src"
            for rel in all_rels:
                src = TG_SRC / rel
                dst = tmp_repo / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(src, dst)

            misses = []
            rewrites = []

            def _eol_patch(path: str, old: str, new: str, label: str) -> bool:
                p = Path(path)
                raw = p.read_bytes()
                use_crlf = b"\r\n" in raw
                norm = raw.decode("utf-8").replace("\r\n", "\n")
                old_norm = old.replace("\r\n", "\n")
                new_norm = new.replace("\r\n", "\n")
                if new_norm in norm:
                    return True
                if old_norm not in norm:
                    misses.append(f"{label} ({p.name})")
                    return False
                updated = norm.replace(old_norm, new_norm, 1)
                if use_crlf:
                    updated = updated.replace("\n", "\r\n")
                p.write_bytes(updated.encode("utf-8"))
                rewrites.append(f"{label} ({p.name})")
                return True

            def _noop_patch(path, fn, marker, label):
                return True

            # Pass 1 (applies cleanly on unpatched tree, or is a clean no-op on already-patched tree)
            rsp.apply(str(tmp_repo), _noop_patch, _eol_patch)
            cg24_sync.apply(str(tmp_repo), _noop_patch, _eol_patch)
            self.assertEqual([], misses, f"Pass 1 patch misses: {misses}")

            snap1 = {rel: (tmp_repo / rel).read_bytes() for rel in all_rels}

            # Verify key patched invariants across upstream copies
            cm = snap1["TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java"].decode("utf-8")
            for read_rpc in (
                "TLRPC.TL_messages_readHistory",
                "TLRPC.TL_channels_readHistory",
                "TLRPC.TL_messages_readDiscussion",
                "TLRPC.TL_messages_readSavedHistory",
                "TLRPC.TL_messages_readMessageContents",
                "TLRPC.TL_channels_readMessageContents",
                "TLRPC.TL_messages_readMentions",
                "TLRPC.TL_messages_readReactions",
                "TLRPC.TL_messages_readPollVotes",
                "TLRPC.TL_messages_readEncryptedHistory",
            ):
                self.assertIn(read_rpc, cm)
            self.assertIn("ColgramHookHandler.shouldStayAlwaysOnline()", cm)

            mc = snap1["TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java"].decode("utf-8")
            self.assertIn("colgramFlushPendingLocalReadsIfGhostOff()", mc)
            # S1: Ghost->Normal flush must NOT self-sabotage on local dialogs_read_inbox_max
            flush_fn = mc.split("public void colgramFlushPendingLocalReadsIfGhostOff()", 1)[1].split("private void colgramClampDialogLocalRead(", 1)[0]
            self.assertNotIn("dialogs_read_inbox_max.get(did)", flush_fn)
            self.assertIn("colgramEnsureAlwaysOnlineTick()", mc)
            self.assertIn("COLGRAM_ALWAYS_ONLINE_INTERVAL_MS = 240_000L;", mc)
            self.assertIn("colgramLastGhostOfflineAtMs", mc)
            self.assertIn("5000L", mc)
            self.assertNotIn("colgramGhostOfflineConfirmRunnable", mc)
            self.assertIn("Math.max(currentReadTask.maxId, maxPositiveId)", mc)
            self.assertIn("colgramSafeInboxMax", mc)
            self.assertIn("shouldPreserveDeletedForDialog(targetDid, colgramTargetMuted)", mc)
            # M2/M3/M4/M5 & S2/S4/S5/S6/S7b locks
            self.assertIn("colgramSnapshotLiveMessageMedia(message.dialog_id, message);", mc)
            self.assertIn("peekLiveMediaSnapshot(did, colgramEditMsg.id)", mc)
            self.assertIn("getPathToAttach(ps, false)", mc)
            self.assertIn("getPathToAttach(ps, true)", mc)
            self.assertIn("colgramTriggerHotMediaPrefetch(", mc)
            self.assertIn("colgramEditMsg.from_id.user_id == clientUserId", mc)
            self.assertIn("// Colgram S2: overflow-only folder pins", mc)
            self.assertIn("// Colgram S2: clear local pin on server success", mc)
            self.assertIn("// Colgram S4: durable retry queue across >1.5s reconnect gaps", mc)
            self.assertIn("ColgramLocalReadStore.clearDialog(ApplicationLoader.applicationContext, currentAccount, did);", mc)
            self.assertIn("(chat.kicked || chat instanceof TLRPC.TL_channelForbidden)", mc)
            # MF-1b Observed Last Seen hooks in MessagesController & LocaleController
            self.assertGreaterEqual(mc.count("ColgramObservedPresenceStore.recordObservedActivity("), 7)
            lc = snap1["TMessagesProj/src/main/java/org/telegram/messenger/LocaleController.java"].decode("utf-8")
            self.assertIn("ColgramConfig.isObservedLastSeenEnabled()", lc)
            self.assertIn("ColgramObservedPresenceStore.isHiddenStatus(user.status.expires)", lc)
            self.assertIn("ColgramObservedPresenceStore.getObservedLastSeenSec(", lc)
            self.assertIn("ColgramObservedPresenceStore.formatObservedSuffix(", lc)

            ms = snap1["TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java"].decode("utf-8")
            self.assertIn("hookShouldPreventDeleteBatch(", ms)
            self.assertIn("isDialogMuted(dialogId, 0)", ms)
            self.assertIn("isDialogMuted(resolvedDid, 0)", ms)
            self.assertIn("shouldPreserveDeletedForDialog(did, colgramDialogMuted)", ms)

            login = snap1["TMessagesProj/src/main/java/org/telegram/ui/LoginActivity.java"].decode("utf-8")
            self.assertIn("ColgramConfig.isContactSyncOptInEnabled()", login)
            self.assertIn("ColgramConfig.setContactSyncOptInEnabled(syncContacts)", login)
            self.assertNotIn("private boolean syncContacts = true;", login)

            uc = snap1["TMessagesProj/src/main/java/org/telegram/messenger/UserConfig.java"].decode("utf-8")
            self.assertNotIn("syncContacts = true;", uc)

            cc = snap1["TMessagesProj/src/main/java/org/telegram/messenger/ContactsController.java"].decode("utf-8")
            self.assertGreaterEqual(cc.count("ColgramConfig.isContactSyncOptInEnabled()"), 4)

            chat = snap1["TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java"].decode("utf-8")
            self.assertIn("ColgramDeletedReplyPolicy.formatReplyBarTitle(", chat)
            self.assertIn("shouldPreserveDeletedForDialog(dialog_id, getMessagesController().isDialogMuted(dialog_id, 0))", chat)
            self.assertIn("shouldPreserveDeletedForDialog(did, colgramClearMuted)", chat)

            smh = snap1["TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java"].decode("utf-8")
            self.assertIn("colgramBuildDeletedReplyPayload(", smh)
            self.assertIn("TL_messageEntityBlockquote", smh)
            self.assertIn("TL_inputMessageEntityMentionName", smh)
            self.assertIn("replyToMsg = replyToTopMsg;", smh)
            # M1 + S7 locks in SendMessagesHelper
            self.assertIn("getMessagesController().colgramSnapshotLiveMessageMedia(colgramEditDid, newMsg);", smh)
            self.assertNotIn("SendMessageParams.of(comp.fullText, peer, replyToTopMsg, replyToTopMsg", smh)
            self.assertIn("SendMessageParams.of(comp.fullText, peer, null, null, null, false, quoteEnts", smh)

            for mute_ui_rel in (
                "TMessagesProj/src/main/java/org/telegram/ui/Components/ChatNotificationsPopupWrapper.java",
                "TMessagesProj/src/main/java/org/telegram/ui/Components/AlertsCreator.java",
                "TMessagesProj/src/main/java/org/telegram/ui/ProfileActivity.java",
            ):
                ui_txt = snap1[mute_ui_rel].decode("utf-8")
                self.assertIn("Сохранять удалённые (в муте)", ui_txt)

            # Pass 2: strictly 0 misses & 0 rewrites!
            misses.clear()
            rewrites.clear()
            rsp.apply(str(tmp_repo), _noop_patch, _eol_patch)
            cg24_sync.apply(str(tmp_repo), _noop_patch, _eol_patch)
            self.assertEqual([], misses, f"Pass 2 patch misses: {misses}")
            self.assertEqual([], rewrites, f"Pass 2 was NOT idempotent (rewrote): {rewrites}")

            for rel in all_rels:
                self.assertEqual(snap1[rel], (tmp_repo / rel).read_bytes(), f"Pass 2 byte drift on {rel}")

    def test_m1_m6_and_s3_database_hook_and_sheet_contracts(self) -> None:
        db = (CORE / "ColgramDatabase.java").read_text(encoding="utf-8").replace("\r\n", "\n")
        self.assertIn("DATABASE_VERSION = 8;", db)
        self.assertIn('COL_MEDIA_TL = "media_tl";', db)
        self.assertIn("updateMediaRevisionLocalPath(", db)

        hh = (CORE / "ColgramHookHandler.java").read_text(encoding="utf-8").replace("\r\n", "\n")
        self.assertIn("peekLiveMediaSnapshot(", hh)
        self.assertIn("backfillMediaRevisionFileAsync(", hh)
        self.assertIn("colgramWriteRevisionBytes(", hh)
        self.assertNotIn("sandboxPath = sourcePath;", hh)

        sheet_path = TEMPLATES / "ColgramEditHistorySheet.java"
        sheet = sheet_path.read_text(encoding="utf-8").replace("\r\n", "\n")
        self.assertIn("Скачать из Telegram", sheet)
        self.assertIn("Сохранить", sheet)
        self.assertIn("MediaController.saveFile(", sheet)
        self.assertNotIn("Toast.makeText", sheet)
        self.assertNotIn("AlertDialog.Builder", sheet)
        if os.name == "nt":
            raw = sheet_path.read_bytes()
            crlf = raw.count(b"\r\n")
            self.assertGreater(crlf, 0)
            self.assertEqual(0, raw.count(b"\n") - crlf)

        qb = (TEMPLATES / "ColgramQuickBarView.java").read_text(encoding="utf-8").replace("\r\n", "\n")
        self.assertIn("flushPendingLocalReadsAllAccounts()", qb)
        self.assertIn("triggerAlwaysOnlineAllAccounts()", qb)

        csa = (TEMPLATES / "ColgramSettingsActivity.java").read_text(encoding="utf-8").replace("\r\n", "\n")
        self.assertIn("ColgramQuickBarView.flushPendingLocalReadsAllAccounts()", csa)
        self.assertIn("ColgramQuickBarView.triggerAlwaysOnlineAllAccounts()", csa)
        self.assertIn("observedLastSeenRow", csa)
        self.assertIn("Замеченный онлайн при «недавно»", csa)
        self.assertIn("for (int i = 0; i < 80; i++)", csa)

    def test_mf1b_observed_presence_and_bugfix_contracts(self) -> None:
        obs = (CORE / "ColgramObservedPresenceStore.java").read_text(encoding="utf-8").replace("\r\n", "\n")
        for sym in (
            'PREFS_NAME = "colgram_observed_presence_v1"',
            "MAX_ENTRIES = 2000",
            "public static boolean isHiddenStatus(int expires)",
            "public static void recordObservedActivity(Context ctx, long userId, int unixSec, int nowSec)",
            "public static int getObservedLastSeenSec(Context ctx, long userId)",
            "public static String formatObservedSuffix(",
        ):
            self.assertIn(sym, obs)
        self.assertNotIn("import org.telegram.", obs)

        cfg = (CORE / "ColgramConfig.java").read_text(encoding="utf-8").replace("\r\n", "\n")
        self.assertIn("public static boolean isObservedLastSeenEnabled()", cfg)
        self.assertIn("public static void setObservedLastSeenEnabled(boolean enabled)", cfg)
        self.assertIn("KEY_MAX_ANON_PREV_BYPASS_FLAG_SECURE", cfg)
        self.assertIn("KEY_MAX_ANON_PREV_CONFIRM_LINKS", cfg)

        db = (CORE / "ColgramDatabase.java").read_text(encoding="utf-8").replace("\r\n", "\n")
        purge_body = db.split("public void purgeMessagesFromDiskOnly(", 1)[1].split("public boolean isMessageDeleted(", 1)[0]
        self.assertIn("TABLE_MEDIA", purge_body)
        self.assertIn("COL_MEDIA_PATH", purge_body)
        preload_body = db.split("private void startPreloadDeletedCachesAsync()", 1)[1].split("private void ensureBlockedUsersLoadedSync()", 1)[0]
        self.assertIn("finally", preload_body)
        self.assertIn("deletedCacheLoadStarted = false;", preload_body)

        am = (CORE / "ColgramAccountManager.java").read_text(encoding="utf-8").replace("\r\n", "\n")
        self.assertIn("VAULT_INDEX_LOCK", am)
        self.assertGreaterEqual(am.count("synchronized (VAULT_INDEX_LOCK)"), 2)
        self.assertGreaterEqual(am.count("invalidateVaultCache();"), 5)

        hh = (CORE / "ColgramHookHandler.java").read_text(encoding="utf-8").replace("\r\n", "\n")
        self.assertEqual(3, hh.count("THREAD_PRIORITY_BACKGROUND"))
        self.assertIn("pruneAutoReplyCooldownMapLocked(", hh)
        self.assertNotIn("colgramAutoReplyAt.clear()", hh)

        ash = (TEMPLATES / "ColgramAccountSwitcherHelper.java").read_text(encoding="utf-8").replace("\r\n", "\n")
        self.assertIn("CountDownLatch logoutLatch = new java.util.concurrent.CountDownLatch(1)", ash)
        self.assertNotIn("setTextColor(0xFFFFFFFF)", ash)

        rrh = (TEMPLATES / "ColgramReadReceiptsHelper.java").read_text(encoding="utf-8").replace("\r\n", "\n")
        self.assertIn("MAX_CACHE_ENTRIES = 256;", rrh)
        self.assertIn("pruneGroupCacheIfNeeded(", rrh)
        self.assertIn("prunePrivateCacheIfNeeded(", rrh)

        qb = (TEMPLATES / "ColgramQuickBarView.java").read_text(encoding="utf-8").replace("\r\n", "\n")
        self.assertIn("Theme.applyTheme(target, false);", qb)
        self.assertNotIn("Theme.applyTheme(target, !currentlyDark);", qb)

        sheet = (TEMPLATES / "ColgramEditHistorySheet.java").read_text(encoding="utf-8").replace("\r\n", "\n")
        self.assertIn("ColgramThemePolicy.contrastInkOn(accentColor)", sheet)
        self.assertNotIn("Color.WHITE", sheet.split("if (rev.isRetrievable())", 1)[1].split("return card;", 1)[0])

        rsp_src = (SCRIPTS / "read_symbiosis_patches.py").read_text(encoding="utf-8").replace("\r\n", "\n")
        self.assertNotIn("if _raw_mc_read in _mc_norm:", rsp_src)
        self.assertNotIn("and _max_poison_old in _mc_norm:", rsp_src)
        self.assertNotIn("and _read_task_old in _mc_norm:", rsp_src)


if __name__ == "__main__":
    unittest.main()
