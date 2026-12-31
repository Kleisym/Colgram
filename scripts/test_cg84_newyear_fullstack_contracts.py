# -*- coding: utf-8 -*-
"""CG84 New Year Full-Stack Release contract & hygiene tests (pure LF)."""
from __future__ import annotations

import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent
TG_SRC = ROOT / "Telegram-Src" / "TMessagesProj" / "src" / "main" / "java"
CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
TEMPLATES = ROOT / "scripts" / "templates"


def _read(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


class TestCg84Contracts(unittest.TestCase):
    def test_01_owned_cg84_files_pure_lf(self):
        for p in (
            ROOT / "scripts/cg84_newyear_fullstack_patches.py",
            ROOT / "tests/java/org/colgram/core/ColgramCg84NewYearFullStackTest.java",
            pathlib.Path(__file__).resolve(),
        ):
            raw = p.read_bytes()
            self.assertNotIn(b"\r", raw, f"Expected pure LF in {p.name}")

    def test_02_track_a_sticker_speed_markers(self):
        self.assertIn("COLGRAM_CG84_STICKER_DRAW_LIVE = 1", _read(TG_SRC / "org/telegram/ui/Cells/StickerEmojiCell.java"))
        self.assertIn("COLGRAM_CG84_STICKER_SKIP_REMOTE_THUMB = 1", _read(TG_SRC / "org/telegram/ui/Cells/StickerEmojiCell.java"))
        self.assertIn("COLGRAM_CG84_EMOJIPACKS_SKIP_THUMB = 1", _read(TG_SRC / "org/telegram/ui/Components/EmojiPacksAlert.java"))
        self.assertIn("COLGRAM_CG84_EMOJIPACKS_PREWARM = 1", _read(TG_SRC / "org/telegram/ui/Components/EmojiPacksAlert.java"))
        self.assertIn("COLGRAM_CG84_CHAT_VIDEO_STICKER_SKIP_THUMB = 1", _read(TG_SRC / "org/telegram/ui/Cells/ChatMessageCell.java"))
        self.assertIn("COLGRAM_CG84_ANIM_EMOJI_DRAW_LIVE = 1", _read(TG_SRC / "org/telegram/ui/Components/AnimatedEmojiDrawable.java"))
        self.assertIn("COLGRAM_CG84_EMOJI_FETCH_NO_IDLE = 1", _read(TG_SRC / "org/telegram/ui/Components/AnimatedEmojiDrawable.java"))
        self.assertIn("COLGRAM_CG84_STICKER_PRIORITY_HIGH = 1", _read(TG_SRC / "org/telegram/messenger/ImageLoader.java"))
        self.assertIn("COLGRAM_CG84_WEBM_STICKER_STREAM_HIGH = 1", _read(TG_SRC / "org/telegram/messenger/ImageLoader.java"))
        self.assertIn("COLGRAM_CG84_ANTI_LIFO_NORMAL_BAND = 1", _read(TG_SRC / "org/telegram/messenger/FileLoaderPriorityQueue.java"))
        self.assertIn("COLGRAM_CG84_SMALL_QUEUE_CAP = 1", _read(TG_SRC / "org/telegram/messenger/FileLoaderPriorityQueue.java"))
        self.assertIn("COLGRAM_CG84_IMMEDIATE_SMALL_QUEUE = 1", _read(TG_SRC / "org/telegram/messenger/FileLoader.java"))
        self.assertIn("COLGRAM_CG84_MEDIUM_STICKER_CHUNKS = 1", _read(TG_SRC / "org/telegram/messenger/FileLoadOperation.java"))
        self.assertIn("COLGRAM_CG84_STRIPE_SINGLE_CHUNK = 1", _read(TG_SRC / "org/telegram/messenger/FileLoadOperation.java"))
        self.assertIn("COLGRAM_CG84_CDN_ALLOW_NETPULSE_V2 = 1", _read(TG_SRC / "org/telegram/messenger/FileLoadOperation.java"))
        self.assertIn("COLGRAM_CG84_AFD_LIVE_FALLBACK = 1", _read(TG_SRC / "org/telegram/ui/Components/AnimatedFileDrawable.java"))
        self.assertIn("COLGRAM_CG84_BITMAPSCACHE_ALL_PERF = 1", _read(TG_SRC / "org/telegram/messenger/utils/BitmapsCache.java"))
        self.assertIn("COLGRAM_CG84_RLOTTIE_POOLS_FAST = 1", _read(TG_SRC / "org/telegram/ui/Components/RLottieDrawable.java"))
        self.assertIn("COLGRAM_CG84_RLOTTIE_META_STRINGREADER = 1", _read(TG_SRC / "org/telegram/ui/Components/RLottieDrawable.java"))
        self.assertIn("COLGRAM_CG84_RLOTTIE_CACHE_PRIO = 1", _read(TG_SRC / "org/telegram/ui/Components/RLottieDrawable.java"))
        self.assertIn("COLGRAM_CG84_DQP_PRIO = 1", _read(TG_SRC / "org/telegram/DispatchQueuePriority.java"))
        self.assertIn("COLGRAM_CG84_STICKERS_ALERT_PREWARM = 1", _read(TG_SRC / "org/telegram/ui/Components/StickersAlert.java"))
        self.assertIn("COLGRAM_CG84_EMOJIVIEW_PREWARM = 1", _read(TG_SRC / "org/telegram/ui/Components/EmojiView.java"))
        self.assertIn("COLGRAM_CG84_EFFECTIVE_LIVE_RTT = 1", _read(TG_SRC / "org/telegram/messenger/ApplicationLoader.java"))

    def test_03_track_b_animated_free_premium_markers(self):
        self.assertIn("COLGRAM_CG84_WEBM_STICKER_ENCODER = 1", _read(TG_SRC / "org/telegram/messenger/video/WebmEncoder.java"))
        self.assertIn("COLGRAM_CG84_WEBM_STICKER_ENCODER_V2 = 1", _read(TG_SRC / "org/telegram/messenger/video/WebmEncoder.java"))
        self.assertIn("COLGRAM_CG36_FREE_PREM_STICKER_PIPELINE_V3 = 1", _read(TG_SRC / "org/telegram/messenger/SendMessagesHelper.java"))
        self.assertIn("COLGRAM_CG36_FREE_PREM_STICKER_PIPELINE_V4 = 1", _read(TG_SRC / "org/telegram/messenger/SendMessagesHelper.java"))
        self.assertIn("COLGRAM_CG84_TRANSLATE_ALT_FALLBACK = 1", _read(TG_SRC / "org/telegram/ui/Components/TranslateAlert2.java"))
        self.assertIn("COLGRAM_CG84_TRANSLATE_CTRL_LOCAL = 1", _read(TG_SRC / "org/telegram/messenger/TranslateController.java"))
        self.assertIn("COLGRAM_CG84_LOCAL_STT_FIRST = 1", _read(TG_SRC / "org/telegram/ui/Components/TranscribeButton.java"))
        ca = _read(TG_SRC / "org/telegram/ui/ChatActivity.java")
        for m in ("COLGRAM_CG84_NOFW_CAN_COPY = 1", "COLGRAM_CG84_NOFW_CAN_SAVE = 1", "COLGRAM_CG84_NOFW_SELECT_COPY = 1"):
            self.assertIn(m, ca)
        self.assertIn("COLGRAM_CG84_NOFW_LOCAL_FWD_COPY = 1", _read(TG_SRC / "org/telegram/messenger/SendMessagesHelper.java"))
        ag = _read(TG_SRC / "org/telegram/messenger/AppGlobalConfig.java")
        self.assertEqual(ag.count(".range(10000, Integer.MAX_VALUE)"), 4)

    def test_04_track_c_and_d_core_ui_and_vendor_fixes(self):
        flo = _read(TG_SRC / "org/telegram/messenger/FileLoadOperation.java")
        for m in ("COLGRAM_CG84_WATCHDOG_REARM_PIPELINED = 1", "COLGRAM_CG84_WATCHDOG_DISCARD_EXACT_SLOT = 1", "COLGRAM_CG84_LOCK_ACTIVE_TEMP = 1", "COLGRAM_CG84_UNLOCK_ACTIVE_TEMP = 1"):
            self.assertIn(m, flo)
        self.assertIn("COLGRAM_CG84_DEDUP_SIZE_GUARD = 1", _read(TG_SRC / "org/telegram/messenger/FileLoader.java"))
        self.assertIn("COLGRAM_CG84_CUSTOM_EMOJI_STICKER_KIND = 1", _read(TG_SRC / "org/telegram/messenger/DownloadController.java"))
        mc = _read(TG_SRC / "org/telegram/messenger/MessagesController.java")
        for m in ("COLGRAM_CG84_NO_UI_GETCHATSYNC_1 = 1", "COLGRAM_CG84_NO_UI_GETCHATSYNC_2 = 1", "COLGRAM_CG84_MENTION_FLUSH_CHUNK_100 = 1"):
            self.assertIn(m, mc)
        da = _read(TG_SRC / "org/telegram/ui/DialogsActivity.java")
        for m in ("COLGRAM_CG84_COMMUNITY_TITLE_GUARD = 1", "COLGRAM_CG84_DIALOGS_BLUR_IDLE_CAPTURE = 1", "COLGRAM_CG84_DIALOGS_BLUR_ALLOW_IDLE_SNAP = 1"):
            self.assertIn(m, da)
        ca = _read(TG_SRC / "org/telegram/ui/ChatActivity.java")
        for m in ("COLGRAM_CG84_CHAT_BLUR_IDLE_CAPTURE = 1", "COLGRAM_CG84_CHAT_BLUR_ALLOW_IDLE_SNAP = 1"):
            self.assertIn(m, ca)
        self.assertIn("COLGRAM_CG84_EDITED_REMOVE_REAL_DID = 1", _read(TG_SRC / "org/telegram/messenger/NotificationsController.java"))
        mta = _read(TG_SRC / "org/telegram/ui/MainTabsActivity.java")
        self.assertIn("COLGRAM_CG84_PROJECTED_CHATS_POS = 1", mta)
        self.assertIn("COLGRAM_CG84_NEWS_SETTINGS_LONGPRESS = 1", mta)

        # Core/template/vendor invariants
        self.assertIn("removeLocalMentionReadIds(", _read(TEMPLATES / "ColgramNativeColemailerBridge.java"))
        self.assertIn("ColgramUiKit.addOnDismissListener(", _read(TEMPLATES / "ColgramPluginsActivity.java"))
        self.assertIn("ColgramUiKit.addOnDismissListener(", _read(TEMPLATES / "ColgramSubscriptionControls.java"))
        self.assertIn("ColgramUiKit.addOnDismissListener(", _read(TEMPLATES / "ColgramAntiReactionsHelper.java"))
        self.assertIn("ColgramUiKit.addOnDismissListener(", _read(TEMPLATES / "ColgramEditHistorySheet.java"))
        self.assertIn("ColgramUiKit.addOnDismissListener(", _read(TEMPLATES / "ColgramLocalProfileActivity.java"))
        self.assertIn("resolveGuideBrandLabel()", _read(TEMPLATES / "ColgramSpotlightOverlay.java"))
        self.assertIn("лимит 256 МБ", _read(TEMPLATES / "ColgramBroadcastActivity.java"))
        self.assertIn("releaseResources(true, failedGen)", _read(ROOT / "vendor/colgram-singbox/src/main/java/org/colgram/singbox/ColgramVpnService.java"))
        nv = _read(ROOT / "vendor/colgram-llama/cpp/nexus/nexus_qwen3vl_vision.cpp")
        self.assertIn("static_cast<double>(h_bar) * w_bar", nv)
        self.assertIn("pos_grid_ == 0", nv)


if __name__ == "__main__":
    unittest.main()
