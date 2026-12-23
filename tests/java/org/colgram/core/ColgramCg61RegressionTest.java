package org.colgram.core;

import android.app.AlarmManager;
import android.content.SharedPreferences;
import android.os.PowerManager;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-JVM regression suite for CG61 (Smart-Pulse adaptive demand-driven keepalive,
 * ColgramStorageCapEnforcer zero-reclaim backoff &amp; single-walk Phase A optimization,
 * Cool-Lock thermal UI/blur/Lottie pacing, and storage/spam pre-filter gates):
 * 1) ColgramForegroundService Smart-Pulse decision matrix (Rules A/B/C/D/E), drop-streak
 *    escalation &amp; 2-healthy-wake decay, same-boot OEM kill vs reboot classifier,
 *    offline-immune health observation, SharedPreferences dirty-only persistence, and summary.
 * 2) ColgramStorageCapEnforcer exponential zero-reclaim backoff (2m-&gt;5m-&gt;15m-&gt;30m),
 *    growth/cap-shrink/manual/reclaim/below-85% resets, Cool-Lock/thermal deferral vs
 *    1.5x hard emergency, background scan gate (&lt;85% skip &amp; &gt;6h refresh),
 *    single-walk Phase A cleanup, idle core-thread timeout, and Anti-Delete pin safety.
 * 3) Cool-Lock &lt;35C 60 FPS feel vs &gt;=36.5C 30 FPS vs HOT/ULTRA pause invariants.
 * 4) CG61 patch/marker contracts in spam_storage_patches.py, bypass_bg_patches.py,
 *    and attach_del_perf_patches.py.
 */
public final class ColgramCg61RegressionTest {

    private static final long MIN = 60L * 1000L;
    private static final long HOUR = 60L * MIN;
    private static final long MB = 1024L * 1024L;

    private static int checks = 0;

    private ColgramCg61RegressionTest() {}

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg61RegressionTest FAIL [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(long expected, long actual, String msg) {
        checks++;
        if (expected != actual) {
            throw new AssertionError("ColgramCg61RegressionTest FAIL [" + checks + "]: "
                    + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static void checkEqStr(String expected, String actual, String msg) {
        checks++;
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("ColgramCg61RegressionTest FAIL [" + checks + "]: "
                    + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static void resetAll() {
        ColgramForegroundService.resetStateForTest();
        ColgramStorageCapEnforcer.resetForTest();
        ColgramStorageIndex.resetForTest();
        ColgramInfiniteStorage.resetForTest();
        ColgramPowerGuard.resetForTest();
        ColgramOptimizer.resetForTest();
        ColgramConfig.resetForTest();
        ColgramShieldConfig.resetForTest();
        ColgramColemailerEngine.setLiveRunActive(false);
    }

    public static void main(String[] args) throws Exception {
        try {
            testSmartPulseDecisionMatrixAndThermalStretch();
            testSmartPulseDropLearningHealAndRebootClassifier();
            testSmartPulseOfflineImmunityRuleDPrefsAndSummary();
            testStorageCapBackoffResetsAndGates();
            testStorageCapSingleWalkPhaseAExecutorAndPinSafety();
            testCoolLock60FpsFeelAndPatchScriptMarkers();
        } finally {
            resetAll();
        }
        System.out.println("ColgramCg61RegressionTest PASSED (" + checks + " checks)");
    }

    private static void testSmartPulseDecisionMatrixAndThermalStretch() {
        resetAll();

        // OFF mode: alwaysBg=false, hasBots=false, activeBroadcast=false
        ColgramForegroundService.SmartPulsePlan off = ColgramForegroundService.computeSmartPulsePlan(
                false, false, false, true, 0L, 3, 2, true, true);
        checkEqStr(ColgramForegroundService.SMART_PULSE_MODE_OFF, off.mode, "OFF mode");
        checkEq(AlarmManager.ELAPSED_REALTIME, off.alarmType, "OFF alarmType non-waking");
        check(!off.wakeup && !off.allowWhileIdle && !off.thermalStretched, "OFF wakeup/allowWhileIdle/stretched false");
        checkEq(0L, off.intervalMs, "OFF interval=0");
        checkEqStr("disabled", off.reason, "OFF reason");

        // Rule A: activeBroadcast -> DEMAND_BOT 15m waking, NEVER thermal-stretched
        ColgramForegroundService.SmartPulsePlan bcCool = ColgramForegroundService.computeSmartPulsePlan(
                false, false, true, true, 0L, 0, 5, false, false);
        checkEqStr(ColgramForegroundService.SMART_PULSE_MODE_DEMAND_BOT, bcCool.mode, "Broadcast mode");
        checkEq(AlarmManager.ELAPSED_REALTIME_WAKEUP, bcCool.alarmType, "Broadcast alarmType wakeup");
        check(bcCool.wakeup && bcCool.allowWhileIdle && !bcCool.thermalStretched, "Broadcast wakeup/allowWhileIdle");
        checkEq(15L * MIN, bcCool.intervalMs, "Broadcast interval=15m");
        checkEqStr("broadcast", bcCool.reason, "Broadcast reason");

        ColgramForegroundService.SmartPulsePlan bcThermal = ColgramForegroundService.computeSmartPulsePlan(
                true, true, true, false, -1L, 4, 0, true, false);
        checkEqStr(ColgramForegroundService.SMART_PULSE_MODE_DEMAND_BOT, bcThermal.mode, "Broadcast overrides bots");
        checkEq(15L * MIN, bcThermal.intervalMs, "Broadcast interval stays 15m even under thermal/Cool-Lock");
        check(!bcThermal.thermalStretched, "Broadcast must NEVER be thermal-stretched");

        // Rule A: hasBots (without broadcast) -> DEMAND_BOT 25m cool, 37.5m (1.5x) thermal
        ColgramForegroundService.SmartPulsePlan botCool = ColgramForegroundService.computeSmartPulsePlan(
                false, true, false, true, 0L, 0, 3, false, false);
        checkEqStr(ColgramForegroundService.SMART_PULSE_MODE_DEMAND_BOT, botCool.mode, "Bots mode");
        checkEq(AlarmManager.ELAPSED_REALTIME_WAKEUP, botCool.alarmType, "Bots alarmType wakeup");
        check(botCool.wakeup && botCool.allowWhileIdle && !botCool.thermalStretched, "Bots wakeup flags");
        checkEq(25L * MIN, botCool.intervalMs, "Bots cool interval=25m");
        checkEqStr("bots", botCool.reason, "Bots reason");

        ColgramForegroundService.SmartPulsePlan botThermal = ColgramForegroundService.computeSmartPulsePlan(
                false, true, false, true, 0L, 0, 3, true, false);
        checkEq(37L * MIN + 30_000L, botThermal.intervalMs, "Bots thermal interval=37.5m (1.5x of 25m)");
        check(botThermal.thermalStretched, "Bots thermalStretched=true");

        // Rule B: healthy steady-state alwaysBg -> ZERO_WAKE non-waking ELAPSED_REALTIME 45m -> 60m -> 90m
        ColgramForegroundService.SmartPulsePlan zw0 = ColgramForegroundService.computeSmartPulsePlan(
                true, false, false, true, -1L, 0, 0, false, false);
        checkEqStr(ColgramForegroundService.SMART_PULSE_MODE_ZERO_WAKE, zw0.mode, "ZERO_WAKE healthy=0");
        checkEq(AlarmManager.ELAPSED_REALTIME, zw0.alarmType, "ZERO_WAKE non-waking ELAPSED_REALTIME");
        check(!zw0.wakeup && !zw0.allowWhileIdle && !zw0.thermalStretched, "ZERO_WAKE never wakes Doze");
        checkEq(45L * MIN, zw0.intervalMs, "ZERO_WAKE healthy=0 -> 45m");
        checkEq(11L * MIN + 15_000L, zw0.windowMs, "ZERO_WAKE idle window = min(15m, interval/4)");
        checkEqStr("healthy_zero_wake", zw0.reason, "ZERO_WAKE reason for batteryExempt");

        ColgramForegroundService.SmartPulsePlan zw1 = ColgramForegroundService.computeSmartPulsePlan(
                true, false, false, false, 10L * MIN, 0, 1, false, false);
        checkEqStr(ColgramForegroundService.SMART_PULSE_MODE_ZERO_WAKE, zw1.mode, "ZERO_WAKE via fresh RX <35m");
        checkEq(60L * MIN, zw1.intervalMs, "ZERO_WAKE healthy=1 -> 60m");
        checkEq(15L * MIN, zw1.windowMs, "ZERO_WAKE idle window capped at 15m");

        ColgramForegroundService.SmartPulsePlan zw2 = ColgramForegroundService.computeSmartPulsePlan(
                true, false, false, true, 5L * MIN, 0, 2, false, false);
        checkEq(90L * MIN, zw2.intervalMs, "ZERO_WAKE healthy=2 -> 90m");
        checkEq(15L * MIN, zw2.windowMs, "ZERO_WAKE 90m idle window capped at 15m");

        ColgramForegroundService.SmartPulsePlan zwHigh = ColgramForegroundService.computeSmartPulsePlan(
                true, false, false, true, 5L * MIN, 0, 50, false, false);
        checkEq(90L * MIN, zwHigh.intervalMs, "ZERO_WAKE cool backoff caps at 90m");

        // Interactive screen-on with unexempt + stale RX still uses ZERO_WAKE with 5m window
        ColgramForegroundService.SmartPulsePlan zwInteractive = ColgramForegroundService.computeSmartPulsePlan(
                true, false, false, false, 40L * MIN, 0, 0, false, true);
        checkEqStr(ColgramForegroundService.SMART_PULSE_MODE_ZERO_WAKE, zwInteractive.mode, "Interactive stays ZERO_WAKE");
        checkEq(5L * MIN, zwInteractive.windowMs, "Interactive ZERO_WAKE window capped at 5m");
        checkEqStr("interactive_zero_wake", zwInteractive.reason, "Interactive ZERO_WAKE reason");

        // Rule E: Cool-Lock/thermal 1.5x stretch on ZERO_WAKE (45->67.5m, 90->120m cap)
        ColgramForegroundService.SmartPulsePlan zw0Thermal = ColgramForegroundService.computeSmartPulsePlan(
                true, false, false, true, 0L, 0, 0, true, false);
        checkEq((long) (45L * MIN * 1.5), zw0Thermal.intervalMs, "ZERO_WAKE 45m thermal stretch -> 67.5m");
        check(zw0Thermal.thermalStretched && !zw0Thermal.wakeup, "ZERO_WAKE thermal stays non-waking");

        ColgramForegroundService.SmartPulsePlan zw2Thermal = ColgramForegroundService.computeSmartPulsePlan(
                true, false, false, true, 0L, 0, 2, true, false);
        checkEq(120L * MIN, zw2Thermal.intervalMs, "ZERO_WAKE 90m thermal stretch caps at 120m");
        check(zw2Thermal.thermalStretched, "ZERO_WAKE thermalStretched=true");

        // Rule C (CG65): unexempt + stale RX (>=35m) + screen-off -> ADAPTIVE_WAKE so alwaysBackground recovers dead sockets
        ColgramForegroundService.SmartPulsePlan awStale = ColgramForegroundService.computeSmartPulsePlan(
                true, false, false, false, 35L * MIN, 0, 0, false, false);
        checkEqStr(ColgramForegroundService.SMART_PULSE_MODE_ADAPTIVE_WAKE, awStale.mode, "Unexempt stale RX -> ADAPTIVE_WAKE");
        checkEq(AlarmManager.ELAPSED_REALTIME_WAKEUP, awStale.alarmType, "Unexempt stale RX alarmType waking");
        check(awStale.wakeup && awStale.allowWhileIdle, "Unexempt stale RX wakes Doze to recover");
        checkEq(45L * MIN, awStale.intervalMs, "Unexempt stale RX interval=45m");
        checkEqStr("unexempt_stale_rx", awStale.reason, "Unexempt stale RX reason");

        // Rule C: drop-streak escalation 1->45m, 2->30m, 3+->20m even when batteryExempt + fresh RX + screenOn
        ColgramForegroundService.SmartPulsePlan aw1 = ColgramForegroundService.computeSmartPulsePlan(
                true, false, false, true, 1L * MIN, 1, 0, false, true);
        checkEqStr(ColgramForegroundService.SMART_PULSE_MODE_ADAPTIVE_WAKE, aw1.mode, "streak=1 -> ADAPTIVE_WAKE");
        checkEq(45L * MIN, aw1.intervalMs, "streak=1 -> 45m");
        checkEqStr("oem_self_heal_low", aw1.reason, "streak=1 reason");

        ColgramForegroundService.SmartPulsePlan aw2 = ColgramForegroundService.computeSmartPulsePlan(
                true, false, false, true, 1L * MIN, 2, 0, false, true);
        checkEq(30L * MIN, aw2.intervalMs, "streak=2 -> 30m");
        checkEqStr("oem_self_heal_mid", aw2.reason, "streak=2 reason");

        ColgramForegroundService.SmartPulsePlan aw3 = ColgramForegroundService.computeSmartPulsePlan(
                true, false, false, true, 1L * MIN, 3, 0, false, true);
        checkEq(20L * MIN, aw3.intervalMs, "streak=3 -> 20m");
        checkEqStr("oem_self_heal_high", aw3.reason, "streak=3 reason");

        ColgramForegroundService.SmartPulsePlan aw9 = ColgramForegroundService.computeSmartPulsePlan(
                true, false, false, true, 1L * MIN, 9, 0, false, false);
        checkEq(20L * MIN, aw9.intervalMs, "streak>5 clamped to 20m");
        checkEq(ColgramForegroundService.SMART_PULSE_MAX_DROP_STREAK, aw9.silentDropStreak, "streak clamped to max 5");

        // Rule E on ADAPTIVE_WAKE: 20m->30m, 30m->45m, 45m->45m (waking cap 45m)
        checkEq(30L * MIN, ColgramForegroundService.stretchIntervalForThermal(20L * MIN, true), "20m waking -> 30m");
        checkEq(45L * MIN, ColgramForegroundService.stretchIntervalForThermal(30L * MIN, true), "30m waking -> 45m");
        checkEq(45L * MIN, ColgramForegroundService.stretchIntervalForThermal(45L * MIN, true), "45m waking caps at 45m");
        checkEq(120L * MIN, ColgramForegroundService.stretchIntervalForThermal(90L * MIN, false), "90m non-waking caps at 120m");

        ColgramForegroundService.SmartPulsePlan aw3Thermal = ColgramForegroundService.computeSmartPulsePlan(
                true, false, false, true, 0L, 3, 0, true, false);
        checkEq(30L * MIN, aw3Thermal.intervalMs, "ADAPTIVE_WAKE streak=3 thermal stretches 20m->30m");
        check(aw3Thermal.thermalStretched && aw3Thermal.wakeup, "ADAPTIVE_WAKE thermal stays waking");

        ColgramForegroundService.SmartPulsePlan aw1Thermal = ColgramForegroundService.computeSmartPulsePlan(
                true, false, false, true, 0L, 1, 0, true, false);
        checkEq(45L * MIN, aw1Thermal.intervalMs, "ADAPTIVE_WAKE streak=1 thermal stays capped at 45m");
    }

    private static void testSmartPulseDropLearningHealAndRebootClassifier() {
        resetAll();

        // Escalation on unexpected drops clamps at SMART_PULSE_MAX_DROP_STREAK=5 and clears healthyWakes
        int streak = 0;
        int healthy = 3;
        for (int expected = 1; expected <= 6; expected++) {
            int[] next = ColgramForegroundService.transitionSmartPulseOnUnexpectedDrop(streak, healthy);
            streak = next[0];
            healthy = next[1];
            checkEq(Math.min(5, expected), streak, "Drop escalation step " + expected);
            checkEq(0, healthy, "Drop clears consecutiveHealthyWakes");
        }

        // 2-healthy-wake decay from streak=2 back to ZERO_WAKE (streak=0) then ZERO_WAKE backoff growth
        streak = 2;
        healthy = 0;
        int[] s1 = ColgramForegroundService.transitionSmartPulseOnHealthyWake(streak, healthy);
        check(s1[0] == 2 && s1[1] == 1, "1st healthy wake at streak=2 -> (2, 1)");
        int[] s2 = ColgramForegroundService.transitionSmartPulseOnHealthyWake(s1[0], s1[1]);
        check(s2[0] == 1 && s2[1] == 0, "2nd healthy wake at streak=2 heals -> (1, 0)");
        int[] s3 = ColgramForegroundService.transitionSmartPulseOnHealthyWake(s2[0], s2[1]);
        check(s3[0] == 1 && s3[1] == 1, "1st healthy wake at streak=1 -> (1, 1)");
        int[] s4 = ColgramForegroundService.transitionSmartPulseOnHealthyWake(s3[0], s3[1]);
        check(s4[0] == 0 && s4[1] == 0, "2nd healthy wake at streak=1 heals back to ZERO_WAKE (0, 0)");
        int[] s5 = ColgramForegroundService.transitionSmartPulseOnHealthyWake(s4[0], s4[1]);
        check(s5[0] == 0 && s5[1] == 1, "Healthy wake at streak=0 advances ZERO_WAKE backoff -> (0, 1)");
        int[] s6 = ColgramForegroundService.transitionSmartPulseOnHealthyWake(s5[0], s5[1]);
        check(s6[0] == 0 && s6[1] == 2, "2nd healthy wake at streak=0 advances ZERO_WAKE backoff -> (0, 2)");

        // Plan reflects healed state: ZERO_WAKE at 45m -> 60m -> 90m
        checkEqStr(ColgramForegroundService.SMART_PULSE_MODE_ZERO_WAKE,
                ColgramForegroundService.computeSmartPulsePlan(true, false, false, true, 0L, s4[0], s4[1], false, false).mode,
                "Healed streak=0 returns to ZERO_WAKE");
        checkEq(90L * MIN,
                ColgramForegroundService.computeSmartPulsePlan(true, false, false, true, 0L, s6[0], s6[1], false, false).intervalMs,
                "Healed (0,2) reaches 90m ZERO_WAKE");

        // Reboot vs same-boot OEM kill classifier
        long baseWall = 1_750_000_000_000L;
        check(ColgramForegroundService.isUnexpectedSameBootProcessKill(
                        1000, 2000, true, 500_000L, 1_100_000L, baseWall, baseWall + 600_000L, false),
                "Same-boot PID change with matching elapsed/wall delta must classify as OEM kill");
        check(ColgramForegroundService.isUnexpectedSameBootProcessKill(
                        0, 0, false, 0L, 0L, 0L, 0L, true),
                "START_STICKY null intent must classify as unexpected restart");
        check(!ColgramForegroundService.isUnexpectedSameBootProcessKill(
                        1000, 2000, true, 500_000L, 120_000L, baseWall, baseWall + 900_000L, false),
                "Reboot (curElapsed <= prevElapsed) must NOT classify as OEM kill");
        check(!ColgramForegroundService.isUnexpectedSameBootProcessKill(
                        1000, 2000, true, 100_000L, 300_000L, baseWall, baseWall + 3L * HOUR, false),
                "Reboot with larger uptime later (wallDelta >> elapsedDelta) must NOT classify as OEM kill");
        check(!ColgramForegroundService.isUnexpectedSameBootProcessKill(
                        1000, 2000, false, 500_000L, 1_100_000L, baseWall, baseWall + 600_000L, false),
                "Clean stop (prevExpectedBg=false) must NOT classify as OEM kill");
        check(!ColgramForegroundService.isUnexpectedSameBootProcessKill(
                        1000, 1000, true, 500_000L, 1_100_000L, baseWall, baseWall + 600_000L, false),
                "Same PID must NOT classify as OEM kill");
    }

    private static void testSmartPulseOfflineImmunityRuleDPrefsAndSummary() throws Exception {
        resetAll();

        // Offline-immune health observation
        checkEq(ColgramForegroundService.HEALTH_OBS_IGNORE,
                ColgramForegroundService.evaluateBackgroundHealthObservation(
                        false, true, true, true, 20L * MIN, false, false, true),
                "keepAliveWanted=false must ignore all observations");
        checkEq(ColgramForegroundService.HEALTH_OBS_IGNORE,
                ColgramForegroundService.evaluateBackgroundHealthObservation(
                        true, true, false, true, 30L * MIN, false, false, false),
                "Offline dead socket must NEVER count as unexpected OEM drop");
        checkEq(ColgramForegroundService.HEALTH_OBS_IGNORE,
                ColgramForegroundService.evaluateBackgroundHealthObservation(
                        true, true, false, false, 30L * MIN, false, false, true),
                "Offline unexpected restart must NEVER count as unexpected OEM drop");
        checkEq(ColgramForegroundService.HEALTH_OBS_UNEXPECTED_DROP,
                ColgramForegroundService.evaluateBackgroundHealthObservation(
                        true, false, true, false, 0L, false, false, true),
                "Online unexpected restart counts as OEM drop even before appInitialized");
        checkEq(ColgramForegroundService.HEALTH_OBS_IGNORE,
                ColgramForegroundService.evaluateBackgroundHealthObservation(
                        true, false, true, true, 20L * MIN, false, false, false),
                "Uninitialized app on normal pulse must be ignored");
        checkEq(ColgramForegroundService.HEALTH_OBS_IGNORE,
                ColgramForegroundService.evaluateBackgroundHealthObservation(
                        true, true, true, false, 9L * MIN, false, false, false),
                "Short background gap <10m (e.g. just exited airplane mode) must NOT count as OEM drop");
        checkEq(ColgramForegroundService.HEALTH_OBS_HEALTHY,
                ColgramForegroundService.evaluateBackgroundHealthObservation(
                        true, true, true, false, 15L * MIN, true, true, false),
                "Online healthy socket after >=10m bg gap returns HEALTH_OBS_HEALTHY");
        checkEq(ColgramForegroundService.HEALTH_OBS_UNEXPECTED_DROP,
                ColgramForegroundService.evaluateBackgroundHealthObservation(
                        true, true, true, false, 15L * MIN, false, false, false),
                "Online dead socket + dead transport after >=10m bg gap returns HEALTH_OBS_UNEXPECTED_DROP");
        checkEq(ColgramForegroundService.HEALTH_OBS_UNEXPECTED_DROP,
                ColgramForegroundService.evaluateBackgroundHealthObservation(
                        true, true, true, true, -1L, false, false, false),
                "Online dead socket on pulse alarm with unknown gap returns HEALTH_OBS_UNEXPECTED_DROP");
        checkEq(ColgramForegroundService.HEALTH_OBS_IGNORE,
                ColgramForegroundService.evaluateBackgroundHealthObservation(
                        true, true, true, true, 20L * MIN, true, false, false),
                "Telegram connected with alternate transport (external VPN) must NOT falsely trigger drop");

        // Verify offline-recovery baseline resets observed bgGap even when screenOffSinceMs is older
        Field bgBaseF = ColgramForegroundService.class.getDeclaredField("smartPulseBgBaselineElapsedMs");
        Field screenOffF = ColgramForegroundService.class.getDeclaredField("screenOffSinceMs");
        Method bgGapM = ColgramForegroundService.class.getDeclaredMethod("computeObservedBgGapMs", long.class);
        bgBaseF.setAccessible(true);
        screenOffF.setAccessible(true);
        bgGapM.setAccessible(true);
        screenOffF.setLong(null, 1_000_000L);
        bgBaseF.setLong(null, 2_500_000L); // reset after returning from airplane mode 25m later
        long postOfflineGap = (Long) bgGapM.invoke(null, 2_502_000L);
        checkEq(2_000L, postOfflineGap,
                "Post-offline smartPulseBgBaselineElapsedMs must not be overridden by older screenOffSinceMs");

        // Rule D: <1ms healthy wake skip predicate
        check(ColgramForegroundService.shouldSkipHealthyDozePulse(false, false, false, true),
                "Healthy alwaysBg human pulse skips wake work in <1ms");
        check(ColgramForegroundService.shouldSkipHealthyDozePulse(false, true, true, true),
                "Healthy bot pulse with FGS running skips wake work");
        check(!ColgramForegroundService.shouldSkipHealthyDozePulse(false, true, false, true),
                "Bot pulse with FGS stopped must NOT skip");
        check(!ColgramForegroundService.shouldSkipHealthyDozePulse(true, false, true, true),
                "Active broadcast pulse must NOT skip");
        check(!ColgramForegroundService.shouldSkipHealthyDozePulse(false, false, true, false),
                "Unhealthy socket must NOT skip");

        // Dirty-only SharedPreferences persistence & OEM kill detection round-trip
        resetAll();
        Map<String, Object> backing = new HashMap<>();
        AtomicInteger editCalls = new AtomicInteger(0);
        SharedPreferences prefs = createMockPrefs(backing, editCalls);
        long wall0 = 1_750_000_000_000L;
        backing.put("silent_drop_streak", 2);
        backing.put("consecutive_healthy_wakes", 1);
        backing.put("skipped_healthy_pulses", 7L);
        backing.put("avoided_wakeups", 11L);
        backing.put("last_alive_pid", 1234);
        backing.put("last_alive_elapsed_ms", 400_000L);
        backing.put("last_alive_wall_ms", wall0);
        backing.put("expected_bg", 1);

        check(ColgramForegroundService.loadSmartPulseFromPrefs(prefs, 5678, 700_000L, wall0 + 300_000L),
                "loadSmartPulseFromPrefs must flag same-boot OEM kill");
        checkEq(2, ColgramForegroundService.getSmartPulseSilentDropStreak(), "Loaded silentDropStreak=2");
        checkEq(1, ColgramForegroundService.getSmartPulseConsecutiveHealthyWakes(), "Loaded healthyWakes=1");
        checkEq(7L, ColgramForegroundService.getSmartPulsesSkippedHealthy(), "Loaded skippedHealthy=7");
        checkEq(11L, ColgramForegroundService.getSmartPulseAvoidedWakeups(), "Loaded avoidedWakeups=11");

        // First persist updates PID (1234 -> 5678); second persist with identical state writes nothing!
        check(ColgramForegroundService.persistSmartPulseToPrefsIfChanged(prefs, 5678, 700_000L, wall0 + 300_000L),
                "First persist after PID change must write");
        int editsAfterFirst = editCalls.get();
        checkEq(1, editsAfterFirst, "Exactly 1 SharedPreferences.edit() call on change");
        check(!ColgramForegroundService.persistSmartPulseToPrefsIfChanged(prefs, 5678, 750_000L, wall0 + 350_000L),
                "Second persist with unchanged counters and same PID must be a no-op");
        checkEq(editsAfterFirst, editCalls.get(), "Unchanged state must cause 0 SharedPreferences writes");

        // Reboot load returns false (not OEM kill)
        check(!ColgramForegroundService.loadSmartPulseFromPrefs(prefs, 9999, 50_000L, wall0 + 900_000L),
                "loadSmartPulseFromPrefs on reboot (elapsed reset) must return false");

        // getSmartPulseSummary() and formatSmartPulseSummary()
        ColgramForegroundService.SmartPulsePlan zwPlan = ColgramForegroundService.computeSmartPulsePlan(
                true, false, false, true, 0L, 0, 2, false, false);
        ColgramForegroundService.seedSmartPulseStateForTest(0, 2, 14L, 29L, zwPlan);
        String summary = ColgramForegroundService.getSmartPulseSummary();
        checkEqStr("smartPulse=ZERO_WAKE interval=90m silentDropStreak=0 healthyWakes=2 skippedHealthy=14 avoidedWakeups=29",
                summary, "getSmartPulseSummary exact format");
        String offFormatted = ColgramForegroundService.formatSmartPulseSummary(null, 0L, -1, -2, -3L, -4L);
        checkEqStr("smartPulse=OFF interval=0m silentDropStreak=0 healthyWakes=0 skippedHealthy=0 avoidedWakeups=0",
                offFormatted, "formatSmartPulseSummary clamps negatives and null mode to OFF");
    }

    private static void testStorageCapBackoffResetsAndGates() {
        resetAll();
        long cap = 1_000L * MB;
        long t0 = 10_000_000L;

        // Exponential zero-reclaim backoff schedule: 2m -> 5m -> 15m -> 30m (capped at 30m)
        checkEq(0L, ColgramStorageCapEnforcer.computeZeroReclaimBackoffMs(0), "count=0 -> 0ms");
        checkEq(2L * MIN, ColgramStorageCapEnforcer.computeZeroReclaimBackoffMs(1), "count=1 -> 2m");
        checkEq(5L * MIN, ColgramStorageCapEnforcer.computeZeroReclaimBackoffMs(2), "count=2 -> 5m");
        checkEq(15L * MIN, ColgramStorageCapEnforcer.computeZeroReclaimBackoffMs(3), "count=3 -> 15m");
        checkEq(30L * MIN, ColgramStorageCapEnforcer.computeZeroReclaimBackoffMs(4), "count=4 -> 30m");
        checkEq(30L * MIN, ColgramStorageCapEnforcer.computeZeroReclaimBackoffMs(9), "count=9 caps at 30m");

        // 4 consecutive 0-reclaim scans at 95% cap step through 2m -> 5m -> 15m -> 30m -> 30m
        long bytes95 = 950L * MB;
        long b1 = ColgramStorageCapEnforcer.recordScanOutcomeForBackoff(true, cap, false, bytes95, bytes95, 0L, t0);
        checkEq(2L * MIN, b1, "1st zero-reclaim -> 2m");
        checkEq(1, ColgramStorageCapEnforcer.getConsecutiveZeroReclaimScansForTest(), "streak=1");
        check(ColgramStorageCapEnforcer.isZeroReclaimBackoffActive(t0 + 60_000L), "Active inside 2m window");
        check(!ColgramStorageCapEnforcer.isZeroReclaimBackoffActive(t0 + 2L * MIN), "Inactive at expiry");

        long b2 = ColgramStorageCapEnforcer.recordScanOutcomeForBackoff(true, cap, false, bytes95, bytes95, 0L, t0 + 2L * MIN);
        checkEq(5L * MIN, b2, "2nd zero-reclaim -> 5m");
        long b3 = ColgramStorageCapEnforcer.recordScanOutcomeForBackoff(true, cap, false, bytes95, bytes95, 0L, t0 + 7L * MIN);
        checkEq(15L * MIN, b3, "3rd zero-reclaim -> 15m");
        long b4 = ColgramStorageCapEnforcer.recordScanOutcomeForBackoff(true, cap, false, bytes95, bytes95, 0L, t0 + 22L * MIN);
        checkEq(30L * MIN, b4, "4th zero-reclaim -> 30m");
        long b5 = ColgramStorageCapEnforcer.recordScanOutcomeForBackoff(true, cap, false, bytes95, bytes95, 0L, t0 + 52L * MIN);
        checkEq(30L * MIN, b5, "5th zero-reclaim stays capped at 30m");

        // Small growth (<16 MB and <10%) must NOT reset backoff; >=16 MB or >=10% MUST reset!
        check(!ColgramStorageCapEnforcer.hasSignificantGrowthSinceZeroReclaim(bytes95 + 10L * MB, bytes95, cap),
                "+10 MB on 950 MB (<16MB & <10%) is not significant growth");
        check(!ColgramStorageCapEnforcer.maybeResetZeroReclaimBackoff(bytes95 + 10L * MB, cap),
                "Small growth must keep backoff active");
        check(ColgramStorageCapEnforcer.hasSignificantGrowthSinceZeroReclaim(bytes95 + 16L * MB, bytes95, cap),
                "+16 MB triggers growth reset");
        check(ColgramStorageCapEnforcer.hasSignificantGrowthSinceZeroReclaim(55L * MB, 50L * MB, 60L * MB),
                "+10% (+5 MB on 50 MB) triggers growth reset");
        check(ColgramStorageCapEnforcer.maybeResetZeroReclaimBackoff(bytes95 + 16L * MB, cap),
                "Significant growth must reset backoff");
        checkEq(0, ColgramStorageCapEnforcer.getConsecutiveZeroReclaimScansForTest(), "Growth reset clears streak");

        // Cap-shrink reset
        ColgramStorageCapEnforcer.recordScanOutcomeForBackoff(true, cap, false, bytes95, bytes95, 0L, t0);
        check(ColgramStorageCapEnforcer.maybeResetZeroReclaimBackoff(bytes95, 800L * MB),
                "Cap shrink must reset backoff");
        checkEq(0, ColgramStorageCapEnforcer.getConsecutiveZeroReclaimScansForTest(), "Cap shrink clears streak");

        // Manual/force reset
        ColgramStorageCapEnforcer.recordScanOutcomeForBackoff(true, cap, false, bytes95, bytes95, 0L, t0);
        checkEq(0L, ColgramStorageCapEnforcer.recordScanOutcomeForBackoff(true, cap, true, bytes95, bytes95, 0L, t0 + 1000L),
                "manualOrForce=true resets backoff to 0");
        checkEq(0, ColgramStorageCapEnforcer.getConsecutiveZeroReclaimScansForTest(), "Manual reset clears streak");

        // Reclaim reset
        ColgramStorageCapEnforcer.recordScanOutcomeForBackoff(true, cap, false, bytes95, bytes95, 0L, t0);
        checkEq(0L, ColgramStorageCapEnforcer.recordScanOutcomeForBackoff(true, cap, false, bytes95, bytes95 - MB, MB, t0 + 1000L),
                "Positive reclaim resets backoff to 0");

        // Below-85% drop reset
        ColgramStorageCapEnforcer.recordScanOutcomeForBackoff(true, cap, false, bytes95, bytes95, 0L, t0);
        check(ColgramStorageCapEnforcer.maybeResetZeroReclaimBackoff(840L * MB, cap),
                "Dropping below 85% watermark resets backoff");
        ColgramStorageCapEnforcer.recordScanOutcomeForBackoff(true, cap, false, bytes95, bytes95, 0L, t0);
        checkEq(0L, ColgramStorageCapEnforcer.recordScanOutcomeForBackoff(true, cap, false, 800L * MB, 800L * MB, 0L, t0 + 1000L),
                "Scan finishing below 85% watermark resets backoff");

        // Manual cache clear resets backoff cleanly without Android Context
        ColgramStorageCapEnforcer.recordScanOutcomeForBackoff(true, cap, false, bytes95, bytes95, 0L, t0);
        ColgramStorageCapEnforcer.onManualCacheCleared(null);
        checkEq(0, ColgramStorageCapEnforcer.getConsecutiveZeroReclaimScansForTest(),
                "onManualCacheCleared resets backoff");

        // Cool-Lock/thermal deferral vs 1.5x hard emergency overcap
        check(!ColgramStorageCapEnforcer.isHardEmergencyOvercap(1_490L * MB, cap), "<1.5x not emergency");
        check(ColgramStorageCapEnforcer.isHardEmergencyOvercap(1_500L * MB, cap), "1.5x is emergency");
        check(!ColgramStorageCapEnforcer.shouldDeferForThermalOrCoolLock(950L * MB, cap, false, false, false),
                "Cool normal does not defer");
        check(ColgramStorageCapEnforcer.shouldDeferForThermalOrCoolLock(1_200L * MB, cap, false, false, true),
                "Cool-Lock defers soft overcap (1.2x)");
        check(ColgramStorageCapEnforcer.shouldDeferForThermalOrCoolLock(1_200L * MB, cap, false, true, false),
                "Warm thermal defers soft overcap (1.2x)");
        check(ColgramStorageCapEnforcer.shouldDeferForThermalOrCoolLock(1_200L * MB, cap, true, false, false),
                "Severe thermal defers soft overcap (1.2x)");
        check(!ColgramStorageCapEnforcer.shouldDeferForThermalOrCoolLock(1_500L * MB, cap, true, true, true),
                "Hard emergency (>=1.5x cap) is NOT deferred by Cool-Lock/thermal");

        // Background scan gate: <85% skip, >6h refresh, Cool-Lock/warm deferral, backoff block
        long recentScan = t0 - 1L * HOUR;
        long staleScan = t0 - 6L * HOUR;
        long oldBg = t0 - 30L * MIN;

        check(!ColgramStorageCapEnforcer.shouldRunBackgroundScan(
                        500L * MB, cap, true, true, false, recentScan, cap, oldBg, t0,
                        false, false, false, false),
                "Background scan skips when <85% cap and last scan <6h ago (even if dirty)");
        check(ColgramStorageCapEnforcer.shouldRunBackgroundScan(
                        500L * MB, cap, true, false, false, staleScan, cap, oldBg, t0,
                        false, false, false, false),
                "Background scan runs periodic refresh when >=6h since last full scan");
        check(ColgramStorageCapEnforcer.shouldRunBackgroundScan(
                        900L * MB, cap, true, true, false, recentScan, cap, oldBg, t0,
                        false, false, false, false),
                "Background scan runs when >=85% cap and cool");
        check(!ColgramStorageCapEnforcer.shouldRunBackgroundScan(
                        1_200L * MB, cap, true, true, false, recentScan, cap, oldBg, t0,
                        false, false, true, false),
                "Background scan defers soft overcap (1.2x) during Cool-Lock");
        check(!ColgramStorageCapEnforcer.shouldRunBackgroundScan(
                        1_200L * MB, cap, true, true, false, recentScan, cap, oldBg, t0,
                        false, true, false, false),
                "Background scan defers soft overcap (1.2x) during warm/hot thermal");
        check(ColgramStorageCapEnforcer.shouldRunBackgroundScan(
                        1_500L * MB, cap, true, true, false, recentScan, cap, oldBg, t0,
                        true, true, true, false),
                "Background scan allows >=1.5x emergency overcap during thermal/Cool-Lock when backoff inactive");
        check(!ColgramStorageCapEnforcer.shouldRunBackgroundScan(
                        1_600L * MB, cap, true, true, false, recentScan, cap, oldBg, t0,
                        false, false, false, true),
                "Background scan honors active zero-reclaim backoff even over cap");

        // File-written trigger gate honors backoff & Cool-Lock
        check(!ColgramStorageCapEnforcer.shouldTriggerOnFileWritten(
                        1_200L * MB, cap, t0 - MIN, recentScan, cap, t0, false, false, true),
                "onFileWritten honors zero-reclaim backoff");
        check(!ColgramStorageCapEnforcer.shouldTriggerOnFileWritten(
                        1_200L * MB, cap, t0 - MIN, recentScan, cap, t0, false, true, false),
                "onFileWritten defers soft overcap under Cool-Lock");
        check(ColgramStorageCapEnforcer.shouldTriggerOnFileWritten(
                        1_500L * MB, cap, t0 - MIN, recentScan, cap, t0, true, true, false),
                "onFileWritten allows 1.5x emergency overcap");
    }

    private static void testStorageCapSingleWalkPhaseAExecutorAndPinSafety() throws Exception {
        resetAll();
        File tmpRoot = Files.createTempDirectory("colgram_cg61_storage_test").toFile();
        try {
            ColgramStorageIndex.init(tmpRoot);
            ColgramInfiniteStorage.initPinsForDirectory(tmpRoot);

            // Verify idle core-thread timeout on ColgramStorageCapEnforcer executor
            Method getExecM = ColgramStorageCapEnforcer.class.getDeclaredMethod("getExecutor");
            getExecM.setAccessible(true);
            Object execObj = getExecM.invoke(null);
            check(execObj instanceof ScheduledThreadPoolExecutor, "Storage enforcer uses ScheduledThreadPoolExecutor");
            ScheduledThreadPoolExecutor ste = (ScheduledThreadPoolExecutor) execObj;
            check(ste.allowsCoreThreadTimeOut(), "Storage enforcer core thread timeout must be enabled");
            check(ste.getKeepAliveTime(TimeUnit.SECONDS) > 0L && ste.getKeepAliveTime(TimeUnit.SECONDS) <= 60L,
                    "Storage enforcer keep-alive must be bounded <=60s");

            long now = System.currentTimeMillis();
            long old30h = now - 30L * HOUR;
            long old2h = now - 2L * HOUR;
            long fresh1m = now - MIN;

            File colgramDir = new File(tmpRoot, "Colgram");
            File imagesDir = new File(colgramDir, "Images");
            File videoDir = new File(colgramDir, "Video");
            File logsDir = new File(tmpRoot, "logs");
            File ttsDir = new File(tmpRoot, "koliti_tts");
            File malformedDir = new File(tmpRoot, "malformed_database");
            File aiModelsDir = new File(tmpRoot, "colgram_ai_models");
            File mediaHistoryDir = new File(tmpRoot, "media_history");
            File shadowDir = new File(tmpRoot, "colgram_vault/shadow_previews");

            // Single-walk Phase A targets (passed directly in roots)
            File expiredLog = writeBytes(new File(logsDir, "old_diag.log"), 64 * 1024, old30h);
            File freshLog = writeBytes(new File(logsDir, "recent.log"), 16 * 1024, fresh1m);
            File expiredTts = writeBytes(new File(ttsDir, "old_voice.wav"), 64 * 1024, old30h);
            File freshTts = writeBytes(new File(ttsDir, "fresh_voice.wav"), 16 * 1024, fresh1m);
            File expiredMalformed = writeBytes(new File(malformedDir, "corrupt_old.db"), 64 * 1024, old30h);
            File expiredAiPart = writeBytes(new File(aiModelsDir, "model.gguf.part"), 64 * 1024, old30h);
            File intactAiModel = writeBytes(new File(aiModelsDir, "qwen.gguf"), 128 * 1024, old30h);

            // Phase C eviction vs Anti-Delete pinned media safety
            File unpinnedHog = writeBytes(new File(videoDir, "unpinned_clip.mp4"), (int) (12L * MB), old2h);
            File pinnedPmPhoto = writeBytes(new File(imagesDir, "pinned_pm.jpg"), (int) (4L * MB), old30h);
            File pinnedHistory = writeBytes(new File(mediaHistoryDir, "pinned_rev.jpg"), 256 * 1024, old30h);
            File pinnedShadow = writeBytes(new File(shadowDir, "424242_101.webp"), 64 * 1024, old30h);

            ColgramInfiniteStorage.pinAntiDeleteMedia(null, 424242L, 101, pinnedPmPhoto.getAbsolutePath());
            ColgramInfiniteStorage.pinAntiDeleteMedia(null, 424242L, 102, pinnedHistory.getAbsolutePath());
            ColgramInfiniteStorage.pinAntiDeleteMedia(null, 424242L, 103, pinnedShadow.getAbsolutePath());
            check(ColgramInfiniteStorage.isAntiDeletePinned(pinnedPmPhoto), "pinnedPmPhoto must be pinned");
            check(ColgramInfiniteStorage.isAntiDeletePinned(pinnedHistory), "pinnedHistory must be pinned");
            check(ColgramInfiniteStorage.isAntiDeletePinned(pinnedShadow), "pinnedShadow must be pinned");

            // Cap = 6 MB: total managed (~16 MB) > 6 MB -> Phase A prunes expired waste,
            // Phase C evicts unpinnedHog (12 MB) while preserving pinnedPmPhoto (4 MB),
            // pinnedHistory, pinnedShadow, and intactAiModel.
            ColgramStorageCapEnforcer.EnforcementReport rep = ColgramStorageCapEnforcer.enforceCapSync(
                    Arrays.asList(colgramDir, logsDir, ttsDir, malformedDir, aiModelsDir, mediaHistoryDir),
                    tmpRoot,
                    shadowDir,
                    6L * MB,
                    Collections.emptySet(),
                    null,
                    false,
                    false,
                    true,
                    now);

            check(rep.triggered, "Cap enforcement must trigger over 6 MB cap");
            check(!expiredLog.exists() && freshLog.exists(), "Single-walk Phase A prunes >24h logs and keeps fresh logs");
            check(!expiredTts.exists() && freshTts.exists(), "Single-walk Phase A prunes >24h koliti_tts and keeps fresh");
            check(!expiredMalformed.exists(), "Single-walk Phase A prunes >24h malformed_database");
            check(!expiredAiPart.exists() && intactAiModel.exists(), "Single-walk Phase A prunes >24h AI .part and keeps .gguf");
            check(!unpinnedHog.exists(), "Phase C evicts unpinned video hog over cap");
            check(pinnedPmPhoto.exists(), "Anti-Delete pinned PM photo MUST survive Phase C eviction");
            check(pinnedHistory.exists(), "Anti-Delete pinned media_history file MUST survive Phase A");
            check(pinnedShadow.exists(), "Anti-Delete pinned shadow preview MUST survive compaction/eviction");
            check(rep.phaseAReclaimedBytes >= 4L * 64L * 1024L,
                    "Phase A reclaimed bytes must include all 4 single-walk pruned files, got " + rep.phaseAReclaimedBytes);

            // Second scan where ONLY pinned 4 MB remains over a tight 3 MB cap -> 0 reclaimed -> backoff engages!
            ColgramStorageCapEnforcer.EnforcementReport rep2 = ColgramStorageCapEnforcer.enforceCapSync(
                    Arrays.asList(colgramDir, logsDir, ttsDir, malformedDir, aiModelsDir, mediaHistoryDir),
                    tmpRoot,
                    shadowDir,
                    3L * MB,
                    Collections.emptySet(),
                    null,
                    false,
                    false,
                    true,
                    now + 1000L);
            check(pinnedPmPhoto.exists(), "Pinned PM photo MUST still survive even over tighter 3 MB cap");
            checkEq(0L, rep2.getTotalFreedBytes(), "Zero-reclaim scan frees 0 bytes when only pinned media remains");
            long backoff = ColgramStorageCapEnforcer.recordScanOutcomeForBackoff(
                    true, 3L * MB, false, rep2.bytesBefore, rep2.bytesAfter, rep2.getTotalFreedBytes(), now + 1000L);
            checkEq(2L * MIN, backoff, "Zero-reclaim over-cap scan enters 2m initial backoff");
        } finally {
            deleteRec(tmpRoot);
        }
    }

    private static void testCoolLock60FpsFeelAndPatchScriptMarkers() throws Exception {
        resetAll();

        // Cool (<35C) in default ECO_SMART keeps full 60 FPS (16ms), rich motion ON, decorative pause OFF
        ColgramPowerGuard.seedSnapshotForTest(false, 85, 330, PowerManager.THERMAL_STATUS_NONE, false, false, true);
        check(!ColgramPowerGuard.isCoolLockActive(null), "33.0C must NOT trigger Cool-Lock");
        check(ColgramOptimizer.snapshotMotionState(null), "33.0C cool keeps rich motion enabled");
        checkEq(16L, ColgramOptimizer.getRecommendedDecorativeFpsIntervalMs(null), "33.0C cool keeps 16ms (60 FPS)");
        check(!ColgramOptimizer.shouldPauseDecorativeAnimations(null), "33.0C cool does not pause decorative animations");

        // Warm/Cool-Lock (>=36.5C) steps decorative pacing down to 33ms (~30 FPS) without pausing
        ColgramPowerGuard.seedSnapshotForTest(false, 80, 365, PowerManager.THERMAL_STATUS_NONE, false, false, true);
        check(ColgramPowerGuard.isCoolLockActive(null), "36.5C enters Cool-Lock");
        check(!ColgramOptimizer.snapshotMotionState(null), "36.5C Cool-Lock disables heavy LiteMode motion flags");
        checkEq(33L, ColgramOptimizer.getRecommendedDecorativeFpsIntervalMs(null), "36.5C Cool-Lock paces decorative to 33ms");
        check(!ColgramOptimizer.shouldPauseDecorativeAnimations(null), "36.5C Cool-Lock keeps 30 FPS decorative (not paused)");

        // Hysteresis holds Cool-Lock at 35.5C and exits cleanly at 35.0C back to 16ms 60 FPS
        ColgramPowerGuard.seedSnapshotForTest(false, 80, 355, PowerManager.THERMAL_STATUS_NONE, false, false, true);
        check(ColgramPowerGuard.isCoolLockActive(null), "35.5C holds Cool-Lock hysteresis");
        ColgramPowerGuard.seedSnapshotForTest(false, 80, 350, PowerManager.THERMAL_STATUS_NONE, false, false, true);
        check(!ColgramPowerGuard.isCoolLockActive(null), "35.0C exits Cool-Lock");
        checkEq(16L, ColgramOptimizer.getRecommendedDecorativeFpsIntervalMs(null), "35.0C restores 16ms (60 FPS)");

        // HOT (>=40C) pauses decorative animations completely
        ColgramPowerGuard.seedSnapshotForTest(false, 80, 405, PowerManager.THERMAL_STATUS_MODERATE, false, false, true);
        check(ColgramOptimizer.shouldPauseDecorativeAnimations(null), "40.5C HOT pauses decorative animations");

        // 1) spam_storage_patches.py CG61 markers & pre-check contracts
        String spamPy = readText("scripts/spam_storage_patches.py");
        check(spamPy.contains("// colgram-cg61-cap-muted-spam-dispatch"),
                "spam_storage_patches.py must contain // colgram-cg61-cap-muted-spam-dispatch");
        check(spamPy.contains("// colgram-cg61-prefilter-shadow-gate"),
                "spam_storage_patches.py must contain // colgram-cg61-prefilter-shadow-gate");
        check(spamPy.contains("// colgram-cg46-fast-spam-prefilter"),
                "spam_storage_patches.py must preserve // colgram-cg46-fast-spam-prefilter marker");
        check(spamPy.contains("ColgramHookHandler.shouldCaptureShadowMetadata("),
                "spam_storage_patches.py must pre-check shouldCaptureShadowMetadata before shadow capture batch/JSON");
        check(spamPy.contains("ChatObject.isChannelAndNotMegaGroup(colgramChat)")
                        && spamPy.contains("colgramMc.isDialogMuted(colgramDialogId, 0L)")
                        && spamPy.contains("colgramDispatched >= 32"),
                "spam_storage_patches.py must cap muted broadcast/megagroup dispatch");

        // 2) bypass_bg_patches.py CG61 markers (LiteMode + ChatActivity + DialogsActivity)
        String bypassPy = readText("scripts/bypass_bg_patches.py");
        check(bypassPy.contains("// colgram-cg61-litemode-cool-lock")
                        && bypassPy.contains("// colgram-cg62-keep-chat-stickers-emoji")
                        && bypassPy.contains("// colgram-cg44-litemode-adaptive")
                        && bypassPy.contains("// colgram-cg50-litemode-snapshot"),
                "bypass_bg_patches.py must preserve LiteMode Cool-Lock markers while keeping DM stickers/emoji live (CG62)");
        check(bypassPy.contains("// colgram-cg62-custom-emoji-classifier")
                        && bypassPy.contains("TL_documentAttributeCustomEmoji"),
                "bypass_bg_patches.py must classify static stickers and custom emoji as MEDIA_STICKER (CG62)");
        check(bypassPy.contains("// colgram-cg61-chat-blur-cool-lock")
                        && bypassPy.contains("ColgramOptimizer.shouldPauseDecorativeAnimations(colgramBlurCtx)")
                        && bypassPy.contains("ColgramOptimizer.getRecommendedDecorativeFpsIntervalMs(colgramBlurCtx)"),
                "bypass_bg_patches.py must contain CG61 ChatActivity Cool-Lock blur throttle");
        check(bypassPy.contains("// colgram-cg61-dialogs-blur-cool-lock")
                        && bypassPy.contains("// colgram-cg61-dialogs-edge-blur-gate")
                        && bypassPy.contains("colgramLastBlur3InvalidateMs"),
                "bypass_bg_patches.py must contain CG61 DialogsActivity blur3_InvalidateBlur & edge-effect Cool-Lock gates");

        // 3) attach_del_perf_patches.py CG61 markers (P0-7 guard + RLottieDrawable idle timeout & Cool-Lock)
        String perfPy = readText("scripts/attach_del_perf_patches.py");
        check(perfPy.contains('"' + "// colgram-cg61-chat-blur-cool-lock" + '"' + " not in _chat_blur_norm"),
                "attach_del_perf_patches.py must guard P0-7 ChatActivity blur patch when CG61 marker is present");
        check(perfPy.contains("// colgram-cg61-rlottie-idle-timeout")
                        && perfPy.contains("exec.allowCoreThreadTimeOut(true);")
                        && perfPy.contains("30L, java.util.concurrent.TimeUnit.SECONDS"),
                "attach_del_perf_patches.py must enable 30s idle core-thread timeout on RLottieDrawable pools");
        check(perfPy.contains("// colgram-cg61-rlottie-cool-lock")
                        && perfPy.contains("// colgram-cg61-rlottie-schedule-gate")
                        && perfPy.contains("// colgram-cg61-rlottie-update-gate")
                        && perfPy.contains("// colgram-cg61-rlottie-choreographer-gate"),
                "attach_del_perf_patches.py must contain all 4 RLottieDrawable Cool-Lock markers");
        check(perfPy.contains("autoRepeat == 1")
                        && perfPy.contains("autoRepeatCount < 0")
                        && perfPy.contains("customEndFrame < 0")
                        && perfPy.contains("isDice == 0")
                        && perfPy.contains("onFinishCallback == null")
                        && perfPy.contains("onAnimationEndListener == null")
                        && perfPy.contains("(args == null || args.resId == 0)"),
                "RLottieDrawable colgramIsDecorativeLoop must restrict throttling strictly to infinite decorative loops");
    }

    private static SharedPreferences createMockPrefs(Map<String, Object> store, AtomicInteger editCalls) {
        return (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getInt".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof Number ? ((Number) v).intValue() : args[1];
                    }
                    if ("getLong".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof Number ? ((Number) v).longValue() : args[1];
                    }
                    if ("getString".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof String ? v : args[1];
                    }
                    if ("getBoolean".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof Boolean ? v : args[1];
                    }
                    if ("contains".equals(name)) {
                        return store.containsKey(args[0]);
                    }
                    if ("getAll".equals(name)) {
                        return new HashMap<>(store);
                    }
                    if ("edit".equals(name)) {
                        editCalls.incrementAndGet();
                        Map<String, Object> staged = new HashMap<>();
                        Set<String> removed = new HashSet<>();
                        return Proxy.newProxyInstance(
                                SharedPreferences.Editor.class.getClassLoader(),
                                new Class<?>[]{SharedPreferences.Editor.class},
                                (ep, em, ea) -> {
                                    String en = em.getName();
                                    if ("putInt".equals(en) || "putLong".equals(en)
                                            || "putString".equals(en) || "putBoolean".equals(en)) {
                                        staged.put((String) ea[0], ea[1]);
                                        removed.remove((String) ea[0]);
                                        return ep;
                                    }
                                    if ("remove".equals(en)) {
                                        removed.add((String) ea[0]);
                                        staged.remove((String) ea[0]);
                                        return ep;
                                    }
                                    if ("clear".equals(en)) {
                                        store.clear();
                                        staged.clear();
                                        return ep;
                                    }
                                    if ("apply".equals(en) || "commit".equals(en)) {
                                        for (String k : removed) store.remove(k);
                                        store.putAll(staged);
                                        return "commit".equals(en) ? Boolean.TRUE : null;
                                    }
                                    return ep;
                                });
                    }
                    return null;
                });
    }

    private static File writeBytes(File f, int size, long mtimeMs) throws Exception {
        File parent = f.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        byte[] buf = new byte[size];
        for (int i = 0; i < size; i++) {
            buf[i] = (byte) ((i * 17 + 3) & 0xFF);
        }
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(buf);
        }
        if (mtimeMs > 0L) {
            //noinspection ResultOfMethodCallIgnored
            f.setLastModified(mtimeMs);
        }
        return f;
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) deleteRec(k);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static String readText(String relPath) throws Exception {
        return new String(Files.readAllBytes(Paths.get(relPath)), StandardCharsets.UTF_8)
                .replace("\r\n", "\n");
    }
}
