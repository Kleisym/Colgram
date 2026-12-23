#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""CG43 Track 3 — ChatLoad Fast-Open, Zombie-Socket Unwedge, C++ Wake Ping & Broadcast Keepalive Contracts.

Verifies:
1. EOL discipline on all CG43-touched scripts (`cg36_chatload_patches.py`, `bypass_bg_patches.py`,
   `test_cg43_chat_tgnet_contracts.py` pure LF; `apply-patches.py` pure CRLF on Windows).
2. 2-pass byte-identical idempotency + zero PATCH_MISSES on isolated temp copies of:
   - `ChatActivity.java` (onFragmentCreate sync userInfo hydration + firstLoadMessages before
     loadBotKeyboard/loadPeerSettings/loadUserInfo/loadBotInfo; colgramNineSecRunnable 5s first
     zombie-kick probe + fixed silent-RX dead-session reap/WARP probe/checkConnection guarded by
     !isOverlayVpnActive() + preserved 9s empty-exit guard + CG42 classGuid rotation & single-reload).
   - `MessagesController.java` (updateTimerProc 12s fast-unwedge of wedged getDifference when
     !hasRecentMainDcRxWithin(8_000L), preserving CG33/CG41 stall counter / no-5m-blackout).
   - `ConnectionsManager.java` (TL_messages_sendMedia in colgramIsInstantSendRequest while keeping
     all 10 TL_*_read* excluded; setAppPaused colgramKeepGenericAlive extended with
     || org.colgram.core.ColgramColemailerEngine.isBackgroundBroadcastActive()).
   - `ApplicationLoader.java` (postInitApplication auto-starts ColgramNativeColemailerBridge.startScheduler()
     when isBroadcasterEnabled() && hasActiveCampaigns()).
   - `ConnectionsManager.cpp` (resumeNetwork(!partial) sends Main-DC wake ping when generic connection
     exists with token != 0 and !sendingPing && idle >= 5000ms).
   - `AndroidManifest.xml` (idempotent SCHEDULE_EXACT_ALARM injection preserving ColgramBootReceiver,
     ColgramNotificationListenerService, ColgramForegroundService).
3. `colgram-check.py --syntax` passes cleanly on all patched Java copies.
4. Fresh-CI-clone 2-pass convergence (`cg36_chatload_patches` -> `cg29_fixes_patches` ->
   `cg36_chatload_patches.apply_post_cg29`, plus `bypass_bg_patches` -> `cg36_chatload_patches`
   on pristine `setAppPaused` & `ConnectionsManager.cpp`).
"""
from __future__ import annotations

import importlib.util
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent
SCRIPTS_DIR = REPO_ROOT / "scripts"
TELEGRAM_SRC = REPO_ROOT / "Telegram-Src"

if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

REL_FILES = {
    "ca": "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
    "mc": "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
    "ms": "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java",
    "cm": "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java",
    "al": "TMessagesProj/src/main/java/org/telegram/messenger/ApplicationLoader.java",
    "cpp": "TMessagesProj/jni/tgnet/ConnectionsManager.cpp",
    "manifest": "TMessagesProj/src/main/AndroidManifest.xml",
}


def _load_apply_patches(module_name: str = "apply_patches_cg43"):
    spec = importlib.util.spec_from_file_location(module_name, SCRIPTS_DIR / "apply-patches.py")
    assert spec and spec.loader
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def _read_norm(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


def _extract_method(text: str, signature_prefix: str) -> str:
    idx = text.find(signature_prefix)
    if idx < 0:
        raise AssertionError(f"Method signature not found: {signature_prefix}")
    brace = text.find("{", idx)
    if brace < 0:
        raise AssertionError(f"Opening brace not found for: {signature_prefix}")
    depth = 0
    for pos in range(brace, len(text)):
        ch = text[pos]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return text[idx : pos + 1]
    raise AssertionError(f"Unclosed braces for: {signature_prefix}")


class Cg43ChatTgnetContractsTest(unittest.TestCase):
    def test_01_eol_hygiene(self) -> None:
        for lf_file in (
            SCRIPTS_DIR / "cg36_chatload_patches.py",
            SCRIPTS_DIR / "bypass_bg_patches.py",
            SCRIPTS_DIR / "test_cg43_chat_tgnet_contracts.py",
        ):
            raw = lf_file.read_bytes()
            self.assertNotIn(b"\r", raw, f"{lf_file.name} must remain pure LF (0 CR)")

        if os.name == "nt":
            ap_raw = (SCRIPTS_DIR / "apply-patches.py").read_bytes()
            bare_lf = ap_raw.replace(b"\r\n", b"").count(b"\n")
            self.assertEqual(bare_lf, 0, f"apply-patches.py must remain pure CRLF (found {bare_lf} bare LF)")

    def test_02_temp_copy_2pass_idempotent_and_contracts(self) -> None:
        if not TELEGRAM_SRC.is_dir():
            self.skipTest("Telegram-Src checkout not present")

        import bypass_bg_patches
        import cg36_chatload_patches
        from test_bypass_bg_contracts import TRACK_A_TELEGRAM_RELS

        ap = _load_apply_patches("apply_patches_cg43_live")
        all_rels = list(
            dict.fromkeys(
                list(TRACK_A_TELEGRAM_RELS)
                + list(REL_FILES.values())
                + ["TMessagesProj/src/main/java/org/telegram/messenger/ScreenReceiver.java"]
            )
        )
        copied_names = {pathlib.Path(r).name for r in all_rels}

        with tempfile.TemporaryDirectory(prefix="cg43-chat-tgnet-") as tmp:
            work = pathlib.Path(tmp)
            for rel in all_rels:
                src = TELEGRAM_SRC / rel
                self.assertTrue(src.is_file(), f"Missing source file: {src}")
                dst = work / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(src, dst)

            def _run_pass() -> bool:
                ap.PATCH_MISSES.clear()
                ap.inject_bypass_boot_and_manifest_hotfixes(str(work))
                bypass_bg_patches.apply(str(work), ap.patch_file, ap._patch_file_eol)
                changed = cg36_chatload_patches.apply(str(work), eol_patch_fn=ap._patch_file_eol)
                changed |= cg36_chatload_patches.apply_post_cg29(str(work), eol_patch_fn=ap._patch_file_eol)
                return changed

            # Pass 1
            _run_pass()
            self.assertEqual(ap.PATCH_MISSES, [], f"Pass 1 unexpected PATCH_MISSES: {ap.PATCH_MISSES}")
            snap_p1 = {k: (work / rel).read_bytes() for k, rel in REL_FILES.items()}

            # Pass 2 — strictly byte-identical and no-op
            changed_p2 = _run_pass()
            self.assertEqual(ap.PATCH_MISSES, [], f"Pass 2 unexpected PATCH_MISSES: {ap.PATCH_MISSES}")
            self.assertFalse(changed_p2, "Pass 2 of cg36_chatload_patches + apply_post_cg29 must be no-op")
            for k, rel in REL_FILES.items():
                self.assertEqual((work / rel).read_bytes(), snap_p1[k], f"Pass 2 mutated {rel}")

            # --- 1. ChatActivity.java contracts ---
            ca = _read_norm(work / REL_FILES["ca"])
            on_create = _extract_method(ca, "public boolean onFragmentCreate()")
            self.assertIn("// colgram-cg43-history-first-user-chat", on_create)
            post_hydrate = on_create[on_create.index("// colgram-cg43-history-first-user-chat") :]
            self.assertIn("userInfo = getMessagesController().getUserFull(currentUser.id);", post_hydrate)
            idx_hydrate = post_hydrate.index("userInfo = getMessagesController().getUserFull(currentUser.id);")
            idx_first_load = post_hydrate.index("firstLoadMessages();")
            idx_bot_kb = post_hydrate.index("loadBotKeyboard(")
            idx_peer_set = post_hydrate.index("loadPeerSettings(currentUser, currentChat);")
            idx_user_info = post_hydrate.index("getMessagesController().loadUserInfo(currentUser, true, classGuid, colgramInitStartLoadMsgId);")
            idx_bot_info = post_hydrate.index("getMediaDataController().loadBotInfo(userId, userId, true, classGuid)")
            self.assertLess(idx_hydrate, idx_first_load)
            self.assertLess(idx_first_load, idx_bot_kb)
            self.assertLess(idx_first_load, idx_peer_set)
            self.assertLess(idx_first_load, idx_user_info)
            self.assertLess(idx_first_load, idx_bot_info)

            t9_idx = ca.index("// colgram-cg43-ninesec-5s-zombie-probe")
            t9_win = ca[t9_idx : t9_idx + 14000]
            self.assertIn("AndroidUtilities.runOnUIThread(colgramNineSecRunnable, 5_000L);", t9_win)
            self.assertIn("if (colgramShimmerElapsedMs < 9_000L)", t9_win)
            self.assertIn("!org.colgram.core.ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(4_000L)", t9_win)
            self.assertIn("colgramConnState == ConnectionsManager.ConnectionStateUpdating", t9_win)
            self.assertIn("// colgram-cg45-ninesec-no-global-reap", t9_win)
            self.assertNotIn("reapSilentWriteDeadSessions(", t9_win)
            self.assertNotIn("reapWedgedUpdatingMainDcSessions(", t9_win)
            self.assertIn("org.colgram.core.ColgramWarpMasqueTunnel.isLocalSocksBridgeActive()", t9_win)
            self.assertIn("org.colgram.core.ColgramWarpMasqueTunnel.probeLocalBridgeLivenessOnWakeAsync(1_500L);", t9_win)
            self.assertIn("if (!org.colgram.core.ColgramDpiBypass.isOverlayVpnActive())", t9_win)
            # checkConnection must be strictly inside if (!org.colgram.core.ColgramDpiBypass.isOverlayVpnActive())
            overlay_guard_pos = t9_win.index("if (!org.colgram.core.ColgramDpiBypass.isOverlayVpnActive())")
            check_conn_pos = t9_win.index("getConnectionsManager().checkConnection();")
            self.assertLess(overlay_guard_pos, check_conn_pos)
            # colgramRetryHistoryOnConnect must stay strictly out of the pre-kick branch
            kick_branch = t9_win.split("if (colgramDeferForConnect || colgramCanKickRetry)", 1)[1]
            before_can_kick = kick_branch.split("if (colgramCanKickRetry)", 1)[0]
            self.assertNotIn("colgramRetryHistoryOnConnect = true;", before_can_kick)
            self.assertIn("colgramScheduleEmptyChatHistoryReload(true, true);", t9_win)

            # --- 2. MessagesController.java 12s fast-unwedge of getDifference ---
            mc = _read_norm(work / REL_FILES["mc"])
            upd_fn = _extract_method(mc, "public void updateTimerProc()")
            self.assertIn("// colgram-cg43-fast-unwedge-getdiff-12s", upd_fn)
            if "// colgram-cg647-v2-getdiff-25s-retry" in upd_fn:
                self.assertIn("colgramDiffElapsedMs >= 25_000L && colgramDiffElapsedMs < 35_000L", upd_fn)
                self.assertIn("!org.colgram.core.ColgramDpiBypass.hasRecentMainDcRxWithin(15_000L)", upd_fn)
            else:
                self.assertIn("colgramDiffElapsedMs >= 12_000L && colgramDiffElapsedMs < 35_000L", upd_fn)
                self.assertIn("!org.colgram.core.ColgramDpiBypass.hasRecentMainDcRxWithin(8_000L)", upd_fn)
            self.assertIn("(colgramDiffElapsedMs >= 35_000L || colgramDiffFastSilentStall)", upd_fn)
            self.assertIn("recovered stalled getDifference (>35s in Updating)", upd_fn)
            self.assertIn("// colgram-cg41-no-5m-diff-stall-blackout", upd_fn)
            self.assertIn("int colgramStalls = ++colgramConsecutiveDiffStalls;", upd_fn)

            # --- 3. ConnectionsManager.java contracts ---
            cm = _read_norm(work / REL_FILES["cm"])
            inst_fn = _extract_method(cm, "private static boolean colgramIsInstantSendRequest(TLObject object)")
            self.assertIn("// colgram-cg42-fifo-read-rpcs", inst_fn)
            self.assertIn("// colgram-cg43-instant-send-media", inst_fn)
            self.assertIn("TLRPC.TL_messages_sendMedia", inst_fn)
            if "// colgram-cg44-instant-media-chat-rpcs" in inst_fn:
                self.assertIn("TLRPC.TL_messages_sendMultiMedia", inst_fn)
                self.assertIn("TLRPC.TL_messages_getHistory", inst_fn)
            for excluded_read in (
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
                self.assertNotIn(excluded_read, inst_fn)

            paused_fn = _extract_method(cm, "public void setAppPaused(final boolean value, final boolean byScreenState)")
            self.assertIn("// colgram-cg42-setapppaused-safe-push", paused_fn)
            self.assertIn("// colgram-cg47-pause-generic-in-bg", paused_fn)
            self.assertIn("isBackgroundBroadcastActive()", paused_fn)
            self.assertIn("colgramKeepGenericAlive", paused_fn)
            self.assertIn("ColgramOptimizer.shouldKeepBackgroundNetwork(", paused_fn)

            # --- 4. ApplicationLoader.java postInitApplication scheduler start ---
            al = _read_norm(work / REL_FILES["al"])
            post_init = _extract_method(al, "public static void postInitApplication()")
            self.assertIn("// colgram-cg43-broadcast-postinit-scheduler", post_init)
            self.assertIn("org.colgram.core.ColgramConfig.isBroadcasterEnabled()", post_init)
            self.assertIn("org.colgram.core.ColgramColemailerEngine.getInstance().hasActiveCampaigns()", post_init)
            self.assertIn("ColgramNativeColemailerBridge.startScheduler();", post_init)
            self.assertLess(
                post_init.index("applicationInited = true;"),
                post_init.index("ColgramNativeColemailerBridge.startScheduler();"),
            )

            # --- 5. ConnectionsManager.cpp wake ping ---
            cpp = _read_norm(work / REL_FILES["cpp"])
            resume_fn = _extract_method(cpp, "void ConnectionsManager::resumeNetwork(bool partial)")
            self.assertIn("// colgram-cg43-wake-ping-main-dc", resume_fn)
            self.assertIn("if (!partial && !sendingPing && llabs(getCurrentTimeMonotonicMillis() - lastPingTime) >= 5000)", resume_fn)
            self.assertIn("Datacenter *dc = getDatacenterWithId(currentDatacenterId);", resume_fn)
            self.assertIn("dc->getGenericConnection(false, 0)", resume_fn)
            self.assertIn("genericConn->getConnectionToken() != 0", resume_fn)
            self.assertIn("sendPing(dc, false);", resume_fn)

            # --- 6. AndroidManifest.xml SCHEDULE_EXACT_ALARM + preserved services ---
            manifest = _read_norm(work / REL_FILES["manifest"])
            self.assertEqual(manifest.count("android.permission.SCHEDULE_EXACT_ALARM"), 1)
            self.assertIn("org.colgram.core.ColgramBootReceiver", manifest)
            self.assertIn("org.telegram.messenger.ColgramNotificationListenerService", manifest)
            self.assertIn("org.colgram.core.ColgramForegroundService", manifest)
            ET.fromstring(manifest)

            # --- 7. Full Java syntax check on all 5 patched Java temp files ---
            check_script = SCRIPTS_DIR / "colgram-check.py"
            java_targets = [str(work / REL_FILES[k]) for k in ("ca", "mc", "ms", "cm", "al")]
            proc = subprocess.run(
                [sys.executable, "-B", str(check_script), "--syntax"] + java_targets,
                cwd=str(REPO_ROOT),
                capture_output=True,
                text=True,
            )
            self.assertEqual(
                proc.returncode,
                0,
                f"colgram-check.py --syntax failed:\nSTDOUT:\n{proc.stdout}\nSTDERR:\n{proc.stderr}",
            )

    def test_03_fresh_ci_clone_order_convergence(self) -> None:
        """Verify fresh-CI order: cg36 pre-cg29 safe-skip -> cg29 watchdog -> cg36.apply_post_cg29 converges in Pass 1 & Pass 2."""
        import bypass_bg_patches
        import cg36_chatload_patches

        ap = _load_apply_patches("apply_patches_cg43_fresh")

        with tempfile.TemporaryDirectory(prefix="cg43-fresh-") as tmp:
            work = pathlib.Path(tmp)

            # Pristine pre-CG29 MessagesController snippet
            mc_path = work / REL_FILES["mc"]
            mc_path.parent.mkdir(parents=True, exist_ok=True)
            mc_path.write_text(
                "package org.telegram.messenger;\n"
                "public class MessagesController {\n"
                "    public void updateTimerProc() {\n"
                "        int currentServerTime = getConnectionsManager().getCurrentTime();\n"
                "    }\n"
                "}\n",
                encoding="utf-8",
                newline="\n",
            )

            # Minimal pristine ConnectionsManager.java setAppPaused anchor
            cm_path = work / REL_FILES["cm"]
            cm_path.parent.mkdir(parents=True, exist_ok=True)
            cm_path.write_text(
                "package org.telegram.tgnet;\n"
                "public class ConnectionsManager {\n"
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
                encoding="utf-8",
                newline="\n",
            )

            # Minimal pristine ConnectionsManager.cpp resumeNetwork anchor
            cpp_path = work / REL_FILES["cpp"]
            cpp_path.parent.mkdir(parents=True, exist_ok=True)
            cpp_path.write_text(
                "void ConnectionsManager::resumeNetwork(bool partial) {\n"
                "    scheduleTask([&, partial] {\n"
                "        if (!networkPaused) {\n"
                "            for (auto & datacenter : datacenters) {\n"
                "                if (datacenter.second->isHandshaking(false)) {\n"
                "                    datacenter.second->createGenericConnection()->connect();\n"
                "                } else if (datacenter.second->isHandshaking(true)) {\n"
                "                    datacenter.second->createGenericMediaConnection()->connect();\n"
                "                }\n"
                "            }\n"
                "        }\n"
                "    });\n"
                "}\n",
                encoding="utf-8",
                newline="\n",
            )

            # Minimal manifest without SCHEDULE_EXACT_ALARM
            manifest_path = work / REL_FILES["manifest"]
            manifest_path.parent.mkdir(parents=True, exist_ok=True)
            manifest_path.write_text(
                '<?xml version="1.0" encoding="utf-8"?>\n'
                '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.colgram.messenger">\n'
                '    <uses-permission android:name="android.permission.INTERNET" />\n'
                '    <application android:label="Colgram">\n'
                '        <service android:name="org.colgram.core.ColgramForegroundService" android:foregroundServiceType="specialUse" />\n'
                '    </application>\n'
                '</manifest>\n',
                encoding="utf-8",
                newline="\n",
            )

            # Pre-CG29: apply_post_cg29 safely no-ops without crashing
            self.assertFalse(cg36_chatload_patches.apply_post_cg29(str(work), eol_patch_fn=ap._patch_file_eol))

            # Simulate CG29+CG33 output in MessagesController.java, then run apply_post_cg29 Pass 1 & Pass 2
            mc_path.write_text(
                "package org.telegram.messenger;\n"
                "public class MessagesController {\n"
                "    public boolean gettingDifference;\n"
                "    private volatile long colgramGettingDifferenceSinceMs;\n"
                "    private volatile int colgramGetDifferenceReqId;\n"
                "    private volatile int colgramConsecutiveDiffStalls;\n"
                "    private volatile long colgramDiffAuthRevokedAtMs;\n"
                "    public void updateTimerProc() {\n"
                "        if (true) {\n"
                "            long colgramWatchNow = SystemClock.elapsedRealtime();\n"
                "            if (gettingDifference && !resetingDialogs && colgramGettingDifferenceSinceMs > 0L\n"
                "                    && getConnectionsManager().getConnectionState() == ConnectionsManager.ConnectionStateUpdating\n"
                "                    && colgramWatchNow - colgramGettingDifferenceSinceMs >= 35_000L) {\n"
                "                int staleReqId = colgramGetDifferenceReqId;\n"
                "                colgramGetDifferenceReqId = 0;\n"
                "                colgramGettingDifferenceSinceMs = 0L;\n"
                "                gettingDifference = false;\n"
                "                if (staleReqId != 0) {\n"
                "                    getConnectionsManager().cancelRequest(staleReqId, true);\n"
                "                }\n"
                "                getConnectionsManager().setIsUpdating(false);\n"
                '                FileLog.w("colgram: recovered stalled getDifference (>35s in Updating)");\n'
                "                int colgramStalls = ++colgramConsecutiveDiffStalls;\n"
                "                boolean colgramIsBot = getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot;\n"
                "                if (colgramIsBot || colgramStalls >= 3) {\n"
                "                    colgramDiffAuthRevokedAtMs = colgramWatchNow;\n"
                '                    FileLog.w("colgram: pausing getDifference retries for 5m after " + colgramStalls\n'
                '                            + " stalls (bot=" + colgramIsBot + ", slot=" + currentAccount + ")");\n'
                "                } else {\n"
                "                    Utilities.stageQueue.postRunnable(this::getDifference, 600);\n"
                "                }\n"
                "            }\n"
                "        }\n"
                "    }\n"
                "}\n",
                encoding="utf-8",
                newline="\n",
            )
            self.assertTrue(cg36_chatload_patches.apply_post_cg29(str(work), eol_patch_fn=ap._patch_file_eol))
            mc_p1 = mc_path.read_bytes()
            mc_txt = _read_norm(mc_path)
            self.assertIn("// colgram-cg43-fast-unwedge-getdiff-12s", mc_txt)
            self.assertIn("// colgram-cg41-no-5m-diff-stall-blackout", mc_txt)

            # Pass 2 on MessagesController must be strict no-op
            self.assertFalse(cg36_chatload_patches.apply_post_cg29(str(work), eol_patch_fn=ap._patch_file_eol))
            self.assertEqual(mc_path.read_bytes(), mc_p1)

            # Fresh CI order on ConnectionsManager.java (bypass_bg -> cg36) + ConnectionsManager.cpp
            bypass_bg_patches.apply(str(work), ap.patch_file, ap._patch_file_eol)
            ap.PATCH_MISSES.clear()
            cg36_chatload_patches._patch_connections_manager(str(work), eol_patch_fn=ap._patch_file_eol)
            cm_p1 = cm_path.read_bytes()
            cpp_p1 = cpp_path.read_bytes()
            self.assertIn("// colgram-cg42-setapppaused-safe-push", _read_norm(cm_path))
            self.assertIn("// colgram-cg47-pause-generic-in-bg", _read_norm(cm_path))
            self.assertIn("isBackgroundBroadcastActive()", _read_norm(cm_path))
            self.assertIn("// colgram-cg43-wake-ping-main-dc", _read_norm(cpp_path))

            # Pass 2 on ConnectionsManager.java & .cpp
            bypass_bg_patches.apply(str(work), ap.patch_file, ap._patch_file_eol)
            cg36_chatload_patches._patch_connections_manager(str(work), eol_patch_fn=ap._patch_file_eol)
            self.assertEqual(cm_path.read_bytes(), cm_p1)
            self.assertEqual(cpp_path.read_bytes(), cpp_p1)

            # Manifest hotfix Pass 1 & Pass 2
            ap.inject_bypass_boot_and_manifest_hotfixes(str(work))
            man_p1 = manifest_path.read_bytes()
            man_txt = _read_norm(manifest_path)
            self.assertEqual(man_txt.count("android.permission.SCHEDULE_EXACT_ALARM"), 1)
            self.assertIn("org.colgram.core.ColgramBootReceiver", man_txt)
            self.assertIn("org.telegram.messenger.ColgramNotificationListenerService", man_txt)
            ET.fromstring(man_txt)

            ap.inject_bypass_boot_and_manifest_hotfixes(str(work))
            self.assertEqual(manifest_path.read_bytes(), man_p1)


if __name__ == "__main__":
    unittest.main()
