package org.colgram.core;

import android.content.SharedPreferences;

import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-JVM verification suite for CG30 Real-Device Presence ("недавно" -> exact observed time)
 * and Anti-Ping Phantom Mention fixes:
 *  1. ColgramObservedPresenceStore:
 *     - recordObservedActivityIfNewer monotonic-max return boolean
 *     - formatRelativeMinutesOrDate (<90s just now, 2..59 min exact relative RU/EN, >=60 min clock fallback)
 *     - Honest fallback (null for unobserved user -> keeps "был(а) недавно", never fabricates)
 *     - CG30 30s async debounce preserved + flushNow(null) honors pendingPersistContext
 *  2. ColgramSpamGuard:
 *     - Phantom server-flagged group mentions (REPLY_NONE / REPLY_TO_OTHER + serverMentioned=true
 *       with NO visible @selfUsername or self-name MentionName) -> PING_PHANTOM
 *     - Stealth MentionName / tg://user?id= over zero-width (\u200B, \u200C, \u200D, \u00AD, \u034F,
 *       \u2800), NBSP (\u00A0), 0-length, punctuation, emoji-only, or unrelated words -> PING_STEALTH
 *     - Expanded @channel / @канал / @чат mass-mention tags -> hasHiddenOrMassMentionEntity == true
 *     - Genuine REPLY_TO_SELF, uncached same-chat reply, visible @selfUsername (incl. secondary/mixed-case),
 *       and valid self-name MentionName -> NEVER classified as phantom/stealth
 *     - Non-destructive mode: shouldCollapseAsSpamPing returns false for clean PING_PHANTOM so
 *       message stays visible while ping/notification/mention badge is stripped.
 */
public final class ColgramCg30PresenceAntiPingTest {

    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("ColgramCg30PresenceAntiPingTest FAILED: " + msg);
        }
        passed++;
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError("ColgramCg30PresenceAntiPingTest FAILED: " + msg
                    + " expected=" + expected + " actual=" + actual);
        }
        passed++;
    }

    private static SharedPreferences createTrackingPrefs(final Map<String, Object> store,
                                                         final AtomicInteger applyCount) {
        final SharedPreferences.Editor editor = (SharedPreferences.Editor) Proxy.newProxyInstance(
                SharedPreferences.Editor.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.Editor.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("putString".equals(name)) {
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
                    if ("apply".equals(name)) {
                        applyCount.incrementAndGet();
                        return null;
                    }
                    if ("commit".equals(name)) {
                        applyCount.incrementAndGet();
                        return Boolean.TRUE;
                    }
                    return null;
                });
        return (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("edit".equals(name)) return editor;
                    if ("getString".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof String ? v : args[1];
                    }
                    if ("getAll".equals(name)) return new HashMap<>(store);
                    return null;
                });
    }

    private static void testObservedPresenceRelativeAndPersistence() {
        checkEq(30_000L, ColgramObservedPresenceStore.PERSIST_DEBOUNCE_MS, "30s debounce preserved");
        checkEq(3600, ColgramObservedPresenceStore.RELATIVE_MINUTES_WINDOW_SEC, "1h relative window");

        final Map<String, Object> spMap = new HashMap<>();
        final AtomicInteger applyCount = new AtomicInteger(0);
        SharedPreferences sp = createTrackingPrefs(spMap, applyCount);

        ColgramObservedPresenceStore.resetForTest();
        ColgramObservedPresenceStore.setPrefsForTest(sp);

        // Monotonic return boolean
        check(ColgramObservedPresenceStore.recordObservedActivityIfNewer(null, 5001L, 10_000, 10_010),
                "first observation must report changed=true");
        check(!ColgramObservedPresenceStore.recordObservedActivityIfNewer(null, 5001L, 9_999, 10_010),
                "older observation must report changed=false");
        check(!ColgramObservedPresenceStore.recordObservedActivityIfNewer(null, 5001L, 10_000, 10_010),
                "equal observation must report changed=false");
        check(ColgramObservedPresenceStore.recordObservedActivityIfNewer(null, 5001L, 10_050, 10_060),
                "newer observation must report changed=true");
        checkEq(10_050, ColgramObservedPresenceStore.getObservedLastSeenSec(null, 5001L),
                "RAM cache updated to 10_050");
        checkEq(0, applyCount.get(), "async 30s debounce must NOT write synchronously on caller thread");

        // Flush before app pause/close saves immediately
        ColgramObservedPresenceStore.flushNow(null);
        checkEq(1, applyCount.get(), "flushNow persists pending snapshot");

        // Reload after restart restores exact timestamp
        ColgramObservedPresenceStore.resetForTest();
        ColgramObservedPresenceStore.setPrefsForTest(sp);
        checkEq(10_050, ColgramObservedPresenceStore.getObservedLastSeenSec(null, 5001L),
                "persisted timestamp survives restart");
        checkEq(0, ColgramObservedPresenceStore.getObservedLastSeenSec(null, 999999L),
                "unobserved user returns 0 (never fabricated)");

        // Formatting: unobserved -> null
        checkEq(null, ColgramObservedPresenceStore.formatRelativeMinutesOrDate(0, 20_000, "был(а) сегодня в 12:00", true),
                "unobserved returns null");

        // <90s -> just now
        String baseJustNowRu = ColgramObservedPresenceStore.formatRelativeMinutesOrDate(19_950, 20_000, "был(а) сегодня в 12:00", true);
        checkEq(null, baseJustNowRu, "<90s returns null so formatObservedSuffix emits just now");
        checkEq("замечен(а) только что",
                ColgramObservedPresenceStore.formatObservedSuffix(19_950, 20_000, baseJustNowRu, true),
                "RU just now");
        checkEq("seen just now (observed)",
                ColgramObservedPresenceStore.formatObservedSuffix(19_950, 20_000, null, false),
                "EN just now");

        // 90s..3599s -> exact relative minutes
        String base3MinRu = ColgramObservedPresenceStore.formatRelativeMinutesOrDate(19_800, 20_000, null, true);
        checkEq("был(а) 3 мин назад", base3MinRu, "RU 3 min ago");
        checkEq("был(а) 3 мин назад (замечен)",
                ColgramObservedPresenceStore.formatObservedSuffix(19_800, 20_000, base3MinRu, true),
                "RU 3 min ago observed suffix");

        String base17MinEn = ColgramObservedPresenceStore.formatRelativeMinutesOrDate(18_980, 20_000, null, false);
        checkEq("last seen 17 min ago", base17MinEn, "EN 17 min ago");
        checkEq("last seen 17 min ago (observed)",
                ColgramObservedPresenceStore.formatObservedSuffix(18_980, 20_000, base17MinEn, false),
                "EN 17 min ago observed suffix");

        // >= 3600s -> clock date passthrough
        String baseTodayRu = ColgramObservedPresenceStore.formatRelativeMinutesOrDate(
                15_000, 20_000, "был(а) сегодня в 21:40", true);
        checkEq("был(а) сегодня в 21:40", baseTodayRu, ">=60 min keeps clock time");
        checkEq("был(а) сегодня в 21:40 (замечен)",
                ColgramObservedPresenceStore.formatObservedSuffix(15_000, 20_000, baseTodayRu, true),
                ">=60 min observed suffix");

        ColgramObservedPresenceStore.resetForTest();
    }

    private static void testAntiPingPhantomAndStealthVectors() {
        final long selfId = 420042L;
        final List<String> ownUsernames = Arrays.asList("MiniDrop", "DropAlt");
        final List<String> ownLabels = Arrays.asList("MiniDrop", "DropAlt", "Алексей", "Петров");

        // 1. Server-flagged phantom mention with NO reply and NO visible mention -> PING_PHANTOM
        String phantomKind1 = ColgramSpamGuard.classifyGroupMention(
                "Ребята, гляньте новость", Collections.emptyList(), true,
                ColgramSpamGuard.REPLY_NONE, selfId, ownUsernames, ownLabels);
        checkEq(ColgramSpamGuard.PING_PHANTOM, phantomKind1,
                "serverMentioned=true with REPLY_NONE and no visible mention -> PING_PHANTOM");
        check(ColgramSpamGuard.isPhantomOrStealthPing(phantomKind1), "PING_PHANTOM flagged by isPhantomOrStealthPing");

        // 2. Server-flagged mention replying to SOMEONE ELSE (or forum topic root) -> PING_PHANTOM
        String phantomKind2 = ColgramSpamGuard.classifyGroupMention(
                "@otheruser согласен с тобой",
                Collections.singletonList(new ColgramSpamGuard.MentionTarget(0L, "", 0, 10)),
                true, ColgramSpamGuard.REPLY_TO_OTHER, selfId, ownUsernames, ownLabels);
        checkEq(ColgramSpamGuard.PING_PHANTOM, phantomKind2,
                "reply to other user with @otheruser and serverMentioned=true -> PING_PHANTOM");

        // 3. Non-destructive invariant: clean PING_PHANTOM must NOT be collapsed/hidden
        ColgramSpamGuard.SpamReport cleanReport = ColgramSpamGuard.diagnose(
                "Ребята, гляньте новость", "", ColgramSpamGuard.PING_PHANTOM, true,
                false, false, false, false, ownLabels);
        check(!cleanReport.isSpam, "clean phantom mention should not score as spam");
        check(!ColgramSpamGuard.shouldCollapseAsSpamPing(true, ColgramSpamGuard.PING_PHANTOM, false, cleanReport),
                "clean PING_PHANTOM must NEVER collapse message text (mute ping, keep message visible)");
        check(!ColgramSpamGuard.isTinyCleanFastSkip("ок", "", ColgramSpamGuard.PING_PHANTOM, false, false, false, false),
                "PING_PHANTOM must never tiny fast-skip");

        // 4. Stealth zero-width / NBSP / ZWJ / soft-hyphen / emoji / 0-length / unrelated word MentionName -> PING_STEALTH
        String[] stealthSlices = {
                "\u200b", "\u200c", "\u200d", "\u00ad", "\u034f", "\u00a0\u00a0", "🔥", "🔥🔥", ".", "жми"
        };
        for (String s : stealthSlices) {
            List<ColgramSpamGuard.MentionTarget> ents = Collections.singletonList(
                    new ColgramSpamGuard.MentionTarget(selfId, "", 7, s.length()));
            String k = ColgramSpamGuard.classifyGroupMention(
                    "Привет " + s + " всем", ents, true,
                    ColgramSpamGuard.REPLY_TO_SELF, selfId, ownUsernames, ownLabels);
            checkEq(ColgramSpamGuard.PING_STEALTH, k,
                    "stealth MentionName slice [" + s + "] must classify as PING_STEALTH even on reply");
        }

        // Zero-length entity targeting selfId -> PING_STEALTH
        List<ColgramSpamGuard.MentionTarget> zeroLenEnt = Collections.singletonList(
                new ColgramSpamGuard.MentionTarget(selfId, "", 0, 0));
        checkEq(ColgramSpamGuard.PING_STEALTH,
                ColgramSpamGuard.classifyGroupMention("Привет всем", zeroLenEnt, true,
                        ColgramSpamGuard.REPLY_NONE, selfId, ownUsernames, ownLabels),
                "0-length MentionName(selfId) must be PING_STEALTH");
        check(ColgramSpamGuard.hasHiddenOrMassMentionEntity("Привет всем", zeroLenEnt),
                "0-length MentionName must trigger hasHiddenOrMassMentionEntity");

        // tg://user?id= stealth URL over emoji -> PING_STEALTH
        List<ColgramSpamGuard.MentionTarget> tgUrlEmoji = Collections.singletonList(
                new ColgramSpamGuard.MentionTarget(0L, "tg://user?id=" + selfId, 0, 2));
        checkEq(ColgramSpamGuard.PING_STEALTH,
                ColgramSpamGuard.classifyGroupMention("👀 посмотри", tgUrlEmoji, true,
                        ColgramSpamGuard.REPLY_NONE, selfId, ownUsernames, ownLabels),
                "tg://user?id=selfId over emoji must be PING_STEALTH");

        // 5. Mass-mention keywords @channel / @канал / @чат / @all / @everyone / @here / @admin
        for (String tag : new String[]{"@all", "@everyone", "@here", "@channel", "@admin", "@все", "@всем", "@канал", "@чат"}) {
            check(ColgramSpamGuard.hasHiddenOrMassMentionEntity("Внимание " + tag + " заходите", Collections.emptyList()),
                    tag + " must trigger hasHiddenOrMassMentionEntity");
        }

        // 6. Legitimate pings MUST NOT be flagged as phantom or stealth
        String realReply = ColgramSpamGuard.classifyGroupMention(
                "Да, согласен", Collections.emptyList(), true,
                ColgramSpamGuard.REPLY_TO_SELF, selfId, ownUsernames, ownLabels);
        checkEq(ColgramSpamGuard.PING_REPLY, realReply, "genuine REPLY_TO_SELF -> PING_REPLY");
        check(!ColgramSpamGuard.isPhantomOrStealthPing(realReply), "PING_REPLY is not phantom/stealth");

        String uncachedReply = ColgramSpamGuard.classifyGroupMention(
                "Отвечаю на старое", Collections.emptyList(), true,
                ColgramSpamGuard.REPLY_UNCACHED_SAME_CHAT, selfId, ownUsernames, ownLabels);
        checkEq(ColgramSpamGuard.PING_UNCACHED_REPLY, uncachedReply,
                "uncached same-chat reply -> PING_UNCACHED_REPLY (must not exempt stranger big-group ping)");
        check(!ColgramSpamGuard.isPhantomOrStealthPing(uncachedReply),
                "PING_UNCACHED_REPLY is not phantom/stealth");
        check(ColgramSpamGuard.isUnsolicitedStrangerBigGroupPing(
                777123L, 200, false, false,
                ColgramSpamGuard.PING_REPLY.equals(uncachedReply), true, System.currentTimeMillis()),
                "PING_UNCACHED_REPLY must NOT exempt stranger big-group anti-ping");

        String realUname1 = ColgramSpamGuard.classifyGroupMention(
                "Привет, @minidrop, глянь", Collections.emptyList(), true,
                ColgramSpamGuard.REPLY_NONE, selfId, ownUsernames, ownLabels);
        checkEq(ColgramSpamGuard.PING_USERNAME, realUname1, "visible primary @username -> PING_USERNAME");

        String realUname2 = ColgramSpamGuard.classifyGroupMention(
                "Привет @DROPALT!", Collections.emptyList(), true,
                ColgramSpamGuard.REPLY_NONE, selfId, ownUsernames, ownLabels);
        checkEq(ColgramSpamGuard.PING_USERNAME, realUname2, "visible secondary @username -> PING_USERNAME");

        // Substring of another username must NOT match own username -> PING_PHANTOM!
        String fakeUnameSubstr = ColgramSpamGuard.classifyGroupMention(
                "Привет @minidrop_fake!", Collections.emptyList(), true,
                ColgramSpamGuard.REPLY_NONE, selfId, ownUsernames, ownLabels);
        checkEq(ColgramSpamGuard.PING_PHANTOM, fakeUnameSubstr,
                "@minidrop_fake is NOT @minidrop -> PING_PHANTOM");

        // Valid self-name MentionName -> PING_NAME
        List<ColgramSpamGuard.MentionTarget> realNameEnt = Collections.singletonList(
                new ColgramSpamGuard.MentionTarget(selfId, "", 7, 7));
        String realNameKind = ColgramSpamGuard.classifyGroupMention(
                "Привет Алексей, как дела?", realNameEnt, true,
                ColgramSpamGuard.REPLY_NONE, selfId, ownUsernames, ownLabels);
        checkEq(ColgramSpamGuard.PING_NAME, realNameKind, "visible self-name MentionName -> PING_NAME");
        check(!ColgramSpamGuard.isPhantomOrStealthPing(realNameKind), "PING_NAME is not phantom/stealth");

        // Non-mentioned normal group chatter -> null
        checkEq(null,
                ColgramSpamGuard.classifyGroupMention("Обычное сообщение", Collections.emptyList(), false,
                        ColgramSpamGuard.REPLY_NONE, selfId, ownUsernames, ownLabels),
                "ordinary non-mentioned message -> null");
    }

    private static void testRealWorldScreenshotJobScamSample() {
        final long selfId = 420042L;
        final List<String> ownUsernames = Collections.singletonList("MiniDrop");
        final List<String> ownLabels = Arrays.asList("MiniDrop", "Алексей");
        final String realScam = "Dоброго времени!\n\n"
                + "У нас идёт набор людей для заработка на удалённой основе\n\n"
                + "- Dоход σт 37 ООО руб в нᴇᴅᴇлю\n"
                + "- 0пыт не нужен\n"
                + "- 0т 18 лет\n\n"
                + "Писать сюда: https://t.me/m/E86psW7MYzQ8";

        // 1. Homoglyph, Greek sigma, small-caps, leading-0, and Cyrillic-O-in-number normalization
        ColgramSpamGuard.NormalizedResult norm = ColgramSpamGuard.normalizeText(realScam);
        check(norm.normalized.contains("доброго времени"), "Dоброго -> доброго, got: " + norm.normalized);
        check(norm.normalized.contains("доход от 37 000 руб в неделю"),
                "Dоход σт 37 ООО руб в нᴇᴅᴇлю -> доход от 37 000 руб в неделю, got: " + norm.normalized);
        check(norm.normalized.contains("опыт не нужен"), "0пыт -> опыт, got: " + norm.normalized);
        check(norm.normalized.contains("от 18 лет"), "0т -> от, got: " + norm.normalized);
        check(norm.normalized.contains("https://t.me/m/e86psw7myzq8"), "t.me/m/ URL preserved");
        check(norm.flags.contains("mixed_script"), "mixed_script flag must fire");
        check(norm.flags.contains("fancy_font"), "fancy_font flag must fire for small-caps нᴇᴅᴇлю");

        // 2. Non-ping diagnosis STILL catches it decisively as high-score spam + autoRead
        ColgramSpamGuard.SpamReport repNoPing = ColgramSpamGuard.diagnose(realScam);
        check(repNoPing.isSpam && repNoPing.shouldAutoRead && repNoPing.score >= 100,
                "real screenshot scam must score >=100 spam even without ping, got score="
                        + repNoPing.score + " factors=" + repNoPing.factors);
        check(repNoPing.factors.contains("tg_business_dm_link(+25)"),
                "tg_business_dm_link(+25) must fire for t.me/m/<slug>");

        // 3. Phantom mention (msg.mentioned=true, no reply, no @username) -> PING_PHANTOM + spam
        String phantomKind = ColgramSpamGuard.classifyGroupMention(
                realScam, Collections.emptyList(), true,
                ColgramSpamGuard.REPLY_NONE, selfId, ownUsernames, ownLabels);
        checkEq(ColgramSpamGuard.PING_PHANTOM, phantomKind,
                "screenshot scam with serverMentioned=true and no visible mention -> PING_PHANTOM");
        check(ColgramSpamGuard.isPhantomOrStealthPing(phantomKind), "PING_PHANTOM detected");

        // 4. Hidden MentionName(selfId) over "!" at offset 15 -> PING_STEALTH + hard spam
        List<ColgramSpamGuard.MentionTarget> hiddenEnt = Collections.singletonList(
                new ColgramSpamGuard.MentionTarget(selfId, "", 15, 1));
        String stealthKind = ColgramSpamGuard.classifyGroupMention(
                realScam, hiddenEnt, true,
                ColgramSpamGuard.REPLY_NONE, selfId, ownUsernames, ownLabels);
        checkEq(ColgramSpamGuard.PING_STEALTH, stealthKind,
                "screenshot scam with hidden 1-char MentionName(selfId) -> PING_STEALTH");
        ColgramSpamGuard.SpamReport repStealth = ColgramSpamGuard.diagnose(
                realScam, "", stealthKind, true, false, false, true, false, ownLabels);
        check(repStealth.isHardSpam && repStealth.isSpam && repStealth.shouldAutoRead,
                "stealth-tagged screenshot scam must trigger hard spam");

        // 5. Sanity: ordinary numeric units ("300р", "30м", "60с") must NOT false-trigger mixed_script
        ColgramSpamGuard.NormalizedResult cleanUnits = ColgramSpamGuard.normalizeText("Заеду через 30м, возьми 300р и 60с");
        check(!cleanUnits.flags.contains("mixed_script"),
                "ordinary Russian numeric units 30м/300р/60с must NOT trigger mixed_script");
    }

    public static void main(String[] args) {
        testObservedPresenceRelativeAndPersistence();
        testAntiPingPhantomAndStealthVectors();
        testRealWorldScreenshotJobScamSample();
        System.out.println("ColgramCg30PresenceAntiPingTest: ALL " + passed + " CHECKS PASSED");
    }
}
