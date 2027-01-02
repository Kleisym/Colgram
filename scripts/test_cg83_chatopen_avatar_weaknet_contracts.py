# -*- coding: utf-8 -*-
"""CG83 contract tests: chat-open deadlocks, 13.4.6 bottom bar, avatar infinite-load, and weak-net fixes."""
from __future__ import annotations

import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent
TG_SRC = ROOT / "Telegram-Src" / "TMessagesProj" / "src" / "main" / "java"
CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
TEMPLATES = ROOT / "scripts" / "templates"


def _read(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


class TestCg83Contracts(unittest.TestCase):
    def test_01_no_storagequeue_self_deadlocks(self):
        ca = _read(TG_SRC / "org/telegram/ui/ChatActivity.java")
        self.assertIn("colgram-cg83-no-storagequeue-self-deadlock", ca)
        start = ca.index("private void colgramStartSafeChannelAccessResolve(")
        helper = ca[start : start + 1400]
        self.assertNotIn("getChatSync(", helper)
        self.assertIn("getMessagesStorage().getChat(chatId);", helper)

        nf = _read(TEMPLATES / "ColgramNewsFeedActivity.java")
        nstart = nf.index("private void openChannelPostFromStorageFallback(")
        nhelper = nf[nstart : nstart + 900]
        self.assertNotIn("getChatSync(", nhelper)
        self.assertIn("storage.getChat(post.chatId);", nhelper)

        ms = _read(TG_SRC / "org/telegram/messenger/MessagesStorage.java")
        for marker in (
            "colgram-cg83-storage-sync-reentrant-readmax",
            "colgram-cg83-storage-sync-reentrant-pts",
            "colgram-cg83-storage-sync-reentrant-user",
            "colgram-cg83-storage-sync-reentrant-chat",
        ):
            self.assertIn(marker, ms)
        cs = (
            ms.index("public TLGen_Chat getChatSync(long chatId) {")
            if "public TLGen_Chat getChatSync(long chatId) {" in ms
            else ms.index("public TLRPC.Chat getChatSync(long chatId) {")
        )
        self.assertIn("if (Thread.currentThread() == storageQueue) {", ms[cs : cs + 220])

    def test_02_bottom_bar_and_navigation_fixes(self):
        bb = _read(TEMPLATES / "ColgramBottomBarController.java")
        self.assertIn("colgram-cg83-bottombar-tag-type-fix", bb)
        self.assertIn("Object idxTag = child.getTag();", bb)
        self.assertIn("Object keyTag = child.getTag(0x7F0A9C01);", bb)
        self.assertIn("if (keyTag instanceof String", bb)

        mta = _read(TG_SRC / "org/telegram/ui/MainTabsActivity.java")
        self.assertIn("colgram-cg83-contacts-no-news-dup", mta)
        self.assertIn("colgram-cg83-projected-replaced-fragments", mta)
        c_pos = mta.index("} else if (position == POSITION_CONTACTS) {")
        c_block = mta[c_pos : c_pos + 240]
        self.assertNotIn("new NewsActivity()", c_block)

    def test_03_chat_activity_detached_notif_and_resolve_fallback(self):
        ca = _read(TG_SRC / "org/telegram/ui/ChatActivity.java")
        self.assertIn("// colgram-cg46-chat-notif-detached-guard", ca)
        self.assertIn("// colgram-cg83-allow-detached-data-notifs", ca)
        self.assertIn("if (fragmentView == null && id == NotificationCenter.updateInterfaces)", ca)
        for marker in (
            "colgram-cg83-channel-resolve-local-fallback",
            "colgram-cg83-channel-resolve-local-fallback-ch",
            "colgram-cg83-channel-resolve-local-fallback-missing",
            "colgram-cg83-channel-resolve-local-fallback-pd",
        ):
            self.assertIn(marker, ca)

    def test_04_avatar_pipeline_fixes(self):
        ir = _read(TG_SRC / "org/telegram/messenger/ImageReceiver.java")
        for marker in (
            "colgram-cg83-reset-canceled-loading",
            "colgram-cg83-reset-canceled-loading-bmp",
            "colgram-cg83-reset-canceled-loading-media",
        ):
            self.assertIn(marker, ir)

        il = _read(TG_SRC / "org/telegram/messenger/ImageLoader.java")
        self.assertIn("colgram-cg83-avatar-retry-cache-dir", il)
        self.assertIn("(isPeerAvatar || img.size <= 0 || img.imageLocation.key != null)", il)
        self.assertIn("colgram-cg83-mark-failed-user-change", il)
        self.assertIn("colgram-cg83-mark-failed-chat-change", il)

        fl = _read(TG_SRC / "org/telegram/messenger/FileLoader.java")
        self.assertIn("colgram-cg83-peer-avatar-cache-dir-v2", fl)
        self.assertIn("imageLocation.photoPeer != null", fl)
        self.assertNotIn("imageLocation.location instanceof TLRPC.TL_inputPeerPhotoFileLocation", fl)

        pq = _read(TG_SRC / "org/telegram/messenger/FileLoaderPriorityQueue.java")
        self.assertIn("colgram-cg83-avatar-fifo-no-preempt", pq)

        flo = _read(TG_SRC / "org/telegram/messenger/FileLoadOperation.java")
        for marker in (
            "colgram-cg83-small-download-stall-watchdog",
            "colgram-cg83-recover-zero-dc-avatar-v2",
            "colgram-cg83-slow-net-params-cap",
            "colgram-cg83-slow-net-byte-budget",
            "colgramArmStallWatchdog();",
            "colgramCancelStallWatchdog();",
        ):
            self.assertIn(marker, flo)
        self.assertNotIn("imageLocation.location instanceof TLRPC.TL_inputPeerPhotoFileLocation", flo)
        self.assertTrue(
            "datacenterId == 0 && location instanceof TLGen_InputFileLocation_inputPeerPhotoFileLocation" in flo
            or "datacenterId == 0 && location instanceof TLRPC.TL_inputPeerPhotoFileLocation" in flo,
            "FileLoadOperation missing zero-DC avatar recovery check",
        )

        frc = _read(TG_SRC / "org/telegram/messenger/FileRefController.java")
        for marker in (
            "colgram-cg83-chat-avatar-direct-refresh",
            "colgram-cg83-chats-avatar-replacement",
            "colgram-cg83-messages-chats-avatar-ref",
        ):
            self.assertIn(marker, frc)

        pa = _read(TG_SRC / "org/telegram/ui/ProfileActivity.java")
        self.assertIn("colgram-cg83-profile-null-video-fix", pa)
        self.assertIn("(colgramAllowChatProfileVideo && videoLocation != null) ? videoLocation : imageLocation", pa)

        pgv = _read(TG_SRC / "org/telegram/ui/Components/ProfileGalleryView.java")
        self.assertIn("colgram-cg83-gallery-stop-failed-spinner", pgv)
        self.assertIn("colgram-cg83-gallery-obs-fail-1", pgv)
        self.assertIn("colgram-cg83-gallery-obs-fail-2", pgv)
        self.assertIn("colgram-cg83-gallery-unobs-fail", pgv)

        ap = _read(TG_SRC / "org/telegram/ui/AvatarPreviewer.java")
        self.assertIn("colgram-cg83-previewer-stop-failed-spinner", ap)
        self.assertIn("colgram-cg83-previewer-obs-fail", ap)
        self.assertIn("colgram-cg83-previewer-unobs-fail", ap)

    def test_05_weak_net_app_layer_and_r8_v5(self):
        mc = _read(TG_SRC / "org/telegram/messenger/MessagesController.java")
        self.assertIn("colgram-cg83-putchats-cache-upgrade-avatar", mc)
        self.assertIn("colgram-cg83-diff-alive-rx-extend", mc)
        self.assertIn("colgramDiffElapsedMs < 120_000L", mc)
        self.assertIn("MasqueH2Engine.hasRecentMainDcFlowRxWithin(10_000L)", mc)

        al = _read(TG_SRC / "org/telegram/messenger/ApplicationLoader.java")
        self.assertIn("colgram-cg83-real-slow-net-detect", al)
        self.assertIn("getLinkDownstreamBandwidthKbps()", al)

        cm = _read(TG_SRC / "org/telegram/tgnet/ConnectionsManager.java")
        if "class ResolveHostByNameTask" in cm:
            self.assertIn("colgram-cg83-doh-fallback-timeout", cm)
            self.assertIn("setConnectTimeout(3500)", cm)
            self.assertIn("setReadTimeout(4500)", cm)

        pg = _read(ROOT / "Telegram-Src/TMessagesProj/proguard-rules.pro")
        self.assertIn("# COLGRAM_R8_KEEP_RULES = 5", pg)
        self.assertIn("-keepclassmembers class org.telegram.messenger.MessagesController { *; }", pg)


if __name__ == "__main__":
    unittest.main()
