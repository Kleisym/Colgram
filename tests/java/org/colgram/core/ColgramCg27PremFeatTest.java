package org.colgram.core;

import android.content.SharedPreferences;

import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure-JVM unit tests for CG27 Track B:
 * 1. ColgramFolderMetaStore (tags, colors, rich custom-emoji titles, local order incl. All Chats id=0, reloadFromDisk)
 * 2. ColgramForwardPacingPolicy (delay schedule, >50 warning, FLOOD_WAIT parsing/backoff, BatchTracker)
 * 3. ColeMailer !Commands (default ON with broadcaster OFF, leading whitespace, verbatim multiline UTF-16 bodyOffset
 *    entity preservation, !интервал unit validation, all new !commands, 18-col CAMPEX, multi-folder syncFolderTargets)
 * 4. Silent Anti-Ping (DEFAULT_COLLAPSE_SPAM_PINGS=false, CG27 one-time migration + post-migration opt-in persistence,
 *    megagroup unknown participants_count=0 handling)
 * 5. Cross-track reloadFromDisk() on ShieldConfig, PremiumConfig, NotificationPrefs, FolderMetaStore, ColgramConfig
 * 6. ColgramConfig pre-init volatile setters & ColgramHookHandler notification metadata resolution
 */
public final class ColgramCg27PremFeatTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg27PremFeatTest FAILED [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        checks++;
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError("ColgramCg27PremFeatTest FAILED [" + checks + "]: "
                    + msg + " expected=" + expected + " actual=" + actual);
        }
    }

    private static SharedPreferences createInMemoryPrefs(final Map<String, Object> store) {
        final SharedPreferences.Editor editor = (SharedPreferences.Editor) Proxy.newProxyInstance(
                SharedPreferences.Editor.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.Editor.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("putBoolean".equals(name) || "putInt".equals(name)
                            || "putLong".equals(name) || "putFloat".equals(name)
                            || "putString".equals(name) || "putStringSet".equals(name)) {
                        store.put((String) args[0], args[1]);
                        return proxy;
                    }
                    if ("remove".equals(name)) {
                        store.remove(args[0]);
                        return proxy;
                    }
                    if ("clear".equals(name)) {
                        store.clear();
                        return proxy;
                    }
                    if ("commit".equals(name)) {
                        return Boolean.TRUE;
                    }
                    return null;
                });

        return (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getAll".equals(name)) return new HashMap<>(store);
                    if ("contains".equals(name)) return store.containsKey(args[0]);
                    if ("edit".equals(name)) return editor;
                    if ("getBoolean".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof Boolean ? v : args[1];
                    }
                    if ("getInt".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof Number ? ((Number) v).intValue() : args[1];
                    }
                    if ("getLong".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof Number ? ((Number) v).longValue() : args[1];
                    }
                    if ("getFloat".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof Number ? ((Number) v).floatValue() : args[1];
                    }
                    if ("getString".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof String ? v : args[1];
                    }
                    if ("getStringSet".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof Set ? v : args[1];
                    }
                    return null;
                });
    }

    private static void testFolderMetaStore() {
        ColgramFolderMetaStore.resetForTest();
        checkEq("colgram_folder_meta", ColgramFolderMetaStore.PREFS_NAME, "FolderMetaStore prefs name contract");

        Map<String, Object> backing = new HashMap<>();
        SharedPreferences sp = createInMemoryPrefs(backing);
        ColgramFolderMetaStore.initForTest(sp);

        // Folder tags per-account overlay
        check(!ColgramFolderMetaStore.isLocalFolderTagsEnabled(0), "tags default false");
        check(!ColgramFolderMetaStore.getEffectiveFolderTags(0, false, false), "effective tags false initially");
        ColgramFolderMetaStore.setLocalFolderTagsEnabled(0, true);
        check(ColgramFolderMetaStore.isLocalFolderTagsEnabled(0), "account 0 tags enabled");
        check(!ColgramFolderMetaStore.isLocalFolderTagsEnabled(1), "account 1 isolated");
        check(ColgramFolderMetaStore.getEffectiveFolderTags(0, false, false), "non-premium gets local tags even when server=false");

        // Folder tag colors
        checkEq(-1, ColgramFolderMetaStore.getFilterColor(0, 5), "unset filter color is -1");
        ColgramFolderMetaStore.setFilterColor(0, 5, 3);
        checkEq(3, ColgramFolderMetaStore.getFilterColor(0, 5), "filter color persisted");
        ColgramFolderMetaStore.setFilterColor(0, 5, -1);
        checkEq(-1, ColgramFolderMetaStore.getFilterColor(0, 5), "filter color cleared");
        ColgramFolderMetaStore.setFilterColor(0, 7, 4);

        // Rich title with custom emoji entities
        List<ColgramFolderMetaStore.CustomEmojiEntity> ents = Arrays.asList(
                new ColgramFolderMetaStore.CustomEmojiEntity(0, 2, 543210987654321L),
                new ColgramFolderMetaStore.CustomEmojiEntity(8, 2, 111222333444555L)
        );
        String json = ColgramFolderMetaStore.encodeCustomEmojiEntities(ents);
        check(!json.isEmpty(), "encoded custom emoji JSON non-empty");
        ColgramFolderMetaStore.setRichTitle(0, 7, "🔥 Работа ⭐", json, true);
        ColgramFolderMetaStore.RichTitle rt = ColgramFolderMetaStore.getRichTitle(0, 7);
        check(rt != null && "🔥 Работа ⭐".equals(rt.text) && rt.noAnimate, "rich title stored");
        List<ColgramFolderMetaStore.CustomEmojiEntity> dec = ColgramFolderMetaStore.decodeCustomEmojiEntities(rt.entitiesJson);
        checkEq(2, dec.size(), "decoded 2 custom emoji spans");
        checkEq(543210987654321L, dec.get(0).documentId, "first custom emoji docId preserved");
        checkEq(8, dec.get(1).offset, "second custom emoji offset preserved");

        // Local order allowing "All Chats" (id=0) at any position
        ColgramFolderMetaStore.setLocalOrder(0, Arrays.asList(7, 0, 5));
        List<Integer> merged = ColgramFolderMetaStore.applyLocalOrder(0, Arrays.asList(0, 5, 7, 9));
        checkEq(Arrays.asList(7, 0, 5, 9), merged, "All Chats (0) stays at index 1 and new folder 9 appended");

        // External write + reloadFromDisk(null)
        backing.put("color_a0_f7", 6);
        backing.put("order_a0", "5,7,0");
        ColgramFolderMetaStore.reloadFromDisk(null);
        checkEq(6, ColgramFolderMetaStore.getFilterColor(0, 7), "reloadFromDisk picks up external color");
        checkEq(Arrays.asList(5, 7, 0), ColgramFolderMetaStore.getLocalOrder(0), "reloadFromDisk picks up external order");
        ColgramFolderMetaStore.resetForTest();
    }

    private static void testForwardPacingPolicy() {
        check(!ColgramForwardPacingPolicy.shouldUsePacedForward(1), "1 chat unpaced");
        check(!ColgramForwardPacingPolicy.shouldUsePacedForward(3), "3 chats unpaced");
        check(ColgramForwardPacingPolicy.shouldUsePacedForward(4), "4 chats paced");

        checkEq(0L, ColgramForwardPacingPolicy.computeDelayMs(3), "<=3 -> 0ms");
        checkEq(220L, ColgramForwardPacingPolicy.computeDelayMs(4), "4 -> 220ms");
        checkEq(220L, ColgramForwardPacingPolicy.computeDelayMs(10), "10 -> 220ms");
        checkEq(350L, ColgramForwardPacingPolicy.computeDelayMs(11), "11 -> 350ms");
        checkEq(350L, ColgramForwardPacingPolicy.computeDelayMs(25), "25 -> 350ms");
        checkEq(500L, ColgramForwardPacingPolicy.computeDelayMs(26), ">25 -> 500ms");
        checkEq(0L, ColgramForwardPacingPolicy.computeDelayMsForIndex(0, 30), "index 0 sends immediately");
        checkEq(500L, ColgramForwardPacingPolicy.computeDelayMsForIndex(1, 30), "index 1 uses 500ms");

        check(!ColgramForwardPacingPolicy.shouldWarnLargeBatch(50), "50 chats no warning");
        check(ColgramForwardPacingPolicy.shouldWarnLargeBatch(51), ">50 chats triggers warning");

        checkEq(42, ColgramForwardPacingPolicy.parseFloodWaitSeconds("FLOOD_WAIT_42"), "parses FLOOD_WAIT_42");
        checkEq(0, ColgramForwardPacingPolicy.parseFloodWaitSeconds("CHAT_WRITE_FORBIDDEN"), "non-flood returns 0");
        check(ColgramForwardPacingPolicy.computeFloodBackoffMs(10, 1) >= 11000L, "flood backoff >= (s+1)*1000");

        ColgramForwardPacingPolicy.BatchTracker tr = new ColgramForwardPacingPolicy.BatchTracker(5);
        tr.recordSent();
        tr.recordSent();
        tr.recordSkipped();
        checkEq("Пересылка в папку: 3 / 5", tr.formatProgressText(), "progress text format");
        long backoff = tr.recordFloodWait(15);
        check(backoff >= 16000L, "tracker flood backoff computed");
        check(tr.nextDelayMs(3) > 220L, "adaptive extra delay increased after flood wait");
        tr.recordSent();
        tr.recordSent();
        checkEq("Переслано: 4, пропущено: 1", tr.formatSummaryText(), "summary text with skipped");

        ColgramForwardPacingPolicy.BatchTracker trCancel = new ColgramForwardPacingPolicy.BatchTracker(10);
        trCancel.recordSent();
        trCancel.cancel();
        check(trCancel.isCancelled(), "cancelled flag set");
        check(trCancel.formatSummaryText().contains("отменена"), "cancel summary mentions cancellation");
    }

    private static void testColemailerBangCommandsAndEntities() {
        ColgramConfig.resetForTest();
        check(ColgramConfig.isColemailerCommandsEnabled(), "CG27 KEY_COLEMAILER_COMMANDS defaults to true");
        check(!ColgramConfig.isBroadcasterEnabled(), "broadcasterEnabled stays false by default");

        // Leading whitespace & bang prefix guard
        check(ColgramColemailerEngine.startsWithBangCommand("!инструкция"), "plain !инструкция");
        check(ColgramColemailerEngine.startsWithBangCommand("   \n!статус"), "leading whitespace allowed");
        check(!ColgramColemailerEngine.startsWithBangCommand("!!wow"), "double bang ignored");
        check(!ColgramColemailerEngine.startsWithBangCommand("! hello"), "space after ! ignored");
        check(!ColgramColemailerEngine.startsWithBangCommand("Привет!"), "normal text ignored");

        // Multi-line + blank-line !текст verbatim preservation + exact UTF-16 bodyOffset
        String rawMsg = "  !текст   Заголовок\n\n🌟 Премиум текст";
        ColgramColemailerEngine.BangCommand tCmd = ColgramColemailerEngine.parseBangCommand(rawMsg);
        check(tCmd != null && tCmd.valid, "multiline !текст valid");
        checkEq("Заголовок\n\n🌟 Премиум текст", tCmd.rawArg, "verbatim blank paragraph preserved");
        check(tCmd.bodyOffset >= 0, "bodyOffset populated");
        checkEq(tCmd.rawArg, rawMsg.substring(tCmd.bodyOffset, tCmd.bodyOffset + tCmd.rawArg.length()),
                "bodyOffset slices exact verbatim UTF-16 range");

        int emojiUtf16Pos = rawMsg.indexOf("🌟");
        List<ColgramColemailerEngine.TextEntity> rawEnts = Arrays.asList(
                new ColgramColemailerEngine.TextEntity("bold", tCmd.bodyOffset, "Заголовок".length(), 0L, "", "", false, 0L),
                new ColgramColemailerEngine.TextEntity("custom_emoji", emojiUtf16Pos, 2, 999888777L, "", "", false, 0L)
        );
        List<ColgramColemailerEngine.TextEntity> shifted = ColgramColemailerEngine.sliceAndShiftEntities(
                rawEnts, tCmd.bodyOffset, tCmd.bodyOffset + tCmd.rawArg.length());
        checkEq(2, shifted.size(), "both bold and custom_emoji preserved across blank-line multiline !текст");
        checkEq(0, shifted.get(0).offset, "bold shifted to offset 0");
        checkEq(tCmd.rawArg.indexOf("🌟"), shifted.get(1).offset, "custom_emoji shifted to exact UTF-16 offset");
        checkEq(999888777L, shifted.get(1).documentId, "custom_emoji documentId intact");

        // !интервал unit validation (reject m/h instead of silently stripping to seconds)
        ColgramColemailerEngine.BangCommand badMin = ColgramColemailerEngine.parseBangCommand("!интервал 15м");
        check(badMin != null && !badMin.valid && badMin.error.contains("!автоповтор"),
                "!интервал 15м rejected with !автоповтор hint");
        ColgramColemailerEngine.BangCommand badHr = ColgramColemailerEngine.parseBangCommand("!интервал 2ч");
        check(badHr != null && !badHr.valid, "!интервал 2ч rejected");
        ColgramColemailerEngine.BangCommand goodSec = ColgramColemailerEngine.parseBangCommand("!интервал 3с-7с");
        check(goodSec != null && goodSec.valid && goodSec.intA == 3 && goodSec.intB == 7,
                "!интервал 3с-7с accepted");

        // All new CG27 !commands
        checkEq("broadcast", ColgramColemailerEngine.parseBangCommand("!рассылка вкл").action, "!рассылка");
        checkEq("chats", ColgramColemailerEngine.parseBangCommand("!чаты").action, "!чаты");
        checkEq("chats", ColgramColemailerEngine.parseBangCommand("!список").action, "!список");
        checkEq("add_chat", ColgramColemailerEngine.parseBangCommand("!добавить @test").action, "!добавить");
        checkEq("remove_chat", ColgramColemailerEngine.parseBangCommand("!удалить -100123").action, "!удалить");
        checkEq("media", ColgramColemailerEngine.parseBangCommand("!медиа убрать").action, "!медиа");

        ColgramColemailerEngine.BangCommand rep30 = ColgramColemailerEngine.parseBangCommand("!автоповтор 30м");
        check(rep30 != null && rep30.valid && "repeat".equals(rep30.action) && rep30.intA == 30, "!автоповтор 30м");
        ColgramColemailerEngine.BangCommand rep2h = ColgramColemailerEngine.parseBangCommand("!автоповтор 2ч");
        check(rep2h != null && rep2h.valid && rep2h.intA == 120, "!автоповтор 2ч -> 120m");
        ColgramColemailerEngine.BangCommand repOff = ColgramColemailerEngine.parseBangCommand("!автоповтор выкл");
        check(repOff != null && repOff.valid && repOff.intA == 0, "!автоповтор выкл -> 0");

        ColgramColemailerEngine.BangCommand ad5m = ColgramColemailerEngine.parseBangCommand("!автоудаление 5м");
        check(ad5m != null && ad5m.valid && "autodelete".equals(ad5m.action) && ad5m.intA == 300, "!автоудаление 5м -> 300s");
        ColgramColemailerEngine.BangCommand adOff = ColgramColemailerEngine.parseBangCommand("!автоудаление выкл");
        check(adOff != null && adOff.valid && adOff.intA == 0, "!автоудаление выкл -> 0");

        ColgramColemailerEngine.BangCommand btns = ColgramColemailerEngine.parseBangCommand("!кнопки Сайт | https://example.com");
        check(btns != null && btns.valid && "buttons".equals(btns.action), "!кнопки");
        ColgramColemailerEngine.BangCommand logCmd = ColgramColemailerEngine.parseBangCommand("!лог 15");
        check(logCmd != null && logCmd.valid && "log".equals(logCmd.action) && logCmd.intA == 15, "!лог 15");
        ColgramColemailerEngine.BangCommand logClr = ColgramColemailerEngine.parseBangCommand("!лог очистить");
        check(logClr != null && logClr.valid && "clear".equals(logClr.rawArg), "!лог очистить");

        // Folder query normalization (ё -> е, emoji stripped)
        checkEq("рабочие елки", ColgramColemailerEngine.normalizeFolderQuery("🔥 Рабочие Ёлки!"), "normalizeFolderQuery ё->е + strip emoji");

        // CAMPEX 18-col autoDeleteSec round-trip + multi-folder syncFolderTargets
        ColgramColemailerEngine engine = ColgramColemailerEngine.newStandaloneForTest();
        ColgramColemailerEngine.BroadcastCampaign camp = engine.getOrCreateDefaultCampaign(0);
        camp.text = "Hello";
        camp.folderNames.add("Работа");
        camp.folderNames.add("Клиенты");
        camp.folderName = "Работа";
        camp.autoDeleteSec = 180;
        engine.addOrUpdateCampaign(camp);

        String serialized = engine.serializeState();
        ColgramColemailerEngine restored = ColgramColemailerEngine.newStandaloneForTest();
        restored.loadFromSerializedState(serialized);
        ColgramColemailerEngine.BroadcastCampaign rCamp = restored.getCampaign(camp.name);
        check(rCamp != null, "campaign restored");
        checkEq(180, rCamp.autoDeleteSec, "18-col CAMPEX preserves autoDeleteSec");

        // Multi-folder syncFolderTargets updates when syncing SECOND folder name
        restored.syncFolderTargets(0, "Работа", new HashSet<>(Arrays.asList(-2001L, -2002L)));
        restored.syncFolderTargets(0, "Клиенты", new HashSet<>(Arrays.asList(-3001L)));
        Set<Long> targets = restored.getCampaign(camp.name).getTargetChatsSnapshot();
        check(targets.contains(-2001L) && targets.contains(-3001L), "syncFolderTargets merges multi-folder names");
    }

    private static void testSilentAntiPingAndMigration() {
        ColgramShieldConfig.resetForTest();
        check(!ColgramShieldConfig.DEFAULT_COLLAPSE_SPAM_PINGS, "DEFAULT_COLLAPSE_SPAM_PINGS must be false");
        check(!ColgramShieldConfig.isCollapseSpamPingsEnabled(), "collapseSpamPingsEnabled defaults to false");
        check(ColgramShieldConfig.isAntiPingStrangersBigGroupsEnabled(), "antiPingStrangersBigGroups defaults to true");
        check(ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled(), "autoClearServerMentions defaults to true");

        // Simulate upgrading user whose legacy prefs had collapse_spam_pings_enabled=true
        Map<String, Object> legacyStore = new HashMap<>();
        legacyStore.put("collapse_spam_pings_enabled", Boolean.TRUE);
        SharedPreferences sp = createInMemoryPrefs(legacyStore);
        ColgramShieldConfig.initForTest(sp);
        check(!ColgramShieldConfig.isCollapseSpamPingsEnabled(), "CG27 migration resets legacy collapse_spam_pings to false");
        check(Boolean.TRUE.equals(legacyStore.get("shield_cg27_silent_antiping_v1")), "CG27 migration flag persisted");

        // Subsequent manual opt-in persists across reloadFromDisk
        ColgramShieldConfig.setCollapseSpamPingsEnabled(true);
        ColgramShieldConfig.reloadFromDisk(null);
        check(ColgramShieldConfig.isCollapseSpamPingsEnabled(), "manual opt-in after CG27 migration persists");

        // Unknown participants_count == 0 megagroup handling
        checkEq(50, ColgramShieldConfig.resolveEffectiveGroupParticipants(0, true), "megagroup count=0 -> 50");
        checkEq(0, ColgramShieldConfig.resolveEffectiveGroupParticipants(0, false), "non-megagroup count=0 -> 0");
        checkEq(120, ColgramShieldConfig.resolveEffectiveGroupParticipants(120, true), "known count preserved");

        ColgramSpamGuard.resetInteractionsForTest();
        long now = System.currentTimeMillis();
        int effMegagroup = ColgramShieldConfig.resolveEffectiveGroupParticipants(0, true);
        check(ColgramSpamGuard.isUnsolicitedStrangerBigGroupPing(77777L, effMegagroup, false, false, false, true, now),
                "stranger in megagroup with unknown count=0 is caught by Silent Anti-Ping");
        check(!ColgramSpamGuard.isUnsolicitedStrangerBigGroupPing(77777L, effMegagroup, true, false, false, true, now),
                "contact remains exempt");
        check(!ColgramSpamGuard.isUnsolicitedStrangerBigGroupPing(77777L, effMegagroup, false, true, false, true, now),
                "whitelisted user remains exempt");
        check(!ColgramSpamGuard.isUnsolicitedStrangerBigGroupPing(77777L, effMegagroup, false, false, true, true, now),
                "genuine reply to self remains exempt");

        // Regular https:// TextUrl hyperlinks MUST NOT count as mass mentions!
        List<ColgramSpamGuard.MentionTarget> threeLinks = Arrays.asList(
                new ColgramSpamGuard.MentionTarget(0L, "https://github.com/a", 0, 5),
                new ColgramSpamGuard.MentionTarget(0L, "https://youtube.com/b", 6, 5),
                new ColgramSpamGuard.MentionTarget(0L, "https://example.com/c", 12, 5));
        check(!ColgramSpamGuard.hasHiddenOrMassMentionEntity("link1 link2 link3", threeLinks),
                "3 regular https:// TextUrl hyperlinks must NOT trigger hasHiddenOrMassMentionEntity");

        // Stray \u200b zero-width char on a non-ping group message must NOT trigger invisible_ghost_ping
        ColgramSpamGuard.SpamReport nonPingZwsp = ColgramSpamGuard.diagnose(
                "Привет\u200b ребята, как дела?", "", null, false, false, false, false, false, Collections.emptyList());
        check(!nonPingZwsp.isSpam && !nonPingZwsp.isHardSpam,
                "stray \\u200b in non-ping message must NOT trigger hard spam");
        ColgramSpamGuard.SpamReport pingZwsp = ColgramSpamGuard.diagnose(
                "Привет\u200b @user", "", ColgramSpamGuard.PING_USERNAME, true, false, false, false, false, Collections.emptyList());
        check(pingZwsp.isHardSpam && "invisible_ghost_ping".equals(pingZwsp.primaryTrigger),
                "\\u200b in actual ping still triggers invisible_ghost_ping");

        // shouldCollapseAsSpamPing strict gate: NEVER collapses non-ping or clean stranger mentions
        ColgramSpamGuard.SpamReport hardAd = new ColgramSpamGuard.SpamReport(
                90, true, true, false, true, false, "ad_disclosure", Collections.emptyList(), Collections.emptySet(), "");
        ColgramSpamGuard.SpamReport cleanReport = new ColgramSpamGuard.SpamReport(
                0, false, false, false, false, false, "low_score", Collections.emptyList(), Collections.emptySet(), "");
        ColgramSpamGuard.SpamReport mildReport = new ColgramSpamGuard.SpamReport(
                55, true, true, false, false, false, "topic_gaming_topup", Collections.emptyList(), Collections.emptySet(), "");
        ColgramSpamGuard.SpamReport strongSpam = new ColgramSpamGuard.SpamReport(
                75, true, true, false, false, false, "seller_price_catalogue", Collections.emptyList(), Collections.emptySet(), "");
        ColgramSpamGuard.SpamReport leadReport = new ColgramSpamGuard.SpamReport(
                0, false, false, false, false, true, "genuine_buyer_question", Collections.emptyList(), Collections.emptySet(), "");
        check(!ColgramSpamGuard.shouldCollapseAsSpamPing(false, null, false, hardAd),
                "non-ping message must NEVER be collapsed by Anti-Ping");
        check(!ColgramSpamGuard.shouldCollapseAsSpamPing(false, null, true, pingZwsp),
                "non-ping message must NEVER be collapsed even with hard flags");
        check(!ColgramSpamGuard.shouldCollapseAsSpamPing(true, ColgramSpamGuard.PING_USERNAME, false, cleanReport),
                "clean stranger @mention (score=0) must NOT be collapsed");
        check(!ColgramSpamGuard.shouldCollapseAsSpamPing(true, ColgramSpamGuard.PING_USERNAME, false, mildReport),
                "mild non-ad score=55 mention must NOT be collapsed");
        check(!ColgramSpamGuard.shouldCollapseAsSpamPing(true, ColgramSpamGuard.PING_USERNAME, false, leadReport),
                "genuine buyer lead must NOT be collapsed");
        check(ColgramSpamGuard.shouldCollapseAsSpamPing(true, ColgramSpamGuard.PING_STEALTH, false, cleanReport),
                "real stealth ping MUST be collapsible");
        check(ColgramSpamGuard.shouldCollapseAsSpamPing(true, ColgramSpamGuard.PING_USERNAME, true, cleanReport),
                "real mass/hidden mention ping MUST be collapsible");
        check(ColgramSpamGuard.shouldCollapseAsSpamPing(true, ColgramSpamGuard.PING_USERNAME, false, hardAd),
                "explicit ad ping MUST be collapsible");
        check(ColgramSpamGuard.shouldCollapseAsSpamPing(true, ColgramSpamGuard.PING_USERNAME, false, strongSpam),
                "high-confidence spam ping (score>=65) MUST be collapsible");
        check(Boolean.TRUE.equals(legacyStore.get("shield_cg27_purge_false_collapsed_v1")),
                "CG27 false-collapsed purge migration flag persisted");
        ColgramShieldConfig.resetForTest();
    }

    private static void testReloadFromDiskAndPreInitSetters() {
        // 1. ColgramPremiumConfig.reloadFromDisk
        ColgramPremiumConfig.resetForTests();
        Map<String, Object> premStore = new HashMap<>();
        SharedPreferences premSp = createInMemoryPrefs(premStore);
        ColgramPremiumConfig.initForTest(premSp);
        check(ColgramPremiumConfig.isSavedTagsEnabled(), "savedTags default true");
        premStore.put("saved_tags", Boolean.FALSE);
        premStore.put("default_start_folder_id", 42);
        ColgramPremiumConfig.reloadFromDisk(null);
        check(!ColgramPremiumConfig.isSavedTagsEnabled(), "PremiumConfig.reloadFromDisk updates savedTags");
        checkEq(42, ColgramPremiumConfig.getDefaultStartFolderId(), "PremiumConfig.reloadFromDisk updates folderId");
        ColgramPremiumConfig.resetForTests();

        // 2. ColgramNotificationPrefs.reloadFromDisk
        ColgramNotificationPrefs.resetForTest();
        Map<String, Object> notifStore = new HashMap<>();
        SharedPreferences notifSp = createInMemoryPrefs(notifStore);
        ColgramNotificationPrefs.initForTest(notifSp);
        check(!ColgramNotificationPrefs.isMasterEnabled(), "notif master default false");
        notifStore.put("master_enabled", Boolean.TRUE);
        notifStore.put("cooldown_seconds", 60);
        ColgramNotificationPrefs.reloadFromDisk(null);
        check(ColgramNotificationPrefs.isMasterEnabled(), "NotificationPrefs.reloadFromDisk updates master");
        checkEq(60, ColgramNotificationPrefs.getCooldownSeconds(), "NotificationPrefs.reloadFromDisk updates cooldown");
        ColgramNotificationPrefs.resetForTest();

        // 3. ColgramConfig pre-init setters (prefs == null)
        ColgramConfig.resetForTest();
        ColgramConfig.setEditHistoryEnabled(false);
        check(!ColgramConfig.isEditHistoryEnabled(), "pre-init setEditHistoryEnabled updates cache");
        ColgramConfig.setSpamGuardEnabled(false);
        check(!ColgramConfig.isSpamGuardEnabled(), "pre-init setSpamGuardEnabled updates cache");
        ColgramConfig.setBroadcasterEnabled(true);
        check(ColgramConfig.isBroadcasterEnabled(), "pre-init setBroadcasterEnabled updates cache");
        ColgramConfig.setQuickBarEnabled(false);
        check(!ColgramConfig.isQuickBarEnabled(), "pre-init setQuickBarEnabled updates cache");
        ColgramConfig.setAutoCompressStorageEnabled(false);
        check(!ColgramConfig.isAutoCompressStorageEnabled(), "pre-init setAutoCompressStorageEnabled updates cache");
        ColgramConfig.setLiveWallpaperStyle(3);
        checkEq(3, ColgramConfig.getLiveWallpaperStyle(), "pre-init setLiveWallpaperStyle updates cache");
        ColgramConfig.resetForTest();

        // 4. ColgramHookHandler dialog notification meta (no -1000000000000L channel bug)
        ColgramHookHandler.recordLiveOutgoingMessage(-123456789L, 55, true);
        check(ColgramHookHandler.isRecordedOutgoingMessage(-123456789L, 55), "recorded outgoing msg tracked");
        ColgramHookHandler.DialogNotificationMeta defaultMeta =
                ColgramHookHandler.resolveDialogNotificationMeta(-123456789L, 55, null, null, "Test Group");
        check(defaultMeta.isSelfAction, "outgoing msg flagged as isSelfAction");
        checkEq("Test Group", defaultMeta.chatTitle, "explicit chatTitle preserved");
        try {
            ColgramHookHandler.setDialogMetaResolverForTest((did, mid, m, s, t) ->
                    new ColgramHookHandler.DialogNotificationMeta(true, true, false, "News Channel"));
            ColgramHookHandler.DialogNotificationMeta chMeta =
                    ColgramHookHandler.resolveDialogNotificationMeta(-2001234567L, 10, null, null, null);
            check(chMeta.isChannel && chMeta.isMuted && !chMeta.isSelfAction, "resolved broadcast channel + muted");
            checkEq("News Channel", chMeta.chatTitle, "resolved channel title");
        } finally {
            ColgramHookHandler.setDialogMetaResolverForTest(null);
        }
    }

    public static void main(String[] args) {
        testFolderMetaStore();
        testForwardPacingPolicy();
        testColemailerBangCommandsAndEntities();
        testSilentAntiPingAndMigration();
        testReloadFromDiskAndPreInitSetters();
        System.out.println("ColgramCg27PremFeatTest PASSED (" + checks + " checks)");
    }
}
