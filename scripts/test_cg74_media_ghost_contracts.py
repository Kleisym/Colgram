# -*- coding: utf-8 -*-
"""Contract and 2-pass idempotency tests for CG74 media, stickers, cache, and Ghost local read."""
from __future__ import annotations

import pathlib
import shutil
import sys
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import cg74_ghost_read_patches as cg74_ghost  # noqa: E402
import cg74_media_reliability_patches as cg74_media  # noqa: E402

TG_SRC = ROOT / "Telegram-Src"
CORE_DIR = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"

MEDIA_TARGETS = (
    "TMessagesProj/src/main/java/org/telegram/messenger/FileLoadOperation.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/FileLoader.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/FileLoaderPriorityQueue.java",
    "TMessagesProj/src/main/java/org/telegram/ui/ProfileActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Components/ProfileGalleryView.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/FileRefController.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/ImageReceiver.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/ImageLoader.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/AutoDeleteMediaTask.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/FilePathDatabase.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Components/AnimatedEmojiDrawable.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Components/AnimatedFileDrawable.java",
    "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java",
)

GHOST_TARGETS = (
    "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/TopicsController.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/NotificationsController.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Stories/StoriesController.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Stories/StoriesStorage.java",
    "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/FeedReports.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/LocationController.java",
)


def _read(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


class TestCg74MediaGhostContracts(unittest.TestCase):
    def test_01_core_and_templates_cg74_symbols(self):
        cfg = _read(CORE_DIR / "ColgramConfig.java")
        self.assertIn("isGhostAutoFlushOnDisableEnabled(", cfg)
        self.assertIn("setGhostAutoFlushOnDisableEnabled(", cfg)

        lrs = _read(CORE_DIR / "ColgramLocalReadStore.java")
        for sym in (
            "recordGhostOnlyRead(",
            "isGhostOnlyDialog(",
            "getFlushableWatermarksSnapshot(",
            "recordLocalTopicRead(",
            "getLocalTopicReadMax(",
            "recordLocalReactionsRead(",
            "shouldClampUnreadReactions(",
            "recordLocalPollVotesRead(",
            "shouldClampUnreadPollVotes(",
            "recordLocalStoryRead(",
            "getLocalStoryReadMax(",
            "recordLocalContentRead(",
            "isContentLocallyRead(",
        ):
            self.assertIn(sym, lrs, sym)

        bridge = _read(SCRIPTS / "templates" / "ColgramNativeColemailerBridge.java")
        self.assertTrue(
            "runAllowingSpamMentionClear(" in bridge
            or "final boolean allowInGhost = explicitUserAction;" in bridge,
            "Bridge must guard Ghost Read mention clears explicitly",
        )
        self.assertIn("ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled()", bridge)

        settings = _read(SCRIPTS / "templates" / "ColgramSettingsActivity.java")
        self.assertIn("isGhostAutoFlushOnDisableEnabled()", settings)
        self.assertIn("Отправлять прочтения при выходе из невидимки", settings)

        ap = _read(SCRIPTS / "apply-patches.py")
        self.assertIn("cg74_media_reliability_patches", ap)
        self.assertIn("cg74_ghost_read_patches", ap)
        ap_code_lines = "\n".join(
            ln for ln in ap.splitlines() if not ln.lstrip().startswith("#")
        )
        self.assertNotIn("ignoreSetOnline = true;", ap_code_lines)

        for mod_name in ("cg74_media_reliability_patches.py", "cg74_ghost_read_patches.py"):
            raw = (SCRIPTS / mod_name).read_bytes()
            self.assertEqual(0, raw.count(b"\r"), f"{mod_name} must be pure LF")

    def test_02_patch_modules_two_pass_idempotency_and_markers(self):
        if not (TG_SRC / "TMessagesProj").is_dir():
            self.skipTest("Telegram-Src absent")

        all_targets = sorted(set(MEDIA_TARGETS) | set(GHOST_TARGETS))
        with tempfile.TemporaryDirectory(prefix="cg74-patch-") as tmp:
            work = pathlib.Path(tmp)
            for rel in all_targets:
                src = TG_SRC / rel
                dst = work / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(src, dst)

            cg74_media.apply(str(work))
            cg74_ghost.apply(str(work))
            pass1 = {rel: (work / rel).read_bytes() for rel in all_targets}

            self.assertEqual(0, cg74_media.apply(str(work)))
            self.assertEqual(0, cg74_ghost.apply(str(work)))
            for rel in all_targets:
                self.assertEqual(pass1[rel], (work / rel).read_bytes(), f"Non-idempotent on {rel}")

            flo = _read(work / "TMessagesProj/src/main/java/org/telegram/messenger/FileLoadOperation.java")
            self.assertIn("colgram-cg74-byte-budget-cap", flo)
            self.assertIn("colgram-cg74-cancel-callback-guard", flo)
            self.assertIn("colgram-cg74-zero-byte-guard", flo)

            fl = _read(work / "TMessagesProj/src/main/java/org/telegram/messenger/FileLoader.java")
            self.assertIn("colgram-cg74-no-priority-downgrade", fl)
            self.assertIn("colgram-cg74-delete-invalidate-dircache", fl)

            frc = _read(work / "TMessagesProj/src/main/java/org/telegram/messenger/FileRefController.java")
            self.assertIn("TL_inputStickerSetThumb", frc)
            self.assertIn("colgram-cg74-avatar-stickerset-key", frc)
            self.assertIn("colgram-cg74-photos-peer-ref", frc)

            il = _read(work / "TMessagesProj/src/main/java/org/telegram/messenger/ImageLoader.java")
            self.assertIn("colgram-cg74-cancel-all-decode-queues", il)
            self.assertIn("colgram-cg74-sticker-retry-and-cachetype", il)
            self.assertIn("registerMediaRecoveryListener(", il)

            ir = _read(work / "TMessagesProj/src/main/java/org/telegram/messenger/ImageReceiver.java")
            self.assertIn("void colgramMarkLoadFailed()", ir)

            prof = _read(work / "TMessagesProj/src/main/java/org/telegram/ui/ProfileActivity.java")
            self.assertIn("colgram-cg74-profile-user-avatar-prio", prof)

            mc = _read(work / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java")
            self.assertIn("colgram-cg74-dialog-photos-user-err", mc)
            self.assertIn("colgram-cg74-ghost-only-read", mc)
            self.assertIn("colgram-cg74-flushable-watermarks", mc)
            self.assertIn("colgram-cg74-clamp-dialog-full", mc)
            ghost_conn = mc.split("public void colgramOnConnectedGhostOffline()", 1)[1].split(
                "private void sendColgramGhostOfflineNow()", 1
            )[0]
            self.assertNotIn("ignoreSetOnline = true;", ghost_conn)
            timer_block = mc.split("boolean colgramGhostOffline =", 1)[1].split("} else {", 1)[0]
            self.assertNotIn("ignoreSetOnline = true;", timer_block)

            adm = _read(work / "TMessagesProj/src/main/java/org/telegram/messenger/AutoDeleteMediaTask.java")
            self.assertIn("isUiEssentialCacheAsset(", adm)

            fpdb = _read(work / "TMessagesProj/src/main/java/org/telegram/messenger/FilePathDatabase.java")
            self.assertIn("colgram-cg74-verify-cached-path", fpdb)

            aed = _read(work / "TMessagesProj/src/main/java/org/telegram/ui/Components/AnimatedEmojiDrawable.java")
            self.assertIn("colgram-cg74-emoji-svgthumb-check", aed)

            cm = _read(work / "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java")
            self.assertIn("TL_messages_reportFeedEvents", cm)
            self.assertIn("TL_messages_markDialogUnread", cm)
            self.assertIn("colgram-cg74-dc-options-10arg", cm)

            fr = _read(work / "TMessagesProj/src/main/java/org/telegram/messenger/FeedReports.java")
            self.assertIn("colgram-cg74-feed-reports-event-ghost", fr)


if __name__ == "__main__":
    unittest.main()
