#!/usr/bin/env python3
"""CG46 contract tests for incoming updates pipeline, News-to-channel instant open, and media speed."""

from __future__ import annotations

import os
from pathlib import Path
import shutil
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parent.parent
TG_SRC = ROOT / "Telegram-Src"
SCRIPTS_DIR = ROOT / "scripts"
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


def _extract_method(src: str, sig: str) -> str:
    idx = src.find(sig)
    if idx < 0:
        raise AssertionError(f"Method signature not found: {sig!r}")
    brace = src.find("{", idx + len(sig))
    if brace < 0:
        raise AssertionError(f"Opening brace not found for: {sig!r}")
    depth = 0
    in_str = False
    in_chr = False
    in_line_cmt = False
    in_blk_cmt = False
    esc = False
    i = brace
    n = len(src)
    while i < n:
        ch = src[i]
        nxt = src[i + 1] if i + 1 < n else ""
        if in_line_cmt:
            if ch == "\n":
                in_line_cmt = False
        elif in_blk_cmt:
            if ch == "*" and nxt == "/":
                in_blk_cmt = False
                i += 1
        elif in_str:
            if esc:
                esc = False
            elif ch == "\\":
                esc = True
            elif ch == '"':
                in_str = False
        elif in_chr:
            if esc:
                esc = False
            elif ch == "\\":
                esc = True
            elif ch == "'":
                in_chr = False
        else:
            if ch == "/" and nxt == "/":
                in_line_cmt = True
                i += 1
            elif ch == "/" and nxt == "*":
                in_blk_cmt = True
                i += 1
            elif ch == '"':
                in_str = True
            elif ch == "'":
                in_chr = True
            elif ch == "{":
                depth += 1
            elif ch == "}":
                depth -= 1
                if depth == 0:
                    return src[idx : i + 1]
        i += 1
    raise AssertionError(f"Unbalanced braces for: {sig!r}")


def _extract_block(src: str, anchor: str, span: int = 4000) -> str:
    idx = src.find(anchor)
    if idx < 0:
        raise AssertionError(f"Anchor not found: {anchor!r}")
    return src[idx : idx + span]


class Cg46PipelineNewsContractsTest(unittest.TestCase):
    def test_01_instant_push_wakeup_and_main_dc_health_callback(self):
        cm = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java")
        push_fn = _extract_method(cm, "public static void onInternalPushReceived(")
        self.assertIn("// colgram-cg46-instant-internal-push-wakeup", push_fn)
        self.assertIn("KeepAliveJob.startJob();", push_fn)
        self.assertIn("colgramLastInternalPushMs", push_fn)
        self.assertIn("boolean colgramHealthy =", push_fn)
        self.assertIn("if (!colgramHealthy)", push_fn)
        self.assertTrue("cm.resumeNetworkMaybe();" in push_fn or "native_resumeNetwork(currentAccount, false);" in push_fn)
        self.assertIn("cm.checkConnection();", push_fn)
        self.assertIn("mc.getDifference();", push_fn)
        self.assertIn("if (!ApplicationLoader.mainInterfacePaused)", push_fn)
        self.assertIn("mc.colgramKickActiveShortPollChannels();", push_fn)

        health_fn = _extract_method(cm, "private static void colgramEnsureMainDcHealthCallback()")
        self.assertIn("// colgram-cg46-main-dc-health-callback", health_fn)
        self.assertIn("// colgram-cg46-scoped-push-health-v2", health_fn)
        self.assertIn("org.colgram.core.ColgramDpiBypass.setMainDcHealthCallback(", health_fn)
        self.assertIn("colgramProbeSingleAccountHealth(", health_fn)
        probe_fn = _extract_method(cm, "private static void colgramProbeSingleAccountHealth(")
        self.assertIn("new TLRPC.TL_updates_getState()", probe_fn)
        self.assertIn("new TLRPC.TL_help_getNearestDc()", probe_fn)
        self.assertIn("ConnectionTypeGeneric", probe_fn)
        self.assertIn("mc.getDifference();", probe_fn)
        self.assertIn("if (!idleKeepalive && !ApplicationLoader.mainInterfacePaused)", probe_fn)
        self.assertIn("mc.colgramKickActiveShortPollChannels();", probe_fn)
        self.assertGreaterEqual(cm.count("colgramEnsureMainDcHealthCallback();"), 2)

        paused_fn = _extract_method(cm, "public void setAppPaused(")
        self.assertIn("// colgram-cg47-pause-generic-in-bg", paused_fn)
        self.assertIn("colgramBroadcastActive", paused_fn)
        self.assertIn("colgramHasBots", paused_fn)
        self.assertIn("native_pauseNetwork(currentAccount);", paused_fn)

    def test_02_updates_queue_250ms_no_channel_drop_and_short_poll_cap(self):
        mc = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java")

        # All 12 updatesStartWaitTime* checks raised from 250ms -> 1200ms (CG68: stop "Updating" flash on send)
        self.assertEqual(mc.count("updatesStartWaitTime) <= 1200"), 3)
        self.assertEqual(mc.count("updatesStartWaitTimePts) <= 1200"), 3)
        self.assertEqual(mc.count("updatesStartWaitTimeSeq) <= 1200"), 2)
        self.assertEqual(mc.count("updatesStartWaitTimeQts) <= 1200"), 1)
        self.assertEqual(mc.count("updatesStartWaitTime) >= 1200"), 1)
        self.assertEqual(mc.count("getUpdatesStartTime(a)) >= 1200"), 1)
        self.assertEqual(mc.count("getUpdatesStartTime(type)) <= 1200"), 1)
        for old_ms in ("<= 1500", ">= 1500"):
            self.assertNotIn(f"updatesStartWaitTime) {old_ms}", mc)
            self.assertNotIn(f"updatesStartWaitTimePts) {old_ms}", mc)
            self.assertNotIn(f"updatesStartWaitTimeSeq) {old_ms}", mc)
            self.assertNotIn(f"updatesStartWaitTimeQts) {old_ms}", mc)

        # Reactive 260ms hole diff schedulers + active shortPollChannels kick
        self.assertIn("// colgram-cg46-reactive-hole-diff-250ms", mc)
        self.assertIn("// colgram-cg46-kick-active-short-poll", mc)
        self.assertGreaterEqual(mc.count("colgramScheduleHoleDiffCheck("), 6)
        self.assertGreaterEqual(mc.count("colgramScheduleChannelHoleDiffCheck("), 2)

        # Live unknown-channel message is not silently dropped when channelPts == 0
        proc_upd = _extract_method(mc, "public void processUpdates(final TLRPC.Updates updates")
        self.assertIn("// colgram-cg46-no-drop-unknown-channel-live-msg", proc_upd)
        self.assertIn("skipUpdate = false;", proc_upd)
        self.assertIn("loadUnknownChannel(chat, 0);", proc_upd)

        # Active open-channel shortPollChannels capped <= 12s only in foreground & FloodWait-safe
        self.assertIn("colgramChannelFloodUntil", mc)
        gch_diff = _extract_method(mc, "protected void getChannelDifference(")
        self.assertIn("// colgram-cg46-short-poll-12s-cap", gch_diff)
        self.assertIn("// colgram-cg46-short-poll-bg-uncap-v2", gch_diff)
        self.assertIn("!ApplicationLoader.mainInterfacePaused && colgramTimeout > 30", gch_diff)
        self.assertIn("// colgram-cg46-channel-diff-flood-map-v2", gch_diff)
        self.assertIn("colgramChannelFloodUntil.put(channelId,", gch_diff)
        self.assertIn("FLOOD_WAIT_", gch_diff)
        start_poll = _extract_method(mc, "public void startShortPoll(TLRPC.Chat chat, int guid, boolean stop, Consumer")
        self.assertIn("// colgram-cg46-short-poll-fast-clamp", start_poll)
        self.assertIn("// colgram-cg46-short-poll-flood-guard-v2", start_poll)
        self.assertIn("colgramChannelFloodUntil.get(chat.id, 0)", start_poll)

    def test_03_nonblocking_notifications_storage_and_transition_pipeline(self):
        ms = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java")
        self.assertNotIn('PRAGMA secure_delete = ON', ms)
        self.assertEqual(ms.count('PRAGMA secure_delete = OFF'), 2)
        self.assertIn("// colgram-cg46-fast-sqlite-wal", ms)
        self.assertIn("PRAGMA journal_mode = WAL", ms)
        self.assertIn("PRAGMA synchronous = NORMAL", ms)
        self.assertIn("PRAGMA wal_autocheckpoint = 2000", ms)
        self.assertIn("// colgram-cg46-fast-spam-prefilter", ms)

        nc = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/NotificationsController.java")
        delay_fn = _extract_method(nc, "private void scheduleNotificationDelay(boolean onlineReason)")
        self.assertIn("// colgram-cg46-instant-notification-bypass", delay_fn)
        self.assertIn("ApplicationLoader.isScreenOn", delay_fn)
        self.assertIn("ColgramUiBridge.isForegroundOrLaunching()", delay_fn)
        self.assertIn("showOrUpdateNotification(notifyCheck);", delay_fn)

        ncenter = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/NotificationCenter.java")
        post_fn = _extract_method(ncenter, "public void postNotificationName(final int id, Object... args)")
        self.assertIn("// colgram-cg46-scoped-transition-notifs", post_fn)
        self.assertNotIn("// colgram-cg46-allow-transition-notifs", post_fn)
        allow_line = next(ln for ln in post_fn.splitlines() if "boolean allowDuringAnimation =" in ln)
        for ev in (
            "didReceiveNewMessages",
            "messagesDidLoad",
            "updateInterfaces",
            "chatInfoDidLoad",
            "userInfoDidLoad",
            "pinnedInfoDidLoad",
        ):
            self.assertNotIn(ev, allow_line, f"{ev} must NOT bypass global allowDuringAnimation")

        mc = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java")
        for marker in (
            "// colgram-cg46-skip-empty-msgupd-storage-hop",
            "// colgram-cg46-nonblocking-channel-diff-push",
            "// colgram-cg46-nonblocking-diff-dispatch",
            "// colgram-cg46-nonblocking-diff-snapshot-v2",
            "// colgram-cg46-nonblocking-update-array-push",
            "// colgram-cg46-nonblocking-edit-push",
        ):
            self.assertIn(marker, mc)
        self.assertIn("new ArrayList<>(colgramUiMessagesSnap.valueAt(a))", mc)

        ca = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java")
        self.assertIn("// colgram-cg46-chat-notif-detached-guard", ca)
        self.assertIn("// colgram-cg46-chat-allowed-notifs-init", ca)
        self.assertIn("// colgram-cg46-chat-transition-notifs", ca)
        allowed_blk = _extract_block(ca, "// colgram-cg46-chat-transition-notifs\n", 1800)
        for ev in (
            "NotificationCenter.didReceiveNewMessages",
            "NotificationCenter.messagesDidLoad",
            "NotificationCenter.updateInterfaces",
            "NotificationCenter.chatInfoDidLoad",
            "NotificationCenter.userInfoDidLoad",
            "NotificationCenter.pinnedInfoDidLoad",
        ):
            self.assertIn(ev, allowed_blk)

    def test_04_no_zero_access_hash_channel_invalid_and_instant_news_open(self):
        ca = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java")
        self.assertNotIn("// colgram-cg45-no-ui-latch-chat", ca)
        self.assertIn("// colgram-cg46-safe-channel-resolve", ca)
        self.assertIn("// colgram-cg46-safe-channel-resolve-helper", ca)
        self.assertIn("// colgram-cg45-unblock-unjoined-channel-load", ca)
        on_create_ch = _extract_block(ca, "// colgram-cg46-safe-channel-resolve", 3200)
        self.assertNotIn("putChat(colgramFallbackChat", on_create_ch)
        self.assertNotIn("putChat(colgramTemp", on_create_ch)
        self.assertIn("colgramAwaitingChannelAccessHash = true;", on_create_ch)
        self.assertIn("colgramStartSafeChannelAccessResolve(chatId);", on_create_ch)

        first_load = _extract_method(ca, "public void firstLoadMessages()")
        self.assertIn("colgramHealthyRxDeferCount = 0;", first_load)
        self.assertIn("if (colgramAwaitingChannelAccessHash)", first_load)

        mc = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java")
        load_internal = _extract_block(mc, "// colgram-cg45-parallel-peer-dialogs-v2", 12000)
        self.assertIn("// colgram-cg46-peer-dialogs-failfast-flags", load_internal)
        self.assertIn("// colgram-cg46-gethistory-no-zero-accesshash", load_internal)
        self.assertIn("// colgram-cg46-gethistory-failfast-flags", load_internal)
        self.assertIn("ConnectionsManager.RequestFlagFailOnServerErrors", load_internal)
        self.assertNotIn("RequestFlagDoNotWaitFloodWait", load_internal)

        check_open = _extract_method(mc, "public boolean checkCanOpenChat(Bundle bundle, BaseFragment fragment, MessageObject originalMessage, Browser.Progress")
        self.assertIn("// colgram-cg46-check-can-open-chat-error-dismiss", check_open)
        self.assertIn("// colgram-cg46-check-can-open-chat-safe-v2", check_open)
        self.assertIn("progressDialog.dismiss();", check_open)
        self.assertIn("progress.end();", check_open)
        self.assertIn("fragment.getVisibleDialog() == progressDialog", check_open)
        self.assertIn("!fragment.isFinished && fragment.getParentActivity() != null", check_open)
        self.assertIn("colgramTerminalAuthErr", check_open)

        news = _read(SCRIPTS_DIR / "templates/ColgramNewsFeedActivity.java")
        self.assertIn("// colgram-cg46-news-persist-batch", news)
        self.assertIn("MessagesStorage.getInstance(currentAccount).putMessages(persistRes, dialogId, -1, 0, false, 0, 0);", news)
        self.assertEqual(news.count("persistChannelBatchToStorage(mc, ch.dialogId, res);"), 2)
        self.assertIn("LinkedHashMap<Long, Boolean> persistedNewsMessageKeys", news)
        self.assertNotIn("HashSet<String> persistedNewsMessageKeys", news)
        self.assertIn("public static final class OpenHandoff", news)
        self.assertIn("public static OpenHandoff consumeOpenHandoff(int account, long chatId)", news)
        self.assertIn("clearOpenHandoffsForAccount(currentAccount);", news)
        cancel_fn = _extract_method(news, "private void cancelAllActiveRequests()")
        self.assertIn("cancelRequestsForGuid(classGuid);", cancel_fn)
        self.assertNotIn("cancelRequest(", cancel_fn)
        open_post = _extract_method(news, "private void openChannelPost(FeedPost post)")
        self.assertIn("// colgram-cg46-news-instant-open", open_post)
        self.assertIn("launchChannelChatActivity(post.chatId, post.msgId, post.primaryMessageObject, post);", open_post)
        self.assertNotIn("openChannelPostViaGetChannelsOrStorage", open_post)
        launch_fn = _extract_method(news, "private void launchChannelChatActivity(long chatId, int msgId, @Nullable MessageObject msgObj, @Nullable FeedPost post)")
        self.assertIn('args.putString("colgram_channel_username"', launch_fn)
        self.assertIn('args.putBoolean("colgram_from_news_feed", true);', launch_fn)
        self.assertIn("putOpenHandoff(currentAccount, chatId, msgId, handoffChat, msgObj);", launch_fn)
        self.assertIn("// colgram-cg46-news-ram-handoff", ca)
        self.assertIn("// colgram-cg46-news-preview-card", ca)

    def test_05_ninesec_healthy_rx_guard_around_fallback_and_aux_defer(self):
        ca = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java")
        ninesec = _extract_block(ca, "// colgram-cg46-ninesec-healthy-rx-guard", 12000)
        self.assertIn("// colgram-cg46-shimmer-14s-cap", ninesec)
        self.assertIn("14_000L", ninesec)
        self.assertIn("ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(6_000L)", ninesec)
        self.assertIn("colgramHealthyRxDeferCount < 2", ninesec)
        self.assertIn("!colgramAwaitingChannelAccessHash && colgramCanRetry", ninesec)

        self.assertIn("// colgram-cg46-force-reset-resolve-unlock", ca)
        self.assertIn("// colgram-cg46-safe-channel-resolve-v2", ca)
        self.assertIn("colgramChannelResolveGen", ca)
        self.assertIn("colgramHandleTransientChannelResolveError(", ca)
        self.assertIn("resolved.id != -dialog_id", ca)
        self.assertIn("// colgram-cg46-force-net-hash-missing", ca)
        self.assertIn("colgramForceNetworkResolve = true;", ca)
        self.assertIn("// colgram-cg46-around-empty-fallback", ca)
        self.assertIn("load_type == MessagesController.LOAD_AROUND_MESSAGE || loaded_max_id != 0", ca)
        self.assertNotIn("load_type == MessagesController.LOAD_AROUND_MESSAGE || max_id != 0", ca)
        self.assertIn("// colgram-cg46-failed-around-and-hash-recovery", ca)
        failed_blk = _extract_block(ca, "// colgram-cg46-failed-around-and-hash-recovery", 3500)
        self.assertIn('"CHANNEL_HASH_MISSING"', failed_blk)
        self.assertIn('"MSG_ID_INVALID"', failed_blk)
        self.assertIn("colgramAroundFallbackTried = true;", failed_blk)

        self.assertIn("// colgram-cg46-defer-aux-rpcs", ca)
        self.assertIn("// colgram-cg46-defer-aux-rpcs-post", ca)
        self.assertIn("// colgram-cg46-defer-mode-scheduled", ca)
        self.assertIn("// colgram-cg46-defer-mode-scheduled-guard-v2", ca)
        self.assertIn("fragmentView == null || dialog_id == 0", ca)

    def test_06_cellular_media_avatar_decode_concurrency(self):
        flo = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/FileLoadOperation.java")
        flo_blk = _extract_block(flo, "boolean colgramWifi = ApplicationLoader.isConnectedToWiFi();", 5200)
        self.assertNotIn("maxDownloadRequests = isSmallOrThumbOrAvatar ? 2 : 3;", flo_blk)
        self.assertIn("if (isSmallOrThumbOrAvatar)", flo_blk)
        self.assertIn("maxDownloadRequests = 2;", flo_blk)
        self.assertIn("colgramIsLargeStream", flo_blk)
        self.assertIn("// colgram-cg46-media-hol-fix", flo_blk)
        self.assertNotIn("colgramNetType != StatsController.TYPE_MOBILE", flo_blk)
        self.assertIn("maxDownloadRequests = 6;", flo_blk)
        self.assertIn("maxDownloadRequestsBig = 6;", flo_blk)
        self.assertIn("maxDownloadRequestsAnimation = 6;", flo_blk)

        fpq = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/FileLoaderPriorityQueue.java")
        fpq_blk = _extract_block(fpq, "boolean colgramWifiQueue = ApplicationLoader.isConnectedToWiFi()", 600)
        if "COLGRAM_CG84_SMALL_QUEUE_CAP = 1" in fpq_blk:
            self.assertIn("? (type == TYPE_LARGE ? 4 : 12)", fpq_blk)
            self.assertIn(": (type == TYPE_LARGE ? 2 : colgramCellSmall));", fpq_blk)
        else:
            self.assertIn("? (type == TYPE_LARGE ? 4 : 8)", fpq_blk)
            self.assertIn(": (type == TYPE_LARGE ? 2 : 4));", fpq_blk)

        il = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/ImageLoader.java")
        self.assertIn('new DispatchQueuePriority("cacheOutQueue", 3);', il)
        self.assertIn('new DispatchQueuePriority("cacheThumbOutQueue", 2);', il)
        self.assertIn('new DispatchQueuePriority("colgramLottieOutQueue", 2);', il)
        self.assertEqual(il.count("private DispatchQueuePriority colgramLottieOutQueue ="), 1)
        self.assertEqual(il.count("private static RLottieDrawable colgramCreateRLottieDrawable("), 1)
        self.assertIn("int colgramHttpTaskCap = ApplicationLoader.isConnectedToWiFi() ? 10 : 6;", il)
        self.assertIn("int colgramArtworkTaskCap = ApplicationLoader.isConnectedToWiFi() ? 8 : 6;", il)
        self.assertIn("int colgramHttpFileTaskCap = ApplicationLoader.isConnectedToWiFi() ? 6 : 4;", il)

    def test_07_eol_purity_and_cg46_patcher_idempotency(self):
        for rel in (
            "scripts/cg36_chatload_patches.py",
            "scripts/bypass_bg_patches.py",
            "scripts/test_cg46_pipeline_news_contracts.py",
        ):
            raw = (ROOT / rel).read_bytes()
            self.assertNotIn(b"\r", raw, f"{rel} must stay PURE LF (0 CR)")

        if os.name == "nt":
            for rel in (
                "scripts/apply-patches.py",
                "scripts/templates/ColgramNewsFeedActivity.java",
            ):
                raw = (ROOT / rel).read_bytes()
                self.assertEqual(raw.count(b"\r\n"), raw.count(b"\n"), f"{rel} must stay PURE CRLF on Windows")

        import cg36_chatload_patches as cg36

        with tempfile.TemporaryDirectory(prefix="cg46_idemp_") as td:
            tmp = Path(td)
            for rel in (
                "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java",
                "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
                "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java",
                "TMessagesProj/src/main/java/org/telegram/messenger/NotificationsController.java",
                "TMessagesProj/src/main/java/org/telegram/messenger/NotificationCenter.java",
                "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
            ):
                dst = tmp / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(TG_SRC / rel, dst)

            changed_again = cg36.apply(str(tmp))
            self.assertFalse(changed_again, "cg36_chatload_patches.apply must be no-op on already-patched tree")
            changed_post = cg36.apply_post_cg29(str(tmp))
            self.assertFalse(changed_post, "cg36_chatload_patches.apply_post_cg29 must be no-op on already-patched tree")
            changed_post30 = cg36.apply_post_cg30(str(tmp))
            self.assertFalse(changed_post30, "cg36_chatload_patches.apply_post_cg30 must be no-op on already-patched tree")

    def test_08_fresh_upstream_notifications_controller_post_cg30_convergence(self):
        import subprocess
        import cg30_account_notifications_patches as cg30
        import cg36_chatload_patches as cg36

        if not (TG_SRC / ".git").is_dir():
            self.skipTest("Telegram-Src git checkout not present")
        rel_nc = "TMessagesProj/src/main/java/org/telegram/messenger/NotificationsController.java"
        pristine_nc = subprocess.check_output(["git", "-C", str(TG_SRC), "show", f"HEAD:{rel_nc}"])

        with tempfile.TemporaryDirectory(prefix="cg46_nc_pristine_") as td:
            tmp = Path(td)
            dst = tmp / rel_nc
            dst.parent.mkdir(parents=True, exist_ok=True)
            dst.write_bytes(pristine_nc)

            # Minimal CG30 subset check: apply CG30 on NotificationsController, then CG46 apply_post_cg30
            misses: list[str] = []

            def _eol_patch(filepath: str, target: str, replacement: str, desc: str = "") -> bool:
                p = Path(filepath)
                raw = p.read_text(encoding="utf-8", errors="ignore")
                eol = "\r\n" if "\r\n" in raw else "\n"
                norm = raw.replace("\r\n", "\n")
                t_norm = target.replace("\r\n", "\n")
                r_norm = replacement.replace("\r\n", "\n")
                if r_norm in norm:
                    return True
                if t_norm in norm:
                    p.write_text(norm.replace(t_norm, r_norm, 1).replace("\n", eol), encoding="utf-8", newline="")
                    return True
                misses.append(desc or filepath)
                return False

            # Apply only NotificationsController patches from CG30, then CG46 post-CG30
            cg30.apply_cg30_account_notifications_patches(str(tmp), _eol_patch)
            self.assertEqual(misses, [], f"CG30 misses on NotificationsController: {misses}")
            self.assertTrue(cg36.apply_post_cg30(str(tmp), eol_patch_fn=_eol_patch))
            self.assertEqual(misses, [], f"CG46 post-CG30 misses: {misses}")
            snap1 = dst.read_bytes()
            self.assertIn(b"// colgram-cg46-instant-notification-bypass", snap1)
            self.assertIn(b"} else if (!notifyCheck || ApplicationLoader.isScreenOn || !ApplicationLoader.mainInterfacePaused", snap1)
            self.assertFalse(cg36.apply_post_cg30(str(tmp), eol_patch_fn=_eol_patch))
            self.assertEqual(dst.read_bytes(), snap1)

    def test_09_fresh_upstream_chat_activity_2pass_convergence(self):
        import subprocess
        import cg36_chatload_patches as cg36

        if not (TG_SRC / ".git").is_dir():
            self.skipTest("Telegram-Src git checkout not present")
        rel_ca = "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java"
        pristine_ca = subprocess.check_output(["git", "-C", str(TG_SRC), "show", f"HEAD:{rel_ca}"])

        with tempfile.TemporaryDirectory(prefix="cg46_ca_pristine_") as td:
            tmp = Path(td)
            dst = tmp / rel_ca
            dst.parent.mkdir(parents=True, exist_ok=True)
            # Match apply-patches.py pre-CG36 fallbackUser transform on pristine HEAD:ChatActivity.java
            ca_text = pristine_ca.decode("utf-8", errors="ignore")
            eol = "\r\n" if "\r\n" in ca_text else "\n"
            ca_norm = ca_text.replace("\r\n", "\n")
            old_uid_ret = (
                "                    getMessagesController().putUser(currentUser, true);\n"
                "                } else {\n"
                "                    return false;\n"
                "                }"
            )
            new_uid_ret = (
                "                    getMessagesController().putUser(currentUser, true);\n"
                "                } else {\n"
                "                    TLRPC.TL_user fallbackUser = new TLRPC.TL_user();\n"
                "                    fallbackUser.id = userId;\n"
                '                    fallbackUser.first_name = "User " + userId;\n'
                '                    fallbackUser.phone = "";\n'
                "                    currentUser = fallbackUser;\n"
                "                    getMessagesController().putUser(currentUser, true);\n"
                "                }"
            )
            self.assertIn(old_uid_ret, ca_norm)
            ca_norm = ca_norm.replace(old_uid_ret, new_uid_ret, 1)
            old_9s = "        getMessagesController().checkSensitive(this, dialog_id, load, this::finishFragment);"
            new_9s = (
                "        getMessagesController().checkSensitive(this, dialog_id, load, this::finishFragment);\n"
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
                "        }, 9000);"
            )
            self.assertIn(old_9s, ca_norm)
            ca_norm = ca_norm.replace(old_9s, new_9s, 1)
            old_fail = (
                "        } else if (id == NotificationCenter.loadingMessagesFailed) {\n"
                "            if ((Integer) args[0] == classGuid && args[2] instanceof TLRPC.TL_error) {\n"
                "                TLRPC.TL_error e = (TLRPC.TL_error) args[2];\n"
                '                if ("FROZEN_METHOD_INVALID".equals(e.text)) {\n'
                "                    finishFragment();\n"
                "                    AccountFrozenAlert.show(currentAccount);\n"
                "                    return;\n"
                "                }\n"
                "            }"
            )
            new_fail = (
                "        } else if (id == NotificationCenter.loadingMessagesFailed) {\n"
                "            if ((Integer) args[0] == classGuid) {\n"
                "                if (args.length > 2 && args[2] instanceof TLRPC.TL_error) {\n"
                "                    TLRPC.TL_error e = (TLRPC.TL_error) args[2];\n"
                '                    if ("FROZEN_METHOD_INVALID".equals(e.text)) {\n'
                "                        finishFragment();\n"
                "                        AccountFrozenAlert.show(currentAccount);\n"
                "                        return;\n"
                "                    }\n"
                "                }\n"
                "                Object failedReq = args.length > 1 ? args[1] : null;\n"
                "                if ((failedReq instanceof TLRPC.TL_messages_getScheduledHistory && chatMode != MODE_SCHEDULED)\n"
                "                        || (failedReq instanceof TLRPC.TL_messages_getQuickReplyMessages && chatMode != MODE_QUICK_REPLIES)\n"
                "                        || (failedReq instanceof org.telegram.tgnet.tl.TL_ephemeral.TL_getWelcomeMessages && chatMode != MODE_WELCOME_MESSAGES)) {\n"
                "                    return;\n"
                "                }\n"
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
                "                resumeDelayedFragmentAnimation();\n"
                "            }"
            )
            self.assertIn(old_fail, ca_norm)
            dst.write_text(ca_norm.replace(old_fail, new_fail, 1).replace("\n", eol), encoding="utf-8", newline="")

            self.assertTrue(cg36._patch_chat_activity(str(tmp)))
            cg36._patch_cg46_chat_activity(str(tmp))
            snap1 = dst.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")

            for sym in (
                "// colgram-cg46-channel-resolve-fields",
                "// colgram-cg46-channel-resolve-fields-v2",
                "colgramAwaitingChannelAccessHash",
                "colgramRetryChannelResolveOnConnect",
                "colgramChannelResolveInFlight",
                "colgramPendingChannelUsername",
                "colgramHealthyRxDeferCount",
                "colgramForceNetworkResolve",
                "colgramChannelResolveGen",
                "colgramChannelResolveRetryCount",
                "colgramChannelResolveRetryRunnable",
                "colgramNewsPreviewMessage",
                "colgramNewsPreviewCard",
                "// colgram-cg46-force-reset-resolve-unlock",
                "// colgram-cg46-chat-notif-detached-guard",
                "// colgram-cg46-defer-mode-scheduled-guard-v2",
                "// colgram-cg46-safe-channel-resolve-v2",
                "resolved.id != -dialog_id",
            ):
                self.assertIn(sym, snap1, f"Fresh-upstream ChatActivity.java missing {sym}")

            raw1 = dst.read_bytes()
            self.assertFalse(cg36._patch_chat_activity(str(tmp)), "Pass 2 _patch_chat_activity must be exact no-op")
            self.assertFalse(cg36._patch_cg46_chat_activity(str(tmp)), "Pass 2 _patch_cg46_chat_activity must be exact no-op")
            self.assertEqual(dst.read_bytes(), raw1, "Pass 2 fresh-upstream ChatActivity.java bytes drifted")

    def test_10_stock_telegram_isolation_and_boot_contracts(self):
        auth_xml = _read(TG_SRC / "TMessagesProj/src/main/res/xml/auth.xml")
        self.assertIn('android:accountType="org.colgram.messenger"', auth_xml)
        sync_xml = _read(TG_SRC / "TMessagesProj/src/main/res/xml/sync_contacts.xml")
        self.assertIn('android:accountType="org.colgram.messenger"', sync_xml)
        auth_menu = _read(TG_SRC / "TMessagesProj/src/main/res/xml/auth_menu.xml")
        self.assertIn('android:targetPackage="org.colgram.messenger"', auth_menu)
        self.assertIn('android:action="org.colgram.messenger.OPEN_ACCOUNT"', auth_menu)
        contacts_xml = _read(TG_SRC / "TMessagesProj/src/main/res/xml/contacts.xml")
        self.assertNotIn("vnd.org.telegram.messenger.android.", contacts_xml)
        self.assertIn("vnd.colgram.messenger.android.profile", contacts_xml)
        shortcuts_xml = _read(TG_SRC / "TMessagesProj/src/main/res/xml/shortcuts.xml")
        self.assertIn("org.colgram.messenger.SHORTCUT_SHARE", shortcuts_xml)
        self.assertNotIn("org.telegram.messenger.SHORTCUT_SHARE", shortcuts_xml)

        mdc = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/MediaDataController.java")
        self.assertIn('SHORTCUT_CATEGORY = "org.colgram.messenger.SHORTCUT_SHARE";', mdc)
        cc = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/ContactsController.java")
        self.assertNotIn('getAccountsByType("org.telegram.messenger")', cc)
        self.assertNotIn('"vnd.android.cursor.item/vnd.org.telegram.messenger.android.', cc)
        self.assertIn("// colgram-cg46-delete-contacts-sync-optin", cc)
        la = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java")
        self.assertIn('"org.colgram.messenger.OPEN_ACCOUNT"', la)
        self.assertNotIn("vnd.org.telegram.messenger.android.", la)
        au = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/AndroidUtilities.java")
        self.assertNotIn('Environment.DIRECTORY_PICTURES), "Telegram")', au)
        self.assertIn('Environment.DIRECTORY_PICTURES), "Colgram")', au)
        mc = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/MediaController.java")
        self.assertNotIn(', "Telegram")', mc)
        self.assertIn(', "Colgram")', mc)

        manifest = _read(TG_SRC / "TMessagesProj/src/main/AndroidManifest.xml")
        self.assertNotIn("vnd.org.telegram.messenger.android.", manifest)
        self.assertIn('android:name="android.intent.action.USER_UNLOCKED"', manifest)
        self.assertIn('android:name="org.colgram.core.ColgramInternalReceiver"', manifest)
        self.assertIn('android:directBootAware="false"', manifest)
        self.assertNotIn('android:priority="1">\n                <action android:name="android.intent.action.VIEW"/>\n                <category android:name="android.intent.category.DEFAULT" />\n                <category android:name="android.intent.category.BROWSABLE" />\n                <data android:scheme="tonsite"', manifest)
        self.assertNotIn('android:priority="1">\n                <action android:name="android.intent.action.VIEW" />\n                <category android:name="android.intent.category.BROWSABLE" />\n                <category android:name="android.intent.category.DEFAULT" />\n                <data android:scheme="tg"', manifest)
        self.assertNotIn('android:priority="1">\n                <action android:name="android.intent.action.VIEW" />\n                <category android:name="android.intent.category.BROWSABLE" />\n                <category android:name="android.intent.category.DEFAULT" />\n                <data android:scheme="tgb"', manifest)

        asr = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/AppStartReceiver.java")
        self.assertIn("// colgram-cg46-appstart-job-route", asr)
        self.assertIn("Build.VERSION.SDK_INT < 26", asr)


if __name__ == "__main__":
    unittest.main(verbosity=2)
