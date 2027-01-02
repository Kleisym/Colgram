"""CG44 Engineer 4 contract, idempotency, EOL, C++ tgnet, TrafficSaver & syntax tests.

Tests isolated temp copies of Telegram-Src targets (never modifies Telegram-Src in-place):
1. Pure-LF (0 CR) on Python helper/test scripts & pure-CRLF (0 bare LF on Windows) on apply-patches.py.
2. 2-pass byte-identical idempotency + 0 unexpected PATCH_MISSES across all 19 Java & C++ targets.
3. Zero-stall tgnet executor, parallel getPeerDialogs+getHistory, non-blocking reply/story callbacks,
   non-blocking ChatActivity open & UI-thread CountDownLatch removal, unordered SendMessagesHelper
   & outgoing MessagesStorage fast-paths, TrafficSaver cellular/thermal wiring, DialogsActivity
   adaptive blur3 throttle, and C++ Connection/ConnectionSocket batching/SO_SNDBUF/EOF/TLS send loop.
4. Partial temp-dir safety (0 PATCH_MISSES when optional files are absent) & --syntax javac verification.
5. Fresh-CI synthetic convergence across --no-koliti and --koliti flavors.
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

PATCHED_RELS = (
    "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/MediaDataController.java",
    "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/DownloadController.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/FileLoader.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/FileLoadOperation.java",
    "TMessagesProj/src/main/java/org/telegram/ui/PhotoViewer.java",
    "TMessagesProj/src/main/java/org/telegram/ui/ProfileActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Components/ProfileGalleryView.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/LiteMode.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/ApplicationLoader.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Components/AnimatedEmojiDrawable.java",
    "TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/ScreenReceiver.java",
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
    spec = importlib.util.spec_from_file_location("apply_patches_cg44", SCRIPTS / "apply-patches.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def _assert_uniform_eol(tc: unittest.TestCase, path: Path, expect_crlf: bool) -> None:
    raw = path.read_bytes()
    crlf = raw.count(b"\r\n")
    lf_only = raw.count(b"\n") - crlf
    tc.assertTrue(crlf == 0 or lf_only == 0, f"Mixed EOL in {path.name}: crlf={crlf}, lf_only={lf_only}")
    if expect_crlf and os.name == "nt":
        tc.assertGreater(crlf, 0, f"{path.name} must use CRLF on Windows")
        tc.assertEqual(0, lf_only, f"{path.name} must not have bare LF on Windows")
    elif not expect_crlf:
        tc.assertEqual(0, crlf, f"{path.name} must be pure LF (0 CR)")


class Cg44TgnetSpeedContractsTest(unittest.TestCase):
    def test_01_eol_purity_and_py_compile(self) -> None:
        pure_lf_scripts = (
            SCRIPTS / "cg36_chatload_patches.py",
            SCRIPTS / "bypass_bg_patches.py",
            SCRIPTS / "test_cg44_tgnet_speed_contracts.py",
            SCRIPTS / "test_cg43_chat_tgnet_contracts.py",
            SCRIPTS / "test_bypass_bg_contracts.py",
        )
        for path in pure_lf_scripts:
            self.assertTrue(path.is_file(), f"Missing script: {path}")
            _assert_uniform_eol(self, path, expect_crlf=False)
            py_compile.compile(str(path), doraise=True)

        ap_path = SCRIPTS / "apply-patches.py"
        _assert_uniform_eol(self, ap_path, expect_crlf=True)
        py_compile.compile(str(ap_path), doraise=True)

    def test_02_live_temp_two_pass_idempotency_contracts_and_syntax(self) -> None:
        if not (TG_SRC / "TMessagesProj").is_dir():
            self.skipTest("Telegram-Src checkout not present")
        ap = _load_apply_patches()
        import bypass_bg_patches
        import cg36_chatload_patches

        copied_names = {Path(rel).name for rel in PATCHED_RELS}
        with tempfile.TemporaryDirectory(prefix="cg44_tgnet_live_") as tmp:
            work = Path(tmp)
            for rel in PATCHED_RELS:
                src = TG_SRC / rel
                self.assertTrue(src.is_file(), f"Missing Telegram-Src file: {src}")
                dst = work / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(src, dst)

            def _run_cg44_pipeline() -> tuple[bool, bool, list[str]]:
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

            _, _, misses_p1 = _run_cg44_pipeline()
            self.assertEqual([], misses_p1, f"Pass 1 unexpected misses: {misses_p1}")
            snap1 = {rel: (work / rel).read_bytes() for rel in PATCHED_RELS}

            cg36_p2, post_p2, misses_p2 = _run_cg44_pipeline()
            self.assertFalse(cg36_p2, "Pass 2 cg36_chatload_patches.apply() must be strict no-op")
            self.assertFalse(post_p2, "Pass 2 cg36_chatload_patches.apply_post_cg29() must be strict no-op")
            self.assertEqual([], misses_p2, f"Pass 2 unexpected misses: {misses_p2}")
            for rel in PATCHED_RELS:
                raw = (work / rel).read_bytes()
                self.assertEqual(raw, snap1[rel], f"Pass 2 byte drift in {rel}")
                crlf = raw.count(b"\r\n")
                bare_lf = raw.count(b"\n") - crlf
                self.assertTrue(crlf == 0 or bare_lf == 0, f"Mixed EOL in patched {rel}")

            # 1. ConnectionsManager.java: instant send/chat-open RPCs, dedicated callback executor, smart setAppPaused
            cm = _read_norm(work / "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java")
            self.assertIn("// colgram-cg44-instant-callback-executor", cm)
            self.assertIn("// colgram-cg45-safe-instant-callback-helper", cm)
            self.assertIn("colgramInstantCallbackExecutor =", cm)
            inst_fn = _extract_method(cm, "private static boolean colgramIsInstantSendRequest(TLObject object)")
            self.assertIn("// colgram-cg42-fifo-read-rpcs", inst_fn)
            self.assertIn("// colgram-cg43-instant-send-media", inst_fn)
            self.assertIn("// colgram-cg44-instant-media-chat-rpcs", inst_fn)
            safe_cb_fn = _extract_method(cm, "private static boolean colgramIsSafeInstantCallbackRequest(TLObject object)")
            self.assertIn("// colgram-cg57-stagequeue-callback-safety", cm)
            self.assertIn("return false;", safe_cb_fn)
            self.assertNotIn("TLRPC.TL_messages_getHistory", safe_cb_fn)
            for required_rpc in (
                "TLRPC.TL_messages_sendMessage",
                "TLRPC.TL_messages_sendMedia",
                "TLRPC.TL_messages_sendMultiMedia",
                "TLRPC.TL_messages_sendEncrypted",
                "TLRPC.TL_messages_sendEncryptedService",
                "TLRPC.TL_messages_sendEncryptedFile",
                "TLRPC.TL_messages_getHistory",
                "TLRPC.TL_messages_getPeerDialogs",
                "TLRPC.TL_messages_getReplies",
                "TLRPC.TL_users_getFullUser",
                "TLRPC.TL_channels_getFullChannel",
            ):
                self.assertIn(required_rpc, inst_fn)
            for forbidden_read in (
                "TL_messages_readHistory",
                "TL_channels_readHistory",
                "TL_messages_readDiscussion",
                "TL_messages_readSavedHistory",
                "TL_messages_readMessageContents",
                "TL_channels_readMessageContents",
                "TL_messages_readMentions",
                "TL_messages_readReactions",
                "TL_messages_readPollVotes",
                "TL_messages_readEncryptedHistory",
            ):
                self.assertNotIn(forbidden_read, inst_fn)

            send_int = _extract_method(cm, "private void sendRequestInternal(")
            self.assertIn("// colgram-cg44-bypass-stagequeue-callback", send_int)
            self.assertIn("colgramInstantCallbackExecutor.execute(colgramDispatchResponse);", send_int)

            paused_fn = _extract_method(cm, "public void setAppPaused(final boolean value, final boolean byScreenState)")
            self.assertIn("// colgram-cg44-smart-bg-pause", paused_fn)
            self.assertIn("// colgram-cg43-setapppaused-broadcast-safe-push", paused_fn)
            self.assertIn("ColgramOptimizer.shouldKeepBackgroundNetwork(", paused_fn)
            self.assertIn("colgramAlwaysBgWake", paused_fn)
            self.assertIn("colgramKeepGenericAlive", paused_fn)
            self.assertIn("native_pauseNetwork(currentAccount);", paused_fn)
            self.assertEqual(cm.count("native_setPushConnectionEnabled("), 2)

            # 2. MessagesController.java: parallel cold open, synced query maps, non-blocking read max, TrafficSaver prefetch gate
            mc = _read_norm(work / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java")
            self.assertIn("// colgram-cg44-parallel-peer-dialogs", mc)
            self.assertIn("// colgram-cg45-parallel-peer-dialogs-v2", mc)
            self.assertIn("colgramPeerDialogRef", mc)
            self.assertIn("// colgram-cg44-sync-query-time-write", mc)
            self.assertIn("synchronized (lastServerQueryTime)", mc)
            self.assertIn("// colgram-cg44-async-read-max", mc)
            self.assertIn("dialogs_dict.get(dialogId)", mc)
            self.assertIn("// colgram-cg44-skip-cellular-prefetch", mc)
            self.assertIn("// colgram-cg44-skip-hotmedia-prefetch", mc)
            self.assertIn("int colgramMaxEmojiPrefetch = ApplicationLoader.isConnectedToWiFi() ? 64 : 16;", mc)

            # 3. MediaDataController.java: non-blocking reply/story messagesDidLoad + 12h cellular refresh backoff
            mdc = _read_norm(work / "TMessagesProj/src/main/java/org/telegram/messenger/MediaDataController.java")
            self.assertIn("// colgram-cg44-nonblocking-replies", mdc)
            self.assertIn("colgramDispatchCallbackOnce.run();", mdc)
            self.assertIn("NotificationCenter.replyMessagesDidLoad, dialogId, new ArrayList<MessageObject>(), null", mdc)
            self.assertIn("// colgram-cg44-mdc-12h-backoff", mdc)
            backoff_fn = _extract_method(mdc, "private static long colgramMetadataRefreshIntervalSec()")
            self.assertIn("12L * 60L * 60L", backoff_fn)

            # 4. ChatActivity.java: async userId hydration + zero-delay open animation for cached dialogs
            ca = _read_norm(work / "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java")
            self.assertIn("// colgram-cg44-no-ui-latch-user", ca)
            self.assertIn("updateTitle(false);", ca)
            anim_fn = _extract_method(ca, "public boolean needDelayOpenAnimation()")
            self.assertIn("// colgram-cg44-fast-open-anim", anim_fn)
            self.assertIn("getMessagesController().dialogs_dict.get(dialog_id) != null", anim_fn)

            # 5. SendMessagesHelper.java & MessagesStorage.java: async read max, unordered InvokeAfter guard, outgoing fast-path
            sm = _read_norm(work / "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java")
            self.assertIn("// colgram-cg44-async-send-read-max", sm)
            self.assertIn("// colgram-cg44-async-send-read-max-upd", sm)
            self.assertIn("// colgram-cg44-unordered-no-invoke-after", sm)
            self.assertIn("// colgram-cg68-keep-invoke-after-edits-stickers", sm)
            self.assertIn("req instanceof TLRPC.TL_messages_sendReaction", sm)

            ms = _read_norm(work / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java")
            self.assertIn("// colgram-cg44-skip-outgoing-spam-plugins", ms)
            self.assertIn("colgramHasIncomingMessage(messages)", ms)
            self.assertIn("colgramPreFilterSpamMentions(messages);", ms)

            # 6. Cellular TrafficSaver / Optimizer / OTA / Adaptive Blur3 UI gates
            dc = _read_norm(work / "TMessagesProj/src/main/java/org/telegram/messenger/DownloadController.java")
            self.assertIn("// colgram-cg44-strict-saver-dl", dc)
            self.assertIn("// colgram-cg44-downloadcontroller-trafficsaver", dc)
            self.assertTrue(
                "ColgramTrafficSaver.canBlockAutoDownload(" in dc
                or "ColgramTrafficSaver.shouldBlockAutoDownload(" in dc,
                "DownloadController must call ColgramTrafficSaver auto-download blocker",
            )

            fl = _read_norm(work / "TMessagesProj/src/main/java/org/telegram/messenger/FileLoader.java")
            self.assertIn("// colgram-cg44-fileloader-trafficsaver", fl)
            self.assertIn("// colgram-cg44-fl-int-traffic", fl)
            self.assertIn("// colgram-cg44-fl-ext-traffic", fl)
            self.assertIn("// colgram-cg44-dup-if-on-disk", fl)
            self.assertIn("ColgramTrafficSaver.isDuplicateRecentTransferIfOnDisk(", fl)

            pv = _read_norm(work / "TMessagesProj/src/main/java/org/telegram/ui/PhotoViewer.java")
            self.assertIn("// colgram-cg44-photoviewer-preload-gate", pv)
            self.assertIn("ColgramTrafficSaver.shouldBlockBackgroundPreload(", pv)

            pa = _read_norm(work / "TMessagesProj/src/main/java/org/telegram/ui/ProfileActivity.java")
            self.assertIn("// colgram-cg44-profile-video-saver", pa)
            self.assertIn("// colgram-cg44-profile-chat-video-saver", pa)
            self.assertIn("ColgramTrafficSaver.isBlockProfileVideosEnabled(", pa)

            pgv = _read_norm(work / "TMessagesProj/src/main/java/org/telegram/ui/Components/ProfileGalleryView.java")
            self.assertIn("// colgram-cg44-profile-gallery-saver", pgv)

            lm = _read_norm(work / "TMessagesProj/src/main/java/org/telegram/messenger/LiteMode.java")
            self.assertIn("// colgram-cg44-litemode-adaptive", lm)
            self.assertIn("!org.colgram.core.ColgramOptimizer.snapshotMotionState(", lm)
            self.assertIn("ColgramTrafficSaver.isSmartOrUltraSaverActive(", lm)
            self.assertIn("ColgramPowerGuard.isPowerSaveMode(ApplicationLoader.applicationContext)", lm)

            al = _read_norm(work / "TMessagesProj/src/main/java/org/telegram/messenger/ApplicationLoader.java")
            self.assertIn("// colgram-cg44-ota-cellular-thermal-defer", al)
            self.assertIn("ColgramPowerGuard.isThermalThrottled(", al)
            self.assertTrue(
                "24L * 60L * 60L * 1000L" in al
                or (
                    "// COLGRAM_CG86_SINGLE_OTA_CADENCE = 1" in al
                    and "24L * 60L * 60L * 1000L" in _read_norm(ROOT / "colgram-core/src/main/java/org/colgram/core/ColgramUpdater.java")
                ),
                "24h metered OTA cadence must live in ApplicationLoader or ColgramUpdater (CG86)",
            )

            ae = _read_norm(work / "TMessagesProj/src/main/java/org/telegram/ui/Components/AnimatedEmojiDrawable.java")
            self.assertIn("// colgram-cg44-prewarm-traffic-guard", ae)
            self.assertIn("// colgram-cg47-seal-prewarm-db-only", ae)

            da = _read_norm(work / "TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java")
            if "glassEngine.setGlassInvalidationListener(this::invalidateBlurCaptures);" in da:
                self.assertIn("// COLGRAM_CG71_DIALOGS_BLUR_FLING_PACE = 1", da)
                self.assertIn("private long colgramLastBlur3InvalidateMs;", da)
                self.assertIn("ColgramOptimizer.getRecommendedDecorativeFpsIntervalMs(colgramBlurCtx)", da)
                self.assertIn("if (colgramDlgFlinging && colgramMinIntervalMs < 33L)", da)
                self.assertIn("(colgramNowMs - colgramLastBlur3InvalidateMs) < colgramMinIntervalMs", da)
            else:
                self.assertIn("// colgram-cg44-blur-adaptive-interval", da)
                self.assertIn("ColgramOptimizer.cachedUiMotionFrameIntervalMs(getParentActivity())", da)
            self.assertNotIn("nowMs - colgramLastBlurInvalidateMs >= 16L", da)

            # 7. C++ tgnet fixes
            conn_cpp = _read_norm(work / "TMessagesProj/jni/tgnet/Connection.cpp")
            self.assertIn('#include "ByteStream.h"', conn_cpp)
            self.assertIn("// colgram-cg44-defer-adjust-write", conn_cpp)
            send_data = _extract_method(conn_cpp, "void Connection::sendData(")
            self.assertIn("outgoingByteStream->append(buffer);", send_data)
            self.assertIn("adjustWriteOp();", send_data)

            sock_cpp = _read_norm(work / "TMessagesProj/jni/tgnet/ConnectionSocket.cpp")
            self.assertIn("// colgram-cg44-release-sockbuf", sock_cpp)
            self.assertIn("int size = 512 * 1024;", sock_cpp)
            self.assertIn("// colgram-cg44-eof-close", sock_cpp)
            self.assertIn("// colgram-cg44-drain-send-loop", sock_cpp)
            self.assertIn("// colgram-cg45-tls-partial-write-safe", sock_cpp)
            self.assertIn("ColgramPendingTlsRecord", sock_cpp)
            self.assertIn("errno == EAGAIN || errno == EWOULDBLOCK", sock_cpp)

            # 8. Real javac --syntax gate on all patched Java files inside isolated temp dir
            java_targets = [str(work / rel) for rel in PATCHED_RELS if rel.endswith(".java")]
            chk_spec = importlib.util.spec_from_file_location("colgram_check_cg44", SCRIPTS / "colgram-check.py")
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

        cg44_optional_rels = (
            "Connection.cpp",
            "ConnectionSocket.cpp",
            "SendMessagesHelper.java",
            "PhotoViewer.java",
            "ProfileActivity.java",
            "ProfileGalleryView.java",
            "MediaDataController.java",
            "MessagesStorage.java",
            "DownloadController.java",
            "FileLoader.java",
            "LiteMode.java",
            "ApplicationLoader.java",
        )
        with tempfile.TemporaryDirectory(prefix="cg44_partial_") as tmp:
            ap.PATCH_MISSES.clear()
            bypass_bg_patches.apply_post_cg35(tmp, ap.patch_file, ap._patch_file_eol)
            cg36_chatload_patches.apply(tmp, eol_patch_fn=ap._patch_file_eol)
            cg36_chatload_patches.apply_post_cg29(tmp, eol_patch_fn=ap._patch_file_eol)
            self.assertEqual([], ap.PATCH_MISSES, f"Missing optional files triggered misses: {ap.PATCH_MISSES}")

            ap.PATCH_MISSES.clear()
            bypass_bg_patches.apply(tmp, ap.patch_file, ap._patch_file_eol)
            cg44_opt_misses = [m for m in ap.PATCH_MISSES if any(rel in m for rel in cg44_optional_rels) and "CG44" in m]
            self.assertEqual([], cg44_opt_misses, f"CG44 apply() optional files lacked os.path.isfile guard: {cg44_opt_misses}")

    def test_04_fresh_ci_and_koliti_flavor_convergence(self) -> None:
        ap = _load_apply_patches()
        import bypass_bg_patches
        import cg36_chatload_patches

        def _seed_fresh_tree(root: Path) -> None:
            def _w(rel: str, txt: str) -> None:
                p = root / rel
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_text(txt, encoding="utf-8", newline="\n")

            _w(
                "TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java",
                "package org.telegram.ui;\n"
                "public class DialogsActivity {\n"
                "        private boolean colgramBlurredLastFrame;\n\n"
                "        @Override\n"
                "        protected void dispatchDraw(Canvas canvas) {\n"
                "            Theme.colgramSyncDrawableTintsIfNeeded();\n"
                "            if (Build.VERSION.SDK_INT >= 31 && scrollableViewNoiseSuppressor != null) {\n"
                "                boolean blurActive = SharedConfig.chatBlurEnabled()\n"
                "                        && BlurredBackgroundProviderImpl.checkBlurEnabled(currentAccount, resourceProvider);\n"
                "                if (blurActive || colgramBlurredLastFrame) {\n"
                "                    colgramBlurredLastFrame = blurActive;\n"
                "                    blur3_InvalidateBlur();\n"
                "                }\n"
                "            }\n"
                "        }\n"
                "}\n",
            )
            _w(
                "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java",
                "package org.telegram.messenger;\n"
                "public class SendMessagesHelper {\n"
                "    void send() {\n"
                "                            if (!currentSchedule) {\n"
                "                                Integer value = getMessagesController().dialogs_read_outbox_max.get(newMsgObj.dialog_id);\n"
                "                                if (value == null) {\n"
                "                                    value = getMessagesStorage().getDialogReadMax(newMsgObj.out, newMsgObj.dialog_id);\n"
                "                                    getMessagesController().dialogs_read_outbox_max.put(newMsgObj.dialog_id, value);\n"
                "                                }\n"
                "                                newMsgObj.unread = value < newMsgObj.id;\n"
                "                            }\n"
                "                                if (!currentSchedule) {\n"
                "                                    Integer value = getMessagesController().dialogs_read_outbox_max.get(message.dialog_id);\n"
                "                                    if (value == null) {\n"
                "                                        value = getMessagesStorage().getDialogReadMax(message.out, message.dialog_id);\n"
                "                                        getMessagesController().dialogs_read_outbox_max.put(message.dialog_id, value);\n"
                "                                    }\n"
                "                                    message.unread = value < message.id;\n"
                "                                }\n"
                "        }, null, ConnectionsManager.RequestFlagCanCompress | ConnectionsManager.RequestFlagInvokeAfter);\n"
                "    }\n"
                "}\n",
            )
            _w(
                "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java",
                "package org.telegram.messenger;\n"
                "public class MessagesStorage {\n"
                "    public void putMessages(ArrayList<TLRPC.Message> messages, boolean withTransaction, boolean useQueue, boolean doNotUpdateDialogDate, int downloadMask, boolean ifNoLastMessage, int mode, long threadMessageId) {\n"
                "        if (messages == null || messages.isEmpty()) {\n"
                "            return;\n"
                "        }\n"
                "        if (useQueue) {\n"
                "            storageQueue.postRunnable(() -> {\n"
                "                if (mode == ChatActivity.MODE_DEFAULT) {\n"
                "                    colgramPreFilterSpamMentions(messages);\n"
                "                    colgramDispatchPlugins(messages);\n"
                "                }\n"
                "                putMessagesInternal(messages, withTransaction, doNotUpdateDialogDate, downloadMask, ifNoLastMessage, mode, threadMessageId);\n"
                "            });\n"
                "        } else {\n"
                "            if (mode == ChatActivity.MODE_DEFAULT) {\n"
                "                colgramPreFilterSpamMentions(messages);\n"
                "                colgramDispatchPlugins(messages);\n"
                "            }\n"
                "            putMessagesInternal(messages, withTransaction, doNotUpdateDialogDate, downloadMask, ifNoLastMessage, mode, threadMessageId);\n"
                "        }\n"
                "    }\n"
                "}\n",
            )
            _w(
                "TMessagesProj/jni/tgnet/Connection.cpp",
                '#include "NativeByteBuffer.h"\n'
                '#include "ByteArray.h"\n'
                "void Connection::sendData(NativeByteBuffer *buff, bool reportAck, bool encrypted) {\n"
                "    buffer->rewind();\n"
                "    writeBuffer(buffer);\n"
                "    buff->rewind();\n"
                "    AES_ctr128_encrypt(buff->bytes(), buff->bytes(), buff->limit(), &encryptKey, encryptIv, encryptCount, &encryptNum);\n"
                "    writeBuffer(buff);\n"
                "    if (buffer2 != nullptr) {\n"
                "        AES_ctr128_encrypt(buffer2->bytes(), buffer2->bytes(), buffer2->limit(), &encryptKey, encryptIv, encryptCount, &encryptNum);\n"
                "        writeBuffer(buffer2);\n"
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
                "    public void setAppPaused(final boolean value, final boolean byScreenState) {\n"
                "        if (value) {\n"
                "            if (appResumeCount < 0) {\n"
                "                appResumeCount = 0;\n"
                "            }\n"
                "        }\n"
                "        if (appResumeCount == 0) {\n"
                "            if (!value && byScreenState) {\n"
                "                if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
                "                    try {\n"
                "                        native_setPushConnectionEnabled(currentAccount, true);\n"
                "                    } catch (Throwable ignored) {}\n"
                "                }\n"
                "                resumeNetworkMaybe();\n"
                "                checkConnection();\n"
                "                return;\n"
                "            }\n"
                "            if (lastPauseTime == 0) {\n"
                "                lastPauseTime = System.currentTimeMillis();\n"
                "            }\n"
                "            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
                "                try {\n"
                "                    native_setPushConnectionEnabled(currentAccount, true);\n"
                "                } catch (Throwable ignored) {}\n"
                "            }\n"
                "            native_pauseNetwork(currentAccount);\n"
                "        } else {\n"
                "            if (appPaused) {\n"
                "                return;\n"
                "            }\n"
                "            if (BuildVars.LOGS_ENABLED) {\n"
                '                FileLog.d("reset app pause time");\n'
                "            }\n"
                "            if (lastPauseTime != 0 && System.currentTimeMillis() - lastPauseTime > 5000) {\n"
                "                getContactsController().checkContacts();\n"
                "            }\n"
                "            lastPauseTime = 0;\n"
                "            native_resumeNetwork(currentAccount, false);\n"
                "            checkConnection();\n"
                "            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {\n"
                "                try {\n"
                "                    native_setPushConnectionEnabled(currentAccount, true);\n"
                "                } catch (Throwable ignored) {}\n"
                "            }\n"
                "        }\n"
                "    }\n"
                "}\n",
            )

        from koliti_split_patches import apply as inject_koliti_split_patches

        outputs = {}
        tracked_rels = (
            "TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java",
            "TMessagesProj/jni/tgnet/Connection.cpp",
            "TMessagesProj/jni/tgnet/ConnectionSocket.cpp",
            "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java",
        )
        for koliti_enabled in (False, True):
            with tempfile.TemporaryDirectory(prefix=f"cg44_fresh_{koliti_enabled}_") as tmp:
                work = Path(tmp)
                _seed_fresh_tree(work)

                def _run_flavor() -> list[str]:
                    ap.PATCH_MISSES.clear()
                    ap.inject_performance_patches(str(work))
                    bypass_bg_patches.apply(str(work), ap.patch_file, ap._patch_file_eol)
                    cg36_chatload_patches._patch_connections_manager(str(work), eol_patch_fn=ap._patch_file_eol)
                    inject_koliti_split_patches(str(work), ap.patch_file, ap._patch_file_eol, koliti_enabled)
                    bypass_bg_patches.apply_post_cg35(str(work), ap.patch_file, ap._patch_file_eol)
                    ap.inject_cg42_tgnet_chatload_patches(str(work))
                    return [
                        m for m in ap.PATCH_MISSES
                        if any(k in m for k in ("DialogsActivity", "SendMessagesHelper", "MessagesStorage", "Connection.cpp", "ConnectionSocket.cpp", "ConnectionsManager.java"))
                        and ("setAppPaused" in m or "CG44" in m or "CG45" in m or m == "DialogsActivity.java perf #1" or "colgramIsInstantSendRequest" in m)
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
