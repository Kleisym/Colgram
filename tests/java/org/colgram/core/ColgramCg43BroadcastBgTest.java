package org.colgram.core;

import java.util.Collections;
import java.util.List;

/**
 * Pure-JVM verification suite for CG43 Engineer 2 (True 24/7 Doze-Proof Background Broadcasts):
 * 1. `ColgramColemailerEngine` live-run mirror (`setLiveRunActive`/`isLiveRunActive`),
 *    `computeBackgroundBroadcastActive`, `isBackgroundBroadcastActive`, and multi-account
 *    `pauseAllActiveCampaignNames(-1)` without breaking CG41 manual-only invariants.
 * 2. `ColgramForegroundService` background pin (`shouldKeepBackgroundAlive`), Doze keepalive
 *    interval (15m vs >=60m), allow-while-idle gate, and power/screen-off wake-skip policy
 *    for active broadcasts vs idle human accounts.
 * 3. `ColgramBootReceiver.ACTION_BROADCAST_TICK` and `ColgramForegroundService.ACTION_PAUSE_BROADCAST`
 *    action constants contract.
 */
public final class ColgramCg43BroadcastBgTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg43BroadcastBgTest FAIL [" + checks + "]: " + msg);
        }
    }

    public static void main(String[] args) {
        test1EngineBackgroundBroadcastPredicates();
        test2EngineMultiAccountNotificationPausePreservesManualOnly();
        test3ForegroundServiceKeepAliveAndDozePolicies();
        test4ActionConstantsDistinct();
        System.out.println("ColgramCg43BroadcastBgTest: ALL " + checks + " CHECKS PASSED");
    }

    private static void test1EngineBackgroundBroadcastPredicates() {
        ColgramColemailerEngine.setLiveRunActive(false);
        check(!ColgramColemailerEngine.isLiveRunActive(), "liveRunActive must start false");

        // Truth table for pure decision kernel
        check(!ColgramColemailerEngine.computeBackgroundBroadcastActive(false, false, false),
                "idle state must be false");
        check(!ColgramColemailerEngine.computeBackgroundBroadcastActive(false, true, false),
                "broadcaster ON with 0 active campaigns must be false");
        check(!ColgramColemailerEngine.computeBackgroundBroadcastActive(false, false, true),
                "broadcaster OFF with active campaigns must be false");
        check(ColgramColemailerEngine.computeBackgroundBroadcastActive(false, true, true),
                "broadcaster ON with active scheduled campaigns must be true");
        check(ColgramColemailerEngine.computeBackgroundBroadcastActive(true, false, false),
                "live manual run must activate background broadcast even if scheduled campaigns == 0");
        check(ColgramColemailerEngine.computeBackgroundBroadcastActive(true, true, true),
                "live manual run + scheduled must be true");

        // Live run mirror directly controls isBackgroundBroadcastActive()
        try {
            ColgramColemailerEngine.setLiveRunActive(true);
            check(ColgramColemailerEngine.isLiveRunActive(), "setLiveRunActive(true) must persist");
            check(ColgramColemailerEngine.isBackgroundBroadcastActive(),
                    "isBackgroundBroadcastActive() must be true while liveRunActive is true");
        } finally {
            ColgramColemailerEngine.setLiveRunActive(false);
        }
        check(!ColgramColemailerEngine.isLiveRunActive(), "setLiveRunActive(false) must clear");
    }

    private static void test2EngineMultiAccountNotificationPausePreservesManualOnly() {
        ColgramColemailerEngine eng = ColgramColemailerEngine.newStandaloneForTest();

        // Manual-only default campaign must remain disabled & non-active (CG41 invariant)
        ColgramColemailerEngine.BroadcastCampaign manual = eng.getOrCreateDefaultCampaign(0);
        manual.text = "Manual only";
        manual.targetChats.add(-100111L);
        manual.includeChatIds.add(-100111L);
        eng.addOrUpdateCampaign(manual);
        check(!manual.enabled && ColgramColemailerEngine.isManualOnlyCampaign(manual),
                "Manual-only default campaign must stay disabled");
        check(!eng.hasActiveCampaigns(), "Manual-only campaign must not mark scheduler active");

        // Two scheduled repeating campaigns across two accounts
        ColgramColemailerEngine.BroadcastCampaign acc0 =
                new ColgramColemailerEngine.BroadcastCampaign("promo0", "Hello 0",
                        ColgramColemailerEngine.MODE_INTERVAL, 900L, 0, "");
        acc0.ownerAccount = 0;
        acc0.repeatIntervalMin = 15;
        acc0.enabled = true;
        acc0.targetChats.add(-100222L);
        eng.addOrUpdateCampaign(acc0);

        ColgramColemailerEngine.BroadcastCampaign acc1 =
                new ColgramColemailerEngine.BroadcastCampaign("promo1", "Hello 1",
                        ColgramColemailerEngine.MODE_INTERVAL, 1800L, 0, "");
        acc1.ownerAccount = 1;
        acc1.repeatIntervalMin = 30;
        acc1.enabled = true;
        acc1.targetChats.add(-100333L);
        eng.addOrUpdateCampaign(acc1);

        check(eng.hasActiveCampaigns(), "Scheduled campaigns must make engine active");
        check(eng.getActiveCampaignCount(-1) == 2, "Expected 2 active campaigns across all accounts");
        check(eng.getActiveCampaignCount(0) == 1 && eng.getActiveCampaignCount(1) == 1,
                "Expected 1 active campaign per account");

        // Notification pause (`pauseAllActiveCampaignNames(-1)`) pauses every account cleanly
        List<String> paused = eng.pauseAllActiveCampaignNames(-1);
        check(paused.size() == 2 && paused.contains("promo0") && paused.contains("promo1"),
                "pauseAllActiveCampaignNames(-1) must pause all scheduled campaigns, got " + paused);
        check(!eng.hasActiveCampaigns(), "After notification pause, hasActiveCampaigns() must be false");
        check(eng.getActiveCampaignCount(-1) == 0, "After notification pause, active count must be 0");

        // Saved settings remain intact, and manual-only still refuses auto-enable
        check(eng.getCampaign("promo0") != null && !eng.getCampaign("promo0").enabled
                        && "Hello 0".equals(eng.getCampaign("promo0").text),
                "Paused campaign promo0 must keep its saved payload");
        check(!eng.setCampaignEnabled("main", true),
                "CG41 invariant: manual-only campaign must still refuse setCampaignEnabled(true)");
        check(0 == eng.setCampaignsEnabledByName(Collections.singletonList("main"), true),
                "CG41 invariant: batch resume must skip manual-only campaign");
    }

    private static void test3ForegroundServiceKeepAliveAndDozePolicies() {
        // 2-arg backward compatibility
        check(!ColgramForegroundService.shouldKeepBackgroundAlive(false, false),
                "2-arg false/false must be false");
        check(ColgramForegroundService.shouldKeepBackgroundAlive(true, false),
                "2-arg alwaysBg=true must be true");
        check(ColgramForegroundService.shouldKeepBackgroundAlive(false, true),
                "2-arg hasBots=true must be true");

        // 3-arg CG43 broadcast pin
        check(!ColgramForegroundService.shouldKeepBackgroundAlive(false, false, false),
                "3-arg all-false must be false");
        check(ColgramForegroundService.shouldKeepBackgroundAlive(false, false, true),
                "3-arg hasActiveBroadcast=true must keep FGS alive even when alwaysBg=false and hasBots=false");

        // Doze keepalive interval: 15m (900_000ms) for bots OR active broadcasts; >=60m for idle human
        long botInterval = ColgramForegroundService.computeDozeKeepaliveIntervalMs(true, false);
        long bcInterval = ColgramForegroundService.computeDozeKeepaliveIntervalMs(false, true);
        long humanIdleInterval = ColgramForegroundService.computeDozeKeepaliveIntervalMs(false, false);
        check(botInterval == 900_000L, "Bot Doze interval must be 900_000ms, got " + botInterval);
        check(bcInterval == 900_000L, "Broadcast Doze interval must match urgent 900_000ms, got " + bcInterval);
        check(humanIdleInterval >= 3_600_000L, "Idle human Doze interval must remain >=60m, got " + humanIdleInterval);

        // setAndAllowWhileIdle gate
        check(!ColgramForegroundService.shouldAllowWhileIdleDozeAlarm(false, false),
                "Idle human without bots or broadcasts must not break Doze");
        check(ColgramForegroundService.shouldAllowWhileIdleDozeAlarm(true, false),
                "Bot accounts must allow while-idle Doze alarm");
        check(ColgramForegroundService.shouldAllowWhileIdleDozeAlarm(false, true),
                "Active broadcasts must allow while-idle Doze alarm");

        // Power/screen-off wake skip gate
        check(ColgramForegroundService.shouldSkipDozeWakeForPower(false, false, true, true, 0L),
                "Idle human under power throttle must skip Doze wake");
        check(ColgramForegroundService.shouldSkipDozeWakeForPower(false, false, false, false, 7_200_000L),
                "Idle human after long screen-off must skip Doze wake");
        check(!ColgramForegroundService.shouldSkipDozeWakeForPower(false, true, true, false, 7_200_000L),
                "Active broadcast must NEVER skip Doze wake under screen-off or power throttle");
        check(!ColgramForegroundService.shouldSkipDozeWakeForPower(true, false, true, false, 7_200_000L),
                "Bot account must not skip Doze wake");
    }

    private static void test4ActionConstantsDistinct() {
        check(ColgramBootReceiver.ACTION_BROADCAST_TICK != null
                        && !ColgramBootReceiver.ACTION_BROADCAST_TICK.isEmpty(),
                "ColgramBootReceiver.ACTION_BROADCAST_TICK must be non-empty");
        check(ColgramForegroundService.ACTION_PAUSE_BROADCAST != null
                        && !ColgramForegroundService.ACTION_PAUSE_BROADCAST.isEmpty(),
                "ColgramForegroundService.ACTION_PAUSE_BROADCAST must be non-empty");
        check(!ColgramBootReceiver.ACTION_BROADCAST_TICK.equals(ColgramForegroundService.ACTION_DOZE_KEEPALIVE),
                "ACTION_BROADCAST_TICK must differ from ACTION_DOZE_KEEPALIVE");
        check(!ColgramForegroundService.ACTION_PAUSE_BROADCAST.equals(ColgramForegroundService.ACTION_DOZE_KEEPALIVE),
                "ACTION_PAUSE_BROADCAST must differ from ACTION_DOZE_KEEPALIVE");
    }
}
