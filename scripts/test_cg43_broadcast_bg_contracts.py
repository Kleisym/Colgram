#!/usr/bin/env python3
"""CG43 Engineer 2 — True 24/7 Doze-Proof Background Broadcasts Contract Suite.

Verifies:
1. Exact EOL compliance (pure LF on core & test files; pure CRLF on bridge & activity templates
   guarded with `if os.name == "nt":` and zero mixed EOL everywhere).
2. Clean `javac` syntax via `scripts/colgram-check.py --syntax` on both edited templates.
3. `ColgramColemailerEngine.java` pure-Java discipline + `setLiveRunActive` / `isBackgroundBroadcastActive`.
4. `ColgramForegroundService.java` FGS pin (`shouldKeepBackgroundAlive`, `onTaskRemoved`),
   `updateBroadcastNotification`, `ACTION_PAUSE_BROADCAST`, Doze keepalive for `hasBots || broadcastActive`,
   and preserved `DOZE_WAKELOCK_MS = 1_500L`.
5. `ColgramBootReceiver.java` (`ACTION_BROADCAST_TICK` + `goAsync()` -> `onDozeBroadcastAlarm`)
   and `ColgramBootJobService.java` (`startScheduler()` restoration on active campaigns).
6. `ColgramNativeColemailerBridge.java`:
   - `PendingIntent.getBroadcast` -> `ColgramBootReceiver.ACTION_BROADCAST_TICK` (zero `OnAlarmListener`)
     for ALL `safeDelay > 0L` (API 31+ exact-alarm check + fallback, API 23-30 `setExactAndAllowWhileIdle`),
     keeping `AlarmManager.ELAPSED_REALTIME_WAKEUP` & `cancelScheduledDozeAlarm()` intact (CG64).
   - `onDozeBroadcastAlarm(Context, BroadcastReceiver.PendingResult)` with bounded `PARTIAL_WAKE_LOCK`
     `"colgram:broadcast_dispatch"` and safe `pending.finish()` in `finally`.
   - Bounded `PARTIAL_WAKE_LOCK` `"colgram:broadcast_dispatch"` in `submitActiveRunWorker()`
     (`sleepMs + ACTIVE_RUN_STEP_WAKELOCK_BUFFER_MS`, released in `finally`, keeps `activeRunLock.wait(remainingMs)`)
     AND in `runDueBroadcastsOnUi()` -> `enqueueBroadcastDispatch()` (`maxQueuedDelayMs + QUEUED_DISPATCH_WAKELOCK_BUFFER_MS`,
     released on drain & `stopScheduler()`).
   - `rescheduleScheduler()` retries `activeMask == 0` up to 5 times at 2.5s instead of dropping to `0L`.
   - Pre-send `ConnectionsManager` wake (`getPauseTime() != 0 || cm.colgramIsRawDisconnected()` ->
     `resumeNetworkMaybe()` + `checkConnection()`) and bg-thread `ColgramDpiBypass.restartIfDeadAndWait(1500L)`.
   - `pauseOrStopFromNotification()` cleanly pauses active run & scheduled campaigns without auto-resume.
   - Preserves all CG41 `isManualOnlyCampaign` and `resumeActiveRun` invariants.
7. `ColgramBroadcastActivity.java` compact non-blocking warning banner visible ONLY when battery
   exemption or API 31+ exact-alarm permission is missing, with 1-tap fix action and `onResume()` refresh.
"""
from __future__ import annotations

import os
import pathlib
import subprocess
import sys
import unittest

REPO = pathlib.Path(__file__).resolve().parents[1]
SCRIPTS = REPO / "scripts"
TEMPLATES = SCRIPTS / "templates"
CORE = REPO / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
JAVA_TESTS = REPO / "tests" / "java" / "org" / "colgram" / "core"

LF_FILES = (
    CORE / "ColgramColemailerEngine.java",
    CORE / "ColgramForegroundService.java",
    CORE / "ColgramBootReceiver.java",
    CORE / "ColgramInternalReceiver.java",
    CORE / "ColgramBootJobService.java",
    JAVA_TESTS / "ColgramCg43BroadcastBgTest.java",
    pathlib.Path(__file__).resolve(),
)

CRLF_FILES = (
    TEMPLATES / "ColgramNativeColemailerBridge.java",
    TEMPLATES / "ColgramBroadcastActivity.java",
)


def _read_norm(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8").replace("\r\n", "\n")


def _extract_method(src: str, signature_prefix: str) -> str:
    idx = src.find(signature_prefix)
    if idx < 0:
        raise AssertionError(f"Method signature not found: {signature_prefix}")
    brace = src.find("{", idx)
    if brace < 0:
        raise AssertionError(f"Opening brace not found for: {signature_prefix}")
    depth = 0
    for pos in range(brace, len(src)):
        ch = src[pos]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return src[idx : pos + 1]
    raise AssertionError(f"Unclosed brace for: {signature_prefix}")


class TestCg43BroadcastBgContracts(unittest.TestCase):

    def test_01_pure_eols_and_template_syntax(self) -> None:
        for p in LF_FILES:
            self.assertTrue(p.is_file(), f"Missing pure-LF file: {p}")
            raw = p.read_bytes()
            self.assertEqual(raw.count(b"\r"), 0, f"{p.name} must be pure LF (found CR)")
            self.assertGreater(raw.count(b"\n"), 0, f"{p.name} appears empty")

        for p in CRLF_FILES:
            self.assertTrue(p.is_file(), f"Missing template file: {p}")
            raw = p.read_bytes()
            crlf = raw.count(b"\r\n")
            bare_lf = raw.count(b"\n") - crlf
            self.assertFalse(crlf > 0 and bare_lf > 0, f"Mixed EOL in {p.name}: crlf={crlf}, bare_lf={bare_lf}")
            if os.name == "nt":
                self.assertGreater(crlf, 0, f"{p.name} must be pure CRLF on Windows")
                self.assertEqual(bare_lf, 0, f"{p.name} must have 0 bare LF on Windows")

        proc = subprocess.run(
            [sys.executable, "-B", str(SCRIPTS / "colgram-check.py"), "--syntax", *(str(p) for p in CRLF_FILES)],
            cwd=str(REPO),
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        self.assertEqual(proc.returncode, 0, f"Syntax check failed:\n{proc.stdout}\n{proc.stderr}")

    def test_02_core_engine_fgs_boot_receiver_and_job_contracts(self) -> None:
        eng = _read_norm(CORE / "ColgramColemailerEngine.java")
        for banned in ("import org.telegram.", "import org.json.", "import android."):
            self.assertNotIn(banned, eng, f"ColgramColemailerEngine must remain pure Java ({banned})")
        for sym in (
            "public static void setLiveRunActive(boolean active)",
            "public static boolean isLiveRunActive()",
            "public static boolean computeBackgroundBroadcastActive(",
            "public static boolean isBackgroundBroadcastActive()",
        ):
            self.assertIn(sym, eng, f"ColgramColemailerEngine missing {sym}")

        fgs = _read_norm(CORE / "ColgramForegroundService.java")
        for sym in (
            "private static final long DOZE_WAKELOCK_MS = 1_500L;",
            'public static final String ACTION_PAUSE_BROADCAST = "org.colgram.action.PAUSE_BROADCAST";',
            "public static void updateBroadcastNotification(Context ctx, boolean active, String title, String detail)",
            "static boolean shouldKeepBackgroundAlive(boolean alwaysBackgroundEnabled,",
            "boolean hasActiveBroadcast)",
            "static long computeDozeKeepaliveIntervalMs(boolean hasBots, boolean broadcastActive)",
            "static boolean shouldAllowWhileIdleDozeAlarm(boolean hasBots, boolean broadcastActive)",
            "static boolean shouldSkipDozeWakeForPower(boolean hasBots,",
            "invokePauseOrStopBroadcastFromNotification();",
            "kickBroadcastSchedulerIfActive();",
            'bridge.getMethod("pauseOrStopFromNotification").invoke(null);',
        ):
            self.assertIn(sym, fgs, f"ColgramForegroundService missing {sym}")
        task_removed = _extract_method(fgs, "public void onTaskRemoved(Intent rootIntent)")
        self.assertIn("ColgramColemailerEngine.isBackgroundBroadcastActive()", task_removed)

        br = _read_norm(CORE / "ColgramBootReceiver.java")
        self.assertIn(
            'public static final String ACTION_BROADCAST_TICK = "org.colgram.messenger.ACTION_BROADCAST_TICK";',
            br,
            "ColgramBootReceiver must keep ACTION_BROADCAST_TICK constant for compatibility",
        )
        self.assertNotIn("dispatchBroadcastTick(", br, "Exported ColgramBootReceiver must not dispatch internal broadcast tick")
        self.assertNotIn("ACTION_ENABLE_BYPASS", br, "Exported ColgramBootReceiver must not handle ACTION_ENABLE_BYPASS")
        self.assertNotIn("ACTION_DOZE_KEEPALIVE", br, "Exported ColgramBootReceiver must not handle ACTION_DOZE_KEEPALIVE")

        ir = _read_norm(CORE / "ColgramInternalReceiver.java")
        for sym in (
            "public static final String ACTION_BROADCAST_TICK = ColgramBootReceiver.ACTION_BROADCAST_TICK;",
            "ACTION_BROADCAST_TICK.equals(action)",
            "goAsync()",
            '"onDozeBroadcastAlarm", Context.class, BroadcastReceiver.PendingResult.class',
            "pending.finish();",
        ):
            self.assertIn(sym, ir, f"ColgramInternalReceiver missing {sym}")

        job = _read_norm(CORE / "ColgramBootJobService.java")
        for sym in (
            "ColgramColemailerEngine.isBackgroundBroadcastActive()",
            "kickBroadcastSchedulerIfActive(app);",
            'bridge.getMethod("startScheduler").invoke(null);',
        ):
            self.assertIn(sym, job, f"ColgramBootJobService missing {sym}")

    def test_03_bridge_doze_alarm_wakelocks_retry_network_and_cg41_parity(self) -> None:
        bridge = _read_norm(TEMPLATES / "ColgramNativeColemailerBridge.java")

        # Must replace AlarmManager.OnAlarmListener with PendingIntent broadcast to ColgramBootReceiver
        self.assertNotIn("AlarmManager.OnAlarmListener", bridge, "Legacy OnAlarmListener must be replaced by PendingIntent")
        self.assertNotIn("if (safeDelay >= 5_000L)", bridge, "Doze alarm must cover ALL safeDelay > 0L")

        for sym in (
            'private static final String BROADCAST_WAKELOCK_TAG = "colgram:broadcast_dispatch";',
            "private static final long ACCOUNT_MASK_RETRY_DELAY_MS = 2_500L;",
            "private static final int ACCOUNT_MASK_MAX_RETRIES = 5;",
            "private static final long ACTIVE_RUN_STEP_WAKELOCK_BUFFER_MS = 15_000L;",
            "private static final long QUEUED_DISPATCH_WAKELOCK_BUFFER_MS = 20_000L;",
            "ColgramInternalReceiver.class",
            "ColgramBootReceiver.ACTION_BROADCAST_TICK",
            "PendingIntent.getBroadcast(",
            "AlarmManager.ELAPSED_REALTIME_WAKEUP",
            "cancelScheduledDozeAlarm()",
            "am.canScheduleExactAlarms()",
            "am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP",
            "am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP",
            "public static void onDozeBroadcastAlarm(Context ctx, BroadcastReceiver.PendingResult pending)",
            "public static void pauseOrStopFromNotification()",
            "ColgramColemailerEngine.setLiveRunActive(",
            "ColgramForegroundService.start(app)",
            "ColgramForegroundService.updateBroadcastNotification(",
            "PowerManager.PARTIAL_WAKE_LOCK",
            "activeRunLock.wait(remainingMs);",
            "ColgramHookHandler.canAutoRestartDpiBypass()",
            "ColgramDpiBypass.restartIfDeadAndWait(1500L);",
            "cm.getPauseTime() != 0 || cm.colgramIsRawDisconnected()",
            "cm.resumeNetworkMaybe();",
            "cm.checkConnection();",
        ):
            self.assertIn(sym, bridge, f"ColgramNativeColemailerBridge missing {sym}")

        # Verify onDozeBroadcastAlarm acquires wakeLock and always finishes pending
        alarm_fn = _extract_method(bridge, "public static void onDozeBroadcastAlarm(")
        self.assertIn("acquireScopedBroadcastWakeLock(", alarm_fn)
        self.assertIn("runDueBroadcastsOnUi();", alarm_fn)
        self.assertIn("pending.finish();", alarm_fn)
        self.assertIn("releaseWakeLockSafe(", alarm_fn)

        # Verify rescheduleScheduler retries activeMask == 0 up to 5 times at 2.5s and arms alarm for all safeDelay > 0L
        resched_fn = _extract_method(bridge, "private static void rescheduleScheduler(boolean zeroDispatchGuard)")
        self.assertIn("ACCOUNT_MASK_MAX_RETRIES", resched_fn)
        self.assertIn("ACCOUNT_MASK_RETRY_DELAY_MS", resched_fn)
        self.assertIn("if (alarmAtMs > nowMs)", resched_fn)
        self.assertIn("scheduleDozeResilientAlarm(alarmAtMs);", resched_fn)
        self.assertIn("syncBackgroundBroadcastState(", resched_fn)

        # Verify submitActiveRunWorker acquires per-step wakeLock (sleepMs + 15s) and releases in finally
        worker_fn = _extract_method(bridge, "private static void submitActiveRunWorker(final ActiveRunState state)")
        self.assertIn("ACTIVE_RUN_STEP_WAKELOCK_BUFFER_MS + 15_000L", worker_fn)
        self.assertIn("releaseWakeLockSafe(stepWakeLock);", worker_fn)
        self.assertIn("syncBackgroundBroadcastState(false);", worker_fn)

        # Verify runDueBroadcastsOnUi + enqueueBroadcastDispatch use bounded computeDispatchWakeLockHoldMs (<=15s) and release on drain/stop
        due_fn = _extract_method(bridge, "private static void runDueBroadcastsOnUi()")
        self.assertIn("computeDispatchWakeLockHoldMs(maxQueuedDelayMs)", due_fn)
        self.assertIn("acquireOrExtendDispatchWakeLock(holdMs);", due_fn)
        enq_idx = bridge.find("long[] outDelayMs)")
        self.assertGreater(enq_idx, 0, "6-arg enqueueBroadcastDispatch(..., long[] outDelayMs) not found")
        enq_fn = _extract_method(bridge[enq_idx:], "long[] outDelayMs)")
        self.assertIn("computeDispatchWakeLockHoldMs(delayMs)", enq_fn)
        self.assertIn("acquireOrExtendDispatchWakeLock(initialHoldMs);", enq_fn)
        self.assertIn("ALARM_DISPATCH_WAKELOCK_MS", enq_fn)
        self.assertIn("releaseDispatchWakeLock(false);", enq_fn)
        stop_fn = _extract_method(bridge, "public static void stopScheduler()")
        self.assertIn("releaseDispatchWakeLock(true);", stop_fn)

        # Verify pre-send network & DPI bypass wake
        sync_fn = _extract_method(bridge, "private static boolean dispatchCampaignToChatSync(")
        async_fn = _extract_method(bridge, "private static boolean dispatchCampaignToChatAsync(")
        send_fn = _extract_method(bridge, "private static boolean sendClientPost(")
        self.assertIn("ensureDpiBypassReadyOnBg();", sync_fn)
        self.assertIn("ensureDpiBypassReadyOnBg();", async_fn)
        self.assertIn("ensureAccountConnectionReadyForBroadcast(account);", send_fn)

        # Verify pauseOrStopFromNotification never auto-enables campaigns
        notif_pause_fn = _extract_method(bridge, "public static void pauseOrStopFromNotification()")
        self.assertIn("pauseAllActiveCampaignNames(-1);", notif_pause_fn)
        self.assertIn("pauseActiveRun();", notif_pause_fn)
        self.assertIn("ColgramColemailerEngine.setLiveRunActive(false);", notif_pause_fn)
        self.assertNotIn("setCampaignEnabled(", notif_pause_fn)
        self.assertNotIn("resumeActiveRun(", notif_pause_fn)

        # Verify CG41 invariants strictly preserved
        resume_fn = _extract_method(bridge, "public static boolean resumeActiveRun()")
        self.assertNotIn("setCampaignEnabled", resume_fn, "CG41: resumeActiveRun must never flip c.enabled = true")
        self.assertIn("syncBackgroundBroadcastState(true);", resume_fn)
        self.assertIn("if (ColgramColemailerEngine.isManualOnlyCampaign(c))", bridge)
        self.assertIn("if (ColgramColemailerEngine.isManualOnlyCampaign(camp))", bridge)

    def test_04_broadcast_activity_nonblocking_reliability_banner(self) -> None:
        bc = _read_norm(TEMPLATES / "ColgramBroadcastActivity.java")
        for sym in (
            "ROW_BG_WARNING",
            "ACT_FIX_BG_PERMS",
            "ColgramPowerGuard.isBatteryExemptionGranted(",
            "Build.VERSION.SDK_INT < 31",
            "am.canScheduleExactAlarms()",
            "ColgramForegroundService.requestBatteryExemption(ctx);",
            "Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM",
            "public void onResume()",
        ):
            self.assertIn(sym, bc, f"ColgramBroadcastActivity missing {sym}")

        rebuild_fn = _extract_method(bc, "private void rebuildRows()")
        self.assertIn("!ColgramPowerGuard.isBatteryExemptionGranted(warnCtx)", rebuild_fn)
        self.assertIn("isExactAlarmPermissionMissing(warnCtx)", rebuild_fn)
        self.assertIn("if (needBattery || needExactAlarm)", rebuild_fn)
        self.assertIn("ROW_BG_WARNING", rebuild_fn)


if __name__ == "__main__":
    unittest.main(verbosity=2)
