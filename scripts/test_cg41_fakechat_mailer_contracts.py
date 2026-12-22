#!/usr/bin/env python3
"""CG41 Contract & Runtime Verification Suite — ColeMailer P0/P1/P2 + FakeChat P0/P1/P2 + LocalProfile/Plugins Polish.

Verifies:
1. Exact EOL preservation across all 7 owned Java files + pure LF on this test,
   plus clean `javac` syntax via `scripts/colgram-check.py --syntax`.
2. ColeMailer P0 #1: Manual-only campaigns (`repeatIntervalMin == 0` / default `"main"`)
   enforce `intervalSec == 0`, NEVER flip `c.enabled = true` on Resume / Undo / Toggle,
   and `resumeActiveBroadcast()` / `resumeActiveRun()` resumes ONLY the paused run.
3. ColeMailer P1 #6/#7/#8 + P2 #16: Zero `wait(500L)` / `400L` polling, worker released on pause
   with persisted `nextIndex` cursor, `activeRunLock.wait(remainingMs)`, `notifyRunProgress()`
   decoupled from `notifyBroadcastStateChanged()`, >=250ms debounced progress-only UI refresh,
   cached target counts, persistent `getFilesDir()/colgram_mailer_media/` with unlink on change/delete,
   Doze-resilient `AlarmManager.ELAPSED_REALTIME_WAKEUP`, and identity-guarded `clearRunProgressListener`.
4. FakeChat P0 #2 + P1 #3/#4/#5 + P2 #13/#14/#15 + CG40 Stealth invariants intact.
5. LocalProfile & Plugins P2 #18 lifecycle & dynamic count hygiene.
6. Pure-JVM runtime verification of `ColgramColemailerEngine` manual-only anti-autospam invariant.
"""
from __future__ import annotations

import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest

REPO = pathlib.Path(__file__).resolve().parents[1]
SCRIPTS = REPO / "scripts"
TEMPLATES = SCRIPTS / "templates"
CORE = REPO / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"

LF_FILES = (
    CORE / "ColgramColemailerEngine.java",
    TEMPLATES / "ColgramFakeChatActivity.java",
    TEMPLATES / "ColgramFakeChatListActivity.java",
    TEMPLATES / "ColgramLocalProfileActivity.java",
    pathlib.Path(__file__).resolve(),
)

CRLF_FILES = (
    TEMPLATES / "ColgramNativeColemailerBridge.java",
    TEMPLATES / "ColgramBroadcastActivity.java",
    TEMPLATES / "ColgramPluginsActivity.java",
)

ALL_OWNED_JAVA = (
    CORE / "ColgramColemailerEngine.java",
    TEMPLATES / "ColgramNativeColemailerBridge.java",
    TEMPLATES / "ColgramBroadcastActivity.java",
    TEMPLATES / "ColgramFakeChatActivity.java",
    TEMPLATES / "ColgramFakeChatListActivity.java",
    TEMPLATES / "ColgramLocalProfileActivity.java",
    TEMPLATES / "ColgramPluginsActivity.java",
)


def _read_norm(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8").replace("\r\n", "\n")


def _extract_method_body(src: str, signature_prefix: str) -> str:
    idx = src.find(signature_prefix)
    if idx < 0:
        raise AssertionError(f"Method signature not found: {signature_prefix}")
    brace = src.find("{", idx)
    if brace < 0:
        raise AssertionError(f"Opening brace not found for: {signature_prefix}")
    depth = 0
    for i in range(brace, len(src)):
        ch = src[i]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return src[brace : i + 1]
    raise AssertionError(f"Unclosed brace for: {signature_prefix}")


class TestCg41FakeChatMailerContracts(unittest.TestCase):

    def test_01_pure_eols_and_java_syntax(self):
        for p in LF_FILES:
            self.assertTrue(p.is_file(), f"Missing {p}")
            raw = p.read_bytes()
            self.assertEqual(raw.count(b"\r"), 0, f"{p.name} must be pure LF (found CR)")
            self.assertGreater(raw.count(b"\n"), 0, f"{p.name} appears empty")

        for p in CRLF_FILES:
            self.assertTrue(p.is_file(), f"Missing {p}")
            raw = p.read_bytes()
            crlf = raw.count(b"\r\n")
            bare_lf = raw.count(b"\n") - crlf
            self.assertFalse(crlf > 0 and bare_lf > 0, f"Mixed EOL in {p.name}: crlf={crlf}, bare_lf={bare_lf}")
            if os.name == "nt":
                self.assertGreater(crlf, 0, f"{p.name} must be pure CRLF on Windows")
                self.assertEqual(bare_lf, 0, f"{p.name} must have 0 bare LF on Windows")

        proc = subprocess.run(
            [sys.executable, "-B", str(SCRIPTS / "colgram-check.py"), "--syntax", *(str(p) for p in ALL_OWNED_JAVA)],
            cwd=str(REPO),
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        self.assertEqual(proc.returncode, 0, f"Syntax check failed:\n{proc.stdout}\n{proc.stderr}")

    def test_02_colemailer_manual_campaign_zero_autospam(self):
        eng = _read_norm(CORE / "ColgramColemailerEngine.java")
        for banned in ("import org.telegram.", "import org.json.", "import android."):
            self.assertNotIn(banned, eng, f"ColgramColemailerEngine must remain pure Java ({banned})")
        for token in (
            "public static boolean isManualOnlyCampaign(BroadcastCampaign c)",
            "private static void normalizeManualOnlyCampaign(BroadcastCampaign c)",
            "new BroadcastCampaign(DEFAULT_CAMPAIGN_NAME, \"\", MODE_INTERVAL, 0L, 0, \"\")",
            "if (enabled && isManualOnlyCampaign(c))",
            "normalizeManualOnlyCampaign(c);",
        ):
            self.assertIn(token, eng, f"ColgramColemailerEngine missing {token}")
        self.assertNotIn(
            'new BroadcastCampaign(DEFAULT_CAMPAIGN_NAME, "", MODE_INTERVAL, 1800L, 0, "")',
            eng,
            "Default main campaign must never seed 1800L repeating intervalSec",
        )

        bridge = _read_norm(TEMPLATES / "ColgramNativeColemailerBridge.java")
        for token in (
            "public static boolean resumeActiveBroadcast()",
            "if (ColgramColemailerEngine.isManualOnlyCampaign(c))",
            "if (ColgramColemailerEngine.isManualOnlyCampaign(camp))",
            "camp.intervalSec = 0L;",
        ):
            self.assertIn(token, bridge, f"ColgramNativeColemailerBridge missing {token}")
        resume_fn = _extract_method_body(bridge, "public static boolean resumeActiveRun()")
        self.assertNotIn("setCampaignEnabled", resume_fn, "resumeActiveRun must never flip c.enabled = true")

        bc = _read_norm(TEMPLATES / "ColgramBroadcastActivity.java")
        for token in (
            "ColgramColemailerEngine.isManualOnlyCampaign(",
            "ColgramNativeColemailerBridge.resumeActiveBroadcast()",
            "camp.intervalSec = 0L;",
        ):
            self.assertIn(token, bc, f"ColgramBroadcastActivity missing {token}")

    def test_03_colemailer_thermal_battery_ui_storm_media_and_listener_identity(self):
        bridge = _read_norm(TEMPLATES / "ColgramNativeColemailerBridge.java")
        # Zero busy-pause 500ms or 400ms polling loops
        self.assertNotIn("activeRunLock.wait(500L)", bridge)
        self.assertNotIn("Math.min(rem, 400L)", bridge)

        for token in (
            "private static final class ActiveRunState",
            "int nextIndex = 0;",
            "boolean workerActive = false;",
            "releasedOnPause = true;",
            "activeRunLock.wait(remainingMs);",
            "activeRunLock.notifyAll();",
            "private static void notifyRunStateTransition()",
            'public static final String MAILER_MEDIA_DIR_NAME = "colgram_mailer_media";',
            "public static File getMailerMediaDir(Context ctx)",
            "public static void deleteStagedMediaIfUnreferenced(",
            "public static void clearRunProgressListener(Runnable expected)",
            "if (expected != null && runProgressListener == expected)",
            "AlarmManager.ELAPSED_REALTIME_WAKEUP",
            "cancelScheduledDozeAlarm()",
        ):
            self.assertIn(token, bridge, f"ColgramNativeColemailerBridge missing {token}")

        # notifyRunProgress() must NOT trigger notifyBroadcastStateChanged() on per-target ticks
        prog_fn = _extract_method_body(bridge, "private static void notifyRunProgress()")
        self.assertNotIn(
            "notifyBroadcastStateChanged()",
            prog_fn,
            "notifyRunProgress() must not call notifyBroadcastStateChanged() on per-target ticks",
        )

        bc = _read_norm(TEMPLATES / "ColgramBroadcastActivity.java")
        self.assertNotIn("ctx.getCacheDir()", bc, "Staged broadcast media must not live in volatile getCacheDir()")
        self.assertNotIn("setRunProgressListener(null)", bc, "Must guard unregister by listener identity")
        for token in (
            "PROGRESS_UI_DEBOUNCE_MS = 250L",
            "scheduleDebouncedProgressUpdate()",
            "applyProgressUiUpdate()",
            "cachedSavedTargetCounts",
            "ColgramNativeColemailerBridge.getMailerMediaDir(ctx)",
            "ColgramNativeColemailerBridge.deleteStagedMediaIfUnreferenced(",
            "ColgramNativeColemailerBridge.clearRunProgressListener(runProgressListener);",
        ):
            self.assertIn(token, bc, f"ColgramBroadcastActivity missing {token}")

    def test_04_fakechat_p0_p1_p2_fixes_and_cg40_stealth_intact(self):
        fl = _read_norm(TEMPLATES / "ColgramFakeChatListActivity.java")
        for token in (
            "if (destroyed || ioExec.isShutdown() || act == null || cb == null) return;",
            "catch (RejectedExecutionException ignored)",
            "public static void showGroupOrChannelEditorSheet(",
            "if (existing != null && existing.isChatDialog())",
            "Utilities.globalQueue.postRunnable(",
            "protected void onAttachedToWindow()",
            "private boolean hasAttachedEmojiStatus;",
            "параметры звонка",
        ):
            self.assertIn(token, fl, f"ColgramFakeChatListActivity missing {token}")

        fc = _read_norm(TEMPLATES / "ColgramFakeChatActivity.java")
        for token in (
            "AndroidUtilities.runOnUIThread(micHoldStartRunnable, 250L);",
            "private boolean stopVoiceRecordingInternal(boolean deleteFile)",
            "boolean stopOk = true;",
            "outFile.length() <= 128L",
            '"Удерживайте дольше"',
            "private static String buildImportDedupeKey(",
            'meta.put("src_mid", srcIdKey);',
            '"[Фото]"',
            '"[Видео]"',
            '"[Видеосообщение]"',
            '"[Аудио: "',
            '"[Файл: "',
            "ColgramFakeChatStore.MEDIA_POLL",
            '"[Геолокация]"',
            "TLRPC.TL_messageMediaGeo",
            "TLRPC.TL_messageMediaVenue",
            "TLRPC.TL_messageMediaPoll",
            "public void setPendingImportNotice(String notice)",
            "private void deliverOrQueueImportNotice(String notice)",
            "if (fakeGlassBlurDirty)",
            "wp.copyBounds(savedGlassWallpaperBounds);",
            "if (!thread.isChatDialog())",
            "nameView.addOnAttachStateChangeListener(",
            "Utilities.globalQueue.postRunnable(",
            # CG40 Stealth invariants strictly preserved
            "directorBarVisible = false;",
            "final boolean[] hideDirectorIcon = new boolean[]{true};",
            "callOptionsBtn.setVisibility(View.GONE);",
        ):
            self.assertIn(token, fc, f"ColgramFakeChatActivity missing {token}")

        # Must NOT unconditionally call invalidateFakeGlassBlur in dispatchDraw or mutate shared wp.setBounds
        dd_body = _extract_method_body(fc, "protected void dispatchDraw(Canvas canvas)")
        self.assertIn("if (fakeGlassBlurDirty)", dd_body)
        blur_body = _extract_method_body(fc, "private void invalidateFakeGlassBlur()")
        self.assertNotIn("wp.setBounds(0, 0, w, h)", blur_body, "Must never mutate shared cached wallpaper bounds")

        # CG40 banned strings must stay strictly absent
        fc_lower = fc.lower()
        fl_lower = fl.lower()
        for banned in (
            "dirKolitiTipPill",
            "directorBarScroll",
            "Подсказка Колити",
            "Песочница",
            "песочниц",
            "панель режиссёра",
            "Режим режиссёра",
        ):
            self.assertNotIn(banned.lower(), fc_lower, f"CG40 stealth regression in ColgramFakeChatActivity: {banned}")
            self.assertNotIn(banned.lower(), fl_lower, f"CG40 stealth regression in ColgramFakeChatListActivity: {banned}")

    def test_05_localprofile_and_plugins_lifecycle_hygiene(self):
        lp = _read_norm(TEMPLATES / "ColgramLocalProfileActivity.java")
        for token in (
            "final boolean[] sheetDismissed = new boolean[]{false};",
            "sheetDismissed[0] = true;",
            "if (sheetDismissed[0] || isFinishing()",
            "act == null || act.isFinishing() || act.isDestroyed()",
            "!previewModelsHost.isAttachedToWindow()",
        ):
            self.assertIn(token, lp, f"ColgramLocalProfileActivity missing {token}")

        pl = _read_norm(TEMPLATES / "ColgramPluginsActivity.java")
        for token in (
            "if (destroyed || listAdapter == null) return;",
            "if (ok) refreshInstalledCacheOnBg(null);",
            '"Встроенных: " + builtInTotal',
        ):
            self.assertIn(token, pl, f"ColgramPluginsActivity missing {token}")
        self.assertNotIn('"Встроенных: 5"', pl, "ColgramPluginsActivity must compute built-in count dynamically")

    def test_06_jvm_runtime_manual_campaign_never_autospams(self):
        javac = shutil.which("javac")
        java = shutil.which("java")
        if not javac or not java:
            self.skipTest("JDK javac/java not on PATH")

        probe_src = """
package org.colgram.core;

import java.util.Collections;

public final class Cg41ManualCampaignRuntimeProbe {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) {
        ColgramColemailerEngine eng = ColgramColemailerEngine.newStandaloneForTest();
        ColgramColemailerEngine.BroadcastCampaign main = eng.getOrCreateDefaultCampaign(0);
        check(main.intervalSec == 0L, "default main intervalSec must be 0L, got " + main.intervalSec);
        check(main.repeatIntervalMin == 0, "default main repeatIntervalMin must be 0");
        check(!main.enabled, "default main must start disabled");
        check(ColgramColemailerEngine.isManualOnlyCampaign(main), "default main must be manual-only");

        main.text = "Manual broadcast payload";
        main.targetChats.add(-100777888L);
        main.includeChatIds.add(-100777888L);
        eng.addOrUpdateCampaign(main);

        // Attempting to enable via setCampaignEnabled, batch undo, or dialog resume MUST NEVER auto-schedule!
        check(!eng.setCampaignEnabled("main", true), "setCampaignEnabled(main, true) must refuse manual-only");
        check(0 == eng.setCampaignsEnabledByName(Collections.singletonList("main"), true),
                "setCampaignsEnabledByName must skip manual-only");
        check(eng.resumeCampaignsForDialogNames(0, -100777888L).isEmpty(),
                "resumeCampaignsForDialogNames must not enable manual-only");
        check(!main.enabled, "main.enabled must remain false");
        check(!eng.hasActiveCampaigns(), "manual-only must never mark scheduler active");
        check(eng.getNextDueCampaignDelayMs(0, 1_700_000_000_000L) == -1L,
                "manual-only must return -1L scheduler delay");
        check(eng.collectDueBroadcasts(0, 1_700_005_000L).isEmpty(),
                "manual-only must produce 0 due dispatches");

        // Legacy corrupted state where "main" was saved with intervalSec=1800, enabled=1, repeatIntervalMin=0
        String corrupted = "V1\\n"
                + "CAMP\\tmain\\tHello\\t0\\t1800\\t0\\t\\t0\\t1\\t-100777888\\t\\t0\\n"
                + "CAMPEX\\tmain\\t\\t\\t-100777888\\t\\t0\\t2\\t5\\t10\\t30\\t0\\t\\t0\\t0\\t\\t\\t0\\n";
        ColgramColemailerEngine loaded = ColgramColemailerEngine.newStandaloneForTest();
        loaded.loadFromSerializedState(corrupted);
        ColgramColemailerEngine.BroadcastCampaign fixed = loaded.getCampaign("main");
        check(fixed != null, "loaded main must exist");
        check(fixed.intervalSec == 0L, "corrupted legacy main intervalSec must sanitize to 0L");
        check(!fixed.enabled, "corrupted legacy main must sanitize enabled=false");
        check(!loaded.hasActiveCampaigns(), "sanitized main must not be active");
        check(loaded.getNextDueCampaignDelayMs(0, 1_700_000_000_000L) == -1L,
                "sanitized main must return -1L delay");

        // Explicit repeatIntervalMin > 0 schedules normally, then turning back to 0 returns to manual-only
        fixed.repeatIntervalMin = 30;
        fixed.intervalSec = 1800L;
        fixed.enabled = true;
        loaded.addOrUpdateCampaign(fixed);
        check(!ColgramColemailerEngine.isManualOnlyCampaign(fixed), "repeat=30m is scheduled, not manual-only");
        check(loaded.hasActiveCampaigns(), "scheduled campaign must be active");
        loaded.armMissingBaselines(0, 1_700_000_000L);
        check(loaded.getNextDueCampaignDelayMs(0, 1_700_000_000_000L) == 1_800_000L,
                "scheduled 30m campaign must compute 1_800_000ms delay");

        fixed.repeatIntervalMin = 0;
        fixed.intervalSec = 0L;
        loaded.addOrUpdateCampaign(fixed);
        check(!fixed.enabled && fixed.intervalSec == 0L, "turning repeat off must restore manual-only");
        check(loaded.getNextDueCampaignDelayMs(0, 1_700_005_000_000L) == -1L,
                "manual-only again must return -1L");
        System.out.println("Cg41ManualCampaignRuntimeProbe: ALL PASS");
    }
}
"""
        core_sources = [
            CORE / "ColgramAutoReplyPolicy.java",
            CORE / "ColgramColemailerEngine.java",
        ]
        config_stub = (
            "package org.colgram.core;\n"
            "public final class ColgramConfig {\n"
            "    public static String getColemailerState() { return \"\"; }\n"
            "    public static void setColemailerState(String s) {}\n"
            "}\n"
        )
        notif_stub = (
            "package org.colgram.core;\n"
            "public final class ColgramNotificationCenter {\n"
            "    public static void notifyColemailerEvent(String t, String s, boolean err) {}\n"
            "}\n"
        )
        cryo_stub = (
            "package org.colgram.core;\n"
            "public final class ColgramCryoPulse {\n"
            "    public static final class CryoSnapshot {\n"
            "        public final boolean coolLock = false;\n"
            "        public final boolean appForeground = true;\n"
            "        public final boolean screenInteractive = true;\n"
            "    }\n"
            "    private static final CryoSnapshot SNAP = new CryoSnapshot();\n"
            "    public static CryoSnapshot snapshot() { return SNAP; }\n"
            "}\n"
        )
        with tempfile.TemporaryDirectory(prefix="cg41_jvm_probe_") as td:
            td_path = pathlib.Path(td)
            probe_file = td_path / "Cg41ManualCampaignRuntimeProbe.java"
            probe_file.write_text(probe_src, encoding="utf-8")
            cfg_file = td_path / "ColgramConfig.java"
            cfg_file.write_text(config_stub, encoding="utf-8")
            notif_file = td_path / "ColgramNotificationCenter.java"
            notif_file.write_text(notif_stub, encoding="utf-8")
            cryo_file = td_path / "ColgramCryoPulse.java"
            cryo_file.write_text(cryo_stub, encoding="utf-8")
            classes_dir = td_path / "classes"
            classes_dir.mkdir()
            compile_res = subprocess.run(
                [
                    javac,
                    "-encoding",
                    "UTF-8",
                    "-d",
                    str(classes_dir),
                    *(str(p) for p in core_sources),
                    str(cfg_file),
                    str(notif_file),
                    str(cryo_file),
                    str(probe_file),
                ],
                cwd=str(REPO),
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
            if compile_res.returncode != 0:
                self.fail(f"javac failed:\n{compile_res.stdout}\n{compile_res.stderr}")
            run_res = subprocess.run(
                [java, "-cp", str(classes_dir), "org.colgram.core.Cg41ManualCampaignRuntimeProbe"],
                cwd=str(REPO),
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
            self.assertEqual(run_res.returncode, 0, f"JVM probe failed:\n{run_res.stdout}\n{run_res.stderr}")
            self.assertIn("Cg41ManualCampaignRuntimeProbe: ALL PASS", run_res.stdout)


if __name__ == "__main__":
    unittest.main(verbosity=2)
