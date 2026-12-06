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
        self.assertIn("installed = true;", ncs)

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
        self.assertNotIn("Toast.makeText", bc_ui)
        self.assertNotIn("import android.widget.Toast;", bc_ui)
        self.assertNotIn("AlertDialog.Builder", bc_ui)
        self.assertNotIn("Colgram-Android", bc_ui)
        self.assertIn("private boolean safeExecute(Runnable task)", bc_ui)
        self.assertIn("RejectedExecutionException", bc_ui)
        self.assertIn("mainHandler.removeCallbacksAndMessages(null);", bc_ui)
        self.assertEqual(1, bc_ui.count("executor.execute("))
        self.assertIn("ColgramMenuChrome.setupTelegramSectionsList(", bc_ui)
        self.assertIn("ColgramConfig.isColemailerCommandsEnabled()", bc_ui)
        self.assertIn("Управление командами (!инструкция)", bc_ui)
        self.assertIn("getThemeDescriptions()", bc_ui)

        plugins_ui = _read(TEMPLATES / "ColgramPluginsActivity.java")
        self.assertIn("new ColgramBroadcastActivity()", plugins_ui)
        self.assertNotIn("Toast.makeText", plugins_ui)
        self.assertEqual(1, plugins_ui.count("executor.execute("))

        if os.name == "nt":
            for name in (
                "ColgramDefenderActivity.java",
                "ColgramNativeColemailerBridge.java",
                "ColgramBroadcastActivity.java",
                "ColgramPluginsActivity.java",
            ):
                raw = (TEMPLATES / name).read_bytes()
                self.assertGreater(raw.count(b"\r\n"), 0, f"{name} must use CRLF")
                self.assertEqual(0, raw.replace(b"\r\n", b"").count(b"\n"), f"{name} has bare LF")

    def test_colemailer_engine_and_bridge_contracts(self):
        eng = _read(CORE / "ColgramColemailerEngine.java")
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
        ):
            self.assertIn(token, bridge)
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
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            target = tmp_path / "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java"
            target.parent.mkdir(parents=True, exist_ok=True)
            if real_send.is_file():
                shutil.copy2(real_send, target)
            else:
                with open(target, "w", encoding="utf-8", newline="") as fh:
                    fh.write(
                        "    public void sendMessage(SendMessageParams sendMessageParams) {\r\n"
                        "        if (sendMessageParams != null && sendMessageParams.message != null) {\r\n"
                        "            if (org.colgram.core.ColgramHookHandler.startsWithCommandPrefix(sendMessageParams.message)) {\r\n"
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
            pass1 = target.read_bytes()
            pass1_txt = pass1.decode("utf-8", errors="ignore")
            self.assertIn("ColgramNativeColemailerBridge.tryHandleSelfSavedCommand(", pass1_txt)
            self.assertIn("startsWithCommandPrefix(sendMessageParams.message)", pass1_txt)
            self.assertIn("startsWithDotCommand(sendMessageParams.message)", pass1_txt)

            # Pass 2: 0 misses, 0 rewrites, byte-identical
            writes_before_p2 = writes[0]
            cg24_def_mail_patches.apply(str(tmp_path), None, eol_patch)
            self.assertEqual([], misses, f"Pass 2 misses: {misses}")
            self.assertEqual(writes_before_p2, writes[0], "Pass 2 must not rewrite already-patched file")
            self.assertEqual(pass1, target.read_bytes(), "Pass 2 must be byte-identical to Pass 1")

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
