package org.colgram.core;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Pure-JVM regression tests for CG65 Anti-Ping Full Overhaul:
 *  - All 3 user screenshot spam patterns verbatim
 *  - Alternate mention URI schemes: tg://openmessage?user_id=, https://t.me/@id<uid>
 *  - Invisible ghost chars: ZWJ/VS15/VS16/U+2065/U+17B4/U+17B5/U+180B-180D/U+2800/U+200E/U+200F/U+FEFF
 *    (while avoiding false positives on normal emoji ZWJ/VS16 sequences)
 *  - Fullwidth '@' (U+FF20) mass mentions & handles
 *  - 3-char prefix false-match removal in classifyEntityPing
 *  - Channel-as-sender (senderId < 0) and anonymous admin (senderId == 0) big-group anti-ping
 *  - Uncached/deleted reply (REPLY_UNCACHED_SAME_CHAT -> PING_UNCACHED_REPLY) does NOT exempt big-group anti-ping
 *  - Deleted account sender (+15) priority weight on group pings
 *  - Ghost Read server mention clear allow-list (ColgramGhostMode.runAllowingSpamMentionClear)
 *  - Cyrillic @handle pairs and entity-backed handles
 */
public final class ColgramSpamGuardTest {

    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("ColgramSpamGuardTest FAILED: " + msg);
        }
        passed++;
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError("ColgramSpamGuardTest FAILED: " + msg
                    + " expected=" + expected + " actual=" + actual);
        }
        passed++;
    }

    private static void testAllThreeScreenshotsVerbatim() {
        final long selfId = 420042L;
        final List<String> ownUsernames = Collections.singletonList("MiniDrop");
        final List<String> ownLabels = Arrays.asList("MiniDrop", "Алексей");

        // Screenshot #1: Lisa Williams — Cyrillic @лемур | @барсик + SMM clicks + sale verb
        String ss1 = "продам клики в каналах - @лемур | @барсик\n"
                + "100 кликов - по курсу 2.7\n"
                + "( комм на вас )\n"
                + "продаю до 500 кликов";
        ColgramSpamGuard.SpamReport r1 = ColgramSpamGuard.diagnose(
                ss1, "", ColgramSpamGuard.PING_PHANTOM, true, false, false, false,
                false, ownLabels, false, false, 1, false, false,
                Arrays.asList("@лемур", "@барсик"));
        check(r1.isSpam && r1.shouldAutoRead, "Screenshot #1 must be spam + autoRead, score=" + r1.score + " factors=" + r1.factors);
        check(r1.factors.stream().anyMatch(f -> f.startsWith("topic_smm(")),
                "Screenshot #1 should hit topic_smm: " + r1.factors);
        check(r1.factors.contains("multiple_usernames_2(+15)"),
                "Screenshot #1 Cyrillic @лемур | @барсик pair must count as multiple usernames: " + r1.factors);

        // Even without entityBackedHandles, the '|' pair alone must catch Cyrillic handles
        ColgramSpamGuard.SpamReport r1NoEnt = ColgramSpamGuard.diagnose(ss1);
        check(r1NoEnt.isSpam && r1NoEnt.factors.contains("multiple_usernames_2(+15)"),
                "Screenshot #1 without entities must detect '|' Cyrillic handle pair: " + r1NoEnt.factors);

        // Screenshot #2: Удаленный аккаунт — free boosting + link preview metadata ("IceYes @fasditabio")
        String ss2 = "Бесплатная накрутка тут -- @iceyes_bot";
        String ss2Meta = "IceYes\nIceYes @fasditabio\nhttps://t.me/iceyes_bot";
        ColgramSpamGuard.SpamReport r2 = ColgramSpamGuard.diagnose(
                ss2, ss2Meta, ColgramSpamGuard.PING_PHANTOM, true, false, false, false,
                false, ownLabels, false, false, 0, true, true, Collections.emptyList());
        check(r2.isSpam && r2.shouldAutoRead, "Screenshot #2 must be spam + autoRead, score=" + r2.score + " factors=" + r2.factors);
        check(r2.factors.contains("deleted_account_sender(+15)"),
                "Screenshot #2 deleted account sender must add +15: " + r2.factors);
        check(r2.factors.contains("multiple_usernames_2(+15)"),
                "Screenshot #2 webpage metadata @fasditabio + @iceyes_bot must count as 2 handles: " + r2.factors);

        // Screenshot #3: Sharanu Bandi — "Шабашка Нужно 2-3 человека ... Пишите в лс: @GenaBasketboll"
        String ss3 = "Шабашка Нужно 2-3 человека На 3-4 часа на руки 6000 - 8000 сразу после выполнения обеды привезу, проезд оплачу Пишите в лс: @GenaBasketboll";
        ColgramSpamGuard.SpamReport r3 = ColgramSpamGuard.diagnose(ss3);
        check(r3.isSpam && r3.shouldAutoRead && r3.score >= ColgramSpamGuard.SPAM_THRESHOLD,
                "Screenshot #3 must score >=50 spam even WITHOUT ping, score=" + r3.score + " factors=" + r3.factors);
        check(r3.factors.stream().anyMatch(f -> f.startsWith("topic_earnings(")),
                "Screenshot #3 should hit topic_earnings: " + r3.factors);
        check(!r3.factors.contains("sale_verb(+25)"),
                "Screenshot #3 must NOT double-score job phrases as sale_verb: " + r3.factors);
        check(r3.factors.contains("text_seller_routing(+25)"), "Screenshot #3 should hit text_seller_routing: " + r3.factors);

        // Benign neighbor help message must NOT false-positive (no double-scoring "нужно 2 человека")
        String benignMove = "Ребят, нужно 2 человека помочь перевезти диван";
        ColgramSpamGuard.SpamReport rBenign = ColgramSpamGuard.diagnose(benignMove);
        check(!rBenign.isSpam && rBenign.score < ColgramSpamGuard.SPAM_THRESHOLD,
                "Benign moving help must score <50, score=" + rBenign.score + " factors=" + rBenign.factors);

        // Phantom check on Screenshot #3
        checkEq(ColgramSpamGuard.PING_PHANTOM,
                ColgramSpamGuard.classifyGroupMention(ss3, Collections.emptyList(), true,
                        ColgramSpamGuard.REPLY_NONE, selfId, ownUsernames, ownLabels),
                "Screenshot #3 with serverMentioned=true and no visible mention -> PING_PHANTOM");
    }

    private static void testAlternateMentionUriSchemes() {
        final long selfId = 555000123L;
        final List<String> ownLabels = Arrays.asList("MiniDrop", "Алексей");

        String openMsgUrl = "tg://openmessage?user_id=" + selfId;
        check(ColgramSpamGuard.isUserMentionUrl(openMsgUrl), "tg://openmessage?user_id= recognized");
        checkEq(selfId, ColgramSpamGuard.extractUserIdFromUrl(openMsgUrl), "extract openmessage user_id");

        String tmeIdUrl = "https://t.me/@id" + selfId;
        check(ColgramSpamGuard.isUserMentionUrl(tmeIdUrl), "https://t.me/@id<uid> recognized");
        checkEq(selfId, ColgramSpamGuard.extractUserIdFromUrl(tmeIdUrl), "extract t.me/@id user_id");

        String tgUserUrl = "tg://user?id=" + selfId;
        check(ColgramSpamGuard.isUserMentionUrl(tgUserUrl), "tg://user?id= recognized");
        checkEq(selfId, ColgramSpamGuard.extractUserIdFromUrl(tgUserUrl), "extract tg://user?id user_id");

        check(!ColgramSpamGuard.isUserMentionUrl("https://t.me/telegram"), "ordinary t.me link is NOT user mention URL");

        List<ColgramSpamGuard.MentionTarget> openMsgTarget = Collections.singletonList(
                new ColgramSpamGuard.MentionTarget(0L, openMsgUrl, 0, 1));
        checkEq(ColgramSpamGuard.PING_STEALTH,
                ColgramSpamGuard.classifyEntityPing(".привет", openMsgTarget, selfId, ownLabels),
                "tg://openmessage?user_id= over 1 char -> PING_STEALTH");
        check(ColgramSpamGuard.hasHiddenOrMassMentionEntity(".привет", openMsgTarget),
                "tg://openmessage?user_id= over 1 char triggers hasHiddenOrMassMentionEntity");

        List<ColgramSpamGuard.MentionTarget> tmeIdTarget = Collections.singletonList(
                new ColgramSpamGuard.MentionTarget(0L, tmeIdUrl, 0, 3));
        checkEq(ColgramSpamGuard.PING_STEALTH,
                ColgramSpamGuard.classifyEntityPing("жми сюда", tmeIdTarget, selfId, ownLabels),
                "https://t.me/@id<uid> over unrelated word -> PING_STEALTH");
        List<ColgramSpamGuard.MentionTarget> tmeIdBlankTarget = Collections.singletonList(
                new ColgramSpamGuard.MentionTarget(0L, tmeIdUrl, 0, 1));
        check(ColgramSpamGuard.hasHiddenOrMassMentionEntity("\u200b сюда", tmeIdBlankTarget),
                "t.me/@id<uid> hidden blank slice triggers hasHiddenOrMassMentionEntity");
    }

    private static void testInvisibleGhostAndEmojiZwjSafety() {
        String[] ghostChars = {
                "\u200d", "\ufe0e", "\ufe0f", "\u2065", "\u17b4", "\u17b5",
                "\u180b", "\u180c", "\u180d", "\u2800", "\u200e", "\u200f", "\ufeff"
        };
        for (String gc : ghostChars) {
            check(ColgramSpamGuard.hasInvisibleGhostChars("a" + gc + "b"),
                    "hasInvisibleGhostChars must detect U+" + Integer.toHexString(gc.charAt(0)));
        }

        // Strict/suspicious ghost triggers on standalone/letter-adjacent ZWJ, Braille blank, LRM/RLM, BOM, U+2065, Khmer, Mongolian
        String[] suspiciousTexts = {
                "Привет\u200dвсем",
                "Привет\u2800чат",
                "Привет\u200eвсем",
                "Привет\u200fвсем",
                "Привет\ufeffвсем",
                "Привет\u2065всем",
                "Привет\u17b4всем",
                "Привет\u17b5всем",
                "Привет\u180bвсем"
        };
        for (String st : suspiciousTexts) {
            check(ColgramSpamGuard.hasStrictOrSuspiciousGhostChars(st),
                    "strict/suspicious ghost check must catch: " + st);
            ColgramSpamGuard.SpamReport r = ColgramSpamGuard.diagnose(
                    st, "", ColgramSpamGuard.PING_NAME, true, false, false, false,
                    false, Collections.singletonList("Алексей"));
            check(r.isHardSpam && "invisible_ghost_ping".equals(r.primaryTrigger),
                    "ghost char ping must trigger invisible_ghost_ping: " + r.primaryTrigger);
        }

        // Legitimate emoji ZWJ, keycap, copyright/registered & VS16 sequences must NOT false-positive!
        String[] normalEmojiTexts = {
                "Привет! ❤️ Как дела?",
                "Поздравляю с семьёй 👨‍👩‍👧‍👦",
                "Окей, увидимся завтра ⚠️",
                "Пункт 1️⃣ выполнен",
                "Тег #️⃣ и звёздочка *️⃣ работают",
                "Права защищены ©️ и бренд ®️ ок"
        };
        for (String ok : normalEmojiTexts) {
            check(!ColgramSpamGuard.hasStrictOrSuspiciousGhostChars(ok),
                    "normal emoji sequence must NOT trigger strict ghost check: " + ok);
            ColgramSpamGuard.SpamReport r = ColgramSpamGuard.diagnose(
                    ok, "", ColgramSpamGuard.PING_USERNAME, true, false, false, false,
                    false, Collections.singletonList("Алексей"));
            check(!r.isHardSpam && !r.isSpam,
                    "normal emoji ping must NOT false-positive: " + ok + " score=" + r.score + " factors=" + r.factors);
        }

        // Bare digit + VS16 without U+20E3 must STILL be caught as suspicious ghost char
        check(ColgramSpamGuard.hasStrictOrSuspiciousGhostChars("Привет 1\ufe0fвсем"),
                "bare digit + VS16 without U+20E3 must still trigger strict ghost check");

        // Legitimate buyer question with heart emoji must still pass veto
        check(ColgramSpamGuard.isGenuineBuyerQuestion("Сколько стоит реклама? ❤️", Collections.singletonList("myname")),
                "buyer question with VS16 heart must not be rejected as ghost");
    }

    private static void testFullwidthAtAndPrefixMatch() {
        // Fullwidth '@' (\uFF20) mass mention must trigger CF_AT gate via normCf
        String fullwidthAll = "Внимание \uff20all срочно сюда";
        ColgramSpamGuard.SpamReport rFw = ColgramSpamGuard.diagnose(fullwidthAll);
        check(rFw.isHardSpam && rFw.isSpam,
                "fullwidth ＠all must trigger hidden_or_mass_entity, score=" + rFw.score + " trigger=" + rFw.primaryTrigger);

        // 3-char prefix "про" of username "программист" must NOT match as PING_NAME
        final long selfId = 999L;
        final List<String> ownLabels = Collections.singletonList("программист");
        String scamText = "продам клики дешево";
        List<ColgramSpamGuard.MentionTarget> fake3Char = Collections.singletonList(
                new ColgramSpamGuard.MentionTarget(selfId, "", 0, 3)); // "про"
        checkEq(ColgramSpamGuard.PING_STEALTH,
                ColgramSpamGuard.classifyEntityPing(scamText, fake3Char, selfId, ownLabels),
                "3-char prefix 'про' inside 'программист' must be caught as PING_STEALTH");

        // Exact match or >=4-char own prefix token with allowed Russian/English suffix still works
        List<ColgramSpamGuard.MentionTarget> exact = Collections.singletonList(
                new ColgramSpamGuard.MentionTarget(selfId, "", 7, 11));
        checkEq(ColgramSpamGuard.PING_NAME,
                ColgramSpamGuard.classifyEntityPing("Привет программист!", exact, selfId, ownLabels),
                "exact name MentionName must remain PING_NAME");

        // Negative regression: "максимум" must NOT match own name "Макс" (4-char prefix bug)
        checkEq(ColgramSpamGuard.PING_STEALTH,
                ColgramSpamGuard.classifyEntityPing(
                        "максимум пользы здесь",
                        Collections.singletonList(new ColgramSpamGuard.MentionTarget(selfId, "", 0, 8)),
                        selfId,
                        Collections.singletonList("Макс")),
                "'максимум' must NOT match own name 'Макс'");
        // Allowed inflections like "Макса"/"Максу" must still match PING_NAME
        checkEq(ColgramSpamGuard.PING_NAME,
                ColgramSpamGuard.classifyEntityPing(
                        "Привет Максу!",
                        Collections.singletonList(new ColgramSpamGuard.MentionTarget(selfId, "", 7, 5)),
                        selfId,
                        Collections.singletonList("Макс")),
                "'Максу' must match own name 'Макс'");
    }

    private static void testNyamochkaScreenshotAndRegexParity() {
        final long selfId = 777001L;
        final List<String> ownUsernames = Collections.singletonList("my_handle");
        final List<String> ownLabels = Arrays.asList("my_handle", "Макс");

        // Exact ci389 screenshot message ("Нямочка 🍉"):
        // blue hidden entity on "кирюха", no digit before 💎, comma decimal "2,3 💲", "135 ⭐",
        // multi-price pipe row, "@pfbwork/@NyamNyamNyamochka"
        String nyamMsg = "Продам клики в канале кирюха\n\n"
                + "100 кликов - 💎 по курсу | 2,3 💲 | 135 ⭐ (комм ваша)\n\n"
                + "от 500 кликов\n"
                + "писать сюда @pfbwork/@NyamNyamNyamochka\n\n"
                + "теги в чатах не читаю";
        List<ColgramSpamGuard.MentionTarget> nyamEnts = Collections.singletonList(
                new ColgramSpamGuard.MentionTarget(selfId, "", nyamMsg.indexOf("кирюха"), "кирюха".length()));
        checkEq(ColgramSpamGuard.PING_STEALTH,
                ColgramSpamGuard.classifyGroupMention(nyamMsg, nyamEnts, true,
                        ColgramSpamGuard.REPLY_NONE, selfId, ownUsernames, ownLabels),
                "Nyamochka hidden entity on 'кирюха' -> PING_STEALTH");

        // Verify scoring even WITHOUT stealth/ping context (pure content detector!)
        ColgramSpamGuard.SpamReport nyamContent = ColgramSpamGuard.diagnose(nyamMsg);
        check(nyamContent.isSpam && nyamContent.shouldAutoRead,
                "Nyamochka message must score spam+autoRead even without ping, score=" + nyamContent.score + " factors=" + nyamContent.factors);
        check(nyamContent.factors.stream().anyMatch(f -> f.startsWith("price_list_")),
                "Nyamochka '2,3 💲 | 135 ⭐' must hit price_list_*: " + nyamContent.factors);
        check(nyamContent.factors.contains("seller_price_catalogue(+60)") || nyamContent.score >= 80,
                "Nyamochka message must score strongly: " + nyamContent.score + " factors=" + nyamContent.factors);

        // Verify NotificationFilter catches Nyamochka message and emoji prices
        check(ColgramNotificationFilter.isAd(nyamMsg),
                "ColgramNotificationFilter must classify Nyamochka message as ad");
        check(ColgramNotificationFilter.isAd("продам клики @abc/@def 135 ⭐ писать в лс"),
                "ColgramNotificationFilter must catch 3-char @abc/@def pair + ⭐ price");

        // Full Lisa Williams message with emojis
        String lisaEmoji = "продам клики в каналах - @лемур | @барсик\n"
                + "100 кликов - по курсу 2.7 💎 | 2 💲 | 150 ⭐ ( комм на вас )\n"
                + "продаю до 500 кликов 💎";
        ColgramSpamGuard.SpamReport lisaRep = ColgramSpamGuard.diagnose(lisaEmoji);
        check(lisaRep.isSpam && lisaRep.factors.stream().anyMatch(f -> f.startsWith("price_list_")),
                "Lisa Williams emoji message must score spam with price_list_*: " + lisaRep.score + " factors=" + lisaRep.factors);

        // 3-char ASCII pair @abc/@def detected as multiple usernames
        ColgramSpamGuard.SpamReport shortPair = ColgramSpamGuard.diagnose(
                "продам клики 2,3 💲 | 135 ⭐ писать сюда @abc/@def");
        check(shortPair.isSpam && shortPair.factors.contains("multiple_usernames_2(+15)"),
                "3-char ASCII pair @abc/@def must count as multiple_usernames_2: " + shortPair.factors);

        // Mixed ASCII @foox (4-char) + fullwidth ＠bar／＠baz (3-char pair) must detect all 3 handles and reject buyer-lead veto
        String mixedFw = "продам клики писать @foox \uff20bar\uff0f\uff20baz 135 ⭐";
        ColgramSpamGuard.SpamReport mixedFwRep = ColgramSpamGuard.diagnose(mixedFw);
        check(mixedFwRep.isSpam && mixedFwRep.factors.contains("multiple_usernames_3(+15)"),
                "mixed ASCII + fullwidth ＠bar／＠baz must count 3 handles: " + mixedFwRep.factors);
        check(!ColgramSpamGuard.isGenuineBuyerQuestion(
                "Сколько стоит? \uff20bar\uff0f\uff20baz", Collections.singletonList("my_handle")),
                "fullwidth ＠bar／＠baz must fail isGenuineBuyerQuestion");

        // Cyrillic handle pair parity in ColgramNotificationFilter
        check(ColgramNotificationFilter.isAd("продам клики в каналах - @лемур | @барсик 100 кликов - 2.7 💎 | 150 ⭐ писать в лс"),
                "ColgramNotificationFilter must detect Cyrillic @лемур | @барсик pair ad");
        String lisa1624 = "Открыта продажа кликов\n@лемур × @барсик\n100 кликов – по курсу 2 | 150\nОбъём до 500 кликов";
        check(ColgramNotificationFilter.isAd(lisa1624),
                "ColgramNotificationFilter must detect 16:24 @лемур × @барсик ad without emoji fallback");
        ColgramSpamGuard.SpamReport lisa1624Rep = ColgramSpamGuard.diagnose(
                lisa1624, "", ColgramSpamGuard.PING_PHANTOM, true, false, false, false, true, Collections.emptyList());
        check(lisa1624Rep.isSpam && lisa1624Rep.factors.contains("multiple_usernames_2(+15)"),
                "16:24 @лемур × @барсик must count as multiple_usernames_2: " + lisa1624Rep.factors);

        // Huge single line (>512 chars) must not stall CATALOG_PRICE_ROW_RE
        StringBuilder huge = new StringBuilder(4096);
        huge.append("привет ");
        for (int i = 0; i < 600; i++) huge.append("слово ");
        huge.append("- 100 ⭐");
        long t0 = System.nanoTime();
        ColgramSpamGuard.diagnose(huge.toString());
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        check(elapsedMs < 200L, "Huge single line must not hang CATALOG_PRICE_ROW_RE, elapsedMs=" + elapsedMs);

        // Bidi isolates U+2066..U+206F caught by STRICT_GHOST_RE
        for (char c = '\u2066'; c <= '\u206f'; c++) {
            check(ColgramSpamGuard.hasStrictOrSuspiciousGhostChars("Привет" + c + "чат"),
                    "STRICT_GHOST_RE must catch bidi isolate U+" + Integer.toHexString(c));
        }

        // Anti-Ping config version bumps on toggle change
        long vBefore = ColgramShieldConfig.getAntiPingConfigVersion();
        ColgramShieldConfig.setAntiPingStrangersBigGroupsEnabled(!ColgramShieldConfig.isAntiPingStrangersBigGroupsEnabled());
        check(ColgramShieldConfig.getAntiPingConfigVersion() > vBefore,
                "antiPingConfigVersion must increment on toggle change");
        ColgramShieldConfig.resetForTest();
    }

    private static void testChannelAnonSenderAndUncachedReply() {
        long now = System.currentTimeMillis();
        // Channel-as-sender (senderId < 0) in big group
        check(ColgramSpamGuard.isUnsolicitedStrangerBigGroupPing(
                -100999888777L, 500, false, false, false, true, now),
                "channel-as-sender (senderId < 0) must be blocked in big group");
        // Anonymous admin (senderId == 0) in big group
        check(ColgramSpamGuard.isUnsolicitedStrangerBigGroupPing(
                0L, 500, false, false, false, true, now),
                "anonymous admin (senderId == 0) must be blocked in big group");
        // Genuine reply to self is still allowed
        check(!ColgramSpamGuard.isUnsolicitedStrangerBigGroupPing(
                -100999888777L, 500, false, false, true, true, now),
                "genuine reply to self must remain allowed");
        // Toggle OFF disables Layer (d)
        check(!ColgramSpamGuard.isUnsolicitedStrangerBigGroupPing(
                -100999888777L, 500, false, false, false, false, now),
                "toggle OFF must disable Layer (d)");

        // Uncached/deleted reply returns PING_UNCACHED_REPLY (NOT PING_REPLY)
        String kind = ColgramSpamGuard.classifyGroupMention(
                "Смотри сюда", Collections.emptyList(), true,
                ColgramSpamGuard.REPLY_UNCACHED_SAME_CHAT, 42L,
                Collections.singletonList("me"), Collections.singletonList("Me"));
        checkEq(ColgramSpamGuard.PING_UNCACHED_REPLY, kind,
                "REPLY_UNCACHED_SAME_CHAT + serverMentioned -> PING_UNCACHED_REPLY");
        check(ColgramSpamGuard.isUnsolicitedStrangerBigGroupPing(
                12345L, 100, false, false, ColgramSpamGuard.PING_REPLY.equals(kind), true, now),
                "PING_UNCACHED_REPLY must NOT exempt stranger big-group ping");
    }

    private static void testGhostModeAllowSpamMentionClear() {
        check(!ColgramGhostMode.isAllowingSpamMentionClear(), "default depth is 0");
        ColgramGhostMode.runAllowingSpamMentionClear(() -> {
            check(ColgramGhostMode.isAllowingSpamMentionClear(), "inside runAllowingSpamMentionClear must be true");
            check(!ColgramGhostMode.shouldPreventReadReceipt(-100123L),
                    "shouldPreventReadReceipt must be false inside spam mention clear scope");
            // Nested scope safety
            ColgramGhostMode.runAllowingSpamMentionClear(() ->
                    check(ColgramGhostMode.isAllowingSpamMentionClear(), "nested scope remains true"));
            check(ColgramGhostMode.isAllowingSpamMentionClear(), "outer scope preserved after nested exit");
        });
        check(!ColgramGhostMode.isAllowingSpamMentionClear(), "depth reset to 0 after exit");
    }

    public static void main(String[] args) {
        testAllThreeScreenshotsVerbatim();
        testAlternateMentionUriSchemes();
        testInvisibleGhostAndEmojiZwjSafety();
        testFullwidthAtAndPrefixMatch();
        testNyamochkaScreenshotAndRegexParity();
        testChannelAnonSenderAndUncachedReply();
        testGhostModeAllowSpamMentionClear();
        System.out.println("ColgramSpamGuardTest: ALL " + passed + " CHECKS PASSED");
    }
}
