package org.colgram.core;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Pure-JVM verification suite for CG68 Overhaul:
 *  - ART-safe Unicode regex translation (zero Pattern.UNICODE_CHARACTER_CLASS / (?U))
 *  - Anti-Ping invisible/tag/ZWJ/diacritics/squared-Latin/leet/homoglyph de-obfuscation
 *  - New Russian/English spam lexicon rules (escrow, stars short, KYC fraud, autoposter footer, ad exchange)
 *  - MentionAnalysis precision (hard >=4 distinct users / overlap / blank; +45 additive for 2-3 users)
 *  - Bounded 6h SenderReputation + FNV-1a TemplateFingerprint + user feedback clearing
 *  - Unified ColgramNotificationFilter delegation
 *  - Ghost Mode isGhostOnlineActive() helper
 */
public final class ColgramCg68OverhaulTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
        checks++;
    }

    public static void main(String[] args) throws Exception {
        testArtSafeRegexTranslation();
        testAntiPingObfuscationAndLexicons();
        testMentionAnalysisPrecision();
        testSenderReputationAndTemplateFingerprint();
        testUnifiedNotificationFilter();
        testGhostOnlineActiveHelper();
        System.out.println("PASS: ColgramCg68OverhaulTest (" + checks + " checks)");
    }

    private static void testArtSafeRegexTranslation() {
        String conv = ColgramSpamGuard.toArtSafeUnicodeRegex("\\bзвезд\\w*");
        check(!conv.contains("\\b"), "Word boundary \\b must be translated");
        check(!conv.contains("\\w"), "Word char \\w must be translated");
        check(conv.contains("\\p{L}0-9_"), "Unicode letter class must replace \\w");
        ColgramSpamGuard.SpamReport cyr = ColgramSpamGuard.diagnose("Продаю звезды тг дешево, пиши в лс @sellerbot");
        check(cyr.score >= ColgramSpamGuard.SPAM_THRESHOLD, "Cyrillic spam should exceed threshold, got " + cyr.score);
    }

    private static void testAntiPingObfuscationAndLexicons() {
        // Invisible Unicode Tag / zero-width chars
        String tagged = "Пр\u200Bив\u200Bет \uDB40\uDC61купи звёзды";
        ColgramSpamGuard.NormalizedResult nrTag = ColgramSpamGuard.normalizeText(tagged);
        check(nrTag.flags.contains("invisible_obfuscation"), "Expected invisible_obfuscation flag");
        ColgramSpamGuard.SpamReport tagRep = ColgramSpamGuard.diagnose(tagged);
        check(tagRep.score >= 35, "Invisible obfuscation must add +35 even without ping, got " + tagRep.score);

        // Squared/circled Latin letters
        ColgramSpamGuard.NormalizedResult nrSq = ColgramSpamGuard.normalizeText("\uD83C\uDD32\uD83C\uDD30\uD83C\uDD42\uD83C\uDD38\uD83C\uDD3D\uD83C\uDD3E");
        check(nrSq.normalized.contains("casino"), "Squared Latin must fold to ASCII before NFKC: " + nrSq.normalized);

        // Combining diacritics / Zalgo preserving Cyrillic й
        ColgramSpamGuard.NormalizedResult nrZ = ColgramSpamGuard.normalizeText("п\u0301р\u0302о\u0303д\u0304а\u0305й");
        check(nrZ.flags.contains("combining_diacritics"), "Expected combining_diacritics flag");
        check(nrZ.normalized.contains("й"), "Cyrillic й must be preserved: " + nrZ.normalized);

        // New lexicons: KYC fraud, autoposter footer, stars_short, escrow, ad exchange
        ColgramSpamGuard.SpamReport kyc = ColgramSpamGuard.diagnose("Куплю вериф kyc лк банк, выплата сразу, в лс @kyc_buy");
        check(kyc.isSpam && kyc.factors.toString().contains("bank_kyc_fraud"), "KYC fraud should trigger: " + kyc.factors);

        ColgramSpamGuard.SpamReport footer = ColgramSpamGuard.diagnose("Продам 100 зв тг старс. Теги в чатах не читаю, лс онли @shop_tg");
        check(footer.isSpam, "Autoposter footer + stars short should trigger spam: " + footer.score + " " + footer.factors);

        ColgramSpamGuard.SpamReport adEx = ColgramSpamGuard.diagnose("Закуп рекламы 1/24 cpm 150р, свободные места в сетке каналов @ad_mgr");
        check(adEx.isSpam, "Channel ad exchange post should trigger spam: " + adEx.score + " " + adEx.factors);

        ColgramSpamGuard.SpamReport normal = ColgramSpamGuard.diagnose("Привет, погнали вечером играть?");
        check(!normal.isSpam && normal.score < 20, "Clean chat message must stay clean: " + normal.score);
    }

    private static void testMentionAnalysisPrecision() {
        String twoUsers = "Привет Алекс и Борис";
        List<ColgramSpamGuard.MentionTarget> two = Arrays.asList(
                new ColgramSpamGuard.MentionTarget(101L, "", 7, 5),
                new ColgramSpamGuard.MentionTarget(102L, "", 15, 5)
        );
        ColgramSpamGuard.MentionAnalysis ma2 = ColgramSpamGuard.analyzeMentionEntities(twoUsers, two);
        check(!ma2.isHardMassOrHidden, "2 visible distinct user mentions should not be hard-deleted alone");
        check(ma2.additiveScore == 45, "2 visible user mentions should add +45, got " + ma2.additiveScore);

        String fourUsers = "Анна Борис Витя Глеб";
        List<ColgramSpamGuard.MentionTarget> four = Arrays.asList(
                new ColgramSpamGuard.MentionTarget(1L, "", 0, 4),
                new ColgramSpamGuard.MentionTarget(2L, "", 5, 5),
                new ColgramSpamGuard.MentionTarget(3L, "", 11, 4),
                new ColgramSpamGuard.MentionTarget(4L, "", 16, 4)
        );
        ColgramSpamGuard.MentionAnalysis ma4 = ColgramSpamGuard.analyzeMentionEntities(fourUsers, four);
        check(ma4.isHardMassOrHidden, "4 distinct user mentions must be hard mass mention");

        // Overlapping entity spans
        List<ColgramSpamGuard.MentionTarget> ov = Arrays.asList(
                new ColgramSpamGuard.MentionTarget(10L, "", 0, 6),
                new ColgramSpamGuard.MentionTarget(11L, "", 3, 6)
        );
        check(ColgramSpamGuard.analyzeMentionEntities("Привет мир", ov).isHardMassOrHidden,
                "Overlapping user mentions must be hard hidden/mass mention");
    }

    private static void testSenderReputationAndTemplateFingerprint() {
        ColgramSpamGuard.resetReputationForTest();
        ColgramSpamGuard.resetTemplatesForTest();
        ColgramSpamGuard.resetInteractionsForTest();

        long spammer = 999888777L;
        ColgramSpamGuard.recordSenderSpamHit(spammer, -1001L);
        check(ColgramSpamGuard.getSenderReputationBonus(spammer) == 25, "1 hit should give +25 reputation bonus");
        ColgramSpamGuard.recordSenderSpamHit(spammer, -1002L);
        check(ColgramSpamGuard.getSenderReputationBonus(spammer) == 45, "2 groups should give +45 reputation bonus");

        ColgramSpamGuard.recordUserFeedbackNotSpam(spammer);
        check(ColgramSpamGuard.getSenderReputationBonus(spammer) == 0, "Not-spam feedback must clear reputation");
        check(ColgramSpamGuard.hasRecentInteraction(spammer, System.currentTimeMillis()),
                "Not-spam feedback must record interaction grace");

        long fp1 = ColgramSpamGuard.computeTemplateFingerprint("продам 100 звезд дешево пишите в личку @shop1");
        long fp2 = ColgramSpamGuard.computeTemplateFingerprint("продам 250 звезд дешево пишите в личку @shop1");
        check(fp1 != 0L && fp1 == fp2, "Template fingerprint should normalize digits to identical hash");
        int b1 = ColgramSpamGuard.recordAndScoreTemplate(fp1, 111L, -10010L, false);
        check(b1 == 0, "First sighting should have 0 bonus");
        int b2 = ColgramSpamGuard.recordAndScoreTemplate(fp1, 222L, -10020L, false);
        check(b2 >= 30, "Cross-group multi-sender template dup must score >= 30, got " + b2);
        ColgramSpamGuard.recordAndScoreTemplate(fp1, 222L, -10020L, true);
        int b3 = ColgramSpamGuard.recordAndScoreTemplate(fp1, 333L, -10030L, false);
        check(b3 == 45, "Known spam template must score 45, got " + b3);
    }

    private static void testUnifiedNotificationFilter() {
        check(ColgramNotificationFilter.isAd("Продам 500 зв, тг старс дешево, пиши в лс @stars_shop"),
                "Unified notification filter should catch stars spam");
        check(!ColgramNotificationFilter.isAd("Код входа Telegram: 12345. Никому не сообщайте"),
                "Telegram login code must never be flagged as ad");
        check(!ColgramNotificationFilter.isAd("Привет, ты сегодня придешь?"),
                "Casual chat message must never be flagged as ad");
    }

    private static void testGhostOnlineActiveHelper() {
        ColgramConfig.setGhostOnlineEnabled(false);
        check(!ColgramConfig.isGhostOnlineActive(), "isGhostOnlineActive must be false when disabled");
        ColgramConfig.setGhostOnlineEnabled(true);
        check(ColgramConfig.isGhostOnlineActive(), "isGhostOnlineActive must be true when enabled");
        ColgramConfig.setGhostOnlineEnabled(false);
    }
}
