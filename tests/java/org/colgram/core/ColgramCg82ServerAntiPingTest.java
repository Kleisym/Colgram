package org.colgram.core;

import java.util.Collections;

/**
 * CG82 pure-JVM tests verifying:
 * 1. Cold design/service outreach (Рассыл), click-spam (Xacker / Lisa), and Acabyre ads
 *    are flagged as spam and never turned into leads.
 * 2. Genuine buyer questions ("Нужен бот, сколько стоит?", "Привет, почем реклама?")
 *    stay isLead == true && !isSpam.
 * 3. ColgramGhostMode.runAllowingSpamMentionClear allows mention-clear RPCs even when
 *    Ghost Online and Ghost Read are both enabled simultaneously, and restores cleanly.
 */
public final class ColgramCg82ServerAntiPingTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg82ServerAntiPingTest FAILED [" + checks + "]: " + msg);
        }
    }

    public static void main(String[] args) {
        testColdDesignServiceOutreach();
        testKnownScreenshotSpammers();
        testGenuineBuyerQuestionsPreserved();
        testGhostOnlineAndReadMentionClearAllowList();
        System.out.println("ColgramCg82ServerAntiPingTest PASS (" + checks + " checks)");
    }

    private static void testColdDesignServiceOutreach() {
        String rassyl = "Нужен современный дизайн для вашего проекта? Занимаемся разработкой сайтов, баннеров и оформления под ключ.";
        ColgramSpamGuard.SpamReport r1 = ColgramSpamGuard.diagnose(
                rassyl, "", ColgramSpamGuard.PING_PHANTOM, true, false, false, false,
                true, Collections.emptyList(), false, false, 0, false, false,
                Collections.emptyList(), 0, 7001001L, -1001234567890L, false, 0, 0,
                ColgramSpamGuard.REPLY_NONE);
        check(r1.isSpam, "Рассыл design outreach must be flagged as spam: " + r1);
        check(r1.shouldAutoRead, "Рассыл design outreach must trigger server auto-clear: " + r1);
        check(!r1.isLead, "Рассыл design outreach must never be treated as a lead: " + r1);

        String rassylNoPing = "Нужна реклама для твоего канала? Занимаемся продвижением в Telegram.";
        ColgramSpamGuard.SpamReport r2 = ColgramSpamGuard.diagnose(
                rassylNoPing, "", null, false, false, false, false,
                true, Collections.emptyList(), false, false, 0, false, false,
                Collections.emptyList(), 0, 7001002L, -1001234567890L);
        check(r2.isSpam && !r2.isLead, "Cold channel promotion outreach must be spam and not lead: " + r2);
    }

    private static void testKnownScreenshotSpammers() {
        String xacker = "продам клики в канале - @xacker 100 кликов - по курсу $ 2.7 | 175 ⭐";
        ColgramSpamGuard.SpamReport rx = ColgramSpamGuard.diagnose(
                xacker, "", ColgramSpamGuard.PING_PHANTOM, true, false, false, false,
                true, Collections.emptyList(), false, false, 0, false, false,
                Collections.emptyList(), 0, 7002001L, -100999888777L);
        check(rx.isSpam && rx.shouldAutoRead && !rx.isLead, "Xacker clicks offer must be spam + auto-clear: " + rx);

        String lisa = "продам клики в каналах - @лемур | @барсик\n100 кликов - по курсу 2.7 💎 | 2 💲 | 150 ⭐ ( комм на вас )\nпродаю до 500 кликов 💎";
        ColgramSpamGuard.SpamReport rl = ColgramSpamGuard.diagnose(
                lisa, "", ColgramSpamGuard.PING_PHANTOM, true, false, false, false,
                true, Collections.emptyList(), false, false, 0, false, false,
                Collections.emptyList(), 0, 7002002L, -100999888777L);
        check(rl.isSpam && rl.shouldAutoRead && !rl.isLead, "Lisa Williams clicks offer must be spam + auto-clear: " + rl);

        String acabyre = "Добрый день! Реклама в чаты не интересует?\n1. https://t.me/acabyre_otc (11300+)\nПрайс в три чата: 12 часов - 450Р\nСвязь - @acabyre";
        ColgramSpamGuard.SpamReport ra = ColgramSpamGuard.diagnose(
                acabyre, "", ColgramSpamGuard.PING_PHANTOM, true, false, false, false,
                true, Collections.emptyList(), false, false, 0, false, false,
                Collections.emptyList(), 0, 7002003L, -100999888777L);
        check(ra.isSpam && ra.shouldAutoRead && !ra.isLead, "Acabyre ad outreach must be spam + auto-clear: " + ra);
    }

    private static void testGenuineBuyerQuestionsPreserved() {
        ColgramSpamGuard.SpamReport b1 = ColgramSpamGuard.diagnose(
                "Нужен бот, сколько стоит?", "", ColgramSpamGuard.PING_USERNAME, true, false, false, false,
                true, Collections.singletonList("myuser"), false, false, 0, false, false,
                Collections.emptyList(), 0, 8001001L, -100555666777L, false, 1, 1,
                ColgramSpamGuard.REPLY_NONE);
        check(b1.isLead && !b1.isSpam && !b1.shouldAutoRead,
                "Genuine buyer question 'Нужен бот, сколько стоит?' must stay lead: " + b1);

        ColgramSpamGuard.SpamReport b2 = ColgramSpamGuard.diagnose(
                "Привет, сколько стоит реклама?", "", ColgramSpamGuard.PING_REPLY, true, false, false, false,
                true, Collections.singletonList("myuser"), false, false, 0, false, false,
                Collections.emptyList(), 0, 8001002L, -100555666777L, false, 0, 0,
                ColgramSpamGuard.REPLY_TO_SELF);
        check(b2.isLead && !b2.isSpam && !b2.shouldAutoRead,
                "Genuine buyer reply 'Привет, сколько стоит реклама?' must stay lead: " + b2);

        ColgramSpamGuard.SpamReport b3 = ColgramSpamGuard.diagnose(
                "Привет, почем реклама?", "", ColgramSpamGuard.PING_USERNAME, true, false, false, false,
                true, Collections.singletonList("myuser"), false, false, 0, false, false,
                Collections.emptyList(), 0, 8001003L, -100555666777L, false, 1, 1,
                ColgramSpamGuard.REPLY_NONE);
        check(b3.isLead && !b3.isSpam && !b3.shouldAutoRead,
                "Genuine buyer question 'Привет, почем реклама?' must stay lead: " + b3);
    }

    private static void testGhostOnlineAndReadMentionClearAllowList() {
        ColgramShieldConfig.resetForTest();
        boolean prevGhostRead = ColgramConfig.isGhostReadEnabled();
        boolean prevGhostOnline = ColgramConfig.isGhostOnlineEnabled();
        try {
            ColgramConfig.setGhostReadEnabled(true);
            ColgramConfig.setGhostOnlineEnabled(true);
            check(ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled(),
                    "autoClearServerMentions must default to true");
            check(ColgramGhostMode.shouldStayOffline(), "Ghost Online must stay enabled");
            check(ColgramGhostMode.shouldPreventReadReceipt(-100123L),
                    "Ghost Read must block normal readHistory outside mention clear scope");
            check(!ColgramGhostMode.isAllowingSpamMentionClear(),
                    "Spam mention clear scope must default to false");

            ColgramGhostMode.runAllowingSpamMentionClear(() -> {
                check(ColgramGhostMode.isAllowingSpamMentionClear(),
                        "Spam mention clear scope must be active inside lambda");
                check(!ColgramGhostMode.shouldPreventReadReceipt(-100123L),
                        "Ghost Read must permit mention clear inside runAllowingSpamMentionClear");
                check(ColgramGhostMode.shouldStayOffline(),
                        "Ghost Online must remain ON while sending scoped mention clear so offline is restored");
            });

            check(!ColgramGhostMode.isAllowingSpamMentionClear(),
                    "Spam mention clear scope must reset after lambda");
            check(ColgramGhostMode.shouldPreventReadReceipt(-100123L),
                    "Ghost Read must resume blocking normal readHistory after lambda");
        } finally {
            ColgramConfig.setGhostReadEnabled(prevGhostRead);
            ColgramConfig.setGhostOnlineEnabled(prevGhostOnline);
            ColgramShieldConfig.resetForTest();
        }
    }
}
