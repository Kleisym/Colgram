package org.colgram.core;

import android.content.SharedPreferences;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-JVM verification suite for CG30 CPU, Rendering, SpamGuard, Presence Store & BotSync fixes:
 *  1. ColgramWallpaper 0.5x scaling math & bounds (minimum 1px, fallback defaults).
 *  2. ColgramSpamGuard tiny non-ping fast-skip (<15 chars, no links/mentions/buttons/meta),
 *     multi-line normalized catalogue detection without per-line normalizeText, and
 *     recordSenderBurstVerdict single-pass burst escalation parity.
 *  3. ColgramObservedPresenceStore 30s debounce + non-blocking async persist (zero caller-thread
 *     SharedPreferences.edit() in recordObservedActivity) with synchronous flushNow.
 *  4. ColgramBotSync cached UserConfig reflection handles (no Class.forName inside poller loop).
 */
public final class ColgramCg30PerfCpuTest {

    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("ColgramCg30PerfCpuTest FAILED: " + msg);
        }
        passed++;
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError("ColgramCg30PerfCpuTest FAILED: " + msg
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

    private static void testWallpaperScalingContract() {
        check(Math.abs(ColgramWallpaper.PATTERN_SCALE - 0.5f) < 1e-6f,
                "PATTERN_SCALE must be 0.5f");
        checkEq(540, ColgramWallpaper.scaledDimension(1080, 720), "1080 -> 540");
        checkEq(1200, ColgramWallpaper.scaledDimension(2400, 1280), "2400 -> 1200");
        checkEq(360, ColgramWallpaper.scaledDimension(0, 720), "0 width falls back to 720 -> 360");
        checkEq(640, ColgramWallpaper.scaledDimension(-5, 1280), "negative height falls back to 1280 -> 640");
        checkEq(1, ColgramWallpaper.scaledDimension(1, 720), "1px clamps to >= 1");
    }

    private static void testSpamGuardFastSkipAndSinglePassCatalogue() {
        checkEq(15, ColgramSpamGuard.TINY_NON_PING_FAST_SKIP_LEN, "fast skip threshold must be 15");

        // Tiny clean non-ping messages short-circuit cleanly
        check(ColgramSpamGuard.isTinyCleanFastSkip("ок", "", null, false, false, false, false),
                "tiny 'ок' should fast-skip");
        check(ColgramSpamGuard.isTinyCleanFastSkip("Привет!", "", null, false, false, false, false),
                "tiny 'Привет!' should fast-skip");
        check(ColgramSpamGuard.isTinyCleanFastSkip("", "", null, false, false, false, false),
                "empty non-ping should fast-skip");

        ColgramSpamGuard.SpamReport fastRep = ColgramSpamGuard.diagnose("Ок, понял");
        check(!fastRep.isSpam && !fastRep.shouldAutoRead && fastRep.score == 0,
                "tiny clean diagnose must return score 0 non-spam");
        checkEq("short_clean_fast_path", fastRep.primaryTrigger, "fast-path trigger label");

        // Must NOT fast-skip when ping, mention, link, ad tag, buttons, URL entity, metadata, or >=15 chars
        check(!ColgramSpamGuard.isTinyCleanFastSkip("ок", "", ColgramSpamGuard.PING_USERNAME, true, false, false, false),
                "ping must never fast-skip");
        check(!ColgramSpamGuard.isTinyCleanFastSkip("ок", "", ColgramSpamGuard.PING_STEALTH, false, false, false, false),
                "stealth ping must never fast-skip");
        check(!ColgramSpamGuard.isTinyCleanFastSkip("ок", "", null, false, true, false, false),
                "hidden/mass entity must never fast-skip");
        check(!ColgramSpamGuard.isTinyCleanFastSkip("ок", "", null, false, false, true, false),
                "inline URL buttons must never fast-skip");
        check(!ColgramSpamGuard.isTinyCleanFastSkip("ок", "", null, false, false, false, true),
                "URL entity must never fast-skip");
        check(!ColgramSpamGuard.isTinyCleanFastSkip("ок", "meta", null, false, false, false, false),
                "non-empty metadata must never fast-skip");
        check(!ColgramSpamGuard.isTinyCleanFastSkip("#реклама", "", null, false, false, false, false),
                "#реклама disclosure must never fast-skip");
        check(!ColgramSpamGuard.isTinyCleanFastSkip("erid:ab12", "", null, false, false, false, false),
                "erid disclosure must never fast-skip");
        check(!ColgramSpamGuard.isTinyCleanFastSkip("@spammer", "", null, false, false, false, false),
                "@mention must never fast-skip");
        check(!ColgramSpamGuard.isTinyCleanFastSkip("t.me/abc", "", null, false, false, false, false),
                "t.me link must never fast-skip");
        check(!ColgramSpamGuard.isTinyCleanFastSkip("123456789012345", "", null, false, false, false, false),
                "15-char message must not fast-skip");

        // Short #реклама must still trigger explicit ad
        ColgramSpamGuard.SpamReport shortAd = ColgramSpamGuard.diagnose("#реклама");
        check(shortAd.isExplicitAd && shortAd.isSpam && shortAd.shouldAutoRead,
                "#реклама (<15 chars) must still be caught as explicit ad");

        // Multi-line price catalogue detection using single-pass combined.normalized split
        String catalogueMsg = "Прайс-лист на сегодня:\n"
                + "Аккаунты 2023 - 150 ₽\n"
                + "Симка МТС - 300 ₽\n"
                + "Премиум 1 месяц - 250 ₽\n"
                + "Пишите в лс @seller_shop";
        ColgramSpamGuard.SpamReport catRep = ColgramSpamGuard.diagnose(catalogueMsg);
        check(catRep.isSpam && catRep.score >= 80,
                "multi-line price catalogue must be detected as spam, got score=" + catRep.score);
        check(catRep.factors.contains("seller_price_catalogue(+60)"),
                "seller_price_catalogue(+60) factor must fire via single-pass normalized line split");

        // Performance smoke check: 120-line message must diagnose quickly without per-line normalizeText O(N) blowup
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 120; i++) {
            big.append("Обычная строка чата номер ").append(i).append(" без ссылок\n");
        }
        String bigMsg = big.toString();
        long t0 = System.nanoTime();
        ColgramSpamGuard.SpamReport bigRep = ColgramSpamGuard.diagnose(bigMsg);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        check(!bigRep.isSpam, "120-line clean chat log must not false-positive");
        check(elapsedMs < 500L, "120-line diagnose should finish well under 500ms, took " + elapsedMs + "ms");

        // Single-pass sender-burst verdict parity
        long testSender = 987654321L;
        ColgramSpamGuard.reset(testSender);
        ColgramSpamGuard.SpamReport borderReport = new ColgramSpamGuard.SpamReport(
                35, false, false, false, false, false, "topic_stars(+35)",
                Collections.singletonList("topic_stars(+35)"), Collections.emptySet(), "звезды");
        checkEq(ColgramSpamGuard.VERDICT_OK,
                ColgramSpamGuard.recordSenderBurstVerdict(testSender, borderReport, true),
                "1st borderline message -> OK");
        checkEq(ColgramSpamGuard.VERDICT_OK,
                ColgramSpamGuard.recordSenderBurstVerdict(testSender, borderReport, true),
                "2nd borderline message -> OK");
        checkEq(ColgramSpamGuard.VERDICT_MUTE,
                ColgramSpamGuard.recordSenderBurstVerdict(testSender, borderReport, true),
                "3rd borderline message in 10m window (+20 burst) -> VERDICT_MUTE");
        ColgramSpamGuard.reset(testSender);
    }

    private static void testObservedPresenceStoreAsyncDebounce() {
        checkEq(30_000L, ColgramObservedPresenceStore.PERSIST_DEBOUNCE_MS,
                "PERSIST_DEBOUNCE_MS must be raised to 30_000L");

        final Map<String, Object> spMap = new HashMap<>();
        final AtomicInteger applyCount = new AtomicInteger(0);
        SharedPreferences sp = createTrackingPrefs(spMap, applyCount);

        ColgramObservedPresenceStore.resetForTest();
        ColgramObservedPresenceStore.setPrefsForTest(sp);

        // Recording activity must NOT block caller thread with synchronous SharedPreferences.edit().apply()
        ColgramObservedPresenceStore.recordObservedActivity(null, 4242L, 10_000, 10_005);
        ColgramObservedPresenceStore.recordObservedActivity(null, 4343L, 10_010, 10_015);
        checkEq(10_000, ColgramObservedPresenceStore.getObservedLastSeenSec(null, 4242L),
                "RAM fast cache updated immediately");
        checkEq(10_010, ColgramObservedPresenceStore.getObservedLastSeenSec(null, 4343L),
                "RAM fast cache updated immediately for second user");
        checkEq(0, applyCount.get(),
                "recordObservedActivity must NOT synchronously call SharedPreferences.apply() on caller thread");

        // Explicit flushNow persists immediately & cancels scheduled future cleanly
        ColgramObservedPresenceStore.flushNow(null);
        checkEq(1, applyCount.get(), "flushNow must persist snapshot once");

        ColgramObservedPresenceStore.resetForTest();
        ColgramObservedPresenceStore.setPrefsForTest(sp);
        checkEq(10_000, ColgramObservedPresenceStore.getObservedLastSeenSec(null, 4242L),
                "reloaded 4242L after flushNow");
        checkEq(10_010, ColgramObservedPresenceStore.getObservedLastSeenSec(null, 4343L),
                "reloaded 4343L after flushNow");
        ColgramObservedPresenceStore.resetForTest();
    }

    private static void testBotSyncCachedUserConfigReflection() throws Exception {
        Field ucClassField = ColgramBotSync.class.getDeclaredField("cachedUserConfigClass");
        Field ucInstField = ColgramBotSync.class.getDeclaredField("cachedUcGetInstance");
        Field ucUserField = ColgramBotSync.class.getDeclaredField("cachedUcGetCurrentUser");
        Field ucBotField = ColgramBotSync.class.getDeclaredField("cachedUserBotField");
        checkEq(Class.class, ucClassField.getType(), "cachedUserConfigClass type");
        checkEq(Method.class, ucInstField.getType(), "cachedUcGetInstance type");
        checkEq(Method.class, ucUserField.getType(), "cachedUcGetCurrentUser type");
        checkEq(Field.class, ucBotField.getType(), "cachedUserBotField type");

        Method ensureMethod = ColgramBotSync.class.getDeclaredMethod("ensureUserConfigHandles");
        Method isBotMethod = ColgramBotSync.class.getDeclaredMethod("isMtprotoBotAccount", int.class);
        checkEq(boolean.class, ensureMethod.getReturnType(), "ensureUserConfigHandles return type");
        checkEq(boolean.class, isBotMethod.getReturnType(), "isMtprotoBotAccount return type");
    }

    private static void testCg33UpdaterAsyncAndButtonSpecOrder() throws Exception {
        // P1-5: ButtonSpec constructor argument order is (text, type, value)
        ColgramColemailerEngine.ButtonSpec btn =
                new ColgramColemailerEngine.ButtonSpec("Открыть канал", "url", "https://t.me/example");
        checkEq("Открыть канал", btn.text, "ButtonSpec.text must receive label");
        checkEq("url", btn.type, "ButtonSpec.type must receive 'url'");
        checkEq("https://t.me/example", btn.value, "ButtonSpec.value must receive URL");

        // P2-1: ColgramUpdater guards async pending-install SHA-256 verification
        Field verifyingField = ColgramUpdater.class.getDeclaredField("PENDING_INSTALL_VERIFYING");
        checkEq(java.util.concurrent.atomic.AtomicBoolean.class, verifyingField.getType(),
                "PENDING_INSTALL_VERIFYING must be AtomicBoolean");
        check(!ColgramUpdater.resumePendingInstallIfAllowed(null),
                "resumePendingInstallIfAllowed(null) must safely return false");
    }

    public static void main(String[] args) throws Exception {
        testWallpaperScalingContract();
        testSpamGuardFastSkipAndSinglePassCatalogue();
        testObservedPresenceStoreAsyncDebounce();
        testBotSyncCachedUserConfigReflection();
        testCg33UpdaterAsyncAndButtonSpecOrder();
        System.out.println("ColgramCg30PerfCpuTest: ALL " + passed + " CHECKS PASSED");
    }
}
