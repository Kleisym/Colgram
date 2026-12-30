# -*- coding: utf-8 -*-
"""CG82 contract & 2-pass idempotency tests for server-side Anti-Ping @ mention clearing."""
from __future__ import annotations

import hashlib
import os
import pathlib
import shutil
import sys
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import cg65_antiping_patches  # noqa: E402
import cg74_ghost_read_patches  # noqa: E402
import cg81_audit_fixes_patches  # noqa: E402
import cg82_antiping_server_clear_patches as cg82  # noqa: E402

TG_SRC = ROOT / "Telegram-Src"
MC_REL = "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java"


def _read(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


def _extract_method(src: str, sig: str) -> str:
    idx = src.find(sig)
    if idx < 0:
        raise AssertionError(f"Method not found: {sig}")
    brace = src.find("{", idx)
    depth = 0
    for pos in range(brace, len(src)):
        ch = src[pos]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return src[idx : pos + 1]
    raise AssertionError(f"Unbalanced braces in {sig}")


def _sha256(path: pathlib.Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


class TestCg82AntiPingServerClearContracts(unittest.TestCase):
    def test_01_bridge_unblocks_ghost_online_and_tracks_server_mentions(self):
        br = _read(SCRIPTS / "templates" / "ColgramNativeColemailerBridge.java")
        for sym in (
            "serverUnreadMentionsByAccount",
            "recentlyServerClearedMsgKeys",
            "MAX_READ_CONTENTS_CHUNK = 100",
            "RECENT_SERVER_CLEAR_TTL_MS = 300_000L",
            "recordServerUnreadMentions(",
            "clearServerUnreadMentions(",
            "decrementServerUnreadMentions(",
            "getKnownServerUnreadMentions(",
            "reconcileDialogMentionsIfNeeded(int account, long dialogId, int serverMentionsCount)",
            "reconcilePendingMentionsOnConnect(",
            "dispatchDiscoveredServerMentions(",
            "TL_messages_getPeerDialogs",
            "TL_messageActionPinMessage",
        ):
            self.assertIn(sym, br, sym)

        mark_fn = _extract_method(br, "private static void markMessageIdsReadWithRetry(")
        self.assertNotIn("shouldStayOffline()", mark_fn)
        self.assertNotIn("suppressed auto-clear mention RPC under Ghost Online", mark_fn)
        self.assertIn("filterAndMarkRecentServerCleared(", mark_fn)
        self.assertIn("unmarkRecentServerCleared(", mark_fn)
        self.assertIn("MAX_READ_CONTENTS_CHUNK", mark_fn)
        self.assertIn("decrementServerUnreadMentions(", mark_fn)
        self.assertIn("ColgramGhostMode.runAllowingSpamMentionClear(send);", mark_fn)

        fetch_fn = _extract_method(br, "private static void fetchMentionsPage(")
        self.assertNotIn("shouldStayOffline()", fetch_fn)
        self.assertIn("m.mentioned = true;", fetch_fn)
        self.assertIn("TL_messageActionPinMessage", fetch_fn)
        self.assertIn("if (!idsToMarkServer.isEmpty() && (userInitiated || autoClearOn))", fetch_fn)

        finish_fn = _extract_method(br, "private static void finishClearPings(")
        self.assertNotIn("shouldStayOffline()", finish_fn)
        self.assertIn("scanned == 0 && serverTotalCount > 0", finish_fn)
        self.assertIn("clearServerUnreadMentions(account, dialogId);", finish_fn)
        self.assertIn("ColgramGhostMode.runAllowingSpamMentionClear(", finish_fn)

        notif_fn = _extract_method(br, "private static boolean shouldSuppressNotificationInternal(")
        self.assertNotIn("if (dFcm != null && dFcm.unread_mentions_count > 0)", notif_fn)
        self.assertIn("enqueueServerSpamMentionClear(account, dialogId, msg.id);", notif_fn)
        self.assertIn("reconcileDialogMentionsIfNeeded(account, dialogId, srv);", notif_fn)

        clear_all_fn = _extract_method(br, "public static void clearAllUnreadSpamPings(")
        self.assertIn("TL_messages_getPeerDialogs", clear_all_fn)
        self.assertIn("DialogObject.initDialog(d);", clear_all_fn)

    def test_02_ui_and_core_and_eols(self):
        sg = _read(ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core" / "ColgramSpamGuard.java")
        self.assertIn("занимаемся", sg)
        self.assertIn("вашего|вашей|ваших|твоего|твоей|твоих", sg)

        anti = _read(SCRIPTS / "templates" / "ColgramAntiSpamActivity.java")
        self.assertIn("reconcilePendingMentionsOnConnect(currentAccount, true);", anti)

        settings = _read(SCRIPTS / "templates" / "ColgramSettingsActivity.java")
        self.assertIn("reconcilePendingMentionsOnConnect(currentAccount, true);", settings)
        self.assertIn("и в обычном Telegram", settings)

        ap = _read(SCRIPTS / "apply-patches.py")
        self.assertIn("cg82_antiping_server_clear_patches", ap)

        for rel in (
            "colgram-core/src/main/java/org/colgram/core/ColgramSpamGuard.java",
            "scripts/cg82_antiping_server_clear_patches.py",
            "scripts/test_cg82_antiping_server_clear_contracts.py",
            "tests/java/org/colgram/core/ColgramCg82ServerAntiPingTest.java",
        ):
            self.assertNotIn(b"\r", (ROOT / rel).read_bytes(), f"CR found in LF file: {rel}")

        if os.name == "nt":
            br_raw = (SCRIPTS / "templates" / "ColgramNativeColemailerBridge.java").read_bytes()
            crlf = br_raw.count(b"\r\n")
            lf_only = br_raw.count(b"\n") - crlf
            self.assertGreater(crlf, 0)
            self.assertEqual(0, lf_only)

    def test_03_cg82_patcher_two_pass_idempotency_and_prior_markers_preserved(self):
        mc_src = TG_SRC / MC_REL
        if not mc_src.is_file():
            self.skipTest("Telegram-Src absent")

        with tempfile.TemporaryDirectory(prefix="cg82-mc-") as tmp:
            work = pathlib.Path(tmp)
            dst = work / MC_REL
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(mc_src, dst)

            misses: list[str] = []

            def _strict_eol_patcher(filepath, target, replacement, desc=""):
                if not os.path.isfile(filepath):
                    misses.append(f"MISSING:{desc}")
                    return False
                with open(filepath, "r", encoding="utf-8", errors="ignore", newline="") as fh:
                    raw = fh.read()
                eol = "\r\n" if "\r\n" in raw else "\n"
                norm = raw.replace("\r\n", "\n")
                old_n = target.replace("\r\n", "\n")
                new_n = replacement.replace("\r\n", "\n")
                if new_n == old_n or new_n in norm:
                    return False
                if old_n not in norm:
                    misses.append(desc)
                    return False
                with open(filepath, "w", encoding="utf-8", newline="") as fh:
                    fh.write(norm.replace(old_n, new_n, 1).replace("\n", eol))
                return True

            c1 = cg82.apply(str(work), eol_patch_fn=_strict_eol_patcher)
            self.assertEqual([], misses, f"CG82 pass-1 misses: {misses}")
            self.assertGreaterEqual(c1, 0)
            sha1 = _sha256(dst)

            c2 = cg82.apply(str(work), eol_patch_fn=_strict_eol_patcher)
            self.assertEqual([], misses, f"CG82 pass-2 misses: {misses}")
            self.assertEqual(0, c2)
            self.assertEqual(sha1, _sha256(dst))

            txt = _read(dst)
            for marker in (
                "COLGRAM_CG82_CLAMP_INIT_DIALOG_ID = 1",
                "COLGRAM_CG82_RECORD_SERVER_MENTIONS = 1",
                "COLGRAM_CG82_PEER_DIALOG_RAW_RECONCILE = 1",
                "COLGRAM_CG82_CHDIFF_TOOLONG_INIT_ID = 1",
                "COLGRAM_CG82_FILTERS_RECONCILE = 1",
                "COLGRAM_CG82_RELOAD_READ_RECONCILE = 1",
                "COLGRAM_CG82_RESET_DIALOGS_RECONCILE = 1",
                "COLGRAM_CG82_LOADED_DIALOGS_RECONCILE = 1",
                "COLGRAM_CG82_DIALOGS_UPDATE_RECONCILE_UI = 1",
                "COLGRAM_CG82_PINNED_RECONCILE_UI = 1",
                "COLGRAM_CG82_RELOAD_MENTIONS_RAW = 1",
                "COLGRAM_CG82_MARK_MENTIONS_CLEAR_SRV = 1",
                "COLGRAM_CG82_CONNECT_RECONCILE = 1",
                # Prior markers preserved:
                "COLGRAM_CG65_ANTIPING_PEER_DIALOG_CLAMP = 1",
                "COLGRAM_CG65_ANTIPING_TOOLONG_DLG = 1",
                "COLGRAM_CG65_ANTIPING_RELOAD_MENTIONS_FRESH_COUNT = 1",
                "COLGRAM_CG68_MARK_MENTIONS_PTS = 1",
                "colgram-cg74-clamp-chdiff-tl-dlg",
                "COLGRAM_CG81_FILTERS_RECONCILE = 1",
                "COLGRAM_CG81_RESET_DIALOGS_RECONCILE = 1",
                "COLGRAM_CG81_DIALOGS_UPDATE_RECONCILE_UI = 1",
            ):
                self.assertIn(marker, txt, marker)

            # Verify cg65 / cg74 / cg81 remain no-op idempotent on top of CG82
            cg65_changed = cg65_antiping_patches._patch_messages_controller(str(work), eol_patch_fn=_strict_eol_patcher)
            self.assertFalse(cg65_changed, f"cg65 rewrote on top of cg82; misses={misses}")
            cg74_changed = cg74_ghost_read_patches._patch_messages_controller(
                str(work / "TMessagesProj/src/main/java/org/telegram/messenger"), _strict_eol_patcher
            )
            self.assertEqual(0, cg74_changed, f"cg74 rewrote on top of cg82; misses={misses}")
            cg81_changed = cg81_audit_fixes_patches._patch_messages_controller(
                str(work / "TMessagesProj/src/main/java/org/telegram/messenger"), eol_patch_fn=_strict_eol_patcher
            )
            self.assertEqual(0, cg81_changed, f"cg81 rewrote on top of cg82; misses={misses}")
            self.assertEqual([], misses, f"Prior patcher misses on top of CG82: {misses}")


if __name__ == "__main__":
    unittest.main(verbosity=2)
