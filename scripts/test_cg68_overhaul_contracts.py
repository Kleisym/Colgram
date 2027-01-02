#!/usr/bin/env python3
"""CG68 Overhaul Contract Tests — Anti-Ping, Ghost, Updating Flash, Archive, Bypass & Koliti."""
from __future__ import annotations

import pathlib
import unittest

REPO = pathlib.Path(__file__).resolve().parents[1]
SCRIPTS = REPO / "scripts"
TEMPLATES = SCRIPTS / "templates"
CORE = REPO / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"


def _read(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8")


class TestCg68OverhaulContracts(unittest.TestCase):
    def test_01_zero_unicode_character_class_flag_for_android_art(self):
        for root in (CORE, TEMPLATES):
            for jf in root.rglob("*.java"):
                txt = _read(jf)
                self.assertNotIn("UNICODE_CHARACTER_CLASS", txt, f"ART-crashing flag in {jf}")
                self.assertNotIn("(?U)", txt, f"ART-crashing inline (?U) in {jf}")

    def test_02_archive_and_sqlite_crash_hardening_markers(self):
        att = _read(SCRIPTS / "attach_del_perf_patches.py")
        self.assertIn("PRAGMA synchronous = NORMAL", att)
        self.assertIn("PRAGMA wal_autocheckpoint = 2000", att)
        self.assertIn("PRAGMA mmap_size = 0", att)
        self.assertIn("COLGRAM_CG68_DB_OPEN_SENTINEL = 1", att)
        self.assertIn("COLGRAM_CG70_DB_OPEN_SENTINEL_V2 = 1", att)
        self.assertIn("cache4_opening_v2_", att)
        self.assertIn("colgram-cg70-clear-open-sentinel", att)
        self.assertIn('cacheFile = new File(filesDir, "cache4.db");', att)
        self.assertIn("CG70 sentinel patch failed to match anchor", att)

        ms_path = REPO / "Telegram-Src" / "TMessagesProj" / "src" / "main" / "java" / "org" / "telegram" / "messenger" / "MessagesStorage.java"
        if ms_path.is_file():
            ms = _read(ms_path)
            self.assertIn("COLGRAM_CG70_DB_OPEN_SENTINEL_V2 = 1", ms)
            self.assertIn("// colgram-cg70-clear-open-sentinel", ms)
            self.assertIn("cache4_opening_v2_", ms)
            sentinel_idx = ms.index("COLGRAM_CG70_DB_OPEN_SENTINEL_V2 = 1")
            cleanup_idx = ms.index("cleanupInternal(true);", sentinel_idx)
            exists_idx = ms.index("if (!cacheFile.exists())", cleanup_idx)
            self.assertIn('cacheFile = new File(filesDir, "cache4.db");', ms[cleanup_idx:exists_idx])

        spam = _read(SCRIPTS / "spam_storage_patches.py")
        self.assertIn("PRAGMA wal_checkpoint(PASSIVE)", spam)
        self.assertNotIn("PRAGMA wal_checkpoint(TRUNCATE)", spam)

        cg30 = _read(SCRIPTS / "cg30_archive_pin_patches.py")
        for marker in (
            "COLGRAM_CG68_ARCHIVE_GUARD_EMPTY = 1",
            "COLGRAM_CG68_ARCHIVE_COMPLETE_RESET = 1",
            "COLGRAM_CG68_FETCH_FOLDER_SAFE_REMOVE = 1",
            "COLGRAM_CG68_SORT_DIALOGS_ARCHIVE_PAUSED = 1",
            "COLGRAM_CG68_LAUNCH_ARCHIVE_REFRESH = 1",
        ):
            self.assertIn(marker, cg30, marker)

    def test_03_send_updating_and_ghost_online_leak_fixes(self):
        cg36 = _read(SCRIPTS / "cg36_chatload_patches.py")
        self.assertIn("colgram-cg68-fg-push-no-updating-flash", cg36)
        self.assertIn("1250L", cg36)

        bg = _read(SCRIPTS / "bypass_bg_patches.py")
        self.assertIn("colgram-cg68-keep-invoke-after-edits-stickers", bg)
        self.assertIn("colgram-cg68-early-send-pts", bg)

        ap = _read(SCRIPTS / "apply-patches.py")
        for marker in (
            "colgram-cg68-silent-drop-online-status",
            "colgram-cg68-ghost-no-uncond-offline",
            "colgram-cg68-ghost-conn-pending-only",
            "colgram-cg68-ghost-online-rpcs",
        ):
            self.assertIn(marker, ap, marker)

        cfg = _read(CORE / "ColgramConfig.java")
        self.assertIn("public static boolean isGhostOnlineActive()", cfg)

        qb = _read(TEMPLATES / "ColgramQuickBarView.java")
        self.assertIn("Невидимка (частично)", qb)

    def test_04_system_wide_bypass_pq_split_and_stall_watchdog(self):
        nd = _read(CORE / "ColgramNativeDesync.java")
        self.assertIn("ColgramDpiBypass.splitPostQuantumAndPskTlsRecords(", nd)
        self.assertNotIn("splitPostQuantumTlsRecordsNetPulse", nd)

        dpi = _read(CORE / "ColgramDpiBypass.java")
        self.assertIn("MAX_SYSTEM_WIDE_WORKER_THREADS = 512;", dpi)
        self.assertIn("MAX_DIAL_RACE_THREADS = 96;", dpi)
        self.assertIn("DESYNC_STREAM_STALL", dpi)
        self.assertIn("STREAMING_CONFIRM_RX_BYTES = 32_768;", dpi)

        vpn = _read(CORE / "ColgramMasqueVpnService.java")
        self.assertIn("v2-16kb-payload-stall", vpn)

    def test_05_koliti_guides_clean_pointer_and_zero_infinite_animators(self):
        stage = _read(TEMPLATES / "ColgramGuideStageView.java")
        overlay = _read(TEMPLATES / "ColgramSpotlightOverlay.java")
        sheet = _read(TEMPLATES / "ColgramGuideSheet.java")
        bcast = _read(TEMPLATES / "ColgramBroadcastActivity.java")
        studio = _read(TEMPLATES / "ColgramDesignStudioActivity.java")
        settings = _read(TEMPLATES / "ColgramSettingsActivity.java")

        self.assertNotIn("ValueAnimator.INFINITE", stage)
        self.assertNotIn("ValueAnimator.INFINITE", overlay)
        self.assertNotIn("ValueAnimator.INFINITE", bcast)
        self.assertIn("if (dist < dp(32f)) return;", overlay)
        self.assertIn("GUIDE_DESIGN_BARS", studio)
        self.assertIn("Интерактивные подсказки", sheet)
        self.assertIn("category != CATEGORY_HUB && category != CATEGORY_NETWORK && !pendingNetOp", settings)

    def test_06_antiping_cg68_upgrades_present(self):
        cg65 = _read(SCRIPTS / "cg65_antiping_patches.py")
        for marker in (
            "COLGRAM_CG68_ANTIPING_LOAD_TOPICS_CLAMP = 1",
            "COLGRAM_CG68_ANTIPING_USERS_UPDATE = 1",
            "COLGRAM_CG68_MARK_MENTIONS_PTS = 1",
            "COLGRAM_CG68_ANTIPING_CHDIFF_USERS = 1",
            "COLGRAM_CG68_ANTIPING_DIFF_USERS = 1",
            "COLGRAM_CG68_ANTIPING_EDIT_USERS = 1",
            "COLGRAM_CG68_ANTIPING_EDITING_USERS = 1",
            "COLGRAM_CG68_ANTIPING_EDITED_POPUP_CLEAR = 1",
        ):
            self.assertIn(marker, cg65, marker)

        bridge = _read(TEMPLATES / "ColgramNativeColemailerBridge.java")
        self.assertIn("import java.util.Collection;", bridge)
        self.assertIn("hasStealthOverlapEntity(", bridge)
        self.assertIn("evaluateMessage(", bridge)


if __name__ == "__main__":
    unittest.main(verbosity=2)
