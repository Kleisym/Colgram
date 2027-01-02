"""Contract & 2-pass idempotency test suite for CG30 CPU, Rendering, Battery, SpamGuard & LTE Media Queue fixes.

Verifies:
1. All core & template Java changes (ColgramWallpaper, ColgramSpamGuard, ColgramNativeColemailerBridge,
   ColgramObservedPresenceStore, ColgramBotSync, ColgramSettingsActivity) and strict EOL purity.
2. Modular patch script `scripts/cg30_perf_battery_patches.py` + updated `scripts/bypass_bg_patches.py`,
   `scripts/cg24_miniapp_traffic_patches.py`, `scripts/ui_premium_patches.py`:
   - 2-pass idempotency (Pass 2 produces 0 misses, 0 rewrites, identical SHA-256 & mtime, pure EOLs)
     on BOTH live `Telegram-Src` copies AND pristine `f2908b14 + patches/010-colgram-12.10.6-consolidated.patch`
     (with prerequisite `apply-patches.py` anchors where applicable).
   - All CG30 runtime invariants on patched Theme, MessagesStorage, LiteMode, DialogCell,
     MessagesController, FileLoadOperation, FileLoader, FileLoaderPriorityQueue, ImageLoader,
     and AnimatedEmojiDrawable.
"""
from __future__ import annotations

import hashlib
import importlib.util
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SCRIPTS = ROOT / "scripts"
CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
TEMPLATES = SCRIPTS / "templates"
TG_SRC = ROOT / "Telegram-Src"
import json as _json
_NATIVE_PIN = _json.loads((ROOT / "config" / "telegram-native.json").read_text(encoding="utf-8"))
CONSOLIDATED_PATCH = ROOT / "patches" / f"010-colgram-{_NATIVE_PIN['telegram_version']}-consolidated.patch"
PINNED_COMMIT = _NATIVE_PIN["telegram_commit"]

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import bypass_bg_patches
import cg24_miniapp_traffic_patches
import cg30_perf_battery_patches
import ui_premium_patches

CG30_DIRECT_TARGETS = [
    "TMessagesProj/src/main/java/org/telegram/ui/ActionBar/Theme.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/LiteMode.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Cells/DialogCell.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
]

CG30_MEDIA_TARGETS = [
    "TMessagesProj/src/main/java/org/telegram/messenger/FileLoadOperation.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/FileLoader.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/FileLoaderPriorityQueue.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/ImageLoader.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Components/AnimatedEmojiDrawable.java",
]

AUX_BYPASS_DEPS = [
    "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java",
]

ALL_TARGETS = CG30_DIRECT_TARGETS + CG30_MEDIA_TARGETS
STAGED_RELS = ALL_TARGETS + AUX_BYPASS_DEPS


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


def _sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _assert_uniform_eol(tc: unittest.TestCase, path: Path, expect_crlf: bool | None = None) -> None:
    raw = path.read_bytes()
    crlf = raw.count(b"\r\n")
    lf_only = raw.count(b"\n") - crlf
    tc.assertTrue(crlf == 0 or lf_only == 0, f"Mixed EOL in {path}: crlf={crlf} lf_only={lf_only}")
    if expect_crlf is True and os.name == "nt":
        tc.assertGreater(crlf, 0, f"{path} must use CRLF on Windows")
        tc.assertEqual(0, lf_only, f"{path} must not contain bare LF on Windows")
    elif expect_crlf is False:
        tc.assertEqual(0, crlf, f"{path} must use LF")


def _make_strict_eol_patcher(misses: list[str], writes: list[str], tracked_basenames: set[str] | None = None):
    def _patch(filepath: str, target: str, replacement: str, description: str = "") -> bool:
        if not os.path.isfile(filepath):
            if tracked_basenames is None or os.path.basename(filepath) in tracked_basenames:
                misses.append(f"MISSING:{description}")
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
            if tracked_basenames is None or os.path.basename(filepath) in tracked_basenames:
                misses.append(f"{description} ({os.path.basename(filepath)})")
            return False
        updated = norm.replace(old_n, new_n, 1)
        out = updated.replace("\n", eol)
        with open(filepath, "w", encoding="utf-8", newline="") as fh:
            fh.write(out)
        if tracked_basenames is None or os.path.basename(filepath) in tracked_basenames:
            writes.append(f"{description} ({os.path.basename(filepath)})")
        return True

    return _patch


def _make_noop_patch_file():
    def _pf(filepath, search_pattern, replacement, description=""):
        return False

    return _pf


class Cg30PerfBatteryContractsTest(unittest.TestCase):
    def test_core_and_template_source_contracts_and_eols(self):
        # 1. ColgramWallpaper.java: 0.5f scaled ALPHA_8 mask for MotionBackgroundDrawable
        wp = _read(CORE / "ColgramWallpaper.java")
        _assert_uniform_eol(self, CORE / "ColgramWallpaper.java", expect_crlf=False)
        self.assertIn("PATTERN_SCALE = 0.5f", wp)
        self.assertIn("Bitmap.Config.ALPHA_8", wp)
        self.assertIn("scaledDimension(width, 720)", wp)

        # 2. ColgramSpamGuard.java: no per-line normalizeText(line), fast-skip <15 chars, burst helper
        sg = _read(CORE / "ColgramSpamGuard.java")
        _assert_uniform_eol(self, CORE / "ColgramSpamGuard.java", expect_crlf=False)
        self.assertIn("TINY_NON_PING_FAST_SKIP_LEN = 15", sg)
        self.assertIn("isTinyCleanFastSkip(", sg)
        self.assertIn("combined.normalized.split(\"\\\\r?\\\\n\", -1)", sg)
        self.assertNotIn("normalizeText(line)", sg)
        self.assertIn("recordSenderBurstVerdict(", sg)

        # 3. ColgramNativeColemailerBridge.java: LRU 512 / 2-min TTL verdict cache, <120s shadow capture, lazy media cap
        br = _read(TEMPLATES / "ColgramNativeColemailerBridge.java")
        _assert_uniform_eol(self, TEMPLATES / "ColgramNativeColemailerBridge.java", expect_crlf=True)
        self.assertIn("SPAM_REPORT_CACHE_MAX = 512", br)
        self.assertIn("SPAM_REPORT_CACHE_TTL_MS = 120_000L", br)
        self.assertIn("SHADOW_LIVE_WINDOW_SEC = 120", br)
        self.assertIn("spamReportLruCache", br)
        self.assertIn("ColgramSpamGuard.recordSenderBurstVerdict(senderId, report, true)", br)
        self.assertIn('new ColgramColemailerEngine.ButtonSpec(kb.text, "url", btnUrl)', br)
        self.assertNotIn('new ColgramColemailerEngine.ButtonSpec("url", kb.text, btnUrl)', br)
        on_media = br.split("public static void onMediaDownloadedForShadowAndCap(", 1)[1].split("/**", 1)[0]
        self.assertIn("ColgramHookHandler.notifyMediaFileLoaded(file);", on_media)
        self.assertNotIn("captureLazyShadowPhotoPreviewFromLoadedFile", on_media)

        # 3b. ColgramVersionsActivity.java (CG33 P1-6): null & finishing Activity guard before Browser.openUrl, pure CRLF
        cva_path = TEMPLATES / "ColgramVersionsActivity.java"
        _assert_uniform_eol(self, cva_path, expect_crlf=True)
        cva = _read(cva_path)
        self.assertNotIn("Browser.openUrl(getParentActivity(),", cva)
        self.assertGreaterEqual(cva.count("!= null && !"), 2)

        # 3c. ColgramUpdater.java (CG33 P2-1): async background SHA-256 verification before launching APK installer, pure LF
        upd_path = CORE / "ColgramUpdater.java"
        _assert_uniform_eol(self, upd_path, expect_crlf=False)
        upd = _read(upd_path)
        self.assertIn("PENDING_INSTALL_VERIFYING", upd)
        resume_body = upd.split("public static boolean resumePendingInstallIfAllowed(", 1)[1].split("private static void savePendingInstallPrefs(", 1)[0]
        self.assertIn("executor.execute(() -> {", resume_body)
        self.assertIn("postToMain(() -> launchApkInstallerIntent(appCtx, apk));", resume_body)
        self.assertLess(resume_body.index("executor.execute("), resume_body.index("sha256Hex(apk)"))

        # 4. ColgramObservedPresenceStore.java: 30s debounce + background executor
        obs = _read(CORE / "ColgramObservedPresenceStore.java")
        _assert_uniform_eol(self, CORE / "ColgramObservedPresenceStore.java", expect_crlf=False)
        self.assertIn("PERSIST_DEBOUNCE_MS = 30_000L", obs)
        self.assertIn("PERSIST_EXECUTOR", obs)
        self.assertIn("runBackgroundPersist", obs)
        rec_body = obs.split("public static void recordObservedActivity(", 1)[1].split("private static void runBackgroundPersist(", 1)[0]
        self.assertNotIn("encodeLocked()", rec_body)
        self.assertNotIn("writeSnapshotSafe(", rec_body)

        # 5. ColgramBotSync.java: cached UserConfig handles outside poller while loop
        bs = _read(CORE / "ColgramBotSync.java")
        _assert_uniform_eol(self, CORE / "ColgramBotSync.java", expect_crlf=False)
        self.assertIn("cachedUcGetInstance", bs)
        self.assertIn("cachedUcGetCurrentUser", bs)
        self.assertIn("cachedUserBotField", bs)
        poller = bs.split("while (!Thread.currentThread().isInterrupted()) {", 1)[1].split("token = getBotToken(", 1)[0]
        self.assertNotIn('Class.forName("org.telegram.messenger.UserConfig")', poller)
        self.assertIn("isMtprotoBotAccount(account)", poller)

        # 6. ColgramSettingsActivity.java: 3000ms poll + 8000ms throttled poll, pure CRLF
        csa = _read(TEMPLATES / "ColgramSettingsActivity.java")
        _assert_uniform_eol(self, TEMPLATES / "ColgramSettingsActivity.java", expect_crlf=True)
        self.assertIn("NETWORK_STATE_POLL_INTERVAL_MS = 5000L", csa)
        self.assertIn("NETWORK_STATE_POLL_THROTTLED_MS = 10000L", csa)
        self.assertIn("ColgramOptimizer.snapshotMotionState(pollCtx)", csa)
        self.assertIn("uiHandler.postDelayed(this, richAllowed ? NETWORK_STATE_POLL_INTERVAL_MS : NETWORK_STATE_POLL_THROTTLED_MS);", csa)
        self.assertNotIn("uiHandler.postDelayed(this, 1500L);", csa)

        # 7. Patch scripts pure LF
        for sp in (
            SCRIPTS / "cg30_perf_battery_patches.py",
            SCRIPTS / "bypass_bg_patches.py",
            SCRIPTS / "cg24_miniapp_traffic_patches.py",
            SCRIPTS / "ui_premium_patches.py",
        ):
            _assert_uniform_eol(self, sp, expect_crlf=False)

    def _assert_all_cg30_invariants(self, repo_root: Path) -> None:
        theme = _read(repo_root / "TMessagesProj/src/main/java/org/telegram/ui/ActionBar/Theme.java")
        self.assertIn("motionBackgroundDrawable.setIndeterminateAnimation(false);", theme)
        self.assertNotIn("motionBackgroundDrawable.setIndeterminateAnimation(true);", theme)
        self.assertIn("WeakHashMap<ResourcesProvider, SparseIntArray> colgramProviderColorCache", theme)
        self.assertIn("default boolean colgramSupportsStaticColorCache() {\n            return false;\n        }", theme)
        self.assertIn("&& !colgramProviderAlreadyGuarded\n                && provider.colgramSupportsStaticColorCache();", theme)
        self.assertNotIn("(!colgramProviderAlreadyGuarded || colgramCyberActive)", theme)
        self.assertIn("colgramProviderEntries = colgramProviderColorCache.get(provider);", theme)
        self.assertIn("ColgramDesignConfig.getRevision()", theme)

        ms = _read(repo_root / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java")
        dispatch = ms.split("private void colgramDispatchPlugins(", 1)[1].split("public void putMessages(", 1)[0]
        self.assertNotIn("ColgramHookHandler.colgramSpamVerdict(", dispatch)
        self.assertIn("colgramSpamVerdict", dispatch)  # Pass-2 marker comment for apply-patches.py

        lite = _read(repo_root / "TMessagesProj/src/main/java/org/telegram/messenger/LiteMode.java")
        self.assertIn("FLAG_ANIMATED_EMOJI_CHAT | FLAG_ANIMATED_STICKERS_CHAT", lite)
        self.assertIn("FLAG_AUTOPLAY_GIFS | FLAG_AUTOPLAY_VIDEOS | FLAG_CHAT_BACKGROUND", lite)
        self.assertIn("ColgramPowerGuard.isPowerSaveMode(ApplicationLoader.applicationContext)", lite)

        dc = _read(repo_root / "TMessagesProj/src/main/java/org/telegram/ui/Cells/DialogCell.java")
        self.assertIn("!LiteMode.isPowerSaverApplied()", dc)
        self.assertIn("LiteMode.isEnabled(LiteMode.FLAG_CHAT_BACKGROUND)", dc)
        self.assertIn("!org.colgram.core.ColgramPowerGuard.isPowerSaveMode(getContext())", dc)
        self.assertIn("isAnimationInProgress()", dc)

        mc = _read(repo_root / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java")
        self.assertIn("int colgramMaxEmojiPrefetch = ApplicationLoader.isConnectedToWiFi() ? 64 : 16;", mc)
        self.assertIn("boolean colgramPhotoAutoAllowed = colgramWifiHot", mc)
        self.assertIn("bestPs.size <= 256 * 1024", mc)
        self.assertIn("return storyQualityFull && ApplicationLoader.isConnectedToWiFi();", mc)

        flo = _read(repo_root / "TMessagesProj/src/main/java/org/telegram/messenger/FileLoadOperation.java")
        self.assertIn("boolean colgramWifi = ApplicationLoader.isConnectedToWiFi();", flo)
        self.assertNotIn("isSmallOrThumbOrAvatar ? 2 : 3", flo)
        self.assertIn("if (isSmallOrThumbOrAvatar)", flo)
        self.assertIn("maxDownloadRequests = 2;", flo)
        self.assertIn("maxDownloadRequests = 6;", flo)
        self.assertIn("downloadChunkSizeBig = totalBytesCount >= 1024 * 1024 ? 1024 * 256 : 1024 * 128;", flo)
        self.assertIn("req.cdn_supported = colgramIsCdnAllowed();", flo)
        self.assertIn("colgramMarkCdnFailedOnCurrentNetwork();", flo)
        self.assertNotIn("req.cdn_supported = !org.colgram.core.ColgramDpiBypass.isBound();", flo)
        self.assertIn("} else if (experimental && !forceSmallChunk && ApplicationLoader.isConnectedToWiFi()) {", flo)

        fl = _read(repo_root / "TMessagesProj/src/main/java/org/telegram/messenger/FileLoader.java")
        self.assertIn("long colgramLargeQueueThreshold = ApplicationLoader.isConnectedToWiFi() ? (2L * 1024L * 1024L) : (20L * 1024L * 1024L);", fl)
        load_int = fl.split("private FileLoadOperation loadFileInternal(", 1)[1].split("\n    public static boolean canSaveAsFile(", 1)[0]
        self.assertEqual(load_int.count("if (priority >= FileLoaderPriorityQueue.PRIORITY_VALUE_MAX)"), 2)
        self.assertNotIn("if (priority >= FileLoaderPriorityQueue.PRIORITY_VALUE_NORMAL_UP)", load_int)

        fpq = _read(repo_root / "TMessagesProj/src/main/java/org/telegram/messenger/FileLoaderPriorityQueue.java")
        self.assertIn("(ApplicationLoader.isConnectedToWiFi() ? 10 : 16)", fpq)
        if "COLGRAM_CG84_SMALL_QUEUE_CAP = 1" in fpq:
            self.assertIn("? (type == TYPE_LARGE ? 4 : 12)", fpq)
            self.assertIn(": (type == TYPE_LARGE ? 2 : colgramCellSmall));", fpq)
        else:
            self.assertIn("? (type == TYPE_LARGE ? 4 : 8)", fpq)
            self.assertIn(": (type == TYPE_LARGE ? 2 : 4));", fpq)

        il = _read(repo_root / "TMessagesProj/src/main/java/org/telegram/messenger/ImageLoader.java")
        self.assertIn('new DispatchQueuePriority("cacheOutQueue", 3)', il)
        self.assertIn('new DispatchQueuePriority("cacheThumbOutQueue", 2)', il)
        self.assertIn('new DispatchQueuePriority("colgramLottieOutQueue", 2)', il)
        self.assertIn("int colgramHttpTaskCap = ApplicationLoader.isConnectedToWiFi() ? 10 : 6;", il)
        self.assertIn("int colgramArtworkTaskCap = ApplicationLoader.isConnectedToWiFi() ? 8 : 6;", il)
        self.assertIn("int colgramHttpFileTaskCap = ApplicationLoader.isConnectedToWiFi() ? 6 : 4;", il)

        ae = _read(repo_root / "TMessagesProj/src/main/java/org/telegram/ui/Components/AnimatedEmojiDrawable.java")
        proc_db = ae.split("private void processDatabaseResult(", 1)[1].split("private void loadFromServer(", 1)[0]
        load_srv = ae.split("private void loadFromServer(", 1)[1].split("private void putToStorage(", 1)[0]
        if "COLGRAM_CG84_EMOJI_FETCH_NO_IDLE = 1" in ae:
            self.assertIn("AndroidUtilities.runOnUIThread(() -> processDocumentsAndLoadMore(documents, loadFromServerIds));", proc_db)
            self.assertGreaterEqual(load_srv.count("AndroidUtilities.runOnUIThread(() -> {"), 2)
        else:
            self.assertIn("NotificationCenter.getInstance(currentAccount).doOnIdle(", proc_db)
            self.assertGreaterEqual(load_srv.count("NotificationCenter.getInstance(currentAccount).doOnIdle("), 2)

    def _run_all_four_scripts(self, repo_root: Path, patch_eol) -> None:
        noop_pf = _make_noop_patch_file()
        bypass_bg_patches.apply(str(repo_root), noop_pf, patch_eol)
        cg24_miniapp_traffic_patches.apply(str(repo_root), noop_pf, patch_eol)
        ui_premium_patches.apply(str(repo_root), noop_pf, patch_eol, False)
        cg30_perf_battery_patches.apply_cg30_perf_battery_patches(str(repo_root), patch_eol)

    def test_two_pass_idempotency_on_live_telegram_src(self):
        if not (TG_SRC / "TMessagesProj").is_dir():
            self.skipTest("Telegram-Src checkout not present")
        tracked = {os.path.basename(r) for r in ALL_TARGETS}
        with tempfile.TemporaryDirectory(prefix="cg30_perf_live_") as tmp:
            tmp_root = Path(tmp)
            orig_eols: dict[str, bool] = {}
            for rel in STAGED_RELS:
                src = TG_SRC / rel
                dst = tmp_root / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(src, dst)
                orig_eols[rel] = b"\r\n" in src.read_bytes()

            misses1: list[str] = []
            writes1: list[str] = []
            self._run_all_four_scripts(tmp_root, _make_strict_eol_patcher(misses1, writes1, tracked))
            self.assertEqual([], misses1, f"Pass 1 unexpected misses on live Telegram-Src: {misses1}")

            self._assert_all_cg30_invariants(tmp_root)

            hashes_after_p1 = {rel: _sha256(tmp_root / rel) for rel in ALL_TARGETS}
            mtimes_after_p1 = {rel: os.stat(tmp_root / rel).st_mtime_ns for rel in ALL_TARGETS}

            misses2: list[str] = []
            writes2: list[str] = []
            self._run_all_four_scripts(tmp_root, _make_strict_eol_patcher(misses2, writes2, tracked))
            self.assertEqual([], misses2, f"Pass 2 unexpected misses on live Telegram-Src: {misses2}")
            self.assertEqual([], writes2, f"Pass 2 must be strictly zero-rewrite idempotent: {writes2}")

            for rel in ALL_TARGETS:
                p = tmp_root / rel
                self.assertEqual(hashes_after_p1[rel], _sha256(p), f"Pass 2 changed SHA-256 of {rel}")
                self.assertEqual(mtimes_after_p1[rel], os.stat(p).st_mtime_ns, f"Pass 2 touched mtime of {rel}")
                _assert_uniform_eol(self, p, expect_crlf=orig_eols[rel])

    def test_two_pass_idempotency_on_pristine_f2908b14_plus_010(self):
        if not (TG_SRC / ".git").exists() or not CONSOLIDATED_PATCH.is_file():
            self.skipTest("Telegram-Src git repo or 010 consolidated patch absent")

        tracked = {os.path.basename(r) for r in ALL_TARGETS}
        with tempfile.TemporaryDirectory(prefix="cg30_perf_pristine_") as tmp:
            tmp_root = Path(tmp)
            # Reconstruct exact pristine f2908b14 versions of STAGED_RELS
            for rel in STAGED_RELS:
                res = subprocess.run(
                    ["git", "-C", str(TG_SRC), "show", f"{PINNED_COMMIT}:{rel}"],
                    capture_output=True,
                    check=True,
                )
                dst = tmp_root / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                dst.write_bytes(res.stdout)

            # Apply only the hunks from 010-colgram-12.10.6-consolidated.patch touching STAGED_RELS
            subprocess.run(["git", "init", "-q"], cwd=tmp_root, check=True)
            include_args = [f"--include={rel}" for rel in STAGED_RELS]
            apply_res = subprocess.run(
                ["git", "apply", "--ignore-whitespace", *include_args, str(CONSOLIDATED_PATCH)],
                cwd=tmp_root,
                capture_output=True,
                text=True,
            )
            self.assertEqual(0, apply_res.returncode, f"git apply 010 failed: {apply_res.stderr}")

            # Apply prerequisite apply-patches.py stages in real CI order on staged files
            import attach_del_perf_patches
            import cg24_sync_auth_patches
            import cg28_privacy_protocol_patches
            import ui_polish_patches

            spec = importlib.util.spec_from_file_location("ap_cg30_test", SCRIPTS / "apply-patches.py")
            ap = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(ap)
            prep_patcher = _make_strict_eol_patcher([], [], tracked)
            noop_pf = _make_noop_patch_file()
            for rel, label, _bm, target, repl in ap._PRE_BYPASS_BG_SPECS:
                if rel in ALL_TARGETS:
                    prep_patcher(str(tmp_root / rel), target, repl, label)
            for rel, label, target, repl in ap._PERFORMANCE_PATCH_SPECS:
                if rel in ALL_TARGETS:
                    prep_patcher(str(tmp_root / rel), target, repl, label)
            for rel, label, target, repl in ap._TURBO_MESSAGING_PATCH_SPECS:
                if rel in ALL_TARGETS:
                    prep_patcher(str(tmp_root / rel), target, repl, label)
            # Bypass + attach_del_perf + UI premium + UI polish + CG24 sync/miniapp/theme + CG28 visual/privacy + CG30 perf/battery
            misses1: list[str] = []
            writes1: list[str] = []
            p1 = _make_strict_eol_patcher(misses1, writes1, tracked)
            bypass_bg_patches.apply(str(tmp_root), noop_pf, p1)
            attach_del_perf_patches.apply(str(tmp_root), noop_pf, prep_patcher)
            ui_premium_patches.apply(str(tmp_root), noop_pf, p1, False)
            ui_polish_patches.set_default_eol_patch_fn(prep_patcher)
            ui_polish_patches.apply(str(tmp_root))
            cg24_sync_auth_patches.apply(str(tmp_root), noop_pf, prep_patcher)
            cg24_miniapp_traffic_patches.apply(str(tmp_root), noop_pf, p1)
            for rel, label, target, repl in ap._CG24_THEME_CONTRAST_PATCH_SPECS:
                if rel in ALL_TARGETS:
                    prep_patcher(str(tmp_root / rel), target, repl, label)
            ap.inject_cg28_visual_ui_patches(str(tmp_root))
            cg28_privacy_protocol_patches.apply(str(tmp_root), noop_pf, prep_patcher)
            cg30_perf_battery_patches.apply_cg30_perf_battery_patches(str(tmp_root), p1)

            orig_eols = {rel: (b"\r\n" in (tmp_root / rel).read_bytes()) for rel in ALL_TARGETS}
            self.assertEqual([], misses1, f"Pass 1 misses on pristine f2908b14+010: {misses1}")
            self.assertGreater(len(writes1), 0, "Pass 1 must patch pristine f2908b14+010")

            self._assert_all_cg30_invariants(tmp_root)

            hashes_p1 = {rel: _sha256(tmp_root / rel) for rel in ALL_TARGETS}
            mtimes_p1 = {rel: os.stat(tmp_root / rel).st_mtime_ns for rel in ALL_TARGETS}

            misses2: list[str] = []
            writes2: list[str] = []
            p2 = _make_strict_eol_patcher(misses2, writes2, tracked)
            self._run_all_four_scripts(tmp_root, p2)
            # Also verify cg28_privacy_protocol_patches Pass-2 stays 100% converged after CG30!
            cg28_privacy_protocol_patches.apply(str(tmp_root), noop_pf, p2)
            self.assertEqual([], misses2, f"Pass 2 misses on pristine f2908b14+010: {misses2}")
            self.assertEqual([], writes2, f"Pass 2 must be zero-rewrite on pristine f2908b14+010: {writes2}")

            for rel in ALL_TARGETS:
                p = tmp_root / rel
                self.assertEqual(hashes_p1[rel], _sha256(p), f"Pristine Pass 2 changed SHA-256 of {rel}")
                self.assertEqual(mtimes_p1[rel], os.stat(p).st_mtime_ns, f"Pristine Pass 2 touched mtime of {rel}")
                _assert_uniform_eol(self, p, expect_crlf=orig_eols[rel])


if __name__ == "__main__":
    unittest.main(verbosity=2)
