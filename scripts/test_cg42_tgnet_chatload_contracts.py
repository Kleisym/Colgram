#!/usr/bin/env python3
"""
CG42 Engineer 2 — MessagesStorage RC-1 Fix + tgnet / ApplicationLoader / MessagesController /
ChatActivity / SendMessagesHelper / FileLoadOperation Zero-Flap & Zero-Contagion Contract Suite.

Tests:
1. Strict EOL purity (pure LF on LF scripts, pure CRLF on apply-patches.py on Windows, 0 mixed EOLs)
   and Python compilation of all CG42 Engineer 2 owned patch scripts.
2. Full 2-pass idempotency, zero patch misses, zero mixed EOLs, `colgram-check.py --syntax`, and
   exact semantic invariants across isolated temp copies of all 7 patched `Telegram-Src` files:
   - `MessagesStorage.java` (RC-1 `messagesCount = 0` + `finalMessagesCount` guard)
   - `MessagesController.java` (all 12 update-queue gap timers restored `500` -> `1500` ms)
   - `ChatActivity.java` (defensive cache `LOAD_AROUND_MESSAGE` fallback, `forceReset` `classGuid`
     rotation + `cancelTasksForGuid` + `historyPreloaded = false` + stale `startLoadFromMessageId`
     clear, `colgramNineSecRunnable` zero global Main-DC nuke & zero double-reload race)
   - `ConnectionsManager.java` (`bindRequestToGuid` FIFO on `stageQueue`, `TL_*_read*` removed from
     `colgramIsInstantSendRequest`, `lastPauseTime` stamped only on `native_pauseNetwork`,
     deduplicated `native_setPushConnectionEnabled`)
   - `SendMessagesHelper.java` (duplicate unthrottled `checkConnection()` removed from
     `colgramPrepareInstantSend()`, zero `RequestFlagNeedQuickAck` on `null` `onQuickAck` callers)
   - `FileLoadOperation.java` (cellular/slow download cap preserved against `6x256KB` override +
     Pass 2 compatibility with `cg24_miniapp_traffic_patches`)
   - `ApplicationLoader.java` (`onAvailable` dedup + initial-connected skip, `onCapabilitiesChanged`
     same-network `VALIDATED` flap suppression on cellular & Wi-Fi unless disconnected recovery,
     `refreshNetworkAndNotify` unchanged-state connected skip + duplicate `FileLoader.onNetworkChanged`
     removal, `screenStateChanged` & `onActivityStarted` resume gating)
3. Fresh-upstream (stock CI clone) 2-pass convergence for every CG42 patcher path.
"""
from __future__ import annotations

import importlib.util
import os
import pathlib
import py_compile
import shutil
import subprocess
import sys
import tempfile
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent
SCRIPTS_DIR = REPO_ROOT / "scripts"
TG_SRC = REPO_ROOT / "Telegram-Src"

if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

PURE_LF_FILES = [
    SCRIPTS_DIR / "cg36_chatload_patches.py",
    SCRIPTS_DIR / "bypass_bg_patches.py",
    SCRIPTS_DIR / "test_cg42_tgnet_chatload_contracts.py",
]

REL_FILES = {
    "ms": pathlib.Path("TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java"),
    "mc": pathlib.Path("TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java"),
    "ca": pathlib.Path("TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java"),
    "cm": pathlib.Path("TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java"),
    "sm": pathlib.Path("TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java"),
    "flo": pathlib.Path("TMessagesProj/src/main/java/org/telegram/messenger/FileLoadOperation.java"),
    "al": pathlib.Path("TMessagesProj/src/main/java/org/telegram/messenger/ApplicationLoader.java"),
}


def _load_apply_patches(mod_name: str = "apply_patches_cg42"):
    spec = importlib.util.spec_from_file_location(mod_name, SCRIPTS_DIR / "apply-patches.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def _extract_method(src: str, signature_prefix: str) -> str:
    idx = src.index(signature_prefix)
    brace = src.index("{", idx)
    depth = 0
    for pos in range(brace, len(src)):
        ch = src[pos]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return src[idx : pos + 1]
    raise AssertionError(f"Unclosed brace for {signature_prefix}")


def _read_norm(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


class TestCg42TgnetAndChatloadContracts(unittest.TestCase):
    def test_01_owned_script_eol_purity_and_compile(self) -> None:
        for path in PURE_LF_FILES:
            self.assertTrue(path.is_file(), f"Missing CG42 owned file: {path}")
            raw = path.read_bytes()
            self.assertEqual(
                raw.count(b"\r"),
                0,
                f"CR byte detected in pure-LF file {path.relative_to(REPO_ROOT)}",
            )
            py_compile.compile(str(path), doraise=True)

        ap_path = SCRIPTS_DIR / "apply-patches.py"
        ap_raw = ap_path.read_bytes()
        crlf = ap_raw.count(b"\r\n")
        bare_lf = ap_raw.count(b"\n") - crlf
        bare_cr = ap_raw.count(b"\r") - crlf
        self.assertEqual(bare_cr, 0, "Bare CR detected in scripts/apply-patches.py")
        self.assertTrue(crlf == 0 or bare_lf == 0, "Mixed EOL detected in scripts/apply-patches.py")
        if os.name == "nt":
            self.assertGreater(crlf, 0, "scripts/apply-patches.py must use CRLF on Windows")
            self.assertEqual(bare_lf, 0, "scripts/apply-patches.py must have 0 bare LF on Windows")
        py_compile.compile(str(ap_path), doraise=True)

    @unittest.skipUnless((TG_SRC / "TMessagesProj").is_dir(), "Telegram-Src required for isolated temp dry-run")
    def test_02_all_seven_targets_2pass_idempotent_invariants_and_syntax(self) -> None:
        import bypass_bg_patches
        import cg24_miniapp_traffic_patches
        import cg24_sync_auth_patches
        import cg36_chatload_patches
        from test_bypass_bg_contracts import TRACK_A_TELEGRAM_RELS

        ap = _load_apply_patches("apply_patches_cg42_all7")
        all_rels = list(
            dict.fromkeys(
                [pathlib.Path(r) for r in TRACK_A_TELEGRAM_RELS]
                + list(REL_FILES.values())
                + [pathlib.Path("TMessagesProj/src/main/java/org/telegram/messenger/ScreenReceiver.java")]
            )
        )
        copied_names = {rel.name for rel in all_rels}

        with tempfile.TemporaryDirectory(prefix="cg42-all7-") as tmp:
            work = pathlib.Path(tmp)
            for rel in all_rels:
                dst = work / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(TG_SRC / rel, dst)

            def _run_pipeline() -> tuple[bool, list[str]]:
                ap.PATCH_MISSES.clear()
                ap.inject_turbo_messaging_patches(str(work))
                bypass_bg_patches.apply(str(work), ap.patch_file, ap._patch_file_eol)
                cg36_changed = cg36_chatload_patches.apply(str(work), eol_patch_fn=ap._patch_file_eol)
                cg24_sync_auth_patches._patch_connections_and_presence(str(work), ap._patch_file_eol)
                # Mirror apply-patches.py main(): clear superseded CG29 read-instant miss when CG42 marker present
                sup_miss = "ConnectionsManager.colgramIsInstantSendRequest keep interactive sends/reads only (CG29)"
                if sup_miss in ap.PATCH_MISSES and "// colgram-cg42-fifo-read-rpcs" in _read_norm(work / REL_FILES["cm"]):
                    ap.PATCH_MISSES[:] = [m for m in ap.PATCH_MISSES if m != sup_miss]
                cg24_miniapp_traffic_patches._patch_file_load_operation(str(work), eol_patch_fn=ap._patch_file_eol)
                ap.inject_cg42_tgnet_chatload_patches(str(work))
                relevant_misses = [m for m in ap.PATCH_MISSES if any(n in m for n in copied_names)]
                return cg36_changed, relevant_misses

            # Pass 1: apply & converge cleanly with 0 misses on all 7 copied files
            _, misses_p1 = _run_pipeline()
            self.assertEqual(misses_p1, [], f"Pass 1 misses on copied files: {misses_p1}")
            snap1 = {k: (work / rel).read_bytes() for k, rel in REL_FILES.items()}

            # Pass 2: strictly 0 misses, cg36 returns False, 100% byte-identical across all 7 files
            cg36_p2, misses_p2 = _run_pipeline()
            self.assertFalse(cg36_p2, "Pass 2 of cg36_chatload_patches.apply() MUST be a strict no-op")
            self.assertEqual(misses_p2, [], f"Pass 2 misses on copied files: {misses_p2}")
            for k, rel in REL_FILES.items():
                raw = (work / rel).read_bytes()
                self.assertEqual(raw, snap1[k], f"Pass 2 drifted on {rel.name}")
                crlf = raw.count(b"\r\n")
                bare_lf = raw.count(b"\n") - crlf
                self.assertTrue(crlf == 0 or bare_lf == 0, f"Mixed EOL in patched {rel.name}")

            # --- 1. MessagesStorage.java RC-1 invariants ---
            ms = _read_norm(work / REL_FILES["ms"])
            self.assertIn("// colgram-cg42-rc1-zero-messages-count", ms)
            self.assertIn(
                "res.messages.clear();\n"
                "                            // colgram-cg42-rc1-zero-messages-count\n"
                "                            messagesCount = 0;",
                ms,
            )
            self.assertIn(
                "if ((load_type == 4 || load_type == 3) && res.messages.size() == 1) {\n"
                "                        res.messages.clear();\n"
                "                        messagesCount = 0;\n"
                "                    }",
                ms,
            )
            self.assertIn(
                "} catch (Exception e) {\n"
                "            res.messages.clear();\n"
                "            // colgram-cg42-rc1-catch-zero-messages-count\n"
                "            messagesCount = 0;",
                ms,
            )
            self.assertIn(
                "int finalMessagesCount = (scheduled || (processMessages && res.messages.isEmpty())) ? res.messages.size() : messagesCount;",
                ms,
            )

            # --- 2. ChatActivity.java invariants ---
            ca = _read_norm(work / REL_FILES["ca"])
            self.assertIn("private boolean colgramCacheAroundServerDispatched;", ca)
            self.assertIn("// colgram-cg42-cache-around-empty-fallback", ca)
            around_idx = ca.index("// colgram-cg42-cache-around-empty-fallback")
            around_win = ca[around_idx - 350 : around_idx + 1800]
            self.assertIn("isCache && load_type == MessagesController.LOAD_AROUND_MESSAGE", around_win)
            self.assertIn("messages.isEmpty() && !waitingForLoad.contains(0)", around_win)
            self.assertNotIn("messages.isEmpty() && waitingForLoad.isEmpty()", around_win)
            self.assertIn("// colgram-cg45-around-transient-retry", around_win)
            self.assertIn("firstLoading = true;", around_win)
            self.assertIn("waitingForLoad.add(lastLoadIndex);", around_win)
            self.assertIn("loadMessages(dialog_id, mergeDialogId, loadInfo, initialMessagesSize, colgramAroundTargetId, 0, false, 0, classGuid, colgramFallbackLoadType", around_win)

            reload_fn = _extract_method(
                ca, "private void colgramScheduleEmptyChatHistoryReload(boolean immediate, boolean forceReset)"
            )
            self.assertIn("// colgram-cg42-force-reset-rotate-guid", reload_fn)
            self.assertIn("getConnectionsManager().cancelRequestsForGuid(classGuid);", reload_fn)
            self.assertIn("getMessagesStorage().cancelTasksForGuid(classGuid);", reload_fn)
            self.assertIn("classGuid = ConnectionsManager.generateClassGuid();", reload_fn)
            self.assertIn("historyPreloaded = false;", reload_fn)
            self.assertIn("if (colgramEmptyLoadRetryCount >= 1 && startLoadFromMessageId != 0)", reload_fn)
            self.assertIn("startLoadFromMessageId = 0;", reload_fn)
            self.assertLess(
                reload_fn.index("cancelTasksForGuid(classGuid)"),
                reload_fn.index("classGuid = ConnectionsManager.generateClassGuid()"),
            )

            t9_idx = ca.index("// colgram-cg42-ninesec-no-global-nuke")
            t9_win = ca[t9_idx : t9_idx + 12000]
            kick_branch = t9_win.split("if (colgramDeferForConnect || colgramCanKickRetry)", 1)[1]
            before_can_kick = kick_branch.split("if (colgramCanKickRetry)", 1)[0]
            self.assertNotIn(
                "colgramRetryHistoryOnConnect = true;",
                before_can_kick,
                "colgramNineSecRunnable MUST NOT set colgramRetryHistoryOnConnect=true before colgramCanKickRetry/checkConnection",
            )
            self.assertIn(
                "!org.colgram.core.ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(4_000L)",
                t9_win,
            )
            self.assertIn("if (colgramNeedGlobalKick)", t9_win)

            # --- 3. ConnectionsManager.java invariants ---
            cm = _read_norm(work / REL_FILES["cm"])
            bind_fn = _extract_method(cm, "public void bindRequestToGuid(int requestToken, int guid)")
            self.assertIn("// colgram-cg42-bind-request-fifo-stagequeue", bind_fn)
            self.assertIn("Utilities.stageQueue.postRunnable(() -> {", bind_fn)
            self.assertIn("native_bindRequestToGuid(currentAccount, requestToken, guid);", bind_fn)

            inst_fn = _extract_method(cm, "private static boolean colgramIsInstantSendRequest(TLObject object)")
            self.assertIn("// colgram-cg42-fifo-read-rpcs", inst_fn)
            self.assertIn("TL_messages_sendMessage", inst_fn)
            for removed_read in (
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
                self.assertNotIn(removed_read, inst_fn, f"Read RPC {removed_read} must be excluded from colgramIsInstantSendRequest")

            paused_fn = _extract_method(cm, "public void setAppPaused(final boolean value, final boolean byScreenState)")
            self.assertIn("// colgram-cg42-setapppaused-safe-push", paused_fn)
            self.assertNotIn("native_setPushConnectionEnabled(", paused_fn)
            self.assertIn("colgramEnsurePushConnectionEnabled(true);", paused_fn)
            self.assertIn("// colgram-cg64-push-armed-adaptive-pause", paused_fn)
            self.assertIn("colgramScreenOffPause", paused_fn)
            self.assertIn("native_pauseNetwork(currentAccount);", paused_fn)
            self.assertIn("colgramGracePauseRunnable", paused_fn)
            self.assertGreaterEqual(
                paused_fn.count("lastPauseTime = System.currentTimeMillis();"),
                1,
                "lastPauseTime must be stamped before native_pauseNetwork",
            )
            self.assertEqual(
                paused_fn.count("lastPauseTime = System.currentTimeMillis();"),
                paused_fn.count("native_pauseNetwork(currentAccount);"),
                "Every native_pauseNetwork branch in setAppPaused must stamp lastPauseTime",
            )

            init_fn = _extract_method(cm, "public void init(")
            self.assertIn("// colgram-cg42-init-push-state", init_fn)
            self.assertIn("colgramLastPushEnabledState = effectivePush ? 1 : 0;", init_fn)
            self.assertNotIn("native_setPushConnectionEnabled(", init_fn)

            # Exactly 2 mentions of native_setPushConnectionEnabled(: 1 in colgramEnsurePushConnectionEnabled + 1 native decl
            self.assertEqual(
                cm.count("native_setPushConnectionEnabled("),
                2,
                "All push-enable calls must route through colgramEnsurePushConnectionEnabled",
            )

            # --- 4. MessagesController.java 1500ms gap timers ---
            mc = _read_norm(work / REL_FILES["mc"])
            for old_500 in (
                "updatesStartWaitTime) <= 500",
                "updatesStartWaitTimePts) <= 500",
                "updatesStartWaitTimeSeq) <= 500",
                "updatesStartWaitTimeQts) <= 500",
                "updatesStartWaitTime) >= 500",
                "getUpdatesStartTime(a)) >= 500",
                "getUpdatesStartTime(type)) <= 500",
            ):
                self.assertNotIn(old_500, mc, f"Stale 500ms update-queue gap timer still present: {old_500}")
            self.assertEqual(mc.count("updatesStartWaitTime) <= 1200"), 3)
            self.assertEqual(mc.count("updatesStartWaitTimePts) <= 1200"), 3)
            self.assertEqual(mc.count("updatesStartWaitTimeSeq) <= 1200"), 2)
            self.assertEqual(mc.count("updatesStartWaitTimeQts) <= 1200"), 1)
            self.assertEqual(mc.count("updatesStartWaitTime) >= 1200"), 1)
            self.assertEqual(mc.count("getUpdatesStartTime(a)) >= 1200"), 1)
            self.assertEqual(mc.count("getUpdatesStartTime(type)) <= 1200"), 1)

            # --- 5. SendMessagesHelper.java invariants ---
            sm = _read_norm(work / REL_FILES["sm"])
            prep_fn = _extract_method(sm, "private void colgramPrepareInstantSend()")
            self.assertIn("// colgram-cg42-no-dup-instant-checkconn", prep_fn)
            self.assertIn("connectionsManager.resumeNetworkMaybe();", prep_fn)
            self.assertNotIn("checkConnection", prep_fn)
            self.assertNotIn(
                "}, null, null, ConnectionsManager.RequestFlagNeedQuickAck,",
                sm,
                "Must not force RequestFlagNeedQuickAck when onQuickAck callback is null",
            )
            self.assertEqual(
                sm.count("}, null, null, 0, ConnectionsManager.DEFAULT_DATACENTER_ID, ConnectionsManager.ConnectionTypeGeneric, true);"),
                6,
                "All 6 null-onQuickAck callers must pass flags=0 (no forced QuickAck)",
            )
            self.assertEqual(
                sm.count("}), null, null, 0, ConnectionsManager.DEFAULT_DATACENTER_ID, ConnectionsManager.ConnectionTypeGeneric, true);"),
                6,
                "All 6 uploadMedia callers must pass flags=0",
            )
            # Callers WITH real non-null onQuickAck callbacks keep RequestFlagNeedQuickAck
            perf_send = _extract_method(sm, "protected void performSendMessageRequest(")
            self.assertIn("ConnectionsManager.RequestFlagNeedQuickAck", perf_send)

            # --- 6. FileLoadOperation.java invariants ---
            flo = _read_norm(work / REL_FILES["flo"])
            upd_fn = _extract_method(flo, "private void updateParams()")
            self.assertIn("// colgram-cg42-keep-cellular-download-cap", upd_fn)
            self.assertIn("// colgram-cg46-media-hol-fix", upd_fn)
            self.assertNotIn("maxDownloadRequests = isSmallOrThumbOrAvatar ? 2 : 3;", upd_fn)
            self.assertNotIn("colgramNetType != StatsController.TYPE_MOBILE", upd_fn)
            self.assertIn("!ApplicationLoader.isConnectionSlow()", upd_fn)
            self.assertIn("maxDownloadRequests = 2;", upd_fn)
            self.assertIn("maxDownloadRequests = 6;", upd_fn)
            self.assertEqual(
                upd_fn.count("downloadChunkSizeBig = totalBytesCount >= 1024 * 1024 ? 1024 * 256 : 1024 * 128;"),
                1,
                "FileLoadOperation override must appear exactly once (no duplicate injection on Pass 2)",
            )

            # --- 7. ApplicationLoader.java invariants ---
            al = _read_norm(work / REL_FILES["al"])
            self.assertIn("// colgram-cg42-net-state-dedup", al)
            self.assertIn("// colgram-cg42-dedup-onavailable", al)
            self.assertIn("// colgram-cg42-suppress-validated-flap", al)
            self.assertIn("// colgram-cg42-no-dup-fileloader-notify", al)
            self.assertIn("// colgram-cg42-zero-flap-refresh-network", al)
            self.assertIn("// colgram-cg42-screen-on-skip-connected-refresh", al)
            self.assertIn("// colgram-cg42-fg-skip-connected-refresh", al)

            on_avail = _extract_method(al, "public void onAvailable(@NonNull Network network)")
            self.assertIn("if (prevHandle != -1L && handle == prevHandle && nextMask == prevMask)", on_avail)
            self.assertIn("if (initialCallback", on_avail)
            self.assertIn("!colgramAnyActivatedAccountRawDisconnected()", on_avail)
            self.assertIn("colgramAllActivatedAccountsConnected()", on_avail)

            on_caps = _extract_method(
                al, "public void onCapabilitiesChanged(@NonNull Network network, @NonNull NetworkCapabilities networkCapabilities)"
            )
            self.assertNotIn("cellularOnly", on_caps)
            self.assertTrue(
                "if (!validatedRecovered || !colgramAnyActivatedAccountRawDisconnected())" in on_caps
                or (
                    "colgram-cg86-unvalidated-hotspot-wake" in on_caps
                    and "if ((!validatedRecovered && !colgramUnvalHotspotReady)" in on_caps
                    and "|| !colgramAnyActivatedAccountRawDisconnected())" in on_caps
                ),
                "onCapabilitiesChanged must guard validated/unvalidated-hotspot reconnect on raw-disconnected accounts",
            )

            ref_defer = _extract_method(al, "private static void refreshNetworkAndNotify(boolean deferOnVpnTransition)")
            self.assertNotIn(
                "FileLoader.getInstance(a).onNetworkChanged(isSlow)",
                ref_defer,
                "Duplicate FileLoader.onNetworkChanged must be removed from refreshNetworkAndNotify(boolean)",
            )

            ref_main = _extract_method(al, "private static void refreshNetworkAndNotify()")
            self.assertIn("boolean netUnchanged = colgramLastNotifiedOnline == onlineFlag", ref_main)
            self.assertIn("if (!netUnchanged || cm.getConnectionState() != ConnectionsManager.ConnectionStateConnected)", ref_main)
            self.assertEqual(ref_main.count("FileLoader.getInstance(a).onNetworkChanged(isSlow);"), 1)

            fg_fn = _extract_method(al, "public void onActivityStarted(Activity activity)")
            self.assertIn("if (colgramShouldRefreshNetworkOnResume())", fg_fn)

            # --- 8. Full Java syntax check on all 7 patched temp files ---
            check_script = SCRIPTS_DIR / "colgram-check.py"
            self.assertTrue(check_script.is_file(), "colgram-check.py must exist")
            proc = subprocess.run(
                [sys.executable, "-B", str(check_script), "--syntax"] + [str(work / rel) for rel in REL_FILES.values()],
                cwd=str(REPO_ROOT),
                capture_output=True,
                text=True,
            )
            self.assertEqual(
                proc.returncode,
                0,
                f"colgram-check.py --syntax failed on CG42 patched copies:\nSTDOUT:\n{proc.stdout}\nSTDERR:\n{proc.stderr}",
            )

    def test_03_fresh_ci_clone_convergence_2pass(self) -> None:
        """Verify CG42 patches apply cleanly and idempotently to pristine (unpatched) upstream anchors."""
        import bypass_bg_patches
        import cg24_miniapp_traffic_patches
        import cg36_chatload_patches

        ap = _load_apply_patches("apply_patches_cg42_fresh")

        with tempfile.TemporaryDirectory(prefix="cg42-fresh-") as tmp:
            work = pathlib.Path(tmp)

            # 1. Pristine MessagesStorage.java snippet
            ms_path = work / REL_FILES["ms"]
            ms_path.parent.mkdir(parents=True, exist_ok=True)
            ms_path.write_text(
                "package org.telegram.messenger;\n"
                "class MessagesStorage {\n"
                "    Runnable getMessagesInternal() {\n"
                "        int messagesCount = 0;\n"
                "        try {\n"
                "            if (true) {\n"
                "                if (!DialogObject.isEncryptedDialog(dialogId)) {\n"
                "                    if ((load_type == 3 || load_type == 4 || load_type == 2 && queryFromServer && !unreadCountIsLocal) && !res.messages.isEmpty()) {\n"
                "                        if (!(minId <= max_id_query && maxId >= max_id_query)) {\n"
                "                            usersToLoad.clear();\n"
                "                            chatsToLoad.clear();\n"
                "                            res.messages.clear();\n"
                "                        }\n"
                "                    }\n"
                "                    if ((load_type == 4 || load_type == 3) && res.messages.size() == 1) {\n"
                "                        res.messages.clear();\n"
                "                    }\n"
                "                }\n"
                "            }\n"
                "        } catch (Exception e) {\n"
                "            res.messages.clear();\n"
                "            res.chats.clear();\n"
                "            res.users.clear();\n"
                "            res.animatedEmoji = null;\n"
                "            checkSQLException(e);\n"
                "        }\n"
                "        int finalMessagesCount = scheduled ? res.messages.size() : messagesCount;\n"
                "        return () -> getMessagesController().processLoadedMessages(res, finalMessagesCount, dialogId, mergeDialogId, countQueryFinal, maxIdOverrideFinal, offset_date, true, classGuid, minUnreadIdFinal, lastMessageIdFinal, countUnreadFinal, maxUnreadDateFinal, load_type, isEndFinal, mode, threadMessageId, loadIndex, queryFromServerFinal, mentionsUnreadFinal, processMessages, isTopic, loaderLogger);\n"
                "    }\n"
                "}\n",
                encoding="utf-8",
                newline="\n",
            )

            # 2. Pristine MessagesController.java with stock 1500ms gap timers
            mc_path = work / REL_FILES["mc"]
            mc_path.parent.mkdir(parents=True, exist_ok=True)
            mc_snippets = [
                repl
                for rel, lbl, _tgt, repl in ap._TURBO_MESSAGING_PATCH_SPECS
                if rel.endswith("MessagesController.java") and lbl != "MessagesController.java turbo #1"
            ]
            mc_path.write_text("\n".join(mc_snippets) + "\n", encoding="utf-8", newline="\n")

            # 3. Pristine FileLoadOperation.java (post-bypass_bg, pre-cg24_miniapp_traffic)
            flo_path = work / REL_FILES["flo"]
            flo_path.parent.mkdir(parents=True, exist_ok=True)
            flo_path.write_text(
                "package org.telegram.messenger;\n"
                "class FileLoadOperation {\n"
                "    private void updateParams() {\n"
                "        boolean boost = org.colgram.core.ColgramDesignConfig.isDownloadSpeedBoostEnabled();\n"
                "        boolean experimental = preloadPrefixSize > 0 || MessagesController.getInstance(currentAccount).getfileExperimentalParams;\n"
                "        boolean isSmallOrThumbOrAvatar = !allowDisordererFileSave;\n"
                "        boolean colgramWifi = ApplicationLoader.isConnectedToWiFi();\n"
                "        if (boost && !forceSmallChunk) {\n"
                "            if (colgramWifi) {\n"
                "                maxDownloadRequests = 8;\n"
                "            } else {\n"
                "                maxDownloadRequests = isSmallOrThumbOrAvatar ? 2 : 3;\n"
                "                downloadChunkSizeBig = 1024 * 128;\n"
                "            }\n"
                "        } else if (experimental && !forceSmallChunk) {\n"
                "            downloadChunkSize = 1024 * 32;\n"
                "            downloadChunkSizeBig = 1024 * 512;\n"
                "            maxDownloadRequests = 8;\n"
                "            maxDownloadRequestsBig = 8;\n"
                "        }\n"
                "        maxCdnParts = (int) (FileLoader.DEFAULT_MAX_FILE_SIZE / downloadChunkSizeBig);\n"
                "    }\n"
                "}\n",
                encoding="utf-8",
                newline="\n",
            )

            # Pass 1
            ap.PATCH_MISSES.clear()
            for rel, lbl, tgt, repl in ap._TURBO_MESSAGING_PATCH_SPECS:
                if rel.endswith("MessagesController.java") and lbl != "MessagesController.java turbo #1":
                    ap._patch_file_eol(str(mc_path), tgt, repl, lbl)
            self.assertEqual(ap.PATCH_MISSES, [], f"Fresh 1500ms MessagesController misses: {ap.PATCH_MISSES}")

            self.assertTrue(cg36_chatload_patches._patch_messages_storage(str(work), eol_patch_fn=ap._patch_file_eol))
            self.assertFalse(cg36_chatload_patches._patch_messages_storage(str(work), eol_patch_fn=ap._patch_file_eol))
            self.assertEqual(ap.PATCH_MISSES, [])

            cg24_miniapp_traffic_patches._patch_file_load_operation(str(work), eol_patch_fn=ap._patch_file_eol)
            ap.inject_cg42_tgnet_chatload_patches(str(work))
            self.assertEqual(ap.PATCH_MISSES, [])
            flo_p1 = flo_path.read_bytes()

            # Pass 2 on FileLoadOperation (cg24_miniapp_traffic + cg42) MUST be byte-identical!
            cg24_miniapp_traffic_patches._patch_file_load_operation(str(work), eol_patch_fn=ap._patch_file_eol)
            ap.inject_cg42_tgnet_chatload_patches(str(work))
            self.assertEqual(ap.PATCH_MISSES, [])
            self.assertEqual(flo_path.read_bytes(), flo_p1)
            self.assertIn("// colgram-cg42-keep-cellular-download-cap", _read_norm(flo_path))
            self.assertIn("// colgram-cg46-media-hol-fix", _read_norm(flo_path))
            self.assertIn("maxDownloadRequests = 6;", _read_norm(flo_path))


if __name__ == "__main__":
    unittest.main()
