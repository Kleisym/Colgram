package org.colgram.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure-JVM tests for ColgramBottomBarPolicy (tab classification, future discovery,
 * ViewPager projection, and adaptive dock width math).
 */
public final class ColgramCg20BottomBarTest {

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError("FAIL: " + msg + " expected=" + expected + " actual=" + actual);
        }
    }

    private static void testKnownAndNewsClassification() {
        checkEq("chats", ColgramBottomBarPolicy.classifyNativeTab("Chats", 0, 0, 5, 3, false, false), "en chats");
        checkEq("chats", ColgramBottomBarPolicy.classifyNativeTab("Чаты", 0, 0, 4, 3, false, false), "ru chats");
        checkEq("news", ColgramBottomBarPolicy.classifyNativeTab("News", 1, 1, 6, 4, false, false), "en news");
        checkEq("news", ColgramBottomBarPolicy.classifyNativeTab("Новости", 1, 1, 6, 4, false, false), "ru news");
        checkEq("news", ColgramBottomBarPolicy.classifyNativeTab("Channels", 1, 1, 6, 4, false, false), "en channels");
        checkEq("contacts", ColgramBottomBarPolicy.classifyNativeTab("Contacts", 2, 2, 6, 4, false, false), "en contacts");
        checkEq("calls", ColgramBottomBarPolicy.classifyNativeTab("Calls", 3, 2, 5, 3, false, true), "en calls");
        checkEq("settings", ColgramBottomBarPolicy.classifyNativeTab("Настройки", 2, 2, 5, 3, false, false), "ru settings");
        checkEq("profile", ColgramBottomBarPolicy.classifyNativeTab("", 4, 3, 5, 3, true, false), "avatar profile");
    }

    private static void testLocalizedStandardAndUnknownFutureTabs() {
        // German 12.10.6 5-view layout (maxOrigPos == 3)
        checkEq("contacts", ColgramBottomBarPolicy.classifyNativeTab("Kontakte", 1, 1, 5, 3, false, false), "de contacts");
        checkEq("settings", ColgramBottomBarPolicy.classifyNativeTab("Einstellungen", 2, 2, 5, 3, false, false), "de settings");
        checkEq("calls", ColgramBottomBarPolicy.classifyNativeTab("Anrufe", 3, 2, 5, 3, false, true), "de calls");
        checkEq("profile", ColgramBottomBarPolicy.classifyNativeTab("Profil", 4, 3, 5, 3, false, false), "de profile");

        // Future 12.11+ tab with unknown label in 5-pager layout (maxOrigPos == 4)
        String futureA = ColgramBottomBarPolicy.classifyNativeTab("Actualites", 1, 1, 6, 4, false, false);
        String futureB = ColgramBottomBarPolicy.classifyNativeTab("Actualites", 1, 1, 6, 4, false, false);
        check(futureA.startsWith(ColgramBottomBarPolicy.UNKNOWN_PREFIX), "unknown prefix for future tab");
        checkEq(futureA, futureB, "stable hash deterministic");
        checkEq(15, futureA.length(), "native_ + 8 hex");
    }

    private static void testChatsLockAndPersistence() {
        Set<String> parsed = ColgramBottomBarPolicy.parseDisabledKeys("chats, news, contacts, CHATS");
        check(!parsed.contains("chats"), "chats cannot be disabled");
        check(parsed.contains("news"), "news disabled parsed");
        check(parsed.contains("contacts"), "contacts disabled parsed");
        check(ColgramBottomBarPolicy.isNativeTabEnabled("chats", parsed), "chats always enabled");
        check(!ColgramBottomBarPolicy.isNativeTabEnabled("news", parsed), "news disabled respected");

        String serialized = ColgramBottomBarPolicy.serializeDisabledKeys(parsed);
        check(!serialized.contains("chats"), "chats omitted from serialized disabled keys");
        checkEq(parsed, ColgramBottomBarPolicy.parseDisabledKeys(serialized), "disabled keys roundtrip");
    }

    private static void testDiscoveryMergeAndPreExposedNews() {
        List<ColgramBottomBarPolicy.SettingsTabEntry> baseline =
                ColgramBottomBarPolicy.buildSettingsEntries(Collections.emptySet(), Collections.emptyList());
        boolean hasNews = false;
        boolean chatsLocked = false;
        for (ColgramBottomBarPolicy.SettingsTabEntry e : baseline) {
            if ("news".equals(e.key)) {
                hasNews = true;
            }
            if ("chats".equals(e.key)) {
                chatsLocked = e.lockedOn && e.enabled;
            }
        }
        check(hasNews, "news must be pre-exposed in settings entries");
        check(chatsLocked, "chats must be locked ON");

        List<ColgramBottomBarPolicy.DiscoveredTabRecord> existing = Arrays.asList(
                new ColgramBottomBarPolicy.DiscoveredTabRecord("chats", "Чаты", 0, true),
                new ColgramBottomBarPolicy.DiscoveredTabRecord("native_1234abcd", "Stories", 1, false)
        );
        List<ColgramBottomBarPolicy.DiscoveredTabRecord> observed = Arrays.asList(
                new ColgramBottomBarPolicy.DiscoveredTabRecord("news", "Новости", 1, false),
                new ColgramBottomBarPolicy.DiscoveredTabRecord("native_deadbeef", "AI\tFeed\nTab", 4, false)
        );
        List<ColgramBottomBarPolicy.DiscoveredTabRecord> merged =
                ColgramBottomBarPolicy.mergeDiscoveredTabs(existing, observed);
        String raw = ColgramBottomBarPolicy.serializeDiscoveredTabs(merged);
        List<ColgramBottomBarPolicy.DiscoveredTabRecord> reparsed =
                ColgramBottomBarPolicy.parseDiscoveredTabs(raw);
        checkEq(4, reparsed.size(), "merged discovered count");
        checkEq("AI\tFeed\nTab", reparsed.get(3).observedLabel, "tab/newline escape preserved");

        Set<String> disabled = new LinkedHashSet<>(Arrays.asList("native_deadbeef", "news"));
        List<ColgramBottomBarPolicy.SettingsTabEntry> entries =
                ColgramBottomBarPolicy.buildSettingsEntries(disabled, reparsed);
        check(entries.size() >= 8, "known 6 + 2 discovered unknown tabs");
        boolean foundDeadbeef = false;
        for (ColgramBottomBarPolicy.SettingsTabEntry e : entries) {
            if ("native_deadbeef".equals(e.key)) {
                foundDeadbeef = true;
                check(!e.enabled, "discovered unknown tab reflects disabled toggle");
            }
        }
        check(foundDeadbeef, "discovered unknown tab exposed in Settings");
    }

    private static void testDynamicProjection() {
        List<ColgramBottomBarPolicy.LiveTabSlot> slots = Arrays.asList(
                new ColgramBottomBarPolicy.LiveTabSlot("chats", "Чаты", 0, 0),
                new ColgramBottomBarPolicy.LiveTabSlot("news", "Новости", 1, 1),
                new ColgramBottomBarPolicy.LiveTabSlot("contacts", "Контакты", 2, 2),
                new ColgramBottomBarPolicy.LiveTabSlot("settings", "Настройки", 3, 3),
                new ColgramBottomBarPolicy.LiveTabSlot("profile", "Профиль", 4, 4)
        );
        Set<String> disabled = new LinkedHashSet<>(Arrays.asList("news", "contacts"));
        ColgramBottomBarPolicy.TabProjection proj = ColgramBottomBarPolicy.computeProjection(slots, disabled);
        checkEq(3, proj.activeCount, "3 active tabs remain");
        checkEq(0, proj.resolveOriginalPagerPosFromActivePos(0), "active 0 -> orig 0");
        checkEq(3, proj.resolveOriginalPagerPosFromActivePos(1), "active 1 -> orig 3 (settings)");
        checkEq(4, proj.resolveOriginalPagerPosFromActivePos(2), "active 2 -> orig 4 (profile)");
        checkEq(-1, proj.resolveActivePosFromOriginalPagerPos(1), "hidden news -> -1");
        checkEq(-1, proj.resolveActivePosFromOriginalPagerPos(2), "hidden contacts -> -1");
        checkEq(1, proj.resolveActivePosFromOriginalPagerPos(3), "orig 3 -> active 1");
        checkEq(2, proj.resolveActivePosFromOriginalPagerPos(4), "orig 4 -> active 2");
        checkEq(2, proj.clampActivePos(5), "clamp high active pos");
        checkEq(0, proj.clampActivePos(-1), "clamp low active pos");
        checkEq(2, proj.findActivePosByKey("profile"), "find profile active pos");
        checkEq(-1, proj.findActivePosByKey("news"), "hidden news not active");

        // Fallback prevents 0 active tabs
        List<ColgramBottomBarPolicy.LiveTabSlot> noChats = Arrays.asList(
                new ColgramBottomBarPolicy.LiveTabSlot("news", "News", 0, 0),
                new ColgramBottomBarPolicy.LiveTabSlot("profile", "Profile", 1, 1)
        );
        ColgramBottomBarPolicy.TabProjection safeProj = ColgramBottomBarPolicy.computeProjection(
                noChats, new LinkedHashSet<>(Arrays.asList("news", "profile")));
        checkEq(1, safeProj.activeCount, "never projects zero tabs");
    }

    private static void testAdaptiveLayoutMath() {
        float density = 3.0f;
        int fourTabsW = ColgramBottomBarPolicy.computeAdaptiveDockWidthPx(1440, 24, 24, 4, density);
        int sixTabsW = ColgramBottomBarPolicy.computeAdaptiveDockWidthPx(1440, 24, 24, 6, density);
        check(sixTabsW > fourTabsW, "6 tabs get wider dock than 4 tabs");
        check(sixTabsW <= 1440 - 24, "clamped inside screen margins");

        int oneTabMin = ColgramBottomBarPolicy.computeMinTotalWidthForTabsPx(1, 960, density);
        int twoTabMin = ColgramBottomBarPolicy.computeMinTotalWidthForTabsPx(2, 960, density);
        int fourTabMin = ColgramBottomBarPolicy.computeMinTotalWidthForTabsPx(4, 960, density);
        check(oneTabMin < twoTabMin && twoTabMin < fourTabMin, "1/2 tabs do not stretch across 320dp");

        checkEq(1, ColgramBottomBarPolicy.computePageCount(0, 4), "0 extra -> 1 page");
        checkEq(2, ColgramBottomBarPolicy.computePageCount(4, 4), "4 extra -> 2 pages");
        checkEq(3, ColgramBottomBarPolicy.computeExtraSlotsPerPage(700, 216, 4), "narrow screen -> 3 slots/page");
        checkEq(3, ColgramBottomBarPolicy.computePageCount(4, 3), "4 extra at 3/page -> 3 total pages");
    }

    public static void main(String[] args) {
        testKnownAndNewsClassification();
        testLocalizedStandardAndUnknownFutureTabs();
        testChatsLockAndPersistence();
        testDiscoveryMergeAndPreExposedNews();
        testDynamicProjection();
        testAdaptiveLayoutMath();
        System.out.println("ColgramCg20BottomBarTest: ALL PASSED");
    }
}
