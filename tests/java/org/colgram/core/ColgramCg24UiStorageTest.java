package org.colgram.core;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure-JVM tests for CG24 WS-2:
 *   - Generic duplicate-originalPagerPos sibling resolution across 5-view, 6-view (News), and future 7-view layouts
 *   - DiskBreakdown classification under Android /files/ roots (zero /files/ misclassification of video/photo/audio/cache)
 *   - Parent/child root deduplication in ColgramStorageCapEnforcer.dedupRoots
 *   - Single-walk DiskBreakdown managedCacheBytes parity
 *   - ColgramShieldConfig Data Saver defaults & toggle persistence
 */
public final class ColgramCg24UiStorageTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg24UiStorageTest FAILED [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        checks++;
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError("ColgramCg24UiStorageTest FAILED [" + checks + "]: "
                    + msg + " expected=" + expected + " actual=" + actual);
        }
    }

    private static File writeBytes(File f, int size) throws Exception {
        if (f.getParentFile() != null && !f.getParentFile().exists()) {
            f.getParentFile().mkdirs();
        }
        byte[] buf = new byte[size];
        for (int i = 0; i < size; i++) {
            buf[i] = (byte) (i & 0xFF);
        }
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(buf);
        }
        return f;
    }

    private static void testDuplicatePositionResolutionSixAndSevenTabs() {
        // 6-view layout (12.10.6 + native News tab): Settings(idx=3, pos=3) and Calls(idx=4, pos=3)
        List<ColgramBottomBarPolicy.LiveTabSlot> sixTabs = Arrays.asList(
                new ColgramBottomBarPolicy.LiveTabSlot("chats", "Чаты", 0, 0),
                new ColgramBottomBarPolicy.LiveTabSlot("news", "Новости", 1, 1),
                new ColgramBottomBarPolicy.LiveTabSlot("contacts", "Контакты", 2, 2),
                new ColgramBottomBarPolicy.LiveTabSlot("settings", "Настройки", 3, 3),
                new ColgramBottomBarPolicy.LiveTabSlot("calls", "Звонки", 4, 3),
                new ColgramBottomBarPolicy.LiveTabSlot("profile", "Профиль", 5, 4)
        );

        List<ColgramBottomBarPolicy.LiveTabSlot> activeSettings =
                ColgramBottomBarPolicy.resolveActiveSlotsForDuplicatePositions(sixTabs, false);
        checkEq(5, activeSettings.size(), "6-view layout collapses shared Settings/Calls into 5 pager slots");
        checkEq("news", activeSettings.get(1).key, "News sits at active slot 1");
        checkEq("settings", activeSettings.get(3).key, "Settings chosen when showCallsTab=false");
        checkEq("profile", activeSettings.get(4).key, "Profile sits at active slot 4");

        List<ColgramBottomBarPolicy.LiveTabSlot> activeCalls =
                ColgramBottomBarPolicy.resolveActiveSlotsForDuplicatePositions(sixTabs, true);
        checkEq(5, activeCalls.size(), "6-view layout collapses shared Settings/Calls into 5 slots (calls)");
        checkEq("calls", activeCalls.get(3).key, "Calls chosen when showCallsTab=true");

        ColgramBottomBarPolicy.TabProjection projAll =
                ColgramBottomBarPolicy.computeProjection(activeSettings, Collections.emptySet());
        checkEq(5, projAll.activeCount, "All 5 pager slots active with News enabled");
        checkEq(1, projAll.resolveActivePosFromOriginalPagerPos(1), "orig 1 (news) -> active 1");
        checkEq(3, projAll.resolveActivePosFromOriginalPagerPos(3), "orig 3 (settings) -> active 3");

        Set<String> hideNews = new LinkedHashSet<>(Collections.singletonList("news"));
        ColgramBottomBarPolicy.TabProjection projNoNews =
                ColgramBottomBarPolicy.computeProjection(activeSettings, hideNews);
        checkEq(4, projNoNews.activeCount, "Hiding News yields 4 active pager slots");
        checkEq(-1, projNoNews.resolveActivePosFromOriginalPagerPos(1), "News hidden -> -1");
        checkEq(1, projNoNews.resolveActivePosFromOriginalPagerPos(2), "Contacts shifts to active 1");
        checkEq(2, projNoNews.resolveActivePosFromOriginalPagerPos(3), "Settings shifts to active 2");
        checkEq(3, projNoNews.resolveActivePosFromOriginalPagerPos(4), "Profile shifts to active 3");

        // Future 7-view upstream layout with unknown future tab + arbitrary shared-position pair
        List<ColgramBottomBarPolicy.LiveTabSlot> futureTabs = Arrays.asList(
                new ColgramBottomBarPolicy.LiveTabSlot("news", "News", 0, 1),
                new ColgramBottomBarPolicy.LiveTabSlot("chats", "Chats", 1, 0),
                new ColgramBottomBarPolicy.LiveTabSlot("native_a1b2c3d4", "Discover", 2, 2),
                new ColgramBottomBarPolicy.LiveTabSlot("native_deadbeef", "AltDiscover", 3, 2),
                new ColgramBottomBarPolicy.LiveTabSlot("settings", "Settings", 4, 3),
                new ColgramBottomBarPolicy.LiveTabSlot("calls", "Calls", 5, 3),
                new ColgramBottomBarPolicy.LiveTabSlot("profile", "Profile", 6, 4)
        );
        boolean[] vis = new boolean[]{true, true, false, true, true, false, true};
        List<ColgramBottomBarPolicy.LiveTabSlot> resolvedFuture =
                ColgramBottomBarPolicy.resolveActiveSlotsForDuplicatePositions(futureTabs, vis, false);
        checkEq(5, resolvedFuture.size(), "7-view future layout deduplicates both shared-pos pairs");
        checkEq("native_deadbeef", resolvedFuture.get(2).key, "Initially visible unknown sibling preferred");
        ColgramBottomBarPolicy.TabProjection futureProj =
                ColgramBottomBarPolicy.computeProjection(resolvedFuture, Collections.emptySet());
        checkEq(0, futureProj.resolveActivePosFromOriginalPagerPos(0), "Chats stays active 0 even when reordered");
        checkEq("native_deadbeef", futureProj.activeKeys[2], "Unknown future tab enabled by default");
    }

    private static void testBreakdownUnderAndroidFilesDirAndDedupRoots() throws Exception {
        File tmp = Files.createTempDirectory("colgram_cg24_storage_test").toFile();
        ColgramStorageIndex.resetForTest();
        ColgramStorageIndex.init(tmp);

        // Simulate Android /data/user/0/<pkg>/files/ path layout
        File androidFilesDir = new File(tmp, "data/user/0/org.colgram.messenger/files");
        File colgramRoot = new File(androidFilesDir, "Colgram");
        File videoDir = new File(colgramRoot, "Video");
        File imagesDir = new File(colgramRoot, "Images");
        File audioDir = new File(colgramRoot, "Audio");
        File cacheDir = new File(androidFilesDir, "cache");
        File docsDir = new File(colgramRoot, "Documents");
        File shadowDir = new File(androidFilesDir, "colgram_vault/shadow_previews");

        writeBytes(new File(videoDir, "clip.mp4"), 100_000);
        writeBytes(new File(imagesDir, "photo.jpg"), 40_000);
        writeBytes(new File(audioDir, "voice.ogg"), 25_000);
        writeBytes(new File(cacheDir, "sticker.tgs"), 15_000);
        writeBytes(new File(docsDir, "manual.pdf"), 30_000);
        writeBytes(new File(shadowDir, "thumb_1.webp"), 8_000);

        // 3E: Verify parent/child overlapping roots are collapsed to minimal ancestor set
        List<File> deduped = ColgramStorageCapEnforcer.dedupRoots(
                Arrays.asList(videoDir, colgramRoot, imagesDir, audioDir, cacheDir, colgramRoot));
        checkEq(2, deduped.size(), "dedupRoots must collapse nested children under ancestor colgramRoot");

        // 3B: Verify files under .../files/... are NOT misclassified as documentsAndInboxBytes
        ColgramStorageCapEnforcer.DiskBreakdown bd = ColgramStorageCapEnforcer.computeDiskBreakdown(
                Arrays.asList(colgramRoot, videoDir, imagesDir, cacheDir),
                androidFilesDir,
                null,
                shadowDir);
        checkEq(100_000L, bd.videoBytes, "MP4 under .../files/Colgram/Video must count as videoBytes");
        checkEq(40_000L, bd.photoBytes, "JPG under .../files/Colgram/Images must count as photoBytes");
        checkEq(25_000L, bd.voiceAudioBytes, "OGG under .../files/Colgram/Audio must count as voiceAudioBytes");
        checkEq(15_000L, bd.cacheStickersStoriesBytes, "TGS under .../files/cache must count as cacheStickersStoriesBytes");
        checkEq(30_000L, bd.documentsAndInboxBytes, "Only real PDF under Documents counts as documentsAndInboxBytes");
        checkEq(8_000L, bd.archiveVaultDbBytes, "Shadow preview counts in archiveVaultDbBytes");
        checkEq(218_000L, bd.totalAppFilesBytes, "totalAppFilesBytes matches sum without double-counting");
        checkEq(218_000L, bd.managedCacheBytes, "managedCacheBytes includes managed roots + shadowPreviews in single walk");

        ColgramStorageIndex.resetForTest();
    }

    private static void testShieldConfigDataSaverDefaults() {
        ColgramShieldConfig.resetForTest();
        check(!ColgramShieldConfig.isDataSaverModeEnabled(), "Data Saver must default to OFF");
        ColgramShieldConfig.setDataSaverModeEnabled(true);
        check(ColgramShieldConfig.isDataSaverModeEnabled(), "Data Saver toggle ON");
        ColgramShieldConfig.setDataSaverModeEnabled(false);
        check(!ColgramShieldConfig.isDataSaverModeEnabled(), "Data Saver toggle OFF");
        ColgramShieldConfig.resetForTest();
    }

    public static void main(String[] args) throws Exception {
        testDuplicatePositionResolutionSixAndSevenTabs();
        testBreakdownUnderAndroidFilesDirAndDedupRoots();
        testShieldConfigDataSaverDefaults();
        System.out.println("ColgramCg24UiStorageTest: " + checks + " checks PASS");
    }
}
