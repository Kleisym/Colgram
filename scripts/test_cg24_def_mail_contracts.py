#!/usr/bin/env python3
"""
CG24 WS-3 contract tests:
- Real zero-placebo Defender Bot + privacy locks + CrashGuard + BootJobService off-main-thread
- Flagship Colemailer multi-folder broadcast UI + opt-in Saved-Messages `!инструкция` commands
- Isolated 2-pass idempotency verification of `scripts/cg24_def_mail_patches.py`
"""

import os
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
TEMPLATES = ROOT / "scripts" / "templates"
TG_SRC = ROOT / "Telegram-Src"

sys.path.insert(0, str(ROOT / "scripts"))
import cg24_def_mail_patches  # noqa: E402


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8")


def _extract_method(source: str, signature_prefix: str) -> str:
    idx = source.find(signature_prefix)
    if idx < 0:
        raise AssertionError(f"Method not found: {signature_prefix}")
    brace = source.find("{", idx)
    depth = 0
    for pos in range(brace, len(source)):
        ch = source[pos]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return source[idx : pos + 1]
    raise AssertionError(f"Unclosed method: {signature_prefix}")


class Cg24DefenderAndMailerContractsTest(unittest.TestCase):
    def test_defender_core_zero_placebo_and_privacy_locks(self):
        src = _read(CORE / "ColgramSecurityDefender.java")
        # Hard regression locks
        self.assertIn("public static synchronized AuditReport runFullAuditAndHeal(", src)
        self.assertNotIn("ColgramConfig.setAutoUpdateEnabled(true)", src)
        self.assertNotIn("ColgramConfig.setCloakEnabled(true)", src)
        self.assertNotIn("ColgramConfig.setAutoHidePhoneEnabled(true)", src)
        for banned in (
            "io.sentry",
            "com.huawei.hms.push",
            "com.microsoft.appcenter",
            "com.google.android.gms.analytics",
            "READ_PHONE_STATE",
            "MANAGE_EXTERNAL_STORAGE",
        ):
            self.assertNotIn(banned, src)

        # Real checks replacing old stubs/duplicates
        for token in (
            "boolean allowAutoFix",
            "countWebViewTrackingFiles(",
            "countStaleOtaArtifacts(",
            "ColgramUpdater.isDownloadActive()",
            "PRAGMA quick_check(5)",
            "compactOwnDatabase()",
            "isStrictL3WhitelistDetected()",
            "probeSystemDpiLocalDnsAlive()",
            "repairStaleLoopbackProxyPrefs(",
            "NativeCrashSignal.isInstalled()",
            "countMissingScheduledJobs(",
            "ColgramConfig.isAlwaysOnlineEnabled()",
            "ColgramConfig.isContactSyncOptInEnabled()",
            "summarizeRecentCrashes(",
            "exportRedactedReport(",
            "ColgramNotificationCenter.notifyDefenderEvent(",
        ):
            self.assertIn(token, src, f"ColgramSecurityDefender.java missing {token}")

        # No placebo STATUS_SEALED when DPI is down and not recovered
        self.assertNotIn("Локальный DPI-транспорт ожидает запуска", src)

    def test_security_policy_crash_guard_and_boot_job_contracts(self):
        sp = _read(CORE / "ColgramSecurityPolicy.java")
        for token in (
            "STATUS_NEEDS_USER_ACTION = 3",
            "$1:<REDACTED_TOKEN>",
            "<REDACTED_BEARER>",
            "+<REDACTED_PHONE>",
            "<REDACTED_MTPROXY_SECRET>",
            "<REDACTED_COOKIE>",
            "<REDACTED_API_KEY>",
            "<REDACTED_EMAIL>",
            "<REDACTED_IP>",
            "Keep Android WebView UA strictly coherent",
            "buildCloakedWebViewUserAgent(",
            "buildWebViewSpoofJs(",
            "analyzeCrashLog(",
            "formatRedactedDiagnosticReport(",
        ):
            self.assertIn(token, sp)

        cg = _read(CORE / "ColgramCrashGuard.java")
        self.assertIn("MAX_REDACT_BYTES", cg)
        self.assertIn("summarizeRecentCrashes(", cg)
        self.assertIn("readTailRedacted(", cg)
        # Rotation must NOT delete .prev right after renameTo
        write_body = _extract_method(cg, "private static synchronized void write(")
        rename_idx = write_body.index("file.renameTo(keep);")
        self.assertNotIn("keep.delete();", write_body[rename_idx:])

        ncs = _read(CORE / "NativeCrashSignal.java")
        self.assertIn("static boolean isInstalled()", ncs)
        self.assertIn("installed = false;", ncs)

        bj = _read(CORE / "ColgramBootJobService.java")
        for token in (
            "ColgramDpiBypass.restartIfDeadAndWait(1500L)",
            "PROXY_REFRESH_JOB_ID",
            "DEFENDER_HEAL_JOB_ID",
            "ColgramDpiBypass.hasRecentRxWithin(180_000L)",
            "ColgramConfig.isDefenderBackgroundHealEnabled()",
            "BG_JOB_EXECUTOR.execute(",
        ):
            self.assertIn(token, bj)
        self.assertNotIn("bytesFromTarget()", bj)
        on_stop = _extract_method(bj, "public boolean onStopJob(")
        self.assertIn("ColgramProxyManager.cancelScheduledCatalogCheck()", on_stop)

    def test_defender_broadcast_and_plugins_ui_hygiene(self):
        defender_ui = _read(TEMPLATES / "ColgramDefenderActivity.java")
        self.assertNotIn("Toast.makeText", defender_ui)
        self.assertNotIn("import android.widget.Toast;", defender_ui)
        self.assertNotIn("AlertDialog.Builder", defender_ui)
        self.assertNotIn("EditTextBoldCursor", defender_ui)
        self.assertIn("private boolean safeExecute(Runnable task)", defender_ui)
        self.assertIn("RejectedExecutionException", defender_ui)
        self.assertIn("mainHandler.removeCallbacksAndMessages(null);", defender_ui)
        self.assertIn("finally {", defender_ui)
        self.assertEqual(1, defender_ui.count("executor.execute("))
        self.assertIn("pendingTrigger", defender_ui)
        self.assertIn("exportRedactedReport(", defender_ui)
        self.assertIn('runScanAsync("toggle-voip-p2p", true, false);', defender_ui)

        bc_ui = _read(TEMPLATES / "ColgramBroadcastActivity.java")
        self.assertIn("public ColgramBroadcastActivity()", bc_ui)
        self.assertIn("public ColgramBroadcastActivity(Bundle args)", bc_ui)
        self.assertIn("public static ColgramBroadcastActivity openForChat(", bc_ui)
        self.assertIn("public static ColgramBroadcastActivity openForFolder(", bc_ui)
        self.assertNotIn("Toast.makeText", bc_ui)
        self.assertNotIn("import android.widget.Toast;", bc_ui)
        self.assertNotIn("AlertDialog.Builder", bc_ui)
        self.assertNotIn("Colgram-Android", bc_ui)
        self.assertNotIn("ColgramGlobalOrbController", bc_ui)
        self.assertIn("private boolean safeExecute(Runnable task)", bc_ui)
        self.assertIn("RejectedExecutionException", bc_ui)
        self.assertIn("mainHandler.removeCallbacksAndMessages(null);", bc_ui)
        self.assertEqual(1, bc_ui.count("executor.execute("))
        self.assertIn("ColgramMenuChrome.setupTelegramSectionsList(", bc_ui)
        self.assertIn("ColgramConfig.isColemailerCommandsEnabled()", bc_ui)
        self.assertIn("Управление командами (!инструкция)", bc_ui)
        self.assertIn("getThemeDescriptions()", bc_ui)
        # CG25 flagship rich composer & 1-tap contextual setup locks
        for token in (
            "EditTextCaption",
            "new EmojiView(",
            "AnimatedEmojiSpan",
            "AnimatedEmojiSpan.TextViewEmojis",
            "QuoteSpan.putQuoteToEditable(",
            "CodeHighlighting.Span",
            "ChatActivity.fillActionModeMenu(",
            "setAllowTextEntitiesIntersection(true)",
            "Быстрая настройка: ",
            "Включить чат в рассылку",
            "Рассылать ТОЛЬКО в этот чат",
            "Исключить этот чат",
            "Выбрать ТОЛЬКО эту папку",
            "Включить папку в рассылку",
            "buildEditableSpannableFromEntities(",
        ):
            self.assertIn(token, bc_ui, f"ColgramBroadcastActivity.java missing {token}")

        antispam_ui = _read(TEMPLATES / "ColgramAntiSpamActivity.java")
        self.assertIn("boolean textUnchanged", antispam_ui)
        self.assertIn("camp.setEntities(", antispam_ui)

        plugins_ui = _read(TEMPLATES / "ColgramPluginsActivity.java")
        self.assertIn("new ColgramBroadcastActivity()", plugins_ui)
        self.assertNotIn("Toast.makeText", plugins_ui)
        self.assertEqual(1, plugins_ui.count("executor.execute("))

        if os.name == "nt":
            for name in (
                "ColgramDefenderActivity.java",
                "ColgramNativeColemailerBridge.java",
                "ColgramBroadcastActivity.java",
                "ColgramAntiSpamActivity.java",
                "ColgramPluginsActivity.java",
            ):
                raw = (TEMPLATES / name).read_bytes()
                self.assertGreater(raw.count(b"\r\n"), 0, f"{name} must use CRLF")
                self.assertEqual(0, raw.replace(b"\r\n", b"").count(b"\n"), f"{name} has bare LF")

    def test_colemailer_engine_and_bridge_contracts(self):
        eng = _read(CORE / "ColgramColemailerEngine.java")
        for banned in ("org.telegram.", "org.json.", "android."):
            self.assertNotIn(f"import {banned}", eng, f"ColgramColemailerEngine must stay pure Java (no {banned})")
        for token in (
            "SLOWMODE_WAIT_",
            "reserveBroadcastInFlight(",
            "rollbackClientSendAndRecordFailure(",
            "parseBangCommand(",
            "formatBangInstructionText()",
            "filterCandidates(",
            "recordDelivery(",
            "CAMPEX",
            "ColgramNotificationCenter.notifyColemailerEvent(",
            "public static final class TextEntity",
            "public static final class RenderedTemplate",
            "getEntitiesSnapshot()",
            "setEntities(List<TextEntity>",
            "serializeEntitiesJson(",
            "deserializeEntitiesJson(",
            "toBotApiEntitiesJson(",
            "renderBroadcastTemplateWithEntities(",
        ):
            self.assertIn(token, eng)

        bridge = _read(TEMPLATES / "ColgramNativeColemailerBridge.java")
        for token in (
            "mentionClearExecutor",
            "lastFolderSyncMsByAccount",
            "startFolderBroadcastRun(",
            "listAvailableFolders(",
            "resolveCampaignCandidates(",
            "tryHandleSelfSavedCommand(",
            "ColgramConfig.isColemailerCommandsEnabled()",
            "inBangCommandReply",
            "toTlMessageEntities(",
            "fromTlMessageEntities(",
            "TL_messageEntityCustomEmoji",
            "TL_messageEntityBlockquote",
            "TL_messageEntityPre",
            "TL_messageEntityTextUrl",
            "SendMessagesHelper.prepareSendingPhoto(",
            "SendMessagesHelper.prepareSendingVideo(",
            "SendMessagesHelper.prepareSendingDocuments(",
            "toBotApiEntitiesJson(",
            "renderBroadcastTemplateWithEntities(",
        ):
            self.assertIn(token, bridge)
        self.assertNotIn("SendMessagesHelper.prepareSendingDocument(", bridge, "Must use prepareSendingDocuments with captionEntities")
        bang_fn = _extract_method(bridge, "public static boolean tryHandleSelfSavedCommand(")
        self.assertIn("ColgramConfig.isColemailerCommandsEnabled()", bang_fn)
        self.assertIn("peerDialogId != selfId", bang_fn)
        self.assertIn("inBangCommandReply", bang_fn)
        auto_del = _extract_method(bridge, "private static void executeDmInstantAutoDelete(")
        self.assertIn("ColgramHookHandler.markForcePurged(dialogId, msgId)", auto_del)
        self.assertIn("NotificationCenter.messagesDeleted", auto_del)
        self.assertIn("220L", auto_del)

    def test_patch_module_two_pass_idempotency_isolated(self):
        real_send = TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java"
        real_chat = TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java"
        real_dialogs = TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java"
        has_tg_src = real_send.is_file() and real_chat.is_file() and real_dialogs.is_file()
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            target_send = tmp_path / "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java"
            target_chat = tmp_path / "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java"
            target_dialogs = tmp_path / "TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java"
            for t in (target_send, target_chat, target_dialogs):
                t.parent.mkdir(parents=True, exist_ok=True)
            if has_tg_src:
                shutil.copy2(real_send, target_send)
                shutil.copy2(real_chat, target_chat)
                shutil.copy2(real_dialogs, target_dialogs)
            else:
                with open(target_send, "w", encoding="utf-8", newline="") as fh:
                    fh.write(
                        "    public void sendMessage(SendMessageParams sendMessageParams) {\r\n"
                        "        if (sendMessageParams != null && sendMessageParams.message != null) {\r\n"
                        "            if (org.colgram.core.ColgramHookHandler.startsWithCommandPrefix(sendMessageParams.message)) {\r\n"
                        "                int replyId = sendMessageParams.replyToMsg != null ? sendMessageParams.replyToMsg.getId() : 0;\r\n"
                        "                long colgramReplySender = 0L;\r\n"
                        "                if (sendMessageParams.replyToMsg != null) {\r\n"
                        "                    colgramReplySender = sendMessageParams.replyToMsg.getSenderId();\r\n"
                        "                    if (colgramReplySender == 0L && sendMessageParams.replyToMsg.messageOwner != null\r\n"
                        "                            && sendMessageParams.replyToMsg.messageOwner.from_id != null) {\r\n"
                        "                        colgramReplySender = MessageObject.getPeerId(sendMessageParams.replyToMsg.messageOwner.from_id);\r\n"
                        "                    }\r\n"
                        "                }\r\n"
                        "                colgramRememberPendingReplyIfNeeded(sendMessageParams.peer, sendMessageParams.replyToMsg,\r\n"
                        "                        org.colgram.core.ColgramHookHandler.startsWithDotCommand(sendMessageParams.message));\r\n"
                        "                if (org.colgram.core.ColgramHookHandler.hookOnSendMessage(currentAccount, sendMessageParams.peer, replyId, sendMessageParams.message, colgramReplySender)) {\r\n"
                        "                    return;\r\n"
                        "                }\r\n"
                        "            } else if (colgramHasAnyPendingReply) {\r\n"
                        "                colgramRememberPendingReplyIfNeeded(sendMessageParams.peer, null, false);\r\n"
                        "            }\r\n"
                        "        }\r\n"
                        "    }\r\n"
                    )
                with open(target_chat, "w", encoding="utf-8", newline="") as fh:
                    fh.write(
                        "public class ChatActivity {\r\n"
                        "    private final static int colgram_post_buttons = 195;\r\n"
                        "    private ActionBarMenuItem.Item colgramPostButtonsItem;\r\n"
                        "    void onItem(int id) {\r\n"
                        "                } else if (id == colgram_post_buttons) {\r\n"
                        "                    colgramOpenPostButtonsSheet(null);\r\n"
                        "                }\r\n"
                        "    }\r\n"
                        "    void onShowSubMenu() {\r\n"
                        "                    // colgram-post-buttons-submenu-refresh\r\n"
                        "                    colgramUpdatePostButtonsHeaderItem();\r\n"
                        "    }\r\n"
                        "    void createMenu() {\r\n"
                        "            // colgram-post-buttons-header-item\r\n"
                        "            colgramPostButtonsItem = headerItem.lazilyAddSubItem(colgram_post_buttons, R.drawable.msg_mini_customize, \"Кнопки поста\");\r\n"
                        "            colgramUpdatePostButtonsHeaderItem();\r\n"
                        "    }\r\n"
                        "    // colgram-post-buttons-chat-helpers\r\n"
                        "    public void colgramUpdatePostButtonsHeaderItem() {}\r\n"
                        "}\r\n"
                    )
                with open(target_dialogs, "w", encoding="utf-8", newline="") as fh:
                    fh.write(
                        "public class DialogsActivity {\r\n"
                        "    void onTabLongClick() {\r\n"
                        "                            .addIf(!defaultTab, R.drawable.msg_delete, LocaleController.getString(R.string.FilterDeleteItem), true, () -> {\r\n"
                        "                                showDeleteAlert(dialogFilter);\r\n"
                        "                            })\r\n"
                        "    }\r\n"
                        "}\r\n"
                    )

            misses = []
            writes = [0]

            def eol_patch(filepath, old, new, desc=""):
                raw = Path(filepath).read_text(encoding="utf-8", errors="ignore")
                file_eol = "\r\n" if "\r\n" in raw else "\n"
                norm = raw.replace("\r\n", "\n")
                old_n = old.replace("\r\n", "\n")
                new_n = new.replace("\r\n", "\n")
                if new_n in norm:
                    return True
                if old_n in norm:
                    updated = norm.replace(old_n, new_n, 1)
                    with open(filepath, "w", encoding="utf-8", newline="") as fh:
                        fh.write(updated.replace("\n", file_eol))
                    writes[0] += 1
                    return True
                misses.append(desc)
                return False

            # Pass 1
            cg24_def_mail_patches.apply(str(tmp_path), None, eol_patch)
            self.assertEqual([], misses, f"Pass 1 misses: {misses}")
            p1_send = target_send.read_bytes()
            p1_chat = target_chat.read_bytes()
            p1_dialogs = target_dialogs.read_bytes()

            p1_send_txt = p1_send.decode("utf-8", errors="ignore")
            self.assertIn("ColgramNativeColemailerBridge.tryHandleSelfSavedCommand(", p1_send_txt)
            self.assertIn("sendMessageParams.entities", p1_send_txt)
            self.assertIn("startsWithCommandPrefix(sendMessageParams.message)", p1_send_txt)
            self.assertIn("startsWithDotCommand(sendMessageParams.message)", p1_send_txt)

            p1_chat_txt = p1_chat.decode("utf-8", errors="ignore")
            for token in (
                "colgram_broadcast_config = 196;",
                "ActionBarMenuItem.Item colgramBroadcastItem;",
                "colgramOpenBroadcastForCurrentChat();",
                "// colgram-broadcast-submenu-refresh",
                "colgramUpdateBroadcastHeaderItem();",
                "// colgram-broadcast-header-item",
                "// colgram-broadcast-chat-helpers",
                "org.colgram.core.ColgramConfig.isBroadcasterEnabled()",
                "ColgramBroadcastActivity.openForChat(dialog_id, title)",
                "// colgram-post-buttons-chat-helpers",
                "// colgram-post-buttons-header-item",
                "// colgram-post-buttons-submenu-refresh",
            ):
                self.assertIn(token, p1_chat_txt, f"Patched ChatActivity missing {token}")

            p1_dialogs_txt = p1_dialogs.decode("utf-8", errors="ignore")
            for token in (
                "// colgram-broadcast-folder-tab-menu",
                "org.colgram.core.ColgramConfig.isBroadcasterEnabled()",
                "Настроить рассылку на папку",
                "ColgramBroadcastActivity.openForFolder(dialogFilter.id, dialogFilter.name)",
                "new ColgramBroadcastActivity()",
            ):
                self.assertIn(token, p1_dialogs_txt, f"Patched DialogsActivity missing {token}")
            self.assertLess(
                p1_dialogs_txt.index("// colgram-broadcast-folder-tab-menu"),
                p1_dialogs_txt.index("R.string.FilterDeleteItem"),
                "Broadcast menu items must sit immediately before red Delete item",
            )

            # Pass 2 (plus post_buttons_patches coexistence check on ChatActivity when Telegram-Src is present!)
            writes_before_p2 = writes[0]
            if has_tg_src:
                import post_buttons_patches  # noqa: E402
                post_buttons_patches._patch_chat_activity(str(tmp_path), eol_patch)
            cg24_def_mail_patches.apply(str(tmp_path), None, eol_patch)
            self.assertEqual([], misses, f"Pass 2 misses: {misses}")
            self.assertEqual(writes_before_p2, writes[0], "Pass 2 must not rewrite already-patched files")
            self.assertEqual(p1_send, target_send.read_bytes(), "SendMessagesHelper Pass 2 must be byte-identical")
            self.assertEqual(p1_chat, target_chat.read_bytes(), "ChatActivity Pass 2 must be byte-identical")
            self.assertEqual(p1_dialogs, target_dialogs.read_bytes(), "DialogsActivity Pass 2 must be byte-identical")

    def test_mirrors_byte_identical_when_telegram_src_present(self):
        if not (TG_SRC / "TMessagesProj").is_dir():
            return
        pairs = [
            (CORE / "ColgramSecurityDefender.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramSecurityDefender.java"),
            (CORE / "ColgramSecurityPolicy.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramSecurityPolicy.java"),
            (CORE / "ColgramCrashGuard.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramCrashGuard.java"),
            (CORE / "NativeCrashSignal.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/NativeCrashSignal.java"),
            (CORE / "ColgramBootJobService.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramBootJobService.java"),
            (CORE / "ColgramColemailerEngine.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramColemailerEngine.java"),
            (TEMPLATES / "ColgramDefenderActivity.java", TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ColgramDefenderActivity.java"),
            (TEMPLATES / "ColgramNativeColemailerBridge.java", TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/ColgramNativeColemailerBridge.java"),
            (TEMPLATES / "ColgramBroadcastActivity.java", TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ColgramBroadcastActivity.java"),
            (TEMPLATES / "ColgramPluginsActivity.java", TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ColgramPluginsActivity.java"),
        ]
        for a, b in pairs:
            self.assertTrue(b.is_file(), f"Missing mirror: {b}")
            self.assertEqual(a.read_bytes(), b.read_bytes(), f"Mirror mismatch: {a.name}")


if __name__ == "__main__":
    unittest.main()
