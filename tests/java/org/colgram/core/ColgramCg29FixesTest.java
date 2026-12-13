package org.colgram.core;

import java.io.Closeable;
import java.net.Socket;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure-JVM regression tests for CG29 real-device fixes:
 *  1. Keepalive/stall-reaper protection against infinite "Updating..." reconnect storms.
 *  2. Default bottom-bar visibility (Calls + Contacts off by default; 4 clean active tabs, toggleable ON).
 *  3. VPN-less GitHub API headers + zero-rate-limit Atom feed fallback for Colgram & Telegram versions.
 *  4. Proxy list persistence / zero-reset contract helpers.
 */
public final class ColgramCg29FixesTest {

    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
        passed++;
    }

    public static void main(String[] args) throws Exception {
        testResilientKeepaliveAndMainDcStallGuard();
        testBottomBarDefaultDisabledCallsAndContacts();
        testGithubAtomFallbackAndAcceptHeaders();
        testProxyPersistenceContracts();
        System.out.println("ColgramCg29FixesTest: ALL " + passed + " CHECKS PASSED");
    }

    private static void testResilientKeepaliveAndMainDcStallGuard() throws Exception {
        int[] active = ColgramDpiBypass.activeKeepaliveParamsForTest();
        check(active[0] == 45, "ACTIVE_KEEPALIVE_IDLE_SEC should be 45s, got " + active[0]);
        check(active[1] == 10, "ACTIVE_KEEPALIVE_INTVL_SEC should be 10s, got " + active[1]);
        check(active[2] == 4, "ACTIVE_KEEPALIVE_CNT should be 4, got " + active[2]);
        check(active[3] == 35_000, "ACTIVE_KEEPALIVE_USER_TIMEOUT_MS should be 35000ms, got " + active[3]);

        int[] wifi = ColgramDpiBypass.keepaliveParamsForMode(false, ColgramDpiBypass.KEEPALIVE_MODE_ACTIVE);
        check(wifi[0] == 28 && wifi[3] == 30_000, "Wi-Fi keepalive should be 28s / 30000ms");

        check(ColgramDpiBypass.LIVE_MAIN_DC_MAX_PENDING_TX_MS == 20_000L,
                "LIVE_MAIN_DC_MAX_PENDING_TX_MS should be 20s");
        check(ColgramDpiBypass.LIVE_MAIN_DC_RX_FRESHNESS_MS == 45_000L,
                "LIVE_MAIN_DC_RX_FRESHNESS_MS should be 45s");

        // Verify live Main DC with fresh RX (< 15s) is NOT prematurely killed on transient stall hint,
        // while a stalled non-Main-DC media socket IS reaped, and a quiet Main DC (>= 15s) IS reaped.
        ColgramDpiBypass.closeAllActiveSessions();
        final boolean[] mainClosed = {false};
        final boolean[] mediaClosed = {false};
        Socket fakeMainClient = new Socket();
        Socket fakeMediaClient = new Socket();
        Closeable mainUp = () -> mainClosed[0] = true;
        Closeable mediaUp = () -> mediaClosed[0] = true;
        try {
            ColgramDpiBypass.setTcpStallProbeForTest(u -> u == mainUp || u == mediaUp);
            ColgramDpiBypass.ActiveSession mainSess =
                    ColgramDpiBypass.registerActiveSessionAt(fakeMainClient, mainUp, true, true, false, 1_000L);
            mainSess.onUpstreamRx(10_000L);
            ColgramDpiBypass.ActiveSession mediaSess =
                    ColgramDpiBypass.registerActiveSessionAt(fakeMediaClient, mediaUp, true, false, false, 1_000L);
            mediaSess.onUpstreamRx(10_000L);

            boolean[] reapedMain = {false};
            // CG34 added MEDIA_DC_STALLED_REAP_QUIET_RX_MS (8s) so active media/audio streams
            // survive transient 5s LTE packet loss and reap once quiet >= 8s.
            int reapedAt15s = ColgramDpiBypass.reapStalledTcpSessionsAt(15_000L, reapedMain);
            check(reapedAt15s == 0 && !mediaClosed[0] && !mainClosed[0] && !reapedMain[0],
                    "Media (<8s) and Main DC (<20s) with fresh RX must NOT reap at 5s RX age, got " + reapedAt15s);

            int reapedAt19s = ColgramDpiBypass.reapStalledTcpSessionsAt(19_000L, reapedMain);
            check(reapedAt19s == 1, "Only stalled media session should reap at 9s RX age, got " + reapedAt19s);
            check(mediaClosed[0], "Stalled media socket must close once quiet >= 8s");
            check(!mainClosed[0] && !reapedMain[0],
                    "Healthy Main DC with recent RX (<20s) must NOT be killed on transient TCP stall hint");

            // CG30 raised MAIN_DC_STALLED_REAP_QUIET_RX_MS to 20s: at 16s quiet (26s) Main DC stays alive,
            // and once Main DC has gone quiet >= 20s (31s) AND kernel reports TCP stall, reap it cleanly.
            reapedMain[0] = false;
            int reapedAt26s = ColgramDpiBypass.reapStalledTcpSessionsAt(26_000L, reapedMain);
            check(reapedAt26s == 0 && !mainClosed[0] && !reapedMain[0],
                    "Main DC quiet 16s (<20s CG30 guard) must stay alive on transient TCP stall hint");
            int reapedAt31s = ColgramDpiBypass.reapStalledTcpSessionsAt(31_000L, reapedMain);
            check(reapedAt31s == 1 && mainClosed[0] && reapedMain[0],
                    "Quiet Main DC (>=20s no RX) + TCP stall must reap cleanly");
        } finally {
            ColgramDpiBypass.setTcpStallProbeForTest(null);
            ColgramDpiBypass.closeAllActiveSessions();
            try { fakeMainClient.close(); } catch (Throwable ignored) {}
            try { fakeMediaClient.close(); } catch (Throwable ignored) {}
        }
    }

    private static void testBottomBarDefaultDisabledCallsAndContacts() {
        Set<String> defDisabled = ColgramBottomBarPolicy.DEFAULT_DISABLED_NATIVE_KEYS;
        check(defDisabled.size() == 2, "Default disabled native tabs must have exactly 2 entries");
        check(defDisabled.contains(ColgramBottomBarPolicy.KEY_CONTACTS), "Contacts must be disabled by default");
        check(defDisabled.contains(ColgramBottomBarPolicy.KEY_CALLS), "Calls must be disabled by default");
        check(!defDisabled.contains(ColgramBottomBarPolicy.KEY_CHATS), "Chats must stay enabled");
        check(!defDisabled.contains(ColgramBottomBarPolicy.KEY_NEWS), "News must stay enabled");
        check(!defDisabled.contains(ColgramBottomBarPolicy.KEY_SETTINGS), "Settings must stay enabled");
        check(!defDisabled.contains(ColgramBottomBarPolicy.KEY_PROFILE), "Profile must stay enabled");

        check(ColgramBottomBarPolicy.isDefaultDisabled("contacts"), "isDefaultDisabled(contacts)");
        check(ColgramBottomBarPolicy.isDefaultDisabled("CALLS"), "isDefaultDisabled(CALLS)");
        check(!ColgramBottomBarPolicy.isDefaultDisabled("chats"), "!isDefaultDisabled(chats)");
        check(!ColgramBottomBarPolicy.isDefaultDisabled("news"), "!isDefaultDisabled(news)");

        List<ColgramBottomBarPolicy.LiveTabSlot> slots = Arrays.asList(
                new ColgramBottomBarPolicy.LiveTabSlot("chats", "Чаты", 0, 0),
                new ColgramBottomBarPolicy.LiveTabSlot("news", "Новости", 1, 1),
                new ColgramBottomBarPolicy.LiveTabSlot("contacts", "Контакты", 2, 2),
                new ColgramBottomBarPolicy.LiveTabSlot("settings", "Настройки", 3, 3),
                new ColgramBottomBarPolicy.LiveTabSlot("calls", "Звонки", 4, 4),
                new ColgramBottomBarPolicy.LiveTabSlot("profile", "Профиль", 5, 5)
        );
        ColgramBottomBarPolicy.TabProjection defProj =
                ColgramBottomBarPolicy.computeProjection(slots, defDisabled);
        check(defProj.activeCount == 4, "Default bottom bar should project 4 active tabs, got " + defProj.activeCount);
        check(Arrays.equals(defProj.activeToOriginalPagerPos, new int[]{0, 1, 3, 5}),
                "Default active pager positions must be [0, 1, 3, 5]");
        check(!defProj.visibleByTabIndex[2] && !defProj.visibleByTabIndex[4],
                "Contacts (2) and Calls (4) must be hidden in default projection");
        check(defProj.visibleByTabIndex[0] && defProj.visibleByTabIndex[1]
                && defProj.visibleByTabIndex[3] && defProj.visibleByTabIndex[5],
                "Chats, News, Settings, Profile must be visible in default projection");

        // Re-enabling both Contacts and Calls restores all 6 tabs cleanly.
        ColgramBottomBarPolicy.TabProjection allProj =
                ColgramBottomBarPolicy.computeProjection(slots, Collections.emptySet());
        check(allProj.activeCount == 6, "Re-enabling Calls+Contacts must project all 6 tabs");
        check(allProj.resolveActivePosFromOriginalPagerPos(2) == 2
                && allProj.resolveActivePosFromOriginalPagerPos(4) == 4,
                "Contacts and Calls must map to active positions 2 and 4 when re-enabled");

        // Re-enabling only Calls projects 5 tabs cleanly.
        Set<String> onlyContactsOff = new LinkedHashSet<>(Collections.singletonList("contacts"));
        ColgramBottomBarPolicy.TabProjection callsOnProj =
                ColgramBottomBarPolicy.computeProjection(slots, onlyContactsOff);
        check(callsOnProj.activeCount == 5 && callsOnProj.resolveActivePosFromOriginalPagerPos(4) == 3,
                "Enabling Calls independently must expose Calls at active position 3");
    }

    private static void testGithubAtomFallbackAndAcceptHeaders() {
        check("application/vnd.github+json".equals(
                        ColgramHttp.acceptHeaderForUrl("https://api.github.com/repos/Kleisym/Colgram/releases", null)),
                "api.github.com should use application/vnd.github+json");
        check(ColgramHttp.acceptHeaderForUrl("https://github.com/Kleisym/Colgram/releases.atom", null)
                        .contains("application/atom+xml"),
                "releases.atom should use Atom Accept header");

        String colgramAtom = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<feed xmlns=\"http://www.w3.org/2005/Atom\">\n"
                + "  <entry>\n"
                + "    <id>tag:github.com,2008:Repository/1/v12.10.6-ci250</id>\n"
                + "    <updated>2026-12-07T14:22:10Z</updated>\n"
                + "    <link rel=\"alternate\" type=\"text/html\" href=\"https://github.com/Kleisym/Colgram/releases/tag/v12.10.6-ci250\"/>\n"
                + "    <title>Colgram v12.10.6-ci250</title>\n"
                + "  </entry>\n"
                + "  <entry>\n"
                + "    <id>tag:github.com,2008:Repository/1/koliti-models-v3</id>\n"
                + "    <updated>2026-11-28T09:00:00Z</updated>\n"
                + "    <link rel=\"alternate\" type=\"text/html\" href=\"https://github.com/Kleisym/Colgram/releases/tag/koliti-models-v3\"/>\n"
                + "    <title>Koliti Offline Models v3</title>\n"
                + "  </entry>\n"
                + "</feed>";
        List<ColgramUpdatePolicy.AtomReleaseEntry> rels =
                ColgramUpdatePolicy.parseGithubAtomEntries(colgramAtom);
        check(rels.size() == 2, "Expected 2 Atom entries, got " + rels.size());
        check("v12.10.6-ci250".equals(rels.get(0).tag), "First tag mismatch: " + rels.get(0).tag);
        check("2026-12-07".equals(rels.get(0).updatedDate), "Date mismatch: " + rels.get(0).updatedDate);
        check(ColgramUpdatePolicy.isColgramAppReleaseTag(rels.get(0).tag),
                "v12.10.6-ci250 must be recognized as an installable Colgram release");
        check(!ColgramUpdatePolicy.isColgramAppReleaseTag(rels.get(1).tag),
                "koliti-models-v3 must be filtered out as a model-pack tag");
        check("Colgram-12.10.6.apk".equals(ColgramUpdatePolicy.expectedReleaseApkName("v12.10.6-ci250", false)),
                "Main APK asset name mismatch");
        check("Colgram-12.10.6-Koliti.apk".equals(ColgramUpdatePolicy.expectedReleaseApkName("v12.10.6-ci250", true)),
                "Koliti APK asset name mismatch");
        String url = ColgramUpdatePolicy.buildGithubReleaseAssetUrl(
                "Kleisym/Colgram", "v12.10.6-ci250", "Colgram-12.10.6-Koliti.apk");
        check("https://github.com/Kleisym/Colgram/releases/download/v12.10.6-ci250/Colgram-12.10.6-Koliti.apk".equals(url),
                "Release asset URL mismatch: " + url);

        String tgTagsAtom = "<feed>"
                + "<entry><title>release-12.10.6</title><updated>2026-11-15T10:00:00Z</updated>"
                + "<link rel=\"alternate\" href=\"https://github.com/DrKLO/Telegram/releases/tag/release-12.10.6\"/></entry>"
                + "<entry><title>release-12.10.5</title><updated>2026-11-01T10:00:00Z</updated>"
                + "<link rel=\"alternate\" href=\"https://github.com/DrKLO/Telegram/releases/tag/release-12.10.5\"/></entry>"
                + "</feed>";
        List<ColgramUpdatePolicy.AtomReleaseEntry> tags =
                ColgramUpdatePolicy.parseGithubAtomEntries(tgTagsAtom);
        check(tags.size() == 2 && "release-12.10.6".equals(tags.get(0).tag)
                && "release-12.10.5".equals(tags.get(1).tag),
                "DrKLO/Telegram tags.atom parsing mismatch");
    }

    private static void testProxyPersistenceContracts() throws Exception {
        // Fresh protocol-verified proxy stays selectable across 25 minutes (< 30m REMEMBERED_VALID_MS).
        ColgramProxyPolicy.State state = new ColgramProxyPolicy.State(
                true, true, 180, 95, 0L, "198.51.100.10", 1080, 0);
        long checkedAt = 100_000L;
        long now25MinLater = checkedAt + 25L * 60_000L;
        check(ColgramProxyPolicy.isSelectable(state, checkedAt, now25MinLater, 1_800_000L),
                "Verified proxy must stay selectable within 30-minute window");
        check(!ColgramProxyPolicy.isSelectable(state, 0L, now25MinLater, 1_800_000L),
                "Zeroed lastCheckAt=0 must be rejected (why invalidateNetworkProbeState must not zero it)");
    }
}
