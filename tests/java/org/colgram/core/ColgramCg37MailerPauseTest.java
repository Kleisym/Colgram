package org.colgram.core;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Pure-JVM verification suite for CG37 ColeMailer 1-Tap Pause / Resume / Exclude UX:
 *  - Pausing a campaign via setCampaignEnabled(id, false) stops scheduling immediately (0 due dispatches)
 *    while preserving 100% of title, text, rich entities, buttons, media, target chats, folders,
 *    schedule, delays, and counters across serialize/reload.
 *  - Re-enabling resumes scheduling cleanly without losing configuration.
 *  - Dialog-scoped helpers: getCampaignsForDialog, getActiveCampaignsForDialog,
 *    pauseCampaignsForDialog, resumeCampaignsForDialog, excludeDialogFromCampaign.
 *  - Global 1-tap pauseAllActiveCampaigns stops every running campaign while keeping 100% saved.
 */
public final class ColgramCg37MailerPauseTest {

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static ColgramColemailerEngine.BroadcastCampaign buildRichCampaign(
            String name, int account, long... chatIds) {
        ColgramColemailerEngine.BroadcastCampaign c = new ColgramColemailerEngine.BroadcastCampaign(
                name,
                "Привет, {first_name}! Новое предложение в группе.",
                ColgramColemailerEngine.MODE_INTERVAL,
                120L,
                0,
                "Clients");
        c.ownerAccount = account;
        c.enabled = true;
        c.disablePreview = true;
        c.mediaPath = "/cache/promo_banner.jpg";
        c.minDelaySec = 3;
        c.maxDelaySec = 9;
        c.batchSize = 12;
        c.batchPauseSec = 45;
        c.repeatIntervalMin = 30;
        c.autoDeleteSec = 90;
        c.filterFlags = ColgramColemailerEngine.FILTER_SKIP_BOTS | ColgramColemailerEngine.FILTER_SKIP_MUTED;
        c.folderIds.add(7);
        c.folderNames.add("Clients");
        for (long id : chatIds) {
            c.targetChats.add(id);
            c.includeChatIds.add(id);
        }
        c.buttons.add(Collections.singletonList(
                new ColgramColemailerEngine.ButtonSpec("Открыть", "url", "https://example.org/promo")));
        c.setEntities(Arrays.asList(
                new ColgramColemailerEngine.TextEntity("bold", 0, 6, 0L, "", "", false, 0L),
                new ColgramColemailerEngine.TextEntity("custom_emoji", 22, 5, 5368324170671202286L, "", "", false, 0L)));
        c.sentCount = 14;
        c.failedCount = 1;
        return c;
    }

    private static void assertCampaignPreserved(ColgramColemailerEngine.BroadcastCampaign actual,
                                                String expectedName,
                                                int expectedAccount,
                                                long... expectedChats) {
        check(actual != null, "saved campaign must still exist after pause & reload");
        checkEq(expectedName, actual.name, "campaign name preserved");
        checkEq("Привет, {first_name}! Новое предложение в группе.", actual.text, "campaign text preserved");
        checkEq(ColgramColemailerEngine.MODE_INTERVAL, actual.mode, "campaign mode preserved");
        checkEq(120L, actual.intervalSec, "campaign intervalSec preserved");
        checkEq(0, actual.counterThreshold, "campaign counterThreshold preserved");
        checkEq("Clients", actual.folderName, "campaign folderName preserved");
        check(actual.folderIds.contains(7), "campaign folderIds preserved");
        check(actual.folderNames.contains("Clients"), "campaign folderNames preserved");
        checkEq("/cache/promo_banner.jpg", actual.mediaPath, "campaign mediaPath preserved");
        check(actual.disablePreview, "campaign disablePreview preserved");
        checkEq(3, actual.minDelaySec, "campaign minDelaySec preserved");
        checkEq(9, actual.maxDelaySec, "campaign maxDelaySec preserved");
        checkEq(12, actual.batchSize, "campaign batchSize preserved");
        checkEq(45, actual.batchPauseSec, "campaign batchPauseSec preserved");
        checkEq(30, actual.repeatIntervalMin, "campaign repeatIntervalMin preserved");
        checkEq(90, actual.autoDeleteSec, "campaign autoDeleteSec preserved");
        checkEq(ColgramColemailerEngine.FILTER_SKIP_BOTS | ColgramColemailerEngine.FILTER_SKIP_MUTED,
                actual.filterFlags, "campaign filterFlags preserved");
        checkEq(expectedAccount, actual.ownerAccount, "campaign ownerAccount preserved");
        checkEq(14, actual.sentCount, "campaign sentCount preserved");
        checkEq(1, actual.failedCount, "campaign failedCount preserved");
        checkEq(1, actual.getButtonsSnapshot().size(), "campaign buttons preserved");
        checkEq(2, actual.getEntitiesSnapshot().size(), "campaign rich entities preserved");
        checkEq(expectedChats.length, actual.getTargetChatsSnapshot().size(), "campaign targetChats size preserved");
        for (long id : expectedChats) {
            check(actual.getTargetChatsSnapshot().contains(id), "target chat preserved: " + id);
            check(actual.includeChatIds.contains(id), "includeChatId preserved: " + id);
        }
    }

    private static void testSingleCampaignPauseReloadAndResume() {
        ColgramColemailerEngine eng = ColgramColemailerEngine.newStandaloneForTest();
        long groupA = -1001001001L;
        long groupB = -1001001002L;
        ColgramColemailerEngine.BroadcastCampaign camp = buildRichCampaign("promo_alpha", 0, groupA, groupB);
        eng.addOrUpdateCampaign(camp);

        long t0 = 1_700_000_000L;
        eng.armMissingBaselines(0, t0);
        // Before pause: after interval, both targets are due
        List<ColgramColemailerEngine.BroadcastDueEvent> dueBefore = eng.collectDueBroadcasts(0, t0 + 130L);
        checkEq(2, dueBefore.size(), "active campaign must produce 2 due dispatches");
        check(eng.getNextDueCampaignDelayMs(0, (t0 + 130L) * 1000L) == 0L, "due delay is 0ms before pause");

        // Reserve an in-flight lease and verify pause clears it immediately
        eng.reserveBroadcastInFlight(camp, groupA, (t0 + 130L) * 1000L, 30_000L);
        check(eng.getInFlightRemainingMs("promo_alpha", groupA, (t0 + 130L) * 1000L) > 0L, "lease active before pause");

        // Pause campaign without deleting
        check(eng.setCampaignEnabled("promo_alpha", false), "setCampaignEnabled(false) returns true");
        checkEq(0, eng.collectDueBroadcasts(0, t0 + 500L).size(), "paused campaign must produce 0 due dispatches");
        checkEq(-1L, eng.getNextDueCampaignDelayMs(0, (t0 + 500L) * 1000L), "paused engine must return -1L idle delay");
        check(!eng.hasActiveCampaigns(), "hasActiveCampaigns must be false when all paused");
        checkEq(0L, eng.getInFlightRemainingMs("promo_alpha", groupA, (t0 + 130L) * 1000L),
                "pausing must clear in-flight leases for that campaign");

        // Serialize -> reload into brand new engine instance
        String snapshot = eng.serializeState();
        ColgramColemailerEngine reloaded = ColgramColemailerEngine.newStandaloneForTest();
        reloaded.loadFromSerializedState(snapshot);

        ColgramColemailerEngine.BroadcastCampaign loadedCamp = reloaded.getCampaign("promo_alpha");
        assertCampaignPreserved(loadedCamp, "promo_alpha", 0, groupA, groupB);
        check(!loadedCamp.enabled, "reloaded campaign must remain paused");
        checkEq(0, reloaded.collectDueBroadcasts(0, t0 + 999L).size(), "reloaded paused campaign has 0 due dispatches");
        checkEq(1, reloaded.getCampaignsForDialog(0, groupA).size(), "paused campaign still visible for dialog");
        checkEq(0, reloaded.getActiveCampaignsForDialog(0, groupA).size(), "paused campaign not listed as active");

        // Re-enable resumes cleanly!
        check(reloaded.setCampaignEnabled("promo_alpha", true), "setCampaignEnabled(true) succeeds");
        check(reloaded.hasActiveCampaigns(), "hasActiveCampaigns true after resume");
        checkEq(1, reloaded.getActiveCampaignsForDialog(0, groupA).size(), "campaign active again for dialog");
        List<ColgramColemailerEngine.BroadcastDueEvent> dueAfter = reloaded.collectDueBroadcasts(0, t0 + 999L);
        checkEq(2, dueAfter.size(), "resumed campaign must schedule due dispatches cleanly");
    }

    private static void testDialogScopedPauseResumeAndSingleChatExclude() {
        ColgramColemailerEngine eng = ColgramColemailerEngine.newStandaloneForTest();
        long groupA = -1002001L;
        long groupB = -1002002L;
        long groupC = -1002003L;

        ColgramColemailerEngine.BroadcastCampaign campAB = buildRichCampaign("camp_ab", 0, groupA, groupB);
        ColgramColemailerEngine.BroadcastCampaign campCOnly = buildRichCampaign("camp_c", 0, groupC);
        ColgramColemailerEngine.BroadcastCampaign campAcc1 = buildRichCampaign("camp_other_acc", 1, groupA);
        eng.addOrUpdateCampaign(campAB);
        eng.addOrUpdateCampaign(campCOnly);
        eng.addOrUpdateCampaign(campAcc1);

        long t0 = 1_700_010_000L;
        eng.armMissingBaselines(-1, t0);

        // Dialog A on account 0 matches only camp_ab (not camp_c, not account 1's camp_other_acc)
        checkEq(1, eng.getCampaignsForDialog(0, groupA).size(), "account 0 dialog A has 1 campaign");
        checkEq(1, eng.getActiveCampaignsForDialog(0, groupA).size(), "account 0 dialog A has 1 active campaign");

        // Pause campaigns targeting dialog A on account 0
        List<String> pausedNames = eng.pauseCampaignsForDialogNames(0, groupA);
        checkEq(Collections.singletonList("camp_ab"), pausedNames, "paused exact campaign for dialog A");
        check(!eng.getCampaign("camp_ab").enabled, "camp_ab is paused");
        check(eng.getCampaign("camp_c").enabled, "unrelated camp_c stays active");
        check(eng.getCampaign("camp_other_acc").enabled, "other account campaign stays active");

        // Dialog A has 0 active campaigns & 0 due dispatches on account 0, while camp_c still fires
        checkEq(0, eng.getActiveCampaignsForDialog(0, groupA).size(), "0 active for dialog A after pause");
        checkEq(1, eng.getCampaignsForDialog(0, groupA).size(), "paused campaign still saved for dialog A");
        List<ColgramColemailerEngine.BroadcastDueEvent> dueAcc0 = eng.collectDueBroadcasts(0, t0 + 300L);
        checkEq(1, dueAcc0.size(), "only camp_c should be due on account 0");
        checkEq("camp_c", dueAcc0.get(0).campaign.name, "camp_c is the only due campaign");

        // Resume campaigns for dialog A
        int resumed = eng.resumeCampaignsForDialog(0, groupA);
        checkEq(1, resumed, "resumeCampaignsForDialog re-enables camp_ab");
        check(eng.getCampaign("camp_ab").enabled, "camp_ab is enabled again");

        // Exclude ONLY groupA from multi-chat camp_ab: camp_ab stays active & saved for groupB!
        check(eng.excludeDialogFromCampaign("camp_ab", groupA), "excludeDialogFromCampaign returns true");
        checkEq(0, eng.getCampaignsForDialog(0, groupA).size(), "groupA no longer targeted by camp_ab");
        checkEq(1, eng.getActiveCampaignsForDialog(0, groupB).size(), "groupB still actively targeted by camp_ab");
        check(eng.getCampaign("camp_ab").excludeChatIds.contains(groupA), "groupA recorded in excludeChatIds");
        assertCampaignPreserved(eng.getCampaign("camp_ab"), "camp_ab", 0, groupB);
    }

    private static void testPauseAllActiveCampaignsPreservesEverythingAcrossReload() {
        ColgramColemailerEngine eng = ColgramColemailerEngine.newStandaloneForTest();
        long g1 = -1003001L;
        long g2 = -1003002L;

        ColgramColemailerEngine.BroadcastCampaign intervalCamp = buildRichCampaign("interval_one", 0, g1);
        ColgramColemailerEngine.BroadcastCampaign counterCamp = new ColgramColemailerEngine.BroadcastCampaign(
                "counter_two", "Счётчик сработал!", ColgramColemailerEngine.MODE_COUNTER, 0L, 2, "");
        counterCamp.ownerAccount = 0;
        counterCamp.targetChats.add(g2);
        counterCamp.includeChatIds.add(g2);
        counterCamp.enabled = true;

        eng.addOrUpdateCampaign(intervalCamp);
        eng.addOrUpdateCampaign(counterCamp);

        long t0 = 1_700_020_000L;
        eng.armMissingBaselines(0, t0);
        eng.onIncomingChatMessageAndCheckDue(0, g2, t0 + 1L);
        check(eng.onIncomingChatMessageAndCheckDue(0, g2, t0 + 2L), "counter reaches threshold before pause-all");
        checkEq(2, eng.collectDueBroadcasts(0, t0 + 300L).size(), "both campaigns due before pause-all");

        // 1-tap Pause All!
        int pausedCount = eng.pauseAllActiveCampaigns(0);
        checkEq(2, pausedCount, "pauseAllActiveCampaigns pauses both active campaigns");
        check(!eng.hasActiveCampaigns(0), "no active campaigns after pauseAll");
        checkEq(0, eng.collectDueBroadcasts(0, t0 + 500L).size(), "0 due dispatches after pauseAll");
        checkEq(-1L, eng.getNextDueCampaignDelayMs(0, (t0 + 500L) * 1000L), "scheduler idle (-1L) after pauseAll");
        check(!eng.onIncomingChatMessageAndCheckDue(0, g2, t0 + 505L),
                "incoming messages must not trigger paused counter campaign");

        // Reload from serialized state and confirm BOTH campaigns are 100% preserved and paused
        String raw = eng.serializeState();
        ColgramColemailerEngine reloaded = ColgramColemailerEngine.newStandaloneForTest();
        reloaded.loadFromSerializedState(raw);

        checkEq(2, reloaded.listSavedCampaigns(0).size(), "both campaigns remain saved after reload");
        assertCampaignPreserved(reloaded.getCampaign("interval_one"), "interval_one", 0, g1);
        check(!reloaded.getCampaign("interval_one").enabled, "interval_one remains paused after reload");
        ColgramColemailerEngine.BroadcastCampaign c2 = reloaded.getCampaign("counter_two");
        check(c2 != null && !c2.enabled, "counter_two remains saved and paused after reload");
        checkEq("Счётчик сработал!", c2.text, "counter_two text preserved");
        checkEq(ColgramColemailerEngine.MODE_COUNTER, c2.mode, "counter_two mode preserved");
        checkEq(2, c2.counterThreshold, "counter_two threshold preserved");

        // Undo / batch re-enable resumes both
        int reEnabled = reloaded.setCampaignsEnabledByName(Arrays.asList("interval_one", "counter_two"), true);
        checkEq(2, reEnabled, "setCampaignsEnabledByName re-enables both campaigns");
        check(reloaded.hasActiveCampaigns(0), "campaigns active again after undo");
        checkEq(2, reloaded.collectDueBroadcasts(0, t0 + 999L).size(), "both campaigns due again after resume");
    }

    public static void main(String[] args) {
        testSingleCampaignPauseReloadAndResume();
        testDialogScopedPauseResumeAndSingleChatExclude();
        testPauseAllActiveCampaignsPreservesEverythingAcrossReload();
        System.out.println("ColgramCg37MailerPauseTest: ALL PASS");
    }
}
