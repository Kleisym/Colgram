"""CG36 Track 2 source-level contract tests:
Eliminate overnight crashes, UI stutters, phone heating, ColeMailer spin-loops,
idle background threads, unbounded overnight caches, and UI-thread DB/IPC stalls.
"""
from __future__ import annotations

import os
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
TEMPLATES = ROOT / "scripts" / "templates"


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


def _assert_eol(tc: unittest.TestCase, path: Path, expect_crlf: bool) -> None:
    raw = path.read_bytes()
    crlf = raw.count(b"\r\n")
    lf_only = raw.count(b"\n") - crlf
    tc.assertTrue(crlf == 0 or lf_only == 0, f"Mixed EOL in {path.name}: crlf={crlf} lf_only={lf_only}")
    if expect_crlf and os.name == "nt":
        tc.assertGreater(crlf, 0, f"{path.name} must use CRLF on Windows")
    elif not expect_crlf:
        tc.assertEqual(0, crlf, f"{path.name} must use pure LF")


class Cg36StabilityThermalContractsTest(unittest.TestCase):
    def test_colemailer_zero_spin_loop_idle_threads_and_bounded_caches(self) -> None:
        eng_path = CORE / "ColgramColemailerEngine.java"
        _assert_eol(self, eng_path, expect_crlf=False)
        eng = _read(eng_path)
        for sym in (
            "MAX_FLOOD_BACKOFF_ENTRIES = 512",
            "MAX_INFLIGHT_LEASE_ENTRIES = 512",
            "MAX_FOLDER_TARGETS_CACHE = 128",
            "MAX_QUIET_SNAPSHOTS = 512",
            "MAX_ROTATION_CURSORS = 2048",
            "MAX_CAMPAIGN_CHAT_TRACKING = 4096",
            "recordDeliveryFailureBackoff(",
            "getNextDueCampaignDelayMs(int account, long nowMs, int activeAccountMask)",
            "markBroadcastSentAndRecordSuccess(",
            "isBlockedTargetForAccount(",
            "pruneCampaignChatTracking(",
            "allowCoreThreadTimeOut(true)",
            "NON_DIGITS_RE",
            "INTERVAL_BAD_UNIT_RE",
            "BATCH_SPLIT_RE",
        ):
            self.assertIn(sym, eng, f"ColgramColemailerEngine missing {sym}")
        self.assertNotIn('replaceFirst("^@", "")', eng)

        br_path = TEMPLATES / "ColgramNativeColemailerBridge.java"
        _assert_eol(self, br_path, expect_crlf=True)
        br = _read(br_path)
        for sym in (
            "createIdleExpiringScheduler(",
            "exec.allowCoreThreadTimeOut(true);",
            "exec.setRemoveOnCancelPolicy(true);",
            "ZERO_DISPATCH_SPIN_GUARD_MS",
            "THERMAL_TICK_FLOOR_MS",
            "buildActivatedAccountMask(",
            "getNextDueCampaignDelayMs(-1, nowMs, activeMask)",
            "recordDeliveryFailureBackoff(",
            "markBroadcastSentAndRecordSuccess(",
            "WeakReference<MessageObject>",
            "putPendingClientSendBounded(",
            "putPendingAutoDeleteBounded(",
            "putTooLongReconcileBounded(",
            "ColgramCrashGuard.recordNonFatal(",
            "ColgramPowerGuard.isThermalThrottled(",
        ):
            self.assertIn(sym, br, f"ColgramNativeColemailerBridge missing {sym}")
        self.assertNotIn("Executors.newSingleThreadScheduledExecutor", br)

    def test_foreground_service_and_botsync_off_ui_thread_and_bounded(self) -> None:
        fg_path = CORE / "ColgramForegroundService.java"
        _assert_eol(self, fg_path, expect_crlf=False)
        fg = _read(fg_path)
        self.assertIn('new HandlerThread("colgram-fg-worker", Process.THREAD_PRIORITY_BACKGROUND)', fg)
        self.assertIn("wt.quitSafely();", fg)
        self.assertIn("Handler h = ensureWorkerThread();", fg)
        self.assertIn("h.post(() -> {", fg)
        self.assertIn("ensurePollers();", fg)
        on_start = fg.split("public int onStartCommand(", 1)[1].split("return START_STICKY;", 1)[0]
        self.assertLess(on_start.index("h.post(() -> {"), on_start.index("ensurePollers();"))

        bs_path = CORE / "ColgramBotSync.java"
        _assert_eol(self, bs_path, expect_crlf=False)
        bs = _read(bs_path)
        for sym in (
            "MAX_DISPATCHED_LIVE_MSG_KEYS = 2048",
            "MAX_BOT_AVATAR_CACHE_ENTRIES = 512",
            "MAX_BOT_PEER_META_SYNCED = 1024",
            "BOT_AVATAR_INFLIGHT_TTL_MS = 60_000L",
            "cachedBotTokens",
            "cachedCmGetConnectionState",
            "getMtprotoBotScheduler()",
            "recordDispatchedLiveMsgKey(",
            "claimBotAvatarInFlight(",
            "putBoundedBotMap(",
            "try (OutputStream os = conn.getOutputStream())",
            "try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, \"UTF-8\")))",
        ):
            self.assertIn(sym, bs, f"ColgramBotSync missing {sym}")

    def test_hook_handler_database_crashguard_and_zero_regex_hot_paths(self) -> None:
        cg_path = CORE / "ColgramCrashGuard.java"
        _assert_eol(self, cg_path, expect_crlf=False)
        cg = _read(cg_path)
        for sym in (
            "NON_FATAL_RING_CAP = 64",
            "public static void recordNonFatal(",
            "public static List<String> snapshotNonFatalRing()",
            "NON_FATAL_RATE_LIMIT_MS",
        ):
            self.assertIn(sym, cg, f"ColgramCrashGuard missing {sym}")

        hh_path = CORE / "ColgramHookHandler.java"
        _assert_eol(self, hh_path, expect_crlf=False)
        hh = _read(hh_path)
        for sym in (
            "MAX_FORCE_PURGED_KEYS = 1024",
            "MAX_EXPANDED_SPAM_SESSION_KEYS = 512",
            "createIdleExpiringHookIoExecutor()",
            "createIdleExpiringEditExecutor()",
            "exec.allowCoreThreadTimeOut(true);",
            "isMainThreadSafe()",
            "removeMessageDeletedMemoryOnly(",
            "clearDialogDeletedMemoryOnly(",
            "phoneHiddenCache",
            "ColgramCrashGuard.recordNonFatal(",
        ):
            self.assertIn(sym, hh, f"ColgramHookHandler missing {sym}")
        self.assertEqual(hh.count("THREAD_PRIORITY_BACKGROUND"), 4)

        db_path = CORE / "ColgramDatabase.java"
        _assert_eol(self, db_path, expect_crlf=False)
        db = _read(db_path)
        for sym in (
            "MAX_SHADOW_PREVIEW_CACHE_RAM = 4096",
            "MAX_COLLAPSED_SPAM_DIALOGS_RAM = 256",
            "MAX_COLLAPSED_SPAM_PER_DIALOG_RAM = 128",
            "MAX_MEDIA_REV_PROBE_CACHE = 2048",
            "removeMessageDeletedMemoryOnly(",
            "removeMessageDeletedDiskOnly(",
            "clearDialogDeletedMemoryOnly(",
            "clearDialogDeletedDiskOnly(",
            "ColgramCrashGuard.recordNonFatal(",
        ):
            self.assertIn(sym, db, f"ColgramDatabase missing {sym}")

        cfg_path = CORE / "ColgramConfig.java"
        _assert_eol(self, cfg_path, expect_crlf=False)
        cfg = _read(cfg_path)
        self.assertIn("keywordAlertsTokens", cfg)
        self.assertIn("parseKeywordAlertTokens(", cfg)

        ar_path = CORE / "ColgramAutoReplyPolicy.java"
        _assert_eol(self, ar_path, expect_crlf=False)
        ar = _read(ar_path)
        self.assertNotIn('split("[,;\\\\s]+")', ar)
        self.assertNotIn('replaceFirst("^@", "")', ar)

    def test_no_unbounded_cached_thread_pools_or_unbounded_storage_index(self) -> None:
        py_path = CORE / "ColgramPythonEngine.java"
        _assert_eol(self, py_path, expect_crlf=False)
        py = _read(py_path)
        self.assertNotIn("Executors.newCachedThreadPool", py)
        self.assertIn("pool.allowCoreThreadTimeOut(true);", py)

        pm_path = CORE / "ColgramPluginManager.java"
        _assert_eol(self, pm_path, expect_crlf=False)
        pm = _read(pm_path)
        self.assertIn("PLUGIN_TASK_EXECUTOR", pm)
        self.assertIn("pool.allowCoreThreadTimeOut(true);", pm)

        pb_path = CORE / "ColgramPersistentBackup.java"
        _assert_eol(self, pb_path, expect_crlf=False)
        pb = _read(pb_path)
        self.assertIn("exec.allowCoreThreadTimeOut(true);", pb)

        obs_path = CORE / "ColgramObservedPresenceStore.java"
        _assert_eol(self, obs_path, expect_crlf=False)
        obs = _read(obs_path)
        self.assertIn("exec.allowCoreThreadTimeOut(true);", obs)

        si_path = CORE / "ColgramStorageIndex.java"
        _assert_eol(self, si_path, expect_crlf=False)
        si = _read(si_path)
        self.assertIn("MAX_INDEX_ENTRIES = 100_000", si)
        self.assertIn("enforceIndexMemoryCap()", si)

        pbb_path = TEMPLATES / "ColgramPostButtonsBridge.java"
        _assert_eol(self, pbb_path, expect_crlf=True)
        pbb = _read(pbb_path)
        self.assertNotIn("Executors.newCachedThreadPool", pbb)
        self.assertIn("pool.allowCoreThreadTimeOut(true);", pbb)


if __name__ == "__main__":
    unittest.main()
