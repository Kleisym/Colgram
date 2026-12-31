# -*- coding: utf-8 -*-
"""CG85 contract & 2-pass idempotency tests for reaction/mention/reply read persistence."""
from __future__ import annotations

import hashlib
import os
import pathlib
import re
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
import cg84_newyear_fullstack_patches as cg84  # noqa: E402
import cg85_reaction_mention_read_persist_patches as cg85  # noqa: E402

TG_SRC = ROOT / "Telegram-Src"
MSG_REL = "TMessagesProj/src/main/java/org/telegram/messenger"
UI_REL = "TMessagesProj/src/main/java/org/telegram/ui"
TARGET_RELS = (
    f"{MSG_REL}/MessagesController.java",
    f"{MSG_REL}/MessagesStorage.java",
    f"{MSG_REL}/TopicsController.java",
    f"{UI_REL}/ChatActivity.java",
)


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


def _cg85_markers() -> list[str]:
    src = _read(SCRIPTS / "cg85_reaction_mention_read_persist_patches.py")
    return sorted(set(re.findall(r"COLGRAM_CG85_[A-Z0-9_]+", src)))


class TestCg85ReactionMentionReadPersistContracts(unittest.TestCase):
    def test_01_local_read_store_and_bridge_symbols(self):
        lrs = _read(ROOT / "colgram-core/src/main/java/org/colgram/core/ColgramLocalReadStore.java")
        for sym in (
            "isDialogObjectClamped(Object dialogObj)",
            "markDialogObjectClamped(Object dialogObj)",
            "recordLocalMessageReactionRead(",
            "recordLocalReactionsCleared(",
            "isReactionLocallyRead(",
            "onServerReactionRemoved(",
            "hasLocalReactionState(",
            "clampServerUnreadReactionsCount(",
            "hasPendingReactionReads(",
            "getPendingReactionFlushDialogs(",
            "recordLocalPollVotesCleared(",
            "clampServerUnreadPollVotesCount(",
            "recordLocalTopicMentionsRead(",
            "clampServerTopicUnreadMentionsCount(",
            "boolean allowClearCaughtUp",
            "CLAMPED_DIALOG_OBJECTS",
            "MAX_READ_REACTION_MSGS_PER_DIALOG = 512",
            'KEY_REACT_SUPPRESSED_PREFIX = "rsc_"',
            'KEY_TOPIC_REACT_SUPPRESSED_PREFIX = "trsc_"',
            'KEY_REACT_ALL_TIME_PREFIX = "rat_"',
            'KEY_TOPIC_REACT_ALL_TIME_PREFIX = "trat_"',
            'KEY_REACT_MSG_DATES_PREFIX = "rmd_"',
            'KEY_POLL_SUPPRESSED_PREFIX = "psc_"',
            'KEY_TOPIC_POLL_SUPPRESSED_PREFIX = "tpsc_"',
            'KEY_TOPIC_MENTION_WM_PREFIX = "tmwm_"',
        ):
            self.assertIn(sym, lrs, sym)

        br = _read(SCRIPTS / "templates/ColgramNativeColemailerBridge.java")
        fetch_fn = _extract_method(br, "private static void fetchMentionsPage(")
        self.assertIn("locallyReadNonSpamInPage", fetch_fn)
        self.assertIn("ColgramLocalReadStore.isMentionLocallyRead", fetch_fn)
        self.assertIn("clampServerUnreadMentionsCount(", fetch_fn)

        finish_fn = _extract_method(br, "private static void finishClearPings(")
        self.assertIn("int locallyReadNonSpam", finish_fn)
        self.assertIn("locallyReadNonSpam == 0", finish_fn)
        self.assertNotIn("shouldStayOffline()", finish_fn)
        self.assertIn("scanned == 0 && serverTotalCount > 0", finish_fn)
        self.assertIn("clearServerUnreadMentions(account, dialogId);", finish_fn)
        self.assertIn("ColgramGhostMode.runAllowingSpamMentionClear(", finish_fn)

        ap = _read(SCRIPTS / "apply-patches.py")
        self.assertIn("cg85_reaction_mention_read_persist_patches", ap)

    def test_02_eol_discipline(self):
        for rel in (
            "colgram-core/src/main/java/org/colgram/core/ColgramLocalReadStore.java",
            "scripts/cg85_reaction_mention_read_persist_patches.py",
            "scripts/test_cg85_reaction_mention_read_persist_contracts.py",
            "tests/java/org/colgram/core/ColgramCg85ReactionMentionPersistTest.java",
        ):
            raw = (ROOT / rel).read_bytes()
            self.assertNotIn(b"\r", raw, f"CR found in LF file: {rel}")

        if os.name == "nt":
            br_raw = (SCRIPTS / "templates/ColgramNativeColemailerBridge.java").read_bytes()
            crlf = br_raw.count(b"\r\n")
            lf_only = br_raw.count(b"\n") - crlf
            self.assertGreater(crlf, 0)
            self.assertEqual(0, lf_only, "Bare LF found in Windows CRLF template")

    def test_03_cg85_patcher_two_pass_and_prior_patchers_idempotent(self):
        if not TG_SRC.is_dir() or not all((TG_SRC / rel).is_file() for rel in TARGET_RELS):
            self.skipTest("Telegram-Src target files absent")

        with tempfile.TemporaryDirectory(prefix="cg85-verify-") as tmp:
            work = pathlib.Path(tmp)
            for rel in TARGET_RELS:
                dst = work / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(TG_SRC / rel, dst)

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

            c1 = cg85.apply(str(work), eol_patch_fn=_strict_eol_patcher)
            self.assertEqual([], misses, f"CG85 pass-1 misses: {misses}")
            self.assertGreaterEqual(c1, 0)
            shas_p1 = {rel: _sha256(work / rel) for rel in TARGET_RELS}

            c2 = cg85.apply(str(work), eol_patch_fn=_strict_eol_patcher)
            self.assertEqual([], misses, f"CG85 pass-2 misses: {misses}")
            self.assertEqual(0, c2)
            for rel in TARGET_RELS:
                self.assertEqual(shas_p1[rel], _sha256(work / rel), f"Pass-2 mutated {rel}")

            combined = "\n".join(_read(work / rel) for rel in TARGET_RELS)
            markers = _cg85_markers()
            self.assertGreater(len(markers), 40, "Expected CG85 markers")
            for marker in markers:
                self.assertIn(marker, combined, f"Missing marker after CG85 apply: {marker}")

            # Ensure MessagesController keeps cg24 split adjacency intact.
            mc_txt = _read(work / f"{MSG_REL}/MessagesController.java")
            flush_sig = "public void colgramFlushPendingLocalReadsIfGhostOff()"
            clamp_sig = "private void colgramClampDialogLocalRead("
            i_flush = mc_txt.find(flush_sig)
            i_clamp = mc_txt.find(clamp_sig)
            self.assertGreater(i_flush, 0)
            self.assertGreater(i_clamp, i_flush)

            # Verify prior patchers remain 0-change idempotent on top of CG85.
            def _existing_only_patcher(filepath, target, replacement, desc=""):
                if not os.path.isfile(filepath):
                    return False
                return _strict_eol_patcher(filepath, target, replacement, desc)

            msg_dir = str(work / MSG_REL)
            ui_dir = str(work / UI_REL)

            self.assertFalse(cg65_antiping_patches._patch_messages_controller(str(work), eol_patch_fn=_existing_only_patcher))
            self.assertFalse(cg65_antiping_patches._patch_messages_storage(str(work), eol_patch_fn=_existing_only_patcher))
            self.assertFalse(cg65_antiping_patches._patch_chat_activity(str(work), eol_patch_fn=_existing_only_patcher))

            self.assertEqual(0, cg74_ghost_read_patches._patch_messages_controller(msg_dir, _existing_only_patcher))
            self.assertEqual(0, cg74_ghost_read_patches._patch_messages_storage(msg_dir, _existing_only_patcher))
            self.assertEqual(0, cg74_ghost_read_patches._patch_topics_controller(msg_dir, _existing_only_patcher))

            self.assertEqual(0, cg81_audit_fixes_patches._patch_messages_controller(msg_dir, eol_patch_fn=_existing_only_patcher))
            self.assertEqual(0, cg81_audit_fixes_patches._patch_messages_storage(msg_dir, eol_patch_fn=_existing_only_patcher))
            self.assertEqual(0, cg81_audit_fixes_patches._patch_topics_controller(msg_dir, eol_patch_fn=_existing_only_patcher))
            self.assertEqual(0, cg81_audit_fixes_patches._patch_chat_activity(ui_dir, eol_patch_fn=_existing_only_patcher))

            self.assertEqual(0, cg82.apply(str(work), eol_patch_fn=_existing_only_patcher))
            for rel in (
                "TMessagesProj/src/main/java/org/telegram/DispatchQueuePriority.java",
                f"{MSG_REL}/AppGlobalConfig.java",
                f"{MSG_REL}/ApplicationLoader.java",
                f"{MSG_REL}/DownloadController.java",
                f"{MSG_REL}/FileLoadOperation.java",
                f"{MSG_REL}/FileLoader.java",
                f"{MSG_REL}/FileLoaderPriorityQueue.java",
                f"{MSG_REL}/ImageLoader.java",
                f"{MSG_REL}/NotificationsController.java",
                f"{MSG_REL}/SendMessagesHelper.java",
                f"{MSG_REL}/TranslateController.java",
                f"{MSG_REL}/utils/BitmapsCache.java",
                f"{MSG_REL}/video/WebmEncoder.java",
                f"{UI_REL}/Cells/ChatMessageCell.java",
                f"{UI_REL}/Cells/StickerEmojiCell.java",
                f"{UI_REL}/Components/AnimatedEmojiDrawable.java",
                f"{UI_REL}/Components/AnimatedFileDrawable.java",
                f"{UI_REL}/Components/EmojiPacksAlert.java",
                f"{UI_REL}/Components/EmojiView.java",
                f"{UI_REL}/Components/RLottieDrawable.java",
                f"{UI_REL}/Components/StickersAlert.java",
                f"{UI_REL}/Components/TranscribeButton.java",
                f"{UI_REL}/Components/TranslateAlert2.java",
                f"{UI_REL}/DialogsActivity.java",
                f"{UI_REL}/MainTabsActivity.java",
            ):
                src = TG_SRC / rel
                if src.is_file():
                    dst = work / rel
                    dst.parent.mkdir(parents=True, exist_ok=True)
                    shutil.copy2(src, dst)
            self.assertFalse(cg84.apply(str(work), eol_patch_fn=_existing_only_patcher))
            self.assertEqual([], misses, f"Prior patcher misses on top of CG85: {misses}")


if __name__ == "__main__":
    unittest.main(verbosity=2)
