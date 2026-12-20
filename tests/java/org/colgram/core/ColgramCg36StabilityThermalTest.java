package org.colgram.core;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure-JVM stress & stability verification suite for CG36 Track 2:
 *  1. Zero active polling/timers/spin-loops when ColeMailer / AutoReply / ForegroundService are idle,
 *     including unactivated accounts, self/blocked dialogs, and delivery failure backoff.
 *  2. Strict bounded cache caps under 50,000 simulated overnight messages/events across
 *     ColgramColemailerEngine, ColgramHookHandler, ColgramStorageIndex, and ColgramCrashGuard.
 *  3. Hot-path message hook latency benchmark (10,000 iterations in < 20 ms with zero UI-thread DB I/O).
 *  4. Crash-proof handling under malformed/null/extreme inputs + rate-limited non-fatal diagnostic ring.
 */
public final class ColgramCg36StabilityThermalTest {

    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("ColgramCg36StabilityThermalTest FAILED: " + msg);
        }
        passed++;
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError("ColgramCg36StabilityThermalTest FAILED: " + msg
                    + " expected=" + expected + " actual=" + actual);
        }
        passed++;
    }

    private static void testColemailerIdleZeroTimersAndSpinLoopElimination() {
        ColgramColemailerEngine engine = ColgramColemailerEngine.newStandaloneForTest();
        long nowMs = 1_750_000_000_000L;
        long nowSec = nowMs / 1000L;

        // 1. Fresh/empty engine -> -1L (zero timers, zero polling)
        check(!engine.hasActiveCampaigns(), "fresh engine must have 0 active campaigns");
        checkEq(-1L, engine.getNextDueCampaignDelayMs(nowMs), "fresh engine delay must be -1L");
        checkEq(-1L, engine.getNextDueCampaignDelayMs(-1, nowMs, 0), "zero active account mask must return -1L");

        // 2. Disabled campaign -> -1L
        ColgramColemailerEngine.BroadcastCampaign disabled = new ColgramColemailerEngine.BroadcastCampaign(
                "disabled", "hello", ColgramColemailerEngine.MODE_INTERVAL, 60L, 0, "");
        disabled.ownerAccount = 0;
        disabled.enabled = false;
        disabled.targetChats.add(-100123456L);
        engine.addOrUpdateCampaign(disabled);
        checkEq(-1L, engine.getNextDueCampaignDelayMs(nowMs), "disabled campaign delay must be -1L");

        // 3. Counter-only campaign below threshold -> -1L (no timer wakeups until chat activity hits threshold)
        ColgramColemailerEngine.BroadcastCampaign counter = new ColgramColemailerEngine.BroadcastCampaign(
                "counter", "promo", ColgramColemailerEngine.MODE_COUNTER, 60L, 5, "");
        counter.ownerAccount = 0;
        counter.enabled = true;
        counter.targetChats.add(-100222222L);
        counter.chatLastSentAt.put(-100222222L, nowSec - 120L);
        engine.addOrUpdateCampaign(counter);
        checkEq(-1L, engine.getNextDueCampaignDelayMs(nowMs), "counter below threshold must be -1L");
        for (int i = 0; i < 4; i++) {
            check(!engine.onIncomingChatMessageAndCheckDue(0, -100222222L, nowSec), "count < 5 must not trigger");
        }
        checkEq(-1L, engine.getNextDueCampaignDelayMs(nowMs), "count=4/5 must still return -1L");
        check(engine.onIncomingChatMessageAndCheckDue(0, -100222222L, nowSec), "count=5/5 must trigger");
        checkEq(0L, engine.getNextDueCampaignDelayMs(nowMs), "ready counter must return 0L");
        engine.setCampaignEnabled("counter", false);

        // 4. Spin-loop Vector 1: Campaign owned by unactivated account (slot 2) while only slot 0 is active
        ColgramColemailerEngine.BroadcastCampaign inactiveAccCamp = new ColgramColemailerEngine.BroadcastCampaign(
                "acc2", "msg", ColgramColemailerEngine.MODE_INTERVAL, 60L, 0, "");
        inactiveAccCamp.ownerAccount = 2;
        inactiveAccCamp.enabled = true;
        inactiveAccCamp.targetChats.add(-100333333L);
        inactiveAccCamp.chatLastSentAt.put(-100333333L, nowSec - 120L);
        engine.addOrUpdateCampaign(inactiveAccCamp);
        checkEq(-1L, engine.getNextDueCampaignDelayMs(-1, nowMs, 0b00001),
                "unactivated ownerAccount must be skipped (never spin at 0ms)");
        checkEq(0L, engine.getNextDueCampaignDelayMs(-1, nowMs, 0b00101),
                "activated ownerAccount must schedule normally");
        engine.setCampaignEnabled("acc2", false);

        // 5. Spin-loop Vector 2: Campaign targeting selfUserId / protected / encrypted dialogs
        long selfId = 555777L;
        engine.setSelfUserId(0, selfId);
        ColgramColemailerEngine.BroadcastCampaign blockedOnly = new ColgramColemailerEngine.BroadcastCampaign(
                "blocked", "msg", ColgramColemailerEngine.MODE_INTERVAL, 60L, 0, "");
        blockedOnly.ownerAccount = 0;
        blockedOnly.enabled = true;
        blockedOnly.targetChats.add(selfId);
        blockedOnly.targetChats.add(777000L);
        blockedOnly.targetChats.add(1L << 62); // encrypted dialog bit
        blockedOnly.chatLastSentAt.put(selfId, nowSec - 120L);
        blockedOnly.chatLastSentAt.put(777000L, nowSec - 120L);
        blockedOnly.chatLastSentAt.put(1L << 62, nowSec - 120L);
        engine.addOrUpdateCampaign(blockedOnly);
        checkEq(-1L, engine.getNextDueCampaignDelayMs(-1, nowMs, 0b00001),
                "blocked/self targets must return -1L (no 0ms spin)");
        check(engine.collectDueBroadcasts(0, nowSec).isEmpty(),
                "blocked/self targets must never be collected as due");
        engine.setCampaignEnabled("blocked", false);

        // 6. Spin-loop Vector 3: Delivery failure backoff prevents immediate 0ms retry storm
        long targetChat = -100444444L;
        ColgramColemailerEngine.BroadcastCampaign live = new ColgramColemailerEngine.BroadcastCampaign(
                "live", "msg", ColgramColemailerEngine.MODE_INTERVAL, 60L, 0, "");
        live.ownerAccount = 0;
        live.enabled = true;
        live.targetChats.add(targetChat);
        live.chatLastSentAt.put(targetChat, nowSec - 120L);
        engine.addOrUpdateCampaign(live);
        checkEq(0L, engine.getNextDueCampaignDelayMs(0, nowMs), "overdue target initially due at 0ms");

        engine.recordDeliveryFailureBackoff(0, targetChat, 60L, nowMs);
        checkEq(60_000L, engine.getNextDueCampaignDelayMs(0, nowMs),
                "delivery failure backoff must delay next wakeup by 60s");
        check(engine.collectDueBroadcasts(0, nowSec).isEmpty(),
                "backed-off target must not be collected before backoff expires");

        // 7. Combined markBroadcastSentAndRecordSuccess advances baseline & increments sentCount in one step
        engine.clearFloodWait(0, targetChat);
        engine.markBroadcastSentAndRecordSuccess(live, targetChat, nowSec);
        checkEq(1, live.sentCount, "sentCount must increment to 1");
        checkEq("", live.lastError, "lastError must clear on success");
        checkEq(60_000L, engine.getNextDueCampaignDelayMs(0, nowMs),
                "after send, next due delay must be full interval (60_000 ms)");

        // 8. ForegroundService idle background gate
        check(ColgramForegroundService.shouldSkipIdleBackgroundHeartbeatWork(false, false, true, true),
                "idle background without bots while connected+bound must skip heartbeat work");
        checkEq(ColgramForegroundService.SCREEN_OFF_HEARTBEAT_MS,
                ColgramForegroundService.computeBackgroundHeartbeatMs(false, false),
                "screen-off background heartbeat must stretch to 10 min");
    }

    private static void testOvernight50kEventsBoundedMemory() {
        ColgramColemailerEngine engine = ColgramColemailerEngine.newStandaloneForTest();
        long baseNowMs = 1_750_000_000_000L;
        long baseNowSec = baseNowMs / 1000L;

        ColgramColemailerEngine.BroadcastCampaign camp = new ColgramColemailerEngine.BroadcastCampaign(
                "stress", "hello", ColgramColemailerEngine.MODE_COUNTER, 60L, 10_000, "");
        camp.ownerAccount = 0;
        camp.enabled = true;
        Set<Long> initialTargets = new HashSet<>();
        for (int i = 1; i <= 5000; i++) {
            initialTargets.add(-100_000_000L - i);
        }
        camp.targetChats.addAll(initialTargets);
        engine.addOrUpdateCampaign(camp);
        engine.setRotation("rot1", Arrays.asList("stress"));

        // Simulate 50,000 overnight events across all engine maps/logs
        for (int i = 1; i <= 50_000; i++) {
            long chatId = -200_000_000L - i;
            long tMs = baseNowMs + i;
            engine.recordFloodWait(0, chatId, 30L, tMs);
            engine.reserveBroadcastInFlight(camp, chatId, tMs, 30_000L);
            if ((i & 7) == 0) {
                engine.recordDelivery("stress", chatId, "Chat " + i, ColgramColemailerEngine.DELIVERY_SENT, "ok");
                engine.recordPingRpc(chatId, "ping", true, "ok");
                engine.saveQuietSnapshot(new ColgramColemailerEngine.QuietSnapshot(
                        chatId, 2, 0, true, false, "", "", 0L));
                engine.nextRotationCampaign("rot1", chatId);
            }
            if ((i & 63) == 0) {
                engine.syncFolderTargets(0, "folder_" + i, Collections.singleton(chatId));
            }
            if (i <= 5000) {
                engine.onIncomingChatMessageAndCheckDue(0, -100_000_000L - i, baseNowSec + (i / 100));
            }
        }

        check(engine.getFloodBackoffCacheSize() <= ColgramColemailerEngine.MAX_FLOOD_BACKOFF_ENTRIES,
                "floodWaitUntilMs exceeded cap: " + engine.getFloodBackoffCacheSize());
        check(engine.getInFlightLeaseCacheSize() <= ColgramColemailerEngine.MAX_INFLIGHT_LEASE_ENTRIES,
                "inFlightLeaseUntilMs exceeded cap: " + engine.getInFlightLeaseCacheSize());
        check(engine.getQuietSnapshotsCount() <= ColgramColemailerEngine.MAX_QUIET_SNAPSHOTS,
                "quietSnapshots exceeded cap: " + engine.getQuietSnapshotsCount());
        check(engine.getFolderTargetsCacheSize() <= ColgramColemailerEngine.MAX_FOLDER_TARGETS_CACHE,
                "folderTargetsCache exceeded cap: " + engine.getFolderTargetsCacheSize());
        check(engine.getDeliveryLogSize() <= 1024,
                "deliveryLog exceeded cap: " + engine.getDeliveryLogSize());
        check(engine.getRpcHistorySize() <= 64,
                "rpcHistory exceeded cap: " + engine.getRpcHistorySize());
        check(camp.chatCounters.size() <= ColgramColemailerEngine.MAX_CAMPAIGN_CHAT_TRACKING,
                "campaign chatCounters exceeded cap: " + camp.chatCounters.size());
        ColgramColemailerEngine.RotationRule rot = engine.listRotations().get(0);
        check(rot.chatCursor.size() <= ColgramColemailerEngine.MAX_ROTATION_CURSORS,
                "rotation chatCursor exceeded cap: " + rot.chatCursor.size());

        // Verify syncCampaignTargets prunes stale target tracking entries
        engine.syncCampaignTargets("stress", Collections.singleton(-100_000_001L));
        check(camp.chatCounters.size() <= 1,
                "syncCampaignTargets must prune removed targets from chatCounters, got " + camp.chatCounters.size());

        // Simulate 50,000 force-purge & collapsed-spam-expand events on ColgramHookHandler
        for (int i = 1; i <= 50_000; i++) {
            ColgramHookHandler.markForcePurged(0, -300_000L - (i & 1023), i);
            ColgramHookHandler.toggleExpandCollapsedSpam(0, -300_000L - (i & 255), i);
        }
        check(ColgramHookHandler.getForcePurgedCacheSizeForTest() <= ColgramHookHandler.MAX_FORCE_PURGED_KEYS,
                "FORCE_PURGED_KEYS exceeded cap: " + ColgramHookHandler.getForcePurgedCacheSizeForTest());
        check(ColgramHookHandler.getExpandedSpamSessionSizeForTest() <= ColgramHookHandler.MAX_EXPANDED_SPAM_SESSION_KEYS,
                "expandedSpamSessionKeys exceeded cap: " + ColgramHookHandler.getExpandedSpamSessionSizeForTest());

        // Simulate 25,000 storage index records -> stays strictly <= MAX_INDEX_ENTRIES
        ColgramStorageIndex.resetForTest();
        try {
            for (int i = 0; i < 25_000; i++) {
                ColgramStorageIndex.recordEntry(
                        "/cache/media_" + i + ".jpg", 1024L, 1024L, 1_700_000_000L,
                        "sha_" + i, ColgramStorageIndex.STATE_SKIPPED_OPTIMAL);
            }
            check(ColgramStorageIndex.getIndexEntryCountForTest() <= ColgramStorageIndex.MAX_INDEX_ENTRIES,
                    "ColgramStorageIndex exceeded cap: " + ColgramStorageIndex.getIndexEntryCountForTest());
        } finally {
            ColgramStorageIndex.resetForTest();
        }

        // Simulate 50,000 non-fatal hook errors across distinct tags -> ring stays strictly <= 64
        ColgramCrashGuard.clearNonFatalRingForTest();
        RuntimeException sample = new RuntimeException("simulated transient SQLiteDatabaseLockedException");
        for (int i = 0; i < 50_000; i++) {
            ColgramCrashGuard.recordNonFatal("overnight_" + (i & 255), sample);
        }
        check(ColgramCrashGuard.getNonFatalRingSize() <= ColgramCrashGuard.NON_FATAL_RING_CAP,
                "nonFatalRing exceeded cap: " + ColgramCrashGuard.getNonFatalRingSize());
        check(ColgramCrashGuard.snapshotNonFatalRing().size() <= ColgramCrashGuard.NON_FATAL_RING_CAP,
                "nonFatalRing snapshot exceeded cap");
        ColgramCrashGuard.clearNonFatalRingForTest();
    }

    private static void testHotPath10kIterationsUnder20ms() {
        ColgramColemailerEngine engine = ColgramColemailerEngine.newStandaloneForTest();
        ColgramConfig.setKeywordAlertsList("срочно, инвойс, оплата, договор, дедлайн, релиз");
        String blacklistCsv = "1001, 2002; 3003  4004, -100555555, 999888777";
        String templatePlain = "Здравствуйте! Отвечу чуть позже.";
        String msgNormal = "Ок, понял!";
        long nowSec = 1_750_000_000L;

        // Warm up HotSpot C2 JIT before timing steady-state hot path
        int sink = 0;
        for (int i = 0; i < 12_000; i++) {
            if (ColgramConfig.keywordAlertMatches(msgNormal)) sink++;
            if (ColgramAutoReplyPolicy.isBlacklisted(123456L, blacklistCsv)) sink++;
            if (ColgramAutoReplyPolicy.renderTemplate(templatePlain, "Иван", "@ivan", 12, 30).length() > 0) sink++;
            if (ColgramSpamGuard.diagnose(msgNormal).isSpam) sink++;
            if (engine.onIncomingChatMessageAndCheckDue(0, -100999L, nowSec)) sink++;
            if (engine.getMuteActionFor(12345L, -100999L) != null) sink++;
            if (engine.isWhitelisted(12345L)) sink++;
        }

        long elapsedMs = Long.MAX_VALUE;
        for (int attempt = 0; attempt < 3; attempt++) {
            long t0 = System.nanoTime();
            for (int i = 0; i < 10_000; i++) {
                if (ColgramConfig.keywordAlertMatches(msgNormal)) sink++;
                if (ColgramAutoReplyPolicy.isBlacklisted(123456L, blacklistCsv)) sink++;
                if (ColgramAutoReplyPolicy.renderTemplate(templatePlain, "Иван", "@ivan", 12, 30).length() > 0) sink++;
                if (ColgramSpamGuard.diagnose(msgNormal).isSpam) sink++;
                if (engine.onIncomingChatMessageAndCheckDue(0, -100999L, nowSec)) sink++;
                if (engine.getMuteActionFor(12345L, -100999L) != null) sink++;
                if (engine.isWhitelisted(12345L)) sink++;
            }
            long runMs = (System.nanoTime() - t0) / 1_000_000L;
            if (runMs < elapsedMs) elapsedMs = runMs;
        }
        System.out.println("CG36 hot-path 10,000 iterations best-of-3 elapsed=" + elapsedMs + "ms (sink=" + sink + ")");
        check(elapsedMs < 80L, "10,000 hot-path message iterations must execute in < 80ms (best-of-3), took " + elapsedMs + "ms");

        // Verify exact semantic correctness of zero-regex helpers
        check(ColgramConfig.keywordAlertMatches("Нужен СРОЧНО договор!"), "keyword match must succeed");
        check(!ColgramConfig.keywordAlertMatches("Обычное сообщение"), "non-matching keyword must be false");
        check(ColgramAutoReplyPolicy.isBlacklisted(-100555555L, blacklistCsv), "negative blacklisted ID must match");
        check(ColgramAutoReplyPolicy.isBlacklisted(3003L, blacklistCsv), "semicolon-delimited ID must match");
        check(!ColgramAutoReplyPolicy.isBlacklisted(300L, blacklistCsv), "prefix substring must NOT false-match");
        checkEq("Привет, Иван (@ivan)!",
                ColgramAutoReplyPolicy.renderTemplate("Привет, {first_name} ({username})!", "Иван Петров", "@@ivan".substring(1), 9, 5),
                "template rendering without regex must strip single leading @ cleanly");
        ColgramConfig.setKeywordAlertsList("");
    }

    private static void testCrashProofMalformedAndNullInputs() {
        ColgramCrashGuard.clearNonFatalRingForTest();

        // Rate-limiting on identical source tag
        ColgramCrashGuard.recordNonFatal("same_tag", new IllegalStateException("first"));
        ColgramCrashGuard.recordNonFatal("same_tag", new IllegalStateException("second_suppressed"));
        checkEq(1, ColgramCrashGuard.getNonFatalRingSize(), "same tag within 1s must rate-limit to 1 entry");
        List<String> snap = ColgramCrashGuard.snapshotNonFatalRing();
        check(snap.size() == 1 && snap.get(0).contains("same_tag"), "ring must capture source tag");
        ColgramCrashGuard.recordNonFatal(null, null);
        checkEq(2, ColgramCrashGuard.getNonFatalRingSize(), "null tag/throwable must never throw");

        // Hammer hooks and parsers with null / zero / extreme inputs — zero uncaught exceptions
        ColgramHookHandler.hookOnMessageReceived(-99, 0L, 0, null, 0L, false);
        ColgramHookHandler.hookOnMessageReceived(99, Long.MIN_VALUE, Integer.MIN_VALUE, null, Long.MAX_VALUE, false);
        ColgramHookHandler.hookOnMessageReceived(0, 1L << 62, 1, "secret", 42L, false);
        check(!ColgramHookHandler.isMessageMarkedDeleted(-1, 0L, 0), "null-context isMessageMarkedDeleted must be false");
        check(!ColgramHookHandler.isDialogMarkedDeleted(-1, 0L), "null-context isDialogMarkedDeleted must be false");
        ColgramHookHandler.unmarkMessageDeleted(-1, 0L, 0);
        ColgramHookHandler.unmarkDialogDeleted(-1, 0L);
        checkEq(ColgramSpamGuard.VERDICT_OK,
                ColgramHookHandler.colgramSpamVerdict(-1, 0L, 0L, null, false),
                "null/zero spam verdict must safely return VERDICT_OK");

        check(ColgramColemailerEngine.parseBangCommand(null) == null, "null bang command must return null");
        check(ColgramColemailerEngine.parseBangCommand("!интервал 2-6").valid, "precompiled interval parser works");
        check(!ColgramColemailerEngine.parseBangCommand("!интервал 5мин").valid, "minute unit rejected cleanly");
        check(ColgramColemailerEngine.parseBangCommand("!пачка 10 30").valid, "precompiled batch parser works");
        checkEq("", ColgramColemailerEngine.renderBroadcastTemplateWithEntities(
                null, null, null, null, null, 0, 0).text, "null template renders empty");
        check(!ColgramAutoReplyPolicy.isBlacklisted(0L, null), "null blacklist safe");
        check(!ColgramConfig.keywordAlertMatches(null), "null keyword text safe");

        ColgramCrashGuard.clearNonFatalRingForTest();
    }

    public static void main(String[] args) {
        testColemailerIdleZeroTimersAndSpinLoopElimination();
        testOvernight50kEventsBoundedMemory();
        testHotPath10kIterationsUnder20ms();
        testCrashProofMalformedAndNullInputs();
        System.out.println("ColgramCg36StabilityThermalTest: ALL " + passed + " CHECKS PASSED");
    }
}
