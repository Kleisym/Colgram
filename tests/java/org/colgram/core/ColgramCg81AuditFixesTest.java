package org.colgram.core;

import android.content.SharedPreferences;

import org.colgram.core.net.MasqueH2Carrier;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * CG81 pure-JVM behavioral regression tests across Anti-Ping v2 / Zazyvala Bot,
 * Koliti AI XML tool parsing & memory safety, web-search finance formatting,
 * IPv6 pure-ACK filtering, VIP presence coalescing, and Subscription VPN profiles.
 */
public final class ColgramCg81AuditFixesTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg81AuditFixesTest FAILED [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        checks++;
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError("ColgramCg81AuditFixesTest FAILED [" + checks + "]: "
                    + msg + " expected=" + expected + " actual=" + actual);
        }
    }

    private static SharedPreferences inMemoryPrefs() {
        Map<String, Object> store = new HashMap<>();
        SharedPreferences.Editor editor = (SharedPreferences.Editor) Proxy.newProxyInstance(
                SharedPreferences.Editor.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.Editor.class},
                (proxy, method, args) -> {
                    String n = method.getName();
                    if (n.startsWith("put")) {
                        store.put((String) args[0], args[1]);
                        return proxy;
                    }
                    if ("remove".equals(n)) {
                        store.remove(args[0]);
                        return proxy;
                    }
                    if ("clear".equals(n)) {
                        store.clear();
                        return proxy;
                    }
                    if ("commit".equals(n)) return Boolean.TRUE;
                    return null;
                });
        return (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> {
                    String n = method.getName();
                    if ("edit".equals(n)) return editor;
                    if ("getAll".equals(n)) return new HashMap<>(store);
                    if ("contains".equals(n)) return store.containsKey(args[0]);
                    if ("getString".equals(n)) {
                        Object v = store.get(args[0]);
                        return v instanceof String ? v : args[1];
                    }
                    if ("getBoolean".equals(n)) {
                        Object v = store.get(args[0]);
                        return v instanceof Boolean ? v : args[1];
                    }
                    if ("getInt".equals(n)) {
                        Object v = store.get(args[0]);
                        return v instanceof Number ? ((Number) v).intValue() : args[1];
                    }
                    if ("getLong".equals(n)) {
                        Object v = store.get(args[0]);
                        return v instanceof Number ? ((Number) v).longValue() : args[1];
                    }
                    return null;
                });
    }

    private static void testSpamGuardAntiPingV2() {
        List<String> ownUsers = Collections.singletonList("kleisym");

        // 1. Real-world Acabyre / Danya broadcaster messages + homoglyph-obfuscated signature
        String acabyre = "Добрый день! Реклама в чаты не интересует?\nПрайс в три чата: 450р\nРассылка через @neojarv";
        ColgramSpamGuard.SpamReport r1 = ColgramSpamGuard.diagnose(
                acabyre, "", ColgramSpamGuard.PING_PHANTOM, true,
                false, false, false, true, ownUsers, false, false, 0, false, false,
                Collections.emptyList(), 0, 111001L, -100123456L, false, 0, 0, ColgramSpamGuard.REPLY_NONE);
        check(r1.isHardSpam && r1.score >= 100 && !r1.isLead, "Acabyre phantom ping must be hard spam, not lead: " + r1);

        String homoglyphSig = "О\u200bтпpавлено чepeз @jarvusnat";
        ColgramSpamGuard.SpamReport r2 = ColgramSpamGuard.diagnose(
                homoglyphSig, "", ColgramSpamGuard.PING_UNKNOWN, true,
                false, false, false, true, ownUsers, false, false, 0, false, false,
                Collections.emptyList(), 0, 111002L, -100123456L, false, 0, 0, ColgramSpamGuard.REPLY_NONE);
        check(r2.score >= ColgramSpamGuard.SPAM_THRESHOLD && !r2.isLead,
                "Homoglyph/zero-width autoposter signature must be caught: " + r2);

        // 2. Phantom ping must NOT be vetoed by isLead (cold ad outreach stays spam; clean human text stays non-collapsed)
        ColgramSpamGuard.SpamReport r3 = ColgramSpamGuard.diagnose(
                "Привет, реклама в чаты не интересует?", "", ColgramSpamGuard.PING_PHANTOM, true,
                false, false, false, true, ownUsers, false, false, 0, false, false,
                Collections.emptyList(), 0, 111003L, -100123456L, false, 0, 0, ColgramSpamGuard.REPLY_NONE);
        check(r3.isSpam && r3.shouldAutoRead && !r3.isLead,
                "PING_PHANTOM + cold ad question must be spam and never become isLead: " + r3);

        ColgramSpamGuard.SpamReport r3Clean = ColgramSpamGuard.diagnose(
                "Ребята, гляньте новость", "", ColgramSpamGuard.PING_PHANTOM, true,
                false, false, false, true, ownUsers, false, false, 0, false, false,
                Collections.emptyList(), 0, 111007L, -100123456L, false, 0, 0, ColgramSpamGuard.REPLY_NONE);
        check(!r3Clean.isSpam && !r3Clean.isLead,
                "Clean human PING_PHANTOM stays non-collapsed (!isSpam) and never becomes isLead: " + r3Clean);

        ColgramSpamGuard.SpamReport r3Bot = ColgramSpamGuard.diagnose(
                "Ребята, гляньте новость", "", ColgramSpamGuard.PING_PHANTOM, true,
                false, false, false, true, ownUsers, false, false, 0, false, false,
                Collections.emptyList(), 0, 111008L, -100123456L, true, 0, 0, ColgramSpamGuard.REPLY_NONE);
        check(r3Bot.isHardSpam && !r3Bot.isLead,
                "Bot-sent PING_PHANTOM must be hard spam: " + r3Bot);

        // 3. Zazyvala bot calling multiple users -> hard spam; legitimate bot reply-to-self -> safe
        ColgramSpamGuard.SpamReport rBotZazyvala = ColgramSpamGuard.diagnose(
                "Общий сбор! Все в чат!", "", ColgramSpamGuard.PING_USERNAME, true,
                false, false, false, true, ownUsers, false, false, 0, false, false,
                Collections.emptyList(), 0, 111004L, -100123456L, true, 3, 3, ColgramSpamGuard.REPLY_NONE);
        check(rBotZazyvala.isHardSpam && !rBotZazyvala.isLead,
                "Zazyvala bot mass callout must be hard spam: " + rBotZazyvala);

        ColgramSpamGuard.SpamReport rBotReply = ColgramSpamGuard.diagnose(
                "Принято, сохранил настройку.", "", ColgramSpamGuard.PING_REPLY, true,
                false, false, false, true, ownUsers, false, false, 0, false, false,
                Collections.emptyList(), 0, 111005L, -100123456L, true, 0, 0, ColgramSpamGuard.REPLY_TO_SELF);
        check(!rBotReply.isHardSpam && rBotReply.score < ColgramSpamGuard.SPAM_THRESHOLD,
                "Legitimate bot reply to self must remain safe: " + rBotReply);

        // 4. Non-bot mass mention (>= 3 distinct users)
        ColgramSpamGuard.SpamReport rMass = ColgramSpamGuard.diagnose(
                "@a @b @kleisym", "", ColgramSpamGuard.PING_USERNAME, true,
                false, false, false, true, ownUsers, false, false, 0, false, false,
                Collections.emptyList(), 0, 111006L, -100123456L, false, 3, 3, ColgramSpamGuard.REPLY_NONE);
        check(rMass.isHardSpam || rMass.score >= ColgramSpamGuard.SPAM_THRESHOLD,
                "Mass mention >= 3 distinct users must be flagged: " + rMass);

        // 5. tg://resolve?domain= and t.me/<ownUsername> hidden URL checks
        check(ColgramSpamGuard.isSelfDomainUrl("tg://resolve?domain=kleisym", ownUsers),
                "tg://resolve?domain=kleisym must match own username");
        check(ColgramSpamGuard.isSelfDomainUrl("https://t.me/Kleisym", ownUsers),
                "https://t.me/Kleisym must match own username case-insensitively");
        check(!ColgramSpamGuard.isSelfDomainUrl("https://t.me/joinchat/abc", ownUsers),
                "Reserved t.me path must not match");

        // 6. Negative senderId (Send-As-Channel) reputation tracking
        long chSender = -100999888777L;
        ColgramSpamGuard.recordSenderSpamHit(chSender, -100123456L);
        ColgramSpamGuard.recordSenderSpamHit(chSender, -100123457L);
        check(ColgramSpamGuard.getSenderReputationBonus(chSender) > 0,
                "Negative channel senderId must accumulate spam reputation bonus");
    }

    private static void testAiToolsAndMemory() throws Exception {
        // 1. Preposition "в" natural messaging intent
        ColgramAiAgentTools.NaturalSendIntent ns =
                ColgramAiAgentTools.parseNaturalMessagingIntent("напиши в избранное привет", "", "");
        check(ns != null && ns.matched, "\"напиши в избранное привет\" must match natural messaging intent");
        check(ns.target != null && ns.target.toLowerCase().contains("избран"),
                "Target must resolve to избранное, got: " + ns.target);
        check("привет".equalsIgnoreCase(ns.literalPayload),
                "Message text must be привет, got: " + ns.literalPayload);

        // 2. Self-closing XML parameter parsing + reject raw malformed XML in REMEMBER_FACT
        List<String> actions = ColgramAiAgentTools.extractToolActions(
                "<tool_call><function=SEND_TO_CHAT><parameter=target=\"Избранное\" /><parameter=text=\"привет\" /></function></tool_call>");
        check(!actions.isEmpty() && actions.get(0).startsWith("SEND_TO_CHAT:"),
                "Self-closing XML params must parse SEND_TO_CHAT, got: " + actions);

        List<String> badMem = ColgramAiAgentTools.extractToolActions(
                "<tool_call><function=REMEMBER_FACT><fact=\"привет\" target=\"Избранное\"></function></tool_call>");
        for (String a : badMem) {
            check(!a.contains("<fact="), "Malformed raw XML must never be saved into REMEMBER_FACT: " + a);
        }

        check(!ColgramAiAgentTools.queryHasMemoryIntent("напиши в избранное привет"),
                "Messaging prompt must not carry memory intent");
        check(ColgramAiAgentTools.queryHasMemoryIntent("запомни, что я люблю чай"),
                "Explicit remember prompt must carry memory intent");

        // 3. ColgramAiMemoryStore braces round-trip + RU_NAME false-positive rejection
        Path tmpDir = Files.createTempDirectory("cg81-mem-");
        try {
            ColgramAiMemoryStore.resetForTest();
            ColgramAiMemoryStore.init(tmpDir.toFile());
            check(ColgramAiMemoryStore.rememberFact(null, "Шаблон JSON: {\"key\": \"value\"}", "notes"),
                    "rememberFact with curly braces must succeed");
            // Wait briefly for async IO_EXEC write, then reload from disk
            Thread.sleep(200L);
            ColgramAiMemoryStore.resetForTest();
            ColgramAiMemoryStore.init(tmpDir.toFile());
            List<ColgramAiMemoryStore.MemoryFact> loaded = ColgramAiMemoryStore.listFacts(null);
            boolean foundBraces = false;
            for (ColgramAiMemoryStore.MemoryFact f : loaded) {
                if (f.text.contains("{\"key\": \"value\"}")) foundBraces = true;
            }
            check(foundBraces, "Fact containing curly braces must survive JSON reload: " + loaded);

            check(ColgramAiMemoryStore.captureExplicitCue(null, "меня зовут на работу") == null,
                    "\"меня зовут на работу\" must NOT overwrite user name");
            check(ColgramAiMemoryStore.captureExplicitCue(null, "напиши маме не забудь купить хлеб") == null,
                    "Outbound messaging command must NOT save personal memory");
        } finally {
            ColgramAiMemoryStore.resetForTest();
            try {
                Files.walk(tmpDir)
                        .sorted((a, b) -> b.compareTo(a))
                        .forEach(p -> p.toFile().delete());
            } catch (Exception ignored) {}
        }
    }

    private static void testWebSearchFinance() {
        // Frankfurter JSON with no RUB must NOT emit an empty-rate hit
        String frankfurterEmptyRub = "{\"amount\":1.0,\"base\":\"USD\",\"date\":\"2026-12-29\",\"rates\":{}}";
        List<ColgramAiWebSearch.SearchHit> emptyHits =
                ColgramAiWebSearch.parseExchangeRateJson(frankfurterEmptyRub, "курс доллара");
        check(emptyHits.isEmpty(), "Empty rates JSON must emit zero SearchHits, got: " + emptyHits.size());

        // Frankfurter non-RUB rates must still emit real EUR/CNY values (not empty date-only line)
        String frankfurterEur = "{\"amount\":1.0,\"base\":\"USD\",\"date\":\"2026-12-29\",\"rates\":{\"EUR\":0.92,\"CNY\":7.18}}";
        List<ColgramAiWebSearch.SearchHit> fxHits =
                ColgramAiWebSearch.parseExchangeRateJson(frankfurterEur, "курс доллара к евро");
        check(!fxHits.isEmpty() && fxHits.get(0).snippet.contains("EUR") && fxHits.get(0).snippet.contains("0.92"),
                "Non-RUB Frankfurter rates must include actual EUR rate: " + (fxHits.isEmpty() ? "empty" : fxHits.get(0).snippet));

        // CoinGecko TON formatting must be unambiguous with [Криптовалюта] header
        String cgJson = "{\"the-open-network\":{\"usd\":1.35,\"rub\":132.98,\"usd_24h_change\":2.4}}";
        List<ColgramAiWebSearch.SearchHit> cgHits =
                ColgramAiWebSearch.parseCoinGeckoPriceJson(cgJson, "дай актуальный курс монеты Тон");
        check(!cgHits.isEmpty() && cgHits.get(0).snippet.contains("TON")
                && cgHits.get(0).snippet.contains("132.98"),
                "CoinGecko TON hit must include unambiguous TON RUB rate: " + (cgHits.isEmpty() ? "empty" : cgHits.get(0).snippet));
    }

    private static void testMasqueIpv6PureAck() throws Exception {
        Method m = MasqueH2Carrier.class.getDeclaredMethod("isReplyExpectingPacket", byte[].class, int.class, int.class);
        m.setAccessible(true);

        // IPv6 TCP pure ACK (40B IPv6 header + 20B TCP header, flags = ACK 0x10, 0 payload)
        byte[] ack = new byte[60];
        ack[0] = 0x60; // IPv6
        ack[4] = 0x00; ack[5] = 20; // payload length = 20
        ack[6] = 6; // TCP
        ack[52] = 0x50; // data offset = 5 (20 bytes)
        ack[53] = 0x10; // ACK only
        checkEq(Boolean.FALSE, m.invoke(null, ack, 0, ack.length),
                "IPv6 pure TCP ACK must NOT expect a reply");

        // IPv6 TCP SYN (flags = 0x02) MUST expect a reply
        byte[] syn = Arrays.copyOf(ack, ack.length);
        syn[53] = 0x02;
        checkEq(Boolean.TRUE, m.invoke(null, syn, 0, syn.length),
                "IPv6 TCP SYN must expect a reply");

        // IPv6 TCP ACK with 10-byte payload MUST expect a reply
        byte[] data = new byte[70];
        System.arraycopy(ack, 0, data, 0, 60);
        data[5] = 30;
        checkEq(Boolean.TRUE, m.invoke(null, data, 0, data.length),
                "IPv6 TCP packet with payload must expect a reply");
    }

    private static void testPresenceWatchlistCoalesce() {
        ColgramPresenceWatchlistStore.resetForTest();
        ColgramPresenceWatchlistStore.setTestPrefsForTest(inMemoryPrefs());
        try {
            long uid = 424242L;
            int t0 = 1_760_000_000;
            ColgramPresenceWatchlistStore.addOrEnableVip(null, uid, t0);
            ColgramPresenceWatchlistStore.onObservedEvent(null, uid, t0, t0, ColgramPresenceWatchlistStore.SRC_ONLINE, 0);
            ColgramPresenceWatchlistStore.onObservedEvent(null, uid, t0 + 90, t0 + 90, ColgramPresenceWatchlistStore.SRC_ONLINE, 0);
            ColgramPresenceWatchlistStore.onObservedEvent(null, uid, t0 + 180, t0 + 180, ColgramPresenceWatchlistStore.SRC_ONLINE, 0);
            List<ColgramPresenceWatchlistStore.PresenceEvent> hist =
                    ColgramPresenceWatchlistStore.getHistory(null, uid);
            checkEq(1, hist.size(), "Repeated SRC_ONLINE polls during active session must coalesce in place");
            checkEq(t0 + 180, hist.get(0).timestampSec, "Coalesced SRC_ONLINE must update latest timestamp");
        } finally {
            ColgramPresenceWatchlistStore.resetForTest();
        }
    }

    private static void testProfileBuilderDnsHijackSource() throws Exception {
        String pb = Files.readString(Path.of("colgram-core/src/main/java/org/colgram/core/ColgramProfileBuilder.java"));
        int selIdx = pb.indexOf("public static String forSelectedNode(");
        int nodesIdx = pb.indexOf("public static String forNodes(");
        String selBody = pb.substring(selIdx, nodesIdx);
        check(selBody.contains("\"sniff\"") && selBody.contains("\"hijack-dns\"")
                && selBody.contains("\"default_domain_resolver\""),
                "forSelectedNode must include sniff, hijack-dns, and default_domain_resolver");

        int asmIdx = pb.indexOf("private static String assemble(");
        int asmEnd = pb.indexOf("private static JSONArray inbounds(", asmIdx);
        if (asmEnd < 0) asmEnd = pb.length();
        String asmBody = pb.substring(asmIdx, asmEnd);
        check(asmBody.contains("\"sniff\"") && asmBody.contains("\"hijack-dns\""),
                "assemble() must include sniff and hijack-dns");
    }

    public static void main(String[] args) throws Exception {
        testSpamGuardAntiPingV2();
        testAiToolsAndMemory();
        testWebSearchFinance();
        testMasqueIpv6PureAck();
        testPresenceWatchlistCoalesce();
        testProfileBuilderDnsHijackSource();
        System.out.println("ColgramCg81AuditFixesTest: PASS (" + checks + " checks)");
    }
}
