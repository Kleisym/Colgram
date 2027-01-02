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
            "return isGhostOnlineEnabled()",
        ):
            self.assertIn(sym, cfg)

        hh = (CORE / "ColgramHookHandler.java").read_text(encoding="utf-8")
        self.assertEqual(4, hh.count("THREAD_PRIORITY_BACKGROUND"))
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
        self.assertIn("public static String stripLeadingQuotePrefix(String text, int leadingBlockquoteEnd)", drp)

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
        tg13_rsp_optional = (
            "TMessagesProj/src/main/java/org/telegram/ui/Cells/ChatMessageTransitionParams.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Cells/ChatMessageAccessibilityNodeProvider.java",
        )
        extra_rsp_rels = extra_rsp_rels + tuple(r for r in tg13_rsp_optional if (TG_SRC / r).is_file())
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
                if (
                    label == "MessagesController.deleteMessages pass colgramTargetMuted to hookShouldPreventDeleteBatch"
                    and "hookShouldPreventDeleteBatch(currentAccount, targetDid, freshKeep, colgramTargetMuted);" in norm
                ):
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

            trans_rel = "TMessagesProj/src/main/java/org/telegram/ui/Cells/ChatMessageTransitionParams.java"
            a11y_rel = "TMessagesProj/src/main/java/org/telegram/ui/Cells/ChatMessageAccessibilityNodeProvider.java"
            if trans_rel in snap1:
                self.assertIn("isOutboxMessageRead(", snap1[trans_rel].decode("utf-8"))
            else:
                self.assertIn(
                    "isOutboxMessageRead(",
                    snap1["TMessagesProj/src/main/java/org/telegram/ui/Cells/ChatMessageCell.java"].decode("utf-8"),
                )
            if a11y_rel in snap1:
                self.assertEqual(2, snap1[a11y_rel].decode("utf-8").count("isOutboxMessageRead("))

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
            self.assertIn("peekLiveMediaSnapshot(currentAccount, did, colgramEditMsg.id)", mc)
            self.assertIn("getPathToAttach(ps, false)", mc)
            self.assertIn("getPathToAttach(ps, true)", mc)
            self.assertIn("colgramTriggerHotMediaPrefetch(", mc)
            self.assertIn("colgramEditMsg.from_id.user_id == clientUserId", mc)
            self.assertIn("// Colgram S2: overflow-only folder pins", mc)
            self.assertIn("// Colgram S2: clear local pin on server success", mc)
            self.assertIn("// Colgram S4: durable retry queue across >1.5s reconnect gaps", mc)
            self.assertIn("ColgramLocalReadStore.clearDialog(ApplicationLoader.applicationContext, currentAccount, did);", mc)
            self.assertIn("(chat.kicked || chat instanceof TLRPC.TL_channelForbidden)", mc)
            # MF-1b / CG71 Observed Last Seen hooks in MessagesController & LocaleController
            self.assertGreaterEqual(
                mc.count("ColgramObservedPresenceStore.recordObservedActivity(")
                + mc.count("ColgramPresenceMonitorEngine.dispatchObservedWithVipAlert("),
                7,
            )
            lc = snap1["TMessagesProj/src/main/java/org/telegram/messenger/LocaleController.java"].decode("utf-8")
            self.assertIn("ColgramConfig.isObservedLastSeenEnabled()", lc)
            self.assertIn("ColgramObservedPresenceStore.isHiddenStatus(user.status.expires)", lc)
            self.assertIn("ColgramObservedPresenceStore.getObservedLastSeenSec(", lc)
            self.assertIn("ColgramObservedPresenceStore.formatObservedSuffix(", lc)

            ms = snap1["TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java"].decode("utf-8")
            self.assertIn("hookShouldPreventDeleteBatch(", ms)
            self.assertIn("isDialogMuted(dialogId, 0)", ms)
            self.assertIn("isDialogMuted(resolvedDid, 0)", ms)
            self.assertIn("// colgram-cg28-allow-manual-clear", ms)
            self.assertIn("unmarkDialogDeleted(currentAccount, did)", ms)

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
            self.assertGreaterEqual(chat.count("ColgramDeletedReplyPolicy.formatReplyBarTitle("), 2)
            self.assertIn("} else if (user != null) {", chat)
            self.assertIn("ColgramDeletedReplyPolicy.stripLeadingQuotePrefix(colgramRawPreview, colgramLeadBqEnd)", chat)
            self.assertIn("boolean colgramKeepActiveReply = false;", chat)
            self.assertIn("showFieldPanelForReplyQuote(replyingMessageObject, replyingQuote);", chat)
            self.assertIn("showFieldPanelForReply(replyingMessageObject);", chat)
            self.assertIn("shouldPreserveDeletedForDialog(dialog_id, getMessagesController().isDialogMuted(dialog_id, 0))", chat)
            self.assertIn("// colgram-cg28-history-cleared-passthrough", chat)

            smh = snap1["TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java"].decode("utf-8")
            self.assertIn("colgramBuildDeletedReplyPayload(", smh)
            self.assertIn("TL_messageEntityBlockquote", smh)
            self.assertIn("TL_inputMessageEntityMentionName", smh)
            # CG25 Bug 4A-4C & 4F locks
            self.assertIn("deletedMsg.messageOwner.post", smh)
            self.assertIn("deletedMsg.isOutOwner() ? getUserConfig().getClientUserId() : deletedMsg.getDialogId()", smh)
            self.assertIn("TLRPC.TL_inputUser selfInput = new TLRPC.TL_inputUser();", smh)
            self.assertIn("inUser instanceof TLRPC.TL_inputUser && inUser.access_hash != 0L", smh)
            self.assertIn("inUser instanceof TLRPC.TL_inputUserFromMessage", smh)
            self.assertIn("colgramFindLeadingBlockquoteEnd(deletedMsg)", smh)
            self.assertIn("ColgramDeletedReplyPolicy.stripLeadingQuotePrefix(rawText, leadingBqEnd)", smh)
            self.assertIn("MessageObject colgramSafeTop = (replyToTopMsg != null", smh)
            self.assertIn("boolean colgramSkipDuplicateAlbumQuote = false;", smh)
            self.assertIn("replyToMsg = colgramSafeTop;", smh)
            self.assertIn("sendMessageParams.replyToMsg = colgramSafeTop;", smh)
            # M1 + S7/4F locks in SendMessagesHelper
            self.assertIn("getMessagesController().colgramSnapshotLiveMessageMedia(colgramEditDid, newMsg);", smh)
            self.assertNotIn("SendMessageParams.of(comp.fullText, peer, replyToTopMsg, replyToTopMsg", smh)
            self.assertIn("SendMessageParams.of(comp.fullText, peer, colgramSafeTop, colgramSafeTop, null, false, quoteEnts", smh)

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
        self.assertIn("DATABASE_VERSION = 10;", db)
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
        self.assertEqual(4, hh.count("THREAD_PRIORITY_BACKGROUND"))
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

    def test_cg25_deleted_reply_pristine_and_upgrade_two_pass_idempotency(self) -> None:
        import subprocess
        import cg24_sync_auth_patches as cg24_sync

        def _make_patcher(misses: list, rewrites: list):
            def _eol_patch(path: str, old: str, new: str, label: str) -> bool:
                p = Path(path)
                raw = p.read_bytes()
                use_crlf = b"\r\n" in raw
                norm = raw.decode("utf-8", errors="ignore").replace("\r\n", "\n")
                old_norm = old.replace("\r\n", "\n")
                new_norm = new.replace("\r\n", "\n")
                if new_norm in norm:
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
                if use_crlf:
                    updated = updated.replace("\n", "\r\n")
                p.write_bytes(updated.encode("utf-8"))
                rewrites.append(f"{label} ({p.name})")
                return True

            return _eol_patch

        # 1) Always-run synthetic pristine (f2908b14 + 010) 2-pass idempotency test (Linux + Windows CI)
        pristine_chat = (
            "                } else if (name == null && messageObjectToReply.isFromUser()) {\n"
            "                    if (messageObjectToReply.messageOwner.from_id.channel_id != 0) {\n"
            "                        TLRPC.Chat chat = getMessagesController().getChat(messageObjectToReply.messageOwner.from_id.channel_id);\n"
            "                        if (chat == null) {\n"
            "                            return;\n"
            "                        }\n"
            '                        name = new SpannableStringBuilder(ChatObject.isChannelAndNotMegaGroup(chat) ? MessageObject.channelSpan() : MessageObject.groupSpan()).append(" ").append(chat.title);\n'
            "                    } else {\n"
            "                        TLRPC.User user = getMessagesController().getUser(messageObjectToReply.messageOwner.from_id.user_id);\n"
            "                        if (user == null) {\n"
            "                            return;\n"
            "                        }\n"
            "                        name = UserObject.getUserName(user);\n"
            "                    }\n"
            "                } else if (name == null) {\n"
            "                    TLRPC.Chat chat = null;\n"
            "                    TLRPC.User user = null;\n"
            "                    if (ChatObject.isChannel(currentChat) && currentChat.megagroup && messageObjectToReply.isForwardedChannelPost()) {\n"
            "                        chat = getMessagesController().getChat(messageObjectToReply.messageOwner.fwd_from.from_id.channel_id);\n"
            "                    } else {\n"
            "                        final long did = messageObjectToReply.getSenderId();\n"
            "                        if (did < 0) {\n"
            "                            chat = getMessagesController().getChat(-did);\n"
            "                        } else {\n"
            "                            user = getMessagesController().getUser(did);\n"
            "                        }\n"
            "                    }\n"
            "                    if (chat == null && user == null) {\n"
            "                        return;\n"
            "                    }\n"
            "                    if (chat != null) {\n"
            '                        name = new SpannableStringBuilder(ChatObject.isChannelAndNotMegaGroup(chat) ? MessageObject.channelSpan() : MessageObject.groupSpan()).append(" ").append(chat.title);\n'
            "                    } else {\n"
            "                        name = UserObject.getUserName(user);\n"
            "                    }\n"
            "                }\n"
            "                } else if (quote != null && !quote.todo && !quote.poll) {\n"
            "                    replyIconImageView.setImageResource(R.drawable.filled_reply_quote);\n"
            '                    nameText = AndroidUtilities.replaceCharSequence("%s", LocaleController.getString(R.string.ReplyToQuote), name == null ? "" : name);\n'
            "                } else {\n"
            "                    if (messagePreviewParams == null || messagePreviewParams.hasSecretMessages || isQuickRepliesOrWelcomeMessagesMode()) {\n"
            "                        replyIconImageView.setImageResource(R.drawable.ic_ab_reply);\n"
            "                    } else {\n"
            "                        replyIconImageView.setImageResource(R.drawable.filled_reply_settings);\n"
            "                    }\n\n"
            "                    if (messageObjectToReply != null && messageObjectToReply.isEphemeral()) {\n"
            "                        final ColoredImageSpan coloredImageSpan = new ColoredImageSpan(R.drawable.mini_ephemeral_hidden_14);\n"
            "                        coloredImageSpan.setColorKey(Theme.key_chat_replyPanelName);\n"
            "                        SpannableStringBuilder ssb = new SpannableStringBuilder();\n"
            '                        ssb.append("* ");\n'
            '                        ssb.append(name == null ? LocaleController.formatString(R.string.ReplyTo, "") : name);\n'
            "                        ssb.setSpan(coloredImageSpan, 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);\n"
            "                        nameText = ssb;\n"
            "                    } else {\n"
            '                        nameText = AndroidUtilities.replaceCharSequence("%s", LocaleController.getString(R.string.ReplyTo), name == null ? "" : name);\n'
            "                    }\n"
            "                }\n"
            "                } else if (messageObjectToReply.messageText != null || messageObjectToReply.caption != null) {\n"
            "                    CharSequence mess = new SpannableStringBuilder(messageObjectToReply.caption != null ? messageObjectToReply.caption : messageObjectToReply.messageText);\n"
            "                    mess = FormattedDateSpan.restoreFormatedDateEntities(mess);\n"
            "                    sourceText = mess;\n"
            "                    if (mess.length() > 150) {\n"
            "                        mess = mess.subSequence(0, 150);\n"
            "                    }\n"
            "                    mess = AndroidUtilities.replaceNewLines(mess);\n"
            "                    mess = Emoji.replaceEmoji(mess, replyObjectTextView.getPaint().getFontMetricsInt(), false);\n"
            "                    if (messageObjectToReply.messageOwner != null && messageObjectToReply.messageOwner.entities != null) {\n"
            "                        mess = MessageObject.replaceAnimatedEmoji(mess, messageObjectToReply.messageOwner.entities, replyObjectTextView.getPaint().getFontMetricsInt());\n"
            "                    }\n"
            "                    replyObjectText = mess;\n"
            "                }\n"
            "                for (Integer messageId : preserveIds) {\n"
            "                    if (replyingMessageObject != null && replyingMessageObject.getId() == messageId) {\n"
            "                        replyingMessageObject = null;\n"
            "                        replyingQuote = null;\n"
            "                        fallbackFieldPanel();\n"
            "                    }\n"
            "                    if (editingMessageObject != null && editingMessageObject.getId() == messageId) {\n"
            "                        hideFieldPanel(true);\n"
            "                    }\n"
            "                    for (int sIdx = 0; sIdx <= 1; sIdx++) {\n"
            "                        if (selectedMessagesIds[sIdx].indexOfKey(messageId) >= 0) {\n"
            "                            selectedMessagesIds[sIdx].remove(messageId);\n"
            "                            selectedMessagesCanCopyIds[sIdx].remove(messageId);\n"
            "                            selectedMessagesCanStarIds[sIdx].remove(messageId);\n"
            "                            selectionTouched = true;\n"
            "                        }\n"
            "                    }\n"
            "                    // CRITICAL: Check if this message actually belongs to the open chat BEFORE marking dialog_id deleted!\n"
            "                    // Otherwise remote private-chat deletes (channelId == 0) poison unrelated open chats!\n"
            "                    if (retained == null || retained.deleted) {\n"
            "                        continue;\n"
            "                    }\n"
            "                    org.colgram.core.ColgramHookHandler.hookShouldPreventDelete(retained.getDialogId(), messageId);\n"
            "                    if (retained.getDialogId() != dialog_id) {\n"
            "                        org.colgram.core.ColgramHookHandler.hookShouldPreventDelete(dialog_id, messageId);\n"
            "                    }\n"
            "                }\n"
        )
        pristine_smh = (
            "public class SendMessagesHelper {\n"
            "    public void sendMessage(SendMessageParams sendMessageParams) {\n"
            "        if (replyQuote != null && replyQuote.message != null && replyToMsg != null) {\n"
            "            replyToMsg = replyQuote.message;\n"
            "        }\n"
            "    }\n"
            "}\n"
        )

        with tempfile.TemporaryDirectory() as tmp:
            tmp_repo = Path(tmp) / "pristine"
            chat_f = tmp_repo / "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java"
            smh_f = tmp_repo / "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java"
            chat_f.parent.mkdir(parents=True, exist_ok=True)
            smh_f.parent.mkdir(parents=True, exist_ok=True)
            chat_f.write_text(pristine_chat, encoding="utf-8")
            smh_f.write_text(pristine_smh, encoding="utf-8")

            m1, r1 = [], []
            cg24_sync._patch_deleted_reply(str(tmp_repo), _make_patcher(m1, r1))
            self.assertEqual([], m1, f"Synthetic pristine Pass 1 misses: {m1}")
            self.assertGreaterEqual(len(r1), 6)
            snap_chat = chat_f.read_bytes()
            snap_smh = smh_f.read_bytes()

            m2, r2 = [], []
            cg24_sync._patch_deleted_reply(str(tmp_repo), _make_patcher(m2, r2))
            self.assertEqual([], m2, f"Synthetic pristine Pass 2 misses: {m2}")
            self.assertEqual([], r2, f"Synthetic pristine Pass 2 rewrites: {r2}")
            self.assertEqual(snap_chat, chat_f.read_bytes())
            self.assertEqual(snap_smh, smh_f.read_bytes())

        # 2) Real git pinned upstream copies when Telegram-Src git checkout is present
        if (TG_SRC / "TMessagesProj").is_dir() and (TG_SRC / ".git").exists():
            import json as _json
            _pinned_commit = _json.loads((ROOT / "config" / "telegram-native.json").read_text(encoding="utf-8"))["telegram_commit"]
            with tempfile.TemporaryDirectory() as tmp:
                tmp_repo = Path(tmp) / _pinned_commit[:8]
                for rel in (
                    "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
                    "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java",
                ):
                    raw_bytes = subprocess.check_output(
                        ["git", "-C", str(TG_SRC), "show", f"{_pinned_commit}:{rel}"]
                    )
                    dst = tmp_repo / rel
                    dst.parent.mkdir(parents=True, exist_ok=True)
                    dst.write_bytes(raw_bytes)
                m1, r1 = [], []
                cg24_sync._patch_deleted_reply(str(tmp_repo), _make_patcher(m1, r1))
                self.assertEqual([], m1, f"Real {_pinned_commit[:8]} Pass 1 misses: {m1}")
                self.assertGreaterEqual(len(r1), 5)
                snap = {
                    rel: (tmp_repo / rel).read_bytes()
                    for rel in (
                        "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
                        "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java",
                    )
                }
                m2, r2 = [], []
                cg24_sync._patch_deleted_reply(str(tmp_repo), _make_patcher(m2, r2))
                self.assertEqual([], m2, f"Real {_pinned_commit[:8]} Pass 2 misses: {m2}")
                self.assertEqual([], r2, f"Real {_pinned_commit[:8]} Pass 2 rewrites: {r2}")
                for rel, b in snap.items():
                    self.assertEqual(b, (tmp_repo / rel).read_bytes(), f"Real {_pinned_commit[:8]} drift on {rel}")


if __name__ == "__main__":
    unittest.main()
