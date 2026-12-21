"""CG45 TGNet, News-to-Channel, Updates & Fake-TLS framing contract tests.

Covers all verified root causes without modifying Telegram-Src in-place during tests:
1. EOL purity (pure LF on Python patchers/tests; CRLF on apply-patches.py and ColgramNewsFeedActivity.java
   when running on Windows, guarded with `if os.name == "nt":`) and py_compile checks.
2. Finding R2 + #1505 B1: colgram-instant-rpc thread confinement (getHistory/getPeerDialogs/getReplies/
   getFullUser/getFullChannel/forward/reaction/vote/poll/media/secret returned to Utilities.stageQueue while
   keeping fast outbound wakeup + safe sendMessage/editMessage/pollAnswer/botCallback executor), synchronized
   lastServerQueryTime writes (`// colgram-cg44-sync-query-time-write`), non-blocking loadFullChat read-max
   (`// colgram-cg45-loadfullchat-async-read-max`), and unjoined channel `createDialog = false` + non-blocking
   channelPts check (`// colgram-cg45-unjoined-no-dialog-pts`, #1505 A1).
3. Finding R3 + #1505 A2: LOAD_AROUND_MESSAGE (`max_id != 0`) never triggers duplicate top_message reload,
   and `loadingMessagesFailed` is emitted at most once via `AtomicBoolean colgramFailureEmitted`.
4. Finding U3 + #1505 A1/A2/B2: ChatActivity does not block `firstLoadMessages()` behind `waitingForGetDifference`,
   hydrates `currentChat` async from `dialogs_dict` without UI-thread `CountDownLatch.await()`, ignores pending
   `MODE_SCHEDULED` (`!waitingForLoad.contains(0)`) in `LOAD_AROUND` cache-miss fallback, preserves retry/progress
   across transient `!isCache` empty slices, removes global Main-DC socket reaping from `colgramNineSecRunnable`,
   and ColgramNewsFeedActivity deprioritizes/cancels News media on `onPause()` and `openChannelPost()`.
5. Finding U1: min-channel `getChatSync(chat.id)` lookup, fixed `needGetChannelsDiff` first-channel additions +
   untracked diff dispatch, `processChannelsUpdatesQueue` `channelPts == 0` recovery, responsive `shortPollChannels`.
6. Finding R6: ConnectionSocket.cpp partial fake-TLS record tail tracking (`ColgramPendingTlsRecord`) prevents
   mid-record split headers across `EPOLLOUT`.
7. Real `javac --syntax` check and fresh-CI 2-pass convergence across `--no-koliti` and `--koliti`.
"""
from __future__ import annotations

import importlib.util
import os
import py_compile
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
TG_SRC = ROOT / "Telegram-Src"
NEWS_TEMPLATE = SCRIPTS / "templates" / "ColgramNewsFeedActivity.java"

PATCHED_RELS = (
    "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/MediaDataController.java",
    "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java",
    "TMessagesProj/jni/tgnet/ConnectionsManager.cpp",
    "TMessagesProj/jni/tgnet/Connection.cpp",
    "TMessagesProj/jni/tgnet/ConnectionSocket.cpp",
)


def _read_norm(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


def _extract_method(source: str, signature_prefix: str) -> str:
    idx = source.find(signature_prefix)
    if idx < 0:
        raise AssertionError(f"Method not found: {signature_prefix}")
    brace_open = source.find("{", idx)
    if brace_open < 0:
        raise AssertionError(f"Opening brace not found for: {signature_prefix}")
    depth = 0
    for pos in range(brace_open, len(source)):
        ch = source[pos]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return source[idx : pos + 1]
    raise AssertionError(f"Unclosed braces for method: {signature_prefix}")


def _load_apply_patches():
    if str(SCRIPTS) not in sys.path:
        sys.path.insert(0, str(SCRIPTS))
    spec = importlib.util.spec_from_file_location("apply_patches_cg45", SCRIPTS / "apply-patches.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def _assert_uniform_eol(tc: unittest.TestCase, path: Path, expect_crlf: bool) -> None:
    raw = path.read_bytes()
    crlf = raw.count(b"\r\n")
    lf_only = raw.count(b"\n") - crlf
    tc.assertTrue(crlf == 0 or lf_only == 0, f"Mixed EOL in {path.name}: crlf={crlf}, lf_only={lf_only}")
    if expect_crlf:
        if os.name == "nt":
            tc.assertGreater(crlf, 0, f"{path.name} must use CRLF on Windows")
            tc.assertEqual(0, lf_only, f"{path.name} must not have bare LF on Windows")
    else:
        tc.assertEqual(0, crlf, f"{path.name} must be pure LF (0 CR)")


class Cg45TgnetNewsContractsTest(unittest.TestCase):
    def test_01_eol_purity_and_py_compile(self) -> None:
        pure_lf_scripts = (
            SCRIPTS / "cg36_chatload_patches.py",
            SCRIPTS / "bypass_bg_patches.py",
            SCRIPTS / "test_cg44_tgnet_speed_contracts.py",
            SCRIPTS / "test_cg45_tgnet_news_contracts.py",
        )
        for path in pure_lf_scripts:
            self.assertTrue(path.is_file(), f"Missing script: {path}")
            _assert_uniform_eol(self, path, expect_crlf=False)
            py_compile.compile(str(path), doraise=True)

        ap_path = SCRIPTS / "apply-patches.py"
        _assert_uniform_eol(self, ap_path, expect_crlf=True)
        py_compile.compile(str(ap_path), doraise=True)

        self.assertTrue(NEWS_TEMPLATE.is_file(), f"Missing template: {NEWS_TEMPLATE}")
        _assert_uniform_eol(self, NEWS_TEMPLATE, expect_crlf=True)

    def test_02_live_temp_two_pass_idempotency_contracts_and_syntax(self) -> None:
        if not (TG_SRC / "TMessagesProj").is_dir():
            self.skipTest("Telegram-Src checkout not present")
        ap = _load_apply_patches()
        import bypass_bg_patches
        import cg36_chatload_patches

        copied_names = {Path(rel).name for rel in PATCHED_RELS}
        with tempfile.TemporaryDirectory(prefix="cg45_tgnet_live_") as tmp:
            work = Path(tmp)
            for rel in PATCHED_RELS:
                src = TG_SRC / rel
                self.assertTrue(src.is_file(), f"Missing Telegram-Src file: {src}")
                dst = work / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(src, dst)

            news_dst = work / "TMessagesProj/src/main/java/org/telegram/ui/ColgramNewsFeedActivity.java"
            news_dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(NEWS_TEMPLATE, news_dst)

            def _run_pipeline() -> tuple[bool, bool, list[str]]:
                ap.PATCH_MISSES.clear()
                ap.inject_performance_patches(str(work))
                ap.inject_turbo_messaging_patches(str(work))
                bypass_bg_patches.apply(str(work), ap.patch_file, ap._patch_file_eol)
                cg36_changed = cg36_chatload_patches.apply(str(work), eol_patch_fn=ap._patch_file_eol)
                cg36_post_changed = cg36_chatload_patches.apply_post_cg29(str(work), eol_patch_fn=ap._patch_file_eol)
                bypass_bg_patches.apply_post_cg35(str(work), ap.patch_file, ap._patch_file_eol)
                ap.inject_cg42_tgnet_chatload_patches(str(work))
                relevant_misses = [m for m in ap.PATCH_MISSES if any(n in m for n in copied_names)]
                return cg36_changed, cg36_post_changed, relevant_misses

            _, _, misses_p1 = _run_pipeline()
            self.assertEqual([], misses_p1, f"Pass 1 unexpected misses: {misses_p1}")
            snap1 = {rel: (work / rel).read_bytes() for rel in PATCHED_RELS}

            cg36_p2, post_p2, misses_p2 = _run_pipeline()
            self.assertFalse(cg36_p2, "Pass 2 cg36_chatload_patches.apply() must be strict no-op")
            self.assertFalse(post_p2, "Pass 2 cg36_chatload_patches.apply_post_cg29() must be strict no-op")
            self.assertEqual([], misses_p2, f"Pass 2 unexpected misses: {misses_p2}")
            for rel in PATCHED_RELS:
                raw = (work / rel).read_bytes()
                self.assertEqual(raw, snap1[rel], f"Pass 2 byte drift in {rel}")
                crlf = raw.count(b"\r\n")
                bare_lf = raw.count(b"\n") - crlf
                self.assertTrue(crlf == 0 or bare_lf == 0, f"Mixed EOL in patched {rel}")

            # 1. Finding R2: ConnectionsManager outbound instant wake stays intact while unsafe callbacks return to stageQueue
            cm = _read_norm(work / "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java")
            self.assertIn("// colgram-cg45-safe-instant-callback-helper", cm)
            self.assertIn("// colgram-cg45-safe-instant-dispatch", cm)
            self.assertIn("// colgram-cg57-stagequeue-callback-safety", cm)
            safe_cb = _extract_method(cm, "private static boolean colgramIsSafeInstantCallbackRequest(TLObject object)")
            self.assertIn("return false;", safe_cb)
            for forbidden_off_stagequeue in (
                "TLRPC.TL_messages_sendMessage",
                "TLRPC.TL_messages_editMessage",
                "TLRPC.TL_messages_addPollAnswer",
                "TLRPC.TL_messages_deletePollAnswer",
                "TLRPC.TL_messages_getBotCallbackAnswer",
                "TLRPC.TL_messages_getHistory",
                "TLRPC.TL_messages_getPeerDialogs",
                "TLRPC.TL_messages_getReplies",
                "TLRPC.TL_users_getFullUser",
                "TLRPC.TL_channels_getFullChannel",
                "TLRPC.TL_messages_forwardMessages",
                "TLRPC.TL_messages_sendReaction",
                "TLRPC.TL_messages_sendInlineBotResult",
                "TLRPC.TL_messages_sendVote",
                "TLRPC.TL_messages_toggleTodoCompleted",
                "TLRPC.TL_messages_sendMedia",
                "TLRPC.TL_messages_sendMultiMedia",
                "TLRPC.TL_messages_sendEncrypted",
                "TLRPC.TL_messages_sendEncryptedService",
                "TLRPC.TL_messages_sendEncryptedFile",
            ):
                self.assertNotIn(forbidden_off_stagequeue, safe_cb)

            send_int = _extract_method(cm, "private void sendRequestInternal(")
            self.assertIn("colgramInstantWake = immediate || colgramIsInstantSendRequest(object)", send_int)
            self.assertIn("colgramInstantDispatch = colgramIsSafeInstantCallbackRequest(object);", send_int)
            self.assertNotIn("colgramInstantDispatch = colgramIsInstantSendRequest(object)", send_int)
            self.assertNotIn("colgramInstantDispatch = colgramIsInstantSendRequest(object) || (flags & RequestFlagNeedQuickAck) != 0", send_int)

            # 2. Findings R2 + R3 + #1505 A1/A2/B1 + U1 in MessagesController.java
            mc = _read_norm(work / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java")

            load_full_chat = _extract_method(mc, "public void loadFullChat(long chatId, int classGuid, boolean force)")
            self.assertIn("// colgram-cg45-loadfullchat-async-read-max", load_full_chat)
            self.assertIn("dialogs_dict.get(dialogId)", load_full_chat)
            self.assertIn("Utilities.stageQueue.postRunnable(() -> processUpdateArray(arrayList, null, null, false, 0));", load_full_chat)

            proc_loaded = _extract_method(mc, "public void processLoadedMessages(")
            self.assertIn("// colgram-cg44-sync-query-time-read", proc_loaded)
            self.assertIn("// colgram-cg44-sync-query-time-write", proc_loaded)
            self.assertEqual(2, proc_loaded.count("synchronized (lastServerQueryTime)"))
            self.assertIn("// colgram-cg45-unjoined-no-dialog-pts", proc_loaded)
            self.assertIn("ChatObject.isNotInChat(colgramChannelChat)", proc_loaded)
            self.assertIn("dialogs_dict.get(dialogId)", proc_loaded)
            self.assertIn("Utilities.globalQueue.postRunnable(() -> {", proc_loaded)

            load_internal = _extract_method(mc, "private void loadMessagesInternal(")
            self.assertIn("// colgram-cg45-parallel-peer-dialogs-v2", load_internal)
            self.assertIn("AtomicBoolean colgramFailureEmitted", load_internal)
            self.assertIn("load_type == LOAD_FROM_UNREAD && max_id == 0 && dialog.top_message > 0 && dialog.top_message > colgramHistoryTopMsgId.get()", load_internal)
            self.assertIn("colgramFailureEmitted.compareAndSet(false, true)", load_internal)
            self.assertEqual(2, load_internal.count("colgramFailureEmitted.compareAndSet(false, true)"))

            proc_upd = _extract_method(mc, "public void processUpdates(final TLRPC.Updates updates, boolean fromQueue)")
            self.assertIn("// colgram-cg45-min-channel-chat-id", proc_upd)
            self.assertIn("TLRPC.Chat cacheChat = getMessagesStorage().getChatSync(chat.id);", proc_upd)
            self.assertNotIn("TLRPC.Chat cacheChat = getMessagesStorage().getChatSync(updates.chat_id);", proc_upd)
            self.assertIn("// colgram-cg45-need-channels-diff-fix", proc_upd)
            self.assertIn("// colgram-cg45-need-channels-diff-hole-fix", proc_upd)
            self.assertIn("// colgram-cg45-dispatch-untracked-channel-diffs", proc_upd)
            self.assertNotIn("if (needGetChannelsDiff == null) {\n                                        needGetChannelsDiff = new ArrayList<>();\n                                    } else if (!needGetChannelsDiff.contains(channelId))", proc_upd)

            proc_q = _extract_method(mc, "private void processChannelsUpdatesQueue(long channelId, int state)")
            self.assertIn("// colgram-cg45-channel-queue-pts0-recover", proc_q)
            self.assertIn("getChannelDifference(channelId, 1, 0, null);", proc_q)
            self.assertIn("loadUnknownChannel(colgramQueueChat, 0);", proc_q)
            self.assertNotIn("if (updatesQueue.isEmpty() || channelPts == 0)", proc_q)

            timer_proc = _extract_method(mc, "public void updateTimerProc()")
            self.assertIn("// colgram-cg45-responsive-short-poll", timer_proc)
            self.assertIn("// colgram-cg47-short-poll-fg-only", timer_proc)
            self.assertIn("!ApplicationLoader.mainInterfacePaused", timer_proc)

            # 3. Finding U3 + #1505 A1/A2/B2 in ChatActivity.java
            ca = _read_norm(work / "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java")
            on_create = _extract_method(ca, "public boolean onFragmentCreate()")
            self.assertIn("// colgram-cg46-safe-channel-resolve", on_create)
            self.assertIn("// colgram-cg45-unblock-unjoined-channel-load", on_create)
            self.assertIn("getMessagesController().dialogs_dict.get(-chatId);", on_create)
            self.assertNotIn("waitingForGetDifference = true;", on_create)

            first_load = _extract_method(ca, "public void firstLoadMessages()")
            self.assertIn("// colgram-cg45-ninesec-no-global-reap", first_load)
            self.assertNotIn("reapSilentWriteDeadSessions(", first_load)
            self.assertNotIn("reapWedgedUpdatingMainDcSessions(", first_load)

            msgs_did_load = _extract_method(ca, "private void colgramHandleMessagesDidLoad(") if "private void colgramHandleMessagesDidLoad(" in ca else ca
            self.assertIn("// colgram-cg42-cache-around-empty-fallback", msgs_did_load)
            self.assertIn("!waitingForLoad.contains(0)", msgs_did_load)
            self.assertIn("// colgram-cg45-around-transient-retry", msgs_did_load)
            self.assertNotIn("messages.isEmpty() && waitingForLoad.isEmpty()", msgs_did_load)
            self.assertIn("colgramAroundFallbackTried && colgramEmptyLoadRetryCount < 4", msgs_did_load)

            # 4. ColgramNewsFeedActivity media cancellation & priority discipline
            news = _read_norm(news_dst)
            self.assertIn("FileLoader.PRIORITY_NORMAL", news)
            self.assertIn("cancelNewsMediaLoads();", news)
            on_pause_news = _extract_method(news, "public void onPause()")
            self.assertIn("cancelNewsMediaLoads();", on_pause_news)
            open_post_news = _extract_method(news, "private void openChannelPost(FeedPost post)")
            self.assertIn("cancelNewsMediaLoads();", open_post_news)
            on_resume_news = _extract_method(news, "public void onResume()")
            self.assertIn("mediaLoadsCancelledOnPause", on_resume_news)

            # 5. Finding R6: ConnectionSocket.cpp partial fake-TLS record preservation
            sock_cpp = _read_norm(work / "TMessagesProj/jni/tgnet/ConnectionSocket.cpp")
            self.assertIn("// colgram-cg45-tls-partial-write-helpers", sock_cpp)
            self.assertIn("// colgram-cg45-tls-dtor-clear", sock_cpp)
            self.assertIn("// colgram-cg45-tls-close-clear", sock_cpp)
            self.assertIn("// colgram-cg45-tls-adjust-write-op", sock_cpp)
            self.assertIn("// colgram-cg45-tls-partial-write-safe", sock_cpp)
            self.assertIn("colgramHasPendingTlsRecord(this)", sock_cpp)
            self.assertIn("colgramClearPendingTlsRecord(this);", sock_cpp)
            self.assertNotIn("uint32_t payloadSent = (uint32_t) (sentLength - headersSize);", sock_cpp)

            # 6. Real javac --syntax gate on all patched Java targets including News template
            java_targets = [
                *[str(work / rel) for rel in PATCHED_RELS if rel.endswith(".java")],
                str(news_dst),
            ]
            chk_spec = importlib.util.spec_from_file_location("colgram_check_cg45", SCRIPTS / "colgram-check.py")
            chk_mod = importlib.util.module_from_spec(chk_spec)
            chk_spec.loader.exec_module(chk_mod)
            javac_bin = chk_mod._resolve_javac()
            if javac_bin and (os.path.isfile(javac_bin) or shutil.which(javac_bin)):
                proc = subprocess.run(
                    [sys.executable, "-B", str(SCRIPTS / "colgram-check.py"), "--syntax", *java_targets],
                    cwd=str(ROOT),
                    capture_output=True,
                    text=True,
                    encoding="utf-8",
                    errors="replace",
                )
                self.assertEqual(
                    0,
                    proc.returncode,
                    f"colgram-check.py --syntax failed:\n{proc.stdout}\n{proc.stderr}",
                )

    def test_03_partial_temp_dir_safe_zero_misses(self) -> None:
        ap = _load_apply_patches()
        import bypass_bg_patches
        import cg36_chatload_patches

        with tempfile.TemporaryDirectory(prefix="cg45_partial_") as tmp:
            ap.PATCH_MISSES.clear()
            cg36_chatload_patches.apply(tmp, eol_patch_fn=ap._patch_file_eol)
            cg36_chatload_patches.apply_post_cg29(tmp, eol_patch_fn=ap._patch_file_eol)
            bypass_bg_patches.apply_post_cg35(tmp, ap.patch_file, ap._patch_file_eol)
            self.assertEqual([], ap.PATCH_MISSES, f"Empty dir triggered unexpected misses: {ap.PATCH_MISSES}")

    def test_04_fresh_ci_and_koliti_flavor_convergence(self) -> None:
        ap = _load_apply_patches()
        import bypass_bg_patches
        import cg36_chatload_patches

        def _seed_fresh_cg45_tree(root: Path) -> None:
            def _w(rel: str, txt: str) -> None:
                p = root / rel
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_text(txt, encoding="utf-8", newline="\n")

            _w(
                "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java",
                "package org.telegram.tgnet;\n"
                "public class ConnectionsManager {\n"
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
                "    }\n"
                "    private void sendRequestInternal() {\n"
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
                "                    });\n"
                "    }\n"
                "    public void bindRequestToGuid(int requestToken, int guid) {\n"
                "        if (guid == 0) {\n"
                "            return;\n"
                "        }\n"
                "        native_bindRequestToGuid(currentAccount, requestToken, guid);\n"
                "    }\n"
                "    public void setPushConnectionEnabled(boolean value) {\n"
                "        native_setPushConnectionEnabled(currentAccount, value);\n"
                "    }\n"
                "    public void setAppPaused(final boolean value, final boolean byScreenState) {}\n"
                "}\n",
            )
            _w(
                "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
                "package org.telegram.messenger;\n"
                "public class MessagesController {\n"
                "    public void loadFullChat(long chatId, int classGuid, boolean force) {\n"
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
                "                }\n"
                "    }\n"
                "    public void updateTimerProc() {\n"
                "        if (!ApplicationLoader.mainInterfacePaused && shortPollChannels.size() != 0) {\n"
                "            for (int a = 0; a < shortPollChannels.size(); a++) {}\n"
                "        }\n"
                "    }\n"
                "    public void processLoadedMessages() {\n"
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
                "        }\n"
                "    }\n"
                "    private void processChannelsUpdatesQueue(long channelId, int state) {\n"
                "        int channelPts = channelsPts.get(channelId);\n"
                "        if (updatesQueue.isEmpty() || channelPts == 0) {\n"
                "            updatesQueueChannels.remove(channelId);\n"
                "            return;\n"
                "        }\n"
                "    }\n"
                "    public void processUpdates(final TLRPC.Updates updates, boolean fromQueue) {\n"
                "                        TLRPC.Chat existChat = getChat(chat.id);\n"
                "                        if (existChat == null || existChat.min) {\n"
                "                            TLRPC.Chat cacheChat = getMessagesStorage().getChatSync(updates.chat_id);\n"
                "                            putChat(cacheChat, true);\n"
                "                            existChat = cacheChat;\n"
                "                        }\n"
                "                                if (!processUpdateArray(updatesNew.updates, updates.users, updates.chats, false, updates.date)) {\n"
                "                                    if (BuildVars.LOGS_ENABLED) {\n"
                "                                        FileLog.d(\"need get channel diff inner TL_updates, channel_id = \" + channelId);\n"
                "                                    }\n"
                "                                    if (needGetChannelsDiff == null) {\n"
                "                                        needGetChannelsDiff = new ArrayList<>();\n"
                "                                    } else if (!needGetChannelsDiff.contains(channelId)) {\n"
                "                                        needGetChannelsDiff.add(channelId);\n"
                "                                    }\n"
                "                                } else {\n"
                "                                    if (needGetChannelsDiff == null) {\n"
                "                                        needGetChannelsDiff = new ArrayList<>();\n"
                "                                    } else if (!needGetChannelsDiff.contains(channelId)) {\n"
                "                                        needGetChannelsDiff.add(channelId);\n"
                "                                    }\n"
                "                                }\n"
                "        if (!fromQueue) {\n"
                "            for (int a = 0; a < updatesQueueChannels.size(); a++) {\n"
                "                long key = updatesQueueChannels.keyAt(a);\n"
                "                if (needGetChannelsDiff != null && needGetChannelsDiff.contains(key)) {\n"
                "                    getChannelDifference(key);\n"
                "                } else {\n"
                "                    processChannelsUpdatesQueue(key, 0);\n"
                "                }\n"
                "            }\n"
                "        }\n"
                "    }\n"
                "}\n",
            )
            _w(
                "TMessagesProj/jni/tgnet/ConnectionSocket.cpp",
                '#include "TLSHello.h"\n'
                "#include <random>\n"
                "ConnectionSocket::~ConnectionSocket() {\n"
                "    if (tlsBuffer != nullptr) {\n"
                "        tlsBuffer->reuse();\n"
                "        tlsBuffer = nullptr;\n"
                "    }\n"
                "}\n\n"
                "void ConnectionSocket::openConnection(std::string address, uint16_t port, std::string secret, bool ipv6, int32_t networkType) {\n"
                "    openConnectionInternal(ipv6);\n"
                "}\n"
                "void ConnectionSocket::closeSocket(int32_t reason, int32_t errorCode) {\n"
                "    tlsState = 0;\n"
                "    onConnectedSent = false;\n"
                "}\n"
                "void ConnectionSocket::adjustWriteOp() {\n"
                "    if (proxyAuthState == 0 && (outgoingByteStream->hasData() || !onConnectedSent) || proxyAuthState == 1 || proxyAuthState == 3 || proxyAuthState == 5 || proxyAuthState == 10) {\n"
                "    }\n"
                "}\n"
                "void ConnectionSocket::openConnectionInternal(bool ipv6) {\n"
                "#ifdef DEBUG_VERSION\n"
                "    int size = 4 * 1024 * 1024;\n"
                "    if (setsockopt(socketFd, SOL_SOCKET, SO_SNDBUF, &size, sizeof(int))) {\n"
                '        if (LOGS_ENABLED) DEBUG_E("connection(%p) set SO_SNDBUF failed", this);\n'
                "    }\n"
                "    if (setsockopt(socketFd, SOL_SOCKET, SO_RCVBUF, &size, sizeof(int))) {\n"
                '        if (LOGS_ENABLED) DEBUG_E("connection(%p) set SO_RCVBUF failed", this);\n'
                "    }\n"
                "#endif\n"
                "                } else if (readCount == 0) {\n"
                "                    break;\n"
                "                }\n"
                "                uint32_t remaining = buffer->remaining();\n"
                "                if (remaining) {\n"
                "                    ssize_t sentLength;\n"
                "                    if (tlsState != 0) {\n"
                "                        if (remaining > 2878) {\n"
                "                            remaining = 2878;\n"
                "                        }\n"
                "                        size_t headersSize = 0;\n"
                "                        if (tlsState == 1) {\n"
                '                            static std::string header1 = std::string("\\x14\\x03\\x03\\x00\\x01\\x01", 6);\n'
                "                            std::memcpy(tempBuffer->bytes, header1.data(), header1.size());\n"
                "                            headersSize += header1.size();\n"
                "                            tlsState = 2;\n"
                "                        }\n"
                '                        static std::string header2 = std::string("\\x17\\x03\\x03", 3);\n'
                "                        std::memcpy(tempBuffer->bytes + headersSize, header2.data(), header2.size());\n"
                "                        headersSize += header2.size();\n\n"
                "                        tempBuffer->bytes[headersSize] = static_cast<uint8_t>((remaining >> 8) & 0xff);\n"
                "                        tempBuffer->bytes[headersSize + 1] = static_cast<uint8_t>(remaining & 0xff);\n"
                "                        headersSize += 2;\n\n"
                "                        std::memcpy(tempBuffer->bytes + headersSize, buffer->bytes(), remaining);\n\n"
                "                        if ((sentLength = send(socketFd, tempBuffer->bytes, headersSize + remaining, 0)) < headersSize) {\n"
                '                            if (LOGS_ENABLED) DEBUG_E("connection(%p) send failed", this);\n'
                "                            closeSocket(1, -1);\n"
                "                            return;\n"
                "                        } else {\n"
                "                            if (ConnectionsManager::getInstance(instanceNum).delegate != nullptr) {\n"
                "                                ConnectionsManager::getInstance(instanceNum).delegate->onBytesSent((int32_t) sentLength, currentNetworkType, instanceNum);\n"
                "                            }\n"
                "                            outgoingByteStream->discard((uint32_t) (sentLength - headersSize));\n"
                "                            adjustWriteOp();\n"
                "                        }\n"
                "                    } else {\n"
                "                        if ((sentLength = send(socketFd, buffer->bytes(), remaining, 0)) < 0) {\n"
                '                            if (LOGS_ENABLED) DEBUG_D("connection(%p) send failed", this);\n'
                "                            closeSocket(1, -1);\n"
                "                            return;\n"
                "                        } else {\n"
                "                            if (ConnectionsManager::getInstance(instanceNum).delegate != nullptr) {\n"
                "                                ConnectionsManager::getInstance(instanceNum).delegate->onBytesSent((int32_t) sentLength, currentNetworkType, instanceNum);\n"
                "                            }\n"
                "                            outgoingByteStream->discard((uint32_t) sentLength);\n"
                "                            adjustWriteOp();\n"
                "                        }\n"
                "                    }\n"
                "                }\n"
                "}\n",
            )

        from koliti_split_patches import apply as inject_koliti_split_patches

        tracked_rels = (
            "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
            "TMessagesProj/jni/tgnet/ConnectionSocket.cpp",
        )
        outputs = {}
        for koliti_enabled in (False, True):
            with tempfile.TemporaryDirectory(prefix=f"cg45_fresh_{koliti_enabled}_") as tmp:
                work = Path(tmp)
                _seed_fresh_cg45_tree(work)

                def _run_flavor() -> list[str]:
                    ap.PATCH_MISSES.clear()
                    bypass_bg_patches.apply(str(work), ap.patch_file, ap._patch_file_eol)
                    cg36_chatload_patches._patch_connections_manager(str(work), eol_patch_fn=ap._patch_file_eol)
                    cg36_chatload_patches._patch_messages_controller(str(work), eol_patch_fn=ap._patch_file_eol)
                    inject_koliti_split_patches(str(work), ap.patch_file, ap._patch_file_eol, koliti_enabled)
                    bypass_bg_patches.apply_post_cg35(str(work), ap.patch_file, ap._patch_file_eol)
                    return [
                        m
                        for m in ap.PATCH_MISSES
                        if any(k in m for k in ("ConnectionSocket.cpp", "ConnectionsManager.java"))
                        and ("CG45" in m or "colgramIsSafeInstantCallbackRequest" in m)
                    ]

                misses_1 = _run_flavor()
                self.assertEqual([], misses_1, f"Fresh flavor koliti={koliti_enabled} misses: {misses_1}")
                snap_1 = {rel: (work / rel).read_bytes() for rel in tracked_rels}

                misses_2 = _run_flavor()
                self.assertEqual([], misses_2, f"Pass 2 flavor koliti={koliti_enabled} misses: {misses_2}")
                for rel in tracked_rels:
                    self.assertEqual((work / rel).read_bytes(), snap_1[rel], f"Pass 2 drift koliti={koliti_enabled} on {rel}")
                outputs[koliti_enabled] = snap_1

        for rel in tracked_rels:
            self.assertEqual(outputs[False][rel], outputs[True][rel], f"--no-koliti vs --koliti diverged on {rel}")


if __name__ == "__main__":
    unittest.main()
